package ahl;

import android.Manifest;
import android.app.Activity;
import android.app.AppOpsManager;
import android.app.PendingIntent;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ParceledListSlice;
import android.net.Uri;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;
import android.os.ParcelUuid;
import android.os.PersistableBundle;
import android.os.RemoteException;
import android.os.UserHandle;
import android.telecom.PhoneAccountHandle;
import android.telephony.*;
import android.telephony.emergency.EmergencyNumber;
import com.android.internal.telephony.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The phone process on the modem of ModemManager (ahl.Modem): ITelephony ("phone"), ISub ("isub"), IPhoneSubInfo, ISms, ICarrierConfigLoader and TelephonyRegistry, what apps
 * without privileges may ask, with the permission checks of PhoneInterfaceManager, SubscriptionManagerService and SmsController.
 * The services are there if the desktop has a modem. Connected while a process uses them or an app waits for SMS, and always
 * when the modem makes calls (Modem.Voice: the phone process is persistent then, ahl.Pstn is its TelephonyConnectionService
 * in Telecom, which keeps the call state). Not from ModemManager, and so not here: SMS on the SIM, data SMS to a port.
 */
final class Telephony implements Broker.Died, Modem.Observer {
    private static Telephony one;
    static synchronized IBinder service(String n) {
        if (!HostHardware.modem()) return "telephony.registry".equals(n) ? NO_PHONES : null;
        if (one == null) one = new Telephony();
        Telephony t = one;
        switch (n) {
            case "phone": return t.new Phone();
            case "isub": return t.new Subs();
            case "iphonesubinfo": return t.new SubInfo();
            case "isms": return t.new Sms();
            case "carrier_config": return t.new Config();
            case "imms": return t.new Mms();
            case "ions": return t.new Ons();
            case "telephony_ims": return t.new Rcs();
            default: return t.registry;
        }
    }
    static void features(Map<String, android.content.pm.FeatureInfo> f) {
        String m = HostHardware.modemText;
        Integer caps = null;
        String c = HostNetwork.prop(m, "CurrentCapabilities");
        if (c != null && c.startsWith("uint32 ")) caps = Integer.valueOf(c.substring(7).trim());
        boolean gsm = m.contains("'" + Modem.GPP + "'") || caps != null && (caps & (1 << 2 | 1 << 3 | 1 << 6)) != 0, cdma = caps != null && (caps & 1 << 1) != 0;
        for (String n : new String[] {PackageManager.FEATURE_TELEPHONY, PackageManager.FEATURE_TELEPHONY_RADIO_ACCESS, PackageManager.FEATURE_TELEPHONY_SUBSCRIPTION}) Sensors.feature(f, n);
        if (gsm) Sensors.feature(f, PackageManager.FEATURE_TELEPHONY_GSM);
        if (cdma) Sensors.feature(f, PackageManager.FEATURE_TELEPHONY_CDMA);
        if (gsm || cdma) Sensors.feature(f, PackageManager.FEATURE_TELEPHONY_DATA);
        if (m.contains("'" + Modem.MESSAGING + "'")) Sensors.feature(f, PackageManager.FEATURE_TELEPHONY_MESSAGING);
        if (m.contains("'" + Modem.VOICE + "'")) Sensors.feature(f, PackageManager.FEATURE_TELEPHONY_CALLING);
    }

    final Modem modem = new Modem(this);
    final Pstn pstn = HostHardware.modem() && HostHardware.modemText.contains("'" + Modem.VOICE + "'") ? new Pstn(modem) : null;
    final Registry registry = new Registry();
    private final List<EmergencyNumber> testEmergency = new java.util.concurrent.CopyOnWriteArrayList<>();   // emergency-number-test-mode
    /** EmergencyNumberTracker.getEmergencyNumberList: the SIM's and the default numbers, and the shell's test numbers. */
    List<EmergencyNumber> emergency(Modem.State s) {
        List<EmergencyNumber> l = new ArrayList<>(s.emergency());
        for (EmergencyNumber t : testEmergency) if (l.stream().noneMatch(e -> e.getNumber().equals(t.getNumber()))) l.add(t);
        return l;
    }
    final CarrierPrivileges privileges = new CarrierPrivileges();
    final CarrierConfigs carrierConfigs = new CarrierConfigs(privileges);
    private final Set<Integer> users = new HashSet<>();   // uids
    private Telephony() {
        Broker.ON_PROCESS_DIED.add(this);
        Broker.PENDING.add(Telephony::waits);
        if (pstn != null) use(android.os.Process.PHONE_UID);   // the phone process: persistent, it hears the calls
    }
    /** At the start: with a modem that makes calls the phone process and Telecom run (incoming calls ring without an app). */
    static void startCalls() {
        if (!HostHardware.modem() || !HostHardware.modemText.contains("'" + Modem.VOICE + "'")) return;
        service("phone");
        TelecomLoader.connect();
    }
    /** The TelephonyConnectionService of the modem, or null (no modem, or one without Modem.Voice). */
    static Pstn pstn() { if (HostHardware.modem()) service("phone"); return one == null ? null : one.pstn; }
    static Modem.State state() { return one == null ? new Modem.State(null, Map.of(), Map.of()) : one.modem.state; }
    /** PhoneInterfaceManager.getCallStateForSubscription: the state of the phone's calls (GsmCdmaCallTracker), here the modem's. */
    private static int phoneState() { return one == null || one.pstn == null ? TelephonyManager.CALL_STATE_IDLE : one.pstn.callState(); }

    /** A package waits for SMS (a manifest receiver): the broker stays, and starts with the session (Autostart). */
    static boolean waits() {
        if (one == null) return false;
        if (one.pstn != null) return true;
        for (Pm.Pkg k : Broker.pm.byName.values()) if (Broker.declares(k.uid, "isms")) return true;
        return false;
    }
    void use() {
        int uid = Binder.getCallingUid();
        if (UserHandle.isApp(uid)) use(uid);
    }
    private void use(int uid) {
        synchronized (users) {
            if (!users.add(uid) || modem.running()) return;
            D.log("broker: phone: first user uid " + uid);
            long id = Binder.clearCallingIdentity();
            try { modem.start(); } finally { Binder.restoreCallingIdentity(id); }
            if (pstn != null) Modem.post(pstn::start);
        }
    }
    public void processDied(int uid, int pid, boolean last) {
        registry.died(pid);
        if (!last) return;
        synchronized (users) {
            if (Broker.declares(uid, "isms") || !users.remove(uid) || !users.isEmpty()) return;
            D.log("broker: phone: no users");
            modem.stop();
        }
    }
    Modem.State st() { use(); return modem.state; }
    /** The serving cell of Modem.Location (the modem's 3GPP LAC/CI), as the only CellInfo; empty without one. */
    List<CellInfo> cells() {
        Modem.State s = st();
        long t = Binder.clearCallingIdentity();
        try { List<Map<String, Object>> i = modem.cellInfo(); return s.cells(i, i.isEmpty() ? modem.lacci() : ""); }
        finally { Binder.restoreCallingIdentity(t); }
    }
    public void changed() {
        registry.changed();
        carrierConfigs.update(modem.state);
        if (pstn != null) pstn.account();
    }
    public void call(String path, String member, Object[] args) { if (pstn != null) pstn.signal(path, member, args); }

    // ---- permissions. The caller is who Binder says
    static boolean granted(String p) { return Am.checkComponentPermission(p, Binder.getCallingPid(), Binder.getCallingUid(), 0, -1, true) == PackageManager.PERMISSION_GRANTED; }
    static SecurityException denied(String what, String p) { return new SecurityException(what + ": Neither user " + Binder.getCallingUid() + " nor current process has " + p + "."); }
    /** One of the permissions (else SecurityException) and its app op. */
    static boolean allowed(String pkg, String what, String... any) {
        for (String p : any) if (granted(p)) {
            int op = AppOpsManager.permissionToOpCode(p);
            return op == AppOpsManager.OP_NONE || pkg == null || Broker.appOps.checkOperation(op, Binder.getCallingUid(), pkg) == AppOpsManager.MODE_ALLOWED;
        }
        throw denied(what, any[0]);
    }
    static final String PRIVILEGED = Manifest.permission.READ_PRIVILEGED_PHONE_STATE, READ = Manifest.permission.READ_PHONE_STATE, BASIC = Manifest.permission.READ_BASIC_PHONE_STATE;
    static int targetSdk() { Pm.Pkg k = Broker.pm.forUid(Binder.getCallingUid()); return k == null ? Build.VERSION_CODES.CUR_DEVELOPMENT : k.p.applicationInfo.targetSdkVersion; }
    /** TelephonyPermissions.checkCallingOrSelfReadDeviceIdentifiers */
    static boolean identifiers(String what) {
        if (granted(PRIVILEGED)) return true;
        if (targetSdk() < Build.VERSION_CODES.Q && granted(READ)) return false;
        throw new SecurityException(what + ": The uid " + Binder.getCallingUid() + " does not meet the requirements to access device identifiers.");
    }
    /** TelephonyPermissions.checkReadPhoneNumber */
    static boolean number(String pkg, String what) {
        if (targetSdk() < Build.VERSION_CODES.R && granted(READ)) return allowed(pkg, what, READ);
        return allowed(pkg, what, PRIVILEGED, Manifest.permission.READ_PHONE_NUMBERS, Manifest.permission.READ_SMS);
    }
    static boolean mayNumber(String pkg) { try { return number(pkg, ""); } catch (SecurityException e) { return false; } }
    /** The caller has carrier privileges (CarrierPrivileges: from the carrier config or a test override) */
    static boolean carrierPrivileged() { Telephony t = one; return t != null && t.privileges.has(Binder.getCallingUid()); }
    /** TelephonyPermissions.enforceCallingOrSelfReadPrecisePhoneStatePermissionOrCarrierPrivilege */
    static void precise(String what) {
        if (!granted(PRIVILEGED) && !granted(Manifest.permission.READ_PRECISE_PHONE_STATE) && !carrierPrivileged()) throw denied(what, Manifest.permission.READ_PRECISE_PHONE_STATE);
    }
    /** TelephonyPermissions.enforceCallingOrSelfReadPrivilegedPhoneStatePermissionOrCarrierPrivilege */
    static void privileged(String what) { if (!granted(PRIVILEGED) && !carrierPrivileged()) throw denied(what, PRIVILEGED); }
    /** TelephonyPermissions.enforceCallingOrSelfModifyPermissionOrCarrierPrivilege */
    static void modify(String what) { if (!granted(Manifest.permission.MODIFY_PHONE_STATE) && !carrierPrivileged()) throw denied(what, Manifest.permission.MODIFY_PHONE_STATE); }
    /** TelephonyPermissions.enforceCallingOrSelfCarrierPrivilege */
    static void carrier(String what) { if (!carrierPrivileged()) throw new SecurityException(what + ": No carrier privilege."); }
    /** The caller's first package, as PhoneInterfaceManager.getCurrentPackageName. */
    static String caller() { String[] p = Broker.pm.getPackagesForUid(Binder.getCallingUid()); return p == null || p.length == 0 ? null : p[0]; }
    /** PhoneInterfaceManager.enforceTelephonyFeatureWithException: for an app with ENABLE_FEATURE_MAPPING (target SDK V and
     *  later) on a vendor API level of V or later, a method whose telephony feature the device does not declare is unsupported. */
    static void feature(String pkg, String f, String what) {
        if (pkg == null || targetSdk() < Build.VERSION_CODES.VANILLA_ICE_CREAM
                || android.os.SystemProperties.getInt("ro.vendor.api_level", Build.VERSION.DEVICE_INITIAL_SDK_INT) < Build.VERSION_CODES.VANILLA_ICE_CREAM) return;
        if (!Broker.pm.hasSystemFeature(f, 0)) throw new UnsupportedOperationException(what + " is unsupported without " + f);
    }
    /** PhoneInterfaceManager without FEATURE_TELEPHONY_IMS (isImsAvailableOnDevice): ModemManager has no IMS stack. */
    static android.os.ServiceSpecificException noIms() {
        return new android.os.ServiceSpecificException(android.telephony.ims.ImsException.CODE_ERROR_UNSUPPORTED_OPERATION, "IMS not available on device.");
    }
    static ServiceState sanitized(ServiceState s, int uid) {
        if (Bluetooth.granted(Manifest.permission.ACCESS_FINE_LOCATION, uid)) return s;
        return s.createLocationInfoSanitizedCopy(!Bluetooth.granted(Manifest.permission.ACCESS_COARSE_LOCATION, uid));
    }

