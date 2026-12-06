package ahl;

import android.app.IServiceConnection;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Binder;
import android.os.IBinder;
import android.os.RemoteException;
import android.service.notification.INotificationListener;
import android.service.notification.NotificationListenerFilter;
import android.service.notification.NotificationListenerService;
import android.service.notification.NotificationRankingUpdate;
import android.service.notification.NotificationStats;
import android.service.notification.StatusBarNotification;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * NotificationManagerService's NotificationListeners (ManagedServices) without a settings screen: the shell grants
 * listener access (cmd notification allow_listener COMPONENT, NotificationShellCmd), for the broker's lifetime. A granted
 * listener (a service with BIND_NOTIFICATION_LISTENER_SERVICE for NotificationListenerService.SERVICE_INTERFACE) is bound
 * as the system binds it; connected, it hears every notification posted and removed (StatusBarNotificationHolder, a
 * ranking for each active one, its NotificationListenerFilter applied) and may call the listener methods with its token
 * (check: ManagedServices.checkServiceTokenLocked). No companion devices here: no listener is privileged.
 */
final class NotificationListeners {
    /** ManagedServiceInfo and its binding. */
    static final class Info extends IServiceConnection.Stub {
        final ComponentName cn; final int uid;
        volatile INotificationListener listener;
        int hints;
        NotificationListenerFilter filter = new NotificationListenerFilter();
        Info(ComponentName cn, int uid) { this.cn = cn; this.uid = uid; }
        public void connected(ComponentName name, IBinder service, android.app.IBinderSession session, boolean dead) {
            if (service == null) { gone(); return; }
            INotificationListener l = INotificationListener.Stub.asInterface(service);
            synchronized (LOCK) { listener = l; BY_TOKEN.put(service, this); }
            D.log("broker: notification listener " + cn.flattenToShortString() + " connected");
            try { l.onListenerConnected(ranking(), null, 0); } catch (RemoteException e) { gone(); }   // no completion listener without a binder session (NMS)
        }
        void gone() {
            synchronized (LOCK) { if (listener != null) BY_TOKEN.remove(listener.asBinder()); listener = null; }
        }
    }

    private static final Object LOCK = new Object();
    private static final java.util.Set<ComponentName> GRANTED = new java.util.LinkedHashSet<>();
    private static final Map<ComponentName, Info> BOUND = new java.util.HashMap<>();
    private static final Map<IBinder, Info> BY_TOKEN = new java.util.HashMap<>();

    static boolean granted(ComponentName cn) { synchronized (LOCK) { return GRANTED.contains(cn); } }
    /** A package with a granted listener (NotificationListeners.hasAllowedListener). */
    static boolean grantedPackage(String pkg) {
        synchronized (LOCK) { for (ComponentName c : GRANTED) if (c.getPackageName().equals(pkg)) return true; }
        return false;
    }

    /** NotificationShellCmd allow_listener / disallow_listener (setNotificationListenerAccessGrantedForUser). */
    static void allow(ComponentName cn, boolean on) {
        synchronized (LOCK) { if (on) GRANTED.add(cn); else GRANTED.remove(cn); }
        if (on) bind(cn); else unbind(cn);
    }

    /** ManagedServices.registerService: binds a granted listener that its package declares as a listener service. */
    static void bind(ComponentName cn) {
        Pm.Pkg k = Broker.pm.byName.get(cn.getPackageName());
        Info i;
        long id = Binder.clearCallingIdentity();
        try { synchronized (LOCK) {
            if (!GRANTED.contains(cn) || BOUND.containsKey(cn) || k == null) return;
            android.content.pm.ResolveInfo ri = Broker.pm.resolveService(new Intent(NotificationListenerService.SERVICE_INTERFACE).setComponent(cn), null, 0, 0);
            if (ri == null || !android.Manifest.permission.BIND_NOTIFICATION_LISTENER_SERVICE.equals(ri.serviceInfo.permission)) {
                D.log("broker: notification listener " + cn.flattenToShortString() + " not bound: no service requiring " + android.Manifest.permission.BIND_NOTIFICATION_LISTENER_SERVICE);
                return;
            }
            BOUND.put(cn, i = new Info(cn, k.uid));
        }
            int b = ActiveServices.bind(new Intent(NotificationListenerService.SERVICE_INTERFACE).setComponent(cn), null, i,
                    Context.BIND_AUTO_CREATE | Context.BIND_FOREGROUND_SERVICE | Context.BIND_ALLOW_WHITELIST_MANAGEMENT, null, "android",
                    android.os.Process.SYSTEM_UID, android.os.Process.myPid());
            if (b != 1) { D.log("broker: notification listener " + cn.flattenToShortString() + " bind failed (" + b + ")"); synchronized (LOCK) { BOUND.remove(cn); } }
        } finally { Binder.restoreCallingIdentity(id); }
    }

    /** ManagedServices.registerSystemService: a listener in the system's own process, connected at once (not bound). */
    static void system(INotificationListener l, ComponentName cn, int uid) {
        Info i = new Info(cn, uid);
        synchronized (LOCK) { i.listener = l; BOUND.put(cn, i); BY_TOKEN.put(l.asBinder(), i); }
        Scheduling.TIMER.execute(() -> { try { l.onListenerConnected(ranking(), null, 0); } catch (RemoteException e) { i.gone(); } });
    }
    static void systemGone(INotificationListener l) {
        synchronized (LOCK) { Info i = BY_TOKEN.remove(l.asBinder()); if (i != null) BOUND.remove(i.cn); }
    }
    static void unbind(ComponentName cn) {
        Info i;
        synchronized (LOCK) { i = BOUND.remove(cn); }
        if (i == null) return;
        i.gone();
        ActiveServices.unbind(i);
        D.log("broker: notification listener " + cn.flattenToShortString() + " unbound");
    }

