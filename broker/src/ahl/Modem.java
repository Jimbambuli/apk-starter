package ahl;

import android.telephony.NetworkRegistrationInfo;
import android.telephony.ServiceState;
import android.telephony.SubscriptionInfo;
import android.telephony.SubscriptionManager;
import android.telephony.TelephonyManager;
import android.telephony.emergency.EmergencyNumber;
import com.android.internal.telephony.GsmAlphabet;
import com.android.internal.telephony.MccTable;
import com.android.internal.telephony.SmsHeader;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.*;
import java.util.concurrent.*;

/**
 * The first modem of ModemManager (org.freedesktop.ModemManager1 on the system bus) as the phone process sees it (ServiceStateTracker, UiccController,
 * InboundSmsHandler): one phone (slot 0) with one subscription for its SIM. Connected while it has users; every change reads
 * the state again. Observers run on one thread ("phone", ends when idle).
 */
final class Modem {
    static final String MM = "org.freedesktop.ModemManager1", PATH = "/org/freedesktop/ModemManager1", MODEM = MM + ".Modem", GPP = MODEM + ".Modem3gpp",
            MESSAGING = MODEM + ".Messaging", VOICE = MODEM + ".Voice", SIM = MM + ".Sim", SMS = MM + ".Sms", OM = "org.freedesktop.DBus.ObjectManager",
            CALL = MM + ".Call", SIGNAL = MODEM + ".Signal", LOCATION = MODEM + ".Location", USSD = GPP + ".Ussd";
    static final int SUB = 1, SLOT = 0;   // SubscriptionManagerService numbers subscriptions from 1
    interface Observer {
        void changed(); void sms(Map<String, Object> sms);
        /** A signal of Modem.Voice (CallAdded, CallDeleted) or of a call (StateChanged, DtmfReceived), on the observers' thread. */
        void call(String path, String member, Object[] args);
    }

