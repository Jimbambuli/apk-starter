package ahl;

import android.Manifest;
import android.app.AppOpsManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ParceledListSlice;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import android.os.ResultReceiver;
import android.os.UserHandle;
import android.telecom.CallAttributes;
import android.telecom.CallAudioState;
import android.telecom.CallEndpoint;
import android.telecom.CallEndpointException;
import android.telecom.CallException;
import android.telecom.Connection;
import android.telecom.ConnectionRequest;
import android.telecom.DisconnectCause;
import android.telecom.Logging.Session;
import android.telecom.ParcelableConnection;
import android.telecom.PhoneAccount;
import android.telecom.PhoneAccountHandle;
import android.telecom.TelecomManager;
import android.telephony.TelephonyManager;
import com.android.internal.telecom.ICallControl;
import com.android.internal.telecom.ICallEventCallback;
import com.android.internal.telecom.IConnectionService;
import com.android.internal.telecom.IConnectionServiceAdapter;
import java.util.*;

/**
 * TelecomServiceImpl ("telecom"): phone accounts (PhoneAccountRegistrar), the SIM's calls and self-managed calls,
 * which VoIP apps make, either through their ConnectionService (ConnectionServiceWrapper: Telecom binds it, creates the
 * connection and follows its states through IConnectionServiceAdapter) or with the transactional API (addCall: CallControl,
 * TransactionalServiceWrapper). The checks are TelecomServiceImpl's. With a modem that makes calls (ModemManager's
 * Modem.Voice) the SIM has its PSTN account, whose ConnectionService is ahl.Pstn (TelephonyConnectionService, in-process):
 * placeCall dials there, ringing calls come from there; these managed calls make the call state, go to the call log
 * (CallLogManager) and ring on the desktop (Ringer, MissedCallNotifier as desktop notifications). Without one placeCall
 * goes to the desktop's dialer (tel: link). Self-managed calls make no call state
 * (isInCall, getCallState stay idle for others, as for an app without MANAGE_ONGOING_CALLS) and have one audio endpoint, the
 * desktop's speaker; routing and the audio mode stay the app's and the desktop's. The default dialer (the shell's test
 * override; the dialer role is not available on a device that is not voice capable, as on a tablet) gets them in its
 * InCallService if it asks for self-managed calls (InCallController). The shell's `telecom` is TelecomShellCommand's.
 * Accounts are kept in /data/system/phone-accounts (a Parcel, not AOSP's XML) until unregistered.
 */
final class Telecom extends com.android.internal.telecom.ITelecomService.Stub implements Broker.Died {
    private static final java.nio.file.Path FILE = java.nio.file.Paths.get("/data/system/phone-accounts");
    private final Map<PhoneAccountHandle, PhoneAccount> accounts = new LinkedHashMap<>();
    private final Map<String, Call> calls = new LinkedHashMap<>();
    private int nextId;
    private String testDialer;            // DefaultDialerCache's override (`telecom set-default-dialer`)
    private ComponentName systemDialer;   // TelecomServiceImpl.setSystemDialer's override
    private PhoneAccountHandle userSelected;   // PhoneAccountRegistrar's default outgoing account (not kept on disk)
    private final InCalls inCall = new InCalls();
    private final TreeMap<Integer, String> carMode = new TreeMap<>();   // CarModeTracker: the packages in car mode by priority
    private final Set<String> testCompanions = new HashSet<>();         // `telecom add-or-remove-call-companion-app`
    private String testRedirection;                                     // `telecom set-test-call-redirection-app`

    private final Pstn pstn = Telephony.pstn();   // null: no modem that makes calls
    private Cs pstnCs;

