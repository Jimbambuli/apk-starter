package probe;

import android.app.IApplicationThread;
import com.android.internal.os.TransferPipe;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * «Debug» of an app (AppConfig "debug"): from its first process to its last one a recording in RUN/debug: a snapshot 1.5 s
 * after each resumed activity (its own dump as dumpsys activity top, its views as cmd window dump-visible-window-views,
 * which hold no text) with the log lines since the one before; at the end one zip of it. Layout of apk-starter-debug, whose
 * rules for personal data (sanitize.py) apply; "full" keeps everything (name ends in -FULL). The newest 5 of an app, at most
 * 200 MB of all. Nothing here is loaded for an app without it.
 */
final class Recording {
    static final int KEEP = 5, MAX_SNAPSHOTS = 50;
    static final long MAX_BYTES = 200L << 20;
    private static final Map<Integer, Recording> RUNNING = new ConcurrentHashMap<>();   // by uid
    private static boolean listening;

    final Pm.Pkg pkg; final boolean full; final File dir, log; long logPos; int n;
    final Map<String, Integer> removed = new TreeMap<>(), ids = new TreeMap<>();
    final List<String> steps = new ArrayList<>();

    Recording(Pm.Pkg k, boolean full) {
        pkg = k; this.full = full;
        log = new File(System.getenv("WEGC_RUN") + "/apps/" + k.name + ".log");
        logPos = log.length();
        dir = new File(root(), k.name + "-" + new java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.ROOT).format(new java.util.Date()) + (full ? "-FULL" : ""));
    }
    static File root() { return new File(System.getenv("WEGC_RUN") + "/debug"); }

    /** A process of the package starts. */
    static synchronized void started(Pm.Pkg k) {
        if (RUNNING.containsKey(k.uid)) return;
        Recording r = new Recording(k, "full".equals(AppConfig.recording(k.name)));
        r.dir.mkdirs();
        RUNNING.put(k.uid, r);
        AppConfig.recorded = true;
        D.log("broker: recording " + r.dir);
        if (listening) return;
        listening = true;
        Broker.ON_PROCESS_DIED.add((uid, pid, last) -> { if (last) ended(uid); });
        Broker.PENDING.add(() -> !RUNNING.isEmpty());   // it is packed first
    }
    static void resumed(Am.Start s) {
        Recording r = RUNNING.isEmpty() ? null : RUNNING.get(s.uid);
        if (r != null) Zygote.IDLE.schedule(() -> { Thread t = new Thread(() -> r.snapshot(s), "recording"); t.setDaemon(true); t.start(); }, 1500, TimeUnit.MILLISECONDS);
    }
    static void ended(int uid) {
        Recording r = RUNNING.get(uid);
        if (r == null) return;
        Thread t = new Thread(() -> { try { r.finish(); } catch (IOException | RuntimeException e) { D.log("broker: recording: " + e); } finally { RUNNING.remove(uid, r); Life.changed(); } }, "recording");
        t.start();
    }

    synchronized void snapshot(Am.Start s) {
        if (s.died || s.token == null || n >= MAX_SNAPSHOTS) return;
        IApplicationThread t = Am.PROCS.get(s.proc);
        if (t == null) return;
        try {
            String name = String.format("%02d-%s", n++, s.ai.name.substring(s.ai.name.lastIndexOf('.') + 1).replaceAll("[^A-Za-z0-9_.-]+", "_"));
            File d = new File(dir, name);
            d.mkdirs();
            File raw = new File(d, "activity.txt");
            try (TransferPipe tp = new TransferPipe(); FileOutputStream o = new FileOutputStream(raw)) {
                o.write(("TASK " + pkg.name + " id=" + s.seq + " userId=0\n  ACTIVITY " + s.ai.packageName + "/" + s.ai.name + " " + Integer.toHexString(System.identityHashCode(s.token)) + " pid=" + Am.pid(s) + "\n").getBytes());
                o.flush();
                t.dumpActivity(tp.getWriteFd(), s.token, "    ", new String[0]);
                tp.go(o.getFD(), 10000);
            } catch (IOException | android.os.RemoteException e) { D.log("broker: recording: " + e); }
            clean(raw);
            try (FileOutputStream o = new FileOutputStream(new File(d, "views.zip"))) { Windows.dumpViews(o.getFD()); }
            log(new File(d, "log.txt"));
            steps.add(name);
        } catch (IOException | RuntimeException e) { D.log("broker: recording: " + e); }
    }

    /** The app's log since the last time. */
    private void log(File to) throws IOException {
        byte[] b = new byte[0];
        if (log.exists()) try (RandomAccessFile f = new RandomAccessFile(log, "r")) {
            if (f.length() < logPos) logPos = 0;
            b = new byte[(int) Math.min(f.length() - logPos, 32 << 20)];
            f.seek(logPos); f.readFully(b); logPos += b.length;
        }
        Files.write(to.toPath(), (full ? new String(b, StandardCharsets.UTF_8) : text(new String(b, StandardCharsets.UTF_8))).getBytes(StandardCharsets.UTF_8));
    }
    private void clean(File f) throws IOException {
        if (!full && f.exists()) Files.write(f.toPath(), text(new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8)).getBytes(StandardCharsets.UTF_8));
    }

    private synchronized void finish() throws IOException {
        log(new File(dir, "log-end.txt"));
        String steps = "\"" + String.join("\", \"", this.steps) + "\"";
        Files.write(new File(dir, "manifest.json").toPath(), ("{\"format\": \"apk-starter-debug/1\", \"target\": \"apk-starter\", \"package\": \"" + pkg.name + "\", \"version\": \""
                + (pkg.p == null ? "" : String.valueOf(pkg.p.mVersionName).replaceAll("[\"\\\\]", "_")) + "\", \"recorded\": \"" + dir.getName() + "\", \"full\": " + full
                + ", \"steps\": [" + (this.steps.isEmpty() ? "" : steps) + "]}\n").getBytes(StandardCharsets.UTF_8));
        StringBuilder c = new StringBuilder("Recording of " + pkg.name + " by APK Starter\n\nNN-ACTIVITY/activity.txt  the activity's own dump\nNN-ACTIVITY/views.zip     its views (no text)\n"
                + "NN-ACTIVITY/log.txt       the app's log until then; log-end.txt: the rest\n\n");
        if (full) c.append("NOTHING WAS REMOVED: do not pass it on.\n");
        else { c.append("Removed (number of places):\n"); for (Map.Entry<String, Integer> e : removed.entrySet()) c.append("  ").append(e.getKey()).append(": ").append(e.getValue()).append('\n'); }
        Files.write(new File(dir, "CONTENTS.txt").toPath(), c.toString().getBytes(StandardCharsets.UTF_8));
        File zip = new File(dir.getPath() + ".zip");
        try (ZipOutputStream z = new ZipOutputStream(new FileOutputStream(zip)); java.util.stream.Stream<java.nio.file.Path> w = Files.walk(dir.toPath())) {
            for (java.nio.file.Path p : (Iterable<java.nio.file.Path>) w.filter(Files::isRegularFile)::iterator) {
                z.putNextEntry(new ZipEntry(dir.getName() + "/" + dir.toPath().relativize(p)));
                Files.copy(p, z);
            }
        }
        Installs.delete(dir);
        D.log("broker: recording " + zip + " (" + zip.length() / 1024 + " kB, " + this.steps.size() + " snapshots)");
        File[] all = root().listFiles();
        if (all == null) return;
        Arrays.sort(all, Comparator.comparingLong(File::lastModified).reversed());
        int mine = 0; long sum = 0;
        for (File f : all) {
            sum += f.length();
            if (f.getName().startsWith(pkg.name + "-") && ++mine > KEEP || sum > MAX_BYTES && !f.equals(zip)) { if (f.isFile()) f.delete(); }
        }
    }

    // ---- personal data (apk-starter-debug sanitize.py)

    private static final Pattern SECRET = Pattern.compile("(?i)\\b(authorization|cookie|set-cookie|bearer)(\\s*[:=]?\\s+)[^\\s\"']{6,}"
            + "|(?<![\\w.-])(token|access_token|password|passwd|secret|api_?key|session_?id|sid|auth)=([^&\\s\"'<>;]+)");
    private static final Pattern EMAIL = Pattern.compile("(?<![\\w@.%+-])[A-Za-z0-9._%+-]+@[A-Za-z0-9-]+(?:\\.[A-Za-z0-9-]+)*\\.[A-Za-z]{2,}(?![\\w@-])");
    private static final Pattern IPV4 = Pattern.compile("(?<![\\w.])(?:\\d{1,3}\\.){3}\\d{1,3}(?![\\w.])");
    private static final Pattern IPV6 = Pattern.compile("(?<![\\w:.])(?:[0-9A-Fa-f]{1,4}:){3,7}[0-9A-Fa-f]{1,4}(?![\\w:])");
    private static final Pattern MAC = Pattern.compile("(?<![\\w:])(?:[0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}(?![\\w:])");

    String text(String t) {
        String home = System.getenv("HOME"), user = System.getenv("USER"), host = null;
        try { host = new String(Files.readAllBytes(new File("/proc/sys/kernel/hostname").toPath())).trim(); } catch (IOException e) { /* none */ }
        if (home != null && home.length() > 1) t = sub("home", Pattern.compile(Pattern.quote(home) + "(?![\\w.-])"), t, m -> "~");
        t = sub("home", Pattern.compile("/home/[^/\\s\"':]+"), t, m -> "~");
        if (user != null && user.length() >= 3) t = sub("user", Pattern.compile("(?<![\\w.-])" + Pattern.quote(user) + "(?![\\w-])"), t, m -> "<user>");
        if (host != null && host.length() >= 3) t = sub("host", Pattern.compile("(?i)(?<![\\w.-])" + Pattern.quote(host) + "(?![\\w-])"), t, m -> "<host>");
        t = sub("secret", SECRET, t, m -> (m.group(1) != null ? m.group(1) + m.group(2) : m.group(3) + "=") + "<secret>");
        t = sub("email", EMAIL, t, m -> id("email", m.group()));
        t = sub("mac", MAC, t, m -> id("mac", m.group()));
        t = sub("ip", IPV4, t, m -> m.group().startsWith("127.") || m.group().equals("0.0.0.0") || !m.group().matches("((25[0-5]|2[0-4]\\d|1?\\d?\\d)(\\.|$)){4}") ? m.group() : id("ip", m.group()));
        return sub("ip", IPV6, t, m -> id("ip", m.group()));
    }
    private String id(String rule, String v) { Integer n = ids.get(rule + " " + v); if (n == null) ids.put(rule + " " + v, n = (int) ids.keySet().stream().filter(y -> y.startsWith(rule + " ")).count() + 1); return "<" + rule + "-" + n + ">"; }
    private String sub(String rule, Pattern p, String t, java.util.function.Function<Matcher, String> f) {
        Matcher m = p.matcher(t);
        StringBuffer b = new StringBuffer();
        int n = 0;
        while (m.find()) { String r = f.apply(m); if (!r.equals(m.group())) n++; m.appendReplacement(b, Matcher.quoteReplacement(r)); }
        m.appendTail(b);
        if (n > 0) removed.merge(rule, n, Integer::sum);
        return b.toString();
    }
}
