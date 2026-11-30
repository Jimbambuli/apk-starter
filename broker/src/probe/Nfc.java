package probe;

import android.Manifest;
import android.app.PendingIntent;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.pm.PackageParser;
import android.content.pm.ResolveInfo;
import android.content.res.XmlResourceParser;
import android.net.Uri;
import android.nfc.*;
import android.nfc.tech.*;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import android.os.SystemClock;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * NfcService ("nfc") with neard (org.neard on the system bus) as its controller. It polls while an app's activity is resumed
 * (Android: while the screen is on), if an app uses the adapter or an installed one declares activities for tags, and
 * dispatches a tag as NfcDispatcher: reader mode, foreground dispatch, then the manifests. neard reads the NDEF message and
 * gives it as records, from which it is built again; there is no raw access, so nothing can be transceived or written.
 */
final class Nfc extends INfcAdapter.Stub implements Broker.Died {
    static final String NEARD = "org.neard", ADAPTER = "org.neard.Adapter", TAG = "org.neard.Tag", RECORD = "org.neard.Record", OM = "org.freedesktop.DBus.ObjectManager";
    private static final int IO = -1, DISCONNECTED = -5;   // com.android.nfc.ErrorCodes
    private static final ThreadPoolExecutor EXEC = new ThreadPoolExecutor(1, 1, 10, TimeUnit.SECONDS, new LinkedBlockingQueue<>(),
            r -> { Thread t = new Thread(r, "nfc"); t.setDaemon(true); return t; });
    static { EXEC.allowCoreThreadTimeOut(true); }
    private static void post(Runnable r) { EXEC.execute(() -> { try { r.run(); } catch (RuntimeException e) { D.log("broker: nfc: " + android.util.Log.getStackTraceString(e)); } }); }

    /** The desktop has NFC: an activity was resumed or paused. */
    static void activity() {
        Nfc n = (Nfc) Broker.SERVICES.get("nfc");
        if (n == null && declared()) n = (Nfc) Broker.service("nfc");
        if (n != null) post(n::update);
    }
    /** An app that was started once and holds NFC has activities for tags. */
    private static boolean declared() {
        for (Pm.Pkg k : Broker.pm.byName.values()) if (k.started && k.granted.contains(Manifest.permission.NFC))
            for (PackageParser.Activity a : k.p.activities) for (PackageParser.ActivityIntentInfo i : a.intents)
                if (i.hasAction(NfcAdapter.ACTION_NDEF_DISCOVERED) || i.hasAction(NfcAdapter.ACTION_TECH_DISCOVERED) || i.hasAction(NfcAdapter.ACTION_TAG_DISCOVERED)) return true;
        return false;
    }

