package io.github.jimbambuli.ahl.st;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.usage.StorageStatsManager;
import android.app.usage.UsageStatsManager;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Process;
import android.os.storage.StorageManager;
import android.view.MotionEvent;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.io.File;
import java.io.FileOutputStream;

/** An ordinary app for startertest.sh; results as "ST ..." lines. Extra "cmd": what it does. */
public class Main extends Activity {
    static void log(String s) { System.err.println("ST " + s); }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        File m = new File(getFilesDir(), "marker");
        log("create sdk " + Build.VERSION.SDK_INT + " release " + Build.VERSION.RELEASE + " marker " + m.exists() + " uid " + Process.myUid()
                + " camera " + (checkSelfPermission("android.permission.CAMERA") == 0) + " config " + getResources().getConfiguration().screenWidthDp + "x"
                + getResources().getConfiguration().screenHeightDp);
        try (FileOutputStream o = new FileOutputStream(m)) { o.write(new byte[100000]); } catch (java.io.IOException e) { log("marker: " + e); }
        TextView v = new TextView(this) {
            @Override public boolean onTouchEvent(MotionEvent e) { log("touch " + ev(e)); return true; }
            @Override public boolean onGenericMotionEvent(MotionEvent e) { log("generic " + ev(e)); return true; }
        };
        v.setText("Area");
        v.setMinHeight(300);
        LinearLayout l = new LinearLayout(this);
        l.addView(v, new LinearLayout.LayoutParams(-1, -1));
        setContentView(l);
        run(getIntent());
    }
    static String ev(MotionEvent e) { return MotionEvent.actionToString(e.getActionMasked()) + " tool " + e.getToolType(0) + " source 0x" + Integer.toHexString(e.getSource()); }
    @Override protected void onNewIntent(Intent i) { super.onNewIntent(i); log("newIntent"); run(i); }

    /** ShortcutManager.requestPinShortcut of a shortcut that opens this activity (ahlst://pinned); the launcher's
     *  acceptance comes back as the result intent (extra "pinned") */
    void pin() {
        android.content.pm.ShortcutManager sm = getSystemService(android.content.pm.ShortcutManager.class);
        android.content.pm.ShortcutInfo si = new android.content.pm.ShortcutInfo.Builder(this, "pinned").setShortLabel("Pinned one")
                .setIntent(new Intent(Intent.ACTION_VIEW, Uri.parse("ahlst://pinned"), this, Main.class)).build();
        android.app.PendingIntent result = android.app.PendingIntent.getActivity(this, 1, new Intent(this, Main.class).putExtra("cmd", "pinresult"),
                android.app.PendingIntent.FLAG_IMMUTABLE);
        log("pin supported " + sm.isRequestPinShortcutSupported() + " requested " + sm.requestPinShortcut(si, result.getIntentSender()));
    }

    void run(Intent i) {
        log("intent " + i.getAction() + " data " + i.getData() + " cmd " + i.getStringExtra("cmd"));
        // a file given by the desktop: content:// with read access (its path is not readable: scoped storage)
        android.net.Uri f = Intent.ACTION_SEND.equals(i.getAction()) ? i.getParcelableExtra(Intent.EXTRA_STREAM, android.net.Uri.class) : i.getType() != null ? i.getData() : null;
        if (f != null) new Thread(() -> {
            try (java.io.InputStream in = getContentResolver().openInputStream(f)) { log("file " + i.getAction() + " " + i.getType() + " " + f + " read " + new String(in.readAllBytes(), java.nio.charset.StandardCharsets.ISO_8859_1).trim()); }
            catch (Exception e) { log("file " + f + " " + e); }
            // the limits: read access only, and no other document of that provider
            try (java.io.OutputStream o = getContentResolver().openOutputStream(f)) { log("file write allowed"); }
            catch (Exception e) { log("file write " + (e instanceof SecurityException ? "denied" : e.toString())); }
            android.net.Uri other = android.provider.DocumentsContract.buildDocumentUri(f.getAuthority(), "f:99");
            try (java.io.InputStream in = getContentResolver().openInputStream(other)) { log("file other allowed"); }
            catch (Exception e) { log("file other " + (e instanceof SecurityException ? "denied" : e.toString())); }
        }).start();
        String c = i.getStringExtra("cmd");
        if (c == null) return;
        View v = getWindow().getDecorView();
        switch (c) {
            case "crash": v.postDelayed(() -> { throw new IllegalStateException("on purpose"); }, 500); break;
            case "exit": v.postDelayed(() -> System.exit(3), 500); break;
            case "kill": v.postDelayed(() -> Process.killProcess(Process.myPid()), 500); break;
            case "clear": log("clear " + getSystemService(ActivityManager.class).clearApplicationUserData()); break;
            case "denied": denied(); break;
            // a pid the app names is one of its own pid namespace: the system's number there is no pass (ActivityManagerService: its own pid is granted everything);
            // asked directly and through a service that asks for the app with its own identity (MediaSessionService.isTrusted: MEDIA_CONTENT_CONTROL of that pid)
            case "perm": { int pid = i.getIntExtra("pid", 0); log("perm pid " + pid + " camera " + (checkPermission("android.permission.CAMERA", pid, Process.myUid()) == 0)
                    + " uri " + (checkUriPermission(android.provider.DocumentsContract.buildDocumentUri("io.github.jimbambuli.apkstarter.desktop.documents", "f:99"), pid, Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION) == 0)
                    + " trusted " + getSystemService(android.media.session.MediaSessionManager.class).isTrustedForMediaControl(
                            new android.media.session.MediaSessionManager.RemoteUserInfo(getPackageName(), pid, Process.myUid()))); break; }
            case "install": install(i); break;
            case "write": write(i.getStringExtra("paths").split(":")); break;
            case "web": startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("https://example.org/web"))); break;
            case "pin": pin(); break;
            case "pinresult": log("pin result " + getSystemService(android.content.pm.ShortcutManager.class).getPinnedShortcuts().size()); break;
            // as an app store: may it ask to install apps (PackageManager.canRequestPackageInstalls); the system's page to allow it
            case "unknown": log("unknown " + getPackageManager().canRequestPackageInstalls()); break;
            case "sources": startActivityForResult(new Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + getPackageName())), 1); break;
            default: break;
        }
    }
    @Override protected void onActivityResult(int request, int result, Intent data) { log("result " + request + " " + result + " unknown " + getPackageManager().canRequestPackageInstalls()); }
    /** What only the system writes, under every path this process might have it. */
    void write(String[] paths) {
        for (String p : paths) {
            File f = new File(p);
            String r;
            try (java.io.RandomAccessFile a = new java.io.RandomAccessFile(f, "rw")) { a.seek(a.length()); a.write(0); r = "WRITTEN"; }
            catch (java.io.IOException e) { r = "no"; }
            File d = f.getParentFile();
            log("write " + p + " " + r + (new File(d, "new").mkdir() ? " MADE" : " no") + (f.delete() ? " DELETED" : " no") + (f.setLastModified(1) ? " TOUCHED" : " no"));
        }
        log("write done");
    }
    /** As an app store without INSTALL_PACKAGES. */
    void install(Intent cmd) {
        android.content.BroadcastReceiver r = new android.content.BroadcastReceiver() {
            @Override public void onReceive(android.content.Context c, Intent i) {
                int st = i.getIntExtra(android.content.pm.PackageInstaller.EXTRA_STATUS, -99);
                log("session " + st + " " + i.getStringExtra(android.content.pm.PackageInstaller.EXTRA_PACKAGE_NAME));
                if (st == android.content.pm.PackageInstaller.STATUS_PENDING_USER_ACTION)
                    startActivity(i.getParcelableExtra(Intent.EXTRA_INTENT, Intent.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                else unregisterReceiver(this);
            }
        };
        registerReceiver(r, new android.content.IntentFilter("io.github.jimbambuli.ahl.st.SESSION"), RECEIVER_EXPORTED);
        try {
            android.content.pm.PackageInstaller pi = getPackageManager().getPackageInstaller();
            android.content.pm.PackageInstaller.SessionParams p = new android.content.pm.PackageInstaller.SessionParams(android.content.pm.PackageInstaller.SessionParams.MODE_FULL_INSTALL);
            // an app that gives itself the bypass of the low target SDK block (PackageManager.INSTALL_BYPASS_LOW_TARGET_SDK_BLOCK)
            if (cmd.getBooleanExtra("bypass", false)) { java.lang.reflect.Field f = p.getClass().getField("installFlags"); f.setInt(p, f.getInt(p) | 0x01000000); }
            // an update of an app it installed, without asking the user (Android 12+)
            if (cmd.getBooleanExtra("silent", false)) p.setRequireUserAction(android.content.pm.PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED);
            int id = pi.createSession(p);
            try (android.content.pm.PackageInstaller.Session s = pi.openSession(id)) {
                String apk = cmd.getStringExtra("apk");
                try (java.io.InputStream in = new java.io.FileInputStream(new java.io.File(getFilesDir(), apk != null ? apk : "mod.apk")); java.io.OutputStream o = s.openWrite("base", 0, -1)) { in.transferTo(o); s.fsync(o); }
                s.commit(android.app.PendingIntent.getBroadcast(this, id, new Intent("io.github.jimbambuli.ahl.st.SESSION").setPackage(getPackageName()),
                        android.app.PendingIntent.FLAG_MUTABLE).getIntentSender());
            }
        } catch (Exception e) { log("install " + e); }
    }
    void denied() {
        String other = "io.github.jimbambuli.apkstarter";
        try { getContentResolver().call(Uri.parse("content://io.github.jimbambuli.apkstarter.config"), "get", getPackageName(), null); log("config allowed"); }
        catch (SecurityException e) { log("config denied"); }
        log("usage " + getSystemService(UsageStatsManager.class).queryAndAggregateUsageStats(0, System.currentTimeMillis()).size());
        StorageStatsManager s = getSystemService(StorageStatsManager.class);
        try { s.queryStatsForPackage(StorageManager.UUID_DEFAULT, other, Process.myUserHandle()); log("storage allowed"); }
        catch (SecurityException e) { log("storage denied"); } catch (Exception e) { log("storage " + e); }
        try { log("own storage " + s.queryStatsForPackage(StorageManager.UUID_DEFAULT, getPackageName(), Process.myUserHandle()).getDataBytes()); } catch (Exception e) { log("own storage " + e); }
        try {
            ActivityManager.class.getMethod("clearApplicationUserData", String.class, Class.forName("android.content.pm.IPackageDataObserver"))
                    .invoke(getSystemService(ActivityManager.class), other, null);
            log("clear allowed");
        } catch (java.lang.reflect.InvocationTargetException e) { log("clear " + (e.getCause() instanceof SecurityException ? "denied" : e.getCause().toString())); }
        catch (ReflectiveOperationException e) { log("clear " + e); }
    }
}
