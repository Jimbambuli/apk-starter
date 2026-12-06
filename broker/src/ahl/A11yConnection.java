package ahl;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.accessibilityservice.IAccessibilityServiceClient;
import android.content.ComponentName;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Message;
import android.os.RemoteException;
import android.util.SparseArray;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import android.view.accessibility.IAccessibilityInteractionConnectionCallback;
import java.util.List;

/**
 * The connection of one accessibility service in the broker (AccessibilityManagerService's AbstractAccessibilityServiceConnection):
 * a test's UiAutomation (UiAutomationManager, Accessibility.registerUiTestAutomationService) or an app's enabled
 * AccessibilityService (AccessibilityServiceConnection, App). Its service info, of which the service may change the dynamic
 * part (setServiceInfo); its events (notifyAccessibilityEvent: event types, packages, notification timeout); its window and
 * node queries, which go to the window's interaction connection (Accessibility) with a callback of the broker that hands the
 * answer on (replaceCallbackIfNeeded's place), as far as its capabilities allow (AccessibilitySecurityPolicy); global
 * actions (SystemActionPerformer); screenshots of a window (its own layer). There is no magnification, no touch exploration
 * (AccessibilityInputFilter) and no accessibility overlay or braille display: those calls stay unimplemented.
 */
class A11yConnection extends android.accessibilityservice.IAccessibilityServiceConnection.Stub {
    static final int UI_ID = 1;   // the connection id of the UiAutomation
    private static final float[] IDENTITY = new float[] {1, 0, 0, 0, 1, 0, 0, 0, 1};   // no magnification, no transform
    final int id;
    final IAccessibilityServiceClient client;
    final IBinder overlayToken = new Binder();   // mOverlayWindowTokens: the token of the service's accessibility overlays
    private AccessibilityServiceInfo info;
    private boolean usesCache;
    private final SparseArray<AccessibilityEvent> pending = new SparseArray<>();   // mPendingEvents (notification timeout)

    A11yConnection(IAccessibilityServiceClient client, AccessibilityServiceInfo info, int id) {
        super(new android.os.PermissionEnforcer() {});   // its two enforced methods (braille displays) are not answered here
        this.client = client; this.info = info; this.id = id;
    }
    /** UiAutomationConnection.registerUiTestAutomationServiceLocked: the service info of a test's UiAutomation. */
    static AccessibilityServiceInfo uiInfo(int flags) {
        AccessibilityServiceInfo info = new AccessibilityServiceInfo();
        info.eventTypes = AccessibilityEvent.TYPES_ALL_MASK;
        info.feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC;
        info.flags |= AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
                | AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
                | AccessibilityServiceInfo.FLAG_FORCE_DIRECT_BOOT_AWARE;
        info.setCapabilities(AccessibilityServiceInfo.CAPABILITY_CAN_RETRIEVE_WINDOW_CONTENT
                | AccessibilityServiceInfo.CAPABILITY_CAN_REQUEST_TOUCH_EXPLORATION
                | AccessibilityServiceInfo.CAPABILITY_CAN_REQUEST_FILTER_KEY_EVENTS);
        if ((flags & android.app.UiAutomation.FLAG_NOT_ACCESSIBILITY_TOOL) == 0) info.setAccessibilityTool(true);
        return info;
    }
    @Override public boolean onTransact(int code, android.os.Parcel d, android.os.Parcel r, int f) throws RemoteException {
        try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
    }

