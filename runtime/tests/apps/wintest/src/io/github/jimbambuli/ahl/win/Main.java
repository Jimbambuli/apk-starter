package io.github.jimbambuli.ahl.win;

import android.app.Activity;
import android.app.Dialog;
import android.content.Intent;
import android.graphics.Color;
import android.os.Bundle;
import android.os.Handler;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.PopupWindow;

/** What windows of an app do (tests/smoke/win.sh): each thing to click is a block of one colour, which a screenshot finds. */
public class Main extends Activity {
    static final int GROUND = 0xff3366cc;
    static void log(String s) { Log.i("WINT", s); System.err.println("WINT " + s); }
    View block(int color, String name, Runnable r) {
        View v = new View(this);
        v.setBackgroundColor(color);
        v.setDefaultFocusHighlightEnabled(false);
        v.setContentDescription(name);   // the accessibility nodes find it by its name (Nodes)
        v.setOnClickListener(x -> { log("click " + name); r.run(); });
        return v;
    }
    int dp(int n) { return Math.round(n * getResources().getDisplayMetrics().density); }
    /** Blocks side by side in the place of one (the column is full). */
    LinearLayout row(View... blocks) {
        LinearLayout l = new LinearLayout(this);
        for (View b : blocks) l.addView(b, new LinearLayout.LayoutParams(0, dp(40), 1));
        return l;
    }
    LinearLayout column(int ground, View... blocks) {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setGravity(Gravity.TOP | Gravity.START);
        l.setBackgroundColor(ground);
        for (View b : blocks) l.addView(b, new LinearLayout.LayoutParams(dp(90), dp(40)));
        return l;
    }
    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        if ("widget".equals(getIntent().getStringExtra("io.github.jimbambuli.ahl.steps"))) startActivity(new Intent(this, WidgetHost.class));   // W3
        log("create " + getClass().getSimpleName() + " density " + getResources().getDisplayMetrics().densityDpi + " " + getString(R.string.bucket));
        log("mode " + getClass().getSimpleName() + (isInMultiWindowMode() ? " multi-window" : " fullscreen"));   // freeform task or a phone's (W4)
        look();
        content();
        getWindow().getDecorView().setOnDragListener(this::drag);   // drops from the desktop (W10)
        // the header the desktop does not draw (W2): its height as the captionBar inset of the window
        getWindow().getDecorView().setOnApplyWindowInsetsListener((v, in) -> {
            log("insets " + getClass().getSimpleName() + " caption " + in.getInsets(android.view.WindowInsets.Type.captionBar()).top
                    + " nav " + in.getInsets(android.view.WindowInsets.Type.navigationBars()).bottom);   // "+ navigation bar" (A3)
            return v.onApplyWindowInsets(in);
        });
    }
    /** A drag from the app (W10): a press on "carry" moved by 10 px starts a drag within the window with the text "carried";
     *  on "fling" a global drag (DRAG_FLAG_GLOBAL) with the text "flung-W10", which other clients may take. */
    View carry() { return carry(0xff447799, "carry", "carried", 0); }
    View carry(int color, String name, String text, int flags) {
        View v = block(color, name, () -> { });
        float[] at = new float[2];
        v.setOnTouchListener((x, e) -> {
            if (e.getActionMasked() == android.view.MotionEvent.ACTION_DOWN) { at[0] = e.getX(); at[1] = e.getY(); }
            else if (e.getActionMasked() == android.view.MotionEvent.ACTION_MOVE && Math.hypot(e.getX() - at[0], e.getY() - at[1]) > 10 && at[0] >= 0) {
                at[0] = -1;
                log("drag start " + x.startDragAndDrop(android.content.ClipData.newPlainText("", text), new View.DragShadowBuilder(x), null, flags) + " tool " + e.getToolType(0));
                if (name.equals("drop")) x.postDelayed(() -> { log("cancel drag"); x.cancelDragAndDrop(); }, 300);   // cancelDragAndDrop
            } else if (e.getActionMasked() == android.view.MotionEvent.ACTION_CANCEL) log(name + " cancel");
            return true;
        });
        return v;
    }
    String read(android.net.Uri u) {
        try (java.io.InputStream in = getContentResolver().openInputStream(u)) { return new String(in.readAllBytes()).trim(); }
        catch (Exception x) { return x.getClass().getSimpleName(); }
    }

    /** Drag and drop (W10): what reaches the window, the dropped text. */
    boolean drag(View v, android.view.DragEvent e) {
        String n = getClass().getSimpleName();
        switch (e.getAction()) {
            case android.view.DragEvent.ACTION_DRAG_STARTED: log("drag started " + n + " " + e.getClipDescription().getMimeType(0)); return true;
            case android.view.DragEvent.ACTION_DRAG_ENTERED: log("drag entered " + n); return true;
            case android.view.DragEvent.ACTION_DRAG_EXITED: log("drag exited " + n); return true;
            case android.view.DragEvent.ACTION_DROP: {
                android.net.Uri u = e.getClipData().getItemAt(0).getUri();
                if (u == null) { log("drop " + n + " text " + e.getClipData().getItemAt(0).getText()); return true; }
                // a file (15b): not readable before the permissions are taken, then readable (as the CTS drag targets do)
                log("drop " + n + " file " + e.getClipDescription().getMimeType(0) + " before take " + read(u));
                android.view.DragAndDropPermissions p = requestDragAndDropPermissions(e);
                log("drop " + n + " file permissions " + (p != null) + " read " + read(u));
                return true;
            }
            case android.view.DragEvent.ACTION_DRAG_ENDED: log("drag ended " + n + " result " + e.getResult()); return true;
        }
        return true;
    }
    static boolean listening;
    void look() {   // the desktop's look (W5a): night mode, text size, contrast; changes in the process and of the contrast
        android.app.UiModeManager um = getSystemService(android.app.UiModeManager.class);
        log("look " + getClass().getSimpleName() + " " + look(getResources().getConfiguration()) + " contrast " + um.getContrast());
        // Dynamic Color (W5b): the system palette and a color token of the framework, and the hue of accent1 500
        int a = getColor(android.R.color.system_accent1_500), p = getColor(android.R.color.system_primary_light);
        float[] hsv = new float[3]; android.graphics.Color.colorToHSV(a, hsv);
        log("colors " + getClass().getSimpleName() + " accent1_500 #" + Integer.toHexString(a) + " primary_light #" + Integer.toHexString(p) + " hue " + Math.round(hsv[0]));
        display("");
        if (listening) return;
        listening = true;
        // the display follows the desktop's output the window is on (W9): DisplayManager's listeners hear the change
        getSystemService(android.hardware.display.DisplayManager.class).registerDisplayListener(new android.hardware.display.DisplayManager.DisplayListener() {
            @Override public void onDisplayAdded(int id) {}
            @Override public void onDisplayRemoved(int id) {}
            @Override public void onDisplayChanged(int id) { display("changed "); }
        }, new Handler(getMainLooper()));
        getApplicationContext().registerComponentCallbacks(new android.content.ComponentCallbacks() {
            @Override public void onConfigurationChanged(android.content.res.Configuration c) { log("app config " + look(c)); }
            @Override public void onLowMemory() {}
        });
        um.addContrastChangeListener(getMainExecutor(), c -> log("contrast changed " + c));
    }
    void display(String what) {   // the default display: its mode, refresh rate and density
        android.view.Display d = getSystemService(android.hardware.display.DisplayManager.class).getDisplay(0);
        android.view.Display.Mode md = d.getMode();   // getRealSize of an app: its window's bounds
        android.util.DisplayMetrics m = new android.util.DisplayMetrics(); d.getRealMetrics(m);
        log("display " + what + md.getPhysicalWidth() + "x" + md.getPhysicalHeight() + " " + Math.round(d.getRefreshRate()) + " Hz dpi " + m.densityDpi);
    }
    static String look(android.content.res.Configuration c) {
        return "night " + ((c.uiMode & android.content.res.Configuration.UI_MODE_NIGHT_MASK) == android.content.res.Configuration.UI_MODE_NIGHT_YES) + " fontScale " + c.fontScale;
    }
    void content() {
        View root = column(GROUND,
                block(0xffaa0000, "dialog", this::dialog), block(0xff00aa00, "popup", this::popup),
                block(0xff0000aa, "asks", () -> start(Asks.class)), block(0xff00aaaa, "floats", () -> start(Floats.class)),
                block(0xffaa00aa, "over", () -> start(Over.class)),
                block(0xffaaaa00, "instead", () -> { start(Over.class); finish(); }),
                block(0xff557733, "later", () -> { start(Over.class); new Handler().postDelayed(this::finish, 4000); }),
                block(0xff224466, "back", () -> log("moveTaskToBack " + moveTaskToBack(true))), capture(),
                block(0xff996633, "icon", this::icon), block(0xff6633cc, "clear", () -> { Step.phase = 0; start(StepB.class); }),
                row(block(0xff339966, "glass", () -> start(Glass.class)), block(0xffcc9900, "coords", () -> start(Coords.class)),
                        block(0xff5599dd, "client", () -> { Up.phase = 0; startActivityForResult(new Intent(this, Up.class), 7); })), block(0xff66ccaa, "watch", this::watch), row(carry(), carry(0xffcc3366, "fling", "flung-W10", View.DRAG_FLAG_GLOBAL), carry(0xff6699ff, "drop", "dropped", 0)), text());
        root.setOnTouchListener((v, e) -> pen(e)); root.setOnHoverListener((v, e) -> pen(e));   // a stylus beside the blocks (W15)
        setContentView(root);
    }
    /** A stylus's events as the app sees them: action, tool, source, pressure, tilt, orientation, buttons, place. */
    boolean pen(android.view.MotionEvent e) {
        int tool = e.getToolType(0);
        if (tool != android.view.MotionEvent.TOOL_TYPE_STYLUS && tool != android.view.MotionEvent.TOOL_TYPE_ERASER) return false;
        log(String.format(java.util.Locale.ROOT, "stylus %s tool %s source 0x%x device %s pressure %.2f tilt %.2f orientation %.2f buttons %d at %.0f,%.0f",
                android.view.MotionEvent.actionToString(e.getActionMasked()), tool == android.view.MotionEvent.TOOL_TYPE_ERASER ? "eraser" : "stylus", e.getSource(),
                e.getDevice() != null ? e.getDevice().getName() : "none", e.getPressure(), e.getAxisValue(android.view.MotionEvent.AXIS_TILT), e.getOrientation(), e.getButtonState(), e.getX(), e.getY()));
        return true;
    }
    View text() {   // a text for an assistive technology's reading (W13 b, AT-SPI Text), last in the column
        android.widget.TextView t = new android.widget.TextView(this);
        t.setText("Hello world. Second sentence.");
        t.setTextSize(9);
        return t;
    }
    View capture() {   // pointer capture (W8): a click asks for it, the right button gives it back
        View v = block(0xff336699, "capture", () -> { });
        v.setOnClickListener(x -> { log("click capture"); x.setFocusableInTouchMode(true); x.requestFocus(); x.requestPointerCapture(); });
        v.setOnCapturedPointerListener((x, e) -> {
            log("captured " + android.view.MotionEvent.actionToString(e.getAction()) + " dx " + e.getX() + " dy " + e.getY() + " rel " + e.getAxisValue(android.view.MotionEvent.AXIS_RELATIVE_X)
                    + " relative " + e.isFromSource(android.view.InputDevice.SOURCE_MOUSE_RELATIVE));
            if (e.getAction() == android.view.MotionEvent.ACTION_BUTTON_PRESS && e.getActionButton() == android.view.MotionEvent.BUTTON_SECONDARY) x.releasePointerCapture();
            return true;
        });
        return v;
    }
    void icon() {   // the task's icon (W6): a green square as the TaskDescription's icon
        android.graphics.Bitmap b = android.graphics.Bitmap.createBitmap(48, 48, android.graphics.Bitmap.Config.ARGB_8888);
        b.eraseColor(0xff00cc66);
        setTaskDescription(new android.app.ActivityManager.TaskDescription(null, b));
        log("task icon");
    }
    @Override public void onPointerCaptureChanged(boolean has) { log("capture " + has); }
    void start(Class<?> c) { startActivity(new Intent(this, c)); }
    @Override public void onBackPressed() { if (getClass() != Main.class) { super.onBackPressed(); return; } log("back Main"); }   // Main stays
    @Override public boolean dispatchTouchEvent(android.view.MotionEvent e) {   // fingers (W7): action, count, source, tool, device
        if (e.isFromSource(android.view.InputDevice.SOURCE_TOUCHSCREEN)) {
            android.view.InputDevice d = e.getDevice();
            log("touch " + android.view.MotionEvent.actionToString(e.getAction()) + " pointers " + e.getPointerCount() + " id " + e.getPointerId(e.getActionIndex())
                    + " tool " + e.getToolType(0) + " device " + (d != null && d.supportsSource(android.view.InputDevice.SOURCE_TOUCHSCREEN)));
        }
        return super.dispatchTouchEvent(e);
    }
    @Override public boolean onGenericMotionEvent(android.view.MotionEvent e) {
        if (e.getAction() == android.view.MotionEvent.ACTION_SCROLL) log("scroll h " + e.getAxisValue(android.view.MotionEvent.AXIS_HSCROLL) + " v " + e.getAxisValue(android.view.MotionEvent.AXIS_VSCROLL));
        return super.onGenericMotionEvent(e);
    }
    @Override protected void onStop() { super.onStop(); log("stop " + getClass().getSimpleName()); }
    @Override protected void onRestart() { super.onRestart(); log("restart " + getClass().getSimpleName()); }
    @Override protected void onDestroy() { super.onDestroy(); log("destroy " + getClass().getSimpleName()); }
    @Override protected void onNewIntent(Intent i) {   // W11: CLEAR_TOP|SINGLE_TOP brings the intent here; then CLEAR_TASK
        super.onNewIntent(i); log("new intent " + getClass().getSimpleName() + " " + i.getStringExtra("clear"));
        if ("task".equals(i.getStringExtra("clear"))) new Handler(getMainLooper()).postDelayed(() -> { log("start Main clearing the task");
            startActivity(new Intent(this, Main.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK)); }, 1000);
    }
    @Override protected void onResume() { super.onResume(); log("resume " + getClass().getSimpleName()); if (getClass() == Main.class) Up.mainResumed(this); }
    Dialog ask(int color, String name, Runnable r) {
        Dialog d = new Dialog(this, android.R.style.Theme_DeviceDefault_Light_Dialog_NoActionBar);
        d.setContentView(column(Color.WHITE, block(color, name, () -> { d.dismiss(); r.run(); })), new ViewGroup.LayoutParams(dp(200), dp(120)));
        d.getWindow().setElevation(dp(16));
        d.show();
        return d;
    }
    void dialog() { ask(0xffff8800, "in dialog", () -> { }); }
    /** A popup that is not focusable and watches outside touches (as a non-modal ListPopupWindow, AutoCompleteTextView's list):
     *  a click next to it gives it ACTION_OUTSIDE, PopupWindow dismisses it. */
    void watch() {
        PopupWindow p = new PopupWindow(this);
        p.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(Color.WHITE));
        p.setContentView(column(Color.WHITE, block(0xffccaa66, "in watch", () -> { })));
        p.setWidth(dp(120)); p.setHeight(dp(60));
        p.setFocusable(false); p.setOutsideTouchable(true);
        p.setOnDismissListener(() -> log("watch dismissed"));
        p.showAtLocation(getWindow().getDecorView(), Gravity.TOP | Gravity.END, dp(20), dp(20));
    }
    void popup() {
        PopupWindow p = new PopupWindow(this);
        p.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(Color.WHITE));
        p.setContentView(column(Color.WHITE, block(0xff88ff00, "in popup", p::dismiss)));
        p.setWidth(dp(160)); p.setHeight(dp(90));
        p.setElevation(dp(16));
        p.setFocusable(true);
        p.showAtLocation(getWindow().getDecorView(), Gravity.TOP | Gravity.START, dp(150), dp(150));
    }
}
