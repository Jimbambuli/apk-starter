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
        if (LocalServices.getService(android.app.usage.UsageStatsManagerInternal.class) == null)
            LocalServices.addService(android.app.usage.UsageStatsManagerInternal.class, new UsageEvents());
        if (LocalServices.getService(android.content.pm.ShortcutServiceInternal.class) == null)
            LocalServices.addService(android.content.pm.ShortcutServiceInternal.class, new Pins());
        if (LocalServices.getService(com.android.server.uri.UriGrantsManagerInternal.class) == null)
            LocalServices.addService(com.android.server.uri.UriGrantsManagerInternal.class, new Uris());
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
    }

    /**
     * ShortcutService's pin requests of app widgets (ShortcutRequestPinProcessor): the default launcher's activity for
     * LauncherApps.ACTION_CONFIRM_PIN_APPWIDGET gets the request (LauncherApps.PinItemRequest); when the launcher accepts it
     * (only the launcher's uid may), the configuration of the widget id in the options is complete and the app's result
     * intent is sent with the options as extras. Pinned shortcuts (REQUEST_TYPE_SHORTCUT) are not built: Services.Shortcuts.
     */
    static final class Pins extends android.content.pm.ShortcutServiceInternal {
        @Override public boolean isRequestPinItemSupported(int user, int type) {
            return type == android.content.pm.LauncherApps.PinItemRequest.REQUEST_TYPE_APPWIDGET && confirmActivity(type) != null;
        }
        @Override public boolean requestPinAppWidget(String pkg, android.appwidget.AppWidgetProviderInfo info, android.os.Bundle extras,
                android.content.IntentSender result, int userId) {
            int type = android.content.pm.LauncherApps.PinItemRequest.REQUEST_TYPE_APPWIDGET;
            android.content.ComponentName c = confirmActivity(type);
            if (c == null) { D.log("broker: launcher doesn't support requestPinAppWidget"); return false; }
            Pm.Pkg launcher = Broker.pm.byName.get(c.getPackageName());
            if (launcher == null) return false;
            android.content.pm.LauncherApps.PinItemRequest r = new android.content.pm.LauncherApps.PinItemRequest(
                    new Request(launcher.uid, result, info, extras), type);
            android.content.Intent i = new android.content.Intent(android.content.pm.LauncherApps.ACTION_CONFIRM_PIN_APPWIDGET).setComponent(c)
                    .putExtra(android.content.pm.LauncherApps.EXTRA_PIN_ITEM_REQUEST, r)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK | android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK);
            long t = android.os.Binder.clearCallingIdentity();
            try { return Am.startActivityAs(android.os.Process.SYSTEM_UID, -1, "android", i, null) >= 0; }
            catch (RuntimeException e) { D.log("broker: unable to start " + c + ": " + e); return false; }
            finally { android.os.Binder.restoreCallingIdentity(t); }
        }
        /** getRequestPinConfirmationActivity: the default launcher's activity for the request type */
        static android.content.ComponentName confirmActivity(int type) {
            String launcher = ((Roles) Broker.service("role")).first(Roles.HOME);
            if (launcher == null) return null;
            String action = type == android.content.pm.LauncherApps.PinItemRequest.REQUEST_TYPE_SHORTCUT
                    ? android.content.pm.LauncherApps.ACTION_CONFIRM_PIN_SHORTCUT : android.content.pm.LauncherApps.ACTION_CONFIRM_PIN_APPWIDGET;
            long t = android.os.Binder.clearCallingIdentity();
            try {
                java.util.List<android.content.pm.ResolveInfo> l = Broker.context.getPackageManager().queryIntentActivities(
                        new android.content.Intent(action).setPackage(launcher), android.content.pm.PackageManager.MATCH_DIRECT_BOOT_AWARE
                                | android.content.pm.PackageManager.MATCH_DIRECT_BOOT_UNAWARE);
                return l.isEmpty() ? null : l.get(0).activityInfo.getComponentName();
            } finally { android.os.Binder.restoreCallingIdentity(t); }
        }
    }

    /** PinAppWidgetRequestInner: the launcher's side of one request. */
    static final class Request extends android.content.pm.IPinItemRequest.Stub {
        private final int launcherUid; private final android.content.IntentSender result;
        private final android.appwidget.AppWidgetProviderInfo info; private final android.os.Bundle extras;
        private boolean accepted;
        Request(int launcherUid, android.content.IntentSender result, android.appwidget.AppWidgetProviderInfo info, android.os.Bundle extras) {
            this.launcherUid = launcherUid; this.result = result; this.info = info; this.extras = extras;
        }
        @Override public android.content.pm.ShortcutInfo getShortcutInfo() { return null; }
        @Override public android.appwidget.AppWidgetProviderInfo getAppWidgetProviderInfo() { return info; }
        @Override public android.os.Bundle getExtras() { return extras; }
        @Override public synchronized boolean isValid() { return android.os.Binder.getCallingUid() == launcherUid && !accepted; }
        @Override public boolean accept(android.os.Bundle options) {
            if (android.os.Binder.getCallingUid() != launcherUid) throw new SecurityException("Calling uid mismatch");
            android.content.Intent x = null;
            if (options != null) {
                try { options.size(); x = new android.content.Intent().putExtras(options); }
                catch (RuntimeException e) { throw new IllegalArgumentException("options cannot be unparceled", e); }
            }
            synchronized (this) {
                if (accepted) throw new IllegalStateException("accept() called already");
                accepted = true;
            }
            long t = android.os.Binder.clearCallingIdentity();
            try {
                if (options != null) android.appwidget.AppWidgetManager.getInstance(Broker.context).setConfigActivityComplete(
                        options.getInt(android.appwidget.AppWidgetManager.EXTRA_APPWIDGET_ID, android.appwidget.AppWidgetManager.INVALID_APPWIDGET_ID));
                if (result != null) result.sendIntent(Broker.context, 0, x, null, null);   // injectSendIntentSender
            } catch (android.content.IntentSender.SendIntentException e) { D.log("broker: pin result: " + e); }
            finally { android.os.Binder.restoreCallingIdentity(t); }
            return true;
        }
    }

    /** UriGrantsManagerService.checkUriPermission (Am.Caller.access): the provider's own rules or a grant, for the caller's user only */
    static final class Uris implements com.android.server.uri.UriGrantsManagerInternal {
        @Override public boolean checkUriPermission(com.android.server.uri.GrantUri u, int uid, int mode, boolean fullAccessForContentUri) {
            // checkHoldingPermissionsInternal: content of another user only across users (one desktop user: never)
            if (u.sourceUserId != android.os.UserHandle.getUserId(uid)) return false;
            return Am.Caller.access(u.uri, uid, mode);
        }
    }
}
