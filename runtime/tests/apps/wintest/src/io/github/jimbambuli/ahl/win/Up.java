package io.github.jimbambuli.ahl.win;
import android.app.Activity;
import android.content.Intent;
import android.os.Handler;
/** What an activity asks of its activity client controller (W1, smoke win part "client"), started from Main's block
 *  "client" for a result: its caller, immersive, its initial caller, up navigation, a sub activity it ends itself,
 *  fullscreen of its window and back; then Root goes on in a task of its own (Back of a root, finishAffinity). */
public class Up extends Main {
    static int phase;   // 0 started, 1 sub activity, 2 fullscreen, 3 navigated up, 4.. Root
    @Override void content() { setContentView(column(0xffeeeeee, block(0xff444444, "up", () -> { }))); }
    @Override protected void onResume() {
        super.onResume();
        if (phase != 0) return;
        phase = 1;
        log("client calling activity " + (getCallingActivity() == null ? null : getCallingActivity().getShortClassName()));
        boolean before = isImmersive(); setImmersive(true);
        log("client immersive " + before + " then " + isImmersive());
        log("client initial caller uid " + (getInitialCaller().getUid() == android.os.Process.myUid() ? "own" : getInitialCaller().getUid())
                + " package " + getInitialCaller().getPackage());
        log("client up recreates task " + shouldUpRecreateTask(new Intent(this, Main.class)));
        // what the window manager and the display tell an app of the device: no cross-window blur, no HDR headroom, no
        // lock screen to leave, no recording of its windows; a screenshot callback is kept
        getWindowManager().addCrossWindowBlurEnabledListener(getMainExecutor(), on -> log("client cross-window blur " + on));
        log("client hdr/sdr ratio " + getDisplay().getHighestHdrSdrRatio());
        android.app.KeyguardManager km = getSystemService(android.app.KeyguardManager.class);
        km.exitKeyguardSecurely(ok -> log("client keyguard exit not disabled " + ok));
        android.app.KeyguardManager.KeyguardLock lock = km.newKeyguardLock("client");
        lock.disableKeyguard();
        km.exitKeyguardSecurely(ok -> { log("client keyguard exit disabled " + ok); lock.reenableKeyguard(); });
        registerScreenCaptureCallback(getMainExecutor(), () -> log("client screenshot"));
        log("client screen capture callback registered");
        log("client screen recording " + getWindowManager().addScreenRecordingCallback(getMainExecutor(), st -> log("client recording now " + st)));
        log("client spell checker " + getSystemService(android.view.textservice.TextServicesManager.class).isSpellCheckerEnabled()
                + " a11y timeout " + getSystemService(android.view.accessibility.AccessibilityManager.class).getRecommendedTimeoutMillis(5000, android.view.accessibility.AccessibilityManager.FLAG_CONTENT_TEXT)
                + " monkey " + android.app.ActivityManager.isUserAMonkey());
        log("client background restricted " + getSystemService(android.app.ActivityManager.class).isBackgroundRestricted());
        java.util.List<android.app.ActivityManager.RecentTaskInfo> recent = getSystemService(android.app.ActivityManager.class).getRecentTasks(10, 0);
        log("client recent tasks " + recent.size() + " first " + (recent.isEmpty() ? null : recent.get(0).baseActivity.getShortClassName()));
        try { setLocusContext(new android.content.LocusId("w2"), null); log("client locus set"); } catch (RuntimeException e) { log("client locus " + e); }
        try {   // PendingIntent.getIntent (hidden): GET_INTENT_SENDER_INTENT, which an app does not hold
            android.app.PendingIntent pi = android.app.PendingIntent.getActivity(this, 0, new Intent(this, Up.class), android.app.PendingIntent.FLAG_IMMUTABLE);
            log("client intent of pending intent " + android.app.PendingIntent.class.getMethod("getIntent").invoke(pi));
        } catch (java.lang.reflect.InvocationTargetException e) { log("client intent of pending intent " + e.getCause().getClass().getSimpleName()); }
        catch (ReflectiveOperationException e) { log("client intent of pending intent " + e); }
        later(() -> startActivityForResult(new Intent(this, UpSub.class), 9));
        later(() -> log("client release " + releaseInstance()), 1800);   // covered by UpSub, stopped, its state saved
        later(() -> { log("client finishActivity 9"); finishActivity(9); }, 2500);
    }
    boolean handwriting;
    @Override public void onWindowFocusChanged(boolean focus) {   // InputMethodManager asks only for the focused window
        super.onWindowFocusChanged(focus);
        if (!focus || handwriting) return;
        handwriting = true;
        // stylus handwriting through an input method: the desktop's is none of Android's
        android.view.inputmethod.InputMethodManager imm = getSystemService(android.view.inputmethod.InputMethodManager.class);
        android.view.View v = getWindow().getDecorView();
        imm.acceptStylusHandwritingDelegation(v, getPackageName(), 0, getMainExecutor(), ok -> log("client handwriting delegation " + ok));
        imm.startConnectionlessStylusHandwriting(v, null, getMainExecutor(), new android.view.inputmethod.ConnectionlessHandwritingCallback() {
            @Override public void onResult(CharSequence text) { log("client connectionless handwriting " + text); }
            @Override public void onError(int error) { log("client connectionless handwriting error " + error); }
        });
    }
    @Override protected void onActivityResult(int request, int result, Intent data) {
        log("client result " + request + " " + result);
        if (request != 9 || phase != 1) return;
        phase = 2;
        later(() -> fullscreen(FULLSCREEN_MODE_REQUEST_ENTER, "enter", () -> later(() -> fullscreen(FULLSCREEN_MODE_REQUEST_EXIT, "exit",
                () -> later(() -> { phase = 3; log("client navigate up " + navigateUpTo(new Intent(this, Main.class))); })), 2000)));
    }
    void fullscreen(int request, String what, Runnable next) {
        requestFullscreenMode(request, new android.os.OutcomeReceiver<Void, Throwable>() {
            @Override public void onResult(Void v) { log("client fullscreen " + what + " ok"); next.run(); }
            @Override public void onError(Throwable e) { log("client fullscreen " + what + " " + e); }
        });
    }
    @Override public void onMultiWindowModeChanged(boolean multi, android.content.res.Configuration c) {
        super.onMultiWindowModeChanged(multi, c);
        log("client multi-window " + multi);
    }
    void later(Runnable r) { later(r, 1000); }
    void later(Runnable r, long ms) { new Handler(getMainLooper()).postDelayed(r, ms); }
    /** Main resumed (a new Main after navigating up): Root in a task of its own */
    static void mainResumed(Activity a) {
        if (phase != 3) return;
        phase = 4;
        a.startActivity(new Intent(a, Root.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK));
    }
}
