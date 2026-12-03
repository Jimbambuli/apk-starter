package probe;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;

/** The usage UsageStats (probe.Usage) tells: of each package since its installation, without buckets. Kept in
 *  /data/system/usagestats as "PACKAGE FIRST LAST FOREGROUND_MS LAUNCHES". */
final class UsageLog {
    static final Path FILE = Paths.get("/data/system/usagestats");
    private static Map<String, long[]> all;   // first, last, foreground, launches
    private static boolean saving;

    static synchronized Map<String, long[]> all() {
        if (all != null) return all;
        all = new TreeMap<>();
        try {
            if (Files.exists(FILE)) for (String l : Files.readAllLines(FILE)) {
                String[] f = l.split(" ");
                if (f.length == 5) all.put(f[0], new long[] {Long.parseLong(f[1]), Long.parseLong(f[2]), Long.parseLong(f[3]), Long.parseLong(f[4])});
            }
        } catch (IOException | NumberFormatException e) { D.log("broker: " + FILE + ": " + e); }
        return all;
    }

    /** An activity is resumed or paused (UsageEvents ACTIVITY_RESUMED, ACTIVITY_PAUSED). */
    static synchronized void event(Am.Start s, boolean resumed) {
        Usage.used(s.pkg.name, resumed);   // app usage limits (AppTimeLimitController): in the foreground from resume to pause
        long now = System.currentTimeMillis();
        long[] u = all().computeIfAbsent(s.pkg.name, p -> new long[] {now, now, 0, 0});
        u[1] = now;
        if (resumed) { if (s.resumedBefore) return; s.resumedBefore = true; u[3]++; }
        else if (s.resumedAt > 0) u[2] += android.os.SystemClock.uptimeMillis() - s.resumedAt;
        if (saving) return;
        saving = true;
        Zygote.IDLE.schedule(() -> { synchronized (UsageLog.class) { saving = false; save(); } }, 2, TimeUnit.SECONDS);
    }
    static synchronized void forget(String pkg) { if (all().remove(pkg) != null) save(); }

    private static void save() {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, long[]> e : all.entrySet()) { sb.append(e.getKey()); for (long v : e.getValue()) sb.append(' ').append(v); sb.append('\n'); }
        try { Files.createDirectories(FILE.getParent()); Files.write(FILE, sb.toString().getBytes(StandardCharsets.UTF_8)); }
        catch (IOException e) { D.log("broker: " + FILE + ": " + e); }
    }
}