    Nfc() { Broker.ON_PROCESS_DIED.add(this); }
    @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
        try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
    }

    // ---- what the apps want
    static final class Reader { final int uid, pid, flags; final IAppCallback cb; Reader(int uid, int pid, int flags, IAppCallback cb) { this.uid = uid; this.pid = pid; this.flags = flags; this.cb = cb; } }
    static final class Override_ {
        final PendingIntent intent; final IntentFilter[] filters; final String[][] techs;
        Override_(PendingIntent i, IntentFilter[] f, String[][] t) { intent = i; filters = f; techs = t; }
    }
    private final Map<Integer, Reader> readers = new ConcurrentHashMap<>();      // by uid
    private final Map<Integer, Override_> overrides = new ConcurrentHashMap<>();
    private final Set<Integer> users = ConcurrentHashMap.newKeySet();            // uids
    private long pausedUntil;

    public void processDied(int uid, int pid, boolean last) {
        readers.values().removeIf(r -> r.pid == pid);
        if (last) { overrides.remove(uid); users.remove(uid); }
        post(this::update);
    }
    /** The apps' permission; the first call connects. */
    private void user() {
        int uid = Binder.getCallingUid();
        if (Am.checkComponentPermission(Manifest.permission.NFC, Binder.getCallingPid(), uid, 0, -1, true) != PackageManager.PERMISSION_GRANTED)
            throw new SecurityException("NFC permission required");
        use();
    }
    private void use() {
        if (android.os.UserHandle.isApp(Binder.getCallingUid()) && users.add(Binder.getCallingUid())) connect();
    }
    private static void admin() {
        if (Am.checkComponentPermission(Manifest.permission.WRITE_SECURE_SETTINGS, Binder.getCallingPid(), Binder.getCallingUid(), 0, -1, true) != PackageManager.PERMISSION_GRANTED)
            throw new SecurityException("WRITE_SECURE_SETTINGS permission required");
    }
    private static boolean resumed() { return Am.TOKENS.values().stream().anyMatch(s -> !s.died && !s.paused); }
    /** Of the uids with a resumed activity the one with the keyboard, else the one resumed last; -1: none */
    private static int foreground(Set<Integer> uids) {
        if (uids.contains(WlFocus.focusedUid) && Am.uidResumed(WlFocus.focusedUid)) return WlFocus.focusedUid;
        Am.Start n = null;
        for (Am.Start s : Am.TOKENS.values()) if (uids.contains(s.uid) && !s.died && !s.paused && (n == null || s.resumedAt > n.resumedAt)) n = s;
        return n == null ? -1 : n.uid;
    }

    // ---- neard
    private volatile Dbus bus;
    private Map<String, Map<String, Map<String, Object>>> objects = Map.of();
    private boolean polling;
    private volatile boolean on;
    private final Map<Integer, Tg> tags = new ConcurrentHashMap<>();   // in the field, by handle
    private int handles = (int) SystemClock.elapsedRealtime() & 0xffffff;   // also the cookies: an earlier broker's tags are not these
    static final class Tg {
        final int handle; final String path; final Tag tag; final NdefMessage message; volatile ITagRemovedCallback ignored; volatile int timeout;
        Tg(int handle, String path, Tag tag, NdefMessage message) { this.handle = handle; this.path = path; this.tag = tag; this.message = message; }
    }

    private synchronized void connect() {
        if (bus != null) return;
        long id = Binder.clearCallingIdentity();
        try {
            Dbus b = Dbus.system();
            b.subscribe(NEARD, null, null, null, (p, i, m, a) -> post(() -> signal(i, m, a)));
            bus = b;
            load();
            b.watch(NEARD, false, there -> post(() -> { load(); update(); }));
        } catch (Dbus.Error e) { D.log("broker: nfc: " + e.getMessage()); }
        finally { Binder.restoreCallingIdentity(id); }
        post(this::update);
    }
    @SuppressWarnings("unchecked") private synchronized void load() {
        try { objects = bus == null ? Map.of() : (Map<String, Map<String, Map<String, Object>>>) bus.call(NEARD, "/", OM, "GetManagedObjects", "")[0]; }
        catch (Dbus.Error e) { objects = Map.of(); D.log("broker: nfc: " + e.getMessage()); }
        String a = adapter();
        boolean was = on;
        on = a != null && Boolean.TRUE.equals(objects.get(a).get(ADAPTER).get("Powered"));
        polling = a != null && Boolean.TRUE.equals(objects.get(a).get(ADAPTER).get("Polling"));
        if (was != on && bus != null) BroadcastQueue.system(new Intent(NfcAdapter.ACTION_ADAPTER_STATE_CHANGED).addFlags(Intent.FLAG_RECEIVER_REGISTERED_ONLY_BEFORE_BOOT)
                .putExtra(NfcAdapter.EXTRA_ADAPTER_STATE, getState_()), false, 0);
        for (Tg t : tags.values()) if (!objects.containsKey(t.path)) {
            tags.remove(t.handle);
            D.log("broker: nfc: tag " + t.path + " gone");
            if (t.ignored != null) try { t.ignored.onTagRemoved(); } catch (RemoteException e) { /* gone */ }
        }
    }
    private String adapter() {
        String r = null;
        for (String p : new TreeSet<>(objects.keySet())) if (objects.get(p).containsKey(ADAPTER) && r == null) r = p;
        return r;
    }
    /** On EXEC. The records follow the tag in signals of their own: a tag is taken when they have settled. */
    private void signal(String itf, String member, Object[] a) {
        if (bus == null || !itf.equals(OM) && !member.equals("PropertiesChanged")) return;
        load();
        if (member.equals("InterfacesAdded") && ((Map<?, ?>) a[1]).containsKey(TAG)) {
            Scheduling.TIMER.schedule(() -> post(() -> found((String) a[0])), 200, TimeUnit.MILLISECONDS);
            return;   // neard ended its poll loop
        }
        update();
    }
    private void update() {
        boolean r = resumed();
        if (bus == null) { if (r && declared()) connect(); return; }
        if (users.isEmpty() && !(r && declared())) {
            D.log("broker: nfc: no users");
            if (polling) call("StopPollLoop", "");
            synchronized (this) { bus.close(); bus = null; objects = Map.of(); tags.clear(); polling = on = false; }
            return;
        }
        boolean want = r && on && SystemClock.elapsedRealtime() >= pausedUntil;
        if (want && !polling && objects.values().stream().noneMatch(o -> o.containsKey(TAG))) call("StartPollLoop", "s", "Initiator");
        else if (!want && polling) call("StopPollLoop", "");
    }
    private void call(String method, String sig, Object... args) {
        try { bus.call(NEARD, adapter(), ADAPTER, method, sig, args); polling = method.startsWith("Start"); }
        catch (Dbus.Error e) { D.log("broker: nfc: " + method + ": " + e.getMessage()); }
    }

    private void found(String path) {
        synchronized (this) { load(); }
        Map<String, Map<String, Object>> o = objects.get(path);
        if (o == null || !o.containsKey(TAG) || tags.values().stream().anyMatch(t -> t.path.equals(path))) { update(); return; }
        List<NdefRecord> l = new ArrayList<>();
        for (String p : new TreeSet<>(objects.keySet())) if (p.startsWith(path + "/") && objects.get(p).containsKey(RECORD)) {
            Map<String, Object> m = objects.get(p).get(RECORD);
            try { NdefRecord r = record(m); if (r != null) l.add(r); else D.log("broker: nfc: record type " + m.get("Type")); }
            catch (RuntimeException e) { D.log("broker: nfc: record " + m.keySet() + ": " + e); }
        }
        NdefMessage msg = l.isEmpty() ? null : new NdefMessage(l.toArray(new NdefRecord[0]));
        Map<String, Object> p = o.get(TAG);
        byte[] uid = p.get("Uid") instanceof byte[] ? (byte[]) p.get("Uid") : new byte[0];
        int h = ++handles;
        Tag t = tag(h, uid, String.valueOf(p.get("Type")), Boolean.TRUE.equals(p.get("ReadOnly")), msg);
        tags.put(h, new Tg(h, path, t, msg));
        D.log("broker: nfc: tag " + path + " " + p.get("Type") + " " + Arrays.toString(t.getTechList()) + " records " + l.size());
        dispatch(t, msg);
    }

    /** NDEF from neard's record properties (src/ndef.c record_properties). */
    private static NdefRecord record(Map<String, Object> m) {
        switch (String.valueOf(m.get("Type"))) {
            case "Text": return text(m);
            case "URI": return NdefRecord.createUri((String) m.get("URI"));
            case "MIME": return NdefRecord.createMime((String) m.get("MIME"), m.get("MIMEPayload") instanceof byte[] ? (byte[]) m.get("MIMEPayload") : new byte[0]);
            case "AAR": return NdefRecord.createApplicationRecord((String) m.get("AAR"));
            case "SmartPoster": {
                List<NdefRecord> l = new ArrayList<>(List.of(NdefRecord.createUri((String) m.get("URI"))));
                if (m.get("Representation") != null) l.add(text(m));
                String act = (String) m.get("Action");
                if (act != null) l.add(new NdefRecord(NdefRecord.TNF_WELL_KNOWN, "act".getBytes(StandardCharsets.US_ASCII), null, new byte[] {(byte) ("Do".equals(act) ? 0 : "Save".equals(act) ? 1 : 2)}));
                return new NdefRecord(NdefRecord.TNF_WELL_KNOWN, NdefRecord.RTD_SMART_POSTER, null, new NdefMessage(l.toArray(new NdefRecord[0])).toByteArray());
            }
            default: return null;
        }
    }
    /** RTD Text: status (bit 7 UTF-16, bits 0-5 length of the language), language, text */
    private static NdefRecord text(Map<String, Object> m) {
        boolean utf16 = "UTF-16".equals(m.get("Encoding"));
        byte[] lang = String.valueOf(m.getOrDefault("Language", "en")).getBytes(StandardCharsets.US_ASCII);
        byte[] t = String.valueOf(m.getOrDefault("Representation", "")).getBytes(utf16 ? StandardCharsets.UTF_16BE : StandardCharsets.UTF_8);
        byte[] d = new byte[1 + lang.length + t.length];
        d[0] = (byte) ((utf16 ? 0x80 : 0) | lang.length & 0x3f);
        System.arraycopy(lang, 0, d, 1, lang.length); System.arraycopy(t, 0, d, 1 + lang.length, t.length);
        return new NdefRecord(NdefRecord.TNF_WELL_KNOWN, NdefRecord.RTD_TEXT, null, d);
    }
    /** The technologies NativeNfcTag reports for the tag types of the NFC Forum. */
    private Tag tag(int handle, byte[] uid, String type, boolean readOnly, NdefMessage msg) {
        int[] techs; int ndef;
        switch (type) {
            case "Type 1": ndef = Ndef.TYPE_1; techs = new int[] {TagTechnology.NFC_A}; break;
            case "Type 2": ndef = Ndef.TYPE_2; techs = new int[] {TagTechnology.NFC_A}; break;
            case "Type 3": ndef = Ndef.TYPE_3; techs = new int[] {TagTechnology.NFC_F}; break;
            case "Type 4": ndef = Ndef.TYPE_4; techs = new int[] {TagTechnology.NFC_A, TagTechnology.ISO_DEP}; break;
            case "Type 5": ndef = Ndef.TYPE_OTHER; techs = new int[] {TagTechnology.NFC_V}; break;
            default: ndef = Ndef.TYPE_OTHER; techs = new int[] {TagTechnology.NFC_A};
        }
        Bundle[] x = new Bundle[techs.length + (msg == null ? 0 : 1)];
        for (int i = 0; i < techs.length; i++) {
            x[i] = new Bundle();
            if (techs[i] == TagTechnology.NFC_A) { x[i].putShort(NfcA.EXTRA_SAK, (short) 0); x[i].putByteArray(NfcA.EXTRA_ATQA, new byte[2]); }   // neard has neither
        }
        if (msg != null) {
            techs = Arrays.copyOf(techs, techs.length + 1); techs[techs.length - 1] = TagTechnology.NDEF;
            Bundle b = x[techs.length - 1] = new Bundle();
            b.putParcelable(Ndef.EXTRA_NDEF_MSG, msg); b.putInt(Ndef.EXTRA_NDEF_MAXLENGTH, msg.getByteArrayLength());
            b.putInt(Ndef.EXTRA_NDEF_CARDSTATE, readOnly ? Ndef.NDEF_MODE_READ_ONLY : Ndef.NDEF_MODE_READ_WRITE); b.putInt(Ndef.EXTRA_NDEF_TYPE, ndef);
        }
        return new Tag(uid, techs, x, handle, handle, tagService);
    }

    // ---- NfcDispatcher
    private void dispatch(Tag t, NdefMessage msg) {
        int uid = foreground(readers.keySet());
        Reader r = readers.get(uid);
        if (r != null) {
            List<String> l = Arrays.asList(t.getTechList());
            int f = (l.contains(NfcA.class.getName()) ? NfcAdapter.FLAG_READER_NFC_A | NfcAdapter.FLAG_READER_NFC_B : 0) | (l.contains(NfcF.class.getName()) ? NfcAdapter.FLAG_READER_NFC_F : 0)
                    | (l.contains(NfcV.class.getName()) ? NfcAdapter.FLAG_READER_NFC_V : 0);   // neard's "Type 4": A or B
            if ((r.flags & f) == 0) { D.log("broker: nfc: not a tag uid " + uid + " reads"); return; }
            D.log("broker: nfc: tag to the reader of uid " + uid);
            try { r.cb.onTagDiscovered((r.flags & NfcAdapter.FLAG_READER_SKIP_NDEF_CHECK) != 0 ? withoutNdef(t) : t); } catch (RemoteException e) { D.log("broker: nfc: " + e); }
            return;
        }
        Intent i = new Intent().putExtra(NfcAdapter.EXTRA_TAG, t).putExtra(NfcAdapter.EXTRA_ID, t.getId());
        Uri u = null; String mime = null;
        if (msg != null) {
            i.putExtra(NfcAdapter.EXTRA_NDEF_MESSAGES, new NdefMessage[] {msg});
            u = msg.getRecords()[0].toUri(); mime = msg.getRecords()[0].toMimeType();
        }
        boolean ndef = u != null || mime != null;
        uid = foreground(overrides.keySet());
        Override_ o = overrides.get(uid);
        if (o != null) {   // tryOverrides
            if (ndef && filter(o, set(i, NfcAdapter.ACTION_NDEF_DISCOVERED, u, mime)) || techMatch(t, o.techs, set(i, NfcAdapter.ACTION_TECH_DISCOVERED, null, null))
                    || filter(o, set(i, NfcAdapter.ACTION_TAG_DISCOVERED, null, null))) {
                D.log("broker: nfc: foreground dispatch " + i.getAction() + " to uid " + uid);
                try { o.intent.send(Broker.context, android.app.Activity.RESULT_OK, i); return; }
                catch (PendingIntent.CanceledException e) { D.log("broker: nfc: " + e); }
            }
        }
        if (msg != null) {
            List<String> aar = new ArrayList<>();
            for (NdefRecord x : msg.getRecords()) if (x.getTnf() == NdefRecord.TNF_EXTERNAL_TYPE && Arrays.equals(x.getType(), NdefRecord.RTD_ANDROID_APP)) aar.add(new String(x.getPayload(), StandardCharsets.US_ASCII));
            if (ndef) for (String p : aar) if (start(set(i, NfcAdapter.ACTION_NDEF_DISCOVERED, u, mime).setPackage(p))) return;
            for (String p : aar) {
                Intent l = Broker.context.getPackageManager().getLaunchIntentForPackage(p);
                if (l != null && start(l)) return;
            }
            i.setPackage(null);
            if (ndef && start(set(i, NfcAdapter.ACTION_NDEF_DISCOVERED, u, mime))) return;
        }
        set(i, NfcAdapter.ACTION_TECH_DISCOVERED, null, null);
        List<ResolveInfo> m = new ArrayList<>();
        for (ResolveInfo x : Broker.context.getPackageManager().queryIntentActivities(i, PackageManager.GET_META_DATA)) if (x.activityInfo.exported && techMatch(t, techLists(x), i)) m.add(x);
        if (m.size() == 1) i.setClassName(m.get(0).activityInfo.packageName, m.get(0).activityInfo.name);
        if (!m.isEmpty() && start(i)) return;
        if (!start(set(i, NfcAdapter.ACTION_TAG_DISCOVERED, null, null).setComponent(null))) D.log("broker: nfc: no activity for the tag");
    }
    private static Intent set(Intent i, String action, Uri u, String mime) { return i.setAction(action).setDataAndType(u, u == null ? mime : null); }
    private static boolean filter(Override_ o, Intent i) {
        if (o.filters == null) return o.techs == null;
        for (IntentFilter f : o.filters) if (f.match(null, i, false, "Nfc") >= 0) return true;
        return false;
    }
    /** Every technology of one of the lists is the tag's. */
    private static boolean techMatch(Tag t, String[][] lists, Intent i) {
        if (lists != null) for (String[] l : lists) if (l != null && l.length > 0 && Arrays.asList(t.getTechList()).containsAll(Arrays.asList(l))) return true;
        return false;
    }
    /** The tech-list meta-data of an activity (RegisteredComponentCache). */
    private static String[][] techLists(ResolveInfo x) {
        List<String[]> r = new ArrayList<>(); List<String> l = null;
        int res = x.activityInfo.metaData == null ? 0 : x.activityInfo.metaData.getInt(NfcAdapter.ACTION_TECH_DISCOVERED);
        if (res == 0) return null;
        try (XmlResourceParser p = Broker.context.getPackageManager().getResourcesForApplication(x.activityInfo.applicationInfo).getXml(res)) {
            for (int e; (e = p.next()) != XmlResourceParser.END_DOCUMENT; ) {
                if (e == XmlResourceParser.START_TAG && "tech-list".equals(p.getName())) l = new ArrayList<>();
                else if (e == XmlResourceParser.START_TAG && "tech".equals(p.getName()) && l != null) l.add(p.nextText().trim());
                else if (e == XmlResourceParser.END_TAG && "tech-list".equals(p.getName()) && l != null) { r.add(l.toArray(new String[0])); l = null; }
            }
        } catch (Exception e) { D.log("broker: nfc: tech-list of " + x.activityInfo.name + ": " + e); }
        return r.toArray(new String[0][]);
    }
    /** As the NFC app; a new activity for each tag (Android: in a task cleared before, NfcRootActivity). */
    private static boolean start(Intent i) {
        int rc = Am.startActivityAs(android.os.Process.NFC_UID, -1, "com.android.nfc", new Intent(i).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK), null);
        return rc >= 0;
    }
    private static Tag withoutNdef(Tag t) {
        int[] techs = Arrays.stream(t.getTechCodeList()).filter(x -> x != TagTechnology.NDEF).toArray();
        return new Tag(t.getId(), techs, Arrays.stream(techs).mapToObj(t::getTechExtras).toArray(Bundle[]::new), t.getServiceHandle(), t.getServiceHandle(), t.getTagService());
    }

    // ---- NfcAdapterService
    private int getState_() { return on ? NfcAdapter.STATE_ON : NfcAdapter.STATE_OFF; }
    public int getState() { Broker.who("nfc.getState"); use(); return getState_(); }
    public INfcTag getNfcTagInterface() { return tagService; }
    public INfcCardEmulation getNfcCardEmulationInterface() { return null; }
    public INfcFCardEmulation getNfcFCardEmulationInterface() { return null; }
    public IT4tNdefNfcee getT4tNdefNfceeInterface() { return null; }
    private boolean power(boolean v) {
        admin();
        use();
        long id = Binder.clearCallingIdentity();
        try { synchronized (this) { bus.set(NEARD, adapter(), ADAPTER, "Powered", "b", v); } return true; } catch (Dbus.Error | RuntimeException e) { D.log("broker: nfc: " + e); return false; }
        finally { Binder.restoreCallingIdentity(id); }
    }
    public boolean enable(String pkg) { return power(true); }
    public boolean disable(boolean save, String pkg) { return power(false); }
    public int pausePolling(long ms) { admin(); pausedUntil = SystemClock.elapsedRealtime() + ms; post(this::update); Scheduling.TIMER.schedule(() -> post(this::update), ms + 1, TimeUnit.MILLISECONDS); return 0; }
    public int resumePolling() { admin(); pausedUntil = 0; post(this::update); return 0; }
    public void setForegroundDispatch(PendingIntent intent, IntentFilter[] filters, TechListParcel techs) {
        user();
        int uid = Binder.getCallingUid();
        if (!Am.uidForeground(uid)) { D.log("broker: nfc: setForegroundDispatch: uid " + uid + " is not in the foreground"); return; }
        if (intent == null) { overrides.remove(uid); return; }
        if (filters != null) for (IntentFilter f : filters) if (f == null) throw new IllegalArgumentException("null IntentFilter");
        overrides.put(uid, new Override_(intent, filters == null || filters.length == 0 ? null : filters, techs == null ? null : techs.getTechLists()));
    }
    public void setAppCallback(IAppCallback cb) { user(); }
    public void setReaderMode(IBinder b, IAppCallback cb, int flags, Bundle extras, String pkg) {
        user();
        int uid = Binder.getCallingUid();
        if (!Am.uidForeground(uid) && flags != 0) { D.log("broker: nfc: setReaderMode: uid " + uid + " is not in the foreground"); return; }
        if (flags == 0 || cb == null) readers.remove(uid); else readers.put(uid, new Reader(uid, Binder.getCallingPid(), flags, cb));
    }
    public boolean ignore(int handle, int debounceMs, ITagRemovedCallback cb) {
        user();
        Tg t = tags.get(handle);
        if (t == null) return false;
        t.ignored = cb;   // it is not dispatched again before it leaves, anyway
        return true;
    }
    public void verifyNfcPermission() { user(); }
    public boolean isNfcSecureEnabled() { return false; }
    public boolean deviceSupportsNfcSecure() { return false; }
    public boolean setNfcSecure(boolean v) { admin(); return false; }
    public NfcAntennaInfo getNfcAntennaInfo() { return null; }
    public boolean isControllerAlwaysOn() { return false; }
    public boolean isControllerAlwaysOnSupported() { return false; }
    public boolean isTagIntentAppPreferenceSupported() { return false; }
    public boolean isTagIntentAllowed(String pkg, int userId) { return true; }
    public boolean isReaderOptionEnabled() { return true; }
    public boolean isReaderOptionSupported() { return false; }
    public boolean isReaderModeAnnotationSupported() { return false; }
    public boolean isObserveModeSupported() { return false; }
    public boolean isObserveModeEnabled() { return false; }
    public boolean setObserveMode(boolean v, String pkg) { return false; }
    public boolean isExitFramesSupported() { return false; }
    public boolean isPowerSavingModeSupported() { return false; }
    public boolean isPowerSavingModeEnabled() { return false; }
    public boolean isWlcEnabled() { return false; }
    public boolean isTagPresent() { return !tags.isEmpty(); }
    public void updateDiscoveryTechnology(IBinder b, int poll, int listen, String pkg) { user(); }

    /** TagService; everything that needs raw access fails as if the tag did not answer. */
    private final INfcTag.Stub tagService = new INfcTag.Stub() {
        final int[] timeouts = new int[11];
        private Tg t(int h) { user(); return tags.get(h); }
        @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
        }
        public int connect(int h, int tech) { return t(h) == null ? DISCONNECTED : 0; }
        public int reconnect(int h) { return t(h) == null ? DISCONNECTED : 0; }
        public int[] getTechList(int h) { Tg t = t(h); return t == null ? null : t.tag.getTechCodeList(); }
        public boolean isNdef(int h) { Tg t = t(h); return t != null && t.message != null; }
        public boolean isPresent(int h) { return t(h) != null; }
        public TransceiveResult transceive(int h, byte[] data, boolean raw) { t(h); return null; }
        public NdefMessage ndefRead(int h) { Tg t = t(h); return t == null ? null : t.message; }
        public int ndefWrite(int h, NdefMessage m) { t(h); return IO; }
        public int ndefMakeReadOnly(int h) { t(h); return IO; }
        public boolean ndefIsWritable(int h) { t(h); return false; }
        public int formatNdef(int h, byte[] key) { t(h); return IO; }
        public Tag rediscover(int h) { Tg t = t(h); return t == null ? null : t.tag; }
        public int setTimeout(int tech, int ms) { user(); if (tech < 1 || tech >= timeouts.length) return -8; timeouts[tech] = ms; return 0; }
        /** NfcTag::resetAllTransceiveTimeouts */
        public int getTimeout(int tech) {
            user();
            int set = tech > 0 && tech < timeouts.length ? timeouts[tech] : 0;
            return set != 0 ? set : tech == TagTechnology.NFC_F ? 255 : tech == TagTechnology.NFC_B || tech == TagTechnology.NFC_V ? 1000 : 618;
        }
        public void resetTimeouts() { user(); Arrays.fill(timeouts, 0); }
        public boolean canMakeReadOnly(int type) { return false; }
        public int getMaxTransceiveLength(int tech) { return tech == TagTechnology.ISO_DEP ? 261 : tech == TagTechnology.NFC_F ? 255 : 253; }
        public boolean getExtendedLengthApdusSupported() { return false; }
        public boolean isTagUpToDate(long cookie) { return t((int) cookie) != null; }
    };
}
