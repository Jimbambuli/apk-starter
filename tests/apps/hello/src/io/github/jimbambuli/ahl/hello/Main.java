package io.github.jimbambuli.ahl.hello;

import android.app.Activity;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.Process;
import android.text.Editable;
import android.text.TextWatcher;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Test app for the broker smoke test: logs its lifecycle and the broker's permission answers; a small window
 *  (label, text field, button) for the windowed test (tests/smoke/gui.sh), on a background of its own colour (#2a7f62) whose
 *  pixels a screenshot finds, and its input as the activity receives it (tests/smoke/window.sh). */
public class Main extends Activity {
    static void log(String s) { System.err.println("HELLO " + s); }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        log("onCreate " + getPackageName() + " uid " + Process.myUid() + " pid " + Process.myPid() + " app " + getApplication());
        try { System.loadLibrary("hellojni"); log("native " + Native.abi() + " add " + Native.add(40, 2) + " dir " + getApplicationInfo().nativeLibraryDir); }
        catch (Throwable t) { log("native failed " + t); }
        if (getIntent().getBooleanExtra("io.github.jimbambuli.ahl.headless", false)) return;   // broker smoke test without a desktop
        setTitle("Hello AHL");
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setBackgroundColor(0xff2a7f62);
        final TextView label = new TextView(this);
        label.setText("Hello from the broker");
        label.setTextSize(24);
        EditText edit = new EditText(this);
        edit.setHint("Type here");
        edit.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            public void onTextChanged(CharSequence s, int a, int b, int c) {}
            public void afterTextChanged(Editable e) { log("text \"" + e + "\""); }
        });
        Button button = new Button(this);
        button.setText("Press me");
        final int[] n = {0};
        button.setOnClickListener(v -> { n[0]++; label.setText("Pressed " + n[0]); log("click " + n[0]); });
        Button note = new Button(this);
        note.setText("Notify");
        note.setOnClickListener(v -> notifyDesktop());
        Button gl = new Button(this);
        gl.setText("GL");
        gl.setOnClickListener(v -> startActivity(new android.content.Intent(this, Gl.class)));
        Button vk = new Button(this);
        vk.setText("Vulkan");
        vk.setOnClickListener(v -> startActivity(new android.content.Intent(this, Vk.class)));
        l.addView(label); l.addView(edit); l.addView(button); l.addView(note); l.addView(gl); l.addView(vk);
        setContentView(l);
        // a start without the user's input (window.sh): asked by the shell's broadcast, a task of its own (not the active one)
        registerReceiver(new android.content.BroadcastReceiver() {
            @Override public void onReceive(android.content.Context c, android.content.Intent in) {
                log("start of Hidden in a task of its own");
                startActivity(new android.content.Intent(c, Hidden.class).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK
                        | android.content.Intent.FLAG_ACTIVITY_MULTIPLE_TASK));
            }
        }, new android.content.IntentFilter("io.github.jimbambuli.ahl.hello.START_HIDDEN"), RECEIVER_EXPORTED);
        // a crash of the app with its window shown (window.sh): the system's crash dialog (AppErrorDialog), a window of no task
        registerReceiver(new android.content.BroadcastReceiver() {
            @Override public void onReceive(android.content.Context c, android.content.Intent in) {
                log("crash asked task " + getTaskId());
                throw new IllegalStateException("HELLO crash asked by the test");
            }
        }, new android.content.IntentFilter("io.github.jimbambuli.ahl.hello.CRASH"), RECEIVER_EXPORTED);
        // the window's bounds on the display whenever its size changes (a desktop's resize: no relaunch below the app's size buckets)
        getWindow().getDecorView().addOnLayoutChangeListener((v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
            if (right - left != oldRight - oldLeft || bottom - top != oldBottom - oldTop)
                log("window " + getWindowManager().getCurrentWindowMetrics().getBounds().toShortString() + " task " + getTaskId());
        });
    }

    /** A notification whose click opens Hidden (PendingIntent of this app). */
    void notifyDesktop() {
        android.app.NotificationManager nm = getSystemService(android.app.NotificationManager.class);
        nm.createNotificationChannel(new android.app.NotificationChannel("hello", "Hello", android.app.NotificationManager.IMPORTANCE_DEFAULT));
        android.app.PendingIntent pi = android.app.PendingIntent.getActivity(this, 0, new android.content.Intent(this, Hidden.class),
                android.app.PendingIntent.FLAG_IMMUTABLE);
        nm.notify(1, new android.app.Notification.Builder(this, "hello").setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle("Hello note").setContentText("Click to open").setContentIntent(pi).setAutoCancel(true).build());
        log("notified");
    }

    /** Broadcasts, services and PendingIntents across apps (io.github.jimbambuli.ahl.prov) and within the app (headless smoke). */
    void probeComponents() {
        final String own = "io.github.jimbambuli.ahl.hello.PING";
        android.content.Context app = getApplicationContext();   // outlives the activity (headless: finished in onResume)
        app.registerReceiver(new android.content.BroadcastReceiver() {
            @Override public void onReceive(android.content.Context c, android.content.Intent in) {
                log("broadcast registered got " + in.getAction() + " x=" + in.getStringExtra("x"));
            }
        }, new android.content.IntentFilter(own), RECEIVER_NOT_EXPORTED);
        sendBroadcast(new android.content.Intent(own).setPackage(getPackageName()).putExtra("x", "direct"));
        try {
            android.app.PendingIntent.getBroadcast(this, 1, new android.content.Intent(own).setPackage(getPackageName()).putExtra("x", "pending"),
                    android.app.PendingIntent.FLAG_IMMUTABLE).send();
        } catch (Exception e) { log("pendingintent: " + e); }
        android.content.ComponentName rcv = new android.content.ComponentName("io.github.jimbambuli.ahl.prov", "io.github.jimbambuli.ahl.hello.Rcv");
        app.sendOrderedBroadcast(new android.content.Intent("io.github.jimbambuli.ahl.ORDERED").setComponent(rcv), null, new android.content.BroadcastReceiver() {
            @Override public void onReceive(android.content.Context c, android.content.Intent in) { log("ordered result " + getResultData()); }
        }, null, 0, null, null);
        android.content.Intent svc = new android.content.Intent("io.github.jimbambuli.ahl.BIND").setComponent(new android.content.ComponentName("io.github.jimbambuli.ahl.prov", "io.github.jimbambuli.ahl.hello.Svc"));
        startService(new android.content.Intent("io.github.jimbambuli.ahl.START").setComponent(svc.getComponent()));
        boolean ok = app.bindService(svc, new android.content.ServiceConnection() {
            @Override public void onServiceConnected(android.content.ComponentName n, android.os.IBinder b) {
                android.os.Parcel d = android.os.Parcel.obtain(b), r = android.os.Parcel.obtain();
                try { b.transact(android.os.IBinder.FIRST_CALL_TRANSACTION, d, r, 0); log("service connected " + n.getShortClassName() + " answers " + r.readString()); }
                catch (android.os.RemoteException e) { log("service call: " + e); }
                finally { d.recycle(); r.recycle(); }
                app.unbindService(this);
            }
            @Override public void onServiceDisconnected(android.content.ComponentName n) { log("service disconnected"); }
        }, BIND_AUTO_CREATE);
        log("bindService " + ok);
    }

    interface Probe { Object get() throws Exception; }
    void probe(String what, Probe p) {
        String r;
        try { Object o = p.get(); r = String.valueOf(o instanceof int[] ? java.util.Arrays.toString((int[]) o) : o); }
        catch (Throwable e) { r = e.getClass().getSimpleName(); }
        log("service " + what + " = " + r);
    }
    /** Typical first calls of apps on system services (services without hardware must not make them fail). */
    void probeServices() {
        probe("uimode.getCurrentModeType", () -> ((android.app.UiModeManager) getSystemService(UI_MODE_SERVICE)).getCurrentModeType());
        probe("uimode.getNightMode", () -> ((android.app.UiModeManager) getSystemService(UI_MODE_SERVICE)).getNightMode());
        probe("vibrator.hasVibrator", () -> ((android.os.Vibrator) getSystemService(VIBRATOR_SERVICE)).hasVibrator());
        probe("vibrator.vibrate", () -> { ((android.os.Vibrator) getSystemService(VIBRATOR_SERVICE)).vibrate(android.os.VibrationEffect.createOneShot(20, 255)); return "ok"; });
        probe("vibrator_manager.getVibratorIds", () -> ((android.os.VibratorManager) getSystemService(VIBRATOR_MANAGER_SERVICE)).getVibratorIds());
        probe("connectivity.getActiveNetwork", () -> ((android.net.ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE)).getActiveNetwork());
        probe("connectivity.getActiveNetworkInfo", () -> ((android.net.ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE)).getActiveNetworkInfo());
        probe("connectivity.registerDefaultNetworkCallback", () -> { ((android.net.ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE))
                .registerDefaultNetworkCallback(new android.net.ConnectivityManager.NetworkCallback()); return "ok"; });
        probe("connectivity.isActiveNetworkMetered", () -> ((android.net.ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE)).isActiveNetworkMetered());
        probe("accessibility.isEnabled", () -> ((android.view.accessibility.AccessibilityManager) getSystemService(ACCESSIBILITY_SERVICE)).isEnabled());
        probe("accessibility.isTouchExplorationEnabled", () -> ((android.view.accessibility.AccessibilityManager) getSystemService(ACCESSIBILITY_SERVICE)).isTouchExplorationEnabled());
        probe("autofill.isEnabled", () -> ((android.view.autofill.AutofillManager) getSystemService(android.view.autofill.AutofillManager.class)).isEnabled());
        probe("textservices", () -> getSystemService(TEXT_SERVICES_MANAGER_SERVICE));
        probe("content_capture", () -> getSystemService(android.view.contentcapture.ContentCaptureManager.class));
        probe("netstats", () -> getSystemService(NETWORK_STATS_SERVICE));
    }

    /** SHA-256 of the package's certificate as apps see it: GET_SIGNATURES and GET_SIGNING_CERTIFICATES. */
    String signer(String pkg) {
        try {
            PackageManager pm = getPackageManager();
            android.content.pm.Signature[] a = pm.getPackageInfo(pkg, PackageManager.GET_SIGNATURES).signatures;
            android.content.pm.Signature[] b = pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES).signingInfo.getApkContentsSigners();
            return "signatures " + sha256(a) + " signingInfo " + sha256(b);
        } catch (PackageManager.NameNotFoundException e) { return "not installed"; }
    }
    static String sha256(android.content.pm.Signature[] s) {
        if (s == null || s.length == 0) return "none";
        try {
            StringBuilder h = new StringBuilder();
            for (byte x : java.security.MessageDigest.getInstance("SHA-256").digest(s[0].toByteArray())) h.append(String.format("%02x", x));
            return h.substring(0, 16) + (s.length > 1 ? "+" + (s.length - 1) : "");
        } catch (java.security.NoSuchAlgorithmException e) { throw new RuntimeException(e); }
    }

    @Override protected void onStart() { super.onStart(); log("onStart"); }

    @Override protected void onDestroy() { super.onDestroy(); log("onDestroy task " + getTaskId()); }

    @Override public boolean dispatchTouchEvent(android.view.MotionEvent e) {
        if (e.getActionMasked() != android.view.MotionEvent.ACTION_MOVE)
            log("touch " + android.view.MotionEvent.actionToString(e.getActionMasked()) + " at " + (int) e.getX() + "," + (int) e.getY() + " task " + getTaskId());
        return super.dispatchTouchEvent(e);
    }

    @Override public boolean dispatchGenericMotionEvent(android.view.MotionEvent e) {   // the desktop's wheel (window.sh)
        if (e.getActionMasked() == android.view.MotionEvent.ACTION_SCROLL)
            log("scroll v " + e.getAxisValue(android.view.MotionEvent.AXIS_VSCROLL) + " h " + e.getAxisValue(android.view.MotionEvent.AXIS_HSCROLL)
                    + " at " + (int) e.getX() + "," + (int) e.getY() + " task " + getTaskId());
        return super.dispatchGenericMotionEvent(e);
    }

    @Override public boolean dispatchKeyEvent(android.view.KeyEvent e) {
        log("key " + (e.getAction() == android.view.KeyEvent.ACTION_DOWN ? "down " : "up ") + android.view.KeyEvent.keyCodeToString(e.getKeyCode()) + " task " + getTaskId());
        // the user's key L starts another app (window.sh: a start by the app of the active window, from the user's input)
        if (e.getAction() == android.view.KeyEvent.ACTION_UP && e.getKeyCode() == android.view.KeyEvent.KEYCODE_L) {
            log("start of io.github.jimbambuli.ahl.st");
            startActivity(new android.content.Intent(android.content.Intent.ACTION_MAIN)
                    .setClassName("io.github.jimbambuli.ahl.st", "io.github.jimbambuli.ahl.st.Main")
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK));
        }
        // G: a dialog, P: a popup window, each of a colour of its own; the same key again takes it away (window.sh: windows of
        // the task other than the activity's are in the task's window on the desktop)
        if (e.getAction() == android.view.KeyEvent.ACTION_UP && e.getKeyCode() == android.view.KeyEvent.KEYCODE_G) dialog();
        if (e.getAction() == android.view.KeyEvent.ACTION_UP && e.getKeyCode() == android.view.KeyEvent.KEYCODE_P) {
            if (popup == null) {
                popup = new android.widget.PopupWindow(coloured(0xfff9a825), 200, 120);
                popup.showAtLocation(getWindow().getDecorView(), android.view.Gravity.TOP | android.view.Gravity.LEFT, 40, 40);
                log("popup shown task " + getTaskId());
            } else {
                popup.dismiss();
                popup = null;
                log("popup dismissed task " + getTaskId());
            }
        }
        return super.dispatchKeyEvent(e);
    }

    private android.widget.PopupWindow popup;

    private android.view.View coloured(int colour) {
        android.view.View v = new android.view.View(this);
        v.setBackgroundColor(colour);
        return v;
    }

    private void dialog() {
        final android.app.Dialog d = new android.app.Dialog(this);
        d.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        d.setContentView(coloured(0xffc2185b), new android.view.ViewGroup.LayoutParams(240, 160));
        d.setOnKeyListener((dialog, code, event) -> {   // the dialog has the keys while it is shown
            if (event.getAction() != android.view.KeyEvent.ACTION_UP || code != android.view.KeyEvent.KEYCODE_G) return false;
            dialog.dismiss();
            log("dialog dismissed task " + getTaskId());
            return true;
        });
        d.show();
        log("dialog shown task " + getTaskId());
    }

    @Override protected void onResume() {
        super.onResume();
        log("density " + getResources().getDisplayMetrics().densityDpi + " task " + getTaskId());
        for (String p : new String[] {"android.permission.CAMERA", "android.permission.RECORD_AUDIO", "android.permission.INTERNET",
                "android.permission.FAKE_PACKAGE_SIGNATURE"})
            log("checkSelfPermission(" + p + ") = " + (checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED ? "GRANTED" : "DENIED"));
        for (String p : new String[] {getPackageName(), "com.google.android.gms", "com.android.vending"}) log("signature " + p + " " + signer(p));
        android.content.ContentResolver cr = getContentResolver();
        String w;
        try { android.provider.Settings.System.putInt(cr, android.provider.Settings.System.SCREEN_OFF_TIMEOUT, 1); w = "allowed"; }
        catch (SecurityException e) { w = "SecurityException"; }
        log("settings screen_off_timeout=" + android.provider.Settings.System.getString(cr, android.provider.Settings.System.SCREEN_OFF_TIMEOUT)
                + " window_animation_scale=" + android.provider.Settings.Global.getString(cr, android.provider.Settings.Global.WINDOW_ANIMATION_SCALE)
                + " android_id=" + (android.provider.Settings.Secure.getString(cr, android.provider.Settings.Secure.ANDROID_ID) != null ? "set" : "null")
                + " (" + android.provider.Settings.Secure.getString(cr, android.provider.Settings.Secure.ANDROID_ID) + ")"
                + " system write " + w);
        // a provider of another app (io.github.jimbambuli.ahl.prov, own process and uid), started by the broker on demand
        android.net.Uri pu = android.net.Uri.parse("content://io.github.jimbambuli.ahl.prov/answer");
        probe("provider getType", () -> cr.getType(pu));
        probe("provider query", () -> { try (android.database.Cursor c = cr.query(pu, null, null, null, null)) {
            return c != null && c.moveToFirst() ? c.getString(0) + "=" + c.getInt(1) + " caller " + c.getInt(2) : "none"; } });
        probe("provider call", () -> { Bundle r = cr.call(android.net.Uri.parse("content://io.github.jimbambuli.ahl.prov"), "ping", "x", null);
            return r != null ? r.getString("reply") : null; });
        log("own pid " + android.os.Process.myPid() + " uid " + android.os.Process.myUid() + " processes visible "
                + new java.io.File("/proc").list((d, n) -> n.matches("[0-9]+")).length);
        // latency: call() on a provider in the broker (settings, one hop) and on the other app's (forwarded, two hops)
        try (android.content.ContentProviderClient sc = cr.acquireContentProviderClient("settings");
             android.content.ContentProviderClient pc = cr.acquireContentProviderClient("io.github.jimbambuli.ahl.prov")) {
            for (int round = 0; round < 2; round++) {   // round 0 warms up
                long t0 = System.nanoTime();
                for (int i = 0; i < 500; i++) sc.call("GET_system", "screen_off_timeout", null);
                long t1 = System.nanoTime();
                for (int i = 0; i < 500; i++) pc.call("ping", "x", null);
                long t2 = System.nanoTime();
                if (round == 1) log("latency call us: broker " + (t1 - t0) / 500000 + "." + (t1 - t0) / 50000 % 10
                        + " forwarded " + (t2 - t1) / 500000 + "." + (t2 - t1) / 50000 % 10);
            }
        } catch (Exception e) { log("latency: " + e); }
        try { cr.query(android.net.Uri.parse("content://io.github.jimbambuli.ahl.prov.private/x"), null, null, null, null); log("provider private: opened (unexpected)"); }
        catch (SecurityException e) { log("provider private: SecurityException"); }
        probeServices();
        probeComponents();
        log("onResume wall " + System.currentTimeMillis());
        // headless: no window (finished before handleResumeActivity would add it); the process keeps running
        if (getIntent().getBooleanExtra("io.github.jimbambuli.ahl.headless", false)) finish();
    }
}
