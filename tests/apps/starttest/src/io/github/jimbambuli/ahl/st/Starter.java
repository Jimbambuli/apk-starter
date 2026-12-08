package io.github.jimbambuli.ahl.st;

import android.app.Activity;
import android.app.PendingIntent;
import android.app.usage.StorageStatsManager;
import android.app.usage.UsageStats;
import android.app.usage.UsageStatsManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.Uri;
import android.os.Bundle;
import android.os.Process;
import android.os.storage.StorageManager;
import android.widget.TextView;

/** In the starter app's place (startertest.sh): what only it may. Extra "cmd". */
public class Starter extends Activity {
    static void log(String s) { System.err.println("ST " + s); }
    static final String APP = "io.github.jimbambuli.ahl.st";
    static PendingIntent logs;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        TextView v = new TextView(this);
        v.setText("Starter stand-in");
        setContentView(v);
        registerReceiver(new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent i) {
                logs = i.getParcelableExtra("open_logs", PendingIntent.class);
                log("ended " + i.getStringExtra("package") + " code " + i.getIntExtra("exit_code", -1) + " signal " + i.getIntExtra("signal", -1) + " logs " + (logs != null));
            }
        }, new IntentFilter("io.github.jimbambuli.apkstarter.APP_ENDED"), RECEIVER_NOT_EXPORTED);
        log("starter up");
        run(getIntent());
    }
    @Override protected void onNewIntent(Intent i) { super.onNewIntent(i); run(i); }

    void run(Intent i) {
        if (i.getStringExtra("setup") != null) log("setup " + i.getStringExtra("setup"));
        if (i.hasCategory(Intent.CATEGORY_HOME)) log("home");   // as the home screen (HOME role)
        // an APK the desktop opens with the starter (double click): content:// with read access, as the starter app gets it
        if (Intent.ACTION_VIEW.equals(i.getAction()) && i.getData() != null) new Thread(() -> {
            try (java.io.InputStream in = getContentResolver().openInputStream(i.getData())) { log("view " + i.getType() + " " + i.getData().getScheme() + " bytes " + in.readAllBytes().length); }
            catch (Exception e) { log("view " + e); }
        }).start();
        String c = i.getStringExtra("cmd");
        if (c == null) return;
        try {
            switch (c) {
                case "usage": {
                    UsageStats u = getSystemService(UsageStatsManager.class).queryAndAggregateUsageStats(0, System.currentTimeMillis()).get(APP);
                    log("usage " + (u == null ? null : "last " + (System.currentTimeMillis() - u.getLastTimeUsed() < 600000) + " foreground " + (u.getTotalTimeInForeground() > 0)));
                    log("storage " + getSystemService(StorageStatsManager.class).queryStatsForPackage(StorageManager.UUID_DEFAULT, APP, Process.myUserHandle()).getDataBytes());
                    break;
                }
                case "config": {
                    Bundle b = new Bundle();
                    for (String kv : i.getStringExtra("kv").split(",")) { String[] f = kv.split("=", 2); b.putString(f[0], f[1].equals("-") ? null : f[1]); }
                    call("put", b);
                    Bundle r = call("get", null);
                    log("config sdk " + r.getString("sdk") + " mouse " + r.getString("mouse") + " debug " + r.getString("debug") + " entry " + r.get("menu_entry"));
                    break;
                }
                case "menu": {
                    Bundle b = new Bundle();
                    b.putBoolean("on", i.getStringExtra("on").equals("1"));
                    log("menu " + call("menu", b).get("menu_entry"));
                    break;
                }
                case "logs": logs.send(); log("logs sent"); break;
                case "socket": {   // a program of this process at the broker socket of uid (the shared sandbox of the system's packages): does it get a service manager?
                    ProcessBuilder pb = new ProcessBuilder("/system/bin/keystore_cli_v2", "list").redirectErrorStream(true);
                    String uid = i.getStringExtra("uid");
                    if (uid != null) pb.environment().put("AHL_OWN_UID", uid);
                    java.lang.Process p = pb.start();
                    // a refused program waits for its service manager without end (libbinder tries again): ended here
                    boolean ended = p.waitFor(5, java.util.concurrent.TimeUnit.SECONDS);
                    String out = ended ? new String(p.getInputStream().readAllBytes()) : "";
                    if (!ended) p.destroyForcibly();
                    log("socket uid " + (uid == null ? "own" : uid) + " exit " + (ended ? String.valueOf(p.waitFor()) : "none") + " " + out.replace('\n', ' ').trim());
                    break;
                }
                default: break;
            }
        } catch (Exception e) { log(c + " " + e); }
    }
    Bundle call(String m, Bundle b) { return getContentResolver().call(Uri.parse("content://io.github.jimbambuli.apkstarter.config"), m, APP, b); }
}
