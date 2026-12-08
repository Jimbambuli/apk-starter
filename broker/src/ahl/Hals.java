package ahl;

import android.os.Binder;
import android.os.IBinder;
import android.os.IServiceCallback;
import java.io.File;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The Android world's native HAL processes: unchanged AOSP HALs of the x86_64 device build (bionic), run as init and
 * servicemanager run them on a device. The device build's files are in /system/device/{system,vendor} (components/aosp.sh);
 * on the device-ART path the root is the device world itself (/system, /vendor: broker/device-world.sh, components/device.sh),
 * whose HALs include glibc programs of its host/ part (the audio HAL on PipeWire: box.sh hal).
 * <ul>
 * <li>declared: the instances of the VINTF manifest fragments in vendor/etc/vintf/manifest (servicemanager's isDeclared),
 *     AIDL ones and native ones (passthrough libraries: openDeclaredPassthroughHal, the gralloc mapper);
 * <li>started: the init services of class early_hal and hal in vendor/etc/init/*.rc, all of them when an instance is first
 *     asked for (init's class_start early_hal and hal at boot, here on first need), each in a sandbox of its own as the rc
 *     file's user (box.sh hal), one of the group graphics with a render server of its own instead of /dev/dri;
 * <li>reached: a HAL process finds this broker's service manager at /dev/socket/rpc_servicemanager (libbinder without
 *     kernel binder), a socket of its own on which every call has its uid; it may add only declared instances, and only
 *     those of HAL processes with its uid (servicemanager's SELinux check on add).
 * <li>restarted: a service that exits and is not oneshot starts again, and its "onrestart restart NAME" commands restart
 *     the services they name (init's Service::Reap and Restart): audioserver and the audio HALs restart each other, as
 *     audioserver.rc and the HALs' rc files say.
 * </ul>
 * The property area the HAL processes read is made once before the first of them starts (box.sh properties): the device
 * build's build.prop files and servicemanager.ready (this broker is their service manager).
 */
final class Hals {
    static final String DEVICE = System.getenv("AHL_DEVICE_ART") != null ? "" : "/system/device";
    /** uids of the rc files' users (system/core/libcutils/include/private/android_filesystem_config.h) */
    private static final Map<String, Integer> AID = Map.of("system", 1000, "media", 1013, "keystore", 1017, "mediaex", 1040, "audioserver", 1041,
            "mediacodec", 1046, "artd", 1082, "nobody", 9999);

    private static final class Rc {
        final String name; final List<String> argv; final int uid;
        String aidl;       // "interface aidl NAME": a lazy service, started when NAME is asked for
        boolean allData;   // "capabilities DAC_OVERRIDE": init lets it reach all of /data (artd)
        boolean chown;     // "capabilities CHOWN": it may give files to other uids (artd: compiled code); here without effect (box.sh hal)
        boolean gpu;       // "group ... graphics": the GPU's group on a device (ueventd: /dev/dri); here a render server of its own (box.sh hal)
        boolean net;       // "group ... inet": sockets of the internet on a device (paranoid networking); here the network (box.sh hal)
        String sockets = "";   // "socket NAME ...": init's sockets of the service, made by it at /dev/socket/NAME (box.sh hal)
        boolean oneshot;   // "oneshot": not started again when it exits
        List<String> onrestart = List.of();   // "onrestart restart NAME": the services restarted with it
        boolean display;   // the composer: the display hardware a device gives it (/dev/dri) is the desktop here (box.sh hal: Wayland)
        Process process;
        long started;         // SystemClock.uptimeMillis() of its last start
        boolean restarting;   // exited, its next start is due (init's SVC_RESTARTING)
        boolean restart;      // killed by a restart command: it starts again even if oneshot (init's SVC_RESTART)
        Rc(String name, List<String> argv, int uid) { this.name = name; this.argv = argv; this.uid = uid; }
    }
    /** the device build's composer3 service (device/generic/goldfish hals/hwc3/hwc3.rc): AHL's Wayland bridge (AHL draft 7.2 §8) */
    private static final String COMPOSER = "vendor.hwcomposer-3";
    private static Set<String> declared;
    private static Set<String> frameworkDeclared;
    private static List<Rc> services;
    private static boolean propertiesMade = System.getenv("AHL_DEVICE_ART") != null;   // device-ART path: init's role made it (device-world.sh)
    private static final Map<String, List<IServiceCallback>> CALLBACKS = new ConcurrentHashMap<>();

    /** servicemanager's isDeclared: an AIDL instance of a manifest fragment */
    static synchronized boolean declared(String name) {
        if (declared == null) declared = readManifests(new File(DEVICE + "/vendor/etc/vintf/manifest"));
        return declared.contains(name);
    }

    /** servicemanager's isDeclared, which reads the framework's manifest as well as the device's: the framework's fragments
     *  in system/etc/vintf/manifest declare the services of system processes and APEXes (mediaserver's declares the software
     *  Codec2 store that media.swcodec of the APEX com.android.media.swcodec serves); they are no HALs this broker starts */
    static synchronized boolean declaredAnywhere(String name) {
        if (frameworkDeclared == null) frameworkDeclared = readManifests(new File(DEVICE + "/system/etc/vintf/manifest"));
        return declared(name) || frameworkDeclared.contains(name);
    }

    /** servicemanager's getDeclaredInstances: the instances of the manifest fragments for the interface, both manifests */
    static synchronized List<String> declaredInstances(String iface) {
        declaredAnywhere("");
        Set<String> all = new TreeSet<>(declared);
        all.addAll(frameworkDeclared);
        List<String> r = new ArrayList<>();
        for (String d : all) if (d.startsWith(iface + "/")) r.add(d.substring(iface.length() + 1));
        return r;
    }

    /** the uids of the native services started (startNative): they add their services as on a device, where
     *  servicemanager lets their SELinux domain add them */
    private static final Set<Integer> NATIVE_UIDS = ConcurrentHashMap.newKeySet();
    static boolean nativeUid(int uid) { return NATIVE_UIDS.contains(uid); }

    private static final Map<String, Integer> PIDS = new ConcurrentHashMap<>();
    /** the pid of the HAL process that added the instance, else orElse (servicemanager's debugPid) */
    static int pid(String name, int orElse) { return PIDS.getOrDefault(name, orElse); }

    /** The thread the HAL processes are started from: they end with the thread that started them (spawn's and bwrap's
     *  parent-death signal), and the thread of a lookup ends with its caller's session; this one with the broker. */
    private static final java.util.concurrent.ExecutorService LAUNCHER = java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "hals"); t.setDaemon(true); return t;
    });

    /** servicemanager's tryStartService: the HAL processes start (they add their instances themselves) */
    static synchronized void start(String name) {
        if (!declared(name)) return;
        if (services == null) services = readRcFiles(new File(DEVICE + "/vendor/etc/init"), null);
        for (Rc s : services) if (s.process == null || !s.process.isAlive()) {
            try { LAUNCHER.submit(() -> { launch(s); return null; }).get(); }
            catch (InterruptedException | java.util.concurrent.ExecutionException e) {
                D.log("hals: cannot start " + s.name + ": " + (e.getCause() != null ? e.getCause() : e));
            }
        }
    }

    /** init's start of a native service of /system/etc/init or of an APEX's etc (init reads both; media.swcodec of the APEX
     *  com.android.media.swcodec), e.g. surfaceflinger: its process, before the system services that wait for it (AHL draft
     *  7.2 §3: native services unchanged as bionic processes) */
    static synchronized void startNative(String name) throws java.io.IOException {
        List<File> dirs = new ArrayList<>(List.of(new File(DEVICE + "/system/etc/init")));
        File[] apexes = new File(DEVICE + "/apex").listFiles(File::isDirectory);
        if (apexes != null) for (File a : apexes) dirs.add(new File(a, "etc"));
        for (File d : dirs) for (Rc s : readRcFiles(d, name)) {
            try { LAUNCHER.submit(() -> { launch(s); return null; }).get(); }
            catch (InterruptedException | java.util.concurrent.ExecutionException e) { throw new java.io.IOException("cannot start " + name, e); }
            NATIVE_UIDS.add(s.uid);
            return;
        }
        throw new java.io.IOException("no init service " + name + " in " + DEVICE + "/system/etc/init or an APEX's etc");
    }

    private static Map<String, Rc> lazy;
    /** servicemanager's tryStartService for a name no one added: init's ctl.interface_start of the service whose rc file
     *  declares it (interface aidl NAME) in the world's /system/etc/init or an APEX's etc (ART's artd); started once while it lives */
    static synchronized void startLazy(String name) {
        if (System.getenv("AHL_DEVICE_ART") == null) return;
        if (lazy == null) {
            lazy = new HashMap<>();
            List<File> dirs = new ArrayList<>(List.of(new File("/system/etc/init")));
            File[] apexes = new File("/apex").listFiles(File::isDirectory);
            if (apexes != null) for (File a : apexes) dirs.add(new File(a, "etc"));
            for (File d : dirs) for (Rc s : readRcFiles(d, "")) if (s.aidl != null) lazy.putIfAbsent(s.aidl, s);
        }
        Rc s = lazy.get(name);
        if (s == null || (s.process != null && s.process.isAlive())) return;
        try { LAUNCHER.submit(() -> { launch(s); return null; }).get(); NATIVE_UIDS.add(s.uid); }
        catch (InterruptedException | java.util.concurrent.ExecutionException e) {
            D.log("hals: cannot start " + s.name + ": " + (e.getCause() != null ? e.getCause() : e));
        }
    }

    /** servicemanager's addService from a HAL process: a declared instance, from a HAL process of the caller's uid */
    static boolean add(String name, IBinder b) {
        int uid = Binder.getCallingUid();
        synchronized (Hals.class) {
            // as servicemanager logs its refusals (VINTF, SELinux)
            String refused = !declared(name) ? "not declared" : services == null || services.stream().noneMatch(s -> s.uid == uid)
                    ? "no HAL process of that uid" : null;
            if (refused != null) { D.log("hals: " + name + " not added from uid " + uid + ": " + refused); return false; }
        }
        Broker.SERVICES.put(name, b);
        PIDS.put(name, Binder.getCallingPid());
        try {
            b.linkToDeath(() -> { Broker.SERVICES.remove(name, b); PIDS.remove(name); D.log("hals: " + name + " died"); }, 0);
        } catch (android.os.RemoteException e) { Broker.SERVICES.remove(name, b); return true; }
        D.log("hals: " + name + " added by uid " + uid);
        notifyAdded(name, b);
        return true;
    }

    /** servicemanager's notification of an added service to those registered for its name (also for the native services'
     *  own services: AudioService waits for media.audio_policy this way, DefaultAudioPolicyFacade) */
    static void notifyAdded(String name, IBinder b) {
        for (IServiceCallback c : CALLBACKS.getOrDefault(name, List.of())) {
            // servicemanager does not look at the callbacks' results either: none of them stops the add
            try { c.onRegistration(name, b); } catch (android.os.RemoteException | RuntimeException e) {
                D.log("hals: callback for " + name + " dropped: " + e); CALLBACKS.get(name).remove(c);
            }
        }
    }

    static void registerForNotifications(String name, IServiceCallback c) {
        CALLBACKS.computeIfAbsent(name, n -> new java.util.concurrent.CopyOnWriteArrayList<>()).add(c);
        IBinder b = Broker.SERVICES.get(name);
        if (b != null) { try { c.onRegistration(name, b); } catch (android.os.RemoteException e) { CALLBACKS.get(name).remove(c); } }
    }

    static void unregisterForNotifications(String name, IServiceCallback c) {
        List<IServiceCallback> l = CALLBACKS.get(name);
        if (l != null) l.removeIf(x -> x.asBinder() == c.asBinder());
    }

    /** init's restart_period: a service that exits starts again that long after its last start at the earliest */
    private static final long RESTART_PERIOD_MS = 5000;
    private static final Map<String, Rc> STARTED = new ConcurrentHashMap<>();   // the services started, by name
    private static final java.util.concurrent.ScheduledExecutorService RESTARTS = java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "hals-restart"); t.setDaemon(true); return t;
    });

    /** init's Service::Reap for a service whose process p exited */
    private static synchronized void reaped(Rc s, Process p) {
        if (s.process != p) return;
        s.process = null;
        boolean commanded = s.restart;
        s.restart = false;
        if (s.oneshot && !commanded) { D.log("hals: " + s.name + " exited"); return; }
        s.restarting = true;
        D.log("hals: " + s.name + " exited, restarting");
        for (String name : s.onrestart) restart(name);
        RESTARTS.schedule(() -> {
            synchronized (Hals.class) {
                if (!s.restarting) return;   // started meanwhile (a lookup, a restart command)
                try { LAUNCHER.submit(() -> { launch(s); return null; }).get(); }
                catch (InterruptedException | java.util.concurrent.ExecutionException e) {
                    D.log("hals: cannot restart " + s.name + ": " + (e.getCause() != null ? e.getCause() : e));
                }
            }
        }, Math.max(0, s.started + RESTART_PERIOD_MS - android.os.SystemClock.uptimeMillis()), java.util.concurrent.TimeUnit.MILLISECONDS);
    }

    /** init's command "restart NAME" (Service::Restart): a running service is killed and starts again as one that exited
     *  (its sandbox ends with its launcher, as init kills the service's process group); one about to restart is left to
     *  that; a name that is no service started here (another device's HAL in AOSP's rc files) is none of this world.
     *  As init, which waits for the killed process group's end and reaps it before it starts any service again: the
     *  service has exited and its own onrestart commands have run when this returns, so they find the service that
     *  restarts it about to restart, not its next process. */
    private static void restart(String name) {
        Rc s = STARTED.get(name);
        Process p = s == null ? null : s.process;
        if (p == null || !p.isAlive()) return;
        s.restart = true;
        p.destroyForcibly();
        try { p.waitFor(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return; }
        reaped(s, p);
    }

    private static void launch(Rc s) throws java.io.IOException {
        if (!propertiesMade) { makeProperties(); propertiesMade = true; }
        // in the device world in its /dev/socket, as init's sockets: a path under the data directory can pass the 108 bytes of
        // sockaddr_un (libbinder aborts)
        String sock = (System.getenv("AHL_DEVICE_ART") != null ? "/dev/socket" : Broker.sockDir) + "/hal-" + s.name + ".sock";
        Broker.serveAt(sock, s.uid, 0);   // a sandbox of one process: no calls forwarded within it
        List<String> cmd = new ArrayList<>(List.of("/bin/bash", System.getenv("AHL_B") + "/box.sh", "hal", sock, String.valueOf(s.uid)));
        cmd.addAll(s.argv);
        ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.appendTo(Zygote.log(s.name)));
        if (s.allData) pb.environment().put("AHL_HAL_ALL_DATA", "1");   // box.sh hal: the world's /data
        if (s.chown) pb.environment().put("AHL_HAL_CHOWN", "1");         // box.sh hal: libahl_d_owner
        if (s.gpu) pb.environment().put("AHL_HAL_GPU", "1");            // box.sh hal: Vulkan over its own render server
        if (s.net) pb.environment().put("AHL_HAL_NET", "1");            // box.sh hal: the network
        if (!s.sockets.isEmpty()) pb.environment().put("AHL_HAL_SOCKETS", s.sockets.trim());   // box.sh hal: its /dev/socket in the world's
        if (s.display) pb.environment().put("AHL_HAL_DISPLAY", "1");    // box.sh hal: the desktop's Wayland socket and the broker's desktop sockets
        Process p = s.process = pb.start();
        s.started = android.os.SystemClock.uptimeMillis(); s.restarting = false; STARTED.put(s.name, s);
        Thread reaper = new Thread(() -> { try { p.waitFor(); reaped(s, p); } catch (InterruptedException e) { } }, "hals-reap-" + s.name);
        reaper.setDaemon(true); reaper.start();
        D.log("hals: started " + s.name + " (" + String.join(" ", s.argv) + ") as uid " + s.uid);
    }

    /** the property area (box.sh properties): the device build's properties, then the service manager's; no hwservicemanager (no HIDL, no /dev/hwbinder) */
    private static void makeProperties() throws java.io.IOException {
        Process p = new ProcessBuilder("/bin/bash", System.getenv("AHL_B") + "/box.sh", "properties")
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.appendTo(Zygote.log("properties"))).start();
        try (java.io.OutputStream o = p.getOutputStream()) {
            for (String f : new String[] {DEVICE + "/system/build.prop", DEVICE + "/vendor/build.prop"})
                if (new File(f).exists()) o.write(Files.readAllBytes(new File(f).toPath()));
            o.write("\nservicemanager.ready=true\nhwservicemanager.disabled=true\n".getBytes());
        }
        try { if (p.waitFor() != 0) throw new java.io.IOException("property area not made (properties.log)"); }
        catch (InterruptedException e) { throw new java.io.IOException(e); }
    }

    /** AIDL instances (PACKAGE.INTERFACE/INSTANCE) of VINTF manifest fragments: fqname, or interface name + instance */
    private static Set<String> readManifests(File dir) {
        Set<String> r = new HashSet<>();
        File[] fs = dir.listFiles((d, n) -> n.endsWith(".xml"));
        if (fs == null) return r;
        for (File f : fs) try {
            org.w3c.dom.NodeList hals = javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(f).getElementsByTagName("hal");
            for (int i = 0; i < hals.getLength(); i++) {
                org.w3c.dom.Element h = (org.w3c.dom.Element) hals.item(i);
                String pkg = text(h, "name");
                if ("native".equals(h.getAttribute("format"))) {   // a passthrough library (mapper): NAME/INSTANCE, as servicemanager's NativeName
                    org.w3c.dom.NodeList in = h.getElementsByTagName("instance");
                    for (int k = 0; k < in.getLength(); k++) r.add(pkg + "/" + in.item(k).getTextContent().trim());
                    org.w3c.dom.NodeList fq = h.getElementsByTagName("fqname");   // as assembled: @VERSION/INSTANCE
                    for (int k = 0; k < fq.getLength(); k++) { String q = fq.item(k).getTextContent().trim(); r.add(pkg + q.substring(q.lastIndexOf('/'))); }
                    continue;
                }
                if (!"aidl".equals(h.getAttribute("format"))) continue;   // HIDL: no RPC binder
                org.w3c.dom.NodeList fq = h.getElementsByTagName("fqname");
                for (int j = 0; j < fq.getLength(); j++) r.add(pkg + "." + fq.item(j).getTextContent().trim());
                org.w3c.dom.NodeList itf = h.getElementsByTagName("interface");
                for (int j = 0; j < itf.getLength(); j++) {
                    org.w3c.dom.Element e = (org.w3c.dom.Element) itf.item(j);
                    org.w3c.dom.NodeList in = e.getElementsByTagName("instance");
                    for (int k = 0; k < in.getLength(); k++) r.add(pkg + "." + text(e, "name") + "/" + in.item(k).getTextContent().trim());
                }
            }
        } catch (Exception e) { D.log("hals: " + f + ": " + e); }
        D.log("hals: declared " + r);
        return r;
    }
    private static String text(org.w3c.dom.Element e, String tag) {
        org.w3c.dom.NodeList l = e.getElementsByTagName(tag);
        return l.getLength() == 0 ? "" : l.item(0).getTextContent().trim();
    }

    /** init services of class early_hal or hal, the one named only, or ("") those with an AIDL interface: "service NAME PATH ARGS", "class hal", "user USER",
     *  "interface aidl NAME", "capabilities", "group", "socket NAME", "oneshot", "onrestart restart NAME" (init's service parser, those keywords) */
    private static List<Rc> readRcFiles(File dir, String only) {
        List<Rc> r = new ArrayList<>();
        File[] fs = dir.listFiles((d, n) -> n.endsWith(".rc"));
        if (fs == null) return r;
        for (File f : fs) try {
            String name = null, user = "root", aidl = null, sockets = ""; List<String> argv = null, onrestart = new ArrayList<>(); boolean take = false, all = false, own = false, gpu = false, net = false, oneshot = false;
            for (String line : Files.readAllLines(f.toPath())) {
                String[] w = line.replaceAll("#.*", "").trim().split("\\s+");
                if (w[0].equals("service") && w.length >= 3 || w[0].equals("on")) {
                    if (name != null && take) r.add(rc(name, argv, user, aidl, all, own, gpu, net, sockets, oneshot, onrestart));
                    name = null;
                }
                if (w[0].equals("service") && w.length >= 3) {
                    name = w[1]; argv = List.of(w).subList(2, w.length); user = "root"; aidl = null; take = false; all = false; own = false; gpu = false; net = false; sockets = ""; oneshot = false; onrestart = new ArrayList<>();
                } else if (name != null && w[0].equals("class"))
                    take = take || (only == null ? List.of(w).contains("hal") || List.of(w).contains("early_hal") : name.equals(only));
                else if (name != null && w[0].equals("user") && w.length > 1) user = w[1];
                else if (name != null && w[0].equals("interface") && w.length > 2 && w[1].equals("aidl")) { aidl = w[2]; take = take || "".equals(only); }
                else if (name != null && w[0].equals("capabilities")) { all = List.of(w).contains("DAC_OVERRIDE"); own = List.of(w).contains("CHOWN"); }
                else if (name != null && w[0].equals("group")) { gpu = List.of(w).subList(1, w.length).contains("graphics"); net = List.of(w).subList(1, w.length).contains("inet"); }
                else if (name != null && w[0].equals("socket") && w.length > 1) sockets += " " + w[1];
                else if (name != null && w[0].equals("oneshot")) oneshot = true;
                else if (name != null && w[0].equals("onrestart") && w.length > 2 && w[1].equals("restart")) onrestart.add(w[w.length - 1]);   // the name, after "--only-if-running"
            }
            if (name != null && take) r.add(rc(name, argv, user, aidl, all, own, gpu, net, sockets, oneshot, onrestart));
        } catch (java.io.IOException e) { D.log("hals: " + f + ": " + e); }
        r.removeIf(Objects::isNull);
        return r;
    }
    private static Rc rc(String name, List<String> argv, String user, String aidl, boolean allData, boolean chown, boolean gpu, boolean net, String sockets,
            boolean oneshot, List<String> onrestart) {
        Integer uid = AID.get(user);
        if (uid != null) {
            Rc s = new Rc(name, argv, uid); s.aidl = aidl; s.allData = allData; s.chown = chown; s.gpu = gpu; s.net = net; s.sockets = sockets;
            s.display = name.equals(COMPOSER); s.oneshot = oneshot; s.onrestart = onrestart;
            return s;
        }
        D.log("hals: " + name + " not started: its user " + user + " has no uid here");
        return null;
    }
}