    /** ManagedServices.checkServiceTokenLocked */
    static Info check(INotificationListener token) {
        java.util.Objects.requireNonNull(token);
        synchronized (LOCK) {
            Info i = BY_TOKEN.get(token.asBinder());
            if (i != null) return i;
        }
        throw new SecurityException("Disallowed call from unknown notification listener: " + token.asBinder() + " " + token.getClass());
    }

    /** NMS.verifyPrivilegedListener: a listener with a companion device association; there are none here. */
    static void privileged(Info i) {
        throw new SecurityException(i.cn + " does not have access");
    }

    /** NotificationListeners.getRequiredHints: what all listeners asked for together. */
    static int hints() {
        int h = 0;
        synchronized (LOCK) { for (Info i : BOUND.values()) h |= i.hints; }
        return h;
    }
    static void setHints(Info i, int hints) {
        int before = hints(), after;
        synchronized (LOCK) { i.hints = hints; }
        if ((after = hints()) != before) each(l -> l.onListenerHintsChanged(after, 0));
    }

    interface Call { void on(INotificationListener l) throws RemoteException; }
    /** Each connected listener, off the caller's thread (oneway calls; a gone one is dropped). */
    static void each(Call c) {
        List<Info> l;
        synchronized (LOCK) { l = new ArrayList<>(BOUND.values()); }
        for (Info i : l) {
            INotificationListener x = i.listener;
            if (x != null) try { c.on(x); } catch (RemoteException e) { i.gone(); }
        }
    }

    /** NMS.StatusBarNotificationHolder: the notification for one call, given out once. */
    static final class Holder extends android.service.notification.IStatusBarNotificationHolder.Stub {
        private StatusBarNotification value;
        Holder(StatusBarNotification value) { this.value = value; }
        @Override public StatusBarNotification get() { StatusBarNotification v = value; value = null; return v; }
    }

    /** NotificationListenerFilter.isTypeAllowed / isPackageAllowed with NMS's classification (no conversations here). */
    static boolean visible(Info i, StatusBarNotification sbn) {
        NotificationListenerFilter f = i.filter;
        if (!f.isPackageAllowed(new android.content.pm.VersionedPackage(sbn.getPackageName(), sbn.getUid()))) return false;
        Notification n = sbn.getNotification();
        int type = (n.flags & (Notification.FLAG_ONGOING_EVENT | Notification.FLAG_FOREGROUND_SERVICE)) != 0 ? NotificationListenerService.FLAG_FILTER_TYPE_ONGOING
                : importance(sbn) >= NotificationManager.IMPORTANCE_DEFAULT ? NotificationListenerService.FLAG_FILTER_TYPE_ALERTING
                : NotificationListenerService.FLAG_FILTER_TYPE_SILENT;
        return f.isTypeAllowed(type);
    }

    static NotificationChannel channel(StatusBarNotification sbn) {
        Services.Notifications n = Services.Notifications.INSTANCE;
        synchronized (n) {
            java.util.LinkedHashMap<String, NotificationChannel> m = n.channels.get(sbn.getPackageName());
            NotificationChannel c = m == null ? null : m.get(sbn.getNotification().getChannelId());
            return c != null ? c : new NotificationChannel(NotificationChannel.DEFAULT_CHANNEL_ID, "Default", NotificationManager.IMPORTANCE_DEFAULT);
        }
    }
    static int importance(StatusBarNotification sbn) { return channel(sbn).getImportance(); }

    /** NMS.makeRankingUpdateLocked: one ranking per active notification, in posting order (no ranking here). */
    static NotificationRankingUpdate ranking() {
        List<StatusBarNotification> all = Services.Notifications.INSTANCE.activeList();
        NotificationListenerService.Ranking[] r = new NotificationListenerService.Ranking[all.size()];
        for (int k = 0; k < r.length; k++) {
            StatusBarNotification sbn = all.get(k);
            NotificationChannel c = channel(sbn);
            r[k] = new NotificationListenerService.Ranking();
            r[k].populate(sbn.getKey(), k, true, NotificationListenerService.Ranking.VISIBILITY_NO_OVERRIDE, 0, c.getImportance(), null, null, c,
                    null, null, c.canShowBadge(), NotificationListenerService.Ranking.USER_SENTIMENT_NEUTRAL, false, 0, false, null, null, false, false,
                    false, null, NotificationListenerService.Ranking.RANKING_UNCHANGED, false, NotificationManager.IMPORTANCE_UNSPECIFIED, false, null);
        }
        return new NotificationRankingUpdate(r);
    }

    static void posted(StatusBarNotification sbn) {
        Scheduling.TIMER.execute(() -> {
            NotificationRankingUpdate u = ranking();
            eachVisible(sbn, l -> l.onNotificationPosted(new Holder(sbn), u, 0));
        });
    }
    static void removed(StatusBarNotification sbn, int reason) {
        Scheduling.TIMER.execute(() -> {
            NotificationRankingUpdate u = ranking();
            eachVisible(sbn, l -> l.onNotificationRemoved(new Holder(sbn), u, new NotificationStats(), reason, 0));
        });
    }
    private static void eachVisible(StatusBarNotification sbn, Call c) {
        List<Info> l;
        synchronized (LOCK) { l = new ArrayList<>(BOUND.values()); }
        for (Info i : l) {
            INotificationListener x = i.listener;
            if (x != null && visible(i, sbn)) try { c.on(x); } catch (RemoteException e) { i.gone(); }
        }
    }
}
