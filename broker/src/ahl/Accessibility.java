package ahl;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.content.pm.ParceledListSlice;
import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteCallbackList;
import android.os.RemoteException;
import android.view.IWindow;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityManager;
import android.view.accessibility.AccessibilityWindowAttributes;
import android.view.accessibility.AccessibilityWindowInfo;
import android.view.accessibility.IAccessibilityInteractionConnection;
import android.view.accessibility.IAccessibilityManagerClient;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * AccessibilityManagerService ("accessibility"): its UiAutomationManager, AccessibilityUserState and AccessibilityWindowManager.
 * The apps' accessibility services (AccessibilityService, protected by BIND_ACCESSIBILITY_SERVICE) are enabled as there in
 * Settings.Secure ENABLED_ACCESSIBILITY_SERVICES; the enabled and installed ones are bound and get their connection
 * (A11yConnection.App). Accessibility is on while a service is bound, while a UiAutomation is connected with accessibility (no
 * FLAG_DONT_USE_ACCESSIBILITY), as there (AccessibilityUserState.getClientStateLocked), or while the desktop's assistive
 * technology listens (Atspi, in the place of a bound accessibility service); the app windows then register
 * their interaction connections (ViewRootImpl.ensureConnection) and the services' window and node queries go to them.
 * Global actions: AOSP's SystemActionPerformer; gestures: its MotionEventInjector (AhlGestures). No magnification, no touch
 * exploration, no shortcuts or accessibility button.
 */
