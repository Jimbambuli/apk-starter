package probe;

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
 * The phone process on the modem of ModemManager (probe.Modem): ITelephony ("phone"), ISub ("isub"), IPhoneSubInfo, ISms, ICarrierConfigLoader and TelephonyRegistry, what apps
 * without privileges may ask, with the permission checks of PhoneInterfaceManager, SubscriptionManagerService and SmsController.
 * The services are there if the desktop has a modem. Connected while a process uses them or an app waits for SMS. Calls are the desktop dialer's
 * (probe.Telecom): the call state is always idle. Not from ModemManager, and so not here: delivery reports, SMS on
 * the SIM, data SMS to a port, cell broadcast, cells.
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
    final Registry registry = new Registry();
    private final Set<Integer> users = new HashSet<>();   // uids
    private Telephony() { Broker.ON_PROCESS_DIED.add(this); Broker.PENDING.add(Telephony::waits); }

    /** A package waits for SMS (a manifest receiver): the broker stays, and starts with the session (Autostart). */
    static boolean waits() {
        if (one == null) return false;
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
    public void changed() { registry.changed(); }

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
    static ServiceState sanitized(ServiceState s, int uid) {
        if (Bluetooth.granted(Manifest.permission.ACCESS_FINE_LOCATION, uid)) return s;
        return s.createLocationInfoSanitizedCopy(!Bluetooth.granted(Manifest.permission.ACCESS_COARSE_LOCATION, uid));
    }

    // ---- TelephonyRegistry, with the system properties of the phone process for the apps
    private static final class Listener {
        final int uid, pid, subId; final String pkg; final IPhoneStateListener cb; final Set<Integer> events; ServiceState service; int data = -1, type = -1;
        Listener(int uid, int pid, int subId, String pkg, IPhoneStateListener cb, Set<Integer> events) { this.uid = uid; this.pid = pid; this.subId = subId; this.pkg = pkg; this.cb = cb; this.events = events; }
    }
    static final int PROPERTIES = 0x00776701;
    /** TelephonyRegistry of a device without phones (system_server runs it there too, mNumPhones 0): listeners are checked and
     *  nothing is ever told (no valid phone id); the subscription list (empty) once on registration. */
    private static final ITelephonyRegistry.Stub NO_PHONES = new ITelephonyRegistry.Stub() {
        @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
        }
        public void listenWithEventList(boolean renounceFine, boolean renounceCoarse, int subId, String pkg, String feature, IPhoneStateListener cb, int[] events, boolean notifyNow) {
            for (int x : events)   // TelephonyRegistry.checkListenerPermission
                if ((x == TelephonyCallback.EVENT_CALL_STATE_CHANGED || x == TelephonyCallback.EVENT_LEGACY_CALL_STATE_CHANGED) && targetSdk() >= Build.VERSION_CODES.S)
                    if (!allowed(pkg, "listen", PRIVILEGED, READ)) return;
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
    };

    final class Registry extends ITelephonyRegistry.Stub {
        private final Map<IBinder, Listener> listeners = new ConcurrentHashMap<>();
        private final Map<IBinder, Object[]> subs = new ConcurrentHashMap<>(), props = new ConcurrentHashMap<>();   // {pid, callback}
        private String sub, told;
        @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
            if (code == PROPERTIES) {   // probe.Telephony.Props of an app process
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
            return new String[] {"gsm.operator.alpha", s.operatorName(), "gsm.operator.numeric", s.operatorNumeric(), "gsm.operator.isroaming", String.valueOf(s.roaming()), "gsm.sim.operator.alpha", s.simName(),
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
            String now = s.subscription() + s.iccId() + s.simName();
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
                }
                if (!first) return;
                if (l.events.contains(TelephonyCallback.EVENT_CALL_STATE_CHANGED)) l.cb.onCallStateChanged(TelephonyManager.CALL_STATE_IDLE);
                if (l.events.contains(TelephonyCallback.EVENT_LEGACY_CALL_STATE_CHANGED)) l.cb.onLegacyCallStateChanged(TelephonyManager.CALL_STATE_IDLE, "");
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
        public int getCallState() { return TelephonyManager.CALL_STATE_IDLE; }
        public int getCallStateForSubscription(int sub, String pkg, String feature) {
            if (targetSdk() >= Build.VERSION_CODES.S) allowed(pkg, "getCallState", PRIVILEGED, READ);
            return TelephonyManager.CALL_STATE_IDLE;
        }
        public boolean isRadioOnForSubscriberWithFeature(int sub, String pkg, String feature) { return allowed(pkg, "isRadioOn", PRIVILEGED, READ) && !st().radioOff(); }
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
            m.put(s.subscription() ? Modem.SUB : SubscriptionManager.INVALID_SUBSCRIPTION_ID, s.emergency());
            return m;
        }
        public boolean isEmergencyNumber(String number, boolean exact) {
            String n = PhoneNumberUtils.extractNetworkPortion(number);
            return st().emergency().stream().anyMatch(e -> e.getNumber().equals(n));
        }
        public SignalStrength getSignalStrength(int sub) { return null; }
        public List<CellInfo> getAllCellInfo(String pkg, String feature) { allowed(pkg, "getAllCellInfo", Manifest.permission.ACCESS_FINE_LOCATION); return new ArrayList<>(); }
        public CellIdentity getCellLocation(String pkg, String feature) { allowed(pkg, "getCellLocation", Manifest.permission.ACCESS_FINE_LOCATION); return null; }
        public int getCarrierPrivilegeStatus(int sub) { return TelephonyManager.CARRIER_PRIVILEGE_STATUS_NO_ACCESS; }
        public int getCarrierPrivilegeStatusForUid(int sub, int uid) { return TelephonyManager.CARRIER_PRIVILEGE_STATUS_NO_ACCESS; }
        public int checkCarrierPrivilegesForPackage(int sub, String pkg) { return TelephonyManager.CARRIER_PRIVILEGE_STATUS_NO_ACCESS; }
        public int checkCarrierPrivilegesForPackageAnyPhone(String pkg) { return TelephonyManager.CARRIER_PRIVILEGE_STATUS_NO_ACCESS; }
        public List<String> getPackagesWithCarrierPrivileges(int phone) { return new ArrayList<>(); }
        public List<String> getPackagesWithCarrierPrivilegesForAllPhones() { return new ArrayList<>(); }
        public int getSubscriptionCarrierId(int sub) { return TelephonyManager.UNKNOWN_CARRIER_ID; }
        public String getSubscriptionCarrierName(int sub) { return null; }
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
        public PhoneAccountHandle getPhoneAccountHandleForSubscriptionId(int sub) { return null; }
        public int getCardIdForDefaultEuicc(int sub, String pkg) { return TelephonyManager.UNINITIALIZED_CARD_ID; }
        public String getSimLocaleForSubscriber(int sub) { return null; }
        /** The caller's first package (TelephonyManager without a context asks for it). */
        public String getCurrentPackageName() { String[] p = Broker.pm.getPackagesForUid(Binder.getCallingUid()); return p == null || p.length == 0 ? null : p[0]; }
        /** No carrier list (carrier_list.pb) here: every carrier is unknown, so no specific id or name either. */
        public int getSubscriptionSpecificCarrierId(int sub) { return TelephonyManager.UNKNOWN_CARRIER_ID; }
        public String getSubscriptionSpecificCarrierName(int sub) { return null; }
        public int getCarrierIdFromMccMnc(int slot, String mccmnc, boolean subscription) { return TelephonyManager.UNKNOWN_CARRIER_ID; }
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
            cb.onCellInfo(new ArrayList<>());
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
        /** The SIM's EHPLMN list is not read from ModemManager: none. */
        public List<String> getEquivalentHomePlmns(int sub, String pkg, String feature) {
            if (!allowed(pkg, "getEquivalentHomePlmns", PRIVILEGED, READ)) throw new SecurityException("Requires READ_PHONE_STATE permission.");
            return new ArrayList<>();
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
        public String getDeviceSvnUsingSubId(int sub, String pkg, String feature) { allowed(pkg, "getDeviceSvn", PRIVILEGED, READ); return null; }
        public String getNaiForSubscriber(int sub, String pkg, String feature) { return identifiers("getNai") ? null : null; }
        public String getGroupIdLevel1ForSubscriber(int sub, String pkg, String feature) { allowed(pkg, "getGroupIdLevel1", PRIVILEGED, READ); return null; }
        public String getVoiceMailNumberForSubscriber(int sub, String pkg, String feature) { allowed(pkg, "getVoiceMailNumber", PRIVILEGED, READ); return null; }
        public String getVoiceMailAlphaTagForSubscriber(int sub, String pkg, String feature) { allowed(pkg, "getVoiceMailAlphaTag", PRIVILEGED, READ); return null; }
    }

    // ---- SubscriptionManagerService
    final class Subs extends ISub.Stub {
        @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
        }
        private int sub() { return st().subscription() ? Modem.SUB : SubscriptionManager.INVALID_SUBSCRIPTION_ID; }
        private SubscriptionInfo info(String pkg, String what) { return allowed(pkg, what, PRIVILEGED, READ) ? st().info(mayNumber(pkg), granted(PRIVILEGED)) : null; }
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
    }

    final class Config extends ICarrierConfigLoader.Stub {
        @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
        }
        public PersistableBundle getConfigForSubIdWithFeature(int sub, String pkg, String feature) { return allowed(pkg, "getConfig", PRIVILEGED, READ) ? CarrierConfigManager.getDefaultConfig() : new PersistableBundle(); }
        public PersistableBundle getConfigForSubId(int sub, String pkg) { return getConfigForSubIdWithFeature(sub, pkg, null); }
        public PersistableBundle getConfigSubsetForSubIdWithFeature(int sub, String pkg, String feature, String[] keys) {
            PersistableBundle a = getConfigForSubIdWithFeature(sub, pkg, feature), b = new PersistableBundle();
            for (String k : keys) if (a.containsKey(k)) b.putObject(k, a.get(k));
            return b;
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
        private void send(String pkg, boolean persist, String to, String text, List<PendingIntent> sent, long messageId, boolean multi) {
            pkg = name(pkg);
            String store = persist && pkg != null && !pkg.equals(defaultApp()) ? pkg : null;   // else the app itself stores it
            Modem.State s = st();
            if (s.radioOff()) Modem.post(() -> answer(sent, SmsManager.RESULT_ERROR_RADIO_OFF, messageId, multi, stored(store, to, text, false)));   // after the app's call has returned
            else if (!s.registered()) Modem.post(() -> answer(sent, SmsManager.RESULT_ERROR_NO_SERVICE, messageId, multi, stored(store, to, text, false)));
            else modem.send(to, text, e -> answer(sent, e == null ? Activity.RESULT_OK : SmsManager.RESULT_ERROR_GENERIC_FAILURE, messageId, multi, stored(store, to, text, e == null)));
        }
        /** SmsTracker.persistSentMessageIfRequired */
        private Uri stored(String creator, String to, String text, boolean ok) {
            if (creator == null) return null;
            android.content.ContentValues v = new android.content.ContentValues();
            v.put("sub_id", Modem.SUB); v.put("address", to); v.put("body", text); v.put("date", System.currentTimeMillis()); v.put("seen", 1); v.put("read", 1); v.put("creator", creator);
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
        private void sendStored(String pkg, Uri u, List<PendingIntent> sent, boolean multi) {
            if (!"sms".equals(u.getAuthority())) throw new IllegalArgumentException("not an SMS: " + u);
            if (!may(pkg)) return;
            long id = Binder.clearCallingIdentity();
            String[] m = null;
            try (android.database.Cursor c = Broker.context.getContentResolver().query(u, new String[] {"address", "body"}, null, null, null)) {
                if (c != null && c.moveToFirst()) m = new String[] {c.getString(0), c.getString(1)};
            } catch (RuntimeException e) { D.log("broker: phone: stored SMS: " + e); }
            finally { Binder.restoreCallingIdentity(id); }
            if (m == null || m[0] == null || m[1] == null) Modem.post(() -> answer(sent, SmsManager.RESULT_ERROR_GENERIC_FAILURE, 0, multi, null));
            else send(pkg, false, m[0], m[1], sent, 0, multi);
        }
        public void sendStoredText(int sub, String pkg, String tag, Uri u, String sc, PendingIntent sent, PendingIntent delivered) { sendStored(pkg, u, Collections.singletonList(sent), false); }
        public void sendStoredMultipartText(int sub, String pkg, String tag, Uri u, String sc, List<PendingIntent> sent, List<PendingIntent> delivered) { sendStored(pkg, u, sent == null ? List.of() : sent, true); }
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
            if (may(persist, pkg)) send(pkg, persist, to, text, Collections.singletonList(sent), messageId, false);
        }
        public void sendTextForSubscriberWithOptions(int sub, String pkg, String tag, String to, String sc, String text, PendingIntent sent, PendingIntent delivered, boolean persist, int priority, boolean more, int validity) {
            sendTextForSubscriber(sub, pkg, tag, to, sc, text, sent, delivered, persist, 0);
        }
        public void sendMultipartTextForSubscriber(int sub, String pkg, String tag, String to, String sc, List<String> parts, List<PendingIntent> sent, List<PendingIntent> delivered, boolean persist, long messageId) {
            if (!may(persist, pkg)) return;
            List<PendingIntent> l = new ArrayList<>();
            for (int i = 0; i < parts.size(); i++) l.add(sent != null && i < sent.size() ? sent.get(i) : null);
            send(pkg, persist, to, String.join("", parts), l, messageId, true);   // one object for ModemManager: each part gets its answer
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
        public int getPremiumSmsPermission(String pkg) { return SmsManager.PREMIUM_SMS_CONSENT_UNKNOWN; }
        public int getPremiumSmsPermissionForSubscriber(int sub, String pkg) { return SmsManager.PREMIUM_SMS_CONSENT_UNKNOWN; }
        public Bundle getCarrierConfigValuesForSubscriber(int sub) { return new Bundle(); }
        public List<SmsRawData> getAllMessagesFromIccEfForSubscriber(int sub, String pkg) { return new ArrayList<>(); }
        public String getSmscAddressFromIccEfForSubscriber(int sub, String pkg) { return null; }
        public int getSmsCapacityOnIccForSubscriber(int sub) { return 0; }
        public int checkSmsShortCodeDestination(int sub, String pkg, String feature, String to, String country) { return SmsManager.SMS_CATEGORY_NOT_SHORT_CODE; }
        public String createAppSpecificSmsToken(int sub, String pkg, PendingIntent i) { return null; }
        public String createAppSpecificSmsTokenWithPackageInfo(int sub, String pkg, String prefixes, PendingIntent i) { return null; }
        public long getWapMessageSize(String url) { return 0; }
    }
    /** InboundSmsHandler: SMS_DELIVER to the default SMS app (which stores it), SMS_RECEIVED to every receiver. */
    public void sms(Map<String, Object> sms) {
        Intent i = new Intent(android.provider.Telephony.Sms.Intents.SMS_RECEIVED_ACTION).addFlags(Intent.FLAG_RECEIVER_NO_ABORT | Intent.FLAG_RECEIVER_INCLUDE_BACKGROUND).putExtra("format", SmsConstants.FORMAT_3GPP);
        try {
            byte[][] p = Modem.pdus(sms);
            i.putExtra("pdus", p);
            D.log("broker: phone: SMS received, " + p.length + " part(s)");
        } catch (Exception e) { D.log("broker: phone: received SMS: " + e); return; }
        SubscriptionManager.putPhoneIdAndSubIdExtra(i, Modem.SLOT, Modem.SUB);
        String app = defaultApp();
        if (app != null) received(new Intent(i).setAction(android.provider.Telephony.Sms.Intents.SMS_DELIVER_ACTION).setPackage(app));
        received(i);
    }
    static String defaultApp() { return ((Roles) Broker.service("role")).first(Roles.SMS); }
    private static void received(Intent i) {
        BroadcastQueue.broadcast(null, i, null, null, 0, null, null, new String[] {Manifest.permission.RECEIVE_SMS}, null, null, true, false, android.os.Process.SYSTEM_UID, android.os.Process.myPid(), 0, Integer.MAX_VALUE);
    }
}
