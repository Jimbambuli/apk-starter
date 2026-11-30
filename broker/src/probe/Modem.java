package probe;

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
            MESSAGING = MODEM + ".Messaging", VOICE = MODEM + ".Voice", SIM = MM + ".Sim", SMS = MM + ".Sms", OM = "org.freedesktop.DBus.ObjectManager";
    static final int SUB = 1, SLOT = 0;   // SubscriptionManagerService numbers subscriptions from 1
    interface Observer { void changed(); void sms(Map<String, Object> sms); }

    private static ThreadFactory named(String n) { return r -> { Thread t = new Thread(r, n); t.setDaemon(true); return t; }; }
    private static final ThreadPoolExecutor EXEC = new ThreadPoolExecutor(1, 1, 10, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), named("phone"));
    static { EXEC.allowCoreThreadTimeOut(true); }
    private static final ExecutorService CALLS = new ThreadPoolExecutor(0, 16, 10, TimeUnit.SECONDS, new SynchronousQueue<>(), named("phone-call"));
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
                changed();
            });
            bus = b;
            state = read();
            b.watch(MM, false, there -> changed());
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
    private synchronized Map<String, Object> sms(String p) {
        try { return bus == null ? null : bus.getAll(MM, p, SMS); } catch (Dbus.Error e) { return null; }
    }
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

    /** Messaging.Create and Sms.Send (ModemManager splits a long text); r: the error, or null. Off the caller's thread. */
    void send(String number, String text, java.util.function.Consumer<String> r) {
        CALLS.execute(() -> {
            String err = null;
            Dbus b;
            synchronized (this) { b = bus; if (b != null) calls++; }
            try {
                if (b == null) throw new Dbus.Error("no modem", "");
                Map<String, Object> p = new HashMap<>();
                p.put("number", number); p.put("text", text);
                String path = (String) b.call(MM, state.path, MESSAGING, "Create", "a{sv}", p)[0];
                b.callLong(MM, path, SMS, "Send", "");
            } catch (Dbus.Error e) { err = e.getMessage(); D.log("broker: phone: SMS not sent: " + err); }
            finally { synchronized (this) { if (b != null && --calls == 0) { for (Dbus x : leaving) x.close(); leaving.clear(); } } }
            String f = err;
            post(() -> r.accept(f));
        });
    }

    static Integer num(Object o) { return o instanceof Number ? ((Number) o).intValue() : null; }

    /** What ModemManager says (MM enums of ModemManager-enums.h), as Android says it. */
    static final class State {
        final String path;   // null: no modem
        private final Map<String, Map<String, Object>> m; private final Map<String, Object> sim;
        State(String path, Map<String, Map<String, Object>> m, Map<String, Object> sim) { this.path = path; this.m = m; this.sim = sim; }
        private Object get(String itf, String p) { Map<String, Object> x = m.get(itf); return x == null ? null : x.get(p); }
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
        if (number.matches("\\+?[0-9*#]+")) {
            String d = number.startsWith("+") ? number.substring(1) : number;
            byte[] bcd = android.telephony.PhoneNumberUtils.numberToCalledPartyBCD(d);   // its type first
            o.write(d.length()); o.write(d.length() < number.length() ? 0x91 : 0x81); o.write(bcd, 1, bcd.length - 1);
        } else {   // alphanumeric
            byte[] p = GsmAlphabet.stringToGsm7BitPacked(number, 0, true, 0, 0);
            o.write(((p[0] & 0xff) * 7 + 3) / 4); o.write(0xd0); o.write(p, 1, p.length - 1);
        }
        o.write(0); o.write(dcs); o.write(scts);
        if (udl >= 0) o.write(udl);
        else {
            o.write((header != null ? header.length + 1 : 0) + ud.length);
            if (header != null) { o.write(header.length); o.write(header); }
        }
        o.write(ud);
        return o.toByteArray();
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
