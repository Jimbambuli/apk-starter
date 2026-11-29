package probe;

import android.content.pm.PackageManager;
import android.os.Binder;
import android.os.Parcel;
import android.os.RemoteException;

/**
 * System services that every Android device has, answering as AOSP does on a device without the hardware or the
 * optional component (so getSystemService does not return null and apps do not fail on the first call).
 * Unlisted methods: not implemented (logged once).
 */
final class Services {
    /** UiModeManagerService with AOSP defaults: normal mode type, config_defaultNightMode 1 (no), config_lockDayNightMode
     *  true (setNightMode needs MODIFY_DAY_NIGHT_MODE), contrast 0, force invert off. No car mode, no projection. */
    static final class UiMode extends android.app.IUiModeManager.Stub {
        int night = android.app.UiModeManager.MODE_NIGHT_NO;
        UiMode() { super(Broker.ENF); }
        @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
        }
        public void addCallback(android.app.IUiModeManagerCallback cb, int userId) {}   // the values never change here
        public void removeCallback(android.app.IUiModeManagerCallback cb, int userId) {}
        public int getCurrentModeType(int displayId) { return android.content.res.Configuration.UI_MODE_TYPE_NORMAL; }
        public synchronized void setNightMode(int mode) {
            if (Am.checkComponentPermission(android.Manifest.permission.MODIFY_DAY_NIGHT_MODE, Binder.getCallingPid(), Binder.getCallingUid(), 0, -1, true)
                    != PackageManager.PERMISSION_GRANTED) { D.log("broker: uimode: Night mode locked, requires MODIFY_DAY_NIGHT_MODE permission"); return; }
            night = mode;   // not applied to running configurations (not built)
        }
        public synchronized int getNightMode(int displayId) { return night; }
        public void setApplicationNightMode(int mode) { Broker.who("uimode.setApplicationNightMode"); }   // per-app override: not applied yet
        public boolean isUiModeLocked() { return false; }
        public boolean isNightModeLocked() { return true; }
        public int getActiveProjectionTypes() { return 0; }
        public java.util.List<String> getProjectingPackages(int type) { return new java.util.ArrayList<>(); }
        public float getContrast(int userId) { return 0f; }
        public int getForceInvertState(int userId) { return android.app.UiModeManager.FORCE_INVERT_TYPE_OFF; }
        public int getForceInvertOverrideState(int userId, String pkg) { return 0; }
    }

    /** ConnectivityService of a device without network interfaces: no networks, no default network; requests and
     *  listens are registered (unique request ids) and never called back; metered as AOSP without an active network. */
    static final class Connectivity extends android.net.IConnectivityManager.Stub {
        final java.util.concurrent.atomic.AtomicInteger ids = new java.util.concurrent.atomic.AtomicInteger(1);
        @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
        }
        static void enforceAccess() {   // ConnectivityService.enforceAccessPermission
            if (Am.checkComponentPermission(android.Manifest.permission.ACCESS_NETWORK_STATE, Binder.getCallingPid(), Binder.getCallingUid(), 0, -1, true)
                    != PackageManager.PERMISSION_GRANTED)
                throw new SecurityException(Binder.getCallingUid() + " does not have android.permission.ACCESS_NETWORK_STATE.");
        }
        public android.net.Network getActiveNetwork() { enforceAccess(); return null; }
        public android.net.Network getActiveNetworkForUid(int uid, boolean ib) { enforceAccess(); return null; }
        public android.net.NetworkInfo getActiveNetworkInfo() { enforceAccess(); return null; }
        public android.net.NetworkInfo getActiveNetworkInfoForUid(int uid, boolean ib) { enforceAccess(); return null; }
        public android.net.NetworkInfo getNetworkInfo(int type) { enforceAccess(); return null; }
        public android.net.NetworkInfo getNetworkInfoForUid(android.net.Network n, int uid, boolean ib) { enforceAccess(); return null; }
        public android.net.NetworkInfo[] getAllNetworkInfo() { enforceAccess(); return new android.net.NetworkInfo[0]; }
        public android.net.Network getNetworkForType(int type) { enforceAccess(); return null; }
        public android.net.Network[] getAllNetworks() { enforceAccess(); return new android.net.Network[0]; }
        public android.net.LinkProperties getLinkProperties(android.net.Network n) { enforceAccess(); return null; }
        public android.net.NetworkCapabilities getNetworkCapabilities(android.net.Network n, String pkg, String tag) { enforceAccess(); return null; }
        public boolean isActiveNetworkMetered() { enforceAccess(); return true; }
        public android.net.ProxyInfo getGlobalProxy() { return null; }
        public android.net.ProxyInfo getProxyForNetwork(android.net.Network n) { return null; }
        /** As ConnectivityService: new NetworkRequest(nc, legacyType, nextNetworkRequestId(), Type.values()[type]) (hidden). */
        android.net.NetworkRequest request(android.net.NetworkCapabilities nc, int legacy, int type) {
            try {
                Class<?> t = Class.forName("android.net.NetworkRequest$Type");
                Object ty = t.getEnumConstants()[type];
                return (android.net.NetworkRequest) android.net.NetworkRequest.class
                        .getConstructor(android.net.NetworkCapabilities.class, int.class, int.class, t)
                        .newInstance(new android.net.NetworkCapabilities(nc), legacy, ids.getAndIncrement(), ty);
            } catch (ReflectiveOperationException e) { throw new IllegalStateException(e); }
        }
        public android.net.NetworkRequest requestNetwork(int uid, android.net.NetworkCapabilities nc, int reqType, android.os.Messenger m,
                int timeout, android.os.IBinder b, int legacy, int flags, String pkg, String tag, int declared) {
            enforceAccess();
            Broker.who("connectivity.requestNetwork");
            return request(nc != null ? nc : new android.net.NetworkCapabilities(), legacy, reqType);
        }
        public android.net.NetworkRequest listenForNetwork(android.net.NetworkCapabilities nc, android.os.Messenger m, android.os.IBinder b,
                int flags, String pkg, String tag, int declared) {
            enforceAccess();
            Broker.who("connectivity.listenForNetwork");
            return request(nc, -1, 1);   // ConnectivityManager.TYPE_NONE (hidden), Type.LISTEN
        }
        public void releaseNetworkRequest(android.net.NetworkRequest r) {}
        public boolean isDefaultNetworkActive() { return false; }
        public int getRestrictBackgroundStatusByCaller() { return android.net.ConnectivityManager.RESTRICT_BACKGROUND_STATUS_DISABLED; }
        public long getEnabledConnectivityManagerFeatures() { return 0; }   // neither optional callback feature
    }

    /** TextServicesManagerService with no spell checker installed (AOSP default setting: spell checker enabled). */
    static final class TextServices extends com.android.internal.textservice.ITextServicesManager.Stub {
        @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
        }
        public android.view.textservice.SpellCheckerInfo getCurrentSpellChecker(int u, String locale) { return null; }
        public android.view.textservice.SpellCheckerSubtype getCurrentSpellCheckerSubtype(int u, boolean implicit) { return null; }
        public void getSpellCheckerService(int u, String sci, String locale, com.android.internal.textservice.ITextServicesSessionListener ts,
                com.android.internal.textservice.ISpellCheckerSessionListener sc, android.os.Bundle b, int attrs) {}   // unknown id: no answer, as AOSP
        public void finishSpellCheckerService(int u, com.android.internal.textservice.ISpellCheckerSessionListener l) {}
        public boolean isSpellCheckerEnabled(int u) { return true; }
        public android.view.textservice.SpellCheckerInfo[] getEnabledSpellCheckers(int u) { return new android.view.textservice.SpellCheckerInfo[0]; }
    }

    /** StorageManagerService: the primary emulated shared storage of user 0 (/storage/emulated/0, mounted), app
     *  directories under it created by mkdirs as AOSP (path check KNOWN_APP_DIR_PATHS). Scoped storage (FUSE) is not
     *  built: every app sees the whole shared storage. No other volumes. */
    static final class Storage extends android.os.storage.IStorageManager.Stub {
        static final java.util.regex.Pattern KNOWN_APP_DIR_PATHS = java.util.regex.Pattern.compile(
                "(?i)(^/storage/[^/]+/(?:([0-9]+)/)?Android/(?:data|media|obb|sandbox)/)([^/]+)(/.*)?");
        Storage() { super(Broker.ENF); }
        @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
        }
        public android.os.storage.StorageVolume[] getVolumeList(int userId, String pkg, int flags) {
            return new android.os.storage.StorageVolume[] { new android.os.storage.StorageVolume("emulated;" + userId,
                    new java.io.File("/storage/emulated/" + userId), new java.io.File("/data/media/" + userId), "Internal shared storage",
                    true, false, true, false, false, 0, android.os.UserHandle.of(userId), null, null, android.os.Environment.MEDIA_MOUNTED) };
        }
        public void mkdirs(String pkg, String appPath) {
            int uid = Binder.getCallingUid();
            Pm.Pkg k = Broker.pm.forUid(uid);
            if (k == null || !k.name.equals(pkg)) throw new SecurityException("Package " + pkg + " does not belong to " + uid);
            String p = new java.io.File(appPath).getAbsolutePath();   // as AOSP getCanonicalFile (no symlinks here)
            if (!p.endsWith("/")) p += "/";
            java.util.regex.Matcher m = KNOWN_APP_DIR_PATHS.matcher(p);
            if (!m.matches()) throw new SecurityException("Invalid mkdirs path: " + appPath + " is not a known app path.");
            if (!m.group(3).equals(pkg)) throw new SecurityException("Invalid mkdirs path: " + appPath + " does not contain calling package " + pkg);
            if (m.group(2) != null && !m.group(2).equals(Integer.toString(android.os.UserHandle.getUserId(uid))))
                throw new SecurityException("Invalid mkdirs path: " + appPath + " does not match calling user id");
            if (!new java.io.File(p).isDirectory() && !new java.io.File(p).mkdirs()) throw new IllegalStateException("Failed to prepare " + appPath);
        }
    }

    /** ShortcutService without a launcher that supports pinning: dynamic shortcuts kept per package (memory only),
     *  AOSP default limits (15 per activity, 10 updates per 24 h interval, icons 96 dp). */
    static final class Shortcuts extends android.content.pm.IShortcutService.Stub {
        final java.util.Map<String, java.util.LinkedHashMap<String, android.content.pm.ShortcutInfo>> dyn = new java.util.HashMap<>();
        @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
        }
        synchronized java.util.LinkedHashMap<String, android.content.pm.ShortcutInfo> of(String pkg) {
            Pm.Pkg k = Broker.pm.forUid(Binder.getCallingUid());
            if (k == null || !k.name.equals(pkg)) throw new SecurityException("Calling package name mismatch");
            return dyn.computeIfAbsent(pkg, x -> new java.util.LinkedHashMap<>());
        }
        @SuppressWarnings("unchecked")
        static java.util.List<android.content.pm.ShortcutInfo> list(android.content.pm.ParceledListSlice l) { return l == null ? new java.util.ArrayList<>() : l.getList(); }
        public boolean setDynamicShortcuts(String pkg, android.content.pm.ParceledListSlice l, int u) {
            java.util.LinkedHashMap<String, android.content.pm.ShortcutInfo> m = of(pkg);
            synchronized (this) { m.clear(); for (android.content.pm.ShortcutInfo si : list(l)) m.put(si.getId(), si); }
            return true;
        }
        public boolean addDynamicShortcuts(String pkg, android.content.pm.ParceledListSlice l, int u) {
            java.util.LinkedHashMap<String, android.content.pm.ShortcutInfo> m = of(pkg);
            synchronized (this) { for (android.content.pm.ShortcutInfo si : list(l)) m.put(si.getId(), si); }
            return true;
        }
        public void pushDynamicShortcut(String pkg, android.content.pm.ShortcutInfo si, int u) { java.util.LinkedHashMap<String, android.content.pm.ShortcutInfo> m = of(pkg); synchronized (this) { m.put(si.getId(), si); } }
        public void removeDynamicShortcuts(String pkg, java.util.List<String> ids, int u) { java.util.LinkedHashMap<String, android.content.pm.ShortcutInfo> m = of(pkg); synchronized (this) { m.keySet().removeAll(ids); } }
        public void removeLongLivedShortcuts(String pkg, java.util.List<String> ids, int u) { removeDynamicShortcuts(pkg, ids, u); }
        public void removeAllDynamicShortcuts(String pkg, int u) { java.util.LinkedHashMap<String, android.content.pm.ShortcutInfo> m = of(pkg); synchronized (this) { m.clear(); } }
        public boolean updateShortcuts(String pkg, android.content.pm.ParceledListSlice l, int u) {
            java.util.LinkedHashMap<String, android.content.pm.ShortcutInfo> m = of(pkg);
            synchronized (this) { for (android.content.pm.ShortcutInfo si : list(l)) if (m.containsKey(si.getId())) m.put(si.getId(), si); }
            return true;
        }
        public android.content.pm.ParceledListSlice getShortcuts(String pkg, int matchFlags, int u) {
            java.util.LinkedHashMap<String, android.content.pm.ShortcutInfo> m = of(pkg);
            synchronized (this) {
                return new android.content.pm.ParceledListSlice<>((matchFlags & android.content.pm.ShortcutManager.FLAG_MATCH_DYNAMIC) != 0
                        ? new java.util.ArrayList<>(m.values()) : new java.util.ArrayList<android.content.pm.ShortcutInfo>());
            }
        }
        public boolean requestPinShortcut(String pkg, android.content.pm.ShortcutInfo si, android.content.IntentSender r, int u) { return false; }
        public boolean isRequestPinItemSupported(int user, int type) { return false; }
        public int getMaxShortcutCountPerActivity(String pkg, int u) { return 15; }
        public int getRemainingCallCount(String pkg, int u) { return 10; }
        public long getRateLimitResetTime(String pkg, int u) { return System.currentTimeMillis() + 24L * 3600 * 1000; }
        public int getIconMaxDimensions(String pkg, int u) { return 96 * 320 / 160; }   // 96 dp at the broker's 320 dpi
        public void reportShortcutUsed(String pkg, String id, int u) {}
    }

    /** NotificationManagerService without a notification shade: channels and groups per package (memory only), posted
     *  notifications are kept as active (getAppActiveNotifications) and logged, not shown (desktop bridge not built).
     *  Posting needs POST_NOTIFICATIONS for targetSdk 33+ (otherwise dropped, as AOSP). No zen mode, no bubbles. */
    static final class Notifications extends android.app.INotificationManager.Stub {
        final java.util.Map<String, java.util.LinkedHashMap<String, android.app.NotificationChannel>> channels = new java.util.HashMap<>();
        final java.util.Map<String, java.util.LinkedHashMap<String, android.app.NotificationChannelGroup>> groups = new java.util.HashMap<>();
        final java.util.Map<String, android.service.notification.StatusBarNotification> active = new java.util.LinkedHashMap<>();
        static Notifications INSTANCE;
        Notifications() {
            super(Broker.ENF);
            INSTANCE = this;
            DesktopNotifications.onClick = this::clicked;
            DesktopNotifications.onClosed = k -> { synchronized (this) { active.remove(k); } };
        }
        @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
        }
        static Pm.Pkg own(String pkg) {   // NotificationManagerService.checkCallerIsSystemOrSameApp
            Pm.Pkg k = Broker.pm.forUid(Binder.getCallingUid());
            if (UserHandleAppId() >= android.os.Process.FIRST_APPLICATION_UID && (k == null || !k.name.equals(pkg)))
                throw new SecurityException("Disallowed call for uid " + Binder.getCallingUid());
            return k != null && k.name.equals(pkg) ? k : Broker.pm.byName.get(pkg);
        }
        static int UserHandleAppId() { return android.os.UserHandle.getAppId(Binder.getCallingUid()); }
        static <T extends android.os.Parcelable> android.content.pm.ParceledListSlice<T> slice(java.util.Collection<T> c) { return new android.content.pm.ParceledListSlice<>(new java.util.ArrayList<>(c)); }
        @SuppressWarnings("unchecked") static <T> java.util.List<T> list(android.content.pm.ParceledListSlice l) { return l == null ? new java.util.ArrayList<>() : l.getList(); }
        public synchronized void createNotificationChannels(String pkg, android.content.pm.ParceledListSlice l) {
            own(pkg); java.util.LinkedHashMap<String, android.app.NotificationChannel> m = channels.computeIfAbsent(pkg, x -> new java.util.LinkedHashMap<>());
            for (Object o : list(l)) { android.app.NotificationChannel c = (android.app.NotificationChannel) o; m.putIfAbsent(c.getId(), c); }
        }
        public synchronized void createNotificationChannelGroups(String pkg, android.content.pm.ParceledListSlice l) {
            own(pkg); java.util.LinkedHashMap<String, android.app.NotificationChannelGroup> m = groups.computeIfAbsent(pkg, x -> new java.util.LinkedHashMap<>());
            for (Object o : list(l)) { android.app.NotificationChannelGroup g = (android.app.NotificationChannelGroup) o; m.put(g.getId(), g); }
        }
        public synchronized android.app.NotificationChannel getNotificationChannel(String callingPkg, int u, String pkg, String id) {
            own(pkg); java.util.LinkedHashMap<String, android.app.NotificationChannel> m = channels.get(pkg); return m == null ? null : m.get(id);
        }
        public synchronized android.content.pm.ParceledListSlice getNotificationChannels(String callingPkg, String pkg, int u) {
            own(pkg); java.util.LinkedHashMap<String, android.app.NotificationChannel> m = channels.get(pkg);
            return slice(m == null ? new java.util.ArrayList<android.app.NotificationChannel>() : m.values());
        }
        public synchronized void deleteNotificationChannel(String pkg, String id) { own(pkg); if (channels.containsKey(pkg)) channels.get(pkg).remove(id); }
        public synchronized void deleteNotificationChannelGroup(String pkg, String id) { own(pkg); if (groups.containsKey(pkg)) groups.get(pkg).remove(id); }
        public synchronized android.app.NotificationChannelGroup getNotificationChannelGroup(String pkg, String id) {
            own(pkg); return groups.containsKey(pkg) ? groups.get(pkg).get(id) : null;
        }
        public synchronized android.content.pm.ParceledListSlice getNotificationChannelGroups(String pkg) {
            own(pkg); return slice(groups.containsKey(pkg) ? groups.get(pkg).values() : new java.util.ArrayList<android.app.NotificationChannelGroup>());
        }
        public boolean areNotificationsEnabledForPackage(String pkg, int uid) {
            Pm.Pkg k = Broker.pm.byName.get(pkg);
            if (k == null) return false;
            return k.p.applicationInfo.targetSdkVersion < 33 || k.granted.contains(android.Manifest.permission.POST_NOTIFICATIONS);
        }
        public boolean areNotificationsEnabled(String pkg) { own(pkg); return areNotificationsEnabledForPackage(pkg, Binder.getCallingUid()); }
        public void enqueueNotificationWithTag(String pkg, String opPkg, String tag, int id, android.app.Notification n, int u) {
            own(pkg);
            if (!areNotificationsEnabledForPackage(pkg, Binder.getCallingUid())) { D.log("broker: notification of " + pkg + " id " + id + " dropped (notifications disabled)"); return; }
            long ident = Binder.clearCallingIdentity();
            try { post(pkg, Broker.pm.byName.get(pkg).uid, tag, id, n); } finally { Binder.restoreCallingIdentity(ident); }
        }
        /** NotificationManagerService.enqueueNotificationInternal (also for foreground services): kept and shown on the desktop. */
        static void post(String pkg, int uid, String tag, int id, android.app.Notification n) {
            String key = pkg + "|" + tag + "|" + id;
            synchronized (INSTANCE) {
                INSTANCE.active.put(key, new android.service.notification.StatusBarNotification(pkg, pkg, id, tag, uid, 0, n,
                        android.os.UserHandle.of(0), null, System.currentTimeMillis()));
            }
            CharSequence title = n.extras != null ? n.extras.getCharSequence(android.app.Notification.EXTRA_TITLE) : null;
            D.log("broker: notification of " + pkg + " id " + id + " \"" + title + "\"");
            DesktopNotifications.HANDLER.post(() -> {   // resources (label, icon) need a Looper thread; gdbus does not block the app
                Pm.Pkg k = Broker.pm.byName.get(pkg);
                CharSequence label = k.p.applicationInfo.nonLocalizedLabel != null ? k.p.applicationInfo.nonLocalizedLabel : pkg;
                try { label = D.systemContext().createPackageContext(pkg, 0).getApplicationInfo().loadLabel(D.systemContext().getPackageManager()); }
                catch (Throwable e) { /* package label not loadable: package name */ }
                DesktopNotifications.show(key, label.toString(), DesktopNotifications.icon(key, pkg, n), n);
            });
        }
        /** Click on the desktop notification: its contentIntent as the creator; FLAG_AUTO_CANCEL removes it (NotificationManagerService). */
        void clicked(String key) {
            android.service.notification.StatusBarNotification sbn;
            synchronized (this) { sbn = active.get(key); }
            if (sbn == null) return;
            android.app.Notification n = sbn.getNotification();
            D.log("broker: notification " + key + " clicked");
            PendingIntents.Pir r = n.contentIntent != null ? PendingIntents.pir(n.contentIntent.getTarget()) : null;
            if (r != null) r.sendInner(0, null, null, null, null, null);
            if ((n.flags & android.app.Notification.FLAG_AUTO_CANCEL) != 0) {
                synchronized (this) { active.remove(key); }
                DesktopNotifications.close(key);
            }
        }
        public void cancelNotificationWithTag(String pkg, String opPkg, String tag, int id, int u) {
            own(pkg); synchronized (this) { active.remove(pkg + "|" + tag + "|" + id); }
            DesktopNotifications.HANDLER.post(() -> DesktopNotifications.close(pkg + "|" + tag + "|" + id));
        }
        public void cancelAllNotifications(String pkg, int u) {
            own(pkg);
            java.util.List<String> keys = new java.util.ArrayList<>();
            synchronized (this) { for (String k : active.keySet()) if (k.startsWith(pkg + "|")) keys.add(k); active.keySet().removeAll(keys); }
            DesktopNotifications.HANDLER.post(() -> { for (String k : keys) DesktopNotifications.close(k); });
        }
        public synchronized android.content.pm.ParceledListSlice getAppActiveNotifications(String pkg, int u) {
            own(pkg); java.util.List<android.service.notification.StatusBarNotification> l = new java.util.ArrayList<>();
            for (java.util.Map.Entry<String, android.service.notification.StatusBarNotification> e : active.entrySet()) if (e.getKey().startsWith(pkg + "|")) l.add(e.getValue());
            return slice(l);
        }
        public boolean areBubblesAllowed(String pkg) { return false; }
        public int getBubblePreferenceForPackage(String pkg, int uid) { return android.app.NotificationManager.BUBBLE_PREFERENCE_NONE; }
        public void silenceNotificationSound() {}
        public int getZenMode() { return android.provider.Settings.Global.ZEN_MODE_OFF; }
        public boolean isNotificationPolicyAccessGranted(String pkg) { return false; }
        public boolean canNotifyAsPackage(String callingPkg, String targetPkg, int u) { return false; }
    }

    /**
     * SearchManagerService: an activity's searchable configuration (meta-data android.app.searchable, read as Searchables
     * does); no global or web search activity is installed.
     */
    static final class Search extends android.app.ISearchManager.Stub {
        @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
        }
        public android.app.SearchableInfo getSearchableInfo(android.content.ComponentName cn) {
            Broker.who("search.getSearchableInfo");
            if (cn == null) return null;
            long id = Binder.clearCallingIdentity();
            try {
                android.content.pm.ActivityInfo ai = Broker.pm.getActivityInfo(cn, android.content.pm.PackageManager.GET_META_DATA, 0);
                return ai == null ? null : android.app.SearchableInfo.getActivityMetaData(D.systemContext(), ai, 0);
            } catch (Throwable e) {
                D.log("broker: searchable of " + cn + ": " + e);
                return null;
            } finally {
                Binder.restoreCallingIdentity(id);
            }
        }
        public java.util.List<android.app.SearchableInfo> getSearchablesInGlobalSearch() { return new java.util.ArrayList<>(); }
        public java.util.List<android.content.pm.ResolveInfo> getGlobalSearchActivities() { return new java.util.ArrayList<>(); }
        public android.content.ComponentName getGlobalSearchActivity() { return null; }
        public android.content.ComponentName getWebSearchActivity() { return null; }
    }
}
