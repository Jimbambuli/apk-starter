package probe;

import android.os.Parcel;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Alarms and jobs over the end of a broker within one boot of the machine (stop, the desktop session's end, a new version):
 * the next broker takes them over, the apps notice nothing. After a boot they are gone, as on Android, except persisted
 * jobs (JobStore); apps set the rest at BOOT_COMPLETED. The others are parcels as they are: another framework.jar counts as a boot.
 */
final class Schedule {
    private static final Path FILE = Paths.get("/data/system/schedule"), TMP = Paths.get("/data/system/schedule.tmp");
    private static boolean pending;   // this class
    interface Writer { void write(Parcel p); }

    static void marshal(List<byte[]> out, String what, Writer w) {
        Parcel p = Parcel.obtain();
        try { w.write(p); out.add(p.marshall()); }
        catch (RuntimeException e) { D.log("broker: " + what + " ends with the broker: " + e); }   // binders in its extras
        finally { p.recycle(); }
    }
    private static Scheduling.Alarms alarms() { return (Scheduling.Alarms) Broker.SERVICES.get("alarm"); }
    private static Jobs jobs() { return (Jobs) Broker.SERVICES.get("jobscheduler"); }
    private static String boot() throws IOException { return Files.readAllLines(Paths.get("/proc/sys/kernel/random/boot_id")).get(0); }
    private static long framework() { return new File("/system/framework/framework.jar").length(); }

    /** An alarm or a job was set or is over. */
    static void changed() {
        Autostart.changed();
        synchronized (Schedule.class) { if (pending) return; pending = true; }
        Scheduling.TIMER.schedule(Schedule::save, 1, TimeUnit.SECONDS);
    }

    static void save() { synchronized (FILE) { saveLocked(); } }
    private static void saveLocked() {
        synchronized (Schedule.class) { pending = false; }
        List<byte[]> a = new ArrayList<>(), j = new ArrayList<>();
        alarms().save(a); jobs().save(j);
        Parcel p = Parcel.obtain();
        try {
            p.writeString(boot()); p.writeLong(framework());
            for (List<byte[]> l : List.of(a, j)) { p.writeInt(l.size()); for (byte[] b : l) p.writeByteArray(b); }
            byte[] b = p.marshall();
            if (a.isEmpty() && j.isEmpty()) { Files.deleteIfExists(FILE); return; }
            Files.createDirectories(FILE.getParent());
            Files.write(TMP, b);
            Files.move(TMP, FILE, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) { D.log("broker: schedule: " + e); }
        finally { p.recycle(); }
    }

    /** True: the machine was booted since, apps have to be told (BOOT_COMPLETED). */
    static boolean restore() {
        if (!Files.exists(FILE)) return false;
        Parcel p = Parcel.obtain();
        try {
            byte[] b = Files.readAllBytes(FILE);
            p.unmarshall(b, 0, b.length); p.setDataPosition(0);
            boolean same = boot().equals(p.readString());
            if (p.readLong() != framework()) {   // on Android a boot comes with it
                D.log("broker: schedule of another framework: as after a boot");
                BroadcastQueue.bootAgain();
                same = false;
            }
            boolean all = same;
            for (int n = p.readInt(); n > 0; n--) { byte[] e = p.createByteArray(); if (all) each(e, x -> alarms().restore(x)); }
            for (int n = p.readInt(); n > 0; n--) each(p.createByteArray(), x -> jobs().restore(x, all));
            changed();
            return !same;
        } catch (IOException | RuntimeException e) { D.log("broker: schedule: " + android.util.Log.getStackTraceString(e)); return false; }
        finally { p.recycle(); }
    }
    private static void each(byte[] b, Writer r) {
        Parcel p = Parcel.obtain();
        try { p.unmarshall(b, 0, b.length); p.setDataPosition(0); r.write(p); }
        catch (RuntimeException e) { D.log("broker: schedule: " + e); }
        finally { p.recycle(); }
    }
}