    private static ThreadFactory named(String n) { return r -> { Thread t = new Thread(r, n); t.setDaemon(true); return t; }; }
    private static final ThreadPoolExecutor EXEC = new ThreadPoolExecutor(1, 1, 10, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), named("phone"));
    static { EXEC.allowCoreThreadTimeOut(true); }
    static final ExecutorService CALLS = new ThreadPoolExecutor(0, 16, 10, TimeUnit.SECONDS, new SynchronousQueue<>(), named("phone-call"));
    static void post(Runnable r) { EXEC.execute(() -> { try { r.run(); } catch (RuntimeException e) { D.log("broker: phone: " + android.util.Log.getStackTraceString(e)); } }); }

    private final Observer observer;
    private Dbus bus;
    private int calls;   // long ones on bus; the last one closes it when it is not in use any more
    private boolean reading;
    private final Set<String> pending = new HashSet<>(), done = new HashSet<>();   // received SMS objects, on EXEC
    volatile State state = new State(null, Map.of(), Map.of());
    Modem(Observer o) { observer = o; }

    synchronized boolean running() { return bus != null; }
    /** Synchronous, so that the first user sees the state. */
    synchronized void start() {
        if (bus != null) return;
        try {
            Dbus b = Dbus.system();
            b.subscribe(MM, null, null, null, (p, i, m, a) -> {
                if (m.equals("Added") && i.equals(MESSAGING) && Boolean.TRUE.equals(a[1])) { post(() -> { if (!done.contains(a[0])) pending.add((String) a[0]); }); }
                if (m.equals("PropertiesChanged") && SMS.equals(a[0]) && reports.containsKey(p)) statusReport(p, (Map<?, ?>) a[1]);
                if (i.equals(VOICE) || i.equals(CALL)) post(() -> observer.call(p, m, a));
                changed();
            });
            bus = b;
            state = read();
            b.watch(MM, false, there -> changed());
            measure();
        } catch (Dbus.Error e) { D.log("broker: phone: " + e.getMessage()); }
        if (state.path != null) D.log("broker: phone: modem " + state.path);
    }
    synchronized void stop() {
        Dbus b = bus;
        bus = null;
        state = new State(null, Map.of(), Map.of());
        if (b != null && calls == 0) b.close(); else if (b != null) leaving.add(b);
        post(() -> { pending.clear(); done.clear(); });
    }
    private final List<Dbus> leaving = new ArrayList<>();
    private void changed() {
        synchronized (this) { if (reading || bus == null) return; reading = true; }
        Scheduling.TIMER.schedule(() -> post(() -> {
            State now;
            synchronized (this) { reading = false; if (bus == null) return; now = state = read(); }
            observer.changed();
            for (String p : new ArrayList<>(pending)) {
                Map<String, Object> s = sms(p);
                if (s == null) { pending.remove(p); continue; }
                if (!Integer.valueOf(3).equals(num(s.get("State")))) continue;   // MM_SMS_STATE_RECEIVED; else parts are missing
                pending.remove(p);
                done.add(p);
                observer.sms(s);
            }
        }), 50, TimeUnit.MILLISECONDS);
    }
    private Map<String, Object> sms(String p) { return properties(p, SMS); }
    @SuppressWarnings("unchecked") private State read() {
        try {
            Map<String, Map<String, Map<String, Object>>> o = new TreeMap<>((Map<String, Map<String, Map<String, Object>>>) bus.call(MM, PATH, OM, "GetManagedObjects", "")[0]);
            for (Map.Entry<String, Map<String, Map<String, Object>>> e : o.entrySet()) {
                if (!e.getValue().containsKey(MODEM)) continue;
                Object sim = e.getValue().get(MODEM).get("Sim");
                Map<String, Object> s = Map.of();
                if (sim != null && !sim.equals("/")) try { s = bus.getAll(MM, (String) sim, SIM); } catch (Dbus.Error x) { D.log("broker: phone: " + x.getMessage()); }
                return new State(e.getKey(), e.getValue(), s);
            }
        } catch (Dbus.Error e) { D.log("broker: phone: no ModemManager: " + e.getMessage()); }
        return new State(null, Map.of(), Map.of());
    }

    /** The radio's measurements as a phone's modem reports them unasked: Modem.Signal refreshed every 5 s (Setup, if it is
     *  off), the serving cell's 3GPP LAC/CI from Modem.Location (Setup with that source added; not signalled on the bus). */
    private void measure() {
        State s = state;
        if (s.path == null) return;
        if (s.m.containsKey(SIGNAL) && Integer.valueOf(0).equals(num(s.get(SIGNAL, "Rate")))) invokeLater(s.path, SIGNAL, "Setup", "u", null, 5);
        Integer on = num(s.get(LOCATION, "Enabled")), can = num(s.get(LOCATION, "Capabilities"));
        if (on != null && can != null && (can & 1) != 0 && (on & 1) == 0)
            invokeLater(s.path, LOCATION, "Setup", "ub", null, on | 1, Boolean.TRUE.equals(s.get(LOCATION, "SignalsLocation")));
    }
    /** Modem.Location.GetLocation's 3GPP source: "MCC,MNC,LAC,CI,TAC" (hexadecimal LAC, CI, TAC), or "". */
    String lacci() {
        State s = state;
        if (s.path == null || !s.m.containsKey(LOCATION)) return "";
        try {
            for (Map.Entry<?, ?> e : ((Map<?, ?>) invoke(s.path, LOCATION, "GetLocation", "")[0]).entrySet())
                if (Integer.valueOf(1).equals(num(e.getKey())) && e.getValue() instanceof String) return (String) e.getValue();   // MM_MODEM_LOCATION_SOURCE_3GPP_LAC_CI
            return "";
        } catch (Dbus.Error | RuntimeException e) { return ""; }
    }

    /** Modem.GetCellInfo (ModemManager 1.20): the cells the modem sees, serving and neighbouring; empty if it cannot tell. */
    List<Map<String, Object>> cellInfo() {
        State s = state;
        List<Map<String, Object>> r = new ArrayList<>();
        if (s.path == null) return r;
        try {
            Object l = invoke(s.path, MODEM, "GetCellInfo", "")[0];
            if (l instanceof List) for (Object o : (List<?>) l) if (o instanceof Map) r.add(new HashMap<>((Map<String, Object>) o));
        } catch (Dbus.Error | RuntimeException e) { D.log("broker: phone: GetCellInfo: " + e.getMessage()); }
        return r;
    }
    /** Messaging.Create and Sms.Send (ModemManager splits a long text); r: the error, or null. Off the caller's thread.
     *  report (or null): asks the network for a status report and gets its SMS-STATUS-REPORT PDU, on the observers' thread. */
    void send(String number, String text, java.util.function.Consumer<byte[]> report, java.util.function.Consumer<String> r) {
        CALLS.execute(() -> {
            String err = null, path = null;
            try {
                Map<String, Object> p = new HashMap<>();
                p.put("number", number); p.put("text", text);
                if (report != null) p.put("delivery-report-request", Boolean.TRUE);
                path = (String) invoke(state.path, MESSAGING, "Create", "a{sv}", p)[0];
                if (report != null) reports.put(path, report);
                invoke(path, SMS, "Send", "");
            } catch (Dbus.Error e) {
                err = e.getMessage(); D.log("broker: phone: SMS not sent: " + err);
                if (path != null) reports.remove(path);
            }
            String f = err;
            post(() -> r.accept(f));
        });
    }
    private final Map<String, java.util.function.Consumer<byte[]>> reports = new java.util.concurrent.ConcurrentHashMap<>();   // sent SMS objects
    /** Sms.DeliveryState (MMSmsDeliveryState: the TP-Status of 3GPP TS 23.040 9.2.3.15, 0x100 unknown) of a sent SMS has
     *  changed: its status report, as SmsDispatchersController.handleSmsStatusReport gets it from the RIL. A temporary
     *  error (0x20 to 0x3f) leaves the SMS waiting for the next report. */
    private void statusReport(String path, Map<?, ?> changed) {
        Integer st = num(changed.get("DeliveryState"));
        if (st == null || st > 0xff) return;
        java.util.function.Consumer<byte[]> c = st < 0x20 || st >= 0x40 ? reports.remove(path) : reports.get(path);
        if (c == null) return;
        CALLS.execute(() -> {
            Map<String, Object> sms = properties(path, SMS);   // its reference, recipient and times
            if (sms == null) return;
            try { byte[] pdu = statusReport(sms, st); post(() -> c.accept(pdu)); }
            catch (Exception e) { D.log("broker: phone: status report: " + e); }
        });
    }
    /** One method of ModemManager, waiting as long as the network takes; the bus stays open while it runs. */
    Object[] invoke(String path, String itf, String method, String sig, Object... args) throws Dbus.Error {
        Dbus b;
        synchronized (this) { b = bus; if (b != null) calls++; }
        try {
            if (b == null || path == null) throw new Dbus.Error("no modem", "");
            return b.callLong(MM, path, itf, method, sig, args);
        } finally { synchronized (this) { if (b != null && --calls == 0) { for (Dbus x : leaving) x.close(); leaving.clear(); } } }
    }
    /** invoke off the caller's thread; r gets the error (null: done) on the observers' thread. */
    void invokeLater(String path, String itf, String method, String sig, java.util.function.Consumer<String> r, Object... args) {
        CALLS.execute(() -> {
            String err = null;
            try { invoke(path, itf, method, sig, args); } catch (Dbus.Error e) { err = e.getMessage(); D.log("broker: phone: " + method + ": " + err); }
            String f = err;
            if (r != null) post(() -> r.accept(f));
        });
    }
    /** The properties of an object of ModemManager (a call, a bearer), or null. */
    synchronized Map<String, Object> properties(String path, String itf) {
        try { return bus == null ? null : bus.getAll(MM, path, itf); } catch (Dbus.Error e) { return null; }
    }

    static Integer num(Object o) { return o instanceof Number ? ((Number) o).intValue() : null; }

    /** What ModemManager says (MM enums of ModemManager-enums.h), as Android says it. */
    static final class State {
        final String path;   // null: no modem
        final Map<String, Map<String, Object>> m; private final Map<String, Object> sim;
        State(String path, Map<String, Map<String, Object>> m, Map<String, Object> sim) { this.path = path; this.m = m; this.sim = sim; }
        Object get(String itf, String p) { Map<String, Object> x = m.get(itf); return x == null ? null : x.get(p); }
        private String str(String itf, String p) { Object o = get(itf, p); return o instanceof String ? (String) o : ""; }
        private int n(String itf, String p, int def) { Integer i = num(get(itf, p)); return i == null ? def : i; }
        private String sim(String p) { Object o = sim.get(p); return o instanceof String ? (String) o : ""; }

        boolean messaging() { return m.containsKey(MESSAGING); }
        boolean gsm() { return m.containsKey(GPP) || (n(MODEM, "CurrentCapabilities", 0) & (1 << 2 | 1 << 3 | 1 << 6)) != 0; }   // GSM_UMTS, LTE, 5GNR
        boolean cdma() { return (n(MODEM, "CurrentCapabilities", 0) & 1 << 1) != 0; }
        private int modem() { return n(MODEM, "State", 0); }
        boolean hasSim() { return !sim.isEmpty(); }
        int simState() {
            int s = modem();
            if (path == null) return TelephonyManager.SIM_STATE_ABSENT;
            if (s == -1) {   // FAILED
                int why = n(MODEM, "StateFailedReason", 0);
                return why == 3 ? TelephonyManager.SIM_STATE_CARD_IO_ERROR : why == 2 || !hasSim() ? TelephonyManager.SIM_STATE_ABSENT : TelephonyManager.SIM_STATE_NOT_READY;
            }
            if (s == 2) switch (n(MODEM, "UnlockRequired", 1)) {   // LOCKED
                case 2: return TelephonyManager.SIM_STATE_PIN_REQUIRED;
                case 4: return TelephonyManager.SIM_STATE_PUK_REQUIRED;
                case 8: case 9: return TelephonyManager.SIM_STATE_NETWORK_LOCKED;
                default: return TelephonyManager.SIM_STATE_NOT_READY;
            }
            boolean starting = s == 0 || s == 1;   // UNKNOWN, INITIALIZING
            if (!hasSim()) return starting ? TelephonyManager.SIM_STATE_UNKNOWN : TelephonyManager.SIM_STATE_ABSENT;
            return starting ? TelephonyManager.SIM_STATE_NOT_READY : TelephonyManager.SIM_STATE_LOADED;
        }
        boolean loaded() { return simState() == TelephonyManager.SIM_STATE_LOADED; }
        /** The SIM is the subscription, locked or not (its ICCID can be read without the PIN). */
        boolean subscription() {
            int s = simState();
            return s == TelephonyManager.SIM_STATE_LOADED || !iccId().isEmpty() && (s == TelephonyManager.SIM_STATE_PIN_REQUIRED || s == TelephonyManager.SIM_STATE_PUK_REQUIRED || s == TelephonyManager.SIM_STATE_NETWORK_LOCKED);
        }
        String simOperator() { return loaded() ? sim("OperatorIdentifier") : ""; }
        String simName() { return loaded() ? sim("OperatorName") : ""; }
        static String country(String numeric) { return numeric.length() >= 3 ? MccTable.countryCodeForMcc(numeric.substring(0, 3)) : ""; }
        String iccId() { return sim("SimIdentifier"); }
        String imsi() { return loaded() ? sim("Imsi") : ""; }
        String imei() { String i = str(GPP, "Imei"); return i.isEmpty() ? str(MODEM, "EquipmentIdentifier") : i; }
        String baseband() { return str(MODEM, "Revision"); }
        /** The modem's device in sysfs (its USB device). */
        String device() { return str(MODEM, "Device"); }
        String line1() { Object l = get(MODEM, "OwnNumbers"); return l instanceof List && !((List<?>) l).isEmpty() ? (String) ((List<?>) l).get(0) : ""; }
        /** number, ids: what the caller may see */
        SubscriptionInfo info(boolean number, boolean ids) {
            if (!subscription()) return null;
            String num = simOperator(), name = simName().isEmpty() ? operatorName() : simName();
            return new SubscriptionInfo.Builder().setId(SUB).setIccId(ids ? iccId() : "").setSimSlotIndex(SLOT).setDisplayName(name).setCarrierName(name)
                    .setDisplayNameSource(SubscriptionManager.NAME_SOURCE_SIM_SPN).setNumber(number ? line1() : "").setMcc(num.length() >= 5 ? num.substring(0, 3) : null)
                    .setMnc(num.length() >= 5 ? num.substring(3) : null).setCountryIso(country(num)).build();
        }
        /** EmergencyNumberTracker: the SIM's and the defaults (more without a SIM) */
        List<EmergencyNumber> emergency() {
            Map<String, EmergencyNumber> l = new LinkedHashMap<>();
            String c = country(operatorNumeric()).isEmpty() ? country(simOperator()) : country(operatorNumeric());
            Object s = sim.get("EmergencyNumbers");
            if (s instanceof List) for (Object n : (List<?>) s) l.putIfAbsent((String) n, number((String) n, c, EmergencyNumber.EMERGENCY_NUMBER_SOURCE_SIM));
            for (String n : (simState() == TelephonyManager.SIM_STATE_ABSENT ? "112,911,000,08,110,118,119,999" : "112,911").split(","))
                l.putIfAbsent(n, number(n, "", EmergencyNumber.EMERGENCY_NUMBER_SOURCE_DEFAULT));
            return new ArrayList<>(l.values());
        }
        private static EmergencyNumber number(String n, String country, int source) {
            return new EmergencyNumber(n, country, "", EmergencyNumber.EMERGENCY_SERVICE_CATEGORY_UNSPECIFIED, new ArrayList<>(), source, EmergencyNumber.EMERGENCY_CALL_ROUTING_UNKNOWN);
        }
        private int registration() { return n(GPP, "RegistrationState", 0); }
        /** a modem that has not failed (the radio is available) */
        boolean available() { return path != null && modem() != -1; }
        boolean radioOff() { int s = modem(); return path == null || s == -1 || s >= 2 && s <= 5; }   // FAILED, LOCKED, DISABLED, DISABLING, ENABLING
        /** HOME, ROAMING, their SMS-only and CSFB variants */
        boolean registered() { return !radioOff() && List.of(1, 5, 6, 7, 9, 10).contains(registration()); }
        boolean roaming() { return !radioOff() && List.of(5, 7, 10).contains(registration()); }
        int voice() {
            if (radioOff()) return ServiceState.STATE_POWER_OFF;
            switch (registration()) {
                case 1: case 5: case 9: case 10: return ServiceState.STATE_IN_SERVICE;
                case 3: case 8: return ServiceState.STATE_EMERGENCY_ONLY;   // DENIED, EMERGENCY_ONLY
                default: return ServiceState.STATE_OUT_OF_SERVICE;
            }
        }
        String operatorNumeric() { return registered() ? str(GPP, "OperatorCode") : ""; }
        /** SignalQuality's percent, or -1. */
        int quality() {
            Object q = get(MODEM, "SignalQuality");
            Object v = q instanceof Object[] && ((Object[]) q).length > 0 ? ((Object[]) q)[0] : q instanceof List && !((List<?>) q).isEmpty() ? ((List<?>) q).get(0) : null;
            Integer i = num(v);
            return i == null ? -1 : i;
        }
        /** A value of Modem.Signal's technology (dBm or dB), rounded; else def. */
        private int signal(String tech, String key, int def) {
            Object t = get(SIGNAL, tech), v = t instanceof Map ? ((Map<?, ?>) t).get(key) : null;
            return v instanceof Number && !Double.isNaN(((Number) v).doubleValue()) ? (int) Math.round(((Number) v).doubleValue()) : def;
        }
        /** SignalStrength (SignalStrengthController) for the access technology: Modem.Signal's values; without them an RSSI
         *  from the quality, as ModemManager's percent is the CSQ RSSI from -113 to -51 dBm. Empty without service. */
        android.telephony.SignalStrength signalStrength() {
            if (!registered()) return new android.telephony.SignalStrength();
            final int U = android.telephony.CellInfo.UNAVAILABLE;
            int q = quality(), rssi = q < 0 ? U : -113 + q * 62 / 100, t = networkType();
            android.telephony.CellSignalStrengthGsm g = new android.telephony.CellSignalStrengthGsm();
            android.telephony.CellSignalStrengthWcdma w = new android.telephony.CellSignalStrengthWcdma();
            android.telephony.CellSignalStrengthLte l = new android.telephony.CellSignalStrengthLte();
            android.telephony.CellSignalStrengthNr n = new android.telephony.CellSignalStrengthNr();
            switch (generation(t)) {
                case 5: n = new android.telephony.CellSignalStrengthNr(U, U, U, signal("Nr5g", "rsrp", U), signal("Nr5g", "rsrq", U), signal("Nr5g", "snr", U)); break;
                case 4: l = new android.telephony.CellSignalStrengthLte(signal("Lte", "rssi", rssi), signal("Lte", "rsrp", U), signal("Lte", "rsrq", U), signal("Lte", "snr", U), U, U); break;
                case 3: w = new android.telephony.CellSignalStrengthWcdma(signal("Umts", "rssi", rssi), U, signal("Umts", "rscp", U), signal("Umts", "ecio", U)); break;
                default: g = new android.telephony.CellSignalStrengthGsm(signal("Gsm", "rssi", rssi), U, U);
            }
            return new android.telephony.SignalStrength(new android.telephony.CellSignalStrengthCdma(), g, w, new android.telephony.CellSignalStrengthTdscdma(), l, n);
        }
        /** The cells of Modem.GetCellInfo (as the RIL's getCellInfoList), else the serving cell from Modem.Location. */
        List<android.telephony.CellInfo> cells(List<Map<String, Object>> info, String lacci) {
            List<android.telephony.CellInfo> l = new ArrayList<>();
            if (!info.isEmpty() && registered()) { for (Map<String, Object> m : info) { android.telephony.CellInfo c = cell(m); if (c != null) l.add(c); } }
            else { android.telephony.CellInfo c = cell(lacci); if (c != null) l.add(c); }
            return l;
        }
        /** One cell of GetCellInfo (MMCellType 2 GSM, 3 UMTS, 5 LTE, 6 5G NR; identities in hexadecimal): a neighbour with its
         *  own measurements, the serving cell with the operator's names and the modem's signal strength. CDMA and
         *  TD-SCDMA cells are left out. */
        private android.telephony.CellInfo cell(Map<String, Object> m) {
            final int U = android.telephony.CellInfo.UNAVAILABLE;
            Integer type = num(m.get("cell-type"));
            boolean serving = Boolean.TRUE.equals(m.get("serving"));
            String op = m.get("operator-id") instanceof String ? (String) m.get("operator-id") : serving ? operatorNumeric() : "";
            String mcc = op.length() >= 5 ? op.substring(0, 3) : null, mnc = op.length() >= 5 ? op.substring(3) : null, name = serving ? operatorName() : null;
            int c = serving ? android.telephony.CellInfo.CONNECTION_PRIMARY_SERVING : android.telephony.CellInfo.CONNECTION_NONE;
            long now = android.os.SystemClock.elapsedRealtimeNanos();
            android.telephony.SignalStrength s = signalStrength();
            int rsrp = dbm(m, "rsrp"), rsrq = dbm(m, "rsrq");
            switch (type == null ? 0 : type) {
                case 6: {
                    long nci = m.get("ci") instanceof String ? Long.parseLong((String) m.get("ci"), 16) : android.telephony.CellInfo.UNAVAILABLE_LONG;
                    return new android.telephony.CellInfoNr(c, serving, now, new android.telephony.CellIdentityNr(hex(m, "physical-ci"), hex(m, "tac"), n(m, "nrarfcn"), new int[0], mcc, mnc, nci, name, name, List.of()),
                            serving ? (android.telephony.CellSignalStrengthNr) first(s, android.telephony.CellSignalStrengthNr.class) : new android.telephony.CellSignalStrengthNr(U, U, U, rsrp, rsrq, dbm(m, "sinr")));
                }
                case 5: return new android.telephony.CellInfoLte(c, serving, now, new android.telephony.CellIdentityLte(hex(m, "ci"), hex(m, "physical-ci"), hex(m, "tac"), n(m, "earfcn"), new int[0], U, mcc, mnc, name, name, List.of(), null),
                        serving ? (android.telephony.CellSignalStrengthLte) first(s, android.telephony.CellSignalStrengthLte.class) : new android.telephony.CellSignalStrengthLte(U, rsrp, rsrq, U, U, n(m, "timing-advance")),
                        new android.telephony.CellConfigLte());
                case 3: return new android.telephony.CellInfoWcdma(c, serving, now, new android.telephony.CellIdentityWcdma(hex(m, "lac"), hex(m, "ci"), n(m, "psc"), n(m, "uarfcn"), mcc, mnc, name, name, List.of(), null),
                        serving ? (android.telephony.CellSignalStrengthWcdma) first(s, android.telephony.CellSignalStrengthWcdma.class) : new android.telephony.CellSignalStrengthWcdma(U, U, dbm(m, "rscp"), dbm(m, "ecio")));
                case 2: return new android.telephony.CellInfoGsm(c, serving, now, new android.telephony.CellIdentityGsm(hex(m, "lac"), hex(m, "ci"), n(m, "arfcn"), U, mcc, mnc, name, name, List.of()),
                        serving ? (android.telephony.CellSignalStrengthGsm) first(s, android.telephony.CellSignalStrengthGsm.class) : new android.telephony.CellSignalStrengthGsm(U, U, n(m, "timing-advance")));
                default: return null;
            }
        }
        private static int hex(Map<String, Object> m, String k) {
            try { return m.get(k) instanceof String ? Integer.parseInt((String) m.get(k), 16) : android.telephony.CellInfo.UNAVAILABLE; }
            catch (NumberFormatException e) { return android.telephony.CellInfo.UNAVAILABLE; }
        }
        private static int n(Map<String, Object> m, String k) { Integer i = num(m.get(k)); return i == null ? android.telephony.CellInfo.UNAVAILABLE : i; }
        private static int dbm(Map<String, Object> m, String k) { return m.get(k) instanceof Number ? (int) Math.round(((Number) m.get(k)).doubleValue()) : android.telephony.CellInfo.UNAVAILABLE; }
        /** The serving cell (CellInfo of ServiceStateTracker/NetworkRegistrationInfo) from Modem.Location's "MCC,MNC,LAC,CI,TAC", or null. */
        android.telephony.CellInfo cell(String lacci) {
            String[] f = lacci.split(",");
            if (!registered() || f.length < 4) return null;
            final int U = android.telephony.CellInfo.UNAVAILABLE;
            int lac = hex(f[2]), ci = hex(f[3]), tac = f.length > 4 ? hex(f[4]) : U;
            String mcc = f[0], mnc = f[1], name = operatorName();
            long now = android.os.SystemClock.elapsedRealtimeNanos();
            android.telephony.SignalStrength s = signalStrength();
            int c = android.telephony.CellInfo.CONNECTION_PRIMARY_SERVING;
            switch (generation(networkType())) {
                case 5: return new android.telephony.CellInfoNr(c, true, now, new android.telephony.CellIdentityNr(U, tac, U, new int[0], mcc, mnc, ci, name, name, List.of()),
                        (android.telephony.CellSignalStrengthNr) first(s, android.telephony.CellSignalStrengthNr.class));
                case 4: return new android.telephony.CellInfoLte(c, true, now, new android.telephony.CellIdentityLte(ci, U, tac, U, new int[0], U, mcc, mnc, name, name, List.of(), null),
                        (android.telephony.CellSignalStrengthLte) first(s, android.telephony.CellSignalStrengthLte.class), new android.telephony.CellConfigLte());
                case 3: return new android.telephony.CellInfoWcdma(c, true, now, new android.telephony.CellIdentityWcdma(lac, ci, U, U, mcc, mnc, name, name, List.of(), null),
                        (android.telephony.CellSignalStrengthWcdma) first(s, android.telephony.CellSignalStrengthWcdma.class));
                default: return new android.telephony.CellInfoGsm(c, true, now, new android.telephony.CellIdentityGsm(lac, ci, U, U, mcc, mnc, name, name, List.of()),
                        (android.telephony.CellSignalStrengthGsm) first(s, android.telephony.CellSignalStrengthGsm.class));
            }
        }
        private static android.telephony.CellSignalStrength first(android.telephony.SignalStrength s, Class<? extends android.telephony.CellSignalStrength> c) {
            List<? extends android.telephony.CellSignalStrength> l = s.getCellSignalStrengths(c);
            try { return l.isEmpty() ? c.getConstructor().newInstance() : l.get(0); } catch (ReflectiveOperationException e) { throw new IllegalStateException(e); }
        }
        /** The generation of a network type (TelephonyManager's network classes). */
        private static int generation(int t) {
            switch (t) {
                case TelephonyManager.NETWORK_TYPE_NR: return 5;
                case TelephonyManager.NETWORK_TYPE_LTE: return 4;
                case TelephonyManager.NETWORK_TYPE_UMTS: case TelephonyManager.NETWORK_TYPE_HSDPA: case TelephonyManager.NETWORK_TYPE_HSUPA: case TelephonyManager.NETWORK_TYPE_HSPA:
                case TelephonyManager.NETWORK_TYPE_HSPAP: case TelephonyManager.NETWORK_TYPE_EVDO_0: case TelephonyManager.NETWORK_TYPE_EVDO_A: case TelephonyManager.NETWORK_TYPE_EVDO_B: return 3;
                default: return 2;
            }
        }
        private static int hex(String v) { try { return Integer.parseInt(v.trim(), 16); } catch (NumberFormatException e) { return android.telephony.CellInfo.UNAVAILABLE; } }
        String operatorName() { return registered() ? str(GPP, "OperatorName") : ""; }
        /** The best of MMModemAccessTechnology; LTE with NR is NR NSA, which Android reports as LTE */
        private static final int[][] TECH = {{1 << 14 | 1 << 16 | 1 << 17, TelephonyManager.NETWORK_TYPE_LTE}, {1 << 15, TelephonyManager.NETWORK_TYPE_NR}, {1 << 9, TelephonyManager.NETWORK_TYPE_HSPAP},
                {1 << 8, TelephonyManager.NETWORK_TYPE_HSPA}, {1 << 7, TelephonyManager.NETWORK_TYPE_HSUPA}, {1 << 6, TelephonyManager.NETWORK_TYPE_HSDPA}, {1 << 5, TelephonyManager.NETWORK_TYPE_UMTS},
                {1 << 13, TelephonyManager.NETWORK_TYPE_EVDO_B}, {1 << 12, TelephonyManager.NETWORK_TYPE_EVDO_A}, {1 << 11, TelephonyManager.NETWORK_TYPE_EVDO_0}, {1 << 10, TelephonyManager.NETWORK_TYPE_1xRTT},
                {1 << 4, TelephonyManager.NETWORK_TYPE_EDGE}, {1 << 3, TelephonyManager.NETWORK_TYPE_GPRS}, {1 << 1 | 1 << 2, TelephonyManager.NETWORK_TYPE_GSM}};
        int networkType() {
            if (registered()) for (int[] t : TECH) if ((n(MODEM, "AccessTechnologies", 0) & t[0]) != 0) return t[1];
            return TelephonyManager.NETWORK_TYPE_UNKNOWN;
        }
        int data() {
            switch (modem()) {
                case 11: return TelephonyManager.DATA_CONNECTED;
                case 10: return TelephonyManager.DATA_CONNECTING;
                case 9: return TelephonyManager.DATA_DISCONNECTING;
                default: return TelephonyManager.DATA_DISCONNECTED;
            }
        }
        ServiceState service() {
            ServiceState s = new ServiceState();
            s.setVoiceRegState(voice());
            s.setDataRegState(registered() ? ServiceState.STATE_IN_SERVICE : radioOff() ? ServiceState.STATE_POWER_OFF : ServiceState.STATE_OUT_OF_SERVICE);
            s.setRoaming(roaming());
            if (registered()) s.setOperatorName(operatorName(), operatorName(), operatorNumeric());
            s.setIsManualSelection(false);
            // ServiceStateTracker: the registration of the circuit and the packet switched domain on the cellular transport
            int reg = registered() ? (roaming() ? NetworkRegistrationInfo.REGISTRATION_STATE_ROAMING : NetworkRegistrationInfo.REGISTRATION_STATE_HOME)
                    : radioOff() ? NetworkRegistrationInfo.REGISTRATION_STATE_NOT_REGISTERED_OR_SEARCHING
                    : registration() == 2 ? NetworkRegistrationInfo.REGISTRATION_STATE_NOT_REGISTERED_SEARCHING
                    : registration() == 3 ? NetworkRegistrationInfo.REGISTRATION_STATE_DENIED : NetworkRegistrationInfo.REGISTRATION_STATE_NOT_REGISTERED_OR_SEARCHING;
            int tech = networkType();
            for (int domain : new int[] {NetworkRegistrationInfo.DOMAIN_CS, NetworkRegistrationInfo.DOMAIN_PS}) {
                List<Integer> services = !registered() ? List.of() : domain == NetworkRegistrationInfo.DOMAIN_CS
                        ? List.of(NetworkRegistrationInfo.SERVICE_TYPE_VOICE, NetworkRegistrationInfo.SERVICE_TYPE_SMS) : List.of(NetworkRegistrationInfo.SERVICE_TYPE_DATA);
                s.addNetworkRegistrationInfo(new NetworkRegistrationInfo.Builder().setDomain(domain)
                        .setTransportType(android.telephony.AccessNetworkConstants.TRANSPORT_TYPE_WWAN).setRegistrationState(reg)
                        .setAccessNetworkTechnology(tech).setAvailableServices(services).setRegisteredPlmn(registered() ? operatorNumeric() : null).build());
            }
            return s;
        }
        int phoneType() { return gsm() ? TelephonyManager.PHONE_TYPE_GSM : cdma() ? TelephonyManager.PHONE_TYPE_CDMA : TelephonyManager.PHONE_TYPE_NONE; }
    }

    /** SMS-DELIVER PDUs (3GPP TS 23.040, the SMSC in front as from the RIL) of a received SMS, which ModemManager has put together: GSM 7 bit if
     *  the text fits, else UCS-2, split as a sender does. */
    private static int ref;
    static byte[][] pdus(Map<String, Object> sms) throws Exception {
        String text = String.valueOf(sms.getOrDefault("Text", "")), number = String.valueOf(sms.getOrDefault("Number", "")), smsc = String.valueOf(sms.getOrDefault("SMSC", ""));
        byte[] scts = scts(sms.get("Timestamp")), data = sms.get("Data") instanceof byte[] ? (byte[]) sms.get("Data") : new byte[0];
        if (text.isEmpty() && data.length > 0) return new byte[][] {pdu(smsc, number, 0x04, scts, null, data, -1)};
        com.android.internal.telephony.GsmAlphabet.TextEncodingDetails ted = GsmAlphabet.countGsmSeptets(text, false);
        List<String> parts = new ArrayList<>();
        int units = ted != null ? ted.codeUnitCount : text.length(), one = ted != null ? 160 : 70, many = ted != null ? 153 : 67;
        for (int i = 0; i < text.length(); ) {
            int e = units <= one ? text.length() : ted != null ? GsmAlphabet.findGsmSeptetLimitIndex(text, i, many, 0, 0) : Math.min(text.length(), i + many);
            if (ted == null && e < text.length() && Character.isHighSurrogate(text.charAt(e - 1))) e--;
            parts.add(text.substring(i, e));
            i = e;
        }
        if (parts.isEmpty()) parts.add("");
        ref = ref + 1 & 0xff;
        byte[][] r = new byte[parts.size()][];
        for (int i = 0; i < r.length; i++) {
            byte[] h = null;
            if (r.length > 1) {
                SmsHeader.ConcatRef c = new SmsHeader.ConcatRef();
                c.refNumber = ref; c.seqNumber = i + 1; c.msgCount = r.length; c.isEightBits = true;
                SmsHeader x = new SmsHeader();
                x.concatRef = c;
                h = SmsHeader.toByteArray(x);
            }
            if (ted != null) {   // the first byte: septets, with the header
                byte[] ud = GsmAlphabet.stringToGsm7BitPackedWithHeader(parts.get(i), h, 0, 0);
                r[i] = pdu(smsc, number, 0, scts, h, Arrays.copyOfRange(ud, 1, ud.length), ud[0] & 0xff);
            } else r[i] = pdu(smsc, number, 0x08, scts, h, parts.get(i).getBytes(StandardCharsets.UTF_16BE), -1);
        }
        return r;
    }
    /** udl >= 0: ud is packed, with the header in it; else octets behind the header */
    private static byte[] pdu(String smsc, String number, int dcs, byte[] scts, byte[] header, byte[] ud, int udl) throws Exception {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        byte[] sc = smsc.isEmpty() ? null : android.telephony.PhoneNumberUtils.networkPortionToCalledPartyBCDWithLength(smsc);
        o.write(sc == null ? new byte[1] : sc);
        o.write(0x04 | (header != null ? 0x40 : 0));   // SMS-DELIVER, no more messages
        address(o, number);
        o.write(0); o.write(dcs); o.write(scts);
        if (udl >= 0) o.write(udl);
        else {
            o.write((header != null ? header.length + 1 : 0) + ud.length);
            if (header != null) { o.write(header.length); o.write(header); }
        }
        o.write(ud);
        return o.toByteArray();
    }
    /** SMS-STATUS-REPORT (3GPP TS 23.040 9.2.2.3, the SMSC in front as from the RIL) of a sent SMS with this TP-Status. */
    static byte[] statusReport(Map<String, Object> sms, int status) throws Exception {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(0);   // no SMSC address
        o.write(0x06);   // SMS-STATUS-REPORT, no more messages
        Integer mr = num(sms.get("MessageReference"));
        o.write(mr == null ? 0 : mr & 0xff);
        address(o, String.valueOf(sms.getOrDefault("Number", "")));
        o.write(scts(sms.get("Timestamp"))); o.write(scts(sms.get("DischargeTimestamp")));
        o.write(status);
        return o.toByteArray();
    }
    /** TP-OA/TP-RA: a phone number in semi-octets, else alphanumeric in GSM 7 bit */
    private static void address(ByteArrayOutputStream o, String number) throws Exception {
        if (number.matches("\\+?[0-9*#]+")) {
            String d = number.startsWith("+") ? number.substring(1) : number;
            byte[] bcd = android.telephony.PhoneNumberUtils.numberToCalledPartyBCD(d);   // its type first
            o.write(d.length()); o.write(d.length() < number.length() ? 0x91 : 0x81); o.write(bcd, 1, bcd.length - 1);
        } else {   // alphanumeric
            byte[] p = GsmAlphabet.stringToGsm7BitPacked(number, 0, true, 0, 0);
            o.write(((p[0] & 0xff) * 7 + 3) / 4); o.write(0xd0); o.write(p, 1, p.length - 1);
        }
    }
    /** TP-SCTS of ModemManager's ISO 8601 time (zone +HH or +HH:MM) */
    private static byte[] scts(Object time) {
        OffsetDateTime t;
        try { String s = String.valueOf(time); t = OffsetDateTime.parse(s.matches(".*[+-]\\d\\d") ? s + ":00" : s); }
        catch (java.time.format.DateTimeParseException e) { t = OffsetDateTime.now(); }
        int[] v = {t.getYear() % 100, t.getMonthValue(), t.getDayOfMonth(), t.getHour(), t.getMinute(), t.getSecond(), Math.abs(t.getOffset().getTotalSeconds() / 900)};
        byte[] r = new byte[7];
        for (int i = 0; i < 7; i++) r[i] = (byte) (v[i] % 10 << 4 | v[i] / 10);
        if (t.getOffset().getTotalSeconds() < 0) r[6] |= 0x08;
        return r;
    }
}
