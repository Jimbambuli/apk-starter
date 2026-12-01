package probe;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Ahead-of-time code, as installd/artd and odrefresh on Android: the boot image (with services.jar's code) in
 * WEGC_DEXOPT/KEY, one for each version (box.sh KEY), made at the first start after an installation or update; each
 * package's code in /data/app/PACKAGE/oat/ISA, where ART looks for it, made at its installation, and for all packages
 * after an update. dex2oat runs in its own sandbox (box.sh bootimage, dexopt); only the broker writes these directories:
 * new files beside the old, then renamed. Nothing waits for it, except an install for its own package (bounded): without
 * an image, or a package's code, ART runs as it can (interpreter, JIT).
 *
 * One dex2oat at a time, with processor time nobody else wants, and stopped while an app starts. A package that has no
 * code yet when its app is started first gets it verified (as install without a profile on Android: several times faster
 * than compiling, which follows).
 */
final class Dexopt {
    static final String KEY = System.getenv("WEGC_DEXKEY"), ISA = System.getenv("WEGC_ISA");
    private static final File DIR = new File(System.getenv("WEGC_DEXOPT")), IMAGE = new File(DIR, KEY);
    static final String FULL = "speed", QUICK = "verify";
    private static final long MIN_FREE = 1L << 30, INSTALL_WAIT_MS = 120000, START_MS = 1500;
    private static final int CPUS = Runtime.getRuntime().availableProcessors();

    /** Work of the thread "dexopt": packages to compile, the wanted ones (installs) first. */
    private static final LinkedHashMap<String, CountDownLatch> QUEUE = new LinkedHashMap<>();
    private static String running;       // the package being compiled now, "" the boot image
    private static boolean wanted;       // somebody waits for it: not idle
    private static volatile long lastStart = -START_MS;

    private static volatile boolean image = IMAGE.isDirectory();

    /** At the broker's start: what another version left goes before any app starts, the rest is made in the background. */
    static void start() {
        File[] l = DIR.listFiles();
        if (l != null) for (File f : l) if (f.getName().startsWith(".tmp-")) { if (!locked()) break; Installs.delete(f); }
        unlock();
        List<Pm.Pkg> todo = new ArrayList<>();
        for (Pm.Pkg k : Broker.pm.byName.values()) {
            String filter = state(k);
            if (filter == null) Installs.delete(oat(k));
            if (!FULL.equals(filter)) todo.add(k);
        }
        todo.removeIf(k -> dexFiles(k).isEmpty());
        todo.sort(Comparator.comparing((Pm.Pkg k) -> !k.started));
        Broker.PENDING.add(() -> { synchronized (QUEUE) { return running != null || !QUEUE.isEmpty(); } });
        synchronized (QUEUE) {
            for (Pm.Pkg k : todo) QUEUE.put(k.name, new CountDownLatch(1));
            if (!image) running = "";   // until the thread runs
        }
        if (!image || !todo.isEmpty()) work();
    }
    /** Its code (or the boot image everything needs) is being made. */
    static boolean working(String pkg) { synchronized (QUEUE) { return running != null && (running.isEmpty() || running.equals(pkg)); } }
    private static Thread thread;
    private static void work() {
        synchronized (QUEUE) {
            if (thread != null) return;
            (thread = new Thread(Dexopt::loop, "dexopt")).start();
        }
    }
    private static void loop() {
        while (true) {
            String name; CountDownLatch done;
            synchronized (QUEUE) {
                if (!image && !boot) { running = ""; name = ""; done = null; }
                else if (QUEUE.isEmpty()) { running = null; thread = null; break; }
                else {
                    Map.Entry<String, CountDownLatch> e = QUEUE.entrySet().iterator().next();
                    running = name = e.getKey(); done = e.getValue();
                    QUEUE.remove(name);
                }
                if (done != null) wanted = WANTED.contains(name);
            }
            try { if (done == null) { boot = true; image = bootImage(); } else { Pm.Pkg k = Broker.pm.byName.get(name); if (image && k != null) compile(k, FULL); } }
            catch (IOException | RuntimeException e) { D.log("broker: dexopt " + name + ": " + e); }
            finally { if (done != null) done.countDown(); }
        }
        Life.changed();
    }
    private static boolean boot;   // tried
    private static final Set<String> WANTED = new HashSet<>();   // with QUEUE: installs wait for them

    // ---- the boot image ----

    private static boolean bootImage() throws IOException {
        DIR.mkdirs();
        File failed = new File(DIR, KEY + ".failed");
        if (failed.length() >= 2) { D.log("broker: dexopt: no boot image (failed before)"); return false; }
        if (DIR.getUsableSpace() < MIN_FREE) { D.log("broker: dexopt: not enough free space"); return false; }
        if (!locked()) { D.log("broker: dexopt: another broker makes the boot image"); return false; }
        try {
            if (IMAGE.isDirectory()) return true;
            long t0 = System.nanoTime();
            File tmp = new File(DIR, ".tmp-" + KEY);
            Installs.delete(tmp);
            new File(tmp, ISA).mkdirs();
            int rc = run(null, "bootimage", tmp.getPath());
            File[] l = new File(tmp, ISA).listFiles();
            if (rc != 0 || l == null || !new File(tmp, ISA + "/boot.art").exists()) {
                Installs.delete(tmp);
                if (rc >= 0) Files.write(failed.toPath(), new byte[] {'x'}, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                D.log("broker: dexopt: no boot image (exit " + rc + ", see dexopt.log)");
                return false;
            }
            long size = 0;
            for (File f : l) { sync(f); size += f.length(); }
            sync(new File(tmp, ISA)); sync(tmp);
            Files.move(tmp.toPath(), IMAGE.toPath(), StandardCopyOption.ATOMIC_MOVE);
            sync(DIR);
            D.log("broker: dexopt: boot image " + KEY + " made, " + size / 1024 + " kB (" + D.ms(t0) + " ms)");
            for (File f : DIR.listFiles()) if (!f.getName().equals(KEY) && !f.getName().equals("lock")) Installs.delete(f);   // of other versions
            return true;
        } finally { unlock(); }
    }
    private static int lock = -1;
    private static boolean locked() {
        if (lock < 0) lock = Life.nLock(new File(DIR, "lock").getPath());
        return lock >= 0;
    }
    private static void unlock() { if (lock >= 0) Zygote.nClose(lock); lock = -1; }
    private static void sync(File f) throws IOException {
        try (FileChannel c = FileChannel.open(f.toPath(), StandardOpenOption.READ)) { c.force(true); }
    }

    // ---- packages ----

    private static File oat(Pm.Pkg k) { return new File(Broker.pm.reg, k.name + "/oat"); }
    /** Base and splits with code, in the order of the app's class loader (LoadedApk); not the splits with loaders of their own. */
    private static List<String> dexFiles(Pm.Pkg k) {
        List<String> l = new ArrayList<>();
        List<String> paths = new ArrayList<>(List.of(k.p.baseCodePath));
        if (k.p.splitCodePaths != null && (k.p.applicationInfo.privateFlags & android.content.pm.ApplicationInfo.PRIVATE_FLAG_ISOLATED_SPLIT_LOADING) == 0)
            paths.addAll(List.of(k.p.splitCodePaths));
        for (String p : paths) try (java.util.zip.ZipFile z = new java.util.zip.ZipFile(p)) {
            String n = new File(p).getName();
            if (z.getEntry("classes.dex") != null) l.add(n.substring(0, n.length() - ".apk".length()));
        } catch (IOException e) { D.log("broker: dexopt: " + p + ": " + e); }
        return l;
    }
    /** What the code of a package was made from and for. */
    private static String stamp(Pm.Pkg k) {
        StringBuilder s = new StringBuilder(KEY);
        File[] l = new File(Broker.pm.reg, k.name).listFiles((d, n) -> n.endsWith(".apk"));
        if (l != null) { Arrays.sort(l); for (File f : l) s.append(' ').append(f.getName()).append(' ').append(f.length()).append(' ').append(f.lastModified()); }
        return s.toString();
    }
    /** The filter of the package's code, null: none that is valid. */
    private static String state(Pm.Pkg k) {
        try {
            List<String> l = Files.readAllLines(new File(oat(k), "state").toPath());
            return l.size() == 2 && l.get(0).equals(stamp(k)) ? l.get(1) : null;
        } catch (IOException e) { return null; }
    }

    private static boolean compile(Pm.Pkg k, String filter) throws IOException {
        if (filter.equals(state(k))) return true;
        File dir = new File(oat(k), ISA);
        String stamp = stamp(k);
        long t0 = System.nanoTime(), size = 0;
        dir.mkdirs();
        File[] old = dir.listFiles((d, n) -> n.startsWith(".tmp-"));
        if (old != null) for (File f : old) f.delete();
        if (dir.getUsableSpace() < MIN_FREE) { D.log("broker: dexopt: not enough free space"); return false; }
        List<String> files = dexFiles(k), before = new ArrayList<>(), libs = new ArrayList<>();
        String context = SharedLibs.context(k, libs);
        for (String f : files) {
            List<String> a = new ArrayList<>(List.of("dexopt", k.name, f, filter));
            List<String> more = new ArrayList<>(before);
            more.add("--"); more.add(context); more.addAll(libs);
            int rc = run(k.name, a, more);
            before.add(f);
            File odex = new File(dir, ".tmp-" + f + ".odex"), vdex = new File(dir, ".tmp-" + f + ".vdex");
            if (rc != 0 || odex.length() == 0 || !stamp.equals(stamp(k))) {
                odex.delete(); vdex.delete();
                D.log("broker: dexopt: " + k.name + " " + f + " " + filter + " not compiled (exit " + rc + ")");
                return false;
            }
            size += odex.length() + vdex.length();
            // never an odex with another vdex: the old odex goes first, the new one comes last (ART runs without)
            new File(dir, f + ".odex").delete();
            Files.move(vdex.toPath(), new File(dir, f + ".vdex").toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            odex.setReadable(true, false); new File(dir, f + ".vdex").setReadable(true, false);
            Files.move(odex.toPath(), new File(dir, f + ".odex").toPath(), StandardCopyOption.ATOMIC_MOVE);
        }
        Files.write(new File(oat(k), "state.tmp").toPath(), (stamp + "\n" + filter + "\n").getBytes());
        Files.move(new File(oat(k), "state.tmp").toPath(), new File(oat(k), "state").toPath(), StandardCopyOption.ATOMIC_MOVE);
        D.log("broker: dexopt: " + k.name + " " + filter + ", " + files.size() + " files, " + size / 1024 + " kB (" + D.ms(t0) + " ms)");
        return true;
    }

    /** A package was installed: its code, before the session's result; not for ever. */
    static void installed(Pm.Pkg k) {
        CountDownLatch done = new CountDownLatch(1);
        synchronized (QUEUE) {
            QUEUE.remove(k.name);
            LinkedHashMap<String, CountDownLatch> rest = new LinkedHashMap<>(QUEUE);
            QUEUE.clear(); QUEUE.put(k.name, done); QUEUE.putAll(rest);
            WANTED.add(k.name);
        }
        work();
        try { if (!done.await(INSTALL_WAIT_MS, TimeUnit.MILLISECONDS)) D.log("broker: dexopt: " + k.name + " later"); }
        catch (InterruptedException e) { }
        synchronized (QUEUE) { WANTED.remove(k.name); }
    }

    static boolean hasCode(Pm.Pkg k) { return image && state(k) != null; }
    /** A process of the package is about to start: the rest stops for a moment; code that is missing is verified first. */
    static void starting(Pm.Pkg k, Runnable then) {
        lastStart = android.os.SystemClock.uptimeMillis();
        synchronized (QUEUE) {
            if (!image || !QUEUE.containsKey(k.name) || WANTED.contains(k.name) || Zygote.BY_UID.containsKey(k.uid) || oat(k).exists()) { then.run(); return; }
            QUEUE.remove(k.name);   // not at the same time
        }
        new Thread(() -> {
            try { compile(k, QUICK); } catch (IOException | RuntimeException e) { D.log("broker: dexopt " + k.name + ": " + e); }
            lastStart = android.os.SystemClock.uptimeMillis();
            then.run();
            synchronized (QUEUE) { QUEUE.putIfAbsent(k.name, new CountDownLatch(1)); }
            work();
        }, "dexopt-start").start();
    }

    static boolean startedLately() { return !Am.STARTING.isEmpty() || android.os.SystemClock.uptimeMillis() - lastStart < START_MS; }
    private static int run(String pkg, String... a) throws IOException { return run(pkg, List.of(a), List.of()); }
    /** One dex2oat (box.sh), stopped while apps start unless it is for that start: its exit code. */
    private static int run(String pkg, List<String> a, List<String> more) throws IOException {
        boolean now = a.contains(QUICK), w; synchronized (QUEUE) { w = wanted && pkg != null; }
        List<String> c = new ArrayList<>(List.of("/bin/bash", System.getenv("WEGC_B") + "/box.sh"));
        c.addAll(a); c.add(now || w ? "now" : "idle"); c.add(String.valueOf(now || w ? CPUS : Math.min(CPUS, 4))); c.addAll(more);
        ProcessBuilder b = new ProcessBuilder(c);
        b.redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.appendTo(new File(System.getenv("WEGC_RUN"), "dexopt.log")));
        Process p = b.start();
        OutputStream ctl = p.getOutputStream();
        try {
            boolean paused = false;
            while (!p.waitFor(200, TimeUnit.MILLISECONDS)) {
                boolean busy = !now && startedLately();
                if (busy != paused) { try { ctl.write(busy ? 'p' : 'c'); ctl.flush(); } catch (IOException e) { } paused = busy; }   // it just ended
            }
        } catch (InterruptedException e) { return -1; }
        finally { try { ctl.close(); } catch (IOException e) { } }   // ends it (dexrun.c), when it has not
        return p.exitValue();
    }
}