    ComponentName component() { return null; }   // the UiAutomation has none
    public synchronized AccessibilityServiceInfo getServiceInfo() { return info; }
    /** The dynamic part of the info (AccessibilityServiceInfo.updateDynamicallyConfigurableProperties); not the capabilities. */
    public void setServiceInfo(AccessibilityServiceInfo i) {
        if (i == null) return;
        if (!i.isWithinParcelableSize()) throw new IllegalStateException("Cannot update service info: size is larger than safe parcelable limits.");
        if (i.getObservedMotionEventSources() != 0 && Am.checkComponentPermission(android.Manifest.permission.ACCESSIBILITY_MOTION_EVENT_OBSERVING,
                Binder.getCallingPid(), Binder.getCallingUid(), -1, -1, true) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            D.log("broker: observing motion events requires permission " + android.Manifest.permission.ACCESSIBILITY_MOTION_EVENT_OBSERVING);
            i.setObservedMotionEventSources(0);
        }
        synchronized (this) { info.updateDynamicallyConfigurableProperties(null, i); }
        Accessibility.service().changed();   // the clients' relevant event types
    }
    private String attributionTag;
    public synchronized void setAttributionTag(String tag) { attributionTag = tag; }   // the tag of its app op notes
    /**
     * AccessibilitySecurityPolicy.checkAccessibilityAccess: an app's service notes OP_ACCESS_ACCESSIBILITY for each event and
     * query (allowed: it may have them); the UiAutomation (no resolve info) always may.
     */
    boolean access() {
        AccessibilityServiceInfo i = getServiceInfo();
        if (i.getResolveInfo() == null) return true;
        int uid = i.getResolveInfo().serviceInfo.applicationInfo.uid; String pkg = i.getResolveInfo().serviceInfo.packageName, tag;
        synchronized (this) { tag = attributionTag; }
        boolean own = Binder.getCallingPid() == android.os.Process.myPid();
        long t = Binder.clearCallingIdentity();
        try {
            android.app.AppOpsManager ops = Broker.context.getSystemService(android.app.AppOpsManager.class);
            return (own ? ops.noteOpNoThrow(android.app.AppOpsManager.OPSTR_ACCESS_ACCESSIBILITY, uid, pkg, tag, null)
                    : ops.noteOp(android.app.AppOpsManager.OPSTR_ACCESS_ACCESSIBILITY, uid, pkg, tag, null)) == android.app.AppOpsManager.MODE_ALLOWED;
        } finally { Binder.restoreCallingIdentity(t); }
    }
    public void setCacheEnabled(boolean enabled) { synchronized (this) { usesCache = enabled; } Accessibility.service().changed(); }
    synchronized boolean usesCache() { return usesCache; }
    private boolean can(int capability) { return (getServiceInfo().getCapabilities() & capability) != 0; }
    /** AccessibilitySecurityPolicy.canRetrieveWindowContentLocked */
    boolean canRetrieveContent() { return can(AccessibilityServiceInfo.CAPABILITY_CAN_RETRIEVE_WINDOW_CONTENT); }
    /** canRetrieveWindowsLocked: content, and the service asked for the windows. */
    private boolean windowsAllowed() {
        return canRetrieveContent() && (getServiceInfo().flags & AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS) != 0 && access();
    }

    /** notifyAccessibilityEvent: the events the service wants (clientWantsEventLocked), the last of a type after the
     *  notification timeout; WINDOW_CONTENT_CHANGED events and those without a timeout at once. */
    void event(AccessibilityEvent e) {
        int type = e.getEventType();
        boolean wants = wants(e), cache = usesCache() && (android.view.accessibility.AccessibilityCache.CACHE_CRITICAL_EVENTS_MASK & type) != 0;
        if (!wants && !cache || !access()) return;
        AccessibilityEvent copy = new AccessibilityEvent(e);
        long timeout = getServiceInfo().notificationTimeout;
        android.os.Handler h = Accessibility.service().handler();
        if (timeout > 0 && type != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            synchronized (pending) { pending.put(type, copy); }
            Message m = Message.obtain(h, () -> { AccessibilityEvent p; synchronized (pending) { p = pending.get(type); pending.remove(type); } if (p != null) deliver(p, wants); });
            m.what = type; m.obj = this;
            h.removeMessages(type, this);
            h.sendMessageDelayed(m, timeout);
            return;
        }
        deliver(copy, wants);
    }
    private boolean wants(AccessibilityEvent e) {
        AccessibilityServiceInfo i = getServiceInfo();
        int f = fetchFlags();
        if (e.getWindowId() != AccessibilityWindowInfo.UNDEFINED_WINDOW_ID && !e.isImportantForAccessibility()
                && (f & AccessibilityNodeInfo.FLAG_SERVICE_REQUESTS_INCLUDE_NOT_IMPORTANT_VIEWS) == 0) return false;
        if (e.isAccessibilityDataSensitive() && (f & AccessibilityNodeInfo.FLAG_SERVICE_IS_ACCESSIBILITY_TOOL) == 0) return false;
        if ((i.eventTypes & e.getEventType()) != e.getEventType()) return false;
        return i.packageNames == null || i.packageNames.length == 0 || (e.getPackageName() != null && java.util.Arrays.asList(i.packageNames).contains(e.getPackageName().toString()));
    }
    /** notifyAccessibilityEventInternal: the source only for a service that may retrieve the window content. */
    private void deliver(AccessibilityEvent e, boolean wants) {
        if (canRetrieveContent()) e.setConnectionId(id); else e.setSource((android.view.View) null);
        e.setSealed(true);
        try { client.onAccessibilityEvent(e, wants); } catch (RemoteException x) { }
    }
    /** mFetchFlags (setDynamicallyConfigurableProperties) */
    private int fetchFlags() {
        AccessibilityServiceInfo i = getServiceInfo();
        int f = 0;
        if ((i.flags & AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS) != 0) f |= AccessibilityNodeInfo.FLAG_SERVICE_REQUESTS_INCLUDE_NOT_IMPORTANT_VIEWS;
        if ((i.flags & AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS) != 0) f |= AccessibilityNodeInfo.FLAG_SERVICE_REQUESTS_REPORT_VIEW_IDS;
        if (i.isAccessibilityTool()) f |= AccessibilityNodeInfo.FLAG_SERVICE_IS_ACCESSIBILITY_TOOL;
        return f;
    }