final class Accessibility extends android.view.accessibility.IAccessibilityManager.Stub {
    private static Accessibility service;
    static synchronized Accessibility service() { if (service == null) service = new Accessibility(); return service; }
    private Accessibility() {
        super(new android.os.PermissionEnforcer() {});   // its enforced methods are not answered here
        // AccessibilityContentObserver: the enabled services; read once now (the user's choice of an earlier session)
        Broker.context.getContentResolver().registerContentObserver(android.provider.Settings.Secure.getUriFor(
                android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES), false, new android.database.ContentObserver(null) {
            @Override public void onChange(boolean self) { handler().post(Accessibility.this::updateServices); }
        });
        if (!enabled().isEmpty()) handler().post(this::updateServices);
    }
    private android.os.Handler handler;
    /** The service's main handler: its thread from the first enabled service on (an app alone needs none). */
    synchronized android.os.Handler handler() {
        if (handler == null) {
            android.os.HandlerThread t = new android.os.HandlerThread("accessibility");
            t.start();
            handler = new android.os.Handler(t.getLooper());
        }
        return handler;
    }
    @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
        try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
    }

    /** A window's interaction connection (AccessibilityWindowManager.RemoteAccessibilityConnection). */
    static final class Conn {
        final int id, uid; final IBinder window, leash; final IAccessibilityInteractionConnection remote; final String pkg; CharSequence title;
        Conn(int id, int uid, IBinder window, IBinder leash, IAccessibilityInteractionConnection remote, String pkg) {
            this.id = id; this.uid = uid; this.window = window; this.leash = leash; this.remote = remote; this.pkg = pkg;
        }
    }
    private final Map<IBinder, Conn> conns = new LinkedHashMap<>();   // by window, in the order of registration
    private int nextId = 1;
    private final RemoteCallbackList<IAccessibilityManagerClient> clients = new RemoteCallbackList<>();
    private A11yConnection ui;   // the UiAutomation with accessibility
    private final Map<android.content.ComponentName, A11yConnection.App> bound = new LinkedHashMap<>();   // mBoundServices
    private final Map<android.content.ComponentName, android.content.ServiceConnection> binding = new LinkedHashMap<>();
    private int nextServiceId = A11yConnection.UI_ID + 1;
    private int focusStrokeWidth = -1, focusColor;   // setFocusAppearance of a service; -1: the framework's defaults
    private android.content.ComponentName softKeyboardRequester;   // mServiceChangingSoftKeyboardMode

    private synchronized List<A11yConnection> connections() {
        List<A11yConnection> l = new ArrayList<>(bound.values());
        if (ui != null) l.add(ui);
        return l;
    }
    private int state() { return !connections().isEmpty() || Atspi.listening() ? AccessibilityManager.STATE_FLAG_ACCESSIBILITY_ENABLED : 0; }
    /** updateRelevantEventsLocked: the services' event types, the cache's critical ones for a service with a cache. */
    private int eventTypes() {
        int t = Atspi.listening() ? AccessibilityEvent.TYPES_ALL_MASK : 0;
        for (A11yConnection c : connections()) {
            t |= c.getServiceInfo().eventTypes;
            if (c.usesCache()) t |= android.view.accessibility.AccessibilityCache.CACHE_CRITICAL_EVENTS_MASK;
        }
        return t;
    }

    // ---- the apps' accessibility services (AccessibilityUserState, AccessibilityServiceConnection)

    /** AccessibilityManagerService.getInstalledAccessibilityServiceList: the services with BIND_ACCESSIBILITY_SERVICE. */
    private List<AccessibilityServiceInfo> installed() {
        List<AccessibilityServiceInfo> l = new ArrayList<>();
        long id = Binder.clearCallingIdentity();
        try {
            for (android.content.pm.ResolveInfo r : Broker.context.getPackageManager().queryIntentServices(
                    new android.content.Intent(android.accessibilityservice.AccessibilityService.SERVICE_INTERFACE),
                    android.content.pm.PackageManager.GET_META_DATA | android.content.pm.PackageManager.MATCH_DIRECT_BOOT_AWARE
                            | android.content.pm.PackageManager.MATCH_DIRECT_BOOT_UNAWARE)) {
                if (!android.Manifest.permission.BIND_ACCESSIBILITY_SERVICE.equals(r.serviceInfo.permission)) {   // canRegisterService
                    D.log("broker: accessibility service " + r.serviceInfo.packageName + "/" + r.serviceInfo.name + " skipped: not protected by BIND_ACCESSIBILITY_SERVICE");
                    continue;
                }
                try { l.add(new AccessibilityServiceInfo(r, Broker.context)); }
                catch (org.xmlpull.v1.XmlPullParserException | java.io.IOException e) { D.log("broker: accessibility service " + r.serviceInfo.name + ": " + e); }
            }
        } finally { Binder.restoreCallingIdentity(id); }
        return l;
    }
    private static java.util.Set<android.content.ComponentName> enabled() {
        java.util.Set<android.content.ComponentName> s = new java.util.LinkedHashSet<>();
        long id = Binder.clearCallingIdentity();
        try {
            String v = android.provider.Settings.Secure.getString(Broker.context.getContentResolver(), android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (v != null) for (String n : v.split(":")) { android.content.ComponentName c = android.content.ComponentName.unflattenFromString(n); if (c != null) s.add(c); }
        } finally { Binder.restoreCallingIdentity(id); }
        return s;
    }
    /** updateServicesLocked: bind the enabled and installed services, unbind the others. */
    private void updateServices() {
        java.util.Set<android.content.ComponentName> on = enabled();
        Map<android.content.ComponentName, AccessibilityServiceInfo> want = new LinkedHashMap<>();
        for (AccessibilityServiceInfo i : installed()) if (on.contains(i.getComponentName())) want.put(i.getComponentName(), i);
        List<android.content.ServiceConnection> unbind = new ArrayList<>();
        synchronized (this) {
            for (android.content.ComponentName c : new ArrayList<>(binding.keySet())) if (!want.containsKey(c)) {
                unbind.add(binding.remove(c));
                bound.remove(c);
                if (c.equals(softKeyboardRequester)) handler().post(() -> setSoftKeyboardShowMode(android.accessibilityservice.AccessibilityService.SHOW_MODE_AUTO, null));
            }
        }
        for (android.content.ServiceConnection s : unbind) Broker.context.unbindService(s);
        for (AccessibilityServiceInfo i : want.values()) synchronized (this) { if (!binding.containsKey(i.getComponentName())) bind(i); }
        updateEnabledSetting();
        changed(!unbind.isEmpty());
    }
    /** bindLocked; onServiceConnected: the client, its init (initializeService) with the connection id and overlay token. */
    private void bind(AccessibilityServiceInfo info) {
        android.content.ComponentName name = info.getComponentName();
        int sid = nextServiceId++;
        android.content.ServiceConnection sc = new android.content.ServiceConnection() {
            @Override public void onServiceConnected(android.content.ComponentName n, IBinder b) {
                android.accessibilityservice.IAccessibilityServiceClient c = android.accessibilityservice.IAccessibilityServiceClient.Stub.asInterface(b);
                A11yConnection.App a = new A11yConnection.App(c, info, sid, name);
                synchronized (Accessibility.this) { if (binding.get(name) != this) return; bound.put(name, a); }
                changed(true);
                try { c.init(a, sid, a.overlayToken); D.log("broker: accessibility service " + name.flattenToShortString() + " connected"); }
                catch (RemoteException e) { serviceGone(name, this); }
            }
            @Override public void onServiceDisconnected(android.content.ComponentName n) { serviceGone(name, this); }   // binderDied: bound again when it restarts
        };
        binding.put(name, sc);
        long id = Binder.clearCallingIdentity();
        try {
            if (!Broker.context.bindService(new android.content.Intent().setComponent(name), android.content.Context.BIND_AUTO_CREATE
                    | android.content.Context.BIND_FOREGROUND_SERVICE_WHILE_AWAKE | android.content.Context.BIND_ALLOW_BACKGROUND_ACTIVITY_STARTS
                    | android.content.Context.BIND_INCLUDE_CAPABILITIES, handler()::post, sc)) {
                binding.remove(name);
                D.log("broker: accessibility service " + name.flattenToShortString() + " not bound");
            }
        } finally { Binder.restoreCallingIdentity(id); }
    }
    private void serviceGone(android.content.ComponentName name, android.content.ServiceConnection sc) {
        synchronized (this) { if (binding.get(name) != sc) return; bound.remove(name); }
        changed(true);
    }
    /** AccessibilityServiceConnection.disableSelf: out of ENABLED_ACCESSIBILITY_SERVICES (which unbinds it). */
    void disable(android.content.ComponentName name) {
        java.util.Set<android.content.ComponentName> s = enabled();
        if (!s.remove(name)) return;
        StringBuilder b = new StringBuilder();
        for (android.content.ComponentName c : s) b.append(b.length() > 0 ? ":" : "").append(c.flattenToShortString());
        android.provider.Settings.Secure.putString(Broker.context.getContentResolver(), android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, b.toString());
    }
    /** updateAccessibilityEnabledSettingLocked: ACCESSIBILITY_ENABLED is 1 while a service is bound or binding. */
    private void updateEnabledSetting() {
        boolean on;
        synchronized (this) { on = !binding.isEmpty(); }
        android.content.ContentResolver r = Broker.context.getContentResolver();
        if (android.provider.Settings.Secure.getInt(r, android.provider.Settings.Secure.ACCESSIBILITY_ENABLED, 0) != (on ? 1 : 0))
            android.provider.Settings.Secure.putInt(r, android.provider.Settings.Secure.ACCESSIBILITY_ENABLED, on ? 1 : 0);
    }

    /** AccessibilityUserState.setFocusAppearanceLocked, then onClientChangeLocked: the clients draw the focus so. */
    void setFocusAppearance(int strokeWidth, int color) {
        synchronized (this) {
            if (focusStrokeWidth == strokeWidth && focusColor == color) return;
            focusStrokeWidth = strokeWidth; focusColor = color;
        }
        synchronized (clients) {
            for (int i = clients.beginBroadcast() - 1; i >= 0; i--) {
                try { clients.getBroadcastItem(i).setFocusAppearance(strokeWidth, color); } catch (RemoteException e) { }
            }
            clients.finishBroadcast();
        }
    }
    /** AccessibilityUserState.getSoftKeyboardShowModeLocked */
    int softKeyboardShowMode() {
        long id = Binder.clearCallingIdentity();
        try { return android.provider.Settings.Secure.getInt(Broker.context.getContentResolver(), android.provider.Settings.Secure.ACCESSIBILITY_SOFT_KEYBOARD_MODE, 0)
                & android.accessibilityservice.AccessibilityService.SHOW_MODE_MASK; }
        finally { Binder.restoreCallingIdentity(id); }
    }
    /**
     * AccessibilityUserState.setSoftKeyboardModeLocked: AUTO, HIDDEN or IGNORE_HARD_KEYBOARD (which shows the soft keyboard
     * with a hard one: SHOW_IME_WITH_HARD_KEYBOARD, the user's value kept); the mode in Settings.Secure, the bound services
     * with the callback told. Back to AUTO when the requesting service goes.
     */
    synchronized boolean setSoftKeyboardShowMode(int mode, android.content.ComponentName requester) {
        if (mode != android.accessibilityservice.AccessibilityService.SHOW_MODE_AUTO && mode != android.accessibilityservice.AccessibilityService.SHOW_MODE_HIDDEN
                && mode != android.accessibilityservice.AccessibilityService.SHOW_MODE_IGNORE_HARD_KEYBOARD) return false;
        int old = softKeyboardShowMode();
        if (old == mode) return true;
        android.content.ContentResolver r = Broker.context.getContentResolver();
        String hard = android.provider.Settings.Secure.SHOW_IME_WITH_HARD_KEYBOARD;
        int v = android.provider.Settings.Secure.getInt(r, android.provider.Settings.Secure.ACCESSIBILITY_SOFT_KEYBOARD_MODE, 0);
        if (mode == android.accessibilityservice.AccessibilityService.SHOW_MODE_IGNORE_HARD_KEYBOARD) {
            if ((v & android.accessibilityservice.AccessibilityService.SHOW_MODE_HARD_KEYBOARD_OVERRIDDEN) != 0) return false;   // hasUserOverriddenHardKeyboardSetting
            v = android.provider.Settings.Secure.getInt(r, hard, 0) != 0 ? v | android.accessibilityservice.AccessibilityService.SHOW_MODE_HARD_KEYBOARD_ORIGINAL_VALUE
                    : v & ~android.accessibilityservice.AccessibilityService.SHOW_MODE_HARD_KEYBOARD_ORIGINAL_VALUE;
            android.provider.Settings.Secure.putInt(r, hard, 1);
        } else if (old == android.accessibilityservice.AccessibilityService.SHOW_MODE_IGNORE_HARD_KEYBOARD) {
            android.provider.Settings.Secure.putInt(r, hard, (v & android.accessibilityservice.AccessibilityService.SHOW_MODE_HARD_KEYBOARD_ORIGINAL_VALUE) != 0 ? 1 : 0);
        }
        android.provider.Settings.Secure.putInt(r, android.provider.Settings.Secure.ACCESSIBILITY_SOFT_KEYBOARD_MODE,
                (v & ~android.accessibilityservice.AccessibilityService.SHOW_MODE_MASK) | mode);
        softKeyboardRequester = requester;
        for (A11yConnection.App a : bound.values()) if (a.softKeyboardCallback()) {
            try { a.client.onSoftKeyboardShowModeChanged(mode); } catch (RemoteException e) { }
        }
        return true;
    }

    private com.android.server.accessibility.SystemActionPerformer actions;
    private com.android.server.accessibility.AhlGestures gestures;
    /** AOSP's SystemActionPerformer: back, home, recents, notifications ... as on Android (key events, the status bar);
     *  the power menu and the screen lock are the desktop session's. */
    synchronized com.android.server.accessibility.SystemActionPerformer actions() {
        if (actions == null) actions = com.android.server.accessibility.AhlSystemActions.create(Broker.context,
                new com.android.server.wm.AhlGlobalActions(new com.android.server.wm.AhlGlobalActions.Host() {
                    public void showPowerMenu() { desktop("org.kde.LogoutPrompt", "/LogoutPrompt", "org.kde.LogoutPrompt", "promptAll",
                            "org.gnome.SessionManager", "/org/gnome/SessionManager", "org.gnome.SessionManager", "Shutdown"); }
                    public void lock() { desktop("org.freedesktop.ScreenSaver", "/org/freedesktop/ScreenSaver", "org.freedesktop.ScreenSaver", "Lock"); }
                }));
        return actions;
    }
    /** The first of the desktop's services (session bus: name, path, interface, method; four each) that answers. */
    private static void desktop(String... calls) {
        for (int i = 0; i < calls.length; i += 4) {
            try { Dbus.session().call(calls[i], calls[i + 1], calls[i + 2], calls[i + 3], ""); return; }
            catch (Dbus.Error e) { D.log("broker: accessibility global action: " + calls[i] + " " + e.getMessage()); }
        }
    }
    /** MotionEventInjector's touch events to the window under them (InputManagerService.injectInputEvent of the system). */
    synchronized com.android.server.accessibility.AhlGestures gestures() {
        if (gestures == null) gestures = new com.android.server.accessibility.AhlGestures(handler().getLooper(), e -> {
            long id = Binder.clearCallingIdentity();
            try { ((Input) Broker.service("input")).injectInputEvent(e, 0); }
            catch (RuntimeException x) { D.log("broker: accessibility gesture: " + x); }
            finally { Binder.restoreCallingIdentity(id); e.recycle(); }
        });
        return gestures;
    }

    /**
     * UiAutomationManager.registerUiTestAutomationServiceLocked, called by the shell's UiAutomationConnection (Instrument.Ui)
     * when a test connects with accessibility: the connection for the test's client, which gets it with init.
     */
    public void registerUiTestAutomationService(IBinder owner, android.accessibilityservice.IAccessibilityServiceClient client,
            AccessibilityServiceInfo info, int userId, int flags) throws RemoteException {
        int app = android.os.UserHandle.getAppId(Binder.getCallingUid());
        if (app != android.os.Process.SHELL_UID && app != android.os.Process.ROOT_UID) throw new SecurityException("Only the shell registers a UiAutomation");
        A11yConnection a = new A11yConnection(client, info, A11yConnection.UI_ID);
        // mUiAutomationServiceOwnerDeathRecipient: the shell's connection (`am instrument`) ends, killed or not, and its
        // UiAutomation goes with it, even when the test's process lives on or is ended later
        try { owner.linkToDeath(() -> gone(a), 0); } catch (RemoteException e) { D.log("broker: UiAutomation owner already gone"); return; }
        synchronized (this) {
            if (ui != null) throw new IllegalStateException("UiAutomationService " + ui.client + "already registered!");
            ui = a;
        }
        client.asBinder().linkToDeath(() -> gone(a), 0);
        client.init(a, A11yConnection.UI_ID, a.overlayToken);
        changed();
    }
    public void unregisterUiTestAutomationService(android.accessibilityservice.IAccessibilityServiceClient client) {
        A11yConnection a;
        synchronized (this) { a = ui; }
        if (a != null && a.client.asBinder() == client.asBinder()) gone(a);
    }
    private void gone(A11yConnection a) { synchronized (this) { if (ui != a) return; ui = null; } changed(); }

    /** onUserStateChangedLocked: the clients' state and relevant event types. */
    void changed() { changed(false); }
    /** ... and with services true: the bound services changed (notifyClientsOfServicesStateChange), with the ui timeout. */
    private void changed(boolean services) {
        int s = state(), t = eventTypes();
        long timeout = services ? getRecommendedTimeoutMillis() : 0;
        D.log("broker: accessibility " + (s != 0 ? "on" : "off"));
        synchronized (clients) {
            for (int i = clients.beginBroadcast() - 1; i >= 0; i--) {
                try {
                    clients.getBroadcastItem(i).setState(s); clients.getBroadcastItem(i).setRelevantEventTypes(t);
                    if (services) clients.getBroadcastItem(i).notifyServicesStateChanged(timeout);
                } catch (RemoteException e) { }
            }
            clients.finishBroadcast();
        }
    }

    public long addClient(IAccessibilityManagerClient c, int userId) {
        Atspi.start();   // the desktop's assistive technology (AT-SPI), from the first client on
        clients.register(c);
        return ((long) state() << 32) | (eventTypes() & 0xffffffffL);   // IntPair.of(state, relevant event types)
    }
    public boolean removeClient(IAccessibilityManagerClient c, int userId) { return clients.unregister(c); }
    public ParceledListSlice<AccessibilityServiceInfo> getInstalledAccessibilityServiceList(int userId) { return new ParceledListSlice<>(installed()); }
    /** The bound services of that feedback type (not the UiAutomation's). */
    public List<AccessibilityServiceInfo> getEnabledAccessibilityServiceList(int feedbackType, int userId) {
        List<AccessibilityServiceInfo> l = new ArrayList<>();
        synchronized (this) {
            for (A11yConnection.App a : bound.values())
                if ((a.getServiceInfo().feedbackType & feedbackType) != 0 || feedbackType == AccessibilityServiceInfo.FEEDBACK_ALL_MASK) l.add(a.getServiceInfo());
        }
        return l;
    }
    /** AccessibilityUserState's ui timeouts from Settings.Secure (default 0), as IntPair(interactive, non-interactive) */
    public long getRecommendedTimeoutMillis() {
        long id = Binder.clearCallingIdentity();
        try {
            android.content.ContentResolver r = Broker.context.getContentResolver();
            return com.android.internal.util.IntPair.of(android.provider.Settings.Secure.getInt(r, android.provider.Settings.Secure.ACCESSIBILITY_INTERACTIVE_UI_TIMEOUT_MS, 0),
                    android.provider.Settings.Secure.getInt(r, android.provider.Settings.Secure.ACCESSIBILITY_NON_INTERACTIVE_UI_TIMEOUT_MS, 0));
        } finally { Binder.restoreCallingIdentity(id); }
    }
    /** AccessibilityUserState's defaults from the framework resources (nobody changes them here). */
    public synchronized int getFocusStrokeWidth() { return focusStrokeWidth >= 0 ? focusStrokeWidth : android.content.res.Resources.getSystem().getDimensionPixelSize(com.android.internal.R.dimen.accessibility_focus_highlight_stroke_width); }
    public synchronized int getFocusColor() { return focusStrokeWidth >= 0 ? focusColor : android.content.res.Resources.getSystem().getColor(com.android.internal.R.color.accessibility_focus_highlight_color, null); }
    /** onInterrupt of the bound services (feedback only: speech stops) */
    public void interrupt(int userId) {
        List<A11yConnection.App> l;
        synchronized (this) { l = new ArrayList<>(bound.values()); }
        for (A11yConnection.App a : l) { try { a.client.onInterrupt(); } catch (RemoteException e) { } }
    }
    public List<String> getAccessibilityShortcutTargets(int type, int userId) { return new ArrayList<>(); }
    /** CaptioningManagerImpl: Settings.Secure ODI_CAPTIONS_VOLUME_UI_ENABLED, default off */
    public boolean isSystemAudioCaptioningUiEnabled(int userId) {
        long id = Binder.clearCallingIdentity();
        try { return android.provider.Settings.Secure.getInt(Broker.context.getContentResolver(), android.provider.Settings.Secure.ODI_CAPTIONS_VOLUME_UI_ENABLED, 0) == 1; }
        finally { Binder.restoreCallingIdentity(id); }
    }
    public void associateEmbeddedHierarchy(IBinder host, IBinder embedded) {}   // one window list without embedding
    public void disassociateEmbeddedHierarchy(IBinder token) {}

    /** To the bound services and the UiAutomation (notifyAccessibilityServicesDelayedLocked, UiAutomationManager). */
    public void sendAccessibilityEvent(android.view.accessibility.AccessibilityEvent e, int userId) {
        for (A11yConnection a : connections()) a.event(e);
        Atspi.event(e);
    }

    public int addAccessibilityInteractionConnection(IWindow window, IBinder leash, IAccessibilityInteractionConnection c, String pkg, int userId) {
        IBinder w = window.asBinder();
        synchronized (this) {
            Conn n = new Conn(nextId++, Binder.getCallingUid(), w, leash, c, pkg);
            try { w.linkToDeath(() -> { synchronized (this) { conns.remove(w); } Atspi.gone(n); }, 0); }
            catch (RemoteException e) { return AccessibilityWindowInfo.UNDEFINED_WINDOW_ID; }
            conns.put(w, n);
            Atspi.window(n);
            return n.id;
        }
    }
    public synchronized void removeAccessibilityInteractionConnection(IWindow window) {
        Conn n = conns.get(window.asBinder());
        if (n != null && n.uid == Binder.getCallingUid()) { conns.remove(window.asBinder()); Atspi.gone(n); }
    }
    public synchronized void setAccessibilityWindowAttributes(int displayId, int windowId, int userId, AccessibilityWindowAttributes a) {
        for (Conn n : conns.values()) if (n.id == windowId && n.uid == Binder.getCallingUid()) n.title = a.getWindowTitle();
    }

    /**
     * The window of an id; ACTIVE_WINDOW_ID: the active window, on Android the focused one (WindowManagerService). Here the
     * desktop's keyboard focus names the app (WlFocus), its focusable window registered last counts (Windows.focusable: not
     * a windowless one, as our header, Caption, which WMShell draws on Android); without one, the focusable
     * window registered last.
     */
    synchronized Conn window(int id) {
        Conn last = null, focused = null;
        for (Conn n : conns.values()) {
            if (n.id == id) return n;
            if (!Windows.focusable(n.window)) continue;
            last = n;
            if (n.uid == WlFocus.focusedUid) focused = n;
        }
        return id != AccessibilityWindowInfo.ACTIVE_WINDOW_ID ? null : focused != null ? focused : last;
    }

    /** AccessibilityWindowManager's list: the windows with a connection, the one registered last on top (the desktop does
     *  not tell the stacking order nor where a window is, xdg-shell). */
    /** AccessibilityWindowManager.getWindowIdLocked: the window whose connection came with that leash token. */
    synchronized int windowOfLeash(IBinder token) {
        for (Conn n : conns.values()) if (n.leash != null && n.leash == token) return n.id;
        return AccessibilityWindowInfo.UNDEFINED_WINDOW_ID;
    }

    synchronized List<AccessibilityWindowInfo> windows(int connectionId) {
        Conn active = window(AccessibilityWindowInfo.ACTIVE_WINDOW_ID);
        List<AccessibilityWindowInfo> l = new ArrayList<>();
        int layer = 0;
        for (Conn n : conns.values()) {
            AccessibilityWindowInfo w = AccessibilityWindowInfo.obtain();
            w.setId(n.id); w.setType(AccessibilityWindowInfo.TYPE_APPLICATION); w.setLayer(++layer);
            w.setDisplayId(android.view.Display.DEFAULT_DISPLAY); w.setTitle(n.title);
            w.setActive(n == active); w.setFocused(n == active); w.setConnectionId(connectionId);
            l.add(0, w);
        }
        return l;
    }
}
