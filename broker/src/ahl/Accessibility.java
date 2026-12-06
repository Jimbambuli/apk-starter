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
 * AccessibilityManagerService ("accessibility") as far as a test's UiAutomation uses it (its UiAutomationManager and
 * AccessibilityWindowManager): accessibility is on while a UiAutomation is connected with accessibility (no
 * FLAG_DONT_USE_ACCESSIBILITY), as there (AccessibilityUserState.getClientStateLocked), or while the desktop's assistive
 * technology listens (Atspi, in the place of a bound accessibility service); the app windows then register
 * their interaction connections (ViewRootImpl.ensureConnection) and the UiAutomation's window and node queries
 * (Instrument.A11y) go to them. No accessibility services are installed or enabled (as on a device without any), no
 * magnification, no shortcuts.
 */
final class Accessibility extends android.view.accessibility.IAccessibilityManager.Stub {
    private static Accessibility service;
    static synchronized Accessibility service() { if (service == null) service = new Accessibility(); return service; }
    private Accessibility() { super(new android.os.PermissionEnforcer() {}); }   // its enforced methods are not answered here
    @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
        try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
    }

    /** A window's interaction connection (AccessibilityWindowManager.RemoteAccessibilityConnection). */
    static final class Conn {
        final int id, uid; final IBinder window; final IAccessibilityInteractionConnection remote; final String pkg; CharSequence title;
        Conn(int id, int uid, IBinder window, IAccessibilityInteractionConnection remote, String pkg) {
            this.id = id; this.uid = uid; this.window = window; this.remote = remote; this.pkg = pkg;
        }
    }
    private final Map<IBinder, Conn> conns = new LinkedHashMap<>();   // by window, in the order of registration
    private int nextId = 1;
    private final RemoteCallbackList<IAccessibilityManagerClient> clients = new RemoteCallbackList<>();
    private Instrument.A11y ui;   // the UiAutomation with accessibility; null: accessibility off

    private synchronized int state() { return ui != null || Atspi.listening() ? AccessibilityManager.STATE_FLAG_ACCESSIBILITY_ENABLED : 0; }
    private synchronized int eventTypes() { return (ui != null ? ui.getServiceInfo().eventTypes : 0) | (Atspi.listening() ? AccessibilityEvent.TYPES_ALL_MASK : 0); }

    /**
     * UiAutomationManager.registerUiTestAutomationServiceLocked, called by the shell's UiAutomationConnection (Instrument.Ui)
     * when a test connects with accessibility: the connection for the test's client, which gets it with init.
     */
    public void registerUiTestAutomationService(IBinder owner, android.accessibilityservice.IAccessibilityServiceClient client,
            AccessibilityServiceInfo info, int userId, int flags) throws RemoteException {
        int app = android.os.UserHandle.getAppId(Binder.getCallingUid());
        if (app != android.os.Process.SHELL_UID && app != android.os.Process.ROOT_UID) throw new SecurityException("Only the shell registers a UiAutomation");
        Instrument.A11y a = new Instrument.A11y(client, info);
        // mUiAutomationServiceOwnerDeathRecipient: the shell's connection (`am instrument`) ends, killed or not, and its
        // UiAutomation goes with it, even when the test's process lives on or is ended later
        try { owner.linkToDeath(() -> gone(a), 0); } catch (RemoteException e) { D.log("broker: UiAutomation owner already gone"); return; }
        synchronized (this) {
            if (ui != null) throw new IllegalStateException("UiAutomationService " + ui.client + "already registered!");
            ui = a;
        }
        client.asBinder().linkToDeath(() -> gone(a), 0);
        client.init(a, Instrument.A11y.ID, new Binder());
        changed();
    }
    public void unregisterUiTestAutomationService(android.accessibilityservice.IAccessibilityServiceClient client) {
        Instrument.A11y a;
        synchronized (this) { a = ui; }
        if (a != null && a.client.asBinder() == client.asBinder()) gone(a);
    }
    private void gone(Instrument.A11y a) { synchronized (this) { if (ui != a) return; ui = null; } changed(); }

    /** onUserStateChangedLocked: the clients' state and relevant event types. */
    void changed() {
        int s = state(), t = eventTypes();
        D.log("broker: accessibility " + (s != 0 ? "on" : "off"));
        synchronized (clients) {
            for (int i = clients.beginBroadcast() - 1; i >= 0; i--) {
                try { clients.getBroadcastItem(i).setState(s); clients.getBroadcastItem(i).setRelevantEventTypes(t); } catch (RemoteException e) { }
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
    public ParceledListSlice<AccessibilityServiceInfo> getInstalledAccessibilityServiceList(int userId) { return ParceledListSlice.emptyList(); }
    public List<AccessibilityServiceInfo> getEnabledAccessibilityServiceList(int feedbackType, int userId) { return new ArrayList<>(); }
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
    public int getFocusStrokeWidth() { return android.content.res.Resources.getSystem().getDimensionPixelSize(com.android.internal.R.dimen.accessibility_focus_highlight_stroke_width); }
    public int getFocusColor() { return android.content.res.Resources.getSystem().getColor(com.android.internal.R.color.accessibility_focus_highlight_color, null); }
    public void interrupt(int userId) {}   // no accessibility services to interrupt
    public List<String> getAccessibilityShortcutTargets(int type, int userId) { return new ArrayList<>(); }
    /** CaptioningManagerImpl: Settings.Secure ODI_CAPTIONS_VOLUME_UI_ENABLED, default off */
    public boolean isSystemAudioCaptioningUiEnabled(int userId) {
        long id = Binder.clearCallingIdentity();
        try { return android.provider.Settings.Secure.getInt(Broker.context.getContentResolver(), android.provider.Settings.Secure.ODI_CAPTIONS_VOLUME_UI_ENABLED, 0) == 1; }
        finally { Binder.restoreCallingIdentity(id); }
    }
    public void associateEmbeddedHierarchy(IBinder host, IBinder embedded) {}   // one window list without embedding
    public void disassociateEmbeddedHierarchy(IBinder token) {}

    /** To the UiAutomation (UiAutomationManager.sendAccessibilityEventLocked). */
    public void sendAccessibilityEvent(android.view.accessibility.AccessibilityEvent e, int userId) {
        Instrument.A11y a;
        synchronized (this) { a = ui; }
        if (a != null) a.event(e);
        Atspi.event(e);
    }

    public int addAccessibilityInteractionConnection(IWindow window, IBinder leash, IAccessibilityInteractionConnection c, String pkg, int userId) {
        IBinder w = window.asBinder();
        synchronized (this) {
            Conn n = new Conn(nextId++, Binder.getCallingUid(), w, c, pkg);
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