    /** The answers of the window to the service (replaceCallbackIfNeeded's place). */
    private static IAccessibilityInteractionConnectionCallback relay(IAccessibilityInteractionConnectionCallback to) {
        return new IAccessibilityInteractionConnectionCallback.Stub() {
            public void setFindAccessibilityNodeInfoResult(AccessibilityNodeInfo i, int id) throws RemoteException { to.setFindAccessibilityNodeInfoResult(i, id); }
            public void setFindAccessibilityNodeInfosResult(List<AccessibilityNodeInfo> l, int id) throws RemoteException { to.setFindAccessibilityNodeInfosResult(l, id); }
            public void setPrefetchAccessibilityNodeInfoResult(List<AccessibilityNodeInfo> l, int id) throws RemoteException { to.setPrefetchAccessibilityNodeInfoResult(l, id); }
            public void setPerformAccessibilityActionResult(boolean ok, int id) throws RemoteException { to.setPerformAccessibilityActionResult(ok, id); }
            public void sendTakeScreenshotOfWindowError(int code, int id) throws RemoteException { to.sendTakeScreenshotOfWindowError(code, id); }
            public void sendAttachOverlayResult(int result, int id) throws RemoteException { to.sendAttachOverlayResult(result, id); }
        };
    }
    /** The service's pid as the window's process sees it (AccessibilityInteractionController: the same process and thread
     *  answer at once): in the app's own pid namespace if it is the same app (uid), else none (0) of that namespace. */
    private static int interrogatingPid(Accessibility.Conn c) {
        return c.uid == Binder.getCallingUid() ? Rpc.innerPid(Binder.getCallingPid()) : 0;
    }
    /** The window of a query, when the service may see its content (canGetAccessibilityNodeInfoLocked). */
    private Accessibility.Conn target(int window) { return canRetrieveContent() && access() ? Accessibility.service().window(window) : null; }
    public String[] findAccessibilityNodeInfoByAccessibilityId(int window, long node, int id, IAccessibilityInteractionConnectionCallback cb,
            int flags, long tid, Bundle args) throws RemoteException {
        Accessibility.Conn c = target(window);
        if (c == null) return null;
        c.remote.findAccessibilityNodeInfoByAccessibilityId(node, null, id, relay(cb), fetchFlags() | flags, interrogatingPid(c), tid, null, IDENTITY, args);
        return new String[] { c.pkg };
    }
    public String[] findAccessibilityNodeInfosByText(int window, long node, String text, int id, IAccessibilityInteractionConnectionCallback cb, long tid) throws RemoteException {
        Accessibility.Conn c = target(window);
        if (c == null) return null;
        c.remote.findAccessibilityNodeInfosByText(node, text, null, id, relay(cb), fetchFlags(), interrogatingPid(c), tid, null, IDENTITY);
        return new String[] { c.pkg };
    }
    public String[] findAccessibilityNodeInfosByViewId(int window, long node, String view, int id, IAccessibilityInteractionConnectionCallback cb, long tid) throws RemoteException {
        Accessibility.Conn c = target(window);
        if (c == null) return null;
        c.remote.findAccessibilityNodeInfosByViewId(node, view, null, id, relay(cb), fetchFlags(), interrogatingPid(c), tid, null, IDENTITY);
        return new String[] { c.pkg };
    }
    public String[] findFocus(int window, long node, int type, int id, IAccessibilityInteractionConnectionCallback cb, long tid) throws RemoteException {
        Accessibility.Conn c = target(window);
        if (c == null) return null;
        c.remote.findFocus(node, type, null, id, relay(cb), fetchFlags(), interrogatingPid(c), tid, null, IDENTITY);
        return new String[] { c.pkg };
    }
    public String[] focusSearch(int window, long node, int dir, int id, IAccessibilityInteractionConnectionCallback cb, long tid) throws RemoteException {
        Accessibility.Conn c = target(window);
        if (c == null) return null;
        c.remote.focusSearch(node, dir, null, id, relay(cb), fetchFlags(), interrogatingPid(c), tid, null, IDENTITY);
        return new String[] { c.pkg };
    }
    public boolean performAccessibilityAction(int window, long node, int action, Bundle args, int id, IAccessibilityInteractionConnectionCallback cb, long tid) throws RemoteException {
        Accessibility.Conn c = target(window);
        if (c == null) return false;
        c.remote.performAccessibilityAction(node, action, args, id, relay(cb), fetchFlags(), interrogatingPid(c), tid);
        return true;
    }
    public AccessibilityWindowInfo.WindowListSparseArray getWindows() {
        if (!windowsAllowed()) return null;
        AccessibilityWindowInfo.WindowListSparseArray a = new AccessibilityWindowInfo.WindowListSparseArray();
        a.put(android.view.Display.DEFAULT_DISPLAY, Accessibility.service().windows(id));
        return a;
    }
    public AccessibilityWindowInfo getWindow(int window) {
        if (!windowsAllowed()) return null;
        for (AccessibilityWindowInfo w : Accessibility.service().windows(id)) if (w.getId() == window) return w;
        return null;
    }
    /** AccessibilityWindowManager.getWindowIdLocked: the window of an embedded hierarchy's leash token (none here: -1). */
    public int getWindowIdForLeashToken(IBinder token) { return Accessibility.service().windowOfLeash(token); }
    public IBinder getOverlayWindowToken(int displayId) { return displayId == android.view.Display.DEFAULT_DISPLAY ? overlayToken : null; }