    // ---- TelephonyRegistry, with the system properties of the phone process for the apps
    private static final class Listener {
        final int uid, pid, subId; final String pkg; final IPhoneStateListener cb; final Set<Integer> events; ServiceState service; int data = -1, type = -1;
        SignalStrength signal; List<CellInfo> cells;
        Listener(int uid, int pid, int subId, String pkg, IPhoneStateListener cb, Set<Integer> events) { this.uid = uid; this.pid = pid; this.subId = subId; this.pkg = pkg; this.cb = cb; this.events = events; }
    }
    /** TelephonyRegistry.REQUIRE_PRECISE_PHONE_STATE_PERMISSION and isPrivilegedPhoneStatePermissionRequired */
    static final int[] PRECISE_EVENTS = {TelephonyCallback.EVENT_PRECISE_DATA_CONNECTION_STATE_CHANGED, TelephonyCallback.EVENT_DATA_CONNECTION_REAL_TIME_INFO_CHANGED,
            TelephonyCallback.EVENT_PRECISE_CALL_STATE_CHANGED, TelephonyCallback.EVENT_CALL_DISCONNECT_CAUSE_CHANGED, TelephonyCallback.EVENT_CALL_ATTRIBUTES_CHANGED,
            TelephonyCallback.EVENT_IMS_CALL_DISCONNECT_CAUSE_CHANGED, TelephonyCallback.EVENT_REGISTRATION_FAILURE, TelephonyCallback.EVENT_BARRING_INFO_CHANGED,
            TelephonyCallback.EVENT_PHYSICAL_CHANNEL_CONFIG_CHANGED, TelephonyCallback.EVENT_DATA_ENABLED_CHANGED, TelephonyCallback.EVENT_LINK_CAPACITY_ESTIMATE_CHANGED};
    static final int[] PRIVILEGED_EVENTS = {TelephonyCallback.EVENT_SRVCC_STATE_CHANGED, TelephonyCallback.EVENT_VOICE_ACTIVATION_STATE_CHANGED,
            TelephonyCallback.EVENT_RADIO_POWER_STATE_CHANGED, TelephonyCallback.EVENT_ALLOWED_NETWORK_TYPE_LIST_CHANGED, TelephonyCallback.EVENT_EMERGENCY_CALLBACK_MODE_CHANGED,
            TelephonyCallback.EVENT_SIMULTANEOUS_CELLULAR_CALLING_SUBSCRIPTIONS_CHANGED, TelephonyCallback.EVENT_CELLULAR_IDENTIFIER_DISCLOSED_CHANGED,
            TelephonyCallback.EVENT_SECURITY_ALGORITHMS_CHANGED};
    static final int PROPERTIES = 0x00776701;
    /** TelephonyRegistry of a device without phones (system_server runs it there too, mNumPhones 0): listeners are checked and
     *  nothing is ever told (no valid phone id); the subscription list (empty) once on registration. */
    private static final ITelephonyRegistry.Stub NO_PHONES = new ITelephonyRegistry.Stub() {
        @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
        }
        /** Without phones only Telecom's call state is told (calls of other ConnectionServices): its listeners by binder. */
        private final Map<IBinder, Object[]> callListeners = new ConcurrentHashMap<>();   // {cb, uid, events}
        private volatile int callState = TelephonyManager.CALL_STATE_IDLE;
        private volatile String callNumber = "";
        public void listenWithEventList(boolean renounceFine, boolean renounceCoarse, int subId, String pkg, String feature, IPhoneStateListener cb, int[] events, boolean notifyNow) {
            Set<Integer> e = new HashSet<>();
            for (int x : events) {   // TelephonyRegistry.checkListenerPermission
                if ((x == TelephonyCallback.EVENT_CALL_STATE_CHANGED || x == TelephonyCallback.EVENT_LEGACY_CALL_STATE_CHANGED) && targetSdk() >= Build.VERSION_CODES.S)
                    if (!allowed(pkg, "listen", PRIVILEGED, READ)) return;
                if (x == TelephonyCallback.EVENT_CALL_STATE_CHANGED || x == TelephonyCallback.EVENT_LEGACY_CALL_STATE_CHANGED) e.add(x);
            }
            if (e.isEmpty()) { callListeners.remove(cb.asBinder()); return; }
            Object[] l = {cb, Binder.getCallingUid(), e};
            callListeners.put(cb.asBinder(), l);
            if (notifyNow) tellCall(l);
        }
        @SuppressWarnings("unchecked")
        private void tellCall(Object[] l) {
            IPhoneStateListener cb = (IPhoneStateListener) l[0];
            Set<Integer> e = (Set<Integer>) l[2];
            try {
                if (e.contains(TelephonyCallback.EVENT_CALL_STATE_CHANGED)) cb.onCallStateChanged(callState);
                if (e.contains(TelephonyCallback.EVENT_LEGACY_CALL_STATE_CHANGED))
                    cb.onLegacyCallStateChanged(callState, Bluetooth.granted(Manifest.permission.READ_CALL_LOG, (Integer) l[1]) ? callNumber : "");
            } catch (RemoteException x) { callListeners.remove(cb.asBinder()); }
        }
        /** TelephonyRegistry.notifyCallStateForAllSubs: Telecom's call state (PhoneStateBroadcaster); checkNotifyPermission. */
        public void notifyCallStateForAllSubs(int state, String number) {
            if (!granted(Manifest.permission.MODIFY_PHONE_STATE)) { D.log("broker: telephony.registry: notifyCallState() without MODIFY_PHONE_STATE"); return; }
            callState = state;
            callNumber = state == TelephonyManager.CALL_STATE_IDLE || number == null ? "" : number;
            for (Object[] l : callListeners.values()) tellCall(l);
        }
        public void addOnSubscriptionsChangedListener(String pkg, String feature, IOnSubscriptionsChangedListener cb) throws RemoteException { cb.onSubscriptionsChanged(); }
        public void addOnOpportunisticSubscriptionsChangedListener(String pkg, String feature, IOnSubscriptionsChangedListener cb) throws RemoteException { cb.onSubscriptionsChanged(); }
        public void removeOnSubscriptionsChangedListener(String pkg, IOnSubscriptionsChangedListener cb) {}
        public void addCarrierConfigChangeListener(ICarrierConfigChangeListener l, String pkg, String feature) {}
        public void removeCarrierConfigChangeListener(ICarrierConfigChangeListener l, String pkg) {}
        public void addCarrierPrivilegesCallback(int phoneId, ICarrierPrivilegesCallback cb, String pkg, String feature) { if (!granted(PRIVILEGED)) throw denied("addCarrierPrivilegesCallback", PRIVILEGED); }
        public void removeCarrierPrivilegesCallback(ICarrierPrivilegesCallback cb, String pkg) {}
        /** No satellite modem: the listener is checked and kept by nobody (the state never changes). */
        public void addSatelliteStateChangeListener(ISatelliteStateChangeListener l, String pkg, String feature) {
            if (Broker.appOps.checkPackage(Binder.getCallingUid(), pkg) != AppOpsManager.MODE_ALLOWED) throw new SecurityException("Package " + pkg + " does not belong to " + Binder.getCallingUid());
            allowed(pkg, "addSatelliteStateChangeListener", PRIVILEGED, READ, BASIC);
        }
        public void removeSatelliteStateChangeListener(ISatelliteStateChangeListener l, String pkg) {}
        /** CarrierService.notifyCarrierNetworkChange: carrier privileges only, which no package has here. */
        public void notifyCarrierNetworkChange(boolean active) { throw new SecurityException("notifyCarrierNetworkChange without carrier privilege"); }
        public void notifyCarrierNetworkChangeForPhoneAndSubId(int phone, int sub, boolean active) {
            if (!granted(Manifest.permission.MODIFY_PHONE_STATE)) throw new SecurityException("notifyCarrierNetworkChangeForPhoneAndSubId() requires carrier privileges or MODIFY_PHONE_STATE.");
        }
    };

    final class Registry extends ITelephonyRegistry.Stub {
        /** notifyEmergencyNumberList: the listeners of EVENT_EMERGENCY_NUMBER_LIST_CHANGED hear the list. */
        void emergencyChanged() {
            Modem.State s = modem.state;
            Map<Integer, List<EmergencyNumber>> m = new HashMap<>();
            m.put(s.subscription() ? Modem.SUB : SubscriptionManager.INVALID_SUBSCRIPTION_ID, emergency(s));
            for (Listener l : listeners.values()) try {
                if (l.events.contains(TelephonyCallback.EVENT_EMERGENCY_NUMBER_LIST_CHANGED)) l.cb.onEmergencyNumberListChanged(m);
            } catch (RemoteException e) { listeners.remove(l.cb.asBinder()); }
        }
        private final Map<IBinder, Listener> listeners = new ConcurrentHashMap<>();
        private final Map<IBinder, Object[]> subs = new ConcurrentHashMap<>(), props = new ConcurrentHashMap<>();   // {pid, callback}
        private String sub, told;
        @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
            if (code == PROPERTIES) {   // ahl.Telephony.Props of an app process
                d.enforceInterface("android.os.IBinder");
                IBinder cb = d.readStrongBinder();
                use();
                props.put(cb, new Object[] {Binder.getCallingPid(), cb});
                r.writeNoException();
                r.writeStringArray(properties());
                return true;
            }
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
        }
        private String[] properties() {
            Modem.State s = modem.state;
            return new String[] {"gsm.operator.alpha", s.operatorName(), "gsm.operator.numeric", s.operatorNumeric(), "gsm.operator.isroaming", String.valueOf(s.roaming()), "gsm.sim.operator.alpha", simName(s),
                    "gsm.sim.operator.numeric", s.simOperator(), "gsm.sim.operator.iso-country", Modem.State.country(s.simOperator()), "gsm.version.baseband", s.baseband(), "gsm.current.phone-type", String.valueOf(s.phoneType())};
        }
        void died(int pid) {
            listeners.values().removeIf(l -> l.pid == pid);
            subs.values().removeIf(l -> (Integer) l[0] == pid);
            props.values().removeIf(l -> (Integer) l[0] == pid);
        }
        /** On the module's thread. */
        void changed() {
            Modem.State s = modem.state;
            String p = String.join("\n", properties());
            if (!p.equals(told)) {
                told = p;
                for (Object[] x : props.values()) {
                    Parcel d = Parcel.obtain((IBinder) x[1]);
                    try { d.writeInterfaceToken("android.os.IBinder"); d.writeStringArray(properties()); ((IBinder) x[1]).transact(PROPERTIES, d, null, IBinder.FLAG_ONEWAY); } catch (RemoteException e) { /* gone */ } finally { d.recycle(); }
                }
            }
            SubscriptionInfo i = configured(s.info(false, false));
            String now = s.subscription() + s.iccId() + (i == null ? "" : i.getCarrierName() + " " + i.getServiceCapabilities());
            if (!now.equals(sub)) {
                sub = now;
                for (Object[] x : subs.values()) try { ((IOnSubscriptionsChangedListener) x[1]).onSubscriptionsChanged(); } catch (RemoteException e) { /* gone */ }
            }
            for (Listener l : listeners.values()) tell(l, false);
        }
        private void tell(Listener l, boolean first) {
            Modem.State s = modem.state;
            try {
                synchronized (l) {
                    ServiceState v = sanitized(s.service(), l.uid);
                    if (l.events.contains(TelephonyCallback.EVENT_SERVICE_STATE_CHANGED) && !v.equals(l.service)) l.cb.onServiceStateChanged(l.service = v);
                    if (l.events.contains(TelephonyCallback.EVENT_DATA_CONNECTION_STATE_CHANGED) && (l.data != s.data() || l.type != s.networkType())) l.cb.onDataConnectionStateChanged(l.data = s.data(), l.type = s.networkType());
                    SignalStrength g = s.signalStrength();
                    if ((l.events.contains(TelephonyCallback.EVENT_SIGNAL_STRENGTHS_CHANGED) || l.events.contains(TelephonyCallback.EVENT_SIGNAL_STRENGTH_CHANGED)) && !g.equals(l.signal)) {
                        l.signal = g;
                        if (l.events.contains(TelephonyCallback.EVENT_SIGNAL_STRENGTHS_CHANGED)) l.cb.onSignalStrengthsChanged(g);
                        if (l.events.contains(TelephonyCallback.EVENT_SIGNAL_STRENGTH_CHANGED)) { int asu = g.getGsmSignalStrength(); l.cb.onSignalStrengthChanged(asu == SignalStrength.INVALID ? -1 : asu); }
                    }
                    // TelephonyRegistry: cells only for fine location
                    if ((l.events.contains(TelephonyCallback.EVENT_CELL_INFO_CHANGED) || l.events.contains(TelephonyCallback.EVENT_CELL_LOCATION_CHANGED)) && Bluetooth.granted(Manifest.permission.ACCESS_FINE_LOCATION, l.uid)) {
                        List<CellInfo> c = cells();
                        if (!c.equals(l.cells)) {
                            boolean moved = l.cells == null || c.isEmpty() != l.cells.isEmpty() || !c.isEmpty() && !c.get(0).getCellIdentity().equals(l.cells.get(0).getCellIdentity());
                            l.cells = c;
                            if (l.events.contains(TelephonyCallback.EVENT_CELL_INFO_CHANGED)) l.cb.onCellInfoChanged(c);
                            if (moved && l.events.contains(TelephonyCallback.EVENT_CELL_LOCATION_CHANGED)) l.cb.onCellLocationChanged(c.isEmpty() ? null : c.get(0).getCellIdentity());
                        }
                    }
                }
                if (!first) return;
                // TelephonyRegistry.listen: the current value of each event once on registration (no call forwarding, no
                // voicemail waiting, no precise call or data states, no SRVCC, no activation app: their initial values)
                Set<Integer> e = l.events;
                if (e.contains(TelephonyCallback.EVENT_MESSAGE_WAITING_INDICATOR_CHANGED)) l.cb.onMessageWaitingIndicatorChanged(false);
                if (e.contains(TelephonyCallback.EVENT_CALL_FORWARDING_INDICATOR_CHANGED)) l.cb.onCallForwardingIndicatorChanged(false);
                if (e.contains(TelephonyCallback.EVENT_DATA_ACTIVITY_CHANGED)) l.cb.onDataActivity(TelephonyManager.DATA_ACTIVITY_NONE);
                if (e.contains(TelephonyCallback.EVENT_PRECISE_CALL_STATE_CHANGED)) l.cb.onPreciseCallStateChanged(new android.telephony.PreciseCallState());
                if (e.contains(TelephonyCallback.EVENT_CALL_DISCONNECT_CAUSE_CHANGED))
                    l.cb.onCallDisconnectCauseChanged(android.telephony.DisconnectCause.NOT_VALID, android.telephony.PreciseDisconnectCause.NOT_VALID);
                if (e.contains(TelephonyCallback.EVENT_VOICE_ACTIVATION_STATE_CHANGED)) l.cb.onVoiceActivationStateChanged(TelephonyManager.SIM_ACTIVATION_STATE_UNKNOWN);
                if (e.contains(TelephonyCallback.EVENT_DATA_ACTIVATION_STATE_CHANGED)) l.cb.onDataActivationStateChanged(TelephonyManager.SIM_ACTIVATION_STATE_UNKNOWN);
                if (e.contains(TelephonyCallback.EVENT_USER_MOBILE_DATA_STATE_CHANGED)) l.cb.onUserMobileDataStateChanged(s.data() != TelephonyManager.DATA_DISCONNECTED);
                if (e.contains(TelephonyCallback.EVENT_DISPLAY_INFO_CHANGED))
                    l.cb.onDisplayInfoChanged(new android.telephony.TelephonyDisplayInfo(s.networkType(), android.telephony.TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NONE, s.roaming()));
                if (e.contains(TelephonyCallback.EVENT_EMERGENCY_NUMBER_LIST_CHANGED)) {
                    Map<Integer, List<EmergencyNumber>> m = new HashMap<>();
                    m.put(s.subscription() ? Modem.SUB : SubscriptionManager.INVALID_SUBSCRIPTION_ID, emergency(s));
                    l.cb.onEmergencyNumberListChanged(m);
                }
                if (e.contains(TelephonyCallback.EVENT_ACTIVE_DATA_SUBSCRIPTION_ID_CHANGED))
                    l.cb.onActiveDataSubIdChanged(s.subscription() ? Modem.SUB : SubscriptionManager.INVALID_SUBSCRIPTION_ID);
                if (e.contains(TelephonyCallback.EVENT_RADIO_POWER_STATE_CHANGED))
                    l.cb.onRadioPowerStateChanged(!s.available() ? TelephonyManager.RADIO_POWER_UNAVAILABLE : s.radioOff() ? TelephonyManager.RADIO_POWER_OFF : TelephonyManager.RADIO_POWER_ON);
                if (e.contains(TelephonyCallback.EVENT_SRVCC_STATE_CHANGED)) l.cb.onSrvccStateChanged(TelephonyManager.SRVCC_STATE_HANDOVER_NONE);
                if (e.contains(TelephonyCallback.EVENT_CALL_ATTRIBUTES_CHANGED)) l.cb.onCallStatesChanged(new ArrayList<>());
                if (l.events.contains(TelephonyCallback.EVENT_CARRIER_NETWORK_CHANGED)) l.cb.onCarrierNetworkChange(networkChange);
                if (l.events.contains(TelephonyCallback.EVENT_CALL_STATE_CHANGED)) l.cb.onCallStateChanged(callState);
                if (l.events.contains(TelephonyCallback.EVENT_LEGACY_CALL_STATE_CHANGED)) l.cb.onLegacyCallStateChanged(callState, callLog(l) ? callNumber : "");
                // TelephonyRegistry's values without reports of a RIL: no barring, no physical channels, no simultaneous calling,
                // no link capacity estimate (INVALID_LCE_LIST); mobile data as the user set it
                if (e.contains(TelephonyCallback.EVENT_BARRING_INFO_CHANGED)) l.cb.onBarringInfoChanged(new android.telephony.BarringInfo());
                if (e.contains(TelephonyCallback.EVENT_PHYSICAL_CHANNEL_CONFIG_CHANGED)) l.cb.onPhysicalChannelConfigChanged(new ArrayList<>());
                if (e.contains(TelephonyCallback.EVENT_DATA_ENABLED_CHANGED)) l.cb.onDataEnabledChanged(s.data() != TelephonyManager.DATA_DISCONNECTED, TelephonyManager.DATA_ENABLED_REASON_USER);
                if (e.contains(TelephonyCallback.EVENT_SIMULTANEOUS_CELLULAR_CALLING_SUBSCRIPTIONS_CHANGED)) l.cb.onSimultaneousCallingStateChanged(new int[0]);
                if (e.contains(TelephonyCallback.EVENT_LINK_CAPACITY_ESTIMATE_CHANGED))
                    l.cb.onLinkCapacityEstimateChanged(new ArrayList<>(List.of(new android.telephony.LinkCapacityEstimate(android.telephony.LinkCapacityEstimate.LCE_TYPE_COMBINED,
                            android.telephony.LinkCapacityEstimate.INVALID, android.telephony.LinkCapacityEstimate.INVALID))));
                // no satellite: not in carrier roaming NTN mode, not eligible, no services, no signal
                if (e.contains(TelephonyCallback.EVENT_CARRIER_ROAMING_NTN_MODE_CHANGED)) l.cb.onCarrierRoamingNtnModeChanged(false);
                if (e.contains(TelephonyCallback.EVENT_CARRIER_ROAMING_NTN_ELIGIBLE_STATE_CHANGED)) l.cb.onCarrierRoamingNtnEligibleStateChanged(false);
                if (e.contains(TelephonyCallback.EVENT_CARRIER_ROAMING_NTN_AVAILABLE_SERVICES_CHANGED)) l.cb.onCarrierRoamingNtnAvailableServicesChanged(new int[0]);
                if (e.contains(TelephonyCallback.EVENT_CARRIER_ROAMING_NTN_SIGNAL_STRENGTH_CHANGED))
                    l.cb.onCarrierRoamingNtnSignalStrengthChanged(new android.telephony.satellite.NtnSignalStrength(android.telephony.satellite.NtnSignalStrength.NTN_SIGNAL_STRENGTH_NONE));
            } catch (RemoteException e) { listeners.remove(l.cb.asBinder()); }
        }
        private volatile int callState = TelephonyManager.CALL_STATE_IDLE;
        private volatile String callNumber = "";
        /** TelephonyRegistry.canReadCallLog: the number only with READ_CALL_LOG. */
        private boolean callLog(Listener l) { return Bluetooth.granted(Manifest.permission.READ_CALL_LOG, l.uid); }
        /** TelephonyRegistry.notifyCallStateForAllSubs: Telecom's call state (PhoneStateBroadcaster); checkNotifyPermission. */
        public void notifyCallStateForAllSubs(int state, String number) {
            if (!granted(Manifest.permission.MODIFY_PHONE_STATE)) { D.log("broker: telephony.registry: notifyCallState() without MODIFY_PHONE_STATE"); return; }
            callState(state, number);
        }
        void callState(int state, String number) {
            callState = state;
            callNumber = state == TelephonyManager.CALL_STATE_IDLE ? "" : number;
            for (Listener l : listeners.values()) try {
                if (l.events.contains(TelephonyCallback.EVENT_CALL_STATE_CHANGED)) l.cb.onCallStateChanged(state);
                if (l.events.contains(TelephonyCallback.EVENT_LEGACY_CALL_STATE_CHANGED)) l.cb.onLegacyCallStateChanged(state, callLog(l) ? callNumber : "");
            } catch (RemoteException e) { listeners.remove(l.cb.asBinder()); }
        }
        public void listenWithEventList(boolean renounceFine, boolean renounceCoarse, int subId, String pkg, String feature, IPhoneStateListener cb, int[] events, boolean notifyNow) {
            Broker.who("telephony.registry.listen");
            Set<Integer> e = new HashSet<>();
            for (int x : events) e.add(x);
            if (e.isEmpty()) { listeners.remove(cb.asBinder()); return; }
            // TelephonyRegistry.checkListenerPermission of the events told here
            if ((e.contains(TelephonyCallback.EVENT_CALL_STATE_CHANGED) || e.contains(TelephonyCallback.EVENT_LEGACY_CALL_STATE_CHANGED)) && targetSdk() >= Build.VERSION_CODES.S)
                if (!allowed(pkg, "listen", PRIVILEGED, READ)) return;
            if (e.contains(TelephonyCallback.EVENT_CALL_FORWARDING_INDICATOR_CHANGED) || e.contains(TelephonyCallback.EVENT_MESSAGE_WAITING_INDICATOR_CHANGED)
                    || e.contains(TelephonyCallback.EVENT_EMERGENCY_NUMBER_LIST_CHANGED))
                if (!allowed(pkg, "listen", PRIVILEGED, READ)) return;
            for (int x : PRECISE_EVENTS) if (e.contains(x)) { precise("listen"); break; }
            for (int x : PRIVILEGED_EVENTS) if (e.contains(x) && !granted(PRIVILEGED)) throw denied("listen", PRIVILEGED);
            use();
            Listener l = new Listener(Binder.getCallingUid(), Binder.getCallingPid(), subId, pkg, cb, e);
            listeners.put(cb.asBinder(), l);
            if (notifyNow) Modem.post(() -> tell(l, true));
        }
        public void addOnSubscriptionsChangedListener(String pkg, String feature, IOnSubscriptionsChangedListener cb) throws RemoteException {
            use();
            subs.put(cb.asBinder(), new Object[] {Binder.getCallingPid(), cb});
            cb.onSubscriptionsChanged();
        }
        public void addOnOpportunisticSubscriptionsChangedListener(String pkg, String feature, IOnSubscriptionsChangedListener cb) {}
        public void removeOnSubscriptionsChangedListener(String pkg, IOnSubscriptionsChangedListener cb) { subs.remove(cb.asBinder()); }
        public void addCarrierConfigChangeListener(ICarrierConfigChangeListener l, String pkg, String feature) { use(); carrierConfigs.addListener(l); }
        /** TelephonyRegistry.notifyCarrierConfigChanged: callers with MODIFY_PHONE_STATE tell the listeners */
        public void notifyCarrierConfigChanged(int phoneId, int sub, int carrierId, int specificCarrierId) {
            if (phoneId != Modem.SLOT) throw new IllegalArgumentException("Invalid phoneId: " + phoneId);
            if (!granted(Manifest.permission.MODIFY_PHONE_STATE)) { D.log("broker: notifyCarrierConfigChanged: caller has no notify permission"); return; }
            carrierConfigs.tell(sub, carrierId, specificCarrierId);
        }
        public void removeCarrierConfigChangeListener(ICarrierConfigChangeListener l, String pkg) { carrierConfigs.removeListener(l); }
        /** TelephonyRegistry.addCarrierPrivilegesCallback: READ_PRIVILEGED_PHONE_STATE, the slot; the state at once */
        public void addCarrierPrivilegesCallback(int phoneId, ICarrierPrivilegesCallback cb, String pkg, String feature) throws RemoteException {
            if (Broker.appOps.checkPackage(Binder.getCallingUid(), pkg) != AppOpsManager.MODE_ALLOWED) throw new SecurityException("Package " + pkg + " does not belong to " + Binder.getCallingUid());
            if (!granted(PRIVILEGED)) throw denied("addCarrierPrivilegesCallback", PRIVILEGED);
            if (phoneId != Modem.SLOT) throw new IllegalArgumentException("Invalid slot index: " + phoneId);
            use();
            privileges.addCallback(cb);
        }
        public void removeCarrierPrivilegesCallback(ICarrierPrivilegesCallback cb, String pkg) { privileges.removeCallback(cb); }
        /** No satellite modem: the listener is checked and kept by nobody (the state never changes). */
        public void addSatelliteStateChangeListener(ISatelliteStateChangeListener l, String pkg, String feature) {
            if (Broker.appOps.checkPackage(Binder.getCallingUid(), pkg) != AppOpsManager.MODE_ALLOWED) throw new SecurityException("Package " + pkg + " does not belong to " + Binder.getCallingUid());
            allowed(pkg, "addSatelliteStateChangeListener", PRIVILEGED, READ, BASIC);
        }
        public void removeSatelliteStateChangeListener(ISatelliteStateChangeListener l, String pkg) {}
        /** TelephonyRegistry.notifyCarrierNetworkChange: carrier privileges on the default subscription */
        public void notifyCarrierNetworkChange(boolean active) {
            if (!carrierPrivileged()) throw new SecurityException("notifyCarrierNetworkChange without carrier privilege");
            carrierNetworkChange(active);
        }
        public void notifyCarrierNetworkChangeForPhoneAndSubId(int phone, int sub, boolean active) {
            if (!granted(Manifest.permission.MODIFY_PHONE_STATE) && !carrierPrivileged()) throw new SecurityException("notifyCarrierNetworkChangeForPhoneAndSubId() requires carrier privileges or MODIFY_PHONE_STATE.");
            if (phone != Modem.SLOT) throw new IllegalArgumentException("Invalid phoneId: " + phone);
            carrierNetworkChange(active);
        }
        private volatile boolean networkChange;
        /** EVENT_CARRIER_NETWORK_CHANGED to its listeners */
        private void carrierNetworkChange(boolean active) {
            networkChange = active;
            for (Listener l : listeners.values())
                if (l.events.contains(TelephonyCallback.EVENT_CARRIER_NETWORK_CHANGED))
                    try { l.cb.onCarrierNetworkChange(active); } catch (RemoteException e) { listeners.remove(l.cb.asBinder()); }
        }
    }
    /** App process: the system properties TelephonyManager reads (TelephonyProperties), from the first look at "phone" or "isub" on. */
    static final class Props extends Binder {
        private static Props one;
        static synchronized void register(IBinder registry) {
            if (one != null || registry == null) return;
            one = new Props();
            Parcel d = Parcel.obtain(registry), r = Parcel.obtain();   // crafted for the broker's RPC session
            try {
                d.writeInterfaceToken("android.os.IBinder");
                d.writeStrongBinder(one);
                registry.transact(PROPERTIES, d, r, 0);
                r.readException();
                set(r.createStringArray());
            } catch (RemoteException e) { D.log("app: telephony properties: " + e); }
            finally { d.recycle(); r.recycle(); }
        }
        private static void set(String[] kv) {
            for (int i = 0; i + 1 < kv.length; i += 2)   // sysprop lists, one phone
                android.os.SystemProperties.set(kv[i], kv[i].equals("gsm.version.baseband") || kv[i].contains("alpha") ? kv[i + 1].replace("\\", "\\\\").replace(",", "\\,") : kv[i + 1]);
        }
        @Override protected boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
            if (code != PROPERTIES) return super.onTransact(code, d, r, f);
            d.enforceInterface("android.os.IBinder");
            set(d.createStringArray());
            return true;
        }
    }

    // ---- PhoneInterfaceManager
    final class Phone extends ITelephony.Stub {
        @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
        }
        private boolean slot(int s) { return s == Modem.SLOT || s == Integer.MAX_VALUE; }   // PhoneFactory.DEFAULT_PHONE_ID: without a subscription
        public boolean hasIccCard() { return st().hasSim(); }
        public boolean hasIccCardUsingSlotIndex(int slot) { return slot(slot) && st().hasSim(); }
        public int getSimStateForSlotIndex(int slot) { return slot(slot) ? st().simState() : TelephonyManager.SIM_STATE_UNKNOWN; }
        private int type(String pkg, String what) { return allowed(pkg, what, PRIVILEGED, READ, BASIC) ? st().networkType() : TelephonyManager.NETWORK_TYPE_UNKNOWN; }
        public int getNetworkTypeForSubscriber(int sub, String pkg, String feature) { return type(pkg, "getNetworkTypeForSubscriber"); }
        public int getDataNetworkType(String pkg, String feature) { return type(pkg, "getDataNetworkType"); }
        public int getDataNetworkTypeForSubscriber(int sub, String pkg, String feature) { return type(pkg, "getDataNetworkTypeForSubscriber"); }
        public int getVoiceNetworkTypeForSubscriber(int sub, String pkg, String feature) {
            int t = type(pkg, "getVoiceNetworkTypeForSubscriber");
            return st().voice() == ServiceState.STATE_IN_SERVICE ? t : TelephonyManager.NETWORK_TYPE_UNKNOWN;
        }
        public String getNetworkCountryIsoForPhone(int phone) { return slot(phone) ? Modem.State.country(st().operatorNumeric()) : ""; }
        public ServiceState getServiceStateForSlot(int slot, boolean renounceFine, boolean renounceCoarse, String pkg, String feature) {
            if (!allowed(pkg, "getServiceStateForSlot", PRIVILEGED, READ, BASIC) || !slot(slot)) return null;
            return sanitized(st().service(), Binder.getCallingUid());
        }
        public int getDataState() { return st().data(); }
        public int getDataStateForSubId(int sub) { return st().data(); }
        public int getDataActivity() { return TelephonyManager.DATA_ACTIVITY_NONE; }
        public int getDataActivityForSubId(int sub) { return TelephonyManager.DATA_ACTIVITY_NONE; }
        public boolean isUserDataEnabled(int sub) { return st().data() != TelephonyManager.DATA_DISCONNECTED; }
        public boolean isDataEnabled(int sub) { return isUserDataEnabled(sub); }
        public boolean isDataEnabledForReason(int sub, int reason) { return isUserDataEnabled(sub); }
        public boolean isDataConnectivityPossible(int sub) { return st().registered(); }
        public boolean isDataRoamingEnabled(int sub) { return false; }
        public int getCallState() { return phoneState(); }
        public int getCallStateForSubscription(int sub, String pkg, String feature) {
            if (targetSdk() >= Build.VERSION_CODES.S) allowed(pkg, "getCallState", PRIVILEGED, READ);
            return sub == Modem.SUB ? phoneState() : TelephonyManager.CALL_STATE_IDLE;
        }
        public boolean isRadioOnForSubscriberWithFeature(int sub, String pkg, String feature) { return allowed(pkg, "isRadioOn", PRIVILEGED, READ) && !st().radioOff(); }
        /** getRadioPowerState: the modem's radio (CommandsInterface.getRadioState); unavailable without a working modem */
        public int getRadioPowerState(int slot, String pkg, String feature) {
            if (slot != Modem.SLOT || !allowed(pkg, "getRadioPowerState", PRIVILEGED, READ)) return TelephonyManager.RADIO_POWER_UNAVAILABLE;
            feature(pkg, PackageManager.FEATURE_TELEPHONY_RADIO_ACCESS, "getRadioPowerState");
            Modem.State s = st();
            if (!s.available()) return TelephonyManager.RADIO_POWER_UNAVAILABLE;
            return s.radioOff() ? TelephonyManager.RADIO_POWER_OFF : TelephonyManager.RADIO_POWER_ON;
        }
        /** getVoiceActivationState: SimActivationTracker's state, which only a carrier activation app sets: unknown */
        public int getVoiceActivationState(int sub, String pkg) {
            if (!granted(PRIVILEGED)) throw denied("getVoiceActivationState", PRIVILEGED);
            feature(pkg, PackageManager.FEATURE_TELEPHONY_CALLING, "getVoiceActivationState");
            return TelephonyManager.SIM_ACTIVATION_STATE_UNKNOWN;
        }
        public int getDataActivationState(int sub, String pkg) {
            if (!granted(PRIVILEGED)) throw denied("getDataActivationState", PRIVILEGED);
            feature(pkg, PackageManager.FEATURE_TELEPHONY_DATA, "getDataActivationState");
            return TelephonyManager.SIM_ACTIVATION_STATE_UNKNOWN;
        }
        /** requestNumberVerification: MODIFY_PHONE_STATE and the authorized package (NumberVerification) */
        public void requestNumberVerification(PhoneNumberRange range, long timeoutMillis, INumberVerificationCallback cb, String pkg) {
            if (!granted(Manifest.permission.MODIFY_PHONE_STATE)) throw new SecurityException("Caller must hold the MODIFY_PHONE_STATE permission");
            if (Broker.appOps.checkPackage(Binder.getCallingUid(), pkg) != AppOpsManager.MODE_ALLOWED) throw new SecurityException("Package " + pkg + " does not belong to " + Binder.getCallingUid());
            String authorized = NumberVerification.authorizedPackage();
            if (!android.text.TextUtils.equals(pkg, authorized))
                throw new SecurityException("Calling package must be configured in the device config: calling package: " + pkg + ", configured package: " + authorized);
            feature(pkg, PackageManager.FEATURE_TELEPHONY_CALLING, "requestNumberVerification");
            if (range == null) throw new NullPointerException("Range must be non-null");
            Modem.State s = st();
            NumberVerification.request(range, cb, Math.min(timeoutMillis, TelephonyManager.getMaxNumberVerificationTimeoutMillis()), s.registered(), false, true);
        }
        /** TelephonyShellCommand, its numverify commands (the shell only) */
        @Override public void onShellCommand(java.io.FileDescriptor in, java.io.FileDescriptor out, java.io.FileDescriptor err, String[] a,
                android.os.ShellCallback cb, android.os.ResultReceiver rr) {
            new ShellCmd() {
                @Override public int onCommand(String cmd) {
                    if ("emergency-number-test-mode".equals(cmd)) return emergencyTestMode(this);
                    if (!"numverify".equals(cmd)) return unknown(cmd, "numverify, emergency-number-test-mode");
                    String sub = getNextArg();
                    if (sub == null) { onHelp(); return 0; }
                    int uid = Binder.getCallingUid();
                    if (uid != android.os.Process.SHELL_UID && uid != android.os.Process.ROOT_UID) { getErrPrintWriter().println("Error: Only shell user can call it"); return -1; }
                    switch (sub) {
                        case "override-package": NumberVerification.overridePackage(getNextArg()); return 0;
                        case "fake-call": {
                            String number = getNextArg(), country = getNextArg();
                            if (country == null) country = java.util.Locale.getDefault().getCountry();
                            getOutPrintWriter().println(NumberVerification.incoming(number, country) ? "1" : "0");
                            return 0;
                        }
                        default: return -1;
                    }
                }
                @Override public void onHelp() {
                    getOutPrintWriter().println("  numverify override-package PACKAGE_NAME;\n  numverify fake-call NUMBER <NETWORK_COUNTRY_ISO>");
                }
            }.exec(this, in, out, err, a, cb, rr);
        }
        /** TelephonyShellCommand.handleEmergencyNumberTestModeCommand: -a NUMBER[:normal|emergency|unknown], -c, -r NUMBER, -p */
        private int emergencyTestMode(ShellCmd c) {
            java.io.PrintWriter err = c.getErrPrintWriter();
            String opt = c.getNextOption();
            if (opt == null) { c.getOutPrintWriter().println("Emergency Number Test Mode Commands:\n  emergency-number-test-mode -a <NUMBER>[:<ROUTING>] | -c | -r <NUMBER> | -p"); return 0; }
            switch (opt) {
                case "-a": {
                    String[] p = c.getNextArgRequired().split(":");
                    if (!EmergencyNumber.validateEmergencyNumberAddress(p[0])) { err.println("An emergency number (only allow '0'-'9', '*', '#' or '+') needs to be specified after -a in the command "); return -1; }
                    int routing = EmergencyNumber.EMERGENCY_CALL_ROUTING_UNKNOWN;
                    if (p.length > 1) switch (p[1].toLowerCase(java.util.Locale.ROOT)) {
                        case "emergency": routing = EmergencyNumber.EMERGENCY_CALL_ROUTING_EMERGENCY; break;
                        case "normal": routing = EmergencyNumber.EMERGENCY_CALL_ROUTING_NORMAL; break;
                        case "unknown": break;
                        default: err.println("\"" + p[1] + "\" is not a valid specification for emergency call routing. Please enter either \"normal\", \"unknown\", or \"emergency\" for call routing. (-a 1234:normal)"); return -1;
                    }
                    testEmergency.removeIf(e -> e.getNumber().equals(p[0]));
                    updateEmergencyNumberListTestMode(1, new EmergencyNumber(p[0], "", "", EmergencyNumber.EMERGENCY_SERVICE_CATEGORY_UNSPECIFIED, new ArrayList<>(), EmergencyNumber.EMERGENCY_NUMBER_SOURCE_TEST, routing));
                    return 0;
                }
                case "-c": updateEmergencyNumberListTestMode(2, null); return 0;
                case "-r": {
                    String n = c.getNextArgRequired();
                    if (!EmergencyNumber.validateEmergencyNumberAddress(n)) { err.println("An emergency number (only allow '0'-'9', '*', '#' or '+') needs to be specified after -r in the command "); return -1; }
                    for (EmergencyNumber e : new ArrayList<>(testEmergency)) if (e.getNumber().equals(n)) updateEmergencyNumberListTestMode(3, e);
                    return 0;
                }
                case "-p": for (String n : getEmergencyNumberListTestMode()) c.getOutPrintWriter().println(n); return 0;
                default: c.onHelp(); return 0;
            }
        }
        /** getHalVersion: there is no radio HAL (the modem is ModemManager's): HalVersion.UNKNOWN */
        public int getHalVersion(int service) { return -1; }
        public String getImeiForSlot(int slot, String pkg, String feature) { return identifiers("getImeiForSlot") && slot(slot) ? st().imei() : null; }
        public String getDeviceIdWithFeature(String pkg, String feature) { return identifiers("getDeviceId") ? st().imei() : null; }
        public String getPrimaryImei(String pkg, String feature) { return identifiers("getPrimaryImei") ? st().imei() : null; }
        public String getTypeAllocationCodeForSlot(int slot) { String i = st().imei(); return slot(slot) && i.length() >= 8 ? i.substring(0, 8) : null; }
        public String getLine1NumberForDisplay(int sub, String pkg, String feature) { number(pkg, "getLine1NumberForDisplay"); return null; }   // none set
        public String getLine1AlphaTagForDisplay(int sub, String pkg, String feature) { return null; }
        public Map<Integer, List<EmergencyNumber>> getEmergencyNumberList(String pkg, String feature) {
            if (!allowed(pkg, "getEmergencyNumberList", PRIVILEGED, READ)) return new HashMap<>();
            Modem.State s = st();
            Map<Integer, List<EmergencyNumber>> m = new HashMap<>();
            m.put(s.subscription() ? Modem.SUB : SubscriptionManager.INVALID_SUBSCRIPTION_ID, emergency(s));
            return m;
        }
        /** PhoneInterfaceManager.getDefaultRespondViaMessageApplication (INTERACT_ACROSS_USERS): SmsApplication's answer, the
         *  RESPOND_VIA_MESSAGE service of the default SMS app (Telecom's reply with a text) */
        public android.content.ComponentName getDefaultRespondViaMessageApplication(int userId, boolean update) {
            if (!granted(Manifest.permission.INTERACT_ACROSS_USERS)) throw denied("getDefaultRespondViaMessageApplication", Manifest.permission.INTERACT_ACROSS_USERS);
            long t = Binder.clearCallingIdentity();
            try { return com.android.internal.telephony.SmsApplication.getDefaultRespondViaMessageApplicationAsUser(Broker.context, update, android.os.UserHandle.of(userId)); }
            finally { Binder.restoreCallingIdentity(t); }
        }
        /** PhoneInterfaceManager.getPhoneCapability: one modem with one SIM (PhoneConfigurationManager's static capability) */
        public android.telephony.PhoneCapability getPhoneCapability() { privileged("getPhoneCapability"); return android.telephony.PhoneCapability.DEFAULT_SSSS_CAPABILITY; }
        /** PhoneInterfaceManager.isInEmergencySmsMode (READ_PRIVILEGED_PHONE_STATE): after an emergency SMS; none is sent
         *  over ModemManager (no emergency SMS mode), so never. */
        public boolean isInEmergencySmsMode() { if (!granted(PRIVILEGED)) throw denied("isInEmergencySmsMode", PRIVILEGED); return false; }
        public boolean isEmergencyNumber(String number, boolean exact) {
            String n = PhoneNumberUtils.extractNetworkPortion(number);
            return emergency(st()).stream().anyMatch(e -> e.getNumber().equals(n));
        }
        /** EmergencyNumberTracker.executeEmergencyNumberTestModeCommand (the shell only): add (1, if not an emergency number
         *  yet), reset (2), remove (3) a test number; the listeners hear the new list. */
        public void updateEmergencyNumberListTestMode(int action, EmergencyNumber num) {
            ShellCmd.shellOnly();
            switch (action) {
                case 1: if (!isEmergencyNumber(num.getNumber(), true)) testEmergency.add(num); break;
                case 2: testEmergency.clear(); break;
                case 3: testEmergency.remove(num); break;
                default: return;
            }
            registry.emergencyChanged();
        }
        public List<String> getEmergencyNumberListTestMode() {
            ShellCmd.shellOnly();
            List<String> l = new ArrayList<>();
            for (EmergencyNumber e : emergency(st())) if (!l.contains(e.getNumber())) l.add(e.getNumber());
            return l;
        }
        /** SignalStrengthController's last value; no permission. */
        public SignalStrength getSignalStrength(int sub) { return sub == Modem.SUB || sub == SubscriptionManager.DEFAULT_SUBSCRIPTION_ID ? st().signalStrength() : null; }
        public List<CellInfo> getAllCellInfo(String pkg, String feature) { return allowed(pkg, "getAllCellInfo", Manifest.permission.ACCESS_FINE_LOCATION) ? cells() : new ArrayList<>(); }
        public CellIdentity getCellLocation(String pkg, String feature) {
            if (!allowed(pkg, "getCellLocation", Manifest.permission.ACCESS_FINE_LOCATION)) return null;
            List<CellInfo> l = cells();
            return l.isEmpty() ? null : l.get(0).getCellIdentity();
        }
        // carrier privileges (CarrierPrivilegesTracker of the slot's phone)
        public int getCarrierPrivilegeStatus(int sub) {
            feature(caller(), PackageManager.FEATURE_TELEPHONY_SUBSCRIPTION, "getCarrierPrivilegeStatus");
            return sub == Modem.SUB ? privileges.statusForUid(Binder.getCallingUid()) : TelephonyManager.CARRIER_PRIVILEGE_STATUS_NO_ACCESS;
        }
        public int getCarrierPrivilegeStatusForUid(int sub, int uid) {
            if (!granted(PRIVILEGED)) throw denied("getCarrierPrivilegeStatusForUid", PRIVILEGED);
            feature(caller(), PackageManager.FEATURE_TELEPHONY_SUBSCRIPTION, "getCarrierPrivilegeStatusForUid");
            return sub == Modem.SUB ? privileges.statusForUid(uid) : TelephonyManager.CARRIER_PRIVILEGE_STATUS_NO_ACCESS;
        }
        public int checkCarrierPrivilegesForPackage(int sub, String pkg) {
            if (!granted(PRIVILEGED)) throw denied("checkCarrierPrivilegesForPackage", PRIVILEGED);
            feature(caller(), PackageManager.FEATURE_TELEPHONY_SUBSCRIPTION, "checkCarrierPrivilegesForPackage");
            if (android.text.TextUtils.isEmpty(pkg) || sub != Modem.SUB) return TelephonyManager.CARRIER_PRIVILEGE_STATUS_NO_ACCESS;
            return privileges.statusForPackage(pkg);
        }
        public int checkCarrierPrivilegesForPackageAnyPhone(String pkg) {
            if (!granted(PRIVILEGED)) throw denied("checkCarrierPrivilegesForPackageAnyPhone", PRIVILEGED);
            feature(caller(), PackageManager.FEATURE_TELEPHONY_SUBSCRIPTION, "checkCarrierPrivilegesForPackageAnyPhone");
            return android.text.TextUtils.isEmpty(pkg) ? TelephonyManager.CARRIER_PRIVILEGE_STATUS_NO_ACCESS : privileges.statusForPackage(pkg);
        }
        public List<String> getPackagesWithCarrierPrivileges(int phone) {
            if (!granted(PRIVILEGED)) throw denied("getPackagesWithCarrierPrivileges", PRIVILEGED);
            feature(caller(), PackageManager.FEATURE_TELEPHONY_SUBSCRIPTION, "getPackagesWithCarrierPrivileges");
            return phone == Modem.SLOT ? privileges.packages() : new ArrayList<>();
        }
        public List<String> getPackagesWithCarrierPrivilegesForAllPhones() {
            if (!granted(PRIVILEGED)) throw denied("getPackagesWithCarrierPrivilegesForAllPhones", PRIVILEGED);
            feature(caller(), PackageManager.FEATURE_TELEPHONY_SUBSCRIPTION, "getPackagesWithCarrierPrivilegesForAllPhones");
            return privileges.packages();
        }
        /** setCarrierTestOverride: MODIFY_PHONE_STATE; the carrier privilege rules of the test (the SIM's other values come
         *  from ModemManager and are not overridden here) */
        public void setCarrierTestOverride(int sub, String mccmnc, String imsi, String iccid, String gid1, String gid2, String plmn, String spn, String rules, String apn) {
            if (!granted(Manifest.permission.MODIFY_PHONE_STATE)) throw denied("setCarrierTestOverride", Manifest.permission.MODIFY_PHONE_STATE);
            if (sub != Modem.SUB) { D.log("broker: setCarrierTestOverride fails with invalid subId: " + sub); return; }
            long t = Binder.clearCallingIdentity();
            try { privileges.testRules(rules); } finally { Binder.restoreCallingIdentity(t); }
        }
        /** setCarrierServicePackageOverride: the shell only */
        public void setCarrierServicePackageOverride(int sub, String pkg, String callingPackage) {
            if (Binder.getCallingUid() != android.os.Process.SHELL_UID && Binder.getCallingUid() != android.os.Process.ROOT_UID)
                throw new SecurityException("setCarrierServicePackageOverride: Only shell user can call it");
            if (sub != Modem.SUB || !st().subscription()) throw new IllegalArgumentException("No phone for subid");
            long t = Binder.clearCallingIdentity();
            try { privileges.testCarrierService(pkg); } finally { Binder.restoreCallingIdentity(t); }
        }
        public String getCarrierServicePackageNameForLogicalSlot(int slot) {
            if (!granted(PRIVILEGED)) throw denied("getCarrierServicePackageNameForLogicalSlot", PRIVILEGED);
            feature(caller(), PackageManager.FEATURE_TELEPHONY_SUBSCRIPTION, "getCarrierServicePackageNameForLogicalSlot");
            return slot == Modem.SLOT ? privileges.service() : null;
        }
        /** CarrierResolver of the loaded SIM (no permission, as PhoneInterfaceManager). */
        private CarrierIds.Carrier resolved(int sub) {
            Modem.State s = st();
            if (sub != Modem.SUB || !s.loaded()) return CarrierIds.UNKNOWN;
            long t = Binder.clearCallingIdentity();
            try { return CarrierIds.resolve(s.simOperator(), s.imsi(), s.iccId(), s.simName()); } finally { Binder.restoreCallingIdentity(t); }
        }
        public int getSubscriptionCarrierId(int sub) { return resolved(sub).id; }
        public String getSubscriptionCarrierName(int sub) { return resolved(sub).name; }
        public boolean isConcurrentVoiceAndDataAllowed(int sub) { return false; }
        public boolean isWorldPhone(int sub, String pkg, String feature) { return false; }
        public boolean isTtyModeSupported() { return false; }
        public boolean isRttSupported(int sub) { return false; }
        public boolean isHearingAidCompatibilitySupported() { return false; }
        public boolean isVideoCallingEnabled(String pkg, String feature) { return false; }
        public boolean canChangeDtmfToneLength(int sub, String pkg, String feature) { return false; }
        public int isMultiSimSupported(String pkg, String feature) { return TelephonyManager.MULTISIM_NOT_SUPPORTED_BY_HARDWARE; }
        public String getVisualVoicemailPackageName(String pkg, String feature, int sub) { return null; }
        public String[] getForbiddenPlmns(int sub, int app, String pkg, String feature) { return new String[0]; }
        /** PhoneUtils.makePstnPhoneAccountHandle of the subscription, if the modem makes calls. */
        public PhoneAccountHandle getPhoneAccountHandleForSubscriptionId(int sub) { return pstn != null && sub == Modem.SUB && st().subscription() ? Pstn.HANDLE : null; }
        public int getCardIdForDefaultEuicc(int sub, String pkg) { return TelephonyManager.UNINITIALIZED_CARD_ID; }
        public String getSimLocaleForSubscriber(int sub) { return null; }
        /** The caller's first package (TelephonyManager without a context asks for it). */
        public String getCurrentPackageName() { String[] p = Broker.pm.getPackagesForUid(Binder.getCallingUid()); return p == null || p.length == 0 ? null : p[0]; }
        /** No carrier list (carrier_list.pb) here: every carrier is unknown, so no specific id or name either. */
        public int getSubscriptionSpecificCarrierId(int sub) { return resolved(sub).specificId; }
        public String getSubscriptionSpecificCarrierName(int sub) { return resolved(sub).specificName; }
        /** CarrierResolver.getCarrierIdFromMccMnc; with subscription: the SIM's carrier if it has this MCC/MNC. */
        public int getCarrierIdFromMccMnc(int slot, String mccmnc, boolean subscription) {
            if (subscription && slot == Modem.SLOT && mccmnc != null && mccmnc.equals(st().simOperator())) return resolved(Modem.SUB).id;
            long t = Binder.clearCallingIdentity();
            try { return mccmnc == null ? TelephonyManager.UNKNOWN_CARRIER_ID : CarrierIds.fromMccMnc(mccmnc); } finally { Binder.restoreCallingIdentity(t); }
        }
        /** The carrier config's value, else the platform's (config_mms_user_agent[_profile_url]). */
        private String mms(String key, String res) {
            String v = CarrierConfigManager.getDefaultConfig().getString(key);
            return v != null && !v.isEmpty() ? v : android.content.res.Resources.getSystem().getString(android.content.res.Resources.getSystem().getIdentifier(res, "string", "android"));
        }
        public String getMmsUserAgent(int sub) { return mms(CarrierConfigManager.KEY_MMS_USER_AGENT_STRING, "config_mms_user_agent"); }
        public String getMmsUAProfUrl(int sub) { return mms(CarrierConfigManager.KEY_MMS_UA_PROF_URL_STRING, "config_mms_user_agent_profile_url"); }
        /** Phone.getDeviceSvn: ModemManager gives no software version number (as getDeviceSvnUsingSubId). */
        public String getDeviceSoftwareVersionForSlot(int slot, String pkg, String feature) {
            try { if (!slot(slot) || !allowed(pkg, "getDeviceSoftwareVersionForSlot", PRIVILEGED, READ)) return null; } catch (SecurityException e) { return null; }
            return null;
        }
        /** No cells from ModemManager (getAllCellInfo): the update is an empty list. */
        public void requestCellInfoUpdate(int sub, ICellInfoCallback cb, String pkg, String feature) throws RemoteException {
            if (Broker.appOps.checkPackage(Binder.getCallingUid(), pkg) != AppOpsManager.MODE_ALLOWED) throw new SecurityException("Package " + pkg + " does not belong to " + Binder.getCallingUid());
            if (!granted(Manifest.permission.ACCESS_FINE_LOCATION)) throw new SecurityException("Not allowed to access cell info");
            cb.onCellInfo(cells());
        }
        /** PickSmsSubscriptionActivity with the one subscription there is (or none). */
        public void enqueueSmsPickResult(String pkg, String tag, com.android.internal.telephony.IIntegerConsumer result) throws RemoteException {
            if (pkg == null) pkg = getCurrentPackageName();
            if (!allowed(pkg, "Sending message", SEND)) throw new SecurityException("Requires SEND_SMS permission to perform this operation");
            result.accept(st().subscription() ? Modem.SUB : SubscriptionManager.INVALID_SUBSCRIPTION_ID);
        }
        /** No premium capabilities without the carrier's slicing config. */
        public boolean isPremiumCapabilityAvailableForPurchase(int capability, int sub) {
            if (!granted(BASIC) && !granted(PRIVILEGED)) throw denied("isPremiumCapabilityAvailableForPurchase", BASIC);
            return false;
        }
        /** The radio HAL capabilities are not known from ModemManager: none. */
        public boolean isRadioInterfaceCapabilitySupported(String capability) { return false; }
        /** Read privileged only (no carrier privileges here); the card details (EID, ports) are not from ModemManager. */
        public List<UiccCardInfo> getUiccCardsInfo(String pkg) {
            if (Broker.appOps.checkPackage(Binder.getCallingUid(), pkg) != AppOpsManager.MODE_ALLOWED) throw new SecurityException("Package " + pkg + " does not belong to " + Binder.getCallingUid());
            if (!granted(PRIVILEGED)) throw new SecurityException("Caller does not have permission.");
            return new ArrayList<>();
        }
        /** PhoneInterfaceManager.getCertsFromCarrierPrivilegeAccessRules: READ_PRIVILEGED_PHONE_STATE; the UICC profile's rules. */
        public List<String> getCertsFromCarrierPrivilegeAccessRules(int sub) {
            if (!granted(PRIVILEGED)) throw denied("getCertsFromCarrierPrivilegeAccessRules", PRIVILEGED);
            if (sub != Modem.SUB) return null;
            long t = Binder.clearCallingIdentity();
            try { return privileges.simRuleCertificates(); } finally { Binder.restoreCallingIdentity(t); }
        }
        /** PhoneInterfaceManager.getUiccSlotsInfo: the one slot, a removable physical SIM with one port (logical slot 0);
         *  the card id of a card that is not an eUICC is its ICCID without trailing Fs. */
        public android.telephony.UiccSlotInfo[] getUiccSlotsInfo(String pkg) {
            if (Broker.appOps.checkPackage(Binder.getCallingUid(), pkg) != AppOpsManager.MODE_ALLOWED) throw new SecurityException("Package " + pkg + " does not belong to " + Binder.getCallingUid());
            if (!granted(PRIVILEGED)) throw denied("getUiccSlotsInfo", PRIVILEGED);
            feature(pkg, SUBSCRIPTION, "getUiccSlotsInfo");
            long t = Binder.clearCallingIdentity();
            try {
                int state = st().simState();
                String iccId = st().iccId().replaceFirst("(?i)f*$", "");   // IccUtils.stripTrailingFs
                if (iccId != null && iccId.isEmpty()) iccId = null;
                int card = state == TelephonyManager.SIM_STATE_ABSENT ? android.telephony.UiccSlotInfo.CARD_STATE_INFO_ABSENT
                        : state == TelephonyManager.SIM_STATE_CARD_IO_ERROR ? android.telephony.UiccSlotInfo.CARD_STATE_INFO_ERROR
                        : state == TelephonyManager.SIM_STATE_CARD_RESTRICTED ? android.telephony.UiccSlotInfo.CARD_STATE_INFO_RESTRICTED
                        : android.telephony.UiccSlotInfo.CARD_STATE_INFO_PRESENT;
                List<android.telephony.UiccPortInfo> ports = new ArrayList<>();
                ports.add(new android.telephony.UiccPortInfo(iccId, TelephonyManager.DEFAULT_PORT_INDEX, Modem.SLOT, card == android.telephony.UiccSlotInfo.CARD_STATE_INFO_PRESENT));
                android.telephony.UiccSlotInfo i = new android.telephony.UiccSlotInfo(false, iccId, card, false, true, ports);
                i.setLogicalSlotAccessRestricted(android.app.compat.CompatChanges.isChangeEnabled(GET_API_SIGNATURES_FROM_UICC_PORT_INFO, Binder.getCallingUid()));
                return new android.telephony.UiccSlotInfo[] {i};
            } finally { Binder.restoreCallingIdentity(t); }
        }
        /** PhoneInterfaceManager.GET_API_SIGNATURES_FROM_UICC_PORT_INFO (apps from T on use UiccPortInfo) */
        private static final long GET_API_SIGNATURES_FROM_UICC_PORT_INFO = 202110963L;
        /** The SIM's EHPLMN list is not read from ModemManager: none. */
        public List<String> getEquivalentHomePlmns(int sub, String pkg, String feature) {
            if (!allowed(pkg, "getEquivalentHomePlmns", PRIVILEGED, READ)) throw new SecurityException("Requires READ_PHONE_STATE permission.");
            return new ArrayList<>();
        }

        // What ModemManager does not offer: no radio access settings, network selection, SIM channels, IMS, USSD, slicing.
        // The checks are PhoneInterfaceManager's; a caller who passes them gets what the phone answers without the function.
        private boolean sub(int sub) { return sub == Modem.SUB && st().subscription(); }
        private static final String RADIO = PackageManager.FEATURE_TELEPHONY_RADIO_ACCESS, SUBSCRIPTION = PackageManager.FEATURE_TELEPHONY_SUBSCRIPTION,
                CALLING = PackageManager.FEATURE_TELEPHONY_CALLING, DATA = PackageManager.FEATURE_TELEPHONY_DATA, IMS = PackageManager.FEATURE_TELEPHONY_IMS;
        /** PhoneUtils.getSubIdForPhoneAccountHandle: the PSTN account of a subscription has its ICCID as id; Telecom has none. */
        public int getSubIdForPhoneAccountHandle(PhoneAccountHandle h, String pkg, String feature) {
            if (!allowed(pkg, "getSubIdForPhoneAccountHandle", PRIVILEGED, READ)) throw new SecurityException("Requires READ_PHONE_STATE permission.");
            return SubscriptionManager.INVALID_SUBSCRIPTION_ID;
        }
        /** Phone.getAllowedNetworkTypes: nothing restricted (no reason has been set). */
        public long getAllowedNetworkTypesForReason(int sub, int reason) {
            precise("getAllowedNetworkTypesForReason");
            feature(caller(), RADIO, "getAllowedNetworkTypesForReason");
            return TelephonyManager.getAllNetworkTypesBitmask();
        }
        public boolean setAllowedNetworkTypesForReason(int sub, int reason, long types, String pkg) {
            modify("setAllowedNetworkTypesForReason");
            feature(caller(), RADIO, "setAllowedNetworkTypesForReason");
            return false;
        }
        public int getRadioAccessFamily(int phone, String pkg) {
            if (phone != Modem.SLOT) return android.telephony.RadioAccessFamily.RAF_UNKNOWN;
            privileged("getRadioAccessFamily");
            feature(pkg, RADIO, "getRadioAccessFamily");
            return android.telephony.RadioAccessFamily.RAF_UNKNOWN;
        }
        public int getNetworkSelectionMode(int sub) {
            precise("getNetworkSelectionMode");
            feature(caller(), RADIO, "getNetworkSelectionMode");
            return TelephonyManager.NETWORK_SELECTION_MODE_UNKNOWN;
        }
        public String getManualNetworkSelectionPlmn(int sub) {
            precise("getManualNetworkSelectionPlmn");
            feature(caller(), RADIO, "getManualNetworkSelectionPlmn");
            if (!sub(sub)) throw new IllegalArgumentException("Invalid Subscription Id: " + sub);
            return "";
        }
        public boolean isManualNetworkSelectionAllowed(int sub) {
            privileged("isManualNetworkSelectionAllowed");
            feature(caller(), RADIO, "isManualNetworkSelectionAllowed");
            return false;
        }
        public void setNetworkSelectionModeAutomatic(int sub) { modify("setNetworkSelectionModeAutomatic"); feature(caller(), RADIO, "setNetworkSelectionModeAutomatic"); }
        public boolean setNetworkSelectionModeManual(int sub, OperatorInfo op, boolean persist) {
            modify("setNetworkSelectionModeManual");
            feature(caller(), RADIO, "setNetworkSelectionModeManual");
            return false;
        }
        /** No scan in ModemManager's 3GPP interface that the phone could report cell by cell. */
        public int requestNetworkScan(int sub, boolean renounceFine, NetworkScanRequest r, android.os.Messenger m, IBinder b, String pkg, String feature) {
            modify("requestNetworkScan");
            feature(pkg, RADIO, "requestNetworkScan");
            return TelephonyScanManager.INVALID_SCAN_ID;
        }
        public void stopNetworkScan(int sub, int scan) { modify("stopNetworkScan"); feature(caller(), RADIO, "stopNetworkScan"); }
        public boolean isModemEnabledForSlot(int slot, String pkg, String feature) {
            if (slot != Modem.SLOT) return false;
            if (!allowed(pkg, "isModemEnabledForSlot", PRIVILEGED, READ)) throw new SecurityException("Caller has no permission.");
            feature(pkg, RADIO, "isModemEnabledForSlot");
            return !st().radioOff();
        }
        public boolean rebootModem(int slot) { modify("rebootModem"); feature(caller(), RADIO, "rebootModem"); return false; }
        public void switchMultiSimConfig(int n) { modify("switchMultiSimConfig"); feature(caller(), SUBSCRIPTION, "switchMultiSimConfig"); }
        public boolean doesSwitchMultiSimConfigTriggerReboot(int sub, String pkg, String feature) {
            if (!allowed(pkg, "doesSwitchMultiSimConfigTriggerReboot", PRIVILEGED, READ)) return false;
            feature(pkg, SUBSCRIPTION, "doesSwitchMultiSimConfigTriggerReboot");
            return false;
        }
        public void setDataEnabledForReason(int sub, int reason, boolean on, String pkg) {
            if (reason == TelephonyManager.DATA_ENABLED_REASON_CARRIER) carrier("setDataEnabledForReason");
            modify("setDataEnabledForReason");
            feature(pkg, DATA, "setDataEnabledForReason");
        }
        /** No signal strength reports from ModemManager to tune. */
        public void setSignalStrengthUpdateRequest(int sub, SignalStrengthUpdateRequest r, String pkg) { modify("setSignalStrengthUpdateRequest"); feature(pkg, RADIO, "setSignalStrengthUpdateRequest"); }
        public void clearSignalStrengthUpdateRequest(int sub, SignalStrengthUpdateRequest r, String pkg) { modify("clearSignalStrengthUpdateRequest"); feature(pkg, RADIO, "clearSignalStrengthUpdateRequest"); }
        /** requestCellInfoUpdateInternal with the caller's work source: as requestCellInfoUpdate. */
        public void requestCellInfoUpdateWithWorkSource(int sub, ICellInfoCallback cb, String pkg, String feature, android.os.WorkSource ws) throws RemoteException {
            modify("requestCellInfoUpdateWithWorkSource");
            requestCellInfoUpdate(sub, cb, pkg, feature);
        }
        /** The location of the service state is not kept per package here (getServiceStateForSlot sanitizes per caller). */
        public void updateServiceLocationWithPackageName(String pkg) {
            if (Broker.appOps.checkPackage(Binder.getCallingUid(), pkg) != AppOpsManager.MODE_ALLOWED) throw new SecurityException("Package " + pkg + " does not belong to " + Binder.getCallingUid());
        }
        /** No slicing config without a 5G network that sends one: the request fails as the modem's would. */
        public void getSlicingConfig(android.os.ResultReceiver cb) {
            privileged("getSlicingConfig");
            feature(caller(), RADIO, "getSlicingConfig");
            cb.send(TelephonyManager.NetworkSlicingException.ERROR_MODEM_ERROR, null);
        }
        public void purchasePremiumCapability(int capability, com.android.internal.telephony.IIntegerConsumer cb, int sub) throws RemoteException {
            if (!granted(BASIC) && !granted(PRIVILEGED)) throw new SecurityException("purchasePremiumCapability requires permission READ_BASIC_PHONE_STATE.");
            if (!granted(Manifest.permission.INTERNET)) throw new SecurityException("purchasePremiumCapability requires permission INTERNET.");
            feature(caller(), DATA, "purchasePremiumCapability");
            cb.accept(sub(sub) ? TelephonyManager.PURCHASE_PREMIUM_CAPABILITY_RESULT_FEATURE_NOT_SUPPORTED : TelephonyManager.PURCHASE_PREMIUM_CAPABILITY_RESULT_REQUEST_FAILED);
        }
        /** No carrier restrictions read from the modem: an app without a registered carrier id is refused, as there. */
        public void getCarrierRestrictionStatus(com.android.internal.telephony.IIntegerConsumer cb, String pkg) {
            feature(pkg, SUBSCRIPTION, "getCarrierRestrictionStatus");
            if (!granted(BASIC) && !granted(READ)) throw denied("getCarrierRestrictionStatus", READ);
            throw new SecurityException("Not an authorized caller");
        }
        /** USSD (GsmMmiCode through PhoneInterfaceManager.handleUssdRequest): a call permission, then ModemManager's
         *  Modem3gpp.Ussd.Initiate on the network; its answer is the response. A network that asks for more ends the session
         *  (Cancel): the API has no way to answer. No network or no USSD interface: the request fails. */
        public void handleUssdRequest(int sub, String request, android.os.ResultReceiver cb) {
            if (!granted(Manifest.permission.CALL_PHONE)) throw denied("handleUssdRequest", Manifest.permission.CALL_PHONE);
            feature(caller(), RADIO, "handleUssdRequest");
            if (!sub(sub)) return;
            Modem.State s = st();
            Modem.CALLS.execute(() -> {
                String reply = null;
                if (s.registered() && s.m.containsKey(Modem.USSD)) try {
                    reply = (String) modem.invoke(s.path, Modem.USSD, "Initiate", "s", request)[0];
                    Map<String, Object> u = modem.properties(s.path, Modem.USSD);
                    if (u != null && Integer.valueOf(3).equals(Modem.num(u.get("State")))) modem.invokeLater(s.path, Modem.USSD, "Cancel", "", null);   // MM_MODEM_3GPP_USSD_SESSION_STATE_USER_RESPONSE
                } catch (Dbus.Error e) { D.log("broker: phone: USSD: " + e.getMessage()); }
                Bundle b = new Bundle();
                b.putParcelable(TelephonyManager.USSD_RESPONSE, new UssdResponse(request, reply));
                cb.send(reply != null ? TelephonyManager.USSD_RETURN_SUCCESS : TelephonyManager.USSD_RETURN_FAILURE, b);
            });
        }
        public void sendDialerSpecialCode(String pkg, String code) { carrier("sendDialerSpecialCode"); }

        // SIM PIN and PUK (UiccCardApplication through PhoneInterfaceManager; the keyguard's SIM screens use them):
        // ModemManager's Sim.SendPin/SendPuk/EnablePin/ChangePin, the attempts left from Modem.UnlockRetries
        private static final int LOCK_PIN = 2, LOCK_PUK = 4;   // MMModemLock
        private int retries(int lock) {
            Object r = st().get(Modem.MODEM, "UnlockRetries");
            if (r instanceof Map) for (Map.Entry<?, ?> e : ((Map<?, ?>) r).entrySet()) if (Integer.valueOf(lock).equals(Modem.num(e.getKey()))) return Modem.num(e.getValue());
            return -1;
        }
        /** {PinResult type, attempts left}: INCORRECT for a wrong code (MobileEquipment.IncorrectPassword), else FAILURE. */
        private int[] sim(int sub, String method, String sig, int lock, Object... args) {
            Modem.State s = st();
            if (sub != Modem.SUB || s.path == null || !s.hasSim()) return new int[] {PinResult.PIN_RESULT_TYPE_FAILURE, -1};
            String path = String.valueOf(s.get(Modem.MODEM, "Sim"));
            long t = Binder.clearCallingIdentity();
            try {
                modem.invoke(path, Modem.SIM, method, sig, args);
                return new int[] {PinResult.PIN_RESULT_TYPE_SUCCESS, -1};
            } catch (Dbus.Error e) {
                D.log("broker: phone: " + method + ": " + e.getMessage());
                boolean wrong = String.valueOf(e.getMessage()).contains("IncorrectPassword") || String.valueOf(e.getMessage()).contains("Incorrect");
                return new int[] {wrong ? PinResult.PIN_RESULT_TYPE_INCORRECT : PinResult.PIN_RESULT_TYPE_FAILURE, retries(lock)};
            } finally { Binder.restoreCallingIdentity(t); }
        }
        @Override public int[] supplyPinReportResultForSubscriber(int sub, String pin) { modify("supplyPinReportResultForSubscriber"); return sim(sub, "SendPin", "s", LOCK_PIN, pin); }
        @Override public int[] supplyPukReportResultForSubscriber(int sub, String puk, String pin) { modify("supplyPukReportResultForSubscriber"); return sim(sub, "SendPuk", "ss", LOCK_PUK, puk, pin); }
        @Override public boolean supplyPinForSubscriber(int sub, String pin) { return supplyPinReportResultForSubscriber(sub, pin)[0] == PinResult.PIN_RESULT_TYPE_SUCCESS; }
        @Override public boolean supplyPukForSubscriber(int sub, String puk, String pin) { return supplyPukReportResultForSubscriber(sub, puk, pin)[0] == PinResult.PIN_RESULT_TYPE_SUCCESS; }
        /** The SIM's PIN lock (Modem3gpp.EnabledFacilityLocks, MM_MODEM_3GPP_FACILITY_SIM). */
        @Override public boolean isIccLockEnabled(int sub) {
            if (!granted(PRIVILEGED)) throw denied("isIccLockEnabled", PRIVILEGED);
            Integer f = Modem.num(st().get(Modem.GPP, "EnabledFacilityLocks"));
            return sub == Modem.SUB && f != null && (f & 1) != 0;
        }
        /** CHANGE_ICC_LOCK_SUCCESS, else the attempts left. */
        @Override public int setIccLockEnabled(int sub, boolean on, String pin) {
            modify("setIccLockEnabled");
            int[] r = sim(sub, "EnablePin", "sb", LOCK_PIN, pin, on);
            return r[0] == PinResult.PIN_RESULT_TYPE_SUCCESS ? TelephonyManager.CHANGE_ICC_LOCK_SUCCESS : r[1];
        }
        @Override public int changeIccLockPassword(int sub, String old, String pin) {
            modify("changeIccLockPassword");
            int[] r = sim(sub, "ChangePin", "ss", LOCK_PIN, old, pin);
            return r[0] == PinResult.PIN_RESULT_TYPE_SUCCESS ? TelephonyManager.CHANGE_ICC_LOCK_SUCCESS : r[1];
        }

        // SIM access (logical channels, SIM IO, envelopes): modify permission or carrier privileges, no APDU access through ModemManager
        public IccOpenLogicalChannelResponse iccOpenLogicalChannel(IccLogicalChannelRequest r) {
            feature(caller(), SUBSCRIPTION, "iccOpenLogicalChannel");
            modify("iccOpenLogicalChannel");
            return new IccOpenLogicalChannelResponse(IccOpenLogicalChannelResponse.INVALID_CHANNEL, IccOpenLogicalChannelResponse.STATUS_UNKNOWN_ERROR, null);
        }
        public boolean iccCloseLogicalChannel(IccLogicalChannelRequest r) { feature(caller(), SUBSCRIPTION, "iccCloseLogicalChannel"); modify("iccCloseLogicalChannel"); return false; }
        public String iccTransmitApduLogicalChannel(int sub, int ch, int cla, int ins, int p1, int p2, int p3, String data) { modify("iccTransmitApduLogicalChannel"); feature(caller(), SUBSCRIPTION, "iccTransmitApduLogicalChannel"); return null; }
        public String iccTransmitApduBasicChannel(int sub, String pkg, int cla, int ins, int p1, int p2, int p3, String data) { modify("iccTransmitApduBasicChannel"); feature(caller(), SUBSCRIPTION, "iccTransmitApduBasicChannel"); return null; }
        public byte[] iccExchangeSimIO(int sub, int file, int cmd, int p1, int p2, int p3, String path) { modify("iccExchangeSimIO"); feature(caller(), SUBSCRIPTION, "iccExchangeSimIO"); return null; }
        public String sendEnvelopeWithStatus(int sub, String content) { modify("sendEnvelopeWithStatus"); feature(caller(), SUBSCRIPTION, "sendEnvelopeWithStatus"); return ""; }
        public int setForbiddenPlmns(int sub, int app, List<String> plmns, String pkg, String feature) {
            modify("setForbiddenPlmns");
            feature(pkg, SUBSCRIPTION, "setForbiddenPlmns");
            if (app != TelephonyManager.APPTYPE_USIM && app != TelephonyManager.APPTYPE_SIM) throw new IllegalArgumentException("Invalid appType: App Type must be USIM or SIM");
            if (plmns == null) throw new IllegalArgumentException("Fplmn List provided is null");
            return -1;
        }
        public boolean setLine1NumberForDisplayForSubscriber(int sub, String tag, String number) { carrier("setLine1NumberForDisplayForSubscriber"); return false; }
        public boolean setOperatorBrandOverride(int sub, String brand) { carrier("setOperatorBrandOverride"); return false; }
        public boolean setVoiceMailNumber(int sub, String tag, String number) { carrier("setVoiceMailNumber"); return false; }

        // voicemail: the settings of the default dialer (VoicemailNotificationSettingsUtil), the visual voicemail package
        // (RemoteVvmTaskManager: the dialer's VisualVoicemailService or the carrier's): there is neither here
        private final Map<PhoneAccountHandle, Uri> ringtones = new ConcurrentHashMap<>();
        private final Map<PhoneAccountHandle, Boolean> vibration = new ConcurrentHashMap<>();
        private void voicemailSetting(String pkg, String what) {
            if (Broker.appOps.checkPackage(Binder.getCallingUid(), pkg) != AppOpsManager.MODE_ALLOWED) throw new SecurityException("Package " + pkg + " does not belong to " + Binder.getCallingUid());
            long t = Binder.clearCallingIdentity();
            String dialer;
            try { dialer = Broker.context.getSystemService(android.telecom.TelecomManager.class).getDefaultDialerPackage(); }
            finally { Binder.restoreCallingIdentity(t); }
            if (!pkg.equals(dialer)) modify(what);
            feature(pkg, CALLING, what);
        }
        public Uri getVoicemailRingtoneUri(PhoneAccountHandle h) {
            feature(caller(), CALLING, "getVoicemailRingtoneUri");
            Uri u = h == null ? null : ringtones.get(h);
            return u != null ? u : android.provider.Settings.System.DEFAULT_NOTIFICATION_URI;
        }
        public void setVoicemailRingtoneUri(String pkg, PhoneAccountHandle h, Uri u) { voicemailSetting(pkg, "setVoicemailRingtoneUri"); if (h != null && u != null) ringtones.put(h, u); }
        public boolean isVoicemailVibrationEnabled(PhoneAccountHandle h) { feature(caller(), CALLING, "isVoicemailVibrationEnabled"); return h != null && vibration.getOrDefault(h, false); }
        public void setVoicemailVibrationEnabled(String pkg, PhoneAccountHandle h, boolean on) { voicemailSetting(pkg, "setVoicemailVibrationEnabled"); if (h != null) vibration.put(h, on); }
        private void visualVoicemail(String pkg, String what) {
            if (Broker.appOps.checkPackage(Binder.getCallingUid(), pkg) != AppOpsManager.MODE_ALLOWED) throw new SecurityException("Package " + pkg + " does not belong to " + Binder.getCallingUid());
            throw new SecurityException("Caller not current active visual voicemail package[null]");
        }
        public void enableVisualVoicemailSmsFilter(String pkg, int sub, VisualVoicemailSmsFilterSettings s) { visualVoicemail(pkg, "enableVisualVoicemailSmsFilter"); }
        public void disableVisualVoicemailSmsFilter(String pkg, int sub) { visualVoicemail(pkg, "disableVisualVoicemailSmsFilter"); }
        public void sendVisualVoicemailSmsForSubscriber(String pkg, String tag, int sub, String number, int port, String text, PendingIntent sent) { visualVoicemail(pkg, "sendVisualVoicemailSmsForSubscriber"); }

        // call composer: an IMS feature
        public int getCallComposerStatus(int sub) { privileged("getCallComposerStatus"); feature(caller(), IMS, "getCallComposerStatus"); return TelephonyManager.CALL_COMPOSER_STATUS_OFF; }
        public void setCallComposerStatus(int sub, int status) { modify("setCallComposerStatus"); feature(caller(), IMS, "setCallComposerStatus"); }
        /** Only the dialer role holder may; there is none on a device that is not voice capable. */
        public void uploadCallComposerPicture(int sub, String pkg, String type, android.os.ParcelFileDescriptor fd, android.os.ResultReceiver cb) {
            if (Broker.appOps.checkPackage(Binder.getCallingUid(), pkg) != AppOpsManager.MODE_ALLOWED) throw new SecurityException("Invalid package:" + pkg);
            feature(pkg, CALLING, "uploadCallComposerPicture");
            throw new SecurityException("App must be the dialer role holder to upload a call composer pic");
        }

        // IMS (ImsMmTelManager, ProvisioningManager): the device has no IMS
        private void imsSub(int sub) { if (!SubscriptionManager.isValidSubscriptionId(sub)) throw new IllegalArgumentException("Invalid Subscription ID: " + sub); }
        public void registerImsRegistrationCallback(int sub, android.telephony.ims.aidl.IImsRegistrationCallback c) { precise("registerImsRegistrationCallback"); throw noIms(); }
        public void unregisterImsRegistrationCallback(int sub, android.telephony.ims.aidl.IImsRegistrationCallback c) { precise("unregisterImsRegistrationCallback"); imsSub(sub); }
        public void registerMmTelCapabilityCallback(int sub, android.telephony.ims.aidl.IImsCapabilityCallback c) { precise("registerMmTelCapabilityCallback"); throw noIms(); }
        public void unregisterMmTelCapabilityCallback(int sub, android.telephony.ims.aidl.IImsCapabilityCallback c) { precise("unregisterMmTelCapabilityCallback"); imsSub(sub); }
        public void registerImsStateCallback(int sub, int f, IImsStateCallback cb, String pkg) {
            if (f == android.telephony.ims.feature.ImsFeature.FEATURE_MMTEL) precise("registerImsStateCallback");
            else if (!granted(PRIVILEGED) && !granted(Manifest.permission.READ_PRECISE_PHONE_STATE) && !granted(Manifest.permission.ACCESS_RCS_USER_CAPABILITY_EXCHANGE))
                throw denied("registerImsStateCallback", Manifest.permission.READ_PRECISE_PHONE_STATE);
            throw noIms();
        }
        public void unregisterImsStateCallback(IImsStateCallback cb) {}
        public void getImsMmTelRegistrationState(int sub, com.android.internal.telephony.IIntegerConsumer c) { privileged("getImsMmTelRegistrationState"); throw noIms(); }
        public void getImsMmTelRegistrationTransportType(int sub, com.android.internal.telephony.IIntegerConsumer c) { precise("getImsMmTelRegistrationTransportType"); throw noIms(); }
        public void registerFeatureProvisioningChangedCallback(int sub, android.telephony.ims.aidl.IFeatureProvisioningCallback c) {
            precise("registerFeatureProvisioningChangedCallback");
            imsSub(sub);
            throw noIms();
        }
        public void unregisterFeatureProvisioningChangedCallback(int sub, android.telephony.ims.aidl.IFeatureProvisioningCallback c) { precise("unregisterFeatureProvisioningChangedCallback"); imsSub(sub); }
        /** ImsProvisioningController is not created without IMS: provisioned, and no provisioning required. */
        public boolean getImsProvisioningStatusForCapability(int sub, int cap, int tech) { precise("getImsProvisioningStatusForCapability"); feature(caller(), IMS, "getImsProvisioningStatusForCapability"); return true; }
        public boolean getRcsProvisioningStatusForCapability(int sub, int cap, int tech) { precise("getRcsProvisioningStatusForCapability"); feature(caller(), IMS, "getRcsProvisioningStatusForCapability"); return true; }
        public void setImsProvisioningStatusForCapability(int sub, int cap, int tech, boolean on) { modify("setImsProvisioningStatusForCapability"); feature(caller(), IMS, "setImsProvisioningStatusForCapability"); }
        public void setRcsProvisioningStatusForCapability(int sub, int cap, int tech, boolean on) { modify("setRcsProvisioningStatusForCapability"); feature(caller(), IMS, "setRcsProvisioningStatusForCapability"); }
        public boolean isProvisioningRequiredForCapability(int sub, int cap, int tech) { precise("isProvisioningRequiredForCapability"); feature(caller(), IMS, "isProvisioningRequiredForCapability"); return false; }
        public boolean isRcsProvisioningRequiredForCapability(int sub, int cap, int tech) { precise("isRcsProvisioningRequiredForCapability"); feature(caller(), IMS, "isRcsProvisioningRequiredForCapability"); return false; }
        /** ImsManager's user settings of a slot: the carrier config's defaults (nothing has been set). */
        private boolean imsSetting(int sub, String what, String key) {
            precise(what);
            feature(caller(), IMS, what);
            if (!sub(sub)) throw new android.os.ServiceSpecificException(android.telephony.ims.ImsException.CODE_ERROR_INVALID_SUBSCRIPTION);
            return key != null && CarrierConfigManager.getDefaultConfig().getBoolean(key);
        }
        public boolean isAdvancedCallingSettingEnabled(int sub) { return imsSetting(sub, "isAdvancedCallingSettingEnabled", CarrierConfigManager.KEY_ENHANCED_4G_LTE_ON_BY_DEFAULT_BOOL); }
        public boolean isVtSettingEnabled(int sub) { imsSetting(sub, "isVtSettingEnabled", null); return true; }   // never set: on
        public boolean isVoWiFiSettingEnabled(int sub) { return imsSetting(sub, "isVoWiFiSettingEnabled", CarrierConfigManager.KEY_CARRIER_DEFAULT_WFC_IMS_ENABLED_BOOL); }
        public boolean isVoWiFiRoamingSettingEnabled(int sub) { return imsSetting(sub, "isVoWiFiRoamingSettingEnabled", CarrierConfigManager.KEY_CARRIER_DEFAULT_WFC_IMS_ROAMING_ENABLED_BOOL); }
        public boolean isCrossSimCallingEnabledByUser(int sub) { imsSetting(sub, "isCrossSimCallingEnabledByUser", null); return false; }   // never set: off
        public boolean isTtyOverVolteEnabled(int sub) { return imsSetting(sub, "isTtyOverVolteEnabled", CarrierConfigManager.KEY_CARRIER_VOLTE_TTY_SUPPORTED_BOOL); }
        public int getVoWiFiModeSetting(int sub) {
            imsSetting(sub, "getVoWiFiModeSetting", CarrierConfigManager.KEY_CARRIER_DEFAULT_WFC_IMS_ENABLED_BOOL);
            return CarrierConfigManager.getDefaultConfig().getInt(CarrierConfigManager.KEY_CARRIER_DEFAULT_WFC_IMS_MODE_INT);
        }
    }

    // ---- PhoneSubInfoController
    final class SubInfo extends IPhoneSubInfo.Stub {
        @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
        }
        public String getSubscriberIdForSubscriber(int sub, String pkg, String feature) { return identifiers("getSubscriberIdForSubscriber") ? st().imsi() : null; }
        public String getIccSerialNumberForSubscriber(int sub, String pkg, String feature) { return identifiers("getIccSerialNumberForSubscriber") ? st().iccId() : null; }
        public String getImeiForSubscriber(int sub, String pkg, String feature) { return identifiers("getImeiForSubscriber") ? st().imei() : null; }
        public String getDeviceIdForPhone(int phone, String pkg, String feature) { return identifiers("getDeviceIdForPhone") && phone == Modem.SLOT ? st().imei() : null; }
        public String getLine1NumberForSubscriber(int sub, String pkg, String feature) { return number(pkg, "getLine1NumberForSubscriber") ? line1() : null; }
        public String getMsisdnForSubscriber(int sub, String pkg, String feature) { return number(pkg, "getMsisdnForSubscriber") ? line1() : null; }
        private String line1() { String l = st().line1(); return l.isEmpty() ? null : l; }
        public String getLine1AlphaTagForSubscriber(int sub, String pkg, String feature) { number(pkg, "getLine1AlphaTag"); return null; }
        /** PhoneSubInfoController.getSmscIdentity: READ_PRIVILEGED_PHONE_STATE; the SIM application's EF_PSISMSC is not
         *  readable through ModemManager, so as for a SIM without one: an empty Uri; no phone for the subscription: an error. */
        public android.net.Uri getSmscIdentity(int sub, int appType) {
            if (!granted(PRIVILEGED)) throw denied("getSmscIdentity", PRIVILEGED);
            if (sub != Modem.SUB || !st().subscription()) throw new IllegalStateException("Telephony service error");
            feature(caller(), PackageManager.FEATURE_TELEPHONY_SUBSCRIPTION, "getSmscIdentity");
            return android.net.Uri.EMPTY;
        }
        public String getDeviceSvnUsingSubId(int sub, String pkg, String feature) { allowed(pkg, "getDeviceSvn", PRIVILEGED, READ); return null; }
        public String getNaiForSubscriber(int sub, String pkg, String feature) { return identifiers("getNai") ? null : null; }
        public String getGroupIdLevel1ForSubscriber(int sub, String pkg, String feature) { allowed(pkg, "getGroupIdLevel1", PRIVILEGED, READ); return null; }
        public String getVoiceMailNumberForSubscriber(int sub, String pkg, String feature) { allowed(pkg, "getVoiceMailNumber", PRIVILEGED, READ); return null; }
        public String getVoiceMailAlphaTagForSubscriber(int sub, String pkg, String feature) { allowed(pkg, "getVoiceMailAlphaTag", PRIVILEGED, READ); return null; }
        /** EAP-SIM/AKA authentication of the SIM: privileged (or carrier privileges); ModemManager gives no UICC application to ask. */
        public String getIccSimChallengeResponse(int sub, int app, int auth, String data, String pkg, String feature) {
            privileged("getIccSimChallengeResponse");
            feature(pkg, PackageManager.FEATURE_TELEPHONY_SUBSCRIPTION, "getIccSimChallengeResponse");
            return null;
        }
    }

    // ---- SubscriptionManagerService
    final class Subs extends ISub.Stub {
        @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
        }
        private int sub() { return st().subscription() ? Modem.SUB : SubscriptionManager.INVALID_SUBSCRIPTION_ID; }
        private SubscriptionInfo info(String pkg, String what) { return allowed(pkg, what, PRIVILEGED, READ) ? configured(st().info(mayNumber(pkg), granted(PRIVILEGED))) : null; }
        private List<SubscriptionInfo> list(String pkg, String what) { SubscriptionInfo i = info(pkg, what); return i == null ? new ArrayList<>() : new ArrayList<>(List.of(i)); }
        public List<SubscriptionInfo> getActiveSubscriptionInfoList(String pkg, String feature, boolean all) { Broker.who("isub.getActiveSubscriptionInfoList"); return list(pkg, "getActiveSubscriptionInfoList"); }
        public List<SubscriptionInfo> getAllSubInfoList(String pkg, String feature) { return list(pkg, "getAllSubInfoList"); }
        public List<SubscriptionInfo> getAvailableSubscriptionInfoList(String pkg, String feature) { return list(pkg, "getAvailableSubscriptionInfoList"); }
        public List<SubscriptionInfo> getAccessibleSubscriptionInfoList(String pkg) { return null; }   // no eUICC
        public List<SubscriptionInfo> getOpportunisticSubscriptions(String pkg, String feature) { allowed(pkg, "getOpportunisticSubscriptions", PRIVILEGED, READ); return new ArrayList<>(); }
        public List<SubscriptionInfo> getSubscriptionInfoListAssociatedWithUser(UserHandle u) { return list(null, "getSubscriptionInfoListAssociatedWithUser"); }
        public SubscriptionInfo getActiveSubscriptionInfo(int sub, String pkg, String feature) { SubscriptionInfo i = info(pkg, "getActiveSubscriptionInfo"); return sub == Modem.SUB ? i : null; }
        public SubscriptionInfo getActiveSubscriptionInfoForSimSlotIndex(int slot, String pkg, String feature) { SubscriptionInfo i = info(pkg, "getActiveSubscriptionInfoForSimSlotIndex"); return slot == Modem.SLOT ? i : null; }
        public int getActiveSubInfoCount(String pkg, String feature, boolean all) { return list(pkg, "getActiveSubInfoCount").size(); }
        public int getActiveSubInfoCountMax() { return 1; }
        public int getSlotIndex(int sub) { return sub == Modem.SUB && sub() == sub ? Modem.SLOT : SubscriptionManager.INVALID_SIM_SLOT_INDEX; }
        public int getPhoneId(int sub) { return sub == SubscriptionManager.DEFAULT_SUBSCRIPTION_ID || sub == Modem.SUB ? getSlotIndex(Modem.SUB) : SubscriptionManager.INVALID_PHONE_INDEX; }
        public int getSubId(int slot) { return slot == Modem.SLOT || slot == SubscriptionManager.DEFAULT_SIM_SLOT_INDEX ? sub() : SubscriptionManager.INVALID_SUBSCRIPTION_ID; }
        public int getDefaultSubId() { return sub(); }
        public int getDefaultSubIdAsUser(int user) { return sub(); }
        public int getDefaultDataSubId() { return sub(); }
        public int getDefaultVoiceSubId() { return sub(); }
        public int getDefaultVoiceSubIdAsUser(int user) { return sub(); }
        public int getDefaultSmsSubId() { return sub(); }
        public int getDefaultSmsSubIdAsUser(int user) { return sub(); }
        public int getActiveDataSubscriptionId() { return sub(); }
        public int getPreferredDataSubscriptionId() { return SubscriptionManager.DEFAULT_SUBSCRIPTION_ID; }
        public int[] getActiveSubIdList(boolean visible) { return sub() == Modem.SUB ? new int[] {Modem.SUB} : new int[0]; }
        public boolean isActiveSubId(int sub, String pkg, String feature) { allowed(pkg, "isActiveSubId", PRIVILEGED, READ); return sub == Modem.SUB && sub() == sub; }
        public boolean isSubscriptionEnabled(int sub) { return sub == Modem.SUB && sub() == sub; }
        public int getEnabledSubscriptionId(int slot) { return getSubId(slot); }
        public boolean canDisablePhysicalSubscription() { return false; }
        public String getSubscriptionProperty(int sub, String key, String pkg, String feature) { allowed(pkg, "getSubscriptionProperty", PRIVILEGED, READ); return null; }
        public String getPhoneNumber(int sub, int source, String pkg, String feature) { return number(pkg, "getPhoneNumber") && sub() == sub && source == SubscriptionManager.PHONE_NUMBER_SOURCE_UICC ? st().line1() : ""; }
        public String getPhoneNumberFromFirstAvailableSource(int sub, String pkg, String feature) { return number(pkg, "getPhoneNumber") && sub() == sub ? st().line1() : ""; }
        public UserHandle getSubscriptionUserHandle(int sub) { return null; }
        public boolean isSubscriptionAssociatedWithCallingUser(int sub, String pkg, String feature) { return true; }
        public boolean isSubscriptionAssociatedWithUser(int sub, UserHandle u) { return true; }

        // groups and settings of subscriptions (SubscriptionDatabaseManager): MODIFY_PHONE_STATE, as no package has carrier
        // privileges here; kept while the broker runs
        private final Map<ParcelUuid, Set<Integer>> groups = new ConcurrentHashMap<>();
        private void subsModify(String pkg, int[] subs, String what) {
            if (pkg != null && Broker.appOps.checkPackage(Binder.getCallingUid(), pkg) != AppOpsManager.MODE_ALLOWED) throw new SecurityException("Package " + pkg + " does not belong to " + Binder.getCallingUid());
            if (subs.length == 0) throw new IllegalArgumentException("Invalid subIdList " + Arrays.toString(subs));
            if (!granted(Manifest.permission.MODIFY_PHONE_STATE)) throw new SecurityException(what + " needs MODIFY_PHONE_STATE or carrier privilege permission on all specified subscriptions");
            feature(pkg == null ? caller() : pkg, PackageManager.FEATURE_TELEPHONY_SUBSCRIPTION, what);
        }
        public ParcelUuid createSubscriptionGroup(int[] subs, String pkg) {
            Objects.requireNonNull(subs, "createSubscriptionGroup");
            subsModify(pkg, subs, "createSubscriptionGroup");
            ParcelUuid g = new ParcelUuid(UUID.randomUUID());
            Set<Integer> m = ConcurrentHashMap.newKeySet();
            for (int x : subs) m.add(x);
            groups.put(g, m);
            return g;
        }
        public void addSubscriptionsIntoGroup(int[] subs, ParcelUuid g, String pkg) {
            if (subs == null || subs.length == 0) throw new IllegalArgumentException("Invalid subId list");
            if (g == null || g.equals(new ParcelUuid(new UUID(0, 0)))) throw new IllegalArgumentException("Invalid groupUuid");
            subsModify(pkg, subs, "addSubscriptionsIntoGroup");
            Set<Integer> m = groups.computeIfAbsent(g, k -> ConcurrentHashMap.newKeySet());
            for (int x : subs) m.add(x);
        }
        public void removeSubscriptionsFromGroup(int[] subs, ParcelUuid g, String pkg) {
            subsModify(pkg, subs, "removeSubscriptionsFromGroup");
            Set<Integer> m = groups.get(g);
            for (int x : subs) if (m == null || !m.contains(x)) throw new IllegalArgumentException("The provided sub id " + x + " is not in group " + g);
            for (int x : subs) m.remove(x);
        }
        /** checkCallingOrSelfReadDeviceIdentifiers (or carrier privileges), then the active subscriptions of the group. */
        public List<SubscriptionInfo> getSubscriptionsInGroup(ParcelUuid g, String pkg, String feature) {
            if (!granted(PRIVILEGED) && !(targetSdk() < Build.VERSION_CODES.Q && granted(READ)))
                throw new SecurityException("Need to have carrier privileges or access to device identifiers to call getSubscriptionsInGroup");
            feature(pkg, PackageManager.FEATURE_TELEPHONY_SUBSCRIPTION, "getSubscriptionsInGroup");
            Set<Integer> m = groups.get(g);
            return m != null && m.contains(sub()) ? list(pkg, "getSubscriptionsInGroup") : new ArrayList<>();
        }
        public int setOpportunistic(boolean on, int sub, String pkg) {
            if (!granted(Manifest.permission.MODIFY_PHONE_STATE)) throw denied("setOpportunistic", Manifest.permission.MODIFY_PHONE_STATE);
            feature(pkg, PackageManager.FEATURE_TELEPHONY_SUBSCRIPTION, "setOpportunistic");
            return 1;
        }
        public int setDeviceToDeviceStatusSharing(int sharing, int sub) {
            if (!granted(Manifest.permission.MODIFY_PHONE_STATE)) throw denied("setDeviceToDeviceStatusSharing", Manifest.permission.MODIFY_PHONE_STATE);
            feature(caller(), PackageManager.FEATURE_TELEPHONY_SUBSCRIPTION, "setDeviceToDeviceStatusSharing");
            if (sharing < SubscriptionManager.D2D_SHARING_DISABLED || sharing > SubscriptionManager.D2D_SHARING_ALL) throw new IllegalArgumentException("invalid sharing " + sharing);
            return 1;
        }
        public int setDeviceToDeviceStatusSharingContacts(String contacts, int sub) {
            if (!granted(Manifest.permission.MODIFY_PHONE_STATE)) throw denied("setDeviceToDeviceStatusSharingContacts", Manifest.permission.MODIFY_PHONE_STATE);
            feature(caller(), PackageManager.FEATURE_TELEPHONY_SUBSCRIPTION, "setDeviceToDeviceStatusSharingContacts");
            return 1;
        }
        public void setPhoneNumber(int sub, int source, String number, String pkg, String feature) { throw new SecurityException("setPhoneNumber for CARRIER needs carrier privilege."); }
    }

    final class Config extends ICarrierConfigLoader.Stub {
        @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
        }
        /** CarrierConfigLoader.getConfigForSubIdWithFeature: the slot's configuration for its subscription, else the one for no SIM */
        public PersistableBundle getConfigForSubIdWithFeature(int sub, String pkg, String feature) {
            if (!allowed(pkg, "getConfig", PRIVILEGED, READ)) return new PersistableBundle();
            return carrierConfigs.config(sub == Modem.SUB && st().subscription());
        }
        public PersistableBundle getConfigForSubId(int sub, String pkg) { return getConfigForSubIdWithFeature(sub, pkg, null); }
        /** CarrierConfigLoader.getConfigSubsetForSubIdWithFeature: the keys asked for that have a value, and always the
         *  version and whether the configuration is applied (CONFIG_SUBSET_METADATA_KEYS) */
        public PersistableBundle getConfigSubsetForSubIdWithFeature(int sub, String pkg, String feature, String[] keys) {
            java.util.Objects.requireNonNull(pkg, "Calling package must be non-null");
            java.util.Objects.requireNonNull(keys, "Config keys must be non-null");
            if (Broker.appOps.checkPackage(Binder.getCallingUid(), pkg) != AppOpsManager.MODE_ALLOWED) throw new SecurityException("Package " + pkg + " does not belong to " + Binder.getCallingUid());
            feature(pkg, PackageManager.FEATURE_TELEPHONY_SUBSCRIPTION, "getConfigSubsetForSubIdWithFeature");
            PersistableBundle a = getConfigForSubIdWithFeature(sub, pkg, feature);
            if (a.isEmpty()) return a;
            for (String k : keys) java.util.Objects.requireNonNull(k, "Config key must be non-null");
            PersistableBundle b = new PersistableBundle();
            for (String k : keys) { Object v = a.get(k); if (v instanceof PersistableBundle) b.putPersistableBundle(k, (PersistableBundle) v); else if (v != null) b.putObject(k, v); }
            for (String k : new String[] {CarrierConfigManager.KEY_CARRIER_CONFIG_VERSION_STRING, CarrierConfigManager.KEY_CARRIER_CONFIG_APPLIED_BOOL}) b.putObject(k, a.get(k));
            return b;
        }
        /** CarrierConfigLoader.overrideConfig: MODIFY_PHONE_STATE, not the shell, the slot of a subscription */
        public void overrideConfig(int sub, PersistableBundle overrides, boolean persistent) {
            if (!granted(Manifest.permission.MODIFY_PHONE_STATE)) throw denied("overrideConfig", Manifest.permission.MODIFY_PHONE_STATE);
            if (Binder.getCallingUid() == android.os.Process.SHELL_UID) throw new SecurityException("overrideConfig cannot be invoked by shell");
            if (sub != Modem.SUB || !st().subscription()) throw new IllegalArgumentException("Invalid phoneId -1 for subId " + sub);
            feature(caller(), PackageManager.FEATURE_TELEPHONY_SUBSCRIPTION, "overrideConfig");
            carrierConfigs.override(overrides);
            Modem.post(registry::changed);   // the name and the services of the subscription follow the configuration
        }
        public String getDefaultCarrierServicePackageName() {
            if (!granted(PRIVILEGED)) throw denied("getDefaultCarrierServicePackageName", PRIVILEGED);
            feature(caller(), PackageManager.FEATURE_TELEPHONY_SUBSCRIPTION, "getDefaultCarrierServicePackageName");
            return CarrierConfigs.DEFAULT_APP;
        }
        /** CarrierConfigLoader.notifyConfigChangedForSubId: the configuration is loaded again and the change told. */
        public void notifyConfigChangedForSubId(int sub) {
            modify("Require carrier privileges or MODIFY_PHONE_STATE permission.");
            if (sub != Modem.SUB || !st().subscription()) throw new IllegalArgumentException("Ignore invalid phoneId: -1 for subId: " + sub);
            feature(caller(), PackageManager.FEATURE_TELEPHONY_SUBSCRIPTION, "notifyConfigChangedForSubId");
            carrierConfigs.reload();
        }
    }

    // ---- SmsController, SMSDispatcher. The database is AOSP's TelephonyProvider, a package of the system image
    static final String SEND = Manifest.permission.SEND_SMS;
    final class Sms extends ISms.Stub implements Broker.Receives {
        @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
        }
        public void receiver(String action, int uid) {
            if (!Bluetooth.granted(Manifest.permission.RECEIVE_SMS, uid)) return;
            use(uid);
            Life.changed();
            Autostart.changed();
        }
        /** SmsPermissions.checkCallingCanSendText */
        private boolean may(boolean persist, String pkg) {
            Broker.who("isms.send");
            if (!persist && !granted(Manifest.permission.MODIFY_PHONE_STATE)) throw denied("Sending SMS message", Manifest.permission.MODIFY_PHONE_STATE);
            return may(pkg);
        }
        /** SmsManager without a context says null. */
        private String name(String pkg) { Pm.Pkg k = pkg == null ? Broker.pm.forUid(Binder.getCallingUid()) : null; return k == null ? pkg : k.name; }
        private boolean may(String pkg) {
            pkg = name(pkg);
            if (Broker.appOps.checkPackage(Binder.getCallingUid(), pkg) != AppOpsManager.MODE_ALLOWED) throw new SecurityException("Package " + pkg + " does not belong to " + Binder.getCallingUid());
            return allowed(pkg, "Sending SMS message", SEND);
        }
        private void send(String pkg, boolean persist, String to, String text, List<PendingIntent> sent, List<PendingIntent> delivered, long messageId, boolean multi) {
            pkg = name(pkg);
            String store = persist && pkg != null && !pkg.equals(defaultApp()) ? pkg : null;   // else the app itself stores it
            boolean report = delivered.stream().anyMatch(Objects::nonNull);
            Modem.State s = st();
            if (s.radioOff()) Modem.post(() -> answer(sent, SmsManager.RESULT_ERROR_RADIO_OFF, messageId, multi, stored(store, to, text, false, report)));   // after the app's call has returned
            else if (!s.registered()) Modem.post(() -> answer(sent, SmsManager.RESULT_ERROR_NO_SERVICE, messageId, multi, stored(store, to, text, false, report)));
            else {
                Uri[] u = new Uri[1];
                modem.send(to, text, report ? pdu -> delivered(delivered, pdu, u[0]) : null,
                        e -> answer(sent, e == null ? Activity.RESULT_OK : SmsManager.RESULT_ERROR_GENERIC_FAILURE, messageId, multi, u[0] = stored(store, to, text, e == null, report)));
            }
        }
        /** SmsDispatchersController.handleSmsStatusReport for the 3GPP format: the stored message's status, if final, and
         *  each part's delivery intent (ModemManager sends the parts as one message, with one report). */
        private void delivered(List<PendingIntent> delivered, byte[] pdu, Uri stored) {
            int st = pdu[pdu.length - 1] & 0xff;
            if (stored != null && (st >= android.provider.Telephony.Sms.STATUS_FAILED || st < android.provider.Telephony.Sms.STATUS_PENDING)) {
                android.content.ContentValues v = new android.content.ContentValues();
                v.put("status", st);
                try { Broker.context.getContentResolver().update(stored, v, null, null); } catch (RuntimeException e) { D.log("broker: phone: sent SMS status: " + e); }
            }
            for (PendingIntent p : delivered) {
                if (p == null) continue;
                try { p.send(Broker.context, Activity.RESULT_OK, new Intent().putExtra("pdu", pdu).putExtra("format", SmsConstants.FORMAT_3GPP)); }
                catch (PendingIntent.CanceledException e) { D.log("broker: phone: the delivery intent was cancelled"); }
            }
        }
        /** SmsTracker.persistSentMessageIfRequired */
        private Uri stored(String creator, String to, String text, boolean ok, boolean report) {
            if (creator == null) return null;
            android.content.ContentValues v = new android.content.ContentValues();
            v.put("sub_id", Modem.SUB); v.put("address", to); v.put("body", text); v.put("date", System.currentTimeMillis()); v.put("seen", 1); v.put("read", 1); v.put("creator", creator);
            if (report) v.put("status", android.provider.Telephony.Sms.STATUS_PENDING);
            try {
                Uri u = Broker.context.getContentResolver().insert(android.provider.Telephony.Sms.Sent.CONTENT_URI, v);
                if (u != null && !ok) {
                    v = new android.content.ContentValues();
                    v.put("type", android.provider.Telephony.Sms.MESSAGE_TYPE_FAILED);
                    Broker.context.getContentResolver().update(u, v, null, null);
                }
                return u;
            } catch (RuntimeException e) { D.log("broker: phone: sent SMS not stored: " + e); return null; }
        }
        /** IccSmsInterfaceManager.sendStoredText: as the default SMS app wrote it. */
        private void sendStored(String pkg, Uri u, List<PendingIntent> sent, List<PendingIntent> delivered, boolean multi) {
            if (!"sms".equals(u.getAuthority())) throw new IllegalArgumentException("not an SMS: " + u);
            if (!may(pkg)) return;
            long id = Binder.clearCallingIdentity();
            String[] m = null;
            try (android.database.Cursor c = Broker.context.getContentResolver().query(u, new String[] {"address", "body"}, null, null, null)) {
                if (c != null && c.moveToFirst()) m = new String[] {c.getString(0), c.getString(1)};
            } catch (RuntimeException e) { D.log("broker: phone: stored SMS: " + e); }
            finally { Binder.restoreCallingIdentity(id); }
            if (m == null || m[0] == null || m[1] == null) Modem.post(() -> answer(sent, SmsManager.RESULT_ERROR_GENERIC_FAILURE, 0, multi, null));
            else send(pkg, false, m[0], m[1], sent, delivered, 0, multi);
        }
        public void sendStoredText(int sub, String pkg, String tag, Uri u, String sc, PendingIntent sent, PendingIntent delivered) { sendStored(pkg, u, Collections.singletonList(sent), Collections.singletonList(delivered), false); }
        public void sendStoredMultipartText(int sub, String pkg, String tag, Uri u, String sc, List<PendingIntent> sent, List<PendingIntent> delivered) {
            sendStored(pkg, u, sent == null ? List.of() : sent, delivered == null ? List.of() : delivered, true);
        }
        /** SmsTracker.onSent, onFailed */
        private void answer(List<PendingIntent> sent, int result, long messageId, boolean multi, Uri uri) {
            for (int i = 0; i < sent.size(); i++) {
                if (sent.get(i) == null) continue;
                Intent f = new Intent().putExtra("format", SmsConstants.FORMAT_3GPP).putExtra("ims", false);
                if (uri != null) f.putExtra("uri", uri.toString());
                if (multi && i == sent.size() - 1) f.putExtra("SendNextMsg", true);
                if (messageId != 0) f.putExtra("MessageId", messageId);
                try { sent.get(i).send(Broker.context, result, f); } catch (PendingIntent.CanceledException e) { D.log("broker: phone: the sent intent was cancelled"); }
            }
        }
        public void sendTextForSubscriber(int sub, String pkg, String tag, String to, String sc, String text, PendingIntent sent, PendingIntent delivered, boolean persist, long messageId) {
            if (may(persist, pkg)) send(pkg, persist, to, text, Collections.singletonList(sent), Collections.singletonList(delivered), messageId, false);
        }
        public void sendTextForSubscriberWithOptions(int sub, String pkg, String tag, String to, String sc, String text, PendingIntent sent, PendingIntent delivered, boolean persist, int priority, boolean more, int validity) {
            sendTextForSubscriber(sub, pkg, tag, to, sc, text, sent, delivered, persist, 0);
        }
        public void sendMultipartTextForSubscriber(int sub, String pkg, String tag, String to, String sc, List<String> parts, List<PendingIntent> sent, List<PendingIntent> delivered, boolean persist, long messageId) {
            if (!may(persist, pkg)) return;
            List<PendingIntent> l = new ArrayList<>(), d = new ArrayList<>();
            for (int i = 0; i < parts.size(); i++) l.add(sent != null && i < sent.size() ? sent.get(i) : null);
            for (int i = 0; i < parts.size(); i++) d.add(delivered != null && i < delivered.size() ? delivered.get(i) : null);
            send(pkg, persist, to, String.join("", parts), l, d, messageId, true);   // one object for ModemManager: each part gets its answer
        }
        public void sendMultipartTextForSubscriberWithOptions(int sub, String pkg, String tag, String to, String sc, List<String> parts, List<PendingIntent> sent, List<PendingIntent> delivered, boolean persist, int priority, boolean more, int validity) {
            sendMultipartTextForSubscriber(sub, pkg, tag, to, sc, parts, sent, delivered, persist, 0);
        }
        public void sendDataForSubscriber(int sub, String pkg, String tag, String to, String sc, int port, byte[] data, PendingIntent sent, PendingIntent delivered) {
            if (may(pkg)) Modem.post(() -> answer(Collections.singletonList(sent), SmsManager.RESULT_ERROR_GENERIC_FAILURE, 0, false, null));
        }
        public int getPreferredSmsSubscription() { return st().subscription() ? Modem.SUB : SubscriptionManager.INVALID_SUBSCRIPTION_ID; }
        public boolean isSmsSimPickActivityNeeded(int sub) { return false; }
        public boolean isSMSPromptEnabled() { return false; }
        public boolean isImsSmsSupportedForSubscriber(int sub) { return false; }
        public String getImsSmsFormatForSubscriber(int sub) { return SmsConstants.FORMAT_UNKNOWN; }
        /** SmsUsageMonitor's premium SMS policy per package (kept while the broker runs): read by the system, the phone
         *  process and the app itself, set by the system and the phone process only. */
        public int getPremiumSmsPermission(String pkg) { return getPremiumSmsPermissionForSubscriber(Modem.SUB, pkg); }
        public int getPremiumSmsPermissionForSubscriber(int sub, String pkg) {
            feature(pkg, PackageManager.FEATURE_TELEPHONY_MESSAGING, "getPremiumSmsPermission");
            systemPhoneOrSameApp(pkg);
            return premiumPolicy.getOrDefault(pkg, SmsManager.PREMIUM_SMS_CONSENT_UNKNOWN);
        }
        public void setPremiumSmsPermission(String pkg, int permission) { setPremiumSmsPermissionForSubscriber(Modem.SUB, pkg, permission); }
        public void setPremiumSmsPermissionForSubscriber(int sub, String pkg, int permission) {
            feature(caller(), PackageManager.FEATURE_TELEPHONY_MESSAGING, "setPremiumSmsPermission");
            int app = android.os.UserHandle.getAppId(Binder.getCallingUid());
            if (app != android.os.Process.SYSTEM_UID && app != android.os.Process.PHONE_UID && Binder.getCallingUid() != 0)
                throw new SecurityException("Disallowed call for uid " + Binder.getCallingUid());
            if (permission < SmsManager.PREMIUM_SMS_CONSENT_ASK_USER || permission > SmsManager.PREMIUM_SMS_CONSENT_ALWAYS_ALLOW)
                throw new IllegalArgumentException("invalid SMS permission type " + permission);
            premiumPolicy.put(pkg, permission);
        }
        private final Map<String, Integer> premiumPolicy = new ConcurrentHashMap<>();
        /** SmsUsageMonitor.checkCallerIsSystemOrPhoneOrSameApp */
        private void systemPhoneOrSameApp(String pkg) {
            int uid = Binder.getCallingUid(), app = android.os.UserHandle.getAppId(uid);
            if (app == android.os.Process.SYSTEM_UID || app == android.os.Process.PHONE_UID || uid == 0) return;
            Pm.Pkg k = pkg == null ? null : Broker.pm.byName.get(pkg);
            if (k == null || k.uid != app) throw new SecurityException("Calling uid " + uid + " gave package " + pkg + " which is either unknown or owned by another uid");
        }
        public Bundle getCarrierConfigValuesForSubscriber(int sub) { return new Bundle(); }
        public List<SmsRawData> getAllMessagesFromIccEfForSubscriber(int sub, String pkg) { return new ArrayList<>(); }
        /** IccSmsInterfaceManager.getSmscAddressFromIccEf: the default SMS app, or READ_PRIVILEGED_PHONE_STATE or carrier
         *  privileges (SmsPermissions.checkCallingOrSelfCanGetSmscAddress); EF_SMSP is not readable through ModemManager. */
        public String getSmscAddressFromIccEfForSubscriber(int sub, String pkg) {
            if (pkg == null) pkg = caller();
            feature(pkg, PackageManager.FEATURE_TELEPHONY_MESSAGING, "getSmscAddressFromIccEfForSubscriber");
            boolean defaultSms = Broker.appOps.checkPackage(Binder.getCallingUid(), pkg) == AppOpsManager.MODE_ALLOWED
                    && pkg.equals(defaultApp());
            if (!defaultSms) privileged("getSmscAddressFromIccEf");
            return null;
        }
        public int getSmsCapacityOnIccForSubscriber(int sub) { return 0; }
        public int checkSmsShortCodeDestination(int sub, String pkg, String feature, String to, String country) { return SmsManager.SMS_CATEGORY_NOT_SHORT_CODE; }
        /** SmsController: AOSP's AppSmsManager (the caller's package if none is given); an SMS with the token goes to the app's intent instead of the receivers. */
        public String createAppSpecificSmsToken(int sub, String pkg, PendingIntent i) { return appSms().createAppSpecificSmsToken(name(pkg), i); }
        public String createAppSpecificSmsTokenWithPackageInfo(int sub, String pkg, String prefixes, PendingIntent i) { return appSms().createAppSpecificSmsTokenWithPackageInfo(sub, name(pkg), prefixes, i); }
        public long getWapMessageSize(String url) { return 0; }
        /** IccSmsInterfaceManager.injectSmsPdu: MODIFY_PHONE_STATE; the PDU is not dispatched (no InboundSmsHandler on the
         *  ModemManager path), the caller hears RESULT_SMS_GENERIC_ERROR as from a phone without one. */
        public void injectSmsPduForSubscriber(int sub, byte[] pdu, String format, PendingIntent received) {
            feature(caller(), PackageManager.FEATURE_TELEPHONY_MESSAGING, "injectSmsPduForSubscriber");
            if (!granted(Manifest.permission.MODIFY_PHONE_STATE)) throw denied("injectSmsPdu", Manifest.permission.MODIFY_PHONE_STATE);
            if (received != null) try { received.send(android.provider.Telephony.Sms.Intents.RESULT_SMS_GENERIC_ERROR); } catch (PendingIntent.CanceledException e) { /* gone */ }
        }
        /** The SMSC on the SIM (EF_SMSP) is not reachable through ModemManager. */
        public boolean setSmscAddressOnIccEfForSubscriber(String smsc, int sub, String pkg) {
            feature(pkg, PackageManager.FEATURE_TELEPHONY_MESSAGING, "setSmscAddressOnIccEfForSubscriber");
            modify("setSmscAddressOnIccEf");
            return false;
        }
    }
    /**
     * MmsServiceBroker ("imms", there with FEATURE_TELEPHONY): its checks, then the MMS service. There is none (MMS needs
     * the carrier's MMSC over a mobile data APN, which the ModemManager path does not set up), so the broker answers as
     * with an MmsService it cannot bind: its mServiceStubForFailure.
     */
    final class Mms extends IMms.Stub {
        @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
        }
        private boolean op(int op, String pkg, String tag) { return Broker.appOps.noteOperation(op, Binder.getCallingUid(), pkg, tag, false, null, false).getOpMode() == AppOpsManager.MODE_ALLOWED; }
        private void failed(PendingIntent pi) {
            if (pi != null) try { pi.send(Broker.context, SmsManager.MMS_ERROR_UNSPECIFIED, null); } catch (PendingIntent.CanceledException e) { /* gone */ }
        }
        public void sendMessage(int sub, int user, String pkg, Uri content, String location, Bundle config, PendingIntent sent, long id, String tag) {
            if (!granted(SEND)) throw denied("Send MMS message", SEND);
            if (op(AppOpsManager.OP_SEND_SMS, pkg, tag)) failed(sent);
        }
        public void downloadMessage(int sub, int user, String pkg, String location, Uri content, Bundle config, PendingIntent downloaded, long id, String tag) {
            if (!granted(Manifest.permission.RECEIVE_MMS)) throw denied("Download MMS message", Manifest.permission.RECEIVE_MMS);
            if (op(AppOpsManager.OP_RECEIVE_MMS, pkg, tag)) failed(downloaded);
        }
        public void sendStoredMessage(int sub, String pkg, Uri message, Bundle config, PendingIntent sent) { if (op(AppOpsManager.OP_SEND_SMS, pkg, null)) failed(sent); }
        // the message store of the MMS service: without a service the fake URIs for a caller without WRITE_SMS, else nothing
        private boolean write(String pkg) { return op(AppOpsManager.OP_WRITE_SMS, pkg, null); }
        public Uri importTextMessage(String pkg, String address, int type, String text, long time, boolean seen, boolean read) { return write(pkg) ? null : Uri.parse("content://sms/sent/0"); }
        public Uri importMultimediaMessage(int user, String pkg, Uri content, String id, long time, boolean seen, boolean read) { return write(pkg) ? null : Uri.parse("content://mms/sent/0"); }
        public Uri addTextMessageDraft(String pkg, String address, String text) { return write(pkg) ? null : Uri.parse("content://sms/draft/0"); }
        public Uri addMultimediaMessageDraft(int user, String pkg, Uri content) { return write(pkg) ? null : Uri.parse("content://mms/draft/0"); }
        public boolean deleteStoredMessage(String pkg, Uri message) { write(pkg); return false; }
        public boolean deleteStoredConversation(String pkg, long conversation) { write(pkg); return false; }
        public boolean updateStoredMessageStatus(String pkg, Uri message, android.content.ContentValues values) { write(pkg); return false; }
        public boolean archiveStoredConversation(String pkg, long conversation, boolean archived) { write(pkg); return false; }
        public void setAutoPersisting(String pkg, boolean on) { write(pkg); }
        public boolean getAutoPersisting() { return false; }
    }
    /** OpportunisticNetworkService ("ions"): no opportunistic subscriptions here (one SIM through ModemManager). */
    final class Ons extends IOns.Stub {
        @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
        }
        private boolean enabled = true;   // ONS is on unless turned off
        public boolean setEnable(boolean on, String pkg) { modify("setEnable"); feature(pkg, PackageManager.FEATURE_TELEPHONY_RADIO_ACCESS, "setEnable"); enabled = on; return true; }
        public boolean isEnabled(String pkg) { privileged("isEnabled"); feature(pkg, PackageManager.FEATURE_TELEPHONY_RADIO_ACCESS, "isEnabled"); return enabled; }
        public void setPreferredDataSubscriptionId(int sub, boolean validate, ISetOpportunisticDataCallback cb, String pkg) throws RemoteException {
            if (!granted(Manifest.permission.MODIFY_PHONE_STATE)) carrier("setPreferredDataSubscriptionId");
            feature(pkg, PackageManager.FEATURE_TELEPHONY_DATA, "setPreferredDataSubscriptionId");
            if (cb != null) cb.onComplete(sub == SubscriptionManager.DEFAULT_SUBSCRIPTION_ID ? TelephonyManager.SET_OPPORTUNISTIC_SUB_SUCCESS : TelephonyManager.SET_OPPORTUNISTIC_SUB_INACTIVE_SUBSCRIPTION);
        }
        public int getPreferredDataSubscriptionId(String pkg, String feature) {
            if (!granted(PRIVILEGED) && !granted(READ)) throw new SecurityException("getPreferredDataSubscriptionId requires READ_PHONE_STATE, READ_PRIVILEGED_PHONE_STATE, or carrier privileges on any active subscription.");
            feature(pkg, PackageManager.FEATURE_TELEPHONY_DATA, "getPreferredDataSubscriptionId");
            return SubscriptionManager.DEFAULT_SUBSCRIPTION_ID;
        }
        /** Only opportunistic subscriptions can be offered; there are none. */
        public void updateAvailableNetworks(List<AvailableNetworkInfo> l, IUpdateAvailableNetworksCallback cb, String pkg) throws RemoteException {
            feature(pkg, PackageManager.FEATURE_TELEPHONY_RADIO_ACCESS, "updateAvailableNetworks");
            int r = !granted(Manifest.permission.MODIFY_PHONE_STATE) ? TelephonyManager.UPDATE_AVAILABLE_NETWORKS_NO_CARRIER_PRIVILEGE
                    : l == null || l.isEmpty() ? TelephonyManager.UPDATE_AVAILABLE_NETWORKS_SUCCESS : TelephonyManager.UPDATE_AVAILABLE_NETWORKS_NO_OPPORTUNISTIC_SUB_AVAILABLE;
            if (cb != null) cb.onComplete(r);
        }
    }
    /** ImsRcsController ("telephony_ims") without IMS on the device: the checks, then CODE_ERROR_UNSUPPORTED_OPERATION. */
    final class Rcs extends android.telephony.ims.aidl.IImsRcsController.Stub {
        @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
        }
        private static final String IMS = PackageManager.FEATURE_TELEPHONY_IMS, SINGLE = Manifest.permission.PERFORM_IMS_SINGLE_REGISTRATION, UCE = Manifest.permission.ACCESS_RCS_USER_CAPABILITY_EXCHANGE;
        private RuntimeException none(String what) { feature(caller(), IMS, what); return noIms(); }
        private void need(String p, String what) { if (!granted(p)) throw denied(what, p); }
        public void registerImsRegistrationCallback(int sub, android.telephony.ims.aidl.IImsRegistrationCallback c) { privileged("registerImsRegistrationCallback"); throw none("registerImsRegistrationCallback"); }
        public void unregisterImsRegistrationCallback(int sub, android.telephony.ims.aidl.IImsRegistrationCallback c) { privileged("unregisterImsRegistrationCallback"); feature(caller(), IMS, "unregisterImsRegistrationCallback"); }
        public void getImsRcsRegistrationState(int sub, com.android.internal.telephony.IIntegerConsumer c) { privileged("getImsRcsRegistrationState"); throw none("getImsRcsRegistrationState"); }
        public void getImsRcsRegistrationTransportType(int sub, com.android.internal.telephony.IIntegerConsumer c) { privileged("getImsRcsRegistrationTransportType"); throw none("getImsRcsRegistrationTransportType"); }
        public void registerRcsAvailabilityCallback(int sub, android.telephony.ims.aidl.IImsCapabilityCallback c) { privileged("registerRcsAvailabilityCallback"); throw none("registerRcsAvailabilityCallback"); }
        public void unregisterRcsAvailabilityCallback(int sub, android.telephony.ims.aidl.IImsCapabilityCallback c) { privileged("unregisterRcsAvailabilityCallback"); feature(caller(), IMS, "unregisterRcsAvailabilityCallback"); }
        public boolean isCapable(int sub, int cap, int tech) { privileged("isCapable"); throw none("isCapable"); }
        public boolean isAvailable(int sub, int cap, int tech) { privileged("isAvailable"); throw none("isAvailable"); }
        public void requestCapabilities(int sub, String pkg, String feature, List<Uri> who, android.telephony.ims.aidl.IRcsUceControllerCallback c) { need(UCE, "requestCapabilities"); throw none("requestCapabilities"); }
        public void requestAvailability(int sub, String pkg, String feature, Uri who, android.telephony.ims.aidl.IRcsUceControllerCallback c) { need(UCE, "requestAvailability"); throw none("requestAvailability"); }
        public int getUcePublishState(int sub) { privileged("getUcePublishState"); throw none("getUcePublishState"); }
        /** The subscription's IMS_RCS_UCE_ENABLED, never set: off. */
        public boolean isUceSettingEnabled(int sub, String pkg, String feature) {
            if (!allowed(pkg, "isUceSettingEnabled", PRIVILEGED, READ)) return false;
            feature(pkg, IMS, "isUceSettingEnabled");
            return false;
        }
        public void setUceSettingEnabled(int sub, boolean on) { modify("setUceSettingEnabled"); feature(caller(), IMS, "setUceSettingEnabled"); }
        public void registerUcePublishStateCallback(int sub, android.telephony.ims.aidl.IRcsUcePublishStateCallback c) { privileged("registerUcePublishStateCallback"); throw none("registerUcePublishStateCallback"); }
        public void unregisterUcePublishStateCallback(int sub, android.telephony.ims.aidl.IRcsUcePublishStateCallback c) { privileged("unregisterUcePublishStateCallback"); feature(caller(), IMS, "unregisterUcePublishStateCallback"); }
        public boolean isSipDelegateSupported(int sub) { need(SINGLE, "isSipDelegateSupported"); feature(caller(), IMS, "isSipDelegateSupported"); return false; }
        public void createSipDelegate(int sub, android.telephony.ims.DelegateRequest r, String pkg, android.telephony.ims.aidl.ISipDelegateConnectionStateCallback st, android.telephony.ims.aidl.ISipDelegateMessageCallback m) { need(SINGLE, "createSipDelegate"); throw none("createSipDelegate"); }
        public void destroySipDelegate(int sub, android.telephony.ims.aidl.ISipDelegate d, int reason) { need(SINGLE, "destroySipDelegate"); feature(caller(), IMS, "destroySipDelegate"); }
        public void triggerNetworkRegistration(int sub, android.telephony.ims.aidl.ISipDelegate d, int code, String reason) { need(SINGLE, "triggerNetworkRegistration"); feature(caller(), IMS, "triggerNetworkRegistration"); }
        public void registerSipDialogStateCallback(int sub, com.android.internal.telephony.ISipDialogStateCallback c) { need(SINGLE, "registerSipDialogStateCallback"); throw none("registerSipDialogStateCallback"); }
        public void unregisterSipDialogStateCallback(int sub, com.android.internal.telephony.ISipDialogStateCallback c) { need(SINGLE, "unregisterSipDialogStateCallback"); feature(caller(), IMS, "unregisterSipDialogStateCallback"); }
        public void registerRcsFeatureCallback(int slot, com.android.ims.internal.IImsServiceFeatureCallback c) { modify("registerRcsFeatureCallback"); throw none("registerRcsFeatureCallback"); }
        public void unregisterImsFeatureCallback(com.android.ims.internal.IImsServiceFeatureCallback c) { modify("unregisterImsFeatureCallback"); }
    }
    /** InboundSmsHandler: SMS_DELIVER to the default SMS app (which stores it), SMS_RECEIVED to every receiver. */
    public void sms(Map<String, Object> sms) {
        Intent i = new Intent(android.provider.Telephony.Sms.Intents.SMS_RECEIVED_ACTION).addFlags(Intent.FLAG_RECEIVER_NO_ABORT | Intent.FLAG_RECEIVER_INCLUDE_BACKGROUND).putExtra("format", SmsConstants.FORMAT_3GPP);
        try {
            byte[][] p = Modem.pdus(sms);
            i.putExtra("pdus", p);
            i.putExtra("messageId", messageId(SmsMessage.createFromPdu(p[0], SmsConstants.FORMAT_3GPP).getTimestampMillis()));
            D.log("broker: phone: SMS received, " + p.length + " part(s)");
        } catch (Exception e) { D.log("broker: phone: received SMS: " + e); return; }
        SubscriptionManager.putPhoneIdAndSubIdExtra(i, Modem.SLOT, Modem.SUB);
        // SMS_DELIVER only to the default SMS app's receiver, named as a component (so that it reaches the app also while
        // it is stopped), without a default SMS app to every receiver; when it is done SMS_RECEIVED (SmsBroadcastReceiver).
        // An SMS with an app's token goes only to that app (AppSmsManager).
        Intent deliver = new Intent(i).setAction(android.provider.Telephony.Sms.Intents.SMS_DELIVER_ACTION).setComponent(smsReceiver(defaultApp()));
        if (appSms().handleSmsReceivedIntent(deliver)) return;
        received(deliver,
                new android.content.IIntentReceiver.Stub() {
                    @Override public void performReceive(Intent in, int code, String data, Bundle extras, boolean ordered, boolean sticky, int user) { received(i, null); }
                });
    }
    /** InboundSmsTracker.createMessageId: the first 8 bytes of SHA-1 over the IMEI and the SMS's time, 0 without an IMEI. */
    private static long messageId(long timestamp) throws Exception {
        Telephony t;
        synchronized (Telephony.class) { t = one; }
        String imei = t == null ? "" : t.modem.state.imei();
        if (imei.isEmpty()) return 0;
        return java.nio.ByteBuffer.wrap(java.security.MessageDigest.getInstance("SHA-1").digest((imei + timestamp).getBytes(java.nio.charset.StandardCharsets.UTF_8)), 0, 8).getLong();
    }
    private static AppSmsManager appSms;
    private static synchronized AppSmsManager appSms() { if (appSms == null) appSms = new AppSmsManager(Broker.context); return appSms; }
    /** UiccProfile.handleCarrierNameOverride: the carrier config's name over the SIM's when it says so
     *  (KEY_CARRIER_NAME_OVERRIDE_BOOL) or the SIM has none. */
    String simName(Modem.State s) {
        PersistableBundle c = carrierConfigs.config(true);
        String cc = c.getString(CarrierConfigManager.KEY_CARRIER_NAME_STRING), spn = s.simName();
        boolean override = c.getBoolean(CarrierConfigManager.KEY_CARRIER_NAME_OVERRIDE_BOOL) || spn.isEmpty();
        return override && cc != null && !cc.isEmpty() ? cc : spn;
    }
    /** SubscriptionManagerService.updateSubscriptionByCarrierConfig: the carrier name (as above) and the cellular service
     *  capabilities of KEY_CELLULAR_SERVICE_CAPABILITIES_INT_ARRAY (all of them if one is not valid). */
    SubscriptionInfo configured(SubscriptionInfo i) {
        if (i == null) return null;
        PersistableBundle c = carrierConfigs.config(true);
        int[] services = c.getIntArray(CarrierConfigManager.KEY_CELLULAR_SERVICE_CAPABILITIES_INT_ARRAY);
        int bits = 0;
        boolean valid = services != null;
        if (valid) for (int x : services) {
            if (x < SubscriptionManager.SERVICE_CAPABILITY_VOICE || x > SubscriptionManager.SERVICE_CAPABILITY_MAX) { valid = false; break; }
            bits |= SubscriptionManager.serviceCapabilityToBitmask(x);
        }
        if (!valid) bits = SubscriptionManager.getAllServiceCapabilityBitmasks();
        String name = simName(modem.state);
        SubscriptionInfo.Builder b = new SubscriptionInfo.Builder(i).setServiceCapabilities(SubscriptionManager.getServiceCapabilitiesSet(bits));
        if (!name.isEmpty()) b.setCarrierName(name);
        return b.build();
    }
    /** The SIM's carrier configuration, or null without the phone process. */
    static PersistableBundle carrierConfig() {
        Telephony t;
        synchronized (Telephony.class) { t = one; }
        return t == null ? null : t.carrierConfigs.config(true);
    }
    static String defaultApp() { return ((Roles) Broker.service("role")).first(Roles.SMS); }
    /** SmsApplication.getApplicationCollectionInternal: the app's receiver of SMS_DELIVER protected by BROADCAST_SMS, or null. */
    private static android.content.ComponentName smsReceiver(String app) {
        if (app == null) return null;
        Intent d = new Intent(android.provider.Telephony.Sms.Intents.SMS_DELIVER_ACTION).setPackage(app);
        for (android.content.pm.ResolveInfo r : Am.pm.queryReceivers(d, null, 0, UserHandle.USER_SYSTEM))
            if (Manifest.permission.BROADCAST_SMS.equals(r.activityInfo.permission)) return new android.content.ComponentName(app, r.activityInfo.name);
        return null;
    }
    private static void received(Intent i, android.content.IIntentReceiver done) {
        BroadcastQueue.broadcast(null, i, null, done, 0, null, null, new String[] {Manifest.permission.RECEIVE_SMS}, null, null, true, false, android.os.Process.SYSTEM_UID, android.os.Process.myPid(), 0, Integer.MAX_VALUE);
    }
}
