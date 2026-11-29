package android.view;

import android.content.Context;
import android.graphics.PixelFormat;
import android.graphics.RecordingCanvas;
import android.graphics.Rect;
import android.hardware.HardwareBuffer;
import android.hardware.display.DisplayManagerGlobal;
import android.media.Image;
import android.media.ImageReader;
import android.os.SystemClock;

import java.nio.ByteBuffer;

/**
 * Probe a3: the part of ViewRootImpl the probe needs, for one window without WindowManager.
 * Lives in android.view because it uses package-private framework API (AttachInfo, ThreadedRenderer, View.assignParent);
 * this only works because framework.jar and the probe dex share one class loader in the probe (not a design for Weg C).
 * - parent of the root view: invalidate/requestLayout schedule a traversal on Choreographer (CALLBACK_TRAVERSAL)
 * - traversal: measure/layout, then ThreadedRenderer.draw (real display lists, hwui RenderThread) into an ImageReader
 * - image available (main thread): handed to the presenter (Wayland shm copy)
 * - input: Wayland pointer/keyboard events become MotionEvent/KeyEvent and go into the view hierarchy
 */
public final class ProbeRoot implements ViewParent, ThreadedRenderer.DrawCallbacks {
    public interface Presenter { long present(ByteBuffer rgba, int stride); }
    public interface FrameListener { void onFrame(long vsyncNs, long traversalNs, long availNs, long copyNs); }

    final View mView; final int mW, mH; final Presenter mPresenter;
    final ViewRootImpl mVri; final View.AttachInfo mAi; final ThreadedRenderer mTr; final ImageReader mIr;
    boolean mLayoutRequested = true, mScheduled;
    public FrameListener frameListener;
    long mLastVsync, mLastTraversal;
    public int frames, dropped;

    public ProbeRoot(Context c, View v, int w, int h, Presenter p) { this(c, v, w, h, p, null); }

