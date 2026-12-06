package ahl;

import android.os.IBinder;
import com.android.server.LocalServices;

/**
 * AppWidgetManager's service ("appwidget"): AOSP's AppWidgetService with AppWidgetServiceImpl (services.jar) unchanged, as
 * SystemServer starts it on a device with FEATURE_APP_WIDGETS. Hosts (the starter app: each widget in a desktop window of
 * its own) bind widgets, providers update them; the state is kept in /data/system/users/0/appwidgets.xml as there.
 * The parts of other services it takes from LocalServices are here, as far as the broker has them.
 */
final class AppWidgets {
    static IBinder start() {
        // its pin requests (requestPinAppWidget) go through ShortcutService's ShortcutServiceInternal (ahl.Shortcuts), made
        // first: on this thread, not inside the start on the services' thread
        Broker.service("shortcut");
        return SystemServices.start(() -> {
            local();
            return new com.android.server.appwidget.AppWidgetService(SystemServices.onMain(Broker.context));
        }, "appwidget");
    }

    /** the widget ids whose configuration activity runs, by the result it ends with (resultTo, resultWho, request code) */
    private static final java.util.Map<java.util.List<Object>, Integer> CONFIGURING = new java.util.HashMap<>();

    /**
     * AppWidgetConfigActivityProxy, an invisible activity of package android that createAppWidgetConfigIntentSender
     * starts (flag remote_adapter_conversion): it starts the widget's configuration activity (EXTRA_INTENT) for a result,
     * passes the result on to the host and then reports setConfigActivityComplete, which sends the provider its first
     * update. There is no activity of package android here, so the broker does its part: the configuration activity is
     * started for the host's result, setConfigActivityComplete follows that result (resultSent). True if intent was it.
     */
    static boolean configProxy(int uid, android.content.Intent intent, IBinder resultTo, String resultWho, int requestCode) {
        android.content.ComponentName c = intent.getComponent();
        if (c == null || !c.getPackageName().equals("android") || !c.getClassName().equals("android.appwidget.AppWidgetConfigActivityProxy")) return false;
        if (android.os.UserHandle.getAppId(uid) != android.os.Process.SYSTEM_UID) return false;   // not exported: only the system starts it
        android.content.Intent target = intent.getParcelableExtra(android.content.Intent.EXTRA_INTENT, android.content.Intent.class);
        int id = intent.getIntExtra(android.appwidget.AppWidgetManager.EXTRA_APPWIDGET_ID, android.appwidget.AppWidgetManager.INVALID_APPWIDGET_ID);
        java.util.List<Object> key = java.util.Arrays.asList(resultTo, resultWho, requestCode);
        if (resultTo != null) synchronized (CONFIGURING) { CONFIGURING.put(key, id); }
        int r = target == null ? android.app.ActivityManager.START_INTENT_NOT_RESOLVED : Am.startActivityAs(uid, -1, "android", target, null, resultTo, resultWho, requestCode, null);
        if (r < 0) {
            D.log("broker: widget " + id + ": configuration activity not started (" + r + ")");
            Am.cancelResult(resultTo, resultWho, requestCode);
        }
        return true;
    }

    /** a result went to resultTo: if it is a widget configuration's, the proxy's setConfigActivityComplete */
    static void resultSent(IBinder resultTo, String resultWho, int requestCode) {
        Integer id;
        synchronized (CONFIGURING) { id = CONFIGURING.remove(java.util.Arrays.asList(resultTo, resultWho, requestCode)); }
        if (id == null) return;
        long t = android.os.Binder.clearCallingIdentity();
        try {
            com.android.internal.appwidget.IAppWidgetService.Stub.asInterface(Broker.service("appwidget")).setConfigActivityComplete(id);
        } catch (android.os.RemoteException e) {
            D.log("broker: widget " + id + ": " + e);
        } finally {
            android.os.Binder.restoreCallingIdentity(t);
        }
    }

    private static void local() {
        if (LocalServices.getService(android.app.AppOpsManagerInternal.class) == null) LocalServices.addService(android.app.AppOpsManagerInternal.class, new AppOps());
    }

    /** AppOpsService.updateAppWidgetVisibility makes a provider's uid count as visible (foreground ops); every running
     *  process is TOP here (Am), so there is nothing to raise. */
    static final class AppOps extends android.app.AppOpsManagerInternal {
        @Override public void updateAppWidgetVisibility(android.util.SparseArray<String> uidPackageNames, boolean visible) { }
    }

    /** UsageStatsService's event log, which ahl.Usage does not keep (its queryEvents answers no events). */
    static final class UsageEvents extends android.app.usage.UsageStatsManagerInternal {
        @Override public void reportUserInteractionEvent(String pkg, int userId, android.os.PersistableBundle extras) { }
        @Override public android.app.usage.UsageEvents queryEventsForUser(int userId, long begin, long end, int flags) { return null; }
        @Override public void reportShortcutUsage(String pkg, String shortcutId, int userId) { }
    }

    /** UriGrantsManagerService.checkUriPermission (Am.Caller.access): the provider's own rules or a grant, for the caller's user only */
    static final class Uris implements com.android.server.uri.UriGrantsManagerInternal {
        @Override public boolean checkUriPermission(com.android.server.uri.GrantUri u, int uid, int mode, boolean fullAccessForContentUri) {
            // checkHoldingPermissionsInternal: content of another user only across users (one desktop user: never)
            if (u.sourceUserId != android.os.UserHandle.getUserId(uid)) return false;
            return Am.Caller.access(u.uri, uid, mode);
        }
        @Override public int checkGrantUriPermission(int callingUid, String targetPkg, android.net.Uri uri, int modeFlags, int userId) {
            return UriGrants.checkGrant(callingUid, targetPkg, uri, modeFlags);
        }
        @Override public IBinder newUriPermissionOwner(String name) { return UriGrants.newOwner(name); }
        @Override public void revokeUriPermissionFromOwner(IBinder token, android.net.Uri uri, int mode, int userId) { UriGrants.revokeOwner(token, uri, mode); }
    }
}