    // ---- screenshots (AbstractAccessibilityServiceConnection.takeScreenshot, takeScreenshotOfWindow)
    private long screenshotAt;
    private final android.util.SparseLongArray windowScreenshotAt = new android.util.SparseLongArray();
    private boolean canTakeScreenshot() { return can(AccessibilityServiceInfo.CAPABILITY_CAN_TAKE_SCREENSHOT); }
    /**
     * The display's picture is the desktop's, which a Wayland client does not read (the Screenshot portal asks the user):
     * after the checks of AOSP (interval, capability, access, a display that exists), the failure of a capture that cannot
     * be done, as UiAutomation.takeScreenshot here.
     */
    public void takeScreenshot(int displayId, android.os.RemoteCallback cb) {
        long now = android.os.SystemClock.uptimeMillis();
        synchronized (this) {
            if (screenshotAt != 0 && now - screenshotAt <= AccessibilityService.ACCESSIBILITY_TAKE_SCREENSHOT_REQUEST_INTERVAL_TIMES_MS) {
                screenshotFailure(AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT, cb);
                return;
            }
            screenshotAt = now;
        }
        if (!canTakeScreenshot()) throw new SecurityException("Services don't have the capability of taking the screenshot.");
        if (!access()) { screenshotFailure(AccessibilityService.ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS, cb); return; }
        if (displayId != android.view.Display.DEFAULT_DISPLAY) { screenshotFailure(AccessibilityService.ERROR_TAKE_SCREENSHOT_INVALID_DISPLAY, cb); return; }
        screenshotFailure(AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR, cb);
    }
    private static void screenshotFailure(int code, android.os.RemoteCallback cb) {
        Accessibility.service().handler().post(() -> {
            Bundle b = new Bundle();
            b.putInt(AccessibilityService.KEY_ACCESSIBILITY_SCREENSHOT_STATUS, code);
            cb.sendResult(b);
        });
    }
    /**
     * The window draws the picture of its own layer: its interaction connection names its surface
     * (getWindowSurfaceInfo), which is captured as a layer; a secure window only for a system app's accessibility tool.
     */
    public void takeScreenshotOfWindow(int window, int interactionId, android.window.ScreenCaptureInternal.ScreenCaptureListener l,
            IAccessibilityInteractionConnectionCallback cb) throws RemoteException {
        long now = android.os.SystemClock.uptimeMillis();
        synchronized (this) {
            if (now - windowScreenshotAt.get(window, 0L) <= AccessibilityService.ACCESSIBILITY_TAKE_SCREENSHOT_REQUEST_INTERVAL_TIMES_MS) {
                cb.sendTakeScreenshotOfWindowError(AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT, interactionId);
                return;
            }
            windowScreenshotAt.put(window, now);
        }
        if (!canTakeScreenshot() || !access()) {
            cb.sendTakeScreenshotOfWindowError(AccessibilityService.ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS, interactionId);
            return;
        }
        Accessibility.Conn c = Accessibility.service().window(window);
        if (c == null) { cb.sendTakeScreenshotOfWindowError(AccessibilityService.ERROR_TAKE_SCREENSHOT_INVALID_WINDOW, interactionId); return; }
        AccessibilityServiceInfo i = getServiceInfo();
        boolean secure = i.isAccessibilityTool() && i.getResolveInfo() != null && i.getResolveInfo().serviceInfo.applicationInfo.isSystemApp();
        long t = Binder.clearCallingIdentity();
        try {
            c.remote.getWindowSurfaceInfo(new android.view.accessibility.IWindowSurfaceInfoCallback.Stub() {
                @Override public void provideWindowSurfaceInfo(int flags, int uid, android.view.SurfaceControl sc) {
                    try {
                        if (!secure && (flags & android.view.WindowManager.LayoutParams.FLAG_SECURE) != 0)
                            cb.sendTakeScreenshotOfWindowError(AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW, interactionId);
                        else if (android.window.ScreenCaptureInternal.captureLayers(new android.window.ScreenCaptureInternal.LayerCaptureArgs.Builder(sc)
                                .setChildrenOnly(false).setUid(uid).build(), l) != 0)
                            cb.sendTakeScreenshotOfWindowError(AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR, interactionId);
                    } catch (RemoteException e) { /* the service times out */ }
                    finally { sc.release(); }
                }
            });
        } finally { Binder.restoreCallingIdentity(t); }
    }

