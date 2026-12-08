package io.github.jimbambuli.ahl.a11y;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.graphics.Path;
import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import java.util.List;

/**
 * The enabled service: once Main's window is there it finds the button by its text and clicks it (ACTION_CLICK), taps it
 * with a gesture (dispatchGesture), lists the windows and the system actions, hides the soft keyboard and lets it
 * show again, goes back (GLOBAL_ACTION_BACK) and disables itself.
 */
public class Svc extends AccessibilityService {
    private final Handler h = new Handler(Looper.getMainLooper());
    private boolean started;

    @Override protected void onServiceConnected() {
        Main.log("connected " + getClass().getSimpleName() + " capabilities " + getServiceInfo().getCapabilities());
        getSoftKeyboardController().addOnShowModeChangedListener((c, mode) -> Main.log("show mode changed " + mode));
    }
    @Override public void onAccessibilityEvent(AccessibilityEvent e) {
        if (started || !getPackageName().equals(String.valueOf(e.getPackageName()))) return;
        Main.log("event " + AccessibilityEvent.eventTypeToString(e.getEventType()));
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) { Main.log("no active window, windows " + getWindows().size()); return; }
        List<AccessibilityNodeInfo> l = root.findAccessibilityNodeInfosByText("Press me");
        if (l.isEmpty()) { Main.log("no button in " + root.getPackageName() + " children " + root.getChildCount()); return; }
        started = true;
        AccessibilityNodeInfo b = l.get(0);
        Main.log("found " + b.getText() + " clickable " + b.isClickable() + " text " + (root.findAccessibilityNodeInfosByText("Hello a11y").size()));
        Main.log("action click " + b.performAction(AccessibilityNodeInfo.ACTION_CLICK));
        Main.log("windows " + getWindows().size() + " active " + getWindows().stream().anyMatch(w -> w.isActive()));
        Main.log("system actions " + getSystemActions().size() + " back " + getSystemActions().stream().anyMatch(a -> a.getId() == GLOBAL_ACTION_BACK));
        Rect r = new Rect();
        b.getBoundsInScreen(r);
        Path p = new Path();
        p.moveTo(r.centerX(), r.centerY());
        GestureDescription g = new GestureDescription.Builder().addStroke(new GestureDescription.StrokeDescription(p, 0, 50)).build();
        Main.log("gesture dispatched " + dispatchGesture(g, new GestureResultCallback() {
            @Override public void onCompleted(GestureDescription d) { Main.log("gesture completed"); h.postDelayed(Svc.this::keyboardThenBack, 500); }
            @Override public void onCancelled(GestureDescription d) { Main.log("gesture cancelled"); h.postDelayed(Svc.this::keyboardThenBack, 500); }
        }, null));
    }
    private void keyboardThenBack() {
        Main.log("show mode hidden " + getSoftKeyboardController().setShowMode(SHOW_MODE_HIDDEN) + " now " + getSoftKeyboardController().getShowMode());
        Main.log("show mode auto " + getSoftKeyboardController().setShowMode(SHOW_MODE_AUTO) + " now " + getSoftKeyboardController().getShowMode());
        Main.log("global back " + performGlobalAction(GLOBAL_ACTION_BACK));
        h.postDelayed(() -> { Main.log("disable self"); disableSelf(); }, 1000);
    }
    @Override public void onInterrupt() {}
    @Override public boolean onUnbind(android.content.Intent i) { Main.log("unbound"); return false; }
}