    Telecom() {
        load();
        Broker.ON_PROCESS_DIED.add(this);
        if (pstn == null) return;
        pstnCs = new Cs(Pstn.SERVICE, Pstn.HANDLE, android.os.Process.PHONE_UID);
        pstnCs.local = true;
        bindings.put(Pstn.SERVICE, pstnCs);
        pstnCs.connected(Pstn.SERVICE, pstn, null, false);
        pstnAccount();
    }
    /** TelecomAccountRegistry: the SIM's PSTN account while it has a subscription (not kept on disk, as AOSP registers it at each start). */
    void pstnAccount() {
        if (pstn == null) return;
        Modem.State s = Telephony.state();
        PhoneAccount a = null;
        if (s.subscription()) {
            String name = s.simName().isEmpty() ? s.operatorName() : s.simName();
            Uri number = s.line1().isEmpty() ? null : Uri.fromParts(PhoneAccount.SCHEME_TEL, s.line1(), null);
            a = PhoneAccount.builder(Pstn.HANDLE, name.isEmpty() ? "SIM" : name).setAddress(number).setSubscriptionAddress(number)
                    .setCapabilities(PhoneAccount.CAPABILITY_CALL_PROVIDER | PhoneAccount.CAPABILITY_SIM_SUBSCRIPTION | PhoneAccount.CAPABILITY_PLACE_EMERGENCY_CALLS)
                    .setShortDescription(name).setSupportedUriSchemes(List.of(PhoneAccount.SCHEME_TEL, PhoneAccount.SCHEME_VOICEMAIL)).setIsEnabled(true).build();
        }
        synchronized (this) {
            PhoneAccount old = accounts.get(Pstn.HANDLE);
            if (a == null ? old == null : a.equals(old)) return;
            if (a == null) accounts.remove(Pstn.HANDLE); else accounts.put(Pstn.HANDLE, a);
        }
        D.log("broker: telecom: PSTN account " + (a == null ? "removed" : "registered"));
    }
    /** PstnIncomingCallNotifier's addNewIncomingCall: a ringing call of the modem. */
    void pstnIncoming(Bundle extras) { if (pstnCs != null) connect(Pstn.HANDLE, true, null, extras, android.os.Process.PHONE_UID); }
    /** A call of the SIM (or another managed account), not a self-managed or transactional one. */
    private boolean managed(Call c) { return c.cb == null && !selfManaged(c.h); }
    @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
        try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
    }

    // ---- permissions and packages
    static boolean granted(String p) { return Telephony.granted(p); }
    static void enforce(String p, String msg) { if (!granted(p)) throw new SecurityException(msg != null ? msg : "Requires " + p); }
    /** enforceCallingPackage: the package belongs to the caller. */
    static void callingPackage(String pkg) {
        if (pkg == null || Broker.appOps.checkPackage(Binder.getCallingUid(), pkg) != AppOpsManager.MODE_ALLOWED)
            throw new SecurityException("Package " + pkg + " does not belong to " + Binder.getCallingUid());
    }
    /** enforcePhoneAccountModificationForPackage with enforceTelecomFeature: without android.software.telecom (or
     *  connectionservice) the accounts of apps are refused. The device declares it with a microphone (Pm). */
    static void modification(String pkg) {
        if (granted(Manifest.permission.MODIFY_PHONE_STATE)) return;
        if (!Broker.pm.hasSystemFeature(PackageManager.FEATURE_TELECOM, 0) && !Broker.pm.hasSystemFeature(PackageManager.FEATURE_CONNECTION_SERVICE, 0))
            throw new UnsupportedOperationException("System does not support feature " + PackageManager.FEATURE_TELECOM);
        callingPackage(pkg);
    }
    /** isCallerSystemApp: a package of the calling uid is a system app */
    static boolean callerSystemApp() {
        Pm.Pkg k = Broker.pm.forUid(Binder.getCallingUid());
        return k != null && (k.p.applicationInfo.flags & android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0;
    }
    /** enforceUserHandleMatchesCaller: only user 0 exists */
    static void user(PhoneAccountHandle h) {
        if (!h.getUserHandle().equals(Binder.getCallingUserHandle()) && !granted(Manifest.permission.INTERACT_ACROSS_USERS_FULL))
            throw new SecurityException("Calling UserHandle does not match PhoneAccountHandle's");
    }
    private synchronized PhoneAccount account(PhoneAccountHandle h) { return h == null ? null : accounts.get(h); }
    /** enforcePhoneAccountIsRegisteredEnabled */
    private void registeredEnabled(PhoneAccountHandle h) {
        PhoneAccount a = account(h);
        if (a == null) throw new SecurityException("This PhoneAccountHandle is not registered for this user!");
        if (!a.isEnabled()) throw new SecurityException("This PhoneAccountHandle is not enabled for this user!");
    }
    private boolean selfManaged(PhoneAccountHandle h) { PhoneAccount a = account(h); return a != null && a.isSelfManaged(); }

    // ---- PhoneAccountRegistrar
    public void registerPhoneAccount(PhoneAccount a, String pkg) {
        Broker.who("telecom.registerPhoneAccount");
        PhoneAccountHandle h = a.getAccountHandle();
        modification(h.getComponentName().getPackageName());
        if (a.hasCapabilities(PhoneAccount.CAPABILITY_SELF_MANAGED) || a.hasCapabilities(PhoneAccount.CAPABILITY_SUPPORTS_TRANSACTIONAL_OPERATIONS)) {
            enforce(Manifest.permission.MANAGE_OWN_CALLS, "Self-managed ConnectionServices require MANAGE_OWN_CALLS permission.");
            if (a.hasCapabilities(PhoneAccount.CAPABILITY_CALL_PROVIDER) || a.hasCapabilities(PhoneAccount.CAPABILITY_CONNECTION_MANAGER) || a.hasCapabilities(PhoneAccount.CAPABILITY_SIM_SUBSCRIPTION))
                throw new SecurityException("Self-managed ConnectionServices cannot also be call capable, connection managers, or SIM accounts.");
        }
        if (a.hasCapabilities(PhoneAccount.CAPABILITY_SIM_SUBSCRIPTION)) enforce(Manifest.permission.REGISTER_SIM_SUBSCRIPTION, null);
        if (a.hasCapabilities(PhoneAccount.CAPABILITY_MULTI_USER)) enforce(Manifest.permission.INTERACT_ACROSS_USERS, null);
        // the voice calling indications are for SIM accounts and connection managers of callers that may register SIM accounts
        if ((a.hasCapabilities(PhoneAccount.CAPABILITY_SUPPORTS_VOICE_CALLING_INDICATIONS) || a.hasCapabilities(PhoneAccount.CAPABILITY_VOICE_CALLING_AVAILABLE))
                && (!(a.hasCapabilities(PhoneAccount.CAPABILITY_SIM_SUBSCRIPTION) || a.hasCapabilities(PhoneAccount.CAPABILITY_CONNECTION_MANAGER))
                    || !granted(Manifest.permission.REGISTER_SIM_SUBSCRIPTION)))
            throw new SecurityException("Only SIM subscriptions and connection managers are allowed to declare "
                    + "CAPABILITY_SUPPORTS_VOICE_CALLING_INDICATIONS and CAPABILITY_VOICE_CALLING_AVAILABLE");
        Bundle x = a.getExtras();
        if (x != null && x.getBoolean(PhoneAccount.EXTRA_SKIP_CALL_FILTERING)) {
            enforce(Manifest.permission.MODIFY_PHONE_STATE, "registerPhoneAccount requires MODIFY_PHONE_STATE permission.");
            if (!callerSystemApp()) throw new SecurityException("EXTRA_SKIP_CALL_FILTERING is only available to system apps.");
        }
        if (Binder.getCallingUid() != android.os.Process.SHELL_UID) user(h);
        // as TelecomServiceImpl.registerPhoneAccount: an empty group id of a caller without MODIFY_PHONE_STATE is cleared
        if (android.text.TextUtils.isEmpty(a.getGroupId()) && !granted(Manifest.permission.MODIFY_PHONE_STATE)) a = new PhoneAccount.Builder(a).setGroupId(null).build();
        // PhoneAccountRegistrar.registerPhoneAccount: the ConnectionService must be there and ask for BIND_TELECOM_CONNECTION_SERVICE
        // validateSimultaneousCallingPackageNames: a restriction names accounts of the registering package only
        if (a.hasSimultaneousCallingRestriction())
            for (PhoneAccountHandle o : a.getSimultaneousCallingRestriction()) {
                if (o.getComponentName() == null) throw new IllegalArgumentException("ComponentName is null");
                if (!h.getComponentName().getPackageName().equals(o.getComponentName().getPackageName()))
                    throw new SecurityException("The package name of the PhoneAccount does not match one or more of the package names set in the simultaneous calling restriction.");
            }
        // PhoneAccountRegistrar.registerPhoneAccount: a ConnectionService that asks for BIND_TELECOM_CONNECTION_SERVICE, or a
        // transactional account (whose handle does not name a ConnectionService); the field and count limits
        boolean transactional = a.hasCapabilities(PhoneAccount.CAPABILITY_SUPPORTS_TRANSACTIONAL_OPERATIONS), cs = connectionService(h.getComponentName());
        if (!transactional && !cs)
            throw new SecurityException("Registering a PhoneAccount requires either: (1) The Service definition requires that the ConnectionService is guarded"
                    + " with the BIND_TELECOM_CONNECTION_SERVICE, which can be defined using the android:permission tag as part of the Service definition. "
                    + "(2) The PhoneAccount capability called CAPABILITY_SUPPORTS_TRANSACTIONAL_OPERATIONS.");
        limits(a);
        if (cs && transactional)
            throw new IllegalArgumentException("Error, the PhoneAccount you are registering has CAPABILITY_SUPPORTS_TRANSACTIONAL_OPERATIONS and the"
                    + " PhoneAccountHandle's ComponentName#ClassName points to a ConnectionService class.  Either remove the capability or use a"
                    + " different ClassName in the PhoneAccountHandle.");
        synchronized (this) {
            int n = 0;
            for (PhoneAccountHandle o : accounts.keySet()) if (o.getComponentName().getPackageName().equals(h.getComponentName().getPackageName())) n++;
            if (n >= MAX_ACCOUNTS) throw new IllegalArgumentException("Error, cannot register phone account " + h + " because the limit, " + MAX_ACCOUNTS + ", has been reached");
        }
        if (a.hasSimultaneousCallingRestriction()) {
            if (a.getSimultaneousCallingRestriction().size() > MAX_ACCOUNTS)
                throw new IllegalArgumentException("Can not register a PhoneAccount with a numberof simultaneous calling restrictions that is greater than " + MAX_ACCOUNTS);
            for (PhoneAccountHandle o : a.getSimultaneousCallingRestriction()) {
                if (o.getComponentName().getPackageName().length() > MAX_CHARS) throw new IllegalArgumentException("A PhoneAccountHandle added as part of a simultaneous calling restriction has a package name that has exceeded the character limit of " + MAX_CHARS);
                if (o.getComponentName().getClassName().length() > MAX_CHARS) throw new IllegalArgumentException("A PhoneAccountHandle added as part of a simultaneous calling restriction has a class name that has exceeded the character limit of " + MAX_CHARS);
                if (o.getId().length() > MAX_CHARS) throw new IllegalArgumentException("A PhoneAccountHandle added as part of a simultaneous calling restriction has an ID that has exceeded the character limit of " + MAX_CHARS);
            }
        }
        PhoneAccount old;
        synchronized (this) {
            old = accounts.get(h);
            // a self-managed account is enabled; others keep their enabled state (new ones are off until the user turns them on)
            boolean on = a.isSelfManaged() || a.hasCapabilities(PhoneAccount.CAPABILITY_SIM_SUBSCRIPTION) || old != null && old.isEnabled();
            accounts.put(h, new PhoneAccount.Builder(a).setIsEnabled(on).build());
            save();
        }
        D.log("broker: telecom: account " + h.getComponentName().flattenToShortString() + " " + h.getId() + (a.isSelfManaged() ? " (self-managed)" : ""));
        if (old == null) told(TelecomManager.ACTION_PHONE_ACCOUNT_REGISTERED, h);
    }
    /** PhoneAccountRegistrar: the component is a service of an installed package with that permission. */
    private static boolean connectionService(ComponentName cn) {
        long t = Binder.clearCallingIdentity();
        try {
            android.content.pm.ServiceInfo s = Broker.pm.getServiceInfo(cn, 0, 0);
            return s != null && Manifest.permission.BIND_TELECOM_CONNECTION_SERVICE.equals(s.permission);
        } catch (RuntimeException e) { return false; }
        finally { Binder.restoreCallingIdentity(t); }
    }
    // PhoneAccountRegistrar's limits
    static final int MAX_ACCOUNTS = 10, MAX_EXTRAS = 100, MAX_CHARS = 256, MAX_SCHEMES = 10;
    /** PhoneAccountRegistrar.enforceCharacterLimit and enforceLimitsOnSchemes */
    private static void limits(PhoneAccount a) {
        PhoneAccountHandle h = a.getAccountHandle();
        String[] fields = {"Package Name", "Class Name", "PhoneAccountHandle Id", "Label", "ShortDescription", "GroupId", "Address", "SubscriptionAddress"};
        CharSequence[] v = {h.getComponentName().getPackageName(), h.getComponentName().getClassName(), h.getId(), a.getLabel(), a.getShortDescription(),
                a.getGroupId(), a.getAddress() != null ? a.getAddress().toString() : "", a.getSubscriptionAddress() != null ? a.getSubscriptionAddress().toString() : ""};
        for (int i = 0; i < fields.length; i++)
            if (v[i] != null && v[i].length() > MAX_CHARS)
                throw new IllegalArgumentException("The PhoneAccount or PhoneAccountHandle [" + fields[i] + "] field has an invalid character count. PhoneAccount and "
                        + "PhoneAccountHandle String and Char-Sequence fields are limited to " + MAX_CHARS + " characters.");
        List<String> schemes = a.getSupportedUriSchemes();
        if (schemes != null) {
            if (schemes.size() > MAX_SCHEMES) throw new IllegalArgumentException("Error, cannot register phone account " + h + " because the URI scheme limit of " + MAX_SCHEMES + " has been reached");
            for (String x : schemes) if (x.length() > MAX_CHARS) throw new IllegalArgumentException("Error, cannot register phone account " + h + " because the max scheme limit of " + MAX_CHARS + " has been reached");
        }
        Bundle x = a.getExtras();
        if (x == null) return;
        if (x.keySet().size() > MAX_EXTRAS) throw new IllegalArgumentException("The PhoneAccount#mExtras is limited to " + MAX_EXTRAS + " (key,value) pairs.");
        for (String k : x.keySet()) {
            Object o = x.get(k);
            if (k != null && k.length() > MAX_CHARS || o instanceof String && ((String) o).length() > MAX_CHARS)
                throw new IllegalArgumentException("The PhoneAccount#mExtras contains a String key or value that has an invalid character count. PhoneAccount and "
                        + "PhoneAccountHandle String and Char-Sequence fields are limited to " + MAX_CHARS + " characters.");
        }
    }
    /** TelecomServiceImpl.getPhoneAccountsForPackage: the caller's own package, READ_PRIVILEGED_PHONE_STATE; disabled ones too */
    public ParceledListSlice<PhoneAccountHandle> getPhoneAccountsForPackage(String pkg) {
        callingPackage(pkg);
        enforce(Manifest.permission.READ_PRIVILEGED_PHONE_STATE, null);
        List<PhoneAccountHandle> l = new ArrayList<>();
        synchronized (this) { for (PhoneAccountHandle o : accounts.keySet()) if (o.getComponentName().getPackageName().equals(pkg)) l.add(o); }
        return new ParceledListSlice<>(l);
    }
    /** CallsManager.broadcastRegisterIntent/broadcastUnregisterIntent: to the holders of
     *  PROCESS_PHONE_ACCOUNT_REGISTRATION and, directed, to the default dialer. */
    private void told(String action, PhoneAccountHandle h) {
        String d = dialer();
        long t = Binder.clearCallingIdentity();
        try {
            android.content.Context c = android.app.ActivityThread.currentApplication();
            Intent i = new Intent(action).addFlags(Intent.FLAG_RECEIVER_INCLUDE_BACKGROUND).putExtra(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, h);
            c.sendBroadcastAsUser(i, android.os.UserHandle.ALL, "android.permission.PROCESS_PHONE_ACCOUNT_REGISTRATION");
            if (!android.text.TextUtils.isEmpty(d))
                c.sendBroadcastAsUser(new Intent(action).setPackage(d).putExtra(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, h), android.os.UserHandle.ALL, null);
        } finally { Binder.restoreCallingIdentity(t); }
    }
    public void unregisterPhoneAccount(PhoneAccountHandle h, String pkg) {
        modification(h.getComponentName().getPackageName());
        user(h);
        synchronized (this) { if (accounts.remove(h) == null) return; save(); }
        D.log("broker: telecom: account " + h.getId() + " unregistered");
        told(TelecomManager.ACTION_PHONE_ACCOUNT_UNREGISTERED, h);
    }
    /** enablePhoneAccount: MODIFY_PHONE_STATE; false for an account that is not registered. */
    public boolean enablePhoneAccount(PhoneAccountHandle h, boolean on) {
        enforce(Manifest.permission.MODIFY_PHONE_STATE, null);
        synchronized (this) {
            PhoneAccount a = accounts.get(h);
            if (a == null) return false;
            accounts.put(h, new PhoneAccount.Builder(a).setIsEnabled(on).build());
            save();
        }
        return true;
    }
    public synchronized ParceledListSlice<PhoneAccount> getAllPhoneAccounts() {
        enforce(Manifest.permission.MODIFY_PHONE_STATE, null);
        return new ParceledListSlice<>(new ArrayList<>(accounts.values()));
    }
    public synchronized ParceledListSlice<PhoneAccountHandle> getAllPhoneAccountHandles() {
        enforce(Manifest.permission.MODIFY_PHONE_STATE, null);
        return new ParceledListSlice<>(new ArrayList<>(accounts.keySet()));
    }

    // ---- the shell's `telecom` (TelecomShellCommand) and its calls
    public void setTestDefaultDialer(String pkg) { enforce(Manifest.permission.MODIFY_PHONE_STATE, null); synchronized (this) { testDialer = pkg; } }
    public void setSystemDialer(ComponentName cn) { enforce(Manifest.permission.MODIFY_PHONE_STATE, null); synchronized (this) { systemDialer = cn; } }
    /** Every call that is not gone is disconnected and removed (and its ConnectionService unbound). */
    public void cleanupStuckCalls() {
        ShellCmd.shellOnly();
        List<Call> l;
        synchronized (this) { l = new ArrayList<>(calls.values()); }
        for (Call c : l) {
            c.cause = new DisconnectCause(DisconnectCause.OTHER, "cleaning up stuck calls");
            state(c, Connection.STATE_DISCONNECTED);
            if (c.cs != null) c.cs.unbind();
        }
    }
    /** UiModeManager.disableCarMode at all priorities. */
    public void resetCarMode() {
        ShellCmd.shellOnly();
        long t = Binder.clearCallingIdentity();
        try { ((Services.UiMode) Broker.service("uimode")).disableCarMode(android.app.UiModeManager.DISABLE_CAR_MODE_ALL_PRIORITIES); }
        finally { Binder.restoreCallingIdentity(t); }
    }
    /** CarModeTracker.handleEnterCarMode/handleExitCarMode (from UiMode): the in-call UI follows the package with the highest
     *  priority (InCallController.handleCarModeChange). */
    void carMode(boolean on, int priority, String pkg) {
        String before, now;
        synchronized (this) {
            before = carModePackage();
            if (on && !carMode.containsKey(priority) && !carMode.containsValue(pkg)) carMode.put(priority, pkg);
            else if (!on) carMode.remove(priority);
            now = carModePackage();
        }
        if (!Objects.equals(before, now)) inCall.ui.rebind();
    }
    /** CarModeTracker.handleSetAutomotiveProjection/handleReleaseAutomotiveProjection: the projecting package (or null)
     *  comes before every car mode priority. */
    void automotiveProjection(String pkg) {
        String before, now;
        synchronized (this) { before = carModePackage(); projection = pkg; now = carModePackage(); }
        if (!Objects.equals(before, now)) inCall.ui.rebind();
    }
    private String projection;
    /** CarModeTracker.getCurrentCarModePackage */
    private synchronized String carModePackage() { return projection != null ? projection : carMode.isEmpty() ? null : carMode.lastEntry().getValue(); }
    /** RoleManagerAdapterImpl's override of the call redirection app (test only) */
    public void setTestDefaultCallRedirectionApp(String pkg) {
        enforce(Manifest.permission.MODIFY_PHONE_STATE, null);
        ShellCmd.shellOnly();
        synchronized (this) { testRedirection = pkg; }
    }
    public void addOrRemoveTestCallCompanionApp(String pkg, boolean add) {
        enforce(Manifest.permission.MODIFY_PHONE_STATE, null);
        ShellCmd.shellOnly();
        synchronized (this) { if (add) testCompanions.add(pkg); else testCompanions.remove(pkg); }
    }
    /** isNonUiInCallServiceBound: a bound non-UI or companion in-call service of a package whose name contains pkg. */
    public boolean isNonUiInCallServiceBound(String pkg) {
        ShellCmd.shellOnly();
        return inCall.nonUiBound(pkg);
    }
    /** CallsManager.waitOnHandlers: calls are handled as they come, there is no handler queue to wait for. */
    public void waitOnHandlers() { enforce(Manifest.permission.MODIFY_PHONE_STATE, null); }
    @Override public void onShellCommand(java.io.FileDescriptor in, java.io.FileDescriptor out, java.io.FileDescriptor err, String[] a,
            android.os.ShellCallback cb, ResultReceiver rr) {
        new ShellCmd() {
            @Override public int onCommand(String cmd) {
                if (cmd == null || cmd.isEmpty()) { onHelp(); return 0; }
                java.io.PrintWriter pw = getOutPrintWriter();
                switch (cmd) {
                    case "set-phone-account-enabled": case "set-phone-account-disabled": {
                        PhoneAccountHandle h = handle();
                        boolean on = cmd.endsWith("-enabled");
                        pw.println(enablePhoneAccount(h, on) ? "Success - " + h + (on ? " enabled." : " disabled.") : "Error - is " + h + " a valid PhoneAccount?");
                        return 0;
                    }
                    case "unregister-phone-account": {
                        PhoneAccountHandle h = handle();
                        unregisterPhoneAccount(h, SHELL);
                        pw.println("Success - " + h + " unregistered.");
                        return 0;
                    }
                    case "set-user-selected-outgoing-phone-account": {
                        PhoneAccountHandle h = handle();
                        setUserSelectedOutgoingPhoneAccount(h);
                        pw.println("Success - " + h + " set as default outgoing account.");
                        return 0;
                    }
                    case "set-default-dialer": {
                        String p = getNextArg();
                        if ("default".equals(p)) p = null;
                        setTestDefaultDialer(p);
                        pw.println("Success - " + p + " set as override default dialer.");
                        return 0;
                    }
                    case "get-default-dialer": pw.println(getDefaultDialerPackage(SHELL)); return 0;
                    case "set-system-dialer": {
                        String f = getNextArgRequired();
                        ComponentName cn = f.equals("default") ? null : component(f);
                        setSystemDialer(cn);
                        pw.println("Success - " + cn + " set as override system dialer.");
                        return 0;
                    }
                    case "get-system-dialer": pw.println(getSystemDialerPackage(SHELL)); return 0;
                    case "cleanup-stuck-calls": cleanupStuckCalls(); return 0;
                    case "reset-car-mode": resetCarMode(); return 0;
                    case "set-test-call-redirection-app": setTestDefaultCallRedirectionApp(getNextArg()); return 0;
                    case "add-or-remove-call-companion-app": {
                        String p = getNextArgRequired();
                        addOrRemoveTestCallCompanionApp(p, "1".equals(getNextArgRequired()));
                        return 0;
                    }
                    case "is-non-ui-in-call-service-bound": {
                        String p = getNextArg();
                        if (p == null || p.isEmpty()) { pw.println("No Argument passed. Please pass a <PACKAGE_NAME> to lookup."); return 0; }
                        pw.println(isNonUiInCallServiceBound(p));
                        return 0;
                    }
                    case "wait-on-handlers": waitOnHandlers(); return 0;
                    default: return unknown(cmd, "set-phone-account-enabled, set-phone-account-disabled, unregister-phone-account, set-user-selected-outgoing-phone-account, "
                            + "set-default-dialer, get-default-dialer, set-system-dialer, get-system-dialer, cleanup-stuck-calls, reset-car-mode, set-test-call-redirection-app, add-or-remove-call-companion-app, is-non-ui-in-call-service-bound, wait-on-handlers");
                }
            }
            /** COMPONENT ID USER_SERIAL; user 0 (serial 0) is the only user here. */
            PhoneAccountHandle handle() {
                ComponentName cn = component(getNextArgRequired());
                String id = getNextArgRequired(), sn = getNextArgRequired();
                try { return new PhoneAccountHandle(cn, id, UserHandle.of(Integer.parseInt(sn))); }
                catch (NumberFormatException e) { throw new IllegalArgumentException("Invalid user serial number " + sn); }
            }
            ComponentName component(String f) {
                ComponentName cn = ComponentName.unflattenFromString(f);
                if (cn == null) throw new IllegalArgumentException("Invalid component " + f);
                return cn;
            }
        }.run(this, in, out, err, a, cb, rr);
    }
    private static final String SHELL = "com.android.shell";
    public synchronized PhoneAccount getPhoneAccount(PhoneAccountHandle h, String pkg) {
        PhoneAccount a = account(h);
        if (a == null) return null;
        // TelecomServiceImpl.getPhoneAccount: an account of another package only for READ_PHONE_STATE/privileged callers
        String owner = h.getComponentName().getPackageName();
        if (!owner.equals(pkg) && !granted(Telephony.PRIVILEGED) && !granted(Telephony.READ) && !granted(Manifest.permission.MODIFY_PHONE_STATE)) return null;
        return a;
    }
    private synchronized List<PhoneAccountHandle> handles(String owner, boolean selfManaged) {
        List<PhoneAccountHandle> l = new ArrayList<>();
        for (PhoneAccount a : accounts.values())
            if (a.isSelfManaged() == selfManaged && (owner == null || owner.equals(a.getAccountHandle().getComponentName().getPackageName()))) l.add(a.getAccountHandle());
        return l;
    }
    public ParceledListSlice<PhoneAccountHandle> getSelfManagedPhoneAccounts(String pkg, String feature) {
        Telephony.allowed(pkg, "getSelfManagedPhoneAccounts", Telephony.PRIVILEGED, Telephony.READ);
        return new ParceledListSlice<>(handles(null, true));
    }
    public ParceledListSlice<PhoneAccountHandle> getOwnSelfManagedPhoneAccounts(String pkg, String feature) {
        callingPackage(pkg);
        enforce(Manifest.permission.MANAGE_OWN_CALLS, "Requires MANAGE_OWN_CALLS permission.");
        return new ParceledListSlice<>(handles(pkg, true));
    }
    /** getRegisteredPhoneAccounts: the caller's own accounts. */
    public synchronized ParceledListSlice<PhoneAccount> getRegisteredPhoneAccounts(String pkg, String feature) {
        callingPackage(pkg);
        List<PhoneAccount> l = new ArrayList<>();
        for (PhoneAccount a : accounts.values()) if (pkg.equals(a.getAccountHandle().getComponentName().getPackageName())) l.add(a);
        return new ParceledListSlice<>(l);
    }
    public ParceledListSlice<PhoneAccountHandle> getCallCapablePhoneAccounts(boolean disabled, String pkg, String feature, boolean all) {
        Telephony.allowed(pkg, "getCallCapablePhoneAccounts", Telephony.PRIVILEGED, Telephony.READ);
        // the disabled accounts only for READ_PRIVILEGED_PHONE_STATE, otherwise nothing
        if (disabled && !granted(Telephony.PRIVILEGED)) return ParceledListSlice.emptyList();
        List<PhoneAccountHandle> l = new ArrayList<>();
        synchronized (this) { for (PhoneAccount a : accounts.values()) if (a.hasCapabilities(PhoneAccount.CAPABILITY_CALL_PROVIDER) && (disabled || a.isEnabled())) l.add(a.getAccountHandle()); }
        return new ParceledListSlice<>(l);
    }
    private void load() {
        if (!java.nio.file.Files.exists(FILE)) return;
        Parcel p = Parcel.obtain();
        try {
            byte[] b = java.nio.file.Files.readAllBytes(FILE);
            p.unmarshall(b, 0, b.length); p.setDataPosition(0);
            for (PhoneAccount a : p.createTypedArrayList(PhoneAccount.CREATOR)) accounts.put(a.getAccountHandle(), a);
        } catch (Exception e) { D.log("broker: telecom: " + FILE + ": " + e); }
        finally { p.recycle(); }
    }
    private void save() {
        Parcel p = Parcel.obtain();
        try {
            List<PhoneAccount> l = new ArrayList<>(accounts.values());
            l.removeIf(a -> a.getAccountHandle().equals(Pstn.HANDLE));
            p.writeTypedList(l);
            java.nio.file.Files.write(FILE, p.marshall());
        } catch (Exception e) { D.log("broker: telecom: " + FILE + ": " + e); }
        finally { p.recycle(); }
    }

    // ---- calls (CallsManager)
    private static final CallEndpoint SPEAKER = new CallEndpoint("Speaker", CallEndpoint.TYPE_SPEAKER);
    final class Call {
        final String id; final int uid; final boolean incoming;
        PhoneAccountHandle h;
        final long created = System.currentTimeMillis();
        long connected;
        int state = Connection.STATE_NEW, videoState, caps;   // caps: the connection's, or the CallAttributes' of a transactional call
        boolean muted;
        Uri address; CharSequence name; DisconnectCause cause;
        Cs cs; ICallEventCallback cb;   // one of them
        int props, rttMode; boolean conference, ringback, voip, processing;
        String parent; List<String> conferenceable = List.of();
        Bundle extras = new Bundle();
        android.telecom.StatusHints hints;
        com.android.internal.telecom.IVideoProvider video;
        android.telecom.GatewayInfo gateway;   // a redirected call's (CallRedirectionService.redirectCall)
        Call(String id, PhoneAccountHandle h, int uid, boolean incoming) { this.id = id; this.h = h; this.uid = uid; this.incoming = incoming; }
    }
    /** CallsManager.checkIncomingCallPermitted / isOutgoingCallPermitted for self-managed accounts: at most one ringing call and
     *  ten calls of the account (MAXIMUM_SELF_MANAGED_CALLS, MAXIMUM_RINGING_CALLS); no emergency calls here. */
    private synchronized boolean permitted(PhoneAccountHandle h, boolean incoming) {
        PhoneAccount a = account(h);
        if (a == null || !a.isSelfManaged()) return false;
        int n = 0, ringing = 0;
        for (Call c : calls.values()) if (c.h.equals(h) && c.state != Connection.STATE_DISCONNECTED) { n++; if (c.state == Connection.STATE_RINGING) ringing++; }
        return n < 10 && (!incoming || ringing < 1);
    }
    public boolean isIncomingCallPermitted(PhoneAccountHandle h, String pkg) { callingPackage(pkg); enforce(Manifest.permission.MANAGE_OWN_CALLS, null); user(h); return permitted(h, true); }
    public boolean isOutgoingCallPermitted(PhoneAccountHandle h, String pkg) { callingPackage(pkg); enforce(Manifest.permission.MANAGE_OWN_CALLS, null); user(h); return permitted(h, false); }
    private synchronized String newId() { return "TC@" + (++nextId); }
    /** A call's new state, to the in-call service; a transactional call that is gone is removed from its app's wrapper. */
    private void state(Call c, int s) {
        synchronized (this) {
            if (c.state == s) return;
            c.state = s;
            if (s == Connection.STATE_ACTIVE && c.connected == 0) c.connected = System.currentTimeMillis();
            if (s == Connection.STATE_DISCONNECTED) calls.remove(c.id);
        }
        D.log("broker: telecom: call " + c.id + " " + Connection.stateToString(s));
        inCall.update(c);
        if (managed(c)) managedChanged(c);
        if (s == Connection.STATE_DISCONNECTED && c.cb != null) try { c.cb.removeCallFromTransactionalServiceWrapper(c.id); } catch (RemoteException e) { }
        // ServiceBinder.decrementAssociatedCallCount: the ConnectionService is unbound when its last call is gone
        if (s == Connection.STATE_DISCONNECTED && c.cs != null && c.cs.mine().isEmpty()) c.cs.unbind();
    }
    private interface Ask { void to(ResultReceiver rr) throws RemoteException; }
    /** One CallControlCallback of a transactional call's app (TransactionalServiceWrapper): its result code, an error
     *  if it does not answer within 5 s. */
    private static int ask(Ask a) {
        java.util.concurrent.CompletableFuture<Integer> r = new java.util.concurrent.CompletableFuture<>();
        try {
            a.to(new ResultReceiver(null) { @Override protected void onReceiveResult(int code, Bundle d) { r.complete(code); } });
            return r.get(5, java.util.concurrent.TimeUnit.SECONDS);
        } catch (Exception e) { return CallException.CODE_ERROR_UNKNOWN; }
    }
    /** CallsManager.holdActiveCallForNewCall: another active call is held first (a transactional one through its app's
     *  onSetInactive, one of a ConnectionService by hold); false if it cannot be. */
    private boolean holdOthers(Call c) {
        List<Call> l = new ArrayList<>();
        synchronized (this) { for (Call o : calls.values()) if (o != c && o.state == Connection.STATE_ACTIVE) l.add(o); }
        for (Call o : l) {
            if (o.cb != null) {
                if ((o.caps & CallAttributes.SUPPORTS_SET_INACTIVE) == 0 || ask(rr -> o.cb.onSetInactive(o.id, rr)) != TelecomManager.TELECOM_TRANSACTION_SUCCESS) return false;
                state(o, Connection.STATE_HOLDING);
            } else if (o.cs != null && o.cs.s != null) {
                if ((o.caps & Connection.CAPABILITY_HOLD) == 0) return false;
                try { o.cs.s.hold(o.id, null); } catch (RemoteException e) { return false; }
            }
        }
        return true;
    }

    public void addNewIncomingCall(PhoneAccountHandle h, Bundle extras, String pkg) {
        Broker.who("telecom.addNewIncomingCall");
        if (h == null || h.getComponentName() == null) throw new SecurityException("Invalid PhoneAccountHandle");   // TelecomServiceImpl: Log.w and return on null; the account check below throws
        callingPackage(h.getComponentName().getPackageName());
        user(h);
        registeredEnabled(h);
        if (selfManaged(h)) enforce(Manifest.permission.MANAGE_OWN_CALLS, "Self-managed phone accounts must have MANAGE_OWN_CALLS permission.");
        Bundle x = extras == null ? new Bundle() : extras;
        connect(h, true, null, x, Binder.getCallingUid());
    }
    public void placeCall(Uri handle, Bundle extras, String pkg, String feature) {
        Broker.who("telecom.placeCall");
        callingPackage(pkg);
        PhoneAccountHandle h = extras == null ? null : extras.getParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, PhoneAccountHandle.class);
        boolean own = h != null && pkg.equals(h.getComponentName().getPackageName()), self = selfManaged(h);
        int uid = Binder.getCallingUid();
        if (own && self) enforce(Manifest.permission.MANAGE_OWN_CALLS, "Self-managed ConnectionServices require MANAGE_OWN_CALLS permission.");
        else if (!granted(Manifest.permission.CALL_PHONE)) throw new SecurityException("CALL_PHONE permission required to place calls.");
        if (own && self) {   // CallIntentProcessor: a self-managed call is not checked by the dialer, it goes to the account's ConnectionService
            Bundle x = extras.getBundle(TelecomManager.EXTRA_OUTGOING_CALL_EXTRAS);
            connect(h, false, handle, x == null ? new Bundle() : x, uid);
            return;
        }
        if (!Telephony.allowed(pkg, "placeCall", Manifest.permission.CALL_PHONE) || handle == null) return;
        // UserCallIntentProcessor/NewOutgoingCallIntentBroadcaster: an emergency number only for the default dialer or
        // CALL_PRIVILEGED (on the SIM's account), others get the dialer with the number (here the desktop's).
        // CallsManager.startOutgoingCall: the requested account, else the outgoing one for the scheme; without one the
        // dialer is asked (here the desktop's).
        boolean emergency = PhoneAccount.SCHEME_TEL.equals(handle.getScheme()) && android.telephony.PhoneNumberUtils.isEmergencyNumber(handle.getSchemeSpecificPart());
        PhoneAccountHandle to = emergency ? Pstn.HANDLE : h != null ? h : outgoing(handle.getScheme());
        PhoneAccount a = account(to);
        boolean callable = a != null && a.isEnabled() && !a.isSelfManaged() && a.hasCapabilities(PhoneAccount.CAPABILITY_CALL_PROVIDER) && a.supportsUriScheme(handle.getScheme());
        if (!callable || emergency && !pkg.equals(dialer()) && !granted(Manifest.permission.CALL_PRIVILEGED)) { DesktopOpen.dial(handle, uid); return; }
        Bundle x = extras == null ? null : extras.getBundle(TelecomManager.EXTRA_OUTGOING_CALL_EXTRAS);
        Bundle callExtras = x == null ? new Bundle() : x;
        if (emergency || !PhoneAccount.SCHEME_TEL.equals(handle.getScheme())) { connect(to, false, handle, callExtras, uid); return; }
        // NewOutgoingCallIntentBroadcaster: ACTION_NEW_OUTGOING_CALL first (ordered, PROCESS_OUTGOING_CALLS); its result
        // number is dialed, none cancels the call
        Intent i = new Intent(Intent.ACTION_NEW_OUTGOING_CALL).putExtra(Intent.EXTRA_PHONE_NUMBER, handle.getSchemeSpecificPart())
                .addFlags(Intent.FLAG_RECEIVER_FOREGROUND | Intent.FLAG_RECEIVER_INCLUDE_BACKGROUND);
        long t = Binder.clearCallingIdentity();
        try {
            BroadcastQueue.broadcast(null, i, null, new android.content.IIntentReceiver.Stub() {
                @Override public void performReceive(Intent in, int code, String number, Bundle b, boolean ordered, boolean sticky, int user) {
                    if (number == null) { D.log("broker: telecom: outgoing call cancelled by a NEW_OUTGOING_CALL receiver"); return; }
                    Scheduling.TIMER.execute(() -> new Redirection(to, Uri.fromParts(PhoneAccount.SCHEME_TEL, number, null), callExtras, uid).next(true));   // off the broadcast queue's lock
                }
            }, android.app.Activity.RESULT_OK, handle.getSchemeSpecificPart(), null, new String[] {Manifest.permission.PROCESS_OUTGOING_CALLS},
                    null, null, true, false, android.os.Process.SYSTEM_UID, android.os.Process.myPid(), 0);
        } finally { Binder.restoreCallingIdentity(t); }
    }
    /**
     * CallRedirectionProcessor: the user's call redirection app (ROLE_CALL_REDIRECTION or the shell's test app), then the
     * carrier's (KEY_CALL_REDIRECTION_SERVICE_COMPONENT_NAME_STRING) gets the call (placeCall, interactive only for the
     * user's app outside car mode) and answers placeCallUnmodified, redirectCall (another number as the gateway, another
     * account) or cancelCall; 5 s each (Timeouts), the user's app timing out cancels the call. Then the call is placed
     * (CallsManager.onCallRedirectionComplete: not if cancelled, without an account or with an emergency number).
     * Not built: Telecom's dialog that asks the user to confirm a redirection (confirmFirst), the call is placed as redirected.
     */
    final class Redirection extends android.app.IServiceConnection.Stub {
        private PhoneAccountHandle h; private final Uri address; private final Bundle extras; private final int uid;
        private boolean user, cancel, pending;
        private android.telecom.GatewayInfo gateway;
        private java.util.concurrent.ScheduledFuture<?> timeout;
        private com.android.internal.telecom.ICallRedirectionService s;
        Redirection(PhoneAccountHandle h, Uri address, Bundle extras, int uid) { this.h = h; this.address = address; this.extras = extras; this.uid = uid; }
        /** user: the user's app (else the carrier's) */
        synchronized void next(boolean user) {
            this.user = user;
            ComponentName cn = service(user);
            if (cn == null) { if (user) next(false); else complete(); return; }
            redirector = cn.getPackageName();
            long t = Binder.clearCallingIdentity();
            try {
                int b = ActiveServices.bind(new Intent(android.telecom.CallRedirectionService.SERVICE_INTERFACE).setComponent(cn), null, this,
                        Context.BIND_AUTO_CREATE | Context.BIND_FOREGROUND_SERVICE | Context.BIND_ALLOW_BACKGROUND_ACTIVITY_STARTS, null, "android",
                        android.os.Process.SYSTEM_UID, android.os.Process.myPid());
                D.log("broker: telecom: call redirection service " + cn.flattenToShortString() + (b == 1 ? " bound" : " not bound (" + b + ")"));
            } finally { Binder.restoreCallingIdentity(t); }
            pending = true;
            timeout = Scheduling.TIMER.schedule(this::timedOut, 5, java.util.concurrent.TimeUnit.SECONDS);
        }
        /** CallRedirectionProcessorHelper: the app's CallRedirectionService protected by BIND_CALL_REDIRECTION_SERVICE */
        private ComponentName service(boolean user) {
            Intent i = new Intent(android.telecom.CallRedirectionService.SERVICE_INTERFACE);
            if (user) {
                String pkg;
                synchronized (Telecom.this) { pkg = testRedirection; }
                if (pkg == null) {
                    List<String> l = ((Roles) Broker.service("role")).getRoleHoldersAsUser(android.app.role.RoleManager.ROLE_CALL_REDIRECTION, 0);
                    pkg = l.isEmpty() ? null : l.get(0);
                }
                if (pkg == null || pkg.isEmpty()) return null;
                i.setPackage(pkg);
            } else {
                android.os.PersistableBundle b = Telephony.carrierConfig();
                String f = b == null || !Pstn.HANDLE.equals(h) ? null : b.getString(android.telephony.CarrierConfigManager.KEY_CALL_REDIRECTION_SERVICE_COMPONENT_NAME_STRING);
                ComponentName cn = f == null ? null : ComponentName.unflattenFromString(f);
                if (cn == null) return null;
                i.setComponent(cn);
            }
            for (Object o : Broker.pm.queryIntentServices(i, null, 0, 0).getList()) {
                android.content.pm.ServiceInfo si = ((android.content.pm.ResolveInfo) o).serviceInfo;
                if (Manifest.permission.BIND_CALL_REDIRECTION_SERVICE.equals(si.permission)) return new ComponentName(si.packageName, si.name);
            }
            return null;
        }
        public synchronized void connected(ComponentName name, IBinder service, android.app.IBinderSession session, boolean dead) {
            if (service == null || !pending || s != null) return;
            s = com.android.internal.telecom.ICallRedirectionService.Stub.asInterface(service);
            String n = address.getSchemeSpecificPart(), network = android.telephony.PhoneNumberUtils.extractNetworkPortion(n);
            Uri plain = network == null ? address : Uri.fromParts(address.getScheme(), network, null);
            boolean car = carModePackage() != null;   // isCarModeOrProjectionActive
            try { s.placeCall(adapter, plain, plain, h, user && !car); }
            catch (RemoteException e) { D.log("broker: telecom: call redirection: " + e); }
        }
        private final com.android.internal.telecom.ICallRedirectionAdapter adapter = new com.android.internal.telecom.ICallRedirectionAdapter.Stub() {
            public void cancelCall() { synchronized (Redirection.this) { cancel = true; done(); } }
            public void placeCallUnmodified() { synchronized (Redirection.this) { done(); } }
            public void redirectCall(Uri gatewayUri, PhoneAccountHandle target, boolean confirmFirst) {
                synchronized (Redirection.this) {
                    String n = address.getSchemeSpecificPart(), network = android.telephony.PhoneNumberUtils.extractNetworkPortion(n);
                    String post = network == null ? "" : n.substring(Math.min(n.length(), network.length()));
                    if (gatewayUri != null) gateway = new android.telecom.GatewayInfo(redirector, post.isEmpty() ? gatewayUri
                            : new Uri.Builder().scheme(gatewayUri.getScheme()).encodedOpaquePart(gatewayUri.getSchemeSpecificPart() + post).build(), address);
                    h = target;
                    done();
                }
            }
        };
        private String redirector = "";
        private synchronized void timedOut() {
            if (!pending) return;
            D.log("broker: telecom: " + (user ? "user-defined" : "carrier") + " call redirection has timed out");
            try { if (s != null) s.notifyTimeout(); } catch (RemoteException e) { }
            if (user) cancel = true;
            done();
        }
        /** onCallRedirectionComplete of one service: the carrier's next, unless the user's app cancelled the call */
        private void done() {
            if (!pending) return;
            pending = false; s = null;
            if (timeout != null) timeout.cancel(false);
            long t = Binder.clearCallingIdentity();
            try { ActiveServices.unbind(this); } finally { Binder.restoreCallingIdentity(t); }
            if (user && !cancel) Scheduling.TIMER.execute(() -> next(false)); else Scheduling.TIMER.execute(this::complete);
        }
        private void complete() {
            boolean emergency = gateway != null && android.telephony.PhoneNumberUtils.isEmergencyNumber(gateway.getGatewayAddress().getSchemeSpecificPart());
            if (cancel || h == null || emergency) { D.log("broker: telecom: outgoing call not placed after call redirection" + (cancel ? " (cancelled)" : h == null ? " (no account)" : " (emergency number)")); return; }
            connect(h, false, address, extras, uid, null, gateway);
        }
    }
    /** PhoneAccountRegistrar.getOutgoingPhoneAccountForScheme: the user's choice, else the only call-capable account for it. */
    private synchronized PhoneAccountHandle outgoing(String scheme) {
        PhoneAccount u = account(userSelected);
        if (u != null && u.supportsUriScheme(scheme)) return userSelected;
        PhoneAccountHandle r = null;
        for (PhoneAccount a : accounts.values())
            if (a.isEnabled() && !a.isSelfManaged() && a.hasCapabilities(PhoneAccount.CAPABILITY_CALL_PROVIDER) && a.supportsUriScheme(scheme)) { if (r != null) return null; r = a.getAccountHandle(); }
        return r;
    }
    /** ConnectionServiceWrapper.createConnection (createConference for a conference): the account's ConnectionService, bound
     *  once for all its calls (ConnectionServiceRepository; as Telecom: auto create, foreground), gets the adapter and is
     *  asked for the connection. A failed bind fails the call (it is dropped). */
    private void connect(PhoneAccountHandle h, boolean incoming, Uri address, Bundle extras, int uid) { connect(h, incoming, address, extras, uid, null, null); }
    private void connect(PhoneAccountHandle h, boolean incoming, Uri address, Bundle extras, int uid, List<Uri> participants) { connect(h, incoming, address, extras, uid, participants, null); }
    /** gateway: the call goes to its gateway address (CallsManager.placeOutgoingCall) */
    private void connect(PhoneAccountHandle h, boolean incoming, Uri address, Bundle extras, int uid, List<Uri> participants, android.telecom.GatewayInfo gateway) {
        Call c = new Call(newId(), h, uid, incoming);
        c.conference = participants != null;
        c.gateway = gateway;
        if (gateway != null) address = gateway.getGatewayAddress();
        int video = extras.getInt(TelecomManager.EXTRA_START_CALL_WITH_VIDEO_STATE, android.telecom.VideoProfile.STATE_AUDIO_ONLY);
        c.address = address;
        c.videoState = video;
        ConnectionRequest r = new ConnectionRequest.Builder().setAccountHandle(h).setAddress(address).setExtras(extras).setVideoState(video)
                .setTelecomCallId(c.id).setShouldShowIncomingCallUi(false)
                .setParticipants(participants).setIsAdhocConferenceCall(participants != null).build();
        ComponentName cn = h.getComponentName();
        Cs cs;
        boolean bind;
        synchronized (this) {
            cs = bindings.get(cn);
            bind = cs == null;
            if (bind) bindings.put(cn, cs = new Cs(cn, h, uid));
            c.cs = cs;
            calls.put(c.id, c);
        }
        cs.create(c, r);
        if (!bind) return;
        long t = Binder.clearCallingIdentity();
        try {
            int b = ActiveServices.bind(new Intent(android.telecom.ConnectionService.SERVICE_INTERFACE).setComponent(cn), null, cs,
                    Context.BIND_AUTO_CREATE | Context.BIND_FOREGROUND_SERVICE | Context.BIND_ALLOW_BACKGROUND_ACTIVITY_STARTS, null, "android",
                    android.os.Process.SYSTEM_UID, android.os.Process.myPid());
            if (b != 1) { D.log("broker: telecom: bind of " + cn + " failed (" + b + ")"); cs.gone(); }
        } finally { Binder.restoreCallingIdentity(t); }
    }
    private final Map<ComponentName, Cs> bindings = new HashMap<>();
    /** A bound ConnectionService and Telecom's adapter for it (ConnectionServiceWrapper): one per service, for all its calls. */
    final class Cs extends android.app.IServiceConnection.Stub {
        final ComponentName cn; final PhoneAccountHandle h; final int uid;
        IConnectionService s; boolean unbound, local;   // local: in this process (ahl.Pstn), never unbound
        private final List<Runnable> pending = new ArrayList<>();   // creations before the service is connected
        Cs(ComponentName cn, PhoneAccountHandle h, int uid) { this.cn = cn; this.h = h; this.uid = uid; }
        /** createConnection or createConference for a new call, once the service is there. */
        void create(Call c, ConnectionRequest r) {
            Runnable x = () -> {
                try {
                    if (c.conference) s.createConference(null, c.id, r, c.incoming, false, null);
                    else s.createConnection(null, c.id, r, c.incoming, false, null);
                } catch (RemoteException e) { gone(); }
            };
            synchronized (this) { if (s == null) { pending.add(x); return; } }
            Scheduling.TIMER.execute(x);
        }
        public void connected(ComponentName name, IBinder service, android.app.IBinderSession session, boolean dead) {
            if (service == null) return;
            List<Runnable> l;
            synchronized (this) {
                if (s != null) return;
                s = IConnectionService.Stub.asInterface(service);
                l = new ArrayList<>(pending);
                pending.clear();
            }
            Scheduling.TIMER.execute(() -> {
                try {
                    service.linkToDeath(() -> { D.log("broker: telecom: connection service " + cn.flattenToShortString() + " died"); gone(); }, 0);
                    s.addConnectionServiceAdapter(adapter, null);
                    for (Runnable x : l) x.run();
                } catch (RemoteException e) { gone(); }
            });
        }
        /** The calls of this binding (the first one, and the conferences and connections its service added). */
        private List<Call> mine() {
            synchronized (Telecom.this) { List<Call> l = new ArrayList<>(); for (Call x : calls.values()) if (x.cs == this) l.add(x); return l; }
        }
        private Call get(String id) { synchronized (Telecom.this) { Call x = calls.get(id); return x != null && x.cs == this ? x : null; } }
        /** The service died or failed: all its calls are disconnected. */
        void gone() { for (Call x : mine()) state(x, Connection.STATE_DISCONNECTED); unbind(); }
        /** A call removed: the binding goes with its last call. */
        void removed(Call x) { state(x, Connection.STATE_DISCONNECTED); if (mine().isEmpty()) unbind(); }
        synchronized void unbind() {
            if (unbound || local) return;
            unbound = true;
            synchronized (Telecom.this) { bindings.remove(cn, this); }
            long t = Binder.clearCallingIdentity();
            try { ActiveServices.unbind(this); } finally { Binder.restoreCallingIdentity(t); }
        }
        /** Telecom's CallAudioState / endpoints for a call that is there: the desktop's speaker, not muted. */
        void audio(Call x) throws RemoteException {
            s.onCallAudioStateChanged(x.id, new CallAudioState(x.muted, CallAudioState.ROUTE_SPEAKER, CallAudioState.ROUTE_SPEAKER), null);
            s.onCallEndpointChanged(x.id, SPEAKER, null);
            s.onAvailableCallEndpointsChanged(x.id, List.of(SPEAKER), null);
            s.onMuteStateChanged(x.id, x.muted, null);
        }
        /** A conference or connection the service adds itself (ConnectionServiceWrapper.addConferenceCall,
         *  addExistingConnection): a call of the same app; the connections it names join the conference. */
        private Call added(String id, PhoneAccountHandle h, int state, int caps, int props, int video, Uri address, String name, boolean conference, List<String> children) {
            Call x;
            synchronized (Telecom.this) {
                if (calls.containsKey(id)) return null;
                x = new Call(id, h != null ? h : this.h, uid, false);
                x.cs = this; x.caps = caps; x.props = props; x.videoState = video; x.address = address; x.name = name; x.conference = conference;
                calls.put(id, x);
            }
            List<Call> l = new ArrayList<>();
            for (String k : children) { Call y = get(k); if (y != null) { y.parent = id; l.add(y); } }   // known when the conference is shown
            state(x, state == Connection.STATE_NEW || state == Connection.STATE_INITIALIZING ? Connection.STATE_ACTIVE : state);
            for (Call y : l) inCall.update(y);
            return x;
        }
        final IConnectionServiceAdapter adapter = new IConnectionServiceAdapter.Stub() {
            @Override public boolean onTransact(int code, Parcel d, Parcel rp, int f) throws RemoteException {
                try { return super.onTransact(code, d, rp, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
            }
            private void set(String id, java.util.function.Consumer<Call> f) { Call x = get(id); if (x != null) { f.accept(x); inCall.update(x); } }
            public void handleCreateConnectionComplete(String id, ConnectionRequest req, ParcelableConnection pc, Session.Info i) throws RemoteException {
                Call x = get(id);
                if (x == null) return;
                if (pc.getState() == Connection.STATE_DISCONNECTED) {   // CreateConnectionProcessor: failed
                    D.log("broker: telecom: call " + id + " not created: " + pc.getDisconnectCause());
                    x.cause = pc.getDisconnectCause();
                    removed(x); return;
                }
                x.caps = pc.getConnectionCapabilities();
                rttOn(x, pc.getConnectionProperties());
                x.props = pc.getConnectionProperties();
                x.videoState = pc.getVideoState();
                if (pc.getHandle() != null) x.address = pc.getHandle();
                x.name = pc.getCallerDisplayName();
                x.hints = pc.getStatusHints();
                if (pc.getExtras() != null) x.extras.putAll(pc.getExtras());
                state(x, pc.getState() == Connection.STATE_NEW || pc.getState() == Connection.STATE_INITIALIZING ? (x.incoming ? Connection.STATE_RINGING : Connection.STATE_DIALING) : pc.getState());
                s.createConnectionComplete(id, null);
                audio(x);
            }
            public void handleCreateConferenceComplete(String id, ConnectionRequest req, android.telecom.ParcelableConference pc, Session.Info i) throws RemoteException {
                Call x = get(id);
                if (x == null) return;
                if (pc.getState() == Connection.STATE_DISCONNECTED) {
                    D.log("broker: telecom: conference " + id + " not created: " + pc.getDisconnectCause());
                    x.cause = pc.getDisconnectCause();
                    removed(x); return;
                }
                x.conference = true;
                x.caps = pc.getConnectionCapabilities();
                x.props = pc.getConnectionProperties();
                x.videoState = pc.getVideoState();
                if (pc.getHandle() != null) x.address = pc.getHandle();
                x.name = pc.getCallerDisplayName();
                x.hints = pc.getStatusHints();
                if (pc.getExtras() != null) x.extras.putAll(pc.getExtras());
                state(x, pc.getState() == Connection.STATE_NEW || pc.getState() == Connection.STATE_INITIALIZING ? (x.incoming ? Connection.STATE_RINGING : Connection.STATE_DIALING) : pc.getState());
                s.createConferenceComplete(id, null);
                audio(x);
            }
            public void setActive(String id, Session.Info i) { Call x = get(id); if (x != null) state(x, Connection.STATE_ACTIVE); }
            public void setRinging(String id, Session.Info i) { Call x = get(id); if (x != null) state(x, Connection.STATE_RINGING); }
            public void setDialing(String id, Session.Info i) { Call x = get(id); if (x != null) state(x, Connection.STATE_DIALING); }
            public void setPulling(String id, Session.Info i) { Call x = get(id); if (x != null) state(x, Connection.STATE_PULLING_CALL); }
            public void setOnHold(String id, Session.Info i) { Call x = get(id); if (x != null) state(x, Connection.STATE_HOLDING); }
            /** Simulated ringing is for emergency callbacks on managed calls; a self-managed call rings as it says. */
            public void setSimulatedRinging(String id, Session.Info i) { Call x = get(id); if (x != null) state(x, Connection.STATE_RINGING); }
            public void setDisconnected(String id, DisconnectCause cause, Session.Info i) { Call x = get(id); if (x != null) { x.cause = cause; state(x, Connection.STATE_DISCONNECTED); } }
            /** Connection.destroy: the call is gone. */
            public void removeCall(String id, Session.Info i) { Call x = get(id); if (x != null) removed(x); }
            /** Kept with the call; the ringback tone of a self-managed call is the app's own (no tone player in Telecom here). */
            public void setRingbackRequested(String id, boolean ringing, Session.Info i) { set(id, x -> x.ringback = ringing); }
            public void setConnectionCapabilities(String id, int caps, Session.Info i) { set(id, x -> x.caps = caps); }
            public void setConnectionProperties(String id, int props, Session.Info i) throws RemoteException {
                Call x = get(id);
                if (x != null) rttOn(x, props);
                set(id, c -> c.props = props);
            }
            /** Call.setConnectionProperties: a connection that turns RTT on itself gets the streams (createRttStreams, startRtt). */
            private void rttOn(Call x, int props) throws RemoteException {
                if ((props & Connection.PROPERTY_IS_RTT) == 0 || (x.props & Connection.PROPERTY_IS_RTT) != 0 || x.cb != null) return;
                android.os.ParcelFileDescriptor[][] p = Telecom.this.adapter.streams(x.id);
                if (s != null) s.startRtt(x.id, p[0][0], p[1][1], null);
            }
            public void setVideoState(String id, int v, Session.Info i) { set(id, x -> x.videoState = v); }
            /** The VoIP audio mode is the app's (MODE_IN_COMMUNICATION); the desktop's sound server routes it. */
            public void setIsVoipAudioMode(String id, boolean voip, Session.Info i) { set(id, x -> x.voip = voip); }
            public void setStatusHints(String id, android.telecom.StatusHints h, Session.Info i) { set(id, x -> x.hints = h); }
            public void setAddress(String id, Uri a, int p, Session.Info i) { set(id, x -> x.address = a); }
            public void setCallerDisplayName(String id, String n, int p, Session.Info i) { set(id, x -> x.name = n); }
            /** The in-call service talks to the connection's video provider directly. */
            public void setVideoProvider(String id, com.android.internal.telecom.IVideoProvider p, Session.Info i) { set(id, x -> x.video = p); }
            public void setConferenceableConnections(String id, List<String> ids, Session.Info i) { set(id, x -> x.conferenceable = ids == null ? List.of() : new ArrayList<>(ids)); }
            public void putExtras(String id, Bundle b, Session.Info i) { if (b != null) set(id, x -> x.extras.putAll(b)); }
            public void removeExtras(String id, List<String> keys, Session.Info i) { if (keys != null) set(id, x -> { for (String k : keys) x.extras.remove(k); }); }
            public void onConnectionEvent(String id, String e, Bundle b, Session.Info i) { Call x = get(id); if (x != null) inCall.event(x, e, b); }
            public void setCallDirection(String id, int d, Session.Info i) {}
            /** The service gave up the call focus: there is no focus manager here, every service keeps its calls. */
            public void onConnectionServiceFocusReleased(Session.Info i) {}
            public void addConferenceCall(String id, android.telecom.ParcelableConference pc, Session.Info i) {
                added(id, pc.getPhoneAccount(), pc.getState(), pc.getConnectionCapabilities(), pc.getConnectionProperties(), pc.getVideoState(), pc.getHandle(),
                        pc.getCallerDisplayName(), true, pc.getConnectionIds());
            }
            public void addConferenceCallFromConnection(String id, android.telecom.ParcelableConference pc, Session.Info i) { addConferenceCall(id, pc, i); }
            public void addExistingConnection(String id, ParcelableConnection pc, Session.Info i) {
                added(id, pc.getPhoneAccount(), pc.getState(), pc.getConnectionCapabilities(), pc.getConnectionProperties(), pc.getVideoState(), pc.getHandle(),
                        pc.getCallerDisplayName(), false, List.of());
            }
            /** Only for a caller with MODIFY_PHONE_STATE (else ignored, as ConnectionServiceWrapper). */
            public void setConferenceState(String id, boolean on, Session.Info i) { if (granted(Manifest.permission.MODIFY_PHONE_STATE)) set(id, x -> x.conference = on); }
            /** The connection joins a conference of this service, or leaves it (null). */
            public void setIsConferenced(String id, String conference, Session.Info i) {
                Call k = conference == null ? null : get(conference);
                set(id, x -> x.parent = k == null ? null : k.id);
                if (k != null) inCall.update(k);
            }
            public void onPhoneAccountChanged(String id, PhoneAccountHandle h, Session.Info i) { if (h != null) set(id, x -> x.h = h); }
            /** Remote connection services are the SIM call managers' (RemoteConnectionService); there is none. */
            public void queryRemoteConnectionServices(com.android.internal.telecom.RemoteServiceCallback cb, String pkg, Session.Info i) throws RemoteException {
                cb.onResult(new ArrayList<>(), new ArrayList<>());
            }
            /** Only an external call can be marked as audio processing (ConnectionServiceWrapper); it is shown so to the in-call service. */
            public void setAudioProcessing(String id, Session.Info i, int useCase) {
                Call x = get(id);
                if (x == null || (x.props & Connection.PROPERTY_IS_EXTERNAL_CALL) == 0) throw new IllegalStateException("Call is not external.");
                x.processing = true;
                inCall.update(x);
            }
            /** One route, the desktop's speaker: the connection hears its audio state again. */
            public void setAudioRoute(String id, int route, String bluetooth, Session.Info i) throws RemoteException { Call x = get(id); if (x != null) audio(x); }
            /** The one endpoint: asked for it, success; another does not exist. */
            public void requestCallEndpointChange(String id, CallEndpoint e, ResultReceiver rr, Session.Info i) {
                if (SPEAKER.equals(e)) rr.send(CallEndpoint.ENDPOINT_OPERATION_SUCCESS, null);
                else rr.send(CallEndpoint.ENDPOINT_OPERATION_FAILED, endpointError());
            }
            public void setConferenceMergeFailed(String id, Session.Info i) { Call x = get(id); if (x != null) inCall.event(x, android.telecom.Connection.EVENT_CALL_MERGE_FAILED, null); }
            public void onPostDialWait(String id, String remaining, Session.Info i) { Call x = get(id); if (x != null) inCall.postDialWait(x, remaining); }
            /** Telecom plays the digit as a local DTMF tone; the sound of a self-managed call is the app's. */
            public void onPostDialChar(String id, char c, Session.Info i) {}
            public void onRttInitiationSuccess(String id, Session.Info i) { set(id, x -> x.props |= Connection.PROPERTY_IS_RTT); }
            public void onRttInitiationFailure(String id, int reason, Session.Info i) { Call x = get(id); if (x != null) { Telecom.this.adapter.dropRtt(id); inCall.rttFailed(x, reason); } }
            public void onRttSessionRemotelyTerminated(String id, Session.Info i) { Telecom.this.adapter.dropRtt(id); set(id, x -> x.props &= ~Connection.PROPERTY_IS_RTT); }
            public void onRemoteRttRequest(String id, Session.Info i) { Call x = get(id); if (x != null) inCall.rttRequest(x); }
            public void resetConnectionTime(String id, Session.Info i) { set(id, x -> x.connected = System.currentTimeMillis()); }
            /** Only the SIM call manager may ask for the location (emergency calls); there is none. */
            public void queryLocation(String id, long timeout, String provider, ResultReceiver rr, Session.Info i) {
                Bundle b = new Bundle();
                b.putParcelable(android.telecom.QueryLocationException.QUERY_LOCATION_ERROR,
                        new android.telecom.QueryLocationException("The operation is not permitted", android.telecom.QueryLocationException.ERROR_NOT_PERMITTED));
                rr.send(0, b);
            }
        };
    }
    private static Bundle endpointError() {
        Bundle b = new Bundle();
        b.putParcelable(CallEndpointException.CHANGE_ERROR, new CallEndpointException("Requested CallEndpoint does not exist", CallEndpointException.ERROR_ENDPOINT_DOES_NOT_EXIST));
        return b;
    }
    /** TelecomManager.acceptRingingCall: the ringing call (self-managed too) is answered by its service. */
    public void acceptRingingCall(String pkg) {
        if (!granted(Manifest.permission.ANSWER_PHONE_CALLS) && !granted(Manifest.permission.MODIFY_PHONE_STATE)) throw Telephony.denied("acceptRingingCall", Manifest.permission.ANSWER_PHONE_CALLS);
        Call r = null;
        synchronized (this) { for (Call c : calls.values()) if (c.state == Connection.STATE_RINGING) { r = c; break; } }
        if (r == null) return;
        try {
            if (r.cs != null && r.cs.s != null) r.cs.s.answer(r.id, null);
            else if (r.cb != null) r.cb.onAnswer(r.id, android.telecom.VideoProfile.STATE_AUDIO_ONLY, new ResultReceiver(null));
        } catch (RemoteException e) { state(r, Connection.STATE_DISCONNECTED); }
    }
    public void processDied(int uid, int pid, boolean last) {
        if (!last) return;
        List<Call> gone = new ArrayList<>();
        synchronized (this) { for (Call c : calls.values()) if (c.uid == uid) gone.add(c); }
        for (Call c : gone) { state(c, Connection.STATE_DISCONNECTED); if (c.cs != null) c.cs.unbind(); }
    }

    // ---- transactional calls (TransactionalServiceWrapper, CallControl)
    /** addCall: MANAGE_OWN_CALLS, a registered self-managed account of the caller; answered with onAddCallControl. */
    public void addCall(CallAttributes a, ICallEventCallback cb, String callId, String pkg) {
        Broker.who("telecom.addCall");
        PhoneAccountHandle h = a.getPhoneAccountHandle();
        enforce(Manifest.permission.MANAGE_OWN_CALLS, null);
        user(h);
        if (!selfManaged(h) && account(h) != null && !account(h).hasCapabilities(PhoneAccount.CAPABILITY_SUPPORTS_TRANSACTIONAL_OPERATIONS))   // enforcePhoneAccountIsNotManaged
            throw new IllegalArgumentException("Only self-managed PhoneAccounts may add calls with this API");
        registeredEnabled(h);
        callingPackage(pkg);
        boolean incoming = a.getDirection() == CallAttributes.DIRECTION_INCOMING;
        Call c = new Call(callId, h, Binder.getCallingUid(), incoming);
        c.cb = cb;
        c.caps = a.getCallCapabilities();
        c.address = a.getAddress();
        c.name = a.getDisplayName();
        c.videoState = a.getCallType() == CallAttributes.VIDEO_CALL ? android.telecom.VideoProfile.STATE_BIDIRECTIONAL : android.telecom.VideoProfile.STATE_AUDIO_ONLY;
        Scheduling.TIMER.execute(() -> {
            try {
                if (!permitted(h, incoming)) {   // IncomingCallTransaction/OutgoingCallTransaction: CallsManager refuses it
                    cb.onAddCallControl(callId, CallException.CODE_CALL_NOT_PERMITTED_AT_PRESENT_TIME, null,
                            new CallException("Call not permitted at the present time", CallException.CODE_CALL_NOT_PERMITTED_AT_PRESENT_TIME));
                    return;
                }
                synchronized (Telecom.this) { calls.put(callId, c); }
                state(c, incoming ? Connection.STATE_RINGING : Connection.STATE_DIALING);
                cb.asBinder().linkToDeath(() -> state(c, Connection.STATE_DISCONNECTED), 0);
                cb.onAddCallControl(callId, TelecomManager.TELECOM_TRANSACTION_SUCCESS, new Control(), null);
                cb.onCallEndpointChanged(callId, SPEAKER);
                cb.onAvailableCallEndpointsChanged(callId, List.of(SPEAKER));
                cb.onMuteStateChanged(callId, false);
            } catch (RemoteException e) { state(c, Connection.STATE_DISCONNECTED); }
        });
    }
    private static Bundle error(String msg, int code) {
        Bundle b = new Bundle();
        b.putParcelable(CallException.TRANSACTION_EXCEPTION_KEY, new CallException(msg, code));
        return b;
    }
    /** ICallControl of the transactional calls (one per call, as TransactionalServiceWrapper's for its calls). */
    final class Control extends ICallControl.Stub {
        @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
        }
        private Call call(String id, ResultReceiver rr) {
            Call c;
            synchronized (Telecom.this) { c = calls.get(id); }
            if (c == null || c.uid != Binder.getCallingUid()) {
                rr.send(CallException.CODE_CALL_IS_NOT_BEING_TRACKED, error("Telecom is not tracking callId=" + id, CallException.CODE_CALL_IS_NOT_BEING_TRACKED));
                return null;
            }
            return c;
        }
        private void to(String id, ResultReceiver rr, int s, int... from) {
            Call c = call(id, rr);
            if (c == null) return;
            boolean ok = from.length == 0;
            for (int f : from) ok |= c.state == f;
            if (!ok) { rr.send(CallException.CODE_ERROR_UNKNOWN, error("call " + id + " is " + Connection.stateToString(c.state), CallException.CODE_ERROR_UNKNOWN)); return; }
            if (s == Connection.STATE_ACTIVE && !holdOthers(c)) { rr.send(CallException.CODE_CANNOT_HOLD_CURRENT_ACTIVE_CALL, error("Cannot hold the active call", CallException.CODE_CANNOT_HOLD_CURRENT_ACTIVE_CALL)); return; }
            state(c, s);
            rr.send(TelecomManager.TELECOM_TRANSACTION_SUCCESS, null);
        }
        public void setActive(String id, ResultReceiver rr) { to(id, rr, Connection.STATE_ACTIVE, Connection.STATE_DIALING, Connection.STATE_HOLDING, Connection.STATE_ACTIVE); }
        public void answer(int video, String id, ResultReceiver rr) { to(id, rr, Connection.STATE_ACTIVE, Connection.STATE_RINGING); }
        /** A call without SUPPORTS_SET_INACTIVE cannot be held. */
        public void setInactive(String id, ResultReceiver rr) {
            Call c = call(id, rr);
            if (c == null) return;
            if ((c.caps & CallAttributes.SUPPORTS_SET_INACTIVE) == 0) { rr.send(CallException.CODE_CANNOT_HOLD_CURRENT_ACTIVE_CALL, error("call does not support hold", CallException.CODE_CANNOT_HOLD_CURRENT_ACTIVE_CALL)); return; }
            to(id, rr, Connection.STATE_HOLDING, Connection.STATE_ACTIVE, Connection.STATE_HOLDING);
        }
        public void disconnect(String id, DisconnectCause cause, ResultReceiver rr) {
            Call c = call(id, rr);
            if (c == null) return;
            c.cause = cause;
            state(c, Connection.STATE_DISCONNECTED);
            rr.send(TelecomManager.TELECOM_TRANSACTION_SUCCESS, null);
        }
        /** No call streaming app (the CallStreamingService of the dialer role): not possible. */
        public void startCallStreaming(String id, ResultReceiver rr) {
            if (call(id, rr) != null) rr.send(CallException.CODE_ERROR_UNKNOWN, error("No call streaming service", CallException.CODE_ERROR_UNKNOWN));
        }
        public void requestCallEndpointChange(CallEndpoint e, ResultReceiver rr) {
            if (SPEAKER.equals(e)) rr.send(CallEndpoint.ENDPOINT_OPERATION_SUCCESS, null);
            else rr.send(CallEndpoint.ENDPOINT_OPERATION_FAILED, endpointError());
        }
        public void setMuteState(boolean muted, ResultReceiver rr) {
            List<Call> mine = new ArrayList<>();
            synchronized (Telecom.this) { for (Call c : calls.values()) if (c.uid == Binder.getCallingUid() && c.cb != null) { c.muted = muted; mine.add(c); } }
            rr.send(TelecomManager.TELECOM_TRANSACTION_SUCCESS, null);
            for (Call c : mine) try { c.cb.onMuteStateChanged(c.id, muted); } catch (RemoteException e) { }
            inCall.muted(muted);
        }
        /** To the in-call service (onConnectionEvent). */
        public void sendEvent(String id, String event, Bundle extras) {
            Call c;
            synchronized (Telecom.this) { c = calls.get(id); }
            if (c != null && c.uid == Binder.getCallingUid()) inCall.event(c, event, extras);
        }
        /** Video only if the account supports video calling. */
        public void requestVideoState(int video, String id, ResultReceiver rr) {
            Call c = call(id, rr);
            if (c == null) return;
            PhoneAccount a = account(c.h);
            if (!android.telecom.VideoProfile.isAudioOnly(video) && (a == null || !a.hasCapabilities(PhoneAccount.CAPABILITY_SUPPORTS_VIDEO_CALLING))) {
                rr.send(CallException.CODE_ERROR_UNKNOWN, error("Video calling is not supported by the target account", CallException.CODE_ERROR_UNKNOWN));
                return;
            }
            c.videoState = video;
            rr.send(TelecomManager.TELECOM_TRANSACTION_SUCCESS, null);
            try { c.cb.onVideoStateChanged(id, video); } catch (RemoteException e) { }
            inCall.update(c);
        }
    }

    // ---- in-call service (InCallController, InCallAdapter)
    /** ParcelableCallUtils: a connection's capabilities and properties as the in-call service's Call.Details has them. */
    static final class ParcelableCallCaps {
        private static final int[] CAPABILITIES = {
                Connection.CAPABILITY_HOLD, android.telecom.Call.Details.CAPABILITY_HOLD,
                Connection.CAPABILITY_SUPPORT_HOLD, android.telecom.Call.Details.CAPABILITY_SUPPORT_HOLD,
                Connection.CAPABILITY_MERGE_CONFERENCE, android.telecom.Call.Details.CAPABILITY_MERGE_CONFERENCE,
                Connection.CAPABILITY_SWAP_CONFERENCE, android.telecom.Call.Details.CAPABILITY_SWAP_CONFERENCE,
                Connection.CAPABILITY_RESPOND_VIA_TEXT, android.telecom.Call.Details.CAPABILITY_RESPOND_VIA_TEXT,
                Connection.CAPABILITY_MUTE, android.telecom.Call.Details.CAPABILITY_MUTE,
                Connection.CAPABILITY_MANAGE_CONFERENCE, android.telecom.Call.Details.CAPABILITY_MANAGE_CONFERENCE,
                Connection.CAPABILITY_SUPPORTS_VT_LOCAL_RX, android.telecom.Call.Details.CAPABILITY_SUPPORTS_VT_LOCAL_RX,
                Connection.CAPABILITY_SUPPORTS_VT_LOCAL_TX, android.telecom.Call.Details.CAPABILITY_SUPPORTS_VT_LOCAL_TX,
                Connection.CAPABILITY_SUPPORTS_VT_LOCAL_BIDIRECTIONAL, android.telecom.Call.Details.CAPABILITY_SUPPORTS_VT_LOCAL_BIDIRECTIONAL,
                Connection.CAPABILITY_SUPPORTS_VT_REMOTE_RX, android.telecom.Call.Details.CAPABILITY_SUPPORTS_VT_REMOTE_RX,
                Connection.CAPABILITY_SUPPORTS_VT_REMOTE_TX, android.telecom.Call.Details.CAPABILITY_SUPPORTS_VT_REMOTE_TX,
                Connection.CAPABILITY_SUPPORTS_VT_REMOTE_BIDIRECTIONAL, android.telecom.Call.Details.CAPABILITY_SUPPORTS_VT_REMOTE_BIDIRECTIONAL,
                Connection.CAPABILITY_SEPARATE_FROM_CONFERENCE, android.telecom.Call.Details.CAPABILITY_SEPARATE_FROM_CONFERENCE,
                Connection.CAPABILITY_DISCONNECT_FROM_CONFERENCE, android.telecom.Call.Details.CAPABILITY_DISCONNECT_FROM_CONFERENCE,
                Connection.CAPABILITY_CAN_UPGRADE_TO_VIDEO, android.telecom.Call.Details.CAPABILITY_CAN_UPGRADE_TO_VIDEO,
                Connection.CAPABILITY_CAN_PAUSE_VIDEO, android.telecom.Call.Details.CAPABILITY_CAN_PAUSE_VIDEO,
                Connection.CAPABILITY_CAN_SEND_RESPONSE_VIA_CONNECTION, android.telecom.Call.Details.CAPABILITY_CAN_SEND_RESPONSE_VIA_CONNECTION,
                Connection.CAPABILITY_CANNOT_DOWNGRADE_VIDEO_TO_AUDIO, android.telecom.Call.Details.CAPABILITY_CANNOT_DOWNGRADE_VIDEO_TO_AUDIO,
                Connection.CAPABILITY_CAN_PULL_CALL, android.telecom.Call.Details.CAPABILITY_CAN_PULL_CALL,
                Connection.CAPABILITY_SUPPORT_DEFLECT, android.telecom.Call.Details.CAPABILITY_SUPPORT_DEFLECT,
                Connection.CAPABILITY_ADD_PARTICIPANT, android.telecom.Call.Details.CAPABILITY_ADD_PARTICIPANT,
                Connection.CAPABILITY_TRANSFER, android.telecom.Call.Details.CAPABILITY_TRANSFER,
                Connection.CAPABILITY_TRANSFER_CONSULTATIVE, android.telecom.Call.Details.CAPABILITY_TRANSFER_CONSULTATIVE,
                Connection.CAPABILITY_REMOTE_PARTY_SUPPORTS_RTT, android.telecom.Call.Details.CAPABILITY_REMOTE_PARTY_SUPPORTS_RTT};
        private static final int[] PROPERTIES = {
                Connection.PROPERTY_HIGH_DEF_AUDIO, android.telecom.Call.Details.PROPERTY_HIGH_DEF_AUDIO,
                Connection.PROPERTY_WIFI, android.telecom.Call.Details.PROPERTY_WIFI,
                Connection.PROPERTY_GENERIC_CONFERENCE, android.telecom.Call.Details.PROPERTY_GENERIC_CONFERENCE,
                Connection.PROPERTY_EMERGENCY_CALLBACK_MODE, android.telecom.Call.Details.PROPERTY_EMERGENCY_CALLBACK_MODE,
                Connection.PROPERTY_IS_EXTERNAL_CALL, android.telecom.Call.Details.PROPERTY_IS_EXTERNAL_CALL,
                Connection.PROPERTY_HAS_CDMA_VOICE_PRIVACY, android.telecom.Call.Details.PROPERTY_HAS_CDMA_VOICE_PRIVACY,
                Connection.PROPERTY_SELF_MANAGED, android.telecom.Call.Details.PROPERTY_SELF_MANAGED,
                Connection.PROPERTY_ASSISTED_DIALING, android.telecom.Call.Details.PROPERTY_ASSISTED_DIALING,
                Connection.PROPERTY_IS_RTT, android.telecom.Call.Details.PROPERTY_RTT,
                Connection.PROPERTY_NETWORK_IDENTIFIED_EMERGENCY_CALL, android.telecom.Call.Details.PROPERTY_NETWORK_IDENTIFIED_EMERGENCY_CALL,
                Connection.PROPERTY_IS_ADHOC_CONFERENCE, android.telecom.Call.Details.PROPERTY_IS_ADHOC_CONFERENCE,
                Connection.PROPERTY_CROSS_SIM, android.telecom.Call.Details.PROPERTY_CROSS_SIM,
                Connection.PROPERTY_REMOTELY_HOSTED, android.telecom.Call.Details.PROPERTY_REMOTELY_HOSTED};
        private static int convert(int[] map, int v) { int r = 0; for (int i = 0; i < map.length; i += 2) if ((v & map[i]) == map[i]) r |= map[i + 1]; return r; }
        static int capabilities(int v) { return convert(CAPABILITIES, v); }
        static int properties(int v) { return convert(PROPERTIES, v); }
    }
    /** Call.Details of a call (ParcelableCallUtils): self-managed (and transactional); a connection's capabilities and
     *  properties as Connection.toCallCapabilities/Properties convert them, mute, the one route; conference and children. */
    private android.telecom.ParcelableCall parcel(Call c) {
        int caps, props = managed(c) ? 0 : android.telecom.Call.Details.PROPERTY_SELF_MANAGED;
        if (c.cb != null) {
            caps = android.telecom.Call.Details.CAPABILITY_MUTE
                    | ((c.caps & CallAttributes.SUPPORTS_SET_INACTIVE) != 0 ? android.telecom.Call.Details.CAPABILITY_HOLD | android.telecom.Call.Details.CAPABILITY_SUPPORT_HOLD : 0);
            props |= android.telecom.Call.Details.PROPERTY_IS_TRANSACTIONAL;
        } else {
            caps = ParcelableCallCaps.capabilities(c.caps) | android.telecom.Call.Details.CAPABILITY_MUTE;
            props |= ParcelableCallCaps.properties(c.props) | (c.conference ? android.telecom.Call.Details.PROPERTY_CONFERENCE : 0);
        }
        List<String> children = new ArrayList<>();
        synchronized (this) { for (Call x : calls.values()) if (c.id.equals(x.parent)) children.add(x.id); }
        int state;
        switch (c.processing ? -1 : c.state) {
            case -1: state = android.telecom.Call.STATE_AUDIO_PROCESSING; break;
            case Connection.STATE_PULLING_CALL: state = android.telecom.Call.STATE_PULLING_CALL; break;
            case Connection.STATE_RINGING: state = android.telecom.Call.STATE_RINGING; break;
            case Connection.STATE_DIALING: state = android.telecom.Call.STATE_DIALING; break;
            case Connection.STATE_ACTIVE: state = android.telecom.Call.STATE_ACTIVE; break;
            case Connection.STATE_HOLDING: state = android.telecom.Call.STATE_HOLDING; break;
            case Connection.STATE_DISCONNECTED: state = android.telecom.Call.STATE_DISCONNECTED; break;
            default: state = android.telecom.Call.STATE_NEW;
        }
        return new android.telecom.ParcelableCall.ParcelableCallBuilder().setId(c.id).setState(state)
                .setDisconnectCause(c.cause != null ? c.cause : new DisconnectCause(DisconnectCause.UNKNOWN))
                .setCapabilities(caps).setProperties(props).setSupportedAudioRoutes(CallAudioState.ROUTE_SPEAKER)
                .setConnectTimeMillis(c.connected).setCreationTimeMillis(c.created)
                .setHandle(c.address).setHandlePresentation(TelecomManager.PRESENTATION_ALLOWED).setGatewayInfo(c.gateway)
                .setCallerDisplayName(c.name == null ? null : c.name.toString()).setCallerDisplayNamePresentation(TelecomManager.PRESENTATION_ALLOWED)
                .setAccountHandle(c.h).setVideoState(c.videoState)
                .setCallDirection(c.incoming ? android.telecom.Call.Details.DIRECTION_INCOMING : android.telecom.Call.Details.DIRECTION_OUTGOING)
                .setParentCallId(c.parent).setChildCallIds(children).setConferenceableCallIds(c.conferenceable).setIntentExtras(new Bundle()).setExtras(new Bundle(c.extras))
                .setStatusHints(c.hints).setVideoCallProvider(c.video).setIsVideoCallProviderChanged(c.video != null)
                .setRttCall(adapter.rttCall(c)).setIsRttCallChanged(true)
                .setAssociatedUser(UserHandle.getUserHandleForUid(c.uid)).createParcelableCall();
    }
    /**
     * InCallController: the UI (the car mode app's while one is in car mode, else the default dialer's) and the non-UI
     * in-call services (CONTROL_INCALL_EXPERIENCE or MANAGE_ONGOING_CALLS, and the call companion apps), each an InCall.
     */
    final class InCalls {
        final InCall ui = new InCall(null);
        private final Map<ComponentName, InCall> others = new LinkedHashMap<>();
        private final Set<String> seen = new HashSet<>();
        /** A call new to them: the non-UI services as they are now (updateNonUiInCallServices); ones that do not qualify
         *  any more are dropped when they are not bound. */
        void update(Call c) {
            List<InCall> l;
            synchronized (this) {
                if (c.state != Connection.STATE_NEW && seen.add(c.id)) {
                    Set<ComponentName> want = nonUi();
                    others.values().removeIf(i -> !want.contains(i.fixed) && !i.bound);
                    for (ComponentName cn : want) others.computeIfAbsent(cn, InCall::new);
                }
                if (c.state == Connection.STATE_DISCONNECTED) seen.remove(c.id);
                l = new ArrayList<>(others.values());
            }
            ui.update(c);
            for (InCall i : l) i.update(c);
        }
        private synchronized List<InCall> all() { List<InCall> l = new ArrayList<>(others.values()); l.add(0, ui); return l; }
        synchronized boolean nonUiBound(String pkg) {
            for (InCall i : others.values()) if (i.bound && i.fixed.getPackageName().contains(pkg)) return true;
            return false;
        }
        void muted(boolean m) { for (InCall i : all()) i.muted(m); }
        void foreground(boolean pad) { ui.foreground(pad); }
        void postDialWait(Call c, String remaining) { for (InCall i : all()) i.postDialWait(c, remaining); }
        void rttFailed(Call c, int reason) { for (InCall i : all()) i.rttFailed(c, reason); }
        void rttRequest(Call c) { for (InCall i : all()) i.rttRequest(c); }
        void handoverFailed(Call c) { for (InCall i : all()) i.handoverFailed(c); }
        void event(Call c, String event, Bundle extras) { for (InCall i : all()) i.event(c, event, extras); }
    }
    /** InCallController.getInCallServiceType's non-UI services (NON_UI and COMPANION: RoleManagerAdapterImpl's call
     *  companion apps are only the shell's test overrides). */
    private Set<ComponentName> nonUi() {
        Set<ComponentName> r = new LinkedHashSet<>();
        long t = Binder.clearCallingIdentity();
        try {
            Set<String> companions;
            synchronized (this) { companions = new HashSet<>(testCompanions); }
            Intent i = new Intent(android.telecom.InCallService.SERVICE_INTERFACE);
            for (Object o : Broker.pm.queryIntentServices(i, null, PackageManager.GET_META_DATA, 0).getList()) {
                android.content.pm.ServiceInfo si = ((android.content.pm.ResolveInfo) o).serviceInfo;
                if (!Manifest.permission.BIND_INCALL_SERVICE.equals(si.permission)) continue;
                Bundle m = si.metaData;
                boolean ui = m != null && m.getBoolean(TelecomManager.METADATA_IN_CALL_SERVICE_UI), car = m != null && m.getBoolean(TelecomManager.METADATA_IN_CALL_SERVICE_CAR_MODE_UI);
                if (companions.contains(si.packageName) || !ui && !car && (controls(si) || managesOngoingCalls(si))) r.add(new ComponentName(si.packageName, si.name));
            }
        } finally { Binder.restoreCallingIdentity(t); }
        return r;
    }
    private static boolean controls(android.content.pm.ServiceInfo si) {
        return Am.checkComponentPermission(Manifest.permission.CONTROL_INCALL_EXPERIENCE, -1, si.applicationInfo.uid, 0, -1, true) == PackageManager.PERMISSION_GRANTED;
    }
    /** isAppOpsPermittedManageOngoingCalls */
    private static boolean managesOngoingCalls(android.content.pm.ServiceInfo si) {
        return Am.checkComponentPermission(Manifest.permission.MANAGE_ONGOING_CALLS, -1, si.applicationInfo.uid, 0, -1, true) == PackageManager.PERMISSION_GRANTED
                && Broker.appOps.checkOperation(AppOpsManager.OP_MANAGE_ONGOING_CALLS, si.applicationInfo.uid, si.packageName) == AppOpsManager.MODE_ALLOWED;
    }
    /** The car mode UI: the in-call service of the package in car mode with the highest priority that claims
     *  IN_CALL_SERVICE_CAR_MODE_UI and holds CONTROL_INCALL_EXPERIENCE, or null. */
    private android.content.pm.ServiceInfo carModeUi() {
        String pkg = carModePackage();
        if (pkg == null) return null;
        Intent i = new Intent(android.telecom.InCallService.SERVICE_INTERFACE).setPackage(pkg);
        for (Object o : Broker.pm.queryIntentServices(i, null, PackageManager.GET_META_DATA, 0).getList()) {
            android.content.pm.ServiceInfo si = ((android.content.pm.ResolveInfo) o).serviceInfo;
            if (Manifest.permission.BIND_INCALL_SERVICE.equals(si.permission) && si.metaData != null
                    && si.metaData.getBoolean(TelecomManager.METADATA_IN_CALL_SERVICE_CAR_MODE_UI) && controls(si)) return si;
        }
        return null;
    }
    /**
     * One in-call service (InCallServiceBindingConnection): fixed, a non-UI one; null, the UI (the car mode UI, else the
     * default dialer's InCallService with IN_CALL_SERVICE_UI). BIND_INCALL_SERVICE; self-managed calls only with
     * INCLUDE_SELF_MANAGED_CALLS. It is bound with the first call, gets the calls (addCall, updateCall), the audio state,
     * the endpoint and the mute state, and is unbound 2 s after the last call is gone (getCallRemoveUnbindInCallServicesDelay).
     */
    final class InCall extends android.app.IServiceConnection.Stub {
        final ComponentName fixed;
        InCall(ComponentName fixed) { this.fixed = fixed; }
        private com.android.internal.telecom.IInCallService s;
        private boolean bound, self;   // self: the service asks for self-managed calls too
        private final Set<String> shown = new HashSet<>();
        private java.util.concurrent.ScheduledFuture<?> unbinding;

        synchronized void update(Call c) {
            if (c.state == Connection.STATE_NEW) return;
            if (!bound && c.state != Connection.STATE_DISCONNECTED) bound = bind(managed(c));
            if (!bound || !managed(c) && !self) return;
            if (s != null) send(c);
            if (live().isEmpty() && unbinding == null) unbinding = Scheduling.TIMER.schedule(this::idle, 2, java.util.concurrent.TimeUnit.SECONDS);
            else if (!live().isEmpty() && unbinding != null) { unbinding.cancel(false); unbinding = null; }
        }
        private List<Call> live() {
            synchronized (Telecom.this) { List<Call> l = new ArrayList<>(); for (Call c : calls.values()) if (c.state != Connection.STATE_NEW && (managed(c) || self)) l.add(c); return l; }
        }
        private void send(Call c) {
            boolean gone = c.state == Connection.STATE_DISCONNECTED;
            try {
                if (shown.add(c.id)) { if (!gone) s.addCall(parcel(c)); else shown.remove(c.id); }
                else { s.updateCall(parcel(c)); if (gone) shown.remove(c.id); }
            } catch (RemoteException e) { D.log("broker: telecom: in-call service: " + e); }
        }
        /** managed: for a managed call, else only a service that asks for self-managed calls. */
        private boolean bind(boolean managed) {
            long t = Binder.clearCallingIdentity();
            try {
                for (android.content.pm.ServiceInfo si : candidates()) {
                    boolean wantsSelf = si.metaData != null && si.metaData.getBoolean(TelecomManager.METADATA_INCLUDE_SELF_MANAGED_CALLS);
                    if (!managed && !wantsSelf) continue;
                    self = wantsSelf;
                    Intent i = new Intent(android.telecom.InCallService.SERVICE_INTERFACE).setComponent(new ComponentName(si.packageName, si.name));
                    int b = ActiveServices.bind(i, null, this, Context.BIND_AUTO_CREATE | Context.BIND_FOREGROUND_SERVICE | Context.BIND_ALLOW_BACKGROUND_ACTIVITY_STARTS,
                            null, "android", android.os.Process.SYSTEM_UID, android.os.Process.myPid());
                    D.log("broker: telecom: in-call service " + si.packageName + "/" + si.name + (b == 1 ? " bound" : " not bound (" + b + ")"));
                    return b == 1;
                }
                return false;
            } finally { Binder.restoreCallingIdentity(t); }
        }
        /** The service to bind: the fixed one, the car mode UI, else the default dialer's UI services. */
        private List<android.content.pm.ServiceInfo> candidates() {
            List<android.content.pm.ServiceInfo> l = new ArrayList<>();
            android.content.pm.ServiceInfo car = fixed == null ? carModeUi() : null;
            if (car != null) return List.of(car);
            String pkg = fixed != null ? fixed.getPackageName() : dialer();
            if (pkg == null) return l;
            Intent i = new Intent(android.telecom.InCallService.SERVICE_INTERFACE).setPackage(pkg);
            for (Object o : Broker.pm.queryIntentServices(i, null, PackageManager.GET_META_DATA, 0).getList()) {
                android.content.pm.ServiceInfo si = ((android.content.pm.ResolveInfo) o).serviceInfo;
                if (!Manifest.permission.BIND_INCALL_SERVICE.equals(si.permission)) continue;
                if (fixed != null ? fixed.getClassName().equals(si.name) : si.metaData != null && si.metaData.getBoolean(TelecomManager.METADATA_IN_CALL_SERVICE_UI)) l.add(si);
            }
            return l;
        }
        /** Another UI (car mode changed): the old one is unbound, the new one bound with the calls there are. */
        void rebind() {
            List<Call> l;
            synchronized (this) {
                if (unbinding != null) { unbinding.cancel(false); unbinding = null; }
                if (bound) {
                    bound = false; s = null; shown.clear();
                    long t = Binder.clearCallingIdentity();
                    try { ActiveServices.unbind(this); } finally { Binder.restoreCallingIdentity(t); }
                }
                synchronized (Telecom.this) { l = new ArrayList<>(calls.values()); }
            }
            for (Call c : l) update(c);
        }
        /** onConnected: the adapter, then the calls and the state of the audio. */
        public synchronized void connected(ComponentName name, IBinder service, android.app.IBinderSession session, boolean dead) {
            if (service == null || !bound) return;
            s = com.android.internal.telecom.IInCallService.Stub.asInterface(service);
            try {
                s.setInCallAdapter(adapter);
                boolean muted = false;
                for (Call c : live()) { send(c); muted |= c.muted; }
                s.onCallAudioStateChanged(new CallAudioState(muted, CallAudioState.ROUTE_SPEAKER, CallAudioState.ROUTE_SPEAKER));
                s.onCanAddCallChanged(true);
                s.onCallEndpointChanged(SPEAKER);
                s.onAvailableCallEndpointsChanged(List.of(SPEAKER));
            } catch (RemoteException e) { D.log("broker: telecom: in-call service: " + e); }
        }
        private synchronized void idle() {
            unbinding = null;
            if (!bound || !live().isEmpty()) return;
            bound = false; s = null; shown.clear();
            long t = Binder.clearCallingIdentity();
            try { ActiveServices.unbind(this); } finally { Binder.restoreCallingIdentity(t); }
        }
        synchronized void muted(boolean m) {
            if (s != null) try { s.onMuteStateChanged(m); } catch (RemoteException e) { }
        }
        /** The in-call UI to the front (its activity is the dialer's), if it shows calls. */
        synchronized void foreground(boolean pad) {
            if (s != null && !shown.isEmpty()) try { s.bringToForeground(pad); } catch (RemoteException e) { }
        }
        synchronized void postDialWait(Call c, String remaining) {
            if (s != null && shown.contains(c.id)) try { s.setPostDialWait(c.id, remaining); } catch (RemoteException e) { }
        }
        synchronized void rttFailed(Call c, int reason) {
            if (s != null && shown.contains(c.id)) try { s.onRttInitiationFailure(c.id, reason); } catch (RemoteException e) { }
        }
        private int rttRequests;
        synchronized void rttRequest(Call c) {
            if (s != null && shown.contains(c.id)) try { s.onRttUpgradeRequest(c.id, ++rttRequests); } catch (RemoteException e) { }
        }
        synchronized void handoverFailed(Call c) {
            if (c != null && s != null && shown.contains(c.id)) try { s.onHandoverFailed(c.id, android.telecom.Call.Callback.HANDOVER_FAILURE_NOT_SUPPORTED); } catch (RemoteException e) { }
        }
        synchronized void event(Call c, String event, Bundle extras) {
            if (s != null && shown.contains(c.id)) try { s.onConnectionEvent(c.id, event, extras); } catch (RemoteException e) { }
        }
    }
    /** InCallAdapter: the in-call service's requests. A transactional call's app is asked first (CallControlCallback). */
    private final InCallAdapter adapter = new InCallAdapter();
    final class InCallAdapter extends com.android.internal.telecom.IInCallAdapter.Stub {
        @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
        }
        private Call call(String id) { synchronized (Telecom.this) { return calls.get(id); } }
        public void answerCall(String id, int video) throws RemoteException {
            Call c = call(id);
            if (c == null || c.state != Connection.STATE_RINGING) return;
            if (c.cs != null && c.cs.s != null) { c.cs.s.answerVideo(id, video, null); return; }
            if (c.cb == null) return;
            if (holdOthers(c) && ask(rr -> c.cb.onAnswer(id, video, rr)) == TelecomManager.TELECOM_TRANSACTION_SUCCESS) { c.videoState = video; state(c, Connection.STATE_ACTIVE); }
            else { c.cause = new DisconnectCause(DisconnectCause.ERROR); state(c, Connection.STATE_DISCONNECTED); }   // the answer failed: the call is gone
        }
        public void rejectCall(String id, boolean withMessage, String message) throws RemoteException { end(call(id), DisconnectCause.REJECTED); }
        public void rejectCallWithReason(String id, int reason) throws RemoteException { end(call(id), DisconnectCause.REJECTED); }
        public void disconnectCall(String id) throws RemoteException { end(call(id), DisconnectCause.LOCAL); }
        private void end(Call c, int code) throws RemoteException {
            if (c == null) return;
            DisconnectCause cause = new DisconnectCause(code);
            if (c.cs != null && c.cs.s != null) {
                if (code == DisconnectCause.REJECTED) c.cs.s.reject(c.id, null); else c.cs.s.disconnect(c.id, null);
                return;
            }
            if (c.cb == null) return;
            ask(rr -> c.cb.onDisconnect(c.id, cause, rr));
            c.cause = cause;
            state(c, Connection.STATE_DISCONNECTED);
        }
        public void holdCall(String id) throws RemoteException {
            Call c = call(id);
            if (c == null || c.state != Connection.STATE_ACTIVE) return;
            if (c.cs != null && c.cs.s != null) c.cs.s.hold(id, null);
            else if (c.cb != null && ask(rr -> c.cb.onSetInactive(id, rr)) == TelecomManager.TELECOM_TRANSACTION_SUCCESS) state(c, Connection.STATE_HOLDING);
        }
        public void unholdCall(String id) throws RemoteException {
            Call c = call(id);
            if (c == null || c.state != Connection.STATE_HOLDING) return;
            if (c.cs != null && c.cs.s != null) c.cs.s.unhold(id, null);
            else if (c.cb != null && holdOthers(c) && ask(rr -> c.cb.onSetActive(id, rr)) == TelecomManager.TELECOM_TRANSACTION_SUCCESS) state(c, Connection.STATE_ACTIVE);
        }
        public void mute(boolean m) {
            List<Call> l;
            synchronized (Telecom.this) { l = new ArrayList<>(calls.values()); }
            for (Call c : l) {
                c.muted = m;
                try {
                    if (c.cb != null) c.cb.onMuteStateChanged(c.id, m);
                    else if (c.cs != null && c.cs.s != null) c.cs.s.onMuteStateChanged(c.id, m, null);
                } catch (RemoteException e) { }
            }
            inCall.muted(m);
        }
        /** One route, the desktop's speaker: every call hears its audio state again (CallAudioRouteController keeps it). */
        public void setAudioRoute(int route, String bluetoothAddress) {
            List<Call> l;
            synchronized (Telecom.this) { l = new ArrayList<>(calls.values()); }
            for (Call c : l) if (c.cs != null && c.cs.s != null) try { c.cs.audio(c); } catch (RemoteException e) { }
        }
        /** The ConnectionService of a call that has one (Call.java: a transactional call ignores these requests). */
        private IConnectionService cs(String id) { Call c = call(id); return c == null || c.cs == null ? null : c.cs.s; }
        public void conference(String id, String other) throws RemoteException { IConnectionService s = cs(id); if (s != null && cs(other) == s) s.conference(id, other, null); }
        public void splitFromConference(String id) throws RemoteException { IConnectionService s = cs(id); if (s != null) s.splitFromConference(id, null); }
        public void mergeConference(String id) throws RemoteException { IConnectionService s = cs(id); if (s != null) s.mergeConference(id, null); }
        public void swapConference(String id) throws RemoteException { IConnectionService s = cs(id); if (s != null) s.swapConference(id, null); }
        public void addConferenceParticipants(String id, List<Uri> who) throws RemoteException { IConnectionService s = cs(id); if (s != null) s.addConferenceParticipants(id, who, null); }
        /** Only a ringing call can be deflected. */
        public void deflectCall(String id, Uri to) throws RemoteException { Call c = call(id); IConnectionService s = cs(id); if (s != null && c.state == Connection.STATE_RINGING) s.deflect(id, to, null); }
        public void postDialContinue(String id, boolean go) throws RemoteException { IConnectionService s = cs(id); if (s != null) s.onPostDialContinue(id, go, null); }
        /** Only an external call that can be pulled. */
        public void pullExternalCall(String id) throws RemoteException {
            Call c = call(id); IConnectionService s = cs(id);
            if (s != null && (c.props & Connection.PROPERTY_IS_EXTERNAL_CALL) != 0 && (c.caps & Connection.CAPABILITY_CAN_PULL_CALL) != 0) s.pullExternalCall(id, null);
        }
        /** Extras from the in-call service go to the connection (Call.putInCallServiceExtras). */
        public void putExtras(String id, Bundle b) throws RemoteException {
            Call c = call(id); IConnectionService s = cs(id);
            if (s == null || b == null) return;
            c.extras.putAll(b);
            s.onExtrasChanged(id, new Bundle(c.extras), null);
        }
        public void removeExtras(String id, List<String> keys) throws RemoteException {
            Call c = call(id); IConnectionService s = cs(id);
            if (s == null || keys == null) return;
            for (String k : keys) c.extras.remove(k);
            s.onExtrasChanged(id, new Bundle(c.extras), null);
        }
        /** RTT (Call.sendRttRequest, handleRttRequestResponse, stopRtt): text streams between the in-call service and the
         *  connection over two pipes; a transactional call has none. */
        private final Map<String, android.os.ParcelFileDescriptor[][]> rtt = new HashMap<>();
        private synchronized android.os.ParcelFileDescriptor[][] streams(String id) throws RemoteException {
            android.os.ParcelFileDescriptor[][] p = rtt.get(id);
            if (p == null) {
                try { p = new android.os.ParcelFileDescriptor[][] {android.os.ParcelFileDescriptor.createReliablePipe(), android.os.ParcelFileDescriptor.createReliablePipe()}; }
                catch (java.io.IOException e) { throw new RemoteException(e.toString()); }
                rtt.put(id, p);
            }
            return p;
        }
        public void sendRttRequest(String id) throws RemoteException {
            IConnectionService s = cs(id);
            if (s == null) return;
            android.os.ParcelFileDescriptor[][] p = streams(id);
            s.startRtt(id, p[0][0], p[1][1], null);   // in-call -> connection: read end; connection -> in-call: write end
        }
        public void respondToRttRequest(String id, int request, boolean accept) throws RemoteException {
            IConnectionService s = cs(id);
            if (s == null) return;
            if (!accept) { s.respondToRttUpgradeRequest(id, null, null, null); return; }
            android.os.ParcelFileDescriptor[][] p = streams(id);
            s.respondToRttUpgradeRequest(id, p[0][0], p[1][1], null);
        }
        public void stopRtt(String id) throws RemoteException {
            IConnectionService s = cs(id);
            synchronized (this) { rtt.remove(id); }
            if (s != null) s.stopRtt(id, null);
            Call c = call(id);
            if (c != null) { c.props &= ~Connection.PROPERTY_IS_RTT; inCall.update(c); }
        }
        /** The RTT mode is the in-call service's own setting of the call (Call.setRttMode). */
        public void setRttMode(String id, int mode) { Call c = call(id); if (c != null) c.rttMode = mode; }
        /** Telecom asks for an account only for a managed call without one (STATE_SELECT_PHONE_ACCOUNT); self-managed calls
         *  have theirs. */
        public void phoneAccountSelected(String id, PhoneAccountHandle h, boolean setDefault) {}
        /** Handover between apps (CallsManager.requestHandover) is not built: the in-call service hears that it failed. */
        public void handoverTo(String id, PhoneAccountHandle to, int video, Bundle extras) throws RemoteException { inCall.handoverFailed(call(id)); }
        synchronized void dropRtt(String id) { rtt.remove(id); }
        /** The in-call side of a call's RTT streams (ParcelableRttCall), if there are any. */
        synchronized android.telecom.ParcelableRttCall rttCall(Call c) {
            android.os.ParcelFileDescriptor[][] p = rtt.get(c.id);
            return p == null || (c.props & Connection.PROPERTY_IS_RTT) == 0 ? null : new android.telecom.ParcelableRttCall(c.rttMode, p[0][1], p[1][0]);
        }
        public void playDtmfTone(String id, char digit) throws RemoteException { IConnectionService s = cs(id); if (s != null) s.playDtmfTone(id, digit, null); }
        public void stopDtmfTone(String id) throws RemoteException { IConnectionService s = cs(id); if (s != null) s.stopDtmfTone(id, null); }
        public void transferCall(String id, Uri to, boolean confirm) throws RemoteException { IConnectionService s = cs(id); if (s != null) s.transfer(id, to, confirm, null); }
        public void consultativeTransfer(String id, String other) throws RemoteException { IConnectionService s = cs(id); if (s != null && cs(other) == s) s.consultativeTransfer(id, other, null); }
        /** Background audio processing (call screening) needs CAPTURE_AUDIO_OUTPUT and MODIFY_AUDIO_ROUTING; it applies to
         *  managed calls, there are none. */
        public void enterBackgroundAudioProcessing(String id, int useCase) {
            enforce(Manifest.permission.CAPTURE_AUDIO_OUTPUT, null);
            enforce(Manifest.permission.MODIFY_AUDIO_ROUTING, null);
        }
        public void exitBackgroundAudioProcessing(String id, boolean ring) {
            enforce(Manifest.permission.CAPTURE_AUDIO_OUTPUT, null);
            enforce(Manifest.permission.MODIFY_AUDIO_ROUTING, null);
        }
        /** No proximity sensor wake lock on a desktop. */
        public void turnOnProximitySensor() {}
        public void turnOffProximitySensor(boolean screenOn) {}
        public void requestCallEndpointChange(CallEndpoint e, ResultReceiver rr) {
            if (SPEAKER.equals(e)) rr.send(CallEndpoint.ENDPOINT_OPERATION_SUCCESS, null);
            else rr.send(CallEndpoint.ENDPOINT_OPERATION_FAILED, endpointError());
        }
        public void sendCallEvent(String id, String event, int targetSdk, Bundle extras) throws RemoteException {
            Call c = call(id);
            if (c == null) return;
            if (c.cb != null) c.cb.onEvent(id, event, extras);
            else if (c.cs != null && c.cs.s != null) c.cs.s.sendCallEvent(id, event, extras, null);
        }
    }

    // ---- the call state of managed calls (CallsManager, TelephonyRegistry.notifyCallState), the call log, ringing
    /** CallsManager.getCallState: ringing if a managed call rings, off hook if one is up, else idle. */
    synchronized int callState() {
        int r = TelephonyManager.CALL_STATE_IDLE;
        for (Call c : calls.values()) {
            if (!managed(c) || c.state == Connection.STATE_DISCONNECTED || c.state == Connection.STATE_NEW) continue;
            if (c.state == Connection.STATE_RINGING) return TelephonyManager.CALL_STATE_RINGING;
            r = TelephonyManager.CALL_STATE_OFFHOOK;
        }
        return r;
    }
    private int toldState = TelephonyManager.CALL_STATE_IDLE;
    private final Ringer ringer = new Ringer();
    /** A managed call changed: the call state to the phone's listeners, the ringer, at its end the call log. */
    private void managedChanged(Call c) {
        int now = callState();
        String number = c.address == null ? "" : c.address.getSchemeSpecificPart();
        boolean changed;
        synchronized (this) { changed = now != toldState; toldState = now; }
        if (changed) Telephony.callState(now, number);
        ringer.ring(c);
        if (c.state == Connection.STATE_DISCONNECTED) CallLogs.log(c.incoming, c.address, c.h, c.created, c.connected, c.cause);
    }
    /** isInCall: any call but a self-managed one. */
    public boolean isInCall(String pkg, String feature) { Telephony.allowed(pkg, "isInCall", Telephony.READ); return callState() != TelephonyManager.CALL_STATE_IDLE; }
    public boolean isInManagedCall(String pkg, String feature) { Telephony.allowed(pkg, "isInManagedCall", Telephony.READ); return callState() != TelephonyManager.CALL_STATE_IDLE; }
    public boolean isRinging(String pkg) { return canReadPhoneState(pkg, "isRinging") && callState() == TelephonyManager.CALL_STATE_RINGING; }
    public int getCallState() { return callState(); }
    /** The caller's package, READ_PHONE_STATE from target SDK S on; self-managed calls make no call state. */
    public int getCallStateUsingPackage(String pkg, String feature) {
        callingPackage(pkg);
        if (Telephony.targetSdk() >= android.os.Build.VERSION_CODES.S && !canReadPhoneState(pkg, "getCallState"))
            throw new SecurityException("getCallState API requires READ_PHONE_STATE for API version 31+");
        return callState();
    }
    /** CallsManager.endCall: the ringing call is rejected, else the foreground (active, dialing or held) managed call ends. */
    public boolean endCall(String pkg) {
        if (!granted(Manifest.permission.ANSWER_PHONE_CALLS)) throw Telephony.denied("endCall", Manifest.permission.ANSWER_PHONE_CALLS);
        Call r = null;
        synchronized (this) {
            for (Call c : calls.values()) if (managed(c) && c.state == Connection.STATE_RINGING) { r = c; break; }
            if (r == null) for (Call c : calls.values()) if (managed(c) && c.parent == null && c.state != Connection.STATE_DISCONNECTED && c.state != Connection.STATE_NEW) { r = c; if (c.state == Connection.STATE_ACTIVE) break; }
        }
        if (r == null || r.cs == null || r.cs.s == null) return false;
        try { if (r.state == Connection.STATE_RINGING) r.cs.s.reject(r.id, null); else r.cs.s.disconnect(r.id, null); } catch (RemoteException e) { return false; }
        return true;
    }
    /** Ringer and MissedCallNotifierImpl as desktop notifications (org.freedesktop.Notifications): the ringing call with the
     *  desktop theme's incoming call sound, a missed call after it. */
    static final class Ringer {
        private String ringing; private int note;
        synchronized void ring(Call c) {
            if (!c.incoming) return;
            String who = c.name != null ? c.name.toString() : c.address != null ? c.address.getSchemeSpecificPart() : "";
            if (c.state == Connection.STATE_RINGING && ringing == null) {
                ringing = c.id;
                note = notify("Incoming call", who, 2, 0);
            } else if (c.id.equals(ringing) && c.state != Connection.STATE_RINGING) {
                ringing = null;
                boolean missed = c.state == Connection.STATE_DISCONNECTED && c.cause != null && c.cause.getCode() == DisconnectCause.MISSED;
                if (missed) notify("Missed call", who, 1, note);   // replaces the ringing one
                else if (note != 0) try { DesktopNotifications.gdbus(DesktopNotifications.DEST + ".CloseNotification", String.valueOf(note)); } catch (Exception e) { D.log("broker: telecom: " + e.getMessage()); }
                note = 0;
            }
        }
        private static int notify(String title, String who, int urgency, int replaces) {
            String hints = "{'sound-name': <'phone-incoming-call'>, 'urgency': <byte " + urgency + ">}";
            try {
                String out = DesktopNotifications.gdbus(DesktopNotifications.DEST + ".Notify", "'Phone'", String.valueOf(replaces), "'call-start'", DesktopNotifications.str(title), DesktopNotifications.str(who), "@as []", hints, "-1");
                java.util.regex.Matcher m = java.util.regex.Pattern.compile("uint32 (\\d+)").matcher(out);
                D.log("broker: telecom: desktop notification \"" + title + "\" " + who);
                return m.find() ? Integer.parseInt(m.group(1)) : 0;
            } catch (Exception e) { D.log("broker: telecom: no desktop notification: " + e.getMessage()); return 0; }
        }
    }
    /** TelecomServiceImpl.canReadPhoneState: privileged, the default dialer, or READ_PHONE_STATE with its app op. */
    private boolean canReadPhoneState(String pkg, String what) {
        if (granted(Telephony.PRIVILEGED) || pkg != null && pkg.equals(dialer())) return true;
        return Telephony.allowed(pkg, what, Telephony.READ);
    }
    /** enforcePermissionOrPrivilegedDialer: the default dialer, else the permission. */
    private void dialerOr(String p, String pkg) {
        if (pkg != null && pkg.equals(dialer())) { callingPackage(pkg); return; }
        enforce(p, null);
    }
    /** Nothing rings here (self-managed calls ring in their apps). */
    public void silenceRinger(String pkg) { dialerOr(Manifest.permission.MODIFY_PHONE_STATE, pkg); }
    /** InCallController.bringToForeground: only while there are calls the in-call service shows. */
    public void showInCallScreen(boolean pad, String pkg, String feature) { if (canReadPhoneState(pkg, "showInCallScreen")) inCall.foreground(pad); }
    /** MissedCallNotifier: no managed calls, no missed call notification. */
    public void cancelMissedCallsNotification(String pkg) { dialerOr(Manifest.permission.MODIFY_PHONE_STATE, pkg); }
    public boolean isInExternalCall(String pkg, String feature) {
        if (!canReadPhoneState(pkg, "isInExternalCall")) throw new SecurityException("Only the default dialer or caller with READ_PHONE_STATE permission can use this method.");
        synchronized (this) { for (Call c : calls.values()) if ((c.props & Connection.PROPERTY_IS_EXTERNAL_CALL) != 0) return true; }
        return false;
    }
    public boolean hasManageOngoingCallsPermission(String pkg) {
        callingPackage(pkg);
        return granted(Manifest.permission.MANAGE_ONGOING_CALLS);
    }
    public void acceptRingingCallWithVideoState(String pkg, int video) {
        if (!granted(Manifest.permission.ANSWER_PHONE_CALLS) && !granted(Manifest.permission.MODIFY_PHONE_STATE)) throw Telephony.denied("acceptRingingCallWithVideoState", Manifest.permission.ANSWER_PHONE_CALLS);
        Call r = null;
        synchronized (this) { for (Call c : calls.values()) if (c.state == Connection.STATE_RINGING) { r = c; break; } }
        if (r == null) return;
        Call a = r;
        try {
            if (a.cs != null && a.cs.s != null) a.cs.s.answerVideo(a.id, video, null);
            else if (a.cb != null) a.cb.onAnswer(a.id, video, new ResultReceiver(null));
        } catch (RemoteException e) { state(a, Connection.STATE_DISCONNECTED); }
    }
    /** addNewIncomingConference: as an incoming call, the ConnectionService creates a conference (createConference). */
    public void addNewIncomingConference(PhoneAccountHandle h, Bundle extras, String pkg) {
        if (h == null || h.getComponentName() == null) throw new SecurityException("Invalid PhoneAccountHandle");
        callingPackage(h.getComponentName().getPackageName());
        user(h);
        registeredEnabled(h);
        if (selfManaged(h)) enforce(Manifest.permission.MANAGE_OWN_CALLS, "Self-managed phone accounts must have MANAGE_OWN_CALLS permission.");
        connect(h, true, null, extras == null ? new Bundle() : extras, Binder.getCallingUid(), List.of());
    }
    /** startConference: CALL_PHONE (or a self-managed account of the caller in the extras); an adhoc conference on that
     *  account's ConnectionService. Without one there is no account to place it on (no SIM). */
    public void startConference(List<Uri> participants, Bundle extras, String pkg) {
        callingPackage(pkg);
        PhoneAccountHandle h = extras == null ? null : extras.getParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, PhoneAccountHandle.class);
        boolean own = h != null && pkg.equals(h.getComponentName().getPackageName()) && selfManaged(h);
        if (own) enforce(Manifest.permission.MANAGE_OWN_CALLS, "Self-managed ConnectionServices require MANAGE_OWN_CALLS permission.");
        else if (!granted(Manifest.permission.CALL_PHONE)) throw new SecurityException("Package " + pkg + " is not allowed to start conference call");
        if (own && participants != null) connect(h, false, null, extras, Binder.getCallingUid(), new ArrayList<>(participants));
    }
    /** acceptHandover: the destination account is the caller's; there is no handover in progress to accept. */
    public void acceptHandover(Uri from, int video, PhoneAccountHandle to, String pkg) {
        user(to);
        registeredEnabled(to);
        if (selfManaged(to)) enforce(Manifest.permission.MANAGE_OWN_CALLS, "Self-managed phone accounts must have MANAGE_OWN_CALLS permission.");
        if (!granted(Manifest.permission.ACCEPT_HANDOVER)) throw new SecurityException("App must be granted runtime ACCEPT_HANDOVER permission.");
    }
    /** BlockedNumbersActivity.getIntentForStartingActivity: Telecom's settings activity (none installed here). */
    public Intent createManageBlockedNumbersIntent(String pkg) { return new Intent("android.telecom.action.MANAGE_BLOCKED_NUMBERS").setPackage("com.android.server.telecom"); }
    /** The ADN of a SIM account: there is none. */
    public Uri getAdnUriForPhoneAccount(PhoneAccountHandle h, String pkg) { dialerOr(Manifest.permission.MODIFY_PHONE_STATE, pkg); return null; }
    /** MMI codes go to a SIM account's phone: there is none. */
    public boolean handlePinMmiForPhoneAccount(PhoneAccountHandle h, String dial, String pkg) { dialerOr(Manifest.permission.MODIFY_PHONE_STATE, pkg); return false; }
    /** No SIM call manager without a SIM subscription. */
    public PhoneAccountHandle getSimCallManagerForUser(int user, String pkg) {
        if (user != UserHandle.getCallingUserId()) enforce(Manifest.permission.INTERACT_ACROSS_USERS_FULL, null);
        return null;
    }
    public String getDefaultDialerPackage(String pkg) { return dialer(); }
    public String getDefaultDialerPackageForUser(int user) { return dialer(); }
    /** The override; no system dialer is installed. */
    public synchronized String getSystemDialerPackage(String pkg) { return systemDialer == null ? null : systemDialer.getPackageName(); }
    /** DefaultDialerCache: the test override, else the dialer role's holder (none: the role is only available on a voice
     *  capable device, DialerRoleBehavior). */
    private String dialer() {
        synchronized (this) { if (testDialer != null) return testDialer; }
        long t = Binder.clearCallingIdentity();
        try {
            List<String> l = ((Roles) Broker.service("role")).getRoleHoldersAsUser(android.app.role.RoleManager.ROLE_DIALER, 0);
            return l.isEmpty() ? null : l.get(0);
        } finally { Binder.restoreCallingIdentity(t); }
    }
    public PhoneAccountHandle getDefaultOutgoingPhoneAccount(String scheme, String pkg, String feature) {
        if (!Telephony.allowed(pkg, "getDefaultOutgoingPhoneAccount", Telephony.PRIVILEGED, Telephony.READ)) return null;
        return outgoing(scheme);
    }
    /** The default dialer or READ_PHONE_STATE: the account the user chose while it is registered. */
    public synchronized PhoneAccountHandle getUserSelectedOutgoingPhoneAccount(String pkg) {
        if (!canReadPhoneState(pkg, "getUserSelectedOutgoingPhoneAccount")) throw new SecurityException("Only the default dialer, or caller with READ_PHONE_STATE can call this method");
        return account(userSelected) != null ? userSelected : null;
    }
    /** PhoneAccountRegistrar.setUserSelectedOutgoingPhoneAccount: a registered call provider, or none (null). */
    public void setUserSelectedOutgoingPhoneAccount(PhoneAccountHandle h) {
        enforce(Manifest.permission.MODIFY_PHONE_STATE, null);
        synchronized (this) {
            PhoneAccount a = account(h);
            if (h == null) userSelected = null;
            else if (a != null && a.hasCapabilities(PhoneAccount.CAPABILITY_CALL_PROVIDER)) userSelected = h;
            else D.log("broker: telecom: default outgoing account not set: " + h + (a == null ? " does not exist" : " is no call provider"));
        }
    }
    public PhoneAccountHandle getSimCallManager(int sub, String pkg) { return null; }
    public boolean isVoiceMailNumber(PhoneAccountHandle h, String number, String pkg, String feature) { Telephony.allowed(pkg, "isVoiceMailNumber", Telephony.PRIVILEGED, Telephony.READ); return false; }
    public String getVoiceMailNumber(PhoneAccountHandle h, String pkg, String feature) { Telephony.allowed(pkg, "getVoiceMailNumber", Telephony.PRIVILEGED, Telephony.READ); return null; }
    public String getLine1Number(PhoneAccountHandle h, String pkg, String feature) { Telephony.number(pkg, "getLine1Number"); return null; }
    /** TtyManager: no TTY on a device that is not voice capable. */
    public boolean isTtySupported(String pkg, String feature) {
        if (!canReadPhoneState(pkg, "isTtySupported")) throw new SecurityException("Only default dialer or an app with READ_PRIVILEGED_PHONE_STATE or READ_PHONE_STATE can call this api");
        return false;
    }
    public int getCurrentTtyMode(String pkg, String feature) { return TelecomManager.TTY_MODE_OFF; }
    public boolean isInEmergencyCall() { return false; }
    public boolean handlePinMmi(String dial, String pkg) { dialerOr(Manifest.permission.MODIFY_PHONE_STATE, pkg); return false; }
}
