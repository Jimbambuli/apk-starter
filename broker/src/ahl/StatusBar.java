package ahl;

import android.os.Parcel;
import android.os.RemoteException;

/**
 * StatusBarManagerService ("statusbar"), the methods apps reach. The desktop has no Android status bar or quick settings,
 * so a tile's listening request has no receiver (accepted, logged). Caller checks of the real service: not rebuilt.
 */
final class StatusBar extends com.android.internal.statusbar.IStatusBarService.Stub {
    // IStatusBarService has no @EnforcePermission methods: its Stub has only the plain constructor
    @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
        try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
    }
    public void requestTileServiceListeningState(android.content.ComponentName cn, int user) {
        Broker.who("statusbar.requestTileServiceListeningState");
        D.log("broker: tile listening request " + cn.flattenToShortString() + " (no quick settings on the desktop)");
    }

    /** StatusBarManagerService's status icons (STATUS_BAR: Telecom's mute and speakerphone icons) with no status bar
     *  registered: kept by slot (mIcons), shown nowhere (the desktop has no place for them) */
    private final java.util.Map<String, com.android.internal.statusbar.StatusBarIcon> icons = new java.util.HashMap<>();
    private static void enforceStatusBar() {
        if (Am.checkComponentPermission(android.Manifest.permission.STATUS_BAR, android.os.Binder.getCallingPid(), android.os.Binder.getCallingUid(), -1, -1, true)
                != android.content.pm.PackageManager.PERMISSION_GRANTED)
            throw new SecurityException("StatusBarManagerService: Neither user " + android.os.Binder.getCallingUid() + " nor current process has " + android.Manifest.permission.STATUS_BAR + ".");
    }
    public void setIcon(String slot, String pkg, int iconId, int level, String description) {
        enforceStatusBar();
        synchronized (icons) {
            icons.put(slot, new com.android.internal.statusbar.StatusBarIcon(pkg, android.os.UserHandle.SYSTEM, iconId, level, 0, description,
                    com.android.internal.statusbar.StatusBarIcon.Type.SystemIcon));
        }
    }
    public void setIconVisibility(String slot, boolean visible) {
        enforceStatusBar();
        synchronized (icons) { com.android.internal.statusbar.StatusBarIcon i = icons.get(slot); if (i != null) i.visible = visible; }
    }
    public void removeIcon(String slot) { enforceStatusBar(); synchronized (icons) { icons.remove(slot); } }

    /** StatusBarManagerService's panels (the notification shade, quick settings) with no status bar registered (mBar null):
     *  EXPAND_STATUS_BAR checked, nothing opens (the desktop's own notification list has no call to open it) */
    public void expandNotificationsPanel() { expand(); }
    public void expandSettingsPanel(String subPanel) { expand(); }
    public void collapsePanels() { expand(); }
    private static void expand() {
        if (Am.checkComponentPermission(android.Manifest.permission.EXPAND_STATUS_BAR, android.os.Binder.getCallingPid(), android.os.Binder.getCallingUid(), -1, -1, true)
                != android.content.pm.PackageManager.PERMISSION_GRANTED)
            throw new SecurityException("StatusBarManagerService: Neither user " + android.os.Binder.getCallingUid() + " nor current process has " + android.Manifest.permission.EXPAND_STATUS_BAR + ".");
    }

    /** StatusBarManagerService.requestAddTile with no status bar registered (mBar null): the caller's own exported tile
     *  service is checked (every running process is in the foreground here, Am), then the request ends with
     *  TILE_ADD_REQUEST_ERROR_NO_STATUS_BAR_SERVICE, as there. */
    public void requestAddTile(android.content.ComponentName cn, CharSequence label, android.graphics.drawable.Icon icon, int user,
            com.android.internal.statusbar.IAddTileResultCallback cb) throws RemoteException {
        Pm.Pkg k = Broker.pm.forUid(android.os.Binder.getCallingUid());
        if (k == null || !k.name.equals(cn.getPackageName()))   // checkCallingUidPackage
            throw new SecurityException("Package " + cn.getPackageName() + " does not belong to the calling uid " + android.os.Binder.getCallingUid());
        if (user != 0) { cb.onTileRequest(android.app.StatusBarManager.TILE_ADD_REQUEST_ERROR_NOT_CURRENT_USER); return; }
        android.content.pm.ResolveInfo r;
        long id = android.os.Binder.clearCallingIdentity();
        try { r = Broker.pm.resolveService(new android.content.Intent(android.service.quicksettings.TileService.ACTION_QS_TILE).setComponent(cn), null, 0, 0); }
        finally { android.os.Binder.restoreCallingIdentity(id); }
        boolean valid = r != null && r.serviceInfo.exported && android.Manifest.permission.BIND_QUICK_SETTINGS_TILE.equals(r.serviceInfo.permission);   // isComponentValidTileService
        D.log("broker: tile add request " + cn.flattenToShortString() + (valid ? " (no status bar)" : " (not a tile service)"));
        cb.onTileRequest(valid ? android.app.StatusBarManager.TILE_ADD_REQUEST_ERROR_NO_STATUS_BAR_SERVICE : android.app.StatusBarManager.TILE_ADD_REQUEST_ERROR_BAD_COMPONENT);
    }

    /** StatusBarManagerService's LocalServices side, as with no status bar registered (mBar null): MediaRouter2's
     *  showSystemOutputSwitcher reaches it and nothing is shown. */
    static final class Internal implements com.android.server.statusbar.StatusBarManagerInternal {
        /** The recent apps (SystemUI's Recents): the desktop's overview of its windows, KWin's or GNOME Shell's. */
        @Override public void toggleRecentApps() {
            try { Dbus.session().call("org.kde.kglobalaccel", "/component/kwin", "org.kde.kglobalaccel.Component", "invokeShortcut", "s", "Overview"); return; }
            catch (Dbus.Error e) { D.log("broker: recent apps: " + e.getMessage()); }
            try { Dbus.session().set("org.gnome.Shell", "/org/gnome/Shell", "org.gnome.Shell", "OverviewActive", "b", true); }
            catch (Dbus.Error e) { D.log("broker: recent apps: " + e.getMessage()); }
        }
        @Override public void showMediaOutputSwitcher(String pkg, android.os.UserHandle user, android.media.session.MediaSession.Token token) {}
        /** InputMethodManagerService's status of the Android input method: the desktop has no status bar slot and no
         *  navigation bar with a switcher button for it (the picker: InputMethodManager.showInputMethodPicker) */
        @Override public void setImeWindowStatus(int displayId, int vis, int backDisposition, boolean showImeSwitcher) {}
        @Override public void setIcon(String slot, String iconPackage, int iconId, int iconLevel, String contentDescription) {}
        @Override public void setIconVisibility(String slot, boolean visibility) {}
    }
}
