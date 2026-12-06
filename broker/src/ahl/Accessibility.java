package ahl;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.content.pm.ParceledListSlice;
import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteCallbackList;
import android.os.RemoteException;
import android.view.IWindow;
import android.view.InputEvent;
import android.view.MotionEvent;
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
 * Global actions: AOSP's SystemActionPerformer; gestures: its MotionEventInjector (AhlGestures). Touch exploration is
 * the state of the clients and the setting as there; there is no TouchExplorer (AccessibilityInputFilter) that turns touches
 * into hover events, and no magnification.
 */
final class Accessibility extends android.view.accessibility.IAccessibilityManager.Stub {
    private static Accessibility service;
    static synchronized Accessibility service() { if (service == null) service = new Accessibility(); return service; }
    private Accessibility() {
        super(new android.os.PermissionEnforcer() {});   // its enforced methods are not answered here
        // AccessibilityContentObserver: the enabled services; read once now (the user's choice of an earlier session)
        android.content.ContentResolver r = Broker.context.getContentResolver();
        r.registerContentObserver(android.provider.Settings.Secure.getUriFor(
                android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES), false, new android.database.ContentObserver(null) {
            @Override public void onChange(boolean self) { handler().post(Accessibility.this::updateServices); }
        });
        // the settings of the clients' state (high text contrast, audio description, touch exploration) and of the
        // recommended timeouts, which the clients hear of (onUserStateChangedLocked, scheduleNotifyClientsOfServicesStateChangeLocked)
        android.database.ContentObserver state = new android.database.ContentObserver(null) {
            @Override public void onChange(boolean self) { changed(); }
        }, timeouts = new android.database.ContentObserver(null) {
            @Override public void onChange(boolean self) { changed(true); }
        };
        for (String n : new String[] { android.provider.Settings.Secure.TOUCH_EXPLORATION_ENABLED, android.provider.Settings.Secure.ACCESSIBILITY_HIGH_TEXT_CONTRAST_ENABLED,
                android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_AUDIO_DESCRIPTION_BY_DEFAULT })
            r.registerContentObserver(android.provider.Settings.Secure.getUriFor(n), false, state);
        for (String n : new String[] { android.provider.Settings.Secure.ACCESSIBILITY_INTERACTIVE_UI_TIMEOUT_MS, android.provider.Settings.Secure.ACCESSIBILITY_NON_INTERACTIVE_UI_TIMEOUT_MS })
            r.registerContentObserver(android.provider.Settings.Secure.getUriFor(n), false, timeouts);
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
    /**
     * AccessibilityUserState.getClientStateLocked: accessibility on, touch exploration (with double tap and multi-finger
     * gestures) while it is on, high text contrast and audio description from their settings.
     */
    private int state() {
        boolean on = !connections().isEmpty() || Atspi.listening();
        int s = on ? AccessibilityManager.STATE_FLAG_ACCESSIBILITY_ENABLED : 0;
        if (on && touchExploration()) s |= AccessibilityManager.STATE_FLAG_TOUCH_EXPLORATION_ENABLED
                | AccessibilityManager.STATE_FLAG_DISPATCH_DOUBLE_TAP | AccessibilityManager.STATE_FLAG_REQUEST_MULTI_FINGER_GESTURES;
        if (secureInt(android.provider.Settings.Secure.ACCESSIBILITY_HIGH_TEXT_CONTRAST_ENABLED) == 1) s |= AccessibilityManager.STATE_FLAG_HIGH_TEXT_CONTRAST_ENABLED;
        if (secureInt(android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_AUDIO_DESCRIPTION_BY_DEFAULT) == 1)
            s |= AccessibilityManager.STATE_FLAG_AUDIO_DESCRIPTION_BY_DEFAULT_ENABLED;
        return s;
    }
    private static int secureInt(String name) {
        long id = Binder.clearCallingIdentity();
        try { return android.provider.Settings.Secure.getInt(Broker.context.getContentResolver(), name, 0); }
        finally { Binder.restoreCallingIdentity(id); }
    }
    /**
     * updateTouchExplorationLocked: on while the UiAutomation or a bound service that may (CAPABILITY_CAN_REQUEST_TOUCH_EXPLORATION;
     * services of targetSdk 17 and older only from the user's granted list, which nobody fills here) requests it
     * (FLAG_REQUEST_TOUCH_EXPLORATION_MODE); kept in Settings.Secure TOUCH_EXPLORATION_ENABLED as there.
     */
    private boolean touchExploration() {
        for (A11yConnection c : connections()) {
            AccessibilityServiceInfo i = c.getServiceInfo();
            if ((i.flags & AccessibilityServiceInfo.FLAG_REQUEST_TOUCH_EXPLORATION_MODE) == 0) continue;
            if (c.component() == null) return true;   // the UiAutomation (UiAutomationManager.isTouchExplorationEnabledLocked)
            if (i.getResolveInfo().serviceInfo.applicationInfo.targetSdkVersion > android.os.Build.VERSION_CODES.JELLY_BEAN_MR1
                    && (i.getCapabilities() & AccessibilityServiceInfo.CAPABILITY_CAN_REQUEST_TOUCH_EXPLORATION) != 0) return true;
        }
        return false;
    }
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
                if ((r.serviceInfo.flags & android.content.pm.ServiceInfo.FLAG_EXTERNAL_SERVICE) != 0) continue;
                if (Broker.context.getSystemService(android.app.AppOpsManager.class).noteOpNoThrow(android.app.AppOpsManager.OPSTR_BIND_ACCESSIBILITY_SERVICE,
                        r.serviceInfo.applicationInfo.uid, r.serviceInfo.packageName, null, null) != android.app.AppOpsManager.MODE_ALLOWED) {
                    D.log("broker: accessibility service " + r.serviceInfo.packageName + "/" + r.serviceInfo.name + " skipped: disallowed by AppOps");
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
        List<A11yConnection.App> gone = new ArrayList<>();
        synchronized (this) {
            for (android.content.ComponentName c : new ArrayList<>(binding.keySet())) if (!want.containsKey(c)) {
                unbind.add(binding.remove(c));
                A11yConnection.App a = bound.remove(c);
                if (a != null) gone.add(a);
                if (c.equals(softKeyboardRequester)) handler().post(() -> setSoftKeyboardShowMode(android.accessibilityservice.AccessibilityService.SHOW_MODE_AUTO, null));
            }
        }
        for (android.content.ServiceConnection s : unbind) Broker.context.unbindService(s);
        for (A11yConnection.App a : gone) removeShortcutTargets(a);
        for (AccessibilityServiceInfo i : want.values()) synchronized (this) { if (!binding.containsKey(i.getComponentName())) bind(i); }
        updateEnabledSetting();
        changed(!unbind.isEmpty());
    }
    /**
     * removeShortcutTargetForUnboundServiceLocked: an unbound service that requests the accessibility button (targetSdk
     * above Q) is no target of the shortcuts any more.
     */
    private static void removeShortcutTargets(A11yConnection.App a) {
        AccessibilityServiceInfo i = a.getServiceInfo();
        if ((i.flags & AccessibilityServiceInfo.FLAG_REQUEST_ACCESSIBILITY_BUTTON) == 0
                || i.getResolveInfo().serviceInfo.applicationInfo.targetSdkVersion <= android.os.Build.VERSION_CODES.Q) return;
        long t = Binder.clearCallingIdentity();
        try {
            for (int type : new int[] { com.android.internal.accessibility.common.ShortcutConstants.UserShortcutType.HARDWARE,
                    com.android.internal.accessibility.common.ShortcutConstants.UserShortcutType.SOFTWARE,
                    com.android.internal.accessibility.common.ShortcutConstants.UserShortcutType.QUICK_SETTINGS,
                    com.android.internal.accessibility.common.ShortcutConstants.UserShortcutType.GESTURE,
                    com.android.internal.accessibility.common.ShortcutConstants.UserShortcutType.KEY_GESTURE })
                com.android.internal.accessibility.util.ShortcutUtils.optOutValueFromSettings(Broker.context, type, a.component.flattenToString());
        } finally { Binder.restoreCallingIdentity(t); }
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
    /**
     * performAccessibilityShortcutInternal (on the service's thread): the shortcut's target, the given one if it is among the
     * targets, else the only one (several: SystemUI's choice, not here). An activity target (ACCESSIBILITY_SHORTCUT_TARGET)
     * is started; a service is turned on or off, or, when it requests the accessibility button, told of the click. The
     * framework's own targets (magnification, color inversion ...) are not here.
     */
    public void performAccessibilityShortcut(int displayId, int type, String target) {
        enforce(android.Manifest.permission.MANAGE_ACCESSIBILITY);
        handler().post(() -> shortcut(displayId, type, target));
    }
    private void shortcut(int displayId, int type, String target) {
        {
            List<String> l = getShortcutTargets(type);
            if (l.isEmpty()) return;
            String t = target != null && l.contains(target) ? target : l.size() == 1 ? l.get(0) : null;
            android.content.ComponentName c = t == null ? null : android.content.ComponentName.unflattenFromString(t);
            if (c == null) { D.log("broker: accessibility shortcut: no single target " + l); return; }
            for (android.content.pm.ResolveInfo r : Broker.context.getPackageManager().queryIntentActivities(new android.content.Intent(android.content.Intent.ACTION_MAIN)
                    .addCategory(android.content.Intent.CATEGORY_ACCESSIBILITY_SHORTCUT_TARGET), android.content.pm.PackageManager.GET_META_DATA)) {
                if (!c.equals(r.activityInfo.getComponentName())) continue;
                Am.startActivityAs(android.os.Process.SYSTEM_UID, -1, "android", new android.content.Intent().setComponent(c)
                        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK | android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK), null);   // launchShortcutTargetActivity
                return;
            }
            AccessibilityServiceInfo info = null;
            for (AccessibilityServiceInfo i : installed()) if (c.equals(i.getComponentName())) info = i;
            if (info == null) { D.log("broker: accessibility shortcut: no target " + c); return; }
            A11yConnection.App a;
            synchronized (this) { a = bound.get(c); }
            int sdk = info.getResolveInfo().serviceInfo.applicationInfo.targetSdkVersion;
            boolean button = (info.flags & AccessibilityServiceInfo.FLAG_REQUEST_ACCESSIBILITY_BUTTON) != 0;
            int hardware = com.android.internal.accessibility.common.ShortcutConstants.UserShortcutType.HARDWARE;
            if (sdk <= android.os.Build.VERSION_CODES.Q && type == hardware || sdk > android.os.Build.VERSION_CODES.Q && !button) {
                if (a == null) setEnabled(c, true); else disable(c);
            } else if (type == hardware && !enabled().contains(c)) setEnabled(c, true);
            else if (a != null && (a.getServiceInfo().flags & AccessibilityServiceInfo.FLAG_REQUEST_ACCESSIBILITY_BUTTON) != 0) {
                try { a.client.onAccessibilityButtonClicked(displayId); } catch (RemoteException e) { }
            }
        }
    }

    // ---- SystemUI's calls (the accessibility button, quick settings tiles); there is no SystemUI here, the callers hold
    // STATUS_BAR_SERVICE (tests with the shell's permissions)

    private boolean buttonShown;   // mIsAccessibilityButtonShown
    synchronized boolean buttonShown() { return buttonShown; }
    /** the button's click: its assigned target, else the shortcut's (performAccessibilityShortcutInternal) */
    public void notifyAccessibilityButtonClicked(int displayId, String target) {
        enforce(android.Manifest.permission.STATUS_BAR_SERVICE);
        handler().post(() -> shortcut(displayId, com.android.internal.accessibility.common.ShortcutConstants.UserShortcutType.SOFTWARE, target));
    }
    /** a long click opens SystemUI's choice of the targets: none here */
    public void notifyAccessibilityButtonLongClicked(int displayId) { enforce(android.Manifest.permission.STATUS_BAR_SERVICE); }
    /** notifyAccessibilityButtonVisibilityChangedLocked: the services that request the button hear of it */
    public void notifyAccessibilityButtonVisibilityChanged(boolean shown) {
        enforce(android.Manifest.permission.STATUS_BAR_SERVICE);
        List<A11yConnection.App> l;
        synchronized (this) { buttonShown = shown; l = new ArrayList<>(bound.values()); }
        for (A11yConnection.App a : l) if ((a.getServiceInfo().flags & AccessibilityServiceInfo.FLAG_REQUEST_ACCESSIBILITY_BUTTON) != 0) {
            try { a.client.onAccessibilityButtonAvailabilityChanged(shown); } catch (RemoteException e) { }
        }
    }
    private final List<android.content.ComponentName> tiles = new ArrayList<>();
    /** the quick settings tiles SystemUI shows (kept as there; the shortcuts of their features are SystemUI's) */
    public void notifyQuickSettingsTilesChanged(int userId, List<android.content.ComponentName> l) {
        enforce(android.Manifest.permission.STATUS_BAR_SERVICE); enforce(android.Manifest.permission.MANAGE_ACCESSIBILITY);
        synchronized (tiles) { tiles.clear(); tiles.addAll(l); }
    }
    /** getA11yFeatureToTileMapInternal: the services and shortcut activities with a tile (the framework's own features'
     *  tiles are SystemUI's and not here) */
    public android.os.Bundle getA11yFeatureToTileMap(int userId) {
        enforce(android.Manifest.permission.MANAGE_ACCESSIBILITY);
        android.os.Bundle b = new android.os.Bundle();
        long t = Binder.clearCallingIdentity();
        try {
            for (AccessibilityServiceInfo i : installed()) if (i.getTileServiceName() != null)
                b.putParcelable(i.getComponentName().flattenToString(), new android.content.ComponentName(i.getComponentName().getPackageName(), i.getTileServiceName()));
        } finally { Binder.restoreCallingIdentity(t); }
        return b;
    }
    private final RemoteCallbackList<android.view.accessibility.IUserInitializationCompleteCallback> initialized = new RemoteCallbackList<>();
    /** the service is initialised for user 0 from its start on: told at once (with notifyQsTileChangedAfterUserInitialization) */
    public void registerUserInitializationCompleteCallback(android.view.accessibility.IUserInitializationCompleteCallback c) {
        initialized.register(c);
        if (com.android.server.accessibility.Flags.notifyQsTileChangedAfterUserInitialization()) { try { c.onUserInitializationComplete(0); } catch (RemoteException e) { } }
    }
    public void unregisterUserInitializationCompleteCallback(android.view.accessibility.IUserInitializationCompleteCallback c) { initialized.unregister(c); }
    /** the shortcuts' settings of the targets, for each type given (ShortcutUtils) */
    public void enableShortcutsForTargets(boolean enable, int types, List<String> targets, int userId) {
        enforce(android.Manifest.permission.MANAGE_ACCESSIBILITY);
        long t = Binder.clearCallingIdentity();
        try {
            for (int type : com.android.internal.accessibility.common.ShortcutConstants.USER_SHORTCUT_TYPES) {
                if ((types & type) == 0) continue;
                for (String n : targets) {
                    if (enable) com.android.internal.accessibility.util.ShortcutUtils.optInValueToSettings(Broker.context, type, n);
                    else com.android.internal.accessibility.util.ShortcutUtils.optOutValueFromSettings(Broker.context, type, n);
                }
            }
        } finally { Binder.restoreCallingIdentity(t); }
    }

    /** the warning before turning a service on: not for one that is on or a shortcut's target already */
    public boolean isAccessibilityServiceWarningRequired(AccessibilityServiceInfo info) {
        enforce(android.Manifest.permission.MANAGE_ACCESSIBILITY);
        if (info == null) return true;
        android.content.ComponentName c = info.getComponentName();
        if (enabled().contains(c)) return false;
        for (int type : com.android.internal.accessibility.common.ShortcutConstants.USER_SHORTCUT_TYPES)
            if (getShortcutTargets(type).contains(c.flattenToString())) return false;
        return true;
    }
    /** DevicePolicyManager.getPermittedAccessibilityServices: no device or profile owner limits them here (null: all) */
    public boolean isAccessibilityTargetAllowed(String pkg, int uid, int userId) { return true; }
    /** only for a target that is not allowed: none */
    public boolean sendRestrictedDialogIntent(String pkg, int uid, int userId) { return false; }
    /** FingerprintGestureDispatcher: only with a fingerprint sensor that reports gestures (none: false) */
    public boolean sendFingerprintGesture(int keyCode) {
        if (android.os.UserHandle.getAppId(Binder.getCallingUid()) != android.os.Process.SYSTEM_UID) throw new SecurityException("Only SYSTEM can call sendFingerprintGesture");
        return false;
    }
    /** no magnification, no transform: the identity and an unscaled spec */
    public android.view.accessibility.IAccessibilityManager.WindowTransformationSpec getWindowTransformationSpec(int windowId) {
        android.view.accessibility.IAccessibilityManager.WindowTransformationSpec s = new android.view.accessibility.IAccessibilityManager.WindowTransformationSpec();
        s.transformationMatrix = new float[] {1, 0, 0, 0, 1, 0, 0, 0, 1};
        s.magnificationSpec = new android.view.MagnificationSpec();
        return s;
    }
    /**
     * FlashNotificationsController: a sequence until stopped or its caller goes, an event once. The flashes follow the
     * settings camera_flash_notification and screen_flash_notification (default off); the camera's torch and a screen
     * overlay of the system are not there, so nothing flashes.
     */
    private final Map<String, IBinder> flashes = new LinkedHashMap<>();
    public boolean startFlashNotificationSequence(String pkg, int reason, IBinder token) {
        enforce(android.Manifest.permission.MANAGE_ACCESSIBILITY);
        try { token.linkToDeath(() -> { synchronized (flashes) { flashes.remove(pkg); } }, 0); } catch (RemoteException e) { return false; }
        synchronized (flashes) { flashes.put(pkg, token); }
        return true;
    }
    public boolean stopFlashNotificationSequence(String pkg) {
        enforce(android.Manifest.permission.MANAGE_ACCESSIBILITY);
        synchronized (flashes) { flashes.remove(pkg); }
        return true;
    }
    public boolean startFlashNotificationEvent(String pkg, int reason, String reasonPkg) { enforce(android.Manifest.permission.MANAGE_ACCESSIBILITY); return true; }
    private List<String> getShortcutTargets(int type) {
        long t = Binder.clearCallingIdentity();
        try { return getAccessibilityShortcutTargets(type, 0); } finally { Binder.restoreCallingIdentity(t); }
    }
    /** AccessibilityServiceConnection.disableSelf: out of ENABLED_ACCESSIBILITY_SERVICES (which unbinds it). */
    void disable(android.content.ComponentName name) { setEnabled(name, false); }
    /** enable/disableAccessibilityServiceLocked: into or out of ENABLED_ACCESSIBILITY_SERVICES. */
    private void setEnabled(android.content.ComponentName name, boolean on) {
        java.util.Set<android.content.ComponentName> s = enabled();
        if (on ? !s.add(name) : !s.remove(name)) return;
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
                }), this::systemActionsChanged);
        return actions;
    }
    /** notifySystemActionsChangedLocked: the bound services hear of it */
    private void systemActionsChanged() {
        List<A11yConnection.App> l;
        synchronized (this) { l = new ArrayList<>(bound.values()); }
        for (A11yConnection.App a : l) { try { a.client.onSystemActionsChanged(); } catch (RemoteException e) { } }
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
            // InputDispatcher: injected by accessibility (POLICY_FLAG_INJECTED_FROM_ACCESSIBILITY), FLAG_IS_ACCESSIBILITY_EVENT
            InputEvent a = Input.injected(e, MotionEvent.FLAG_IS_ACCESSIBILITY_EVENT);
            try { Input.deliver(a, WlFocus.focusedUid, false); }
            catch (RuntimeException x) { D.log("broker: accessibility gesture: " + x); }
            finally { Binder.restoreCallingIdentity(id); e.recycle(); a.recycle(); }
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
        int explore = touchExploration() ? 1 : 0;
        if (secureInt(android.provider.Settings.Secure.TOUCH_EXPLORATION_ENABLED) != explore) {
            long id = Binder.clearCallingIdentity();
            try { android.provider.Settings.Secure.putInt(Broker.context.getContentResolver(), android.provider.Settings.Secure.TOUCH_EXPLORATION_ENABLED, explore); }
            finally { Binder.restoreCallingIdentity(id); }
        }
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
    /** updateRecommendedUiTimeoutLocked: the user's ui timeouts from Settings.Secure; where 0, the longest of the bound
     *  services' (their info), as IntPair(interactive, non-interactive) */
    public long getRecommendedTimeoutMillis() {
        long id = Binder.clearCallingIdentity();
        try {
            android.content.ContentResolver r = Broker.context.getContentResolver();
            int in = android.provider.Settings.Secure.getInt(r, android.provider.Settings.Secure.ACCESSIBILITY_INTERACTIVE_UI_TIMEOUT_MS, 0);
            int non = android.provider.Settings.Secure.getInt(r, android.provider.Settings.Secure.ACCESSIBILITY_NON_INTERACTIVE_UI_TIMEOUT_MS, 0);
            if (in == 0 || non == 0) {
                int sin = 0, snon = 0;
                synchronized (this) {
                    for (A11yConnection.App a : bound.values()) {
                        sin = Math.max(sin, a.getServiceInfo().getInteractiveUiTimeoutMillis());
                        snon = Math.max(snon, a.getServiceInfo().getNonInteractiveUiTimeoutMillis());
                    }
                }
                if (in == 0) in = sin;
                if (non == 0) non = snon;
            }
            return com.android.internal.util.IntPair.of(in, non);
        } finally { Binder.restoreCallingIdentity(id); }
    }

    /** the permission of an @EnforcePermission method (PermissionEnforcer's message) */
    private static void enforce(String p) {
        if (Am.checkComponentPermission(p, Binder.getCallingPid(), Binder.getCallingUid(), -1, -1, true) != android.content.pm.PackageManager.PERMISSION_GRANTED)
            throw new SecurityException("Access denied, requires: " + p);
    }
    /** SystemUI's system actions (SystemActionPerformer), which services list and perform */
    public void registerSystemAction(android.app.RemoteAction action, int id) {
        enforce(android.Manifest.permission.MANAGE_ACCESSIBILITY);
        long t = Binder.clearCallingIdentity();
        try { actions().registerSystemAction(id, action); } finally { Binder.restoreCallingIdentity(t); }
    }
    public void unregisterSystemAction(int id) {
        enforce(android.Manifest.permission.MANAGE_ACCESSIBILITY);
        long t = Binder.clearCallingIdentity();
        try { actions().unregisterSystemAction(id); } finally { Binder.restoreCallingIdentity(t); }
    }
    /** CaptioningManagerImpl: Settings.Secure ODI_CAPTIONS_ENABLED and ODI_CAPTIONS_VOLUME_UI_ENABLED */
    public void setSystemAudioCaptioningEnabled(boolean on, int userId) { secure(android.Manifest.permission.SET_SYSTEM_AUDIO_CAPTION, android.provider.Settings.Secure.ODI_CAPTIONS_ENABLED, on); }
    public void setSystemAudioCaptioningUiEnabled(boolean on, int userId) { secure(android.Manifest.permission.SET_SYSTEM_AUDIO_CAPTION, android.provider.Settings.Secure.ODI_CAPTIONS_VOLUME_UI_ENABLED, on); }
    private static void secure(String perm, String name, boolean on) {
        enforce(perm);
        long t = Binder.clearCallingIdentity();
        try { android.provider.Settings.Secure.putInt(Broker.context.getContentResolver(), name, on ? 1 : 0); } finally { Binder.restoreCallingIdentity(t); }
    }
    /** Settings.Secure ENABLED_ACCESSIBILITY_AUDIO_DESCRIPTION_BY_DEFAULT (AccessibilityUserState.isAudioDescriptionByDefaultEnabledLocked) */
    public boolean isAudioDescriptionByDefaultEnabled() {
        long t = Binder.clearCallingIdentity();
        try { return android.provider.Settings.Secure.getInt(Broker.context.getContentResolver(), android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_AUDIO_DESCRIPTION_BY_DEFAULT, 0) == 1; }
        finally { Binder.restoreCallingIdentity(t); }
    }
    /** An event as if from the device (AccessibilityInputFilter's start): to the focused window's input. */
    public void injectInputEventToInputFilter(android.view.InputEvent e) {
        enforce(android.Manifest.permission.INJECT_EVENTS);
        long t = Binder.clearCallingIdentity();
        try { ((Input) Broker.service("input")).injectInputEvent(e, 0); } finally { Binder.restoreCallingIdentity(t); }
    }
    /** AccessibilityWindowManager: the window token of a window id, and back (the caller's own windows; the system's any) */
    public synchronized IBinder getWindowToken(int windowId, int userId) {
        enforce(android.Manifest.permission.RETRIEVE_WINDOW_CONTENT);
        for (Conn n : conns.values()) if (n.id == windowId) return n.window;
        return null;
    }
    public synchronized int getAccessibilityWindowId(IBinder token) {
        int uid = Binder.getCallingUid();
        Conn n = token != null ? conns.get(token) : null;
        return n != null && (n.uid == uid || android.os.UserHandle.getAppId(uid) == android.os.Process.SYSTEM_UID) ? n.id : AccessibilityWindowInfo.UNDEFINED_WINDOW_ID;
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
    /**
     * getAccessibilityShortcutTargetsInternal: the targets of a shortcut type from its setting (ShortcutUtils); for the
     * accessibility button (SOFTWARE) also the bound legacy services (targetSdk Q or older) that request the button.
     */
    public List<String> getAccessibilityShortcutTargets(int type, int userId) {
        enforce(android.Manifest.permission.MANAGE_ACCESSIBILITY);
        long t = Binder.clearCallingIdentity();
        try {
            List<String> l = new ArrayList<>(com.android.internal.accessibility.util.ShortcutUtils.getShortcutTargetsFromSettings(Broker.context, type, 0));
            if (type == com.android.internal.accessibility.common.ShortcutConstants.UserShortcutType.SOFTWARE) synchronized (this) {
                for (A11yConnection.App a : bound.values()) {
                    AccessibilityServiceInfo i = a.getServiceInfo();
                    if ((i.flags & AccessibilityServiceInfo.FLAG_REQUEST_ACCESSIBILITY_BUTTON) == 0
                            || i.getResolveInfo().serviceInfo.applicationInfo.targetSdkVersion > android.os.Build.VERSION_CODES.Q) continue;
                    String n = a.component.flattenToString();
                    if (!l.contains(n)) l.add(n);
                }
            }
            return l;
        } finally { Binder.restoreCallingIdentity(t); }
    }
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
        e.setPackageName(reportedPackage(e.getPackageName(), Binder.getCallingUid(), Binder.getCallingPid()));
        // the display of the event's window, when the sender did not set one (getDisplayIdByUserIdAndWindowId): every
        // window is on the default display here
        if (e.getWindowId() != AccessibilityWindowInfo.UNDEFINED_WINDOW_ID && e.getDisplayId() == android.view.Display.INVALID_DISPLAY
                && window(e.getWindowId()) != null) e.setDisplayId(android.view.Display.DEFAULT_DISPLAY);
        for (A11yConnection a : connections()) a.event(e);
        Atspi.event(e);
    }

    /**
     * AccessibilitySecurityPolicy.resolveValidReportedPackageLocked: the system and an app for its own packages report any
     * package, a widget host the packages of the widgets it hosts, a holder of ACT_AS_PACKAGE_FOR_ACCESSIBILITY any;
     * otherwise the event names the first package of the caller's uid.
     */
    private static CharSequence reportedPackage(CharSequence pkg, int uid, int pid) {
        if (pkg == null || android.os.UserHandle.getAppId(uid) == android.os.Process.SYSTEM_UID) return pkg;
        long t = Binder.clearCallingIdentity();
        try {
            String[] own = Broker.context.getPackageManager().getPackagesForUid(uid);
            if (own != null && java.util.Arrays.asList(own).contains(pkg.toString())) return pkg;
            android.appwidget.AppWidgetManagerInternal w = com.android.server.LocalServices.getService(android.appwidget.AppWidgetManagerInternal.class);
            if (w != null && com.android.internal.util.ArrayUtils.contains(w.getHostedWidgetPackages(uid), pkg.toString())) return pkg;
            if (Am.checkComponentPermission(android.Manifest.permission.ACT_AS_PACKAGE_FOR_ACCESSIBILITY, pid, uid, -1, -1, true) == android.content.pm.PackageManager.PERMISSION_GRANTED) return pkg;
            return own == null || own.length == 0 ? null : own[0];
        } finally { Binder.restoreCallingIdentity(t); }
    }

    public int addAccessibilityInteractionConnection(IWindow window, IBinder leash, IAccessibilityInteractionConnection c, String pkg, int userId) {
        IBinder w = window.asBinder();
        Conn n;
        synchronized (this) {
            n = new Conn(nextId++, Binder.getCallingUid(), w, leash, c, pkg);
            try { w.linkToDeath(() -> { synchronized (this) { conns.remove(w); } Atspi.gone(n); windowsChanged(); }, 0); }
            catch (RemoteException e) { return AccessibilityWindowInfo.UNDEFINED_WINDOW_ID; }
            conns.put(w, n);
            Atspi.window(n);
        }
        windowsChanged();
        return n.id;
    }
    public void removeAccessibilityInteractionConnection(IWindow window) {
        synchronized (this) {
            Conn n = conns.get(window.asBinder());
            if (n == null || n.uid != Binder.getCallingUid()) return;
            conns.remove(window.asBinder()); Atspi.gone(n);
        }
        windowsChanged();
    }
    public void setAccessibilityWindowAttributes(int displayId, int windowId, int userId, AccessibilityWindowAttributes a) {
        synchronized (this) { for (Conn n : conns.values()) if (n.id == windowId && n.uid == Binder.getCallingUid()) n.title = a.getWindowTitle(); }
        windowsChanged();
    }

    /** updateAccessibilityServiceUidsLocked: the uids of the bound services (AudioService's accessibility volume) */
    static java.util.Set<Integer> serviceUids() {
        Accessibility a;
        synchronized (Accessibility.class) { a = service; }
        java.util.Set<Integer> u = new java.util.HashSet<>();
        if (a != null) synchronized (a) { for (A11yConnection.App c : a.bound.values()) u.add(c.getServiceInfo().getResolveInfo().serviceInfo.applicationInfo.uid); }
        return u;
    }
    /** The desktop's keyboard focus moved to another app (WlFocus): the active window changes. */
    static void focusChanged() {
        Accessibility a;
        synchronized (Accessibility.class) { a = service; }
        if (a != null) a.windowsChanged();
    }
    private final android.util.SparseArray<AccessibilityWindowInfo> reported = new android.util.SparseArray<>();
    /**
     * AccessibilityWindowManager.sendEventsForChangedWindowsLocked: the window list against the one reported last, a
     * TYPE_WINDOWS_CHANGED event for each removed, added or changed window (AccessibilityWindowInfo.differenceFrom) to the
     * services.
     */
    private void windowsChanged() {
        List<AccessibilityEvent> events = new ArrayList<>();
        synchronized (reported) {
            List<AccessibilityWindowInfo> now = windows(AccessibilityWindowInfo.UNDEFINED_CONNECTION_ID);
            android.util.SparseArray<AccessibilityWindowInfo> byId = new android.util.SparseArray<>();
            for (AccessibilityWindowInfo w : now) byId.put(w.getId(), w);
            for (int i = 0; i < reported.size(); i++) if (byId.get(reported.keyAt(i)) == null)
                events.add(AccessibilityEvent.obtainWindowsChangedEvent(android.view.Display.DEFAULT_DISPLAY, reported.keyAt(i), AccessibilityEvent.WINDOWS_CHANGE_REMOVED));
            for (AccessibilityWindowInfo w : now) {
                AccessibilityWindowInfo old = reported.get(w.getId());
                int changes = old == null ? AccessibilityEvent.WINDOWS_CHANGE_ADDED : w.differenceFrom(old);
                if (changes != 0) events.add(AccessibilityEvent.obtainWindowsChangedEvent(android.view.Display.DEFAULT_DISPLAY, w.getId(), changes));
            }
            reported.clear();
            for (AccessibilityWindowInfo w : now) reported.put(w.getId(), w);
        }
        if (events.isEmpty()) return;
        List<A11yConnection> l = connections();
        for (AccessibilityEvent e : events) for (A11yConnection a : l) a.event(e);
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