    /** SystemActionPerformer of the broker. */
    public boolean performGlobalAction(int action) {
        long t = Binder.clearCallingIdentity();
        try { return Accessibility.service().actions().performSystemAction(action); } finally { Binder.restoreCallingIdentity(t); }
    }
    public List<AccessibilityNodeInfo.AccessibilityAction> getSystemActions() {
        long t = Binder.clearCallingIdentity();
        try { return Accessibility.service().actions().getSystemActions(); } finally { Binder.restoreCallingIdentity(t); }
    }
    public void sendGesture(int sequence, android.content.pm.ParceledListSlice steps) {}   // deprecated, does nothing there either
    /** The base connection injects no gestures (the UiAutomation injects input itself). */
    public void dispatchGesture(int sequence, android.content.pm.ParceledListSlice steps, int displayId) {}
    public void setOnKeyEventResult(boolean handled, int sequence) {}   // no key events are sent to services (KeyEventDispatcher)
    public boolean isFingerprintGestureDetectionAvailable() { return false; }   // no fingerprint gesture sensor (FEATURE_FINGERPRINT gestures)
    public void setFocusAppearance(int strokeWidth, int color) {}   // only an app's service changes it (AccessibilityServiceConnection)
    /** Window, transition and animator scale together (Settings.Global). */
    public void setAnimationScale(float scale) {
        long t = Binder.clearCallingIdentity();
        try {
            android.content.ContentResolver r = Broker.context.getContentResolver();
            android.provider.Settings.Global.putFloat(r, android.provider.Settings.Global.WINDOW_ANIMATION_SCALE, scale);
            android.provider.Settings.Global.putFloat(r, android.provider.Settings.Global.TRANSITION_ANIMATION_SCALE, scale);
            android.provider.Settings.Global.putFloat(r, android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, scale);
        } finally { Binder.restoreCallingIdentity(t); }
    }
    public void setInstalledAndEnabledServices(List<AccessibilityServiceInfo> infos) {}   // a proxy's (ProxyAccessibilityServiceConnection) only
    public List<AccessibilityServiceInfo> getInstalledAndEnabledServices() { return null; }
    public boolean isAccessibilityButtonAvailable() { return false; }
    public boolean setSoftKeyboardShowMode(int mode) { return false; }
    public int getSoftKeyboardShowMode() { return Accessibility.service().softKeyboardShowMode(); }
    public void setSoftKeyboardCallbackEnabled(boolean enabled) {}
    /**
     * The input methods of InputMethodManagerService (ahl.InputMethods), as AbstractAccessibilityServiceConnection: switch to
     * one, or enable one of the service's own package (AccessibilitySecurityPolicy.canEnableDisableInputMethod).
     */
    public boolean switchToInputMethod(String imeId) {
        int user = android.os.UserHandle.getCallingUserId();
        long t = Binder.clearCallingIdentity();
        try { return com.android.server.inputmethod.InputMethodManagerInternal.get().switchToInputMethod(imeId, -1 /* NOT_A_SUBTYPE_ID */, user); }
        finally { Binder.restoreCallingIdentity(t); }
    }
    public int setInputMethodEnabled(String imeId, boolean enabled) {
        int user = android.os.UserHandle.getCallingUserId();
        long t = Binder.clearCallingIdentity();
        try {
            com.android.server.inputmethod.InputMethodManagerInternal imm = com.android.server.inputmethod.InputMethodManagerInternal.get();
            String pkg = info.getResolveInfo() != null ? info.getResolveInfo().serviceInfo.packageName : null;
            boolean own = false;
            for (android.view.inputmethod.InputMethodInfo i : imm.getInputMethodListAsUser(user))
                if (i.getId().equals(imeId)) own = i.getPackageName().equals(pkg);
            if (!own) throw new SecurityException("The input method is in a different package with the accessibility service");
            return imm.setInputMethodEnabled(imeId, enabled, user) ? android.accessibilityservice.AccessibilityService.SoftKeyboardController.ENABLE_IME_SUCCESS
                    : android.accessibilityservice.AccessibilityService.SoftKeyboardController.ENABLE_IME_FAIL_UNKNOWN;
        } finally { Binder.restoreCallingIdentity(t); }
    }
    public void disableSelf() {}

