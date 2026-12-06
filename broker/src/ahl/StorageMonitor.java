package ahl;

import android.content.Intent;
import android.os.Binder;
import android.os.Environment;
import android.os.storage.StorageManager;

/**
 * DeviceStorageMonitorService ("devicestoragemonitor") for the data directory: checked every minute while it runs
 * (from the first receiver of its broadcasts); entering the low level (StorageManager.getStorageLowBytes: 5 % at most
 * 500 MiB, Settings.Global sys_storage_threshold_*) sends the sticky ACTION_DEVICE_STORAGE_LOW, leaving it removes that
 * and sends ACTION_DEVICE_STORAGE_OK, as updateBroadcasts. Its shell commands force-low, force-not-low and reset [-f]
 * as DeviceStorageMonitorService.Shell. Not here: freeing cache space and the low storage notification.
 */
final class StorageMonitor extends Binder implements Broker.Receives {
    static final String[] ACTIONS = {Intent.ACTION_DEVICE_STORAGE_LOW, Intent.ACTION_DEVICE_STORAGE_OK};
    private static final int UNKNOWN = -1, NORMAL = 0, LOW = 1;
    private static final long INTERVAL_MS = 60 * 1000;   // DEFAULT_CHECK_INTERVAL
    private int level = UNKNOWN, forced = UNKNOWN, sequence = 1;
    private boolean started;

    public void receiver(String action, int uid) {
        synchronized (this) { if (started) return; started = true; }
        Scheduling.TIMER.scheduleWithFixedDelay(this::check, 0, INTERVAL_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
    }

    private void check() {
        long id = Binder.clearCallingIdentity();
        try {
            java.io.File data = Environment.getDataDirectory();
            StorageManager sm = Broker.context.getSystemService(StorageManager.class);
            int now;
            synchronized (this) { now = forced != UNKNOWN ? forced : data.getUsableSpace() < sm.getStorageLowBytes(data) ? LOW : NORMAL; }
            update(now);
        } catch (RuntimeException e) { D.log("broker: storage monitor: " + e); }
        finally { Binder.restoreCallingIdentity(id); }
    }

    private void update(int now) {
        int old;
        synchronized (this) { old = level; level = now; }
        int f = Intent.FLAG_RECEIVER_REGISTERED_ONLY_BEFORE_BOOT | Intent.FLAG_RECEIVER_INCLUDE_BACKGROUND | Intent.FLAG_RECEIVER_VISIBLE_TO_INSTANT_APPS;
        Intent low = new Intent(Intent.ACTION_DEVICE_STORAGE_LOW).addFlags(f).putExtra("seq", sequence);
        if (old < LOW && now >= LOW) {
            D.log("broker: storage low");
            BroadcastQueue.system(low, true, Integer.MAX_VALUE);
        } else if (old >= LOW && now < LOW) {
            D.log("broker: storage ok");
            BroadcastQueue.unsticky(Intent.ACTION_DEVICE_STORAGE_LOW);
            BroadcastQueue.system(new Intent(Intent.ACTION_DEVICE_STORAGE_OK).addFlags(f).putExtra("seq", sequence), false, Integer.MAX_VALUE);
        }
    }

    /** DeviceStorageMonitorService.Shell: force-low|force-not-low|reset [-f] (-f: check now and print the sequence). */
    @Override public void onShellCommand(java.io.FileDescriptor in, java.io.FileDescriptor out, java.io.FileDescriptor err, String[] a,
            android.os.ShellCallback cb, android.os.ResultReceiver rr) {
        ShellCmd.shellOnly();
        java.io.PrintWriter pw = new java.io.PrintWriter(new java.io.FileOutputStream(out), true);
        int rc = 0;
        String cmd = a.length > 0 ? a[0] : "";
        boolean force = a.length > 1 && a[1].equals("-f");
        synchronized (this) {
            switch (cmd) {
                case "force-low": forced = LOW; break;
                case "force-not-low": forced = NORMAL; break;
                case "reset": forced = UNKNOWN; break;
                default: new java.io.PrintWriter(new java.io.FileOutputStream(err), true).println("Unknown command: " + cmd); rc = -1;
            }
            if (rc == 0) sequence++;
        }
        if (rc == 0) {
            receiver(null, 0);
            if (force) { Scheduling.TIMER.execute(this::check); pw.println(sequence); }
        }
        if (rr != null) rr.send(rc, null);
    }
}
