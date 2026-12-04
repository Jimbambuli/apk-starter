package probe;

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
 * TelecomServiceImpl ("telecom") of a device without a modem: phone accounts (PhoneAccountRegistrar) and self-managed calls,
 * which VoIP apps make, either through their ConnectionService (ConnectionServiceWrapper: Telecom binds it, creates the
 * connection and follows its states through IConnectionServiceAdapter) or with the transactional API (addCall: CallControl,
 * TransactionalServiceWrapper). The checks are TelecomServiceImpl's. No managed calls: there is no SIM account, and
 * placeCall without a self-managed account goes to the desktop's dialer (tel: link). Self-managed calls make no call state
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
    private final InCall inCall = new InCall();

    Telecom() {
        load();
        Broker.ON_PROCESS_DIED.add(this);
    }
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
     *  connectionservice) the accounts of apps are refused. The device does not declare it yet (Pm): CtsTelecomTestCases
     *  self-managed and transactional are not green with it (see the L12 report). */
    static void modification(String pkg) {
        if (granted(Manifest.permission.MODIFY_PHONE_STATE)) return;
        if (!Broker.pm.hasSystemFeature(PackageManager.FEATURE_TELECOM, 0) && !Broker.pm.hasSystemFeature(PackageManager.FEATURE_CONNECTION_SERVICE, 0))
            throw new UnsupportedOperationException("System does not support feature " + PackageManager.FEATURE_TELECOM);
        callingPackage(pkg);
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
        if (a.hasCapabilities(PhoneAccount.CAPABILITY_CONNECTION_MANAGER)) enforce(Manifest.permission.REGISTER_CONNECTION_MANAGER, null);
        Bundle x = a.getExtras();
        if (x != null && x.getBoolean(PhoneAccount.EXTRA_SKIP_CALL_FILTERING)) enforce(Manifest.permission.MODIFY_PHONE_STATE, "registerPhoneAccount requires MODIFY_PHONE_STATE permission.");
        if (Binder.getCallingUid() != android.os.Process.SHELL_UID) user(h);
        if (!android.text.TextUtils.isEmpty(a.getGroupId()) && !granted(Manifest.permission.MODIFY_PHONE_STATE)) a = new PhoneAccount.Builder(a).setGroupId(null).build();
        // PhoneAccountRegistrar.registerPhoneAccount: the ConnectionService must be there and ask for BIND_TELECOM_CONNECTION_SERVICE
        if (!connectionService(h.getComponentName())) throw new IllegalArgumentException("PhoneAccount connection service requires BIND_TELECOM_CONNECTION_SERVICE permission.");
        PhoneAccount old;
        synchronized (this) {
            old = accounts.get(h);
            // a self-managed account is enabled; others keep their enabled state (new ones are off until the user turns them on)
            boolean on = a.isSelfManaged() || a.hasCapabilities(PhoneAccount.CAPABILITY_SIM_SUBSCRIPTION) || old != null && old.isEnabled();
            accounts.put(h, new PhoneAccount.Builder(a).setIsEnabled(on).build());
            save();
        }
        D.log("broker: telecom: account " + h.getComponentName().flattenToShortString() + " " + h.getId() + (a.isSelfManaged() ? " (self-managed)" : ""));
        if (!a.isSelfManaged()) told(old == null ? TelecomManager.ACTION_PHONE_ACCOUNT_REGISTERED : null, h);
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
    /** ACTION_PHONE_ACCOUNT_REGISTERED/UNREGISTERED to the default dialer: there is none here. */
    private static void told(String action, PhoneAccountHandle h) { }
    public void unregisterPhoneAccount(PhoneAccountHandle h, String pkg) {
        modification(h.getComponentName().getPackageName());
        user(h);
        synchronized (this) { if (accounts.remove(h) == null) return; save(); }
        D.log("broker: telecom: account " + h.getId() + " unregistered");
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
    /** UiModeManager.disableCarMode: car mode is never entered here (UiMode has none). */
    public void resetCarMode() { ShellCmd.shellOnly(); }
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
                    case "wait-on-handlers": waitOnHandlers(); return 0;
                    default: return unknown(cmd, "set-phone-account-enabled, set-phone-account-disabled, unregister-phone-account, "
                            + "set-default-dialer, get-default-dialer, set-system-dialer, get-system-dialer, cleanup-stuck-calls, reset-car-mode, wait-on-handlers");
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
            p.writeTypedList(new ArrayList<>(accounts.values()));
            java.nio.file.Files.write(FILE, p.marshall());
        } catch (Exception e) { D.log("broker: telecom: " + FILE + ": " + e); }
        finally { p.recycle(); }
    }

    // ---- calls (CallsManager)
    private static final CallEndpoint SPEAKER = new CallEndpoint("Speaker", CallEndpoint.TYPE_SPEAKER);
    final class Call {
        final String id; final PhoneAccountHandle h; final int uid; final boolean incoming;
        final long created = System.currentTimeMillis();
        long connected;
        int state = Connection.STATE_NEW, video, caps;   // caps: the connection's, or the CallAttributes' of a transactional call
        boolean muted;
        Uri address; CharSequence name; DisconnectCause cause;
        Cs cs; ICallEventCallback cb;   // one of them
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
        if (s == Connection.STATE_DISCONNECTED && c.cb != null) try { c.cb.removeCallFromTransactionalServiceWrapper(c.id); } catch (RemoteException e) { }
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
        DesktopOpen.dial(handle, uid);
    }
    /** ConnectionServiceWrapper.createConnection: bind the account's ConnectionService (as Telecom: auto create, foreground),
     *  give it the adapter, ask for the connection. A failed bind fails the call (it is dropped). */
    private void connect(PhoneAccountHandle h, boolean incoming, Uri address, Bundle extras, int uid) {
        Call c = new Call(newId(), h, uid, incoming);
        int video = extras.getInt(TelecomManager.EXTRA_START_CALL_WITH_VIDEO_STATE, android.telecom.VideoProfile.STATE_AUDIO_ONLY);
        c.address = address;
        c.video = video;
        ConnectionRequest r = new ConnectionRequest.Builder().setAccountHandle(h).setAddress(address).setExtras(extras).setVideoState(video)
                .setTelecomCallId(c.id).setShouldShowIncomingCallUi(false).build();
        synchronized (this) { calls.put(c.id, c); }
        Cs cs = new Cs(c, r);
        c.cs = cs;
        long t = Binder.clearCallingIdentity();
        try {
            int b = ActiveServices.bind(new Intent(android.telecom.ConnectionService.SERVICE_INTERFACE).setComponent(h.getComponentName()), null, cs,
                    Context.BIND_AUTO_CREATE | Context.BIND_FOREGROUND_SERVICE | Context.BIND_ALLOW_BACKGROUND_ACTIVITY_STARTS, null, "android",
                    android.os.Process.SYSTEM_UID, android.os.Process.myPid());
            if (b != 1) { D.log("broker: telecom: bind of " + h.getComponentName() + " failed (" + b + ")"); state(c, Connection.STATE_DISCONNECTED); }
        } finally { Binder.restoreCallingIdentity(t); }
    }
    /** The bound ConnectionService of one call, and Telecom's adapter for it. */
    final class Cs extends android.app.IServiceConnection.Stub {
        final Call c; final ConnectionRequest r; IConnectionService s; boolean unbound;
        Cs(Call c, ConnectionRequest r) { this.c = c; this.r = r; }
        public void connected(ComponentName name, IBinder service, android.app.IBinderSession session, boolean dead) {
            if (service == null || s != null) return;
            s = IConnectionService.Stub.asInterface(service);
            Scheduling.TIMER.execute(() -> {
                try {
                    service.linkToDeath(() -> { D.log("broker: telecom: connection service of " + c.id + " died"); state(c, Connection.STATE_DISCONNECTED); unbind(); }, 0);
                    s.addConnectionServiceAdapter(adapter, null);
                    s.createConnection(null, c.id, r, c.incoming, false, null);
                } catch (RemoteException e) { state(c, Connection.STATE_DISCONNECTED); unbind(); }
            });
        }
        synchronized void unbind() {
            if (unbound) return;
            unbound = true;
            long t = Binder.clearCallingIdentity();
            try { ActiveServices.unbind(this); } finally { Binder.restoreCallingIdentity(t); }
        }
        /** Telecom's CallAudioState / endpoints for a call that is there: the desktop's speaker, not muted. */
        void audio() throws RemoteException {
            s.onCallAudioStateChanged(c.id, new CallAudioState(c.muted, CallAudioState.ROUTE_SPEAKER, CallAudioState.ROUTE_SPEAKER), null);
            s.onCallEndpointChanged(c.id, SPEAKER, null);
            s.onAvailableCallEndpointsChanged(c.id, List.of(SPEAKER), null);
            s.onMuteStateChanged(c.id, c.muted, null);
        }
        final IConnectionServiceAdapter adapter = new IConnectionServiceAdapter.Stub() {
            @Override public boolean onTransact(int code, Parcel d, Parcel rp, int f) throws RemoteException {
                try { return super.onTransact(code, d, rp, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
            }
            private boolean mine(String id) { return c.id.equals(id); }
            public void handleCreateConnectionComplete(String id, ConnectionRequest req, ParcelableConnection pc, Session.Info i) throws RemoteException {
                if (!mine(id)) return;
                if (pc.getState() == Connection.STATE_DISCONNECTED) {   // CreateConnectionProcessor: failed
                    D.log("broker: telecom: call " + id + " not created: " + pc.getDisconnectCause());
                    c.cause = pc.getDisconnectCause();
                    state(c, Connection.STATE_DISCONNECTED); unbind(); return;
                }
                c.caps = pc.getConnectionCapabilities();
                c.video = pc.getVideoState();
                if (pc.getHandle() != null) c.address = pc.getHandle();
                c.name = pc.getCallerDisplayName();
                state(c, pc.getState() == Connection.STATE_NEW || pc.getState() == Connection.STATE_INITIALIZING ? (c.incoming ? Connection.STATE_RINGING : Connection.STATE_DIALING) : pc.getState());
                s.createConnectionComplete(id, null);
                audio();
            }
            public void setActive(String id, Session.Info i) { if (mine(id)) state(c, Connection.STATE_ACTIVE); }
            public void setRinging(String id, Session.Info i) { if (mine(id)) state(c, Connection.STATE_RINGING); }
            public void setDialing(String id, Session.Info i) { if (mine(id)) state(c, Connection.STATE_DIALING); }
            public void setOnHold(String id, Session.Info i) { if (mine(id)) state(c, Connection.STATE_HOLDING); }
            public void setDisconnected(String id, DisconnectCause cause, Session.Info i) { if (mine(id)) { c.cause = cause; state(c, Connection.STATE_DISCONNECTED); } }
            /** Connection.destroy: the call is gone; with it the binding (one call per binding here). */
            public void removeCall(String id, Session.Info i) { if (mine(id)) { state(c, Connection.STATE_DISCONNECTED); unbind(); } }
            public void setRingbackRequested(String id, boolean ringing, Session.Info i) {}
            public void setConnectionCapabilities(String id, int caps, Session.Info i) { if (mine(id)) { c.caps = caps; inCall.update(c); } }
            public void setConnectionProperties(String id, int props, Session.Info i) {}
            public void setVideoState(String id, int v, Session.Info i) { if (mine(id)) { c.video = v; inCall.update(c); } }
            public void setIsVoipAudioMode(String id, boolean voip, Session.Info i) {}
            public void setStatusHints(String id, android.telecom.StatusHints h, Session.Info i) {}
            public void setAddress(String id, Uri a, int p, Session.Info i) { if (mine(id)) { c.address = a; inCall.update(c); } }
            public void setCallerDisplayName(String id, String n, int p, Session.Info i) { if (mine(id)) { c.name = n; inCall.update(c); } }
            public void setVideoProvider(String id, com.android.internal.telecom.IVideoProvider p, Session.Info i) {}
            public void setConferenceableConnections(String id, List<String> ids, Session.Info i) {}
            public void putExtras(String id, Bundle x, Session.Info i) {}
            public void removeExtras(String id, List<String> keys, Session.Info i) {}
            public void onConnectionEvent(String id, String e, Bundle x, Session.Info i) { if (mine(id)) inCall.event(c, e, x); }
            public void setCallDirection(String id, int d, Session.Info i) {}
            public void onConnectionServiceFocusReleased(Session.Info i) {}
            /** The one endpoint: asked for it, success; another does not exist. */
            public void requestCallEndpointChange(String id, CallEndpoint e, ResultReceiver rr, Session.Info i) {
                if (SPEAKER.equals(e)) rr.send(CallEndpoint.ENDPOINT_OPERATION_SUCCESS, null);
                else rr.send(CallEndpoint.ENDPOINT_OPERATION_FAILED, endpointError());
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
        c.video = a.getCallType() == CallAttributes.VIDEO_CALL ? android.telecom.VideoProfile.STATE_BIDIRECTIONAL : android.telecom.VideoProfile.STATE_AUDIO_ONLY;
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
            c.video = video;
            rr.send(TelecomManager.TELECOM_TRANSACTION_SUCCESS, null);
            try { c.cb.onVideoStateChanged(id, video); } catch (RemoteException e) { }
            inCall.update(c);
        }
    }

    // ---- in-call service (InCallController, InCallAdapter)
    /** Call.Details of a call (ParcelableCallUtils): self-managed (and transactional), hold if it can, mute, the one route. */
    private static android.telecom.ParcelableCall parcel(Call c) {
        boolean hold = c.cb != null ? (c.caps & CallAttributes.SUPPORTS_SET_INACTIVE) != 0 : (c.caps & Connection.CAPABILITY_HOLD) != 0;
        int caps = android.telecom.Call.Details.CAPABILITY_MUTE | (hold ? android.telecom.Call.Details.CAPABILITY_HOLD | android.telecom.Call.Details.CAPABILITY_SUPPORT_HOLD : 0);
        int props = android.telecom.Call.Details.PROPERTY_SELF_MANAGED | (c.cb != null ? android.telecom.Call.Details.PROPERTY_IS_TRANSACTIONAL : 0);
        int state;
        switch (c.state) {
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
                .setHandle(c.address).setHandlePresentation(TelecomManager.PRESENTATION_ALLOWED)
                .setCallerDisplayName(c.name == null ? null : c.name.toString()).setCallerDisplayNamePresentation(TelecomManager.PRESENTATION_ALLOWED)
                .setAccountHandle(c.h).setVideoState(c.video)
                .setCallDirection(c.incoming ? android.telecom.Call.Details.DIRECTION_INCOMING : android.telecom.Call.Details.DIRECTION_OUTGOING)
                .setChildCallIds(List.of()).setConferenceableCallIds(List.of()).setIntentExtras(new Bundle()).setExtras(new Bundle())
                .setAssociatedUser(UserHandle.getUserHandleForUid(c.uid)).createParcelableCall();
    }
    /**
     * InCallController for the default dialer: its InCallService (BIND_INCALL_SERVICE, IN_CALL_SERVICE_UI; the calls here are
     * self-managed, so only with INCLUDE_SELF_MANAGED_CALLS) is bound with the first call, gets the calls (addCall,
     * updateCall), the audio state, the endpoint and the mute state, and is unbound 2 s after the last call is gone
     * (getCallRemoveUnbindInCallServicesDelay). No dialer or none that wants self-managed calls: nothing is bound.
     */
    final class InCall extends android.app.IServiceConnection.Stub {
        private com.android.internal.telecom.IInCallService s;
        private boolean bound;
        private final Set<String> shown = new HashSet<>();
        private java.util.concurrent.ScheduledFuture<?> unbinding;

        synchronized void update(Call c) {
            if (c.state == Connection.STATE_NEW) return;
            if (!bound && c.state != Connection.STATE_DISCONNECTED) bound = bind();
            if (!bound) return;
            if (s != null) send(c);
            if (live().isEmpty() && unbinding == null) unbinding = Scheduling.TIMER.schedule(this::idle, 2, java.util.concurrent.TimeUnit.SECONDS);
            else if (!live().isEmpty() && unbinding != null) { unbinding.cancel(false); unbinding = null; }
        }
        private List<Call> live() {
            synchronized (Telecom.this) { List<Call> l = new ArrayList<>(); for (Call c : calls.values()) if (c.state != Connection.STATE_NEW) l.add(c); return l; }
        }
        private void send(Call c) {
            boolean gone = c.state == Connection.STATE_DISCONNECTED;
            try {
                if (shown.add(c.id)) { if (!gone) s.addCall(parcel(c)); else shown.remove(c.id); }
                else { s.updateCall(parcel(c)); if (gone) shown.remove(c.id); }
            } catch (RemoteException e) { D.log("broker: telecom: in-call service: " + e); }
        }
        private boolean bind() {
            String pkg = dialer();
            if (pkg == null) return false;
            long t = Binder.clearCallingIdentity();
            try {
                Intent i = new Intent(android.telecom.InCallService.SERVICE_INTERFACE).setPackage(pkg);
                for (Object o : Broker.pm.queryIntentServices(i, null, PackageManager.GET_META_DATA, 0).getList()) {
                    android.content.pm.ServiceInfo si = ((android.content.pm.ResolveInfo) o).serviceInfo;
                    if (!Manifest.permission.BIND_INCALL_SERVICE.equals(si.permission) || si.metaData == null
                            || !si.metaData.getBoolean(TelecomManager.METADATA_IN_CALL_SERVICE_UI) || !si.metaData.getBoolean(TelecomManager.METADATA_INCLUDE_SELF_MANAGED_CALLS)) continue;
                    int b = ActiveServices.bind(i.setPackage(null).setComponent(new ComponentName(si.packageName, si.name)), null, this,
                            Context.BIND_AUTO_CREATE | Context.BIND_FOREGROUND_SERVICE | Context.BIND_ALLOW_BACKGROUND_ACTIVITY_STARTS, null, "android",
                            android.os.Process.SYSTEM_UID, android.os.Process.myPid());
                    D.log("broker: telecom: in-call service " + si.packageName + "/" + si.name + (b == 1 ? " bound" : " not bound (" + b + ")"));
                    return b == 1;
                }
                return false;
            } finally { Binder.restoreCallingIdentity(t); }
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
        synchronized void event(Call c, String event, Bundle extras) {
            if (s != null && shown.contains(c.id)) try { s.onConnectionEvent(c.id, event, extras); } catch (RemoteException e) { }
        }
    }
    /** InCallAdapter: the in-call service's requests. A transactional call's app is asked first (CallControlCallback). */
    private final com.android.internal.telecom.IInCallAdapter adapter = new com.android.internal.telecom.IInCallAdapter.Stub() {
        @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
        }
        private Call call(String id) { synchronized (Telecom.this) { return calls.get(id); } }
        public void answerCall(String id, int video) throws RemoteException {
            Call c = call(id);
            if (c == null || c.state != Connection.STATE_RINGING) return;
            if (c.cs != null && c.cs.s != null) { c.cs.s.answerVideo(id, video, null); return; }
            if (c.cb == null) return;
            if (holdOthers(c) && ask(rr -> c.cb.onAnswer(id, video, rr)) == TelecomManager.TELECOM_TRANSACTION_SUCCESS) { c.video = video; state(c, Connection.STATE_ACTIVE); }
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
        public void setAudioRoute(int route, String bluetoothAddress) {}   // one route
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
    };

    // ---- the rest as before: no managed calls, no SIM accounts
    public boolean isInCall(String pkg, String feature) { Telephony.allowed(pkg, "isInCall", Telephony.READ); return false; }
    public boolean isInManagedCall(String pkg, String feature) { Telephony.allowed(pkg, "isInManagedCall", Telephony.READ); return false; }
    public boolean isRinging(String pkg) { return false; }
    public int getCallState() { return TelephonyManager.CALL_STATE_IDLE; }
    public int getCallStateUsingPackage(String pkg, String feature) { return TelephonyManager.CALL_STATE_IDLE; }
    public boolean endCall(String pkg) { if (!granted(Manifest.permission.ANSWER_PHONE_CALLS)) throw Telephony.denied("endCall", Manifest.permission.ANSWER_PHONE_CALLS); return false; }
    public void silenceRinger(String pkg) {}
    public void showInCallScreen(boolean pad, String pkg, String feature) {}
    public void cancelMissedCallsNotification(String pkg) {}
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
    public PhoneAccountHandle getDefaultOutgoingPhoneAccount(String scheme, String pkg, String feature) { Telephony.allowed(pkg, "getDefaultOutgoingPhoneAccount", Telephony.PRIVILEGED, Telephony.READ); return null; }
    public PhoneAccountHandle getUserSelectedOutgoingPhoneAccount(String pkg) { return null; }
    public PhoneAccountHandle getSimCallManager(int sub, String pkg) { return null; }
    public boolean isVoiceMailNumber(PhoneAccountHandle h, String number, String pkg, String feature) { Telephony.allowed(pkg, "isVoiceMailNumber", Telephony.PRIVILEGED, Telephony.READ); return false; }
    public String getVoiceMailNumber(PhoneAccountHandle h, String pkg, String feature) { Telephony.allowed(pkg, "getVoiceMailNumber", Telephony.PRIVILEGED, Telephony.READ); return null; }
    public String getLine1Number(PhoneAccountHandle h, String pkg, String feature) { Telephony.number(pkg, "getLine1Number"); return null; }
    public boolean isTtySupported(String pkg, String feature) { return false; }
    public int getCurrentTtyMode(String pkg, String feature) { return TelecomManager.TTY_MODE_OFF; }
    public boolean isInEmergencyCall() { return false; }
    public boolean handlePinMmi(String dial, String pkg) { return false; }
}