    /**
     * An app's enabled AccessibilityService (AccessibilityServiceConnection): bound by Accessibility with
     * BIND_ACCESSIBILITY_SERVICE, initialised with its connection id and overlay token once connected; it may disable itself,
     * dispatch gestures (MotionEventInjector, CAPABILITY_CAN_PERFORM_GESTURES), change the focus appearance and the soft
     * keyboard's show mode.
     */
    static final class App extends A11yConnection {
        final ComponentName component;
        boolean softKeyboardCallback;
        App(IAccessibilityServiceClient client, AccessibilityServiceInfo info, int id, ComponentName component) { super(client, info, id); this.component = component; }
        @Override ComponentName component() { return component; }
        @Override public void disableSelf() {
            long t = Binder.clearCallingIdentity();
            try { Accessibility.service().disable(component); } finally { Binder.restoreCallingIdentity(t); }
        }
        @Override public void dispatchGesture(int sequence, android.content.pm.ParceledListSlice steps, int displayId) {
            if ((getServiceInfo().getCapabilities() & AccessibilityServiceInfo.CAPABILITY_CAN_PERFORM_GESTURES) == 0) return;
            long t = Binder.clearCallingIdentity();
            try { Accessibility.service().gestures().inject(steps.getList(), client, sequence, displayId, getServiceInfo().isAccessibilityTool()); }
            finally { Binder.restoreCallingIdentity(t); }
        }
        @Override public void setFocusAppearance(int strokeWidth, int color) { Accessibility.service().setFocusAppearance(strokeWidth, color); }
        /** isAccessibilityButtonAvailableLocked: requested, and SystemUI shows the button */
        @Override public boolean isAccessibilityButtonAvailable() {
            return (getServiceInfo().flags & AccessibilityServiceInfo.FLAG_REQUEST_ACCESSIBILITY_BUTTON) != 0 && Accessibility.service().buttonShown();
        }
        /** AccessibilityUserState.setSoftKeyboardModeLocked: the mode in Settings.Secure, the services told. */
        @Override public boolean setSoftKeyboardShowMode(int mode) {
            long t = Binder.clearCallingIdentity();
            try { return Accessibility.service().setSoftKeyboardShowMode(mode, component); } finally { Binder.restoreCallingIdentity(t); }
        }
        @Override public void setSoftKeyboardCallbackEnabled(boolean enabled) { synchronized (this) { softKeyboardCallback = enabled; } }
        synchronized boolean softKeyboardCallback() { return softKeyboardCallback; }
    }
}
