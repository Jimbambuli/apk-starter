package io.github.jimbambuli.ahl.win;

import android.app.Activity;
import android.app.Instrumentation;
import android.app.UiAutomation;
import android.content.Intent;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.accessibility.AccessibilityNodeInfo;
import java.util.List;

/** Node queries of a UiAutomation (W13, tests/smoke/win.sh part a11y, through `am instrument`): Main's window as the active one,
 *  its root, a child (by id), the block "dialog" by its text (content description) and a click on it as an action; the
 *  descriptions in the other windows (the header). */
public class Nodes extends Instrumentation {
    @Override public void onCreate(Bundle arguments) { start(); }

    @Override public void onStart() {
        Bundle r = new Bundle();
        try {
            UiAutomation ua = getUiAutomation();
            startActivitySync(new Intent(Intent.ACTION_MAIN).setClassName(getTargetContext(), Main.class.getName()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            waitForIdleSync();
            android.accessibilityservice.AccessibilityServiceInfo info = ua.getServiceInfo();
            info.flags |= android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS;
            ua.setServiceInfo(info);
            StringBuilder windows = new StringBuilder();
            for (android.view.accessibility.AccessibilityWindowInfo w : ua.getWindows()) windows.append(w.getTitle()).append(w.isActive() ? "(active)" : "").append("; ");
            r.putString("windows", windows.toString());
            AccessibilityNodeInfo root = null;
            for (int i = 0; i < 50 && root == null; i++) { root = ua.getRootInActiveWindow(); if (root == null) SystemClock.sleep(100); }
            r.putString("root", root == null ? "none" : root.getPackageName() + " children " + root.getChildCount());
            AccessibilityNodeInfo child = root == null || root.getChildCount() == 0 ? null : root.getChild(0);
            r.putString("child", child == null ? "none" : String.valueOf(child.getClassName()));
            StringBuilder walk = new StringBuilder();
            walk(root, walk, 0);
            r.putString("walk", walk.toString());
            StringBuilder header = new StringBuilder();   // the other windows: our header (WMShell's on Android)
            for (android.view.accessibility.AccessibilityWindowInfo w : ua.getWindows()) if (!w.isActive()) walk(w.getRoot(), header, 0);
            r.putString("header", header.toString());
            List<AccessibilityNodeInfo> found = root == null ? List.of() : root.findAccessibilityNodeInfosByText("dialog");
            r.putString("found", String.valueOf(found.size()));
            r.putString("click", found.isEmpty() ? "none" : String.valueOf(found.get(0).performAction(AccessibilityNodeInfo.ACTION_CLICK)));
            finish(Activity.RESULT_OK, r);
        } catch (Throwable t) {
            r.putString("error", String.valueOf(t));
            finish(Activity.RESULT_CANCELED, r);
        }
    }

    /** The content descriptions below n (by id, each child asked for), in the order of the tree. */
    static void walk(AccessibilityNodeInfo n, StringBuilder s, int depth) {
        if (n == null || depth > 12) return;
        if (n.getContentDescription() != null) s.append(n.getContentDescription()).append(n.isVisibleToUser() ? "" : "(hidden)").append(' ');
        for (int i = 0; i < n.getChildCount(); i++) walk(n.getChild(i), s, depth + 1);
    }
}