    /** gpu != null: hwui draws into that Surface (GPU pipeline, Mesa EGL on the window); no ImageReader, no copy. */
    public ProbeRoot(Context c, View v, int w, int h, Presenter p, Surface gpu) {
        mView = v; mW = w; mH = h; mPresenter = p;
        Display d = DisplayManagerGlobal.getInstance().getRealDisplay(Display.DEFAULT_DISPLAY);
        // probe only: ProtoLog.init needs the perfetto producer natives (not in the host libandroid_runtime, no traced)
        try {
            java.lang.reflect.Field f = ViewRootImpl.class.getDeclaredField("sProtoLogInitialized");
            f.setAccessible(true); f.set(null, true);
        } catch (ReflectiveOperationException e) { throw new RuntimeException(e); }
        mVri = new ViewRootImpl(c, d);          // never setView(): only for AttachInfo, FrameInfo, ThreadedRenderer.draw
        mAi = mVri.mAttachInfo;
        mTr = ThreadedRenderer.create(c, false, "probe-a3");
        mIr = gpu != null ? null : ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3,
                HardwareBuffer.USAGE_CPU_READ_OFTEN | HardwareBuffer.USAGE_GPU_COLOR_OUTPUT);
        mTr.initialize(gpu != null ? gpu : mIr.getSurface());
        mTr.setup(w, h, mAi, new Rect());
        mAi.mThreadedRenderer = mTr;
        mAi.mHardwareAccelerated = mAi.mHardwareAccelerationRequested = true;
        mAi.mWindowVisibility = View.VISIBLE;
        mAi.mHasWindowFocus = true;
        mAi.mRootView = v;
        // probe c: as WindowManagerGlobal.addView, the root view carries the window's WindowManager.LayoutParams
        // (Editor enables its selection controller only then: Ctrl+A/C need it)
        v.setLayoutParams(new WindowManager.LayoutParams());
        v.assignParent(this);
        v.dispatchAttachedToWindow(mAi, View.VISIBLE);
        mAi.mTreeObserver.dispatchOnWindowAttachedChange(true);
        mVri.mView = v; // probe c: InputMethodManager uses the root view of the ViewRootImpl (no setView here)
        // probe c: as ViewRootImpl.handleWindowFocusChanged, tell the IME focus controller (-> InputMethodManager) about window focus
        boolean ime = System.getenv("PROBE_C_OFF") == null;
        if (ime) mVri.getImeFocusController().onPreWindowFocus(true, mVri.mWindowAttributes);
        v.dispatchWindowFocusChanged(true);
        mAi.mTreeObserver.dispatchOnWindowFocusChange(true);
        if (ime) mVri.getImeFocusController().onPostWindowFocus(v.findFocus(), true, mVri.mWindowAttributes);
        scheduleTraversals();
    }

    void onImage(long avail) {
        if (mIr == null) { // GPU path: hwui has swapped, Mesa committed the buffer on the wl_surface
            frames++;
            if (frameListener != null) frameListener.onFrame(mLastVsync, mLastTraversal, avail, 0);
            return;
        }
        Image img = mIr.acquireNextImage();
        if (img == null) return;
        Image.Plane pl = img.getPlanes()[0];
        long copy = mPresenter.present(pl.getBuffer(), pl.getRowStride());
        img.close();
        if (copy < 0) dropped++; else frames++;
        if (frameListener != null) frameListener.onFrame(mLastVsync, mLastTraversal, avail, copy);
    }

    final Runnable mTraversal = this::doTraversal;

    void scheduleTraversals() {
        if (mScheduled) return;
        mScheduled = true;
        Choreographer.getInstance().postCallback(Choreographer.CALLBACK_TRAVERSAL, mTraversal, null);
    }

    void doTraversal() {
        mScheduled = false;
        long t0 = System.nanoTime();
        mLastVsync = Choreographer.getInstance().getFrameTimeNanos();
        if (mLayoutRequested) {
            mLayoutRequested = false;
            mView.measure(View.MeasureSpec.makeMeasureSpec(mW, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(mH, View.MeasureSpec.EXACTLY));
            mView.layout(0, 0, mW, mH);
            mAi.mTreeObserver.dispatchOnGlobalLayout();
        }
        if (mAi.mTreeObserver.dispatchOnPreDraw()) { scheduleTraversals(); return; } // true = cancel this draw (as ViewRootImpl)
        mAi.mDrawingTime = SystemClock.uptimeMillis();
        // ImageReader's OnImageAvailableListener never fired with the host BufferQueue (cause not examined), so the
        // frame is picked up when hwui reports it complete (one-shot callback per frame, from the render thread)
        mTr.setFrameCompleteCallback(() -> { long t = System.nanoTime(); mAi.mHandler.post(() -> onImage(t)); });
        mTr.draw(mView, mAi, this);
        mAi.mTreeObserver.dispatchOnDraw();
        mLastTraversal = System.nanoTime() - t0;
    }

    @Override public void onPreDraw(RecordingCanvas canvas) {}
    @Override public void onPostDraw(RecordingCanvas canvas) {}

    // ---- input (Wayland -> Android events), mouse as Android reports a mouse: SOURCE_MOUSE, TOOL_TYPE_MOUSE ----
    long mDownTime; int mButtons; float mX, mY;
    static final int BTN_LEFT = 0x110;

    public boolean pointer(int type, float x, float y, int arg, long tNs) {
        long t = tNs / 1000000;
        mX = x; mY = y;
        int action; float vscroll = 0;
        switch (type) {
            case 0: action = MotionEvent.ACTION_HOVER_ENTER; break;
            case 1: action = MotionEvent.ACTION_HOVER_EXIT; break;
            case 2: action = mButtons != 0 ? MotionEvent.ACTION_MOVE : MotionEvent.ACTION_HOVER_MOVE; break;
            case 3: if (arg != BTN_LEFT) return false; mButtons = MotionEvent.BUTTON_PRIMARY; mDownTime = t; action = MotionEvent.ACTION_DOWN; break;
            case 4: if (arg != BTN_LEFT) return false; mButtons = 0; action = MotionEvent.ACTION_UP; break;
            case 5: action = MotionEvent.ACTION_SCROLL; vscroll = -arg / 1000f; break; // wl_pointer.axis 10 per notch -> 1
            default: return false;
        }
        MotionEvent.PointerProperties[] pp = {new MotionEvent.PointerProperties()};
        pp[0].id = 0; pp[0].toolType = MotionEvent.TOOL_TYPE_MOUSE;
        MotionEvent.PointerCoords[] pc = {new MotionEvent.PointerCoords()};
        pc[0].x = x; pc[0].y = y; pc[0].pressure = mButtons != 0 || action == MotionEvent.ACTION_UP ? 1f : 0f;
        pc[0].setAxisValue(MotionEvent.AXIS_VSCROLL, vscroll);
        int buttons = action == MotionEvent.ACTION_UP ? 0 : mButtons;
        MotionEvent ev = MotionEvent.obtain(mButtons != 0 || action == MotionEvent.ACTION_UP ? mDownTime : t, t, action, 1, pp, pc,
                0, buttons, 1f, 1f, 1, 0, InputDevice.SOURCE_MOUSE, 0);
        boolean handled = mView.dispatchPointerEvent(ev);
        ev.recycle();
        return handled;
    }

    int mMeta;
    public View focused() { return mView.findFocus(); }

    public boolean key(int keyCode, int scanCode, boolean down, long tNs, int deviceId) {
        long t = tNs / 1000000;
        int m = 0;
        switch (keyCode) {
            case KeyEvent.KEYCODE_SHIFT_LEFT: m = KeyEvent.META_SHIFT_ON | KeyEvent.META_SHIFT_LEFT_ON; break;
            case KeyEvent.KEYCODE_SHIFT_RIGHT: m = KeyEvent.META_SHIFT_ON | KeyEvent.META_SHIFT_RIGHT_ON; break;
            case KeyEvent.KEYCODE_CTRL_LEFT: m = KeyEvent.META_CTRL_ON | KeyEvent.META_CTRL_LEFT_ON; break;
            case KeyEvent.KEYCODE_CTRL_RIGHT: m = KeyEvent.META_CTRL_ON | KeyEvent.META_CTRL_RIGHT_ON; break;
            case KeyEvent.KEYCODE_ALT_LEFT: m = KeyEvent.META_ALT_ON | KeyEvent.META_ALT_LEFT_ON; break;
            case KeyEvent.KEYCODE_ALT_RIGHT: m = KeyEvent.META_ALT_ON | KeyEvent.META_ALT_RIGHT_ON; break;
        }
        if (m != 0) mMeta = down ? mMeta | m : mMeta & ~m;
        if (keyCode == KeyEvent.KEYCODE_CAPS_LOCK && down) mMeta ^= KeyEvent.META_CAPS_LOCK_ON; // toggled like InputReader
        KeyEvent ev = new KeyEvent(t, t, down ? KeyEvent.ACTION_DOWN : KeyEvent.ACTION_UP, keyCode, 0, mMeta,
                deviceId, scanCode, KeyEvent.FLAG_FROM_SYSTEM, InputDevice.SOURCE_KEYBOARD);
        if (mView.dispatchKeyEvent(ev)) return true;
        // as ViewRootImpl.ViewPostImeInputStage.processKeyEvent: Ctrl held -> try the key as a shortcut (Ctrl+A/C/V in TextView)
        if (down && ev.isCtrlPressed() && ev.getRepeatCount() == 0 && !KeyEvent.isModifierKey(keyCode))
            return mView.dispatchKeyShortcutEvent(ev);
        return false;
    }

    // ---- ViewParent: what ViewRootImpl answers for the root view, reduced to one window ----
    @Override public void requestLayout() { mLayoutRequested = true; scheduleTraversals(); }
    @Override public boolean isLayoutRequested() { return mLayoutRequested; }
    @Override public void requestTransparentRegion(View child) {}
    @Override public void invalidateChild(View child, Rect r) { scheduleTraversals(); }
    @Override public ViewParent invalidateChildInParent(int[] location, Rect r) { scheduleTraversals(); return null; }
    @Override public void onDescendantInvalidated(View child, View target) { scheduleTraversals(); }
    @Override public ViewParent getParent() { return null; }
    @Override public void requestChildFocus(View child, View focused) {}
    @Override public void recomputeViewAttributes(View child) {}
    @Override public void clearChildFocus(View child) {}
    @Override public boolean getChildVisibleRect(View child, Rect r, android.graphics.Point offset) {
        return r.intersect(0, 0, mW, mH);
    }
    @Override public View focusSearch(View v, int direction) { return FocusFinder.getInstance().findNextFocus((ViewGroup) mView, v, direction); }
    @Override public View keyboardNavigationClusterSearch(View currentCluster, int direction) { return null; }
    @Override public void bringChildToFront(View child) {}
    @Override public void focusableViewAvailable(View v) {}
    @Override public boolean showContextMenuForChild(View originalView) { return false; }
    @Override public boolean showContextMenuForChild(View originalView, float x, float y) { return false; }
    @Override public void createContextMenu(ContextMenu menu) {}
    @Override public ActionMode startActionModeForChild(View originalView, ActionMode.Callback callback) { return null; }
    @Override public ActionMode startActionModeForChild(View originalView, ActionMode.Callback callback, int type) { return null; }
    @Override public void childDrawableStateChanged(View child) {}
    @Override public void requestDisallowInterceptTouchEvent(boolean disallowIntercept) {}
    @Override public boolean requestChildRectangleOnScreen(View child, Rect rectangle, boolean immediate) { return false; }
    @Override public boolean requestSendAccessibilityEvent(View child, android.view.accessibility.AccessibilityEvent event) { return false; }
    @Override public void childHasTransientStateChanged(View child, boolean hasTransientState) {}
    @Override public void requestFitSystemWindows() {}
    @Override public ViewParent getParentForAccessibility() { return null; }
    @Override public void notifySubtreeAccessibilityStateChanged(View child, View source, int changeType) {}
    @Override public boolean canResolveLayoutDirection() { return true; }
    @Override public boolean isLayoutDirectionResolved() { return true; }
    @Override public int getLayoutDirection() { return View.LAYOUT_DIRECTION_LTR; }
    @Override public boolean canResolveTextDirection() { return true; }
    @Override public boolean isTextDirectionResolved() { return true; }
    @Override public int getTextDirection() { return View.TEXT_DIRECTION_LOCALE; }
    @Override public boolean canResolveTextAlignment() { return true; }
    @Override public boolean isTextAlignmentResolved() { return true; }
    @Override public int getTextAlignment() { return View.TEXT_ALIGNMENT_GRAVITY; }
    @Override public boolean onStartNestedScroll(View child, View target, int nestedScrollAxes) { return false; }
    @Override public void onNestedScrollAccepted(View child, View target, int nestedScrollAxes) {}
    @Override public void onStopNestedScroll(View target) {}
    @Override public void onNestedScroll(View target, int dxConsumed, int dyConsumed, int dxUnconsumed, int dyUnconsumed) {}
    @Override public void onNestedPreScroll(View target, int dx, int dy, int[] consumed) {}
    @Override public boolean onNestedFling(View target, float velocityX, float velocityY, boolean consumed) { return false; }
    @Override public boolean onNestedPreFling(View target, float velocityX, float velocityY) { return false; }
    @Override public boolean onNestedPrePerformAccessibilityAction(View target, int action, android.os.Bundle args) { return false; }
}
