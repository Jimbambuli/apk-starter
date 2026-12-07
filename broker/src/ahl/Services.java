package ahl;

import android.content.pm.PackageManager;
import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;

/**
 * System services that every Android device has, answering as AOSP does on a device without the hardware or the
 * optional component (so getSystemService does not return null and apps do not fail on the first call).
 * Unlisted methods: not implemented (logged once).
 */
final class Services {
    /** UiModeManagerService: normal mode type, night mode and contrast of the desktop (DesktopLook), config_lockDayNightMode
     *  true (setNightMode needs MODIFY_DAY_NIGHT_MODE; its yes or no then holds), force invert off, car mode by priority (for Telecom's car mode
     *  in-call UI; configurations do not change). No projection. */
    static final class UiMode extends android.app.IUiModeManager.Stub {
        static final android.os.RemoteCallbackList<android.app.IUiModeManagerCallback> CALLBACKS = new android.os.RemoteCallbackList<>();
        int night = -1;   // set with MODIFY_DAY_NIGHT_MODE, else the desktop's
        UiMode() { super(Broker.ENF); }
        @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
        }
        public void addCallback(android.app.IUiModeManagerCallback cb, int userId) { CALLBACKS.register(cb); }
        public void removeCallback(android.app.IUiModeManagerCallback cb, int userId) { CALLBACKS.unregister(cb); }
        /** UiModeManagerService.ContrastObserver: every callback hears the new contrast. */
        static synchronized void contrastChanged(float c) {
            for (int i = CALLBACKS.beginBroadcast() - 1; i >= 0; i--) try { CALLBACKS.getBroadcastItem(i).notifyContrastChanged(c); } catch (RemoteException e) { }
            CALLBACKS.finishBroadcast();
        }
        public synchronized int getCurrentModeType(int displayId) { return car.isEmpty() ? android.content.res.Configuration.UI_MODE_TYPE_NORMAL : android.content.res.Configuration.UI_MODE_TYPE_CAR; }
        private final java.util.TreeMap<Integer, String> car = new java.util.TreeMap<>();   // mCarModePackagePriority
        public void enableCarMode(int flags, int priority, String pkg) {
            if (priority != android.app.UiModeManager.DEFAULT_PRIORITY && Am.checkComponentPermission(android.Manifest.permission.ENTER_CAR_MODE_PRIORITIZED,
                    Binder.getCallingPid(), Binder.getCallingUid(), 0, -1, true) != PackageManager.PERMISSION_GRANTED)
                throw new SecurityException("Enabling car mode with a priority requires permission ENTER_CAR_MODE_PRIORITIZED");
            if (Binder.getCallingUid() != android.os.Process.SHELL_UID) legit(pkg);
            synchronized (this) { if (car.containsKey(priority)) return; car.put(priority, pkg); }
            carMode(true, priority, pkg);
        }
        public void disableCarMode(int flags) { disableCarModeByCallingPackage(flags, null); }
        /** Allowed at the default priority, at the caller's own priority, or (only the system) at all of them. */
        public void disableCarModeByCallingPackage(int flags, String pkg) {
            int uid = Binder.getCallingUid();
            boolean system = uid == android.os.Process.SYSTEM_UID || uid == android.os.Process.myUid();
            if (!system && uid != android.os.Process.SHELL_UID) legit(pkg);
            boolean all = system && (flags & android.app.UiModeManager.DISABLE_CAR_MODE_ALL_PRIORITIES) != 0;
            java.util.Map<Integer, String> gone = new java.util.TreeMap<>();
            synchronized (this) {
                int priority = android.app.UiModeManager.DEFAULT_PRIORITY;
                for (java.util.Map.Entry<Integer, String> e : car.entrySet()) if (e.getValue().equals(pkg)) { priority = e.getKey(); break; }
                if (all) { gone.putAll(car); car.clear(); }
                else if (priority == android.app.UiModeManager.DEFAULT_PRIORITY || pkg != null && pkg.equals(car.get(priority))) { car.remove(priority); gone.put(priority, pkg); }
            }
            gone.forEach((priority, p) -> carMode(false, priority, p));
        }
        private static void legit(String pkg) {
            Pm.Pkg k = pkg == null ? null : Am.pm.byName.get(pkg);
            if (k == null || k.uid != Binder.getCallingUid()) throw new SecurityException("Caller claimed bogus packageName: " + pkg + ".");
        }
        /** notifyCarModeEnabled/Disabled (HANDLE_CAR_MODE_CHANGES): Telecom's CarModeTracker hears them (SystemStateHelper). */
        private static void carMode(boolean on, int priority, String pkg) {
            android.content.Intent i = new android.content.Intent(on ? android.app.UiModeManager.ACTION_ENTER_CAR_MODE_PRIORITIZED : android.app.UiModeManager.ACTION_EXIT_CAR_MODE_PRIORITIZED)
                    .putExtra(android.app.UiModeManager.EXTRA_CALLING_PACKAGE, pkg).putExtra(android.app.UiModeManager.EXTRA_PRIORITY, priority);
            long t = Binder.clearCallingIdentity();
            try {
                BroadcastQueue.broadcast(null, i, null, null, 0, null, null, new String[] {android.Manifest.permission.HANDLE_CAR_MODE_CHANGES}, null, null, false, false,
                        android.os.Process.SYSTEM_UID, android.os.Process.myPid(), 0);
            } finally { Binder.restoreCallingIdentity(t); }
        }
        /** setNightMode with MODIFY_DAY_NIGHT_MODE: yes and no hold for the configuration (updateLocked), auto follows the
         *  desktop (its own schedule); a custom schedule is kept, the desktop's mode holds for it (no twilight here) */
        public void setNightMode(int mode) {
            if (Am.checkComponentPermission(android.Manifest.permission.MODIFY_DAY_NIGHT_MODE, Binder.getCallingPid(), Binder.getCallingUid(), 0, -1, true)
                    != PackageManager.PERMISSION_GRANTED) { D.log("broker: uimode: Night mode locked, requires MODIFY_DAY_NIGHT_MODE permission"); return; }
            if (mode < android.app.UiModeManager.MODE_NIGHT_AUTO || mode > android.app.UiModeManager.MODE_NIGHT_CUSTOM) throw new IllegalArgumentException("Unknown mode: " + mode);
            boolean before = night();
            synchronized (this) { night = mode; }
            if (night() != before) {
                long t = Binder.clearCallingIdentity();
                try { Am.configurationChanged(); } finally { Binder.restoreCallingIdentity(t); }
            }
        }
        public synchronized int getNightMode(int displayId) { return night >= 0 ? night : DesktopLook.night() ? android.app.UiModeManager.MODE_NIGHT_YES : android.app.UiModeManager.MODE_NIGHT_NO; }
        /** whether the configuration is night (Am.config): the mode set, else the desktop's */
        static boolean night() {
            UiMode u = (UiMode) Broker.SERVICES.get("uimode");
            int n;
            synchronized (u == null ? UiMode.class : u) { n = u == null ? -1 : u.night; }
            return n == android.app.UiModeManager.MODE_NIGHT_YES || n != android.app.UiModeManager.MODE_NIGHT_NO && DesktopLook.night();
        }
        /** UiModeManagerService.Shell: `night [yes|no|auto]` sets and prints the night mode, for the shell (and root) */
        @Override public void onShellCommand(java.io.FileDescriptor in, java.io.FileDescriptor out, java.io.FileDescriptor err, String[] a,
                android.os.ShellCallback sc, android.os.ResultReceiver rr) {
            new ShellCmd() {
                @Override public int onCommand(String cmd) {
                    if (cmd == null) return handleDefaultCommands(cmd);
                    if (!cmd.equals("night")) return unknown(cmd, "night");
                    String m = getNextArg();
                    if (m != null) {
                        int mode = m.equals("yes") ? android.app.UiModeManager.MODE_NIGHT_YES : m.equals("no") ? android.app.UiModeManager.MODE_NIGHT_NO
                                : m.equals("auto") ? android.app.UiModeManager.MODE_NIGHT_AUTO : -1;
                        if (mode < 0) { getErrPrintWriter().println("Error: mode must be 'yes', 'no', 'auto'"); return -1; }
                        setNightMode(mode);
                    }
                    int n = getNightMode(0);
                    getOutPrintWriter().println("Night mode: " + (n == android.app.UiModeManager.MODE_NIGHT_YES ? "yes" : n == android.app.UiModeManager.MODE_NIGHT_NO ? "no"
                            : n == android.app.UiModeManager.MODE_NIGHT_AUTO ? "auto" : n == android.app.UiModeManager.MODE_NIGHT_CUSTOM ? "custom_schedule" : "unknown"));
                    return 0;
                }
            }.run(this, in, out, err, a, sc, rr);
        }
        public void setApplicationNightMode(int mode) { Broker.who("uimode.setApplicationNightMode"); }   // per-app override: not applied yet
        public boolean isUiModeLocked() { return false; }
        public boolean isNightModeLocked() { return true; }
        /** UiModeManagerService's projection: per type the packages that hold it (automotive: one), each until it releases
         *  it or its binder dies; TOGGLE_AUTOMOTIVE_PROJECTION for the automotive type; listeners per type; the
         *  automotive listener of Telecom's SystemStateHelper tells its CarModeTracker. */
        private final java.util.Map<Integer, java.util.Map<String, IBinder>> projections = new java.util.HashMap<>();
        private final java.util.Map<Integer, android.os.RemoteCallbackList<android.app.IOnProjectionStateChangedListener>> projectionListeners = new java.util.HashMap<>();
        private static void projectionType(int type) {
            if (type == 0 || Integer.bitCount(type) != 1) throw new IllegalArgumentException("Must specify exactly one projection type.");
            if (type == android.app.UiModeManager.PROJECTION_TYPE_AUTOMOTIVE && Am.checkComponentPermission(android.Manifest.permission.TOGGLE_AUTOMOTIVE_PROJECTION,
                    Binder.getCallingPid(), Binder.getCallingUid(), 0, -1, true) != PackageManager.PERMISSION_GRANTED)
                throw new SecurityException("Requires TOGGLE_AUTOMOTIVE_PROJECTION");
        }
        public boolean requestProjection(IBinder binder, int type, String pkg) {
            legit(pkg);
            projectionType(type);
            synchronized (this) {
                java.util.Map<String, IBinder> h = projections.computeIfAbsent(type, t -> new java.util.LinkedHashMap<>());
                if (h.containsKey(pkg)) return true;
                if (type == android.app.UiModeManager.PROJECTION_TYPE_AUTOMOTIVE && !h.isEmpty()) return false;
                try { binder.linkToDeath(() -> releaseProjectionUnchecked(type, pkg), 0); } catch (RemoteException e) { return false; }
                h.put(pkg, binder);
            }
            projectionChanged(type);
            return true;
        }
        public boolean releaseProjection(int type, String pkg) {
            legit(pkg);
            projectionType(type);
            return releaseProjectionUnchecked(type, pkg);
        }
        private boolean releaseProjectionUnchecked(int type, String pkg) {
            synchronized (this) {
                java.util.Map<String, IBinder> h = projections.get(type);
                if (h == null || h.remove(pkg) == null) return false;
            }
            projectionChanged(type);
            return true;
        }
        private static void readProjectionState() {
            if (Am.checkComponentPermission(android.Manifest.permission.READ_PROJECTION_STATE, Binder.getCallingPid(), Binder.getCallingUid(), 0, -1, true) != PackageManager.PERMISSION_GRANTED)
                throw new SecurityException("Requires READ_PROJECTION_STATE");
        }
        public synchronized int getActiveProjectionTypes() {
            readProjectionState();
            int r = 0;
            for (java.util.Map.Entry<Integer, java.util.Map<String, IBinder>> e : projections.entrySet()) if (!e.getValue().isEmpty()) r |= e.getKey();
            return r;
        }
        public synchronized java.util.List<String> getProjectingPackages(int type) { readProjectionState(); return projecting(type); }
        /** populateWithRelevantActivePackageNames */
        private java.util.List<String> projecting(int type) {
            java.util.List<String> l = new java.util.ArrayList<>();
            for (java.util.Map.Entry<Integer, java.util.Map<String, IBinder>> e : projections.entrySet()) if ((e.getKey() & type) != 0) l.addAll(e.getValue().keySet());
            return l;
        }
        private synchronized int active(int type) {
            int r = 0;
            for (java.util.Map.Entry<Integer, java.util.Map<String, IBinder>> e : projections.entrySet()) if ((e.getKey() & type) != 0 && !e.getValue().isEmpty()) r |= e.getKey();
            return r;
        }
        public void addOnProjectionStateChangedListener(android.app.IOnProjectionStateChangedListener l, int type) {
            readProjectionState();
            if (type == 0) return;
            java.util.List<String> now;
            synchronized (this) {
                if (!projectionListeners.computeIfAbsent(type, t -> new android.os.RemoteCallbackList<>()).register(l)) return;
                now = projecting(type);
            }
            if (!now.isEmpty()) try { l.onProjectionStateChanged(active(type), now); } catch (RemoteException e) { }
        }
        public synchronized void removeOnProjectionStateChangedListener(android.app.IOnProjectionStateChangedListener l) {
            readProjectionState();
            for (android.os.RemoteCallbackList<android.app.IOnProjectionStateChangedListener> c : projectionListeners.values()) c.unregister(l);
        }
        /** onProjectionStateChangedLocked. */
        private void projectionChanged(int type) {
            java.util.List<java.util.Map.Entry<Integer, android.os.RemoteCallbackList<android.app.IOnProjectionStateChangedListener>>> ls;
            synchronized (this) { ls = new java.util.ArrayList<>(projectionListeners.entrySet()); }
            for (java.util.Map.Entry<Integer, android.os.RemoteCallbackList<android.app.IOnProjectionStateChangedListener>> e : ls) {
                if ((e.getKey() & type) == 0) continue;
                java.util.List<String> names;
                synchronized (this) { names = projecting(e.getKey()); }
                int act = active(e.getKey());
                android.os.RemoteCallbackList<android.app.IOnProjectionStateChangedListener> c = e.getValue();
                synchronized (c) {
                    for (int i = c.beginBroadcast() - 1; i >= 0; i--) try { c.getBroadcastItem(i).onProjectionStateChanged(act, names); } catch (RemoteException x) { }
                    c.finishBroadcast();
                }
            }
        }
        public float getContrast(int userId) { return DesktopLook.contrast(); }
        public int getForceInvertState(int userId) { return android.app.UiModeManager.FORCE_INVERT_TYPE_OFF; }
        public int getForceInvertOverrideState(int userId, String pkg) { return 0; }
        /** UiModeManagerService: the custom night times in microseconds of the day; never set here (setCustomNightMode*
         *  needs MODIFY_DAY_NIGHT_MODE and night mode is locked), so its defaults 22:00 and 06:00 */
        public long getCustomNightModeStart() { return java.time.LocalTime.of(22, 0).toNanoOfDay() / 1000; }
        public long getCustomNightModeEnd() { return java.time.LocalTime.of(6, 0).toNanoOfDay() / 1000; }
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
        /** TextServicesManagerService: Settings.Secure SPELL_CHECKER_ENABLED, default on */
        public boolean isSpellCheckerEnabled(int u) {
            long id = android.os.Binder.clearCallingIdentity();
            try { return android.provider.Settings.Secure.getInt(Broker.context.getContentResolver(), android.provider.Settings.Secure.SPELL_CHECKER_ENABLED, 1) != 0; }
            finally { android.os.Binder.restoreCallingIdentity(id); }
        }
        public android.view.textservice.SpellCheckerInfo[] getEnabledSpellCheckers(int u) { return new android.view.textservice.SpellCheckerInfo[0]; }
    }

    /** MediaMetricsManagerService: session ids; what is reported for them goes nowhere. */
    static final class MediaMetrics extends android.media.metrics.IMediaMetricsManager.Stub {
        static String id() {   // 96 bits
            byte[] b = new byte[12];
            new java.security.SecureRandom().nextBytes(b);
            return android.util.Base64.encodeToString(b, android.util.Base64.NO_PADDING | android.util.Base64.NO_WRAP | android.util.Base64.URL_SAFE);
        }
        public String getPlaybackSessionId(int u) { return id(); }
        public String getRecordingSessionId(int u) { return id(); }
        public String getTranscodingSessionId(int u) { return id(); }
        public String getEditingSessionId(int u) { return id(); }
        public String getBundleSessionId(int u) { return id(); }
        public void releaseSessionId(String s, int u) {}
        public void reportPlaybackMetrics(String s, android.media.metrics.PlaybackMetrics m, int u) {}
        public void reportBundleMetrics(String s, android.os.PersistableBundle m, int u) {}
        public void reportNetworkEvent(String s, android.media.metrics.NetworkEvent e, int u) {}
        public void reportPlaybackErrorEvent(String s, android.media.metrics.PlaybackErrorEvent e, int u) {}
        public void reportPlaybackStateEvent(String s, android.media.metrics.PlaybackStateEvent e, int u) {}
        public void reportTrackChangeEvent(String s, android.media.metrics.TrackChangeEvent e, int u) {}
        public void reportEditingEndedEvent(String s, android.media.metrics.EditingEndedEvent e, int u) {}
    }

    /** StorageManagerService: the primary emulated shared storage of user 0 (/storage/emulated/0, mounted), app
     *  directories under it created by mkdirs as AOSP (path check KNOWN_APP_DIR_PATHS). No FUSE: scoped storage is the
     *  sandbox's view (box.sh storage_view: an app sees its own directories, MediaProvider and ExternalStorageProvider all
     *  of it, with the desktop's folders). No other volumes. */
    static final class Storage extends android.os.storage.IStorageManager.Stub {
        /** StorageManagerService.mountProxyFileDescriptorBridge: AppFuse is a FUSE mount of vold; the broker's sandbox has no
         *  /dev/fuse and may not mount, so the bridge cannot be made: null, as AOSP when a new bridge fails (the caller's
         *  StorageManager.openProxyFileDescriptor throws IOException "Failed to mount proxy bridge"). RevocableFileDescriptor
         *  (BlobStoreSession.openWrite) needs it. */
        public com.android.internal.os.AppFuseMount mountProxyFileDescriptorBridge() {
            D.log("broker: storage: no AppFuse bridge (no FUSE in the sandbox) for uid " + android.os.Binder.getCallingUid());
            return null;
        }
        /** StorageManagerService's H_VOLUME_BROADCAST when the volume is mounted: ACTION_MEDIA_MOUNTED to the holders of
         *  WRITE_MEDIA_STORAGE (MediaProvider's MediaService scans the volume: files the desktop put into its folders).
         *  The volume is there from the start here; the broadcast goes when MediaProvider is first used, once per
         *  broker, so that the provider starts only on use; only to MediaProvider: for the others the volume was mounted
         *  all along (DownloadProvider would take it for a boot and reschedule, stopping a download that runs). */
        private static boolean mounted;
        private static final java.util.concurrent.CountDownLatch SCANNED = new java.util.concurrent.CountDownLatch(1);
        /** MediaService.onScanVolume of the primary volume is done (its ACTION_MEDIA_SCANNER_FINISHED, BroadcastQueue). */
        static void scanned() { SCANNED.countDown(); }
        /** As after a boot, users of MediaStore come after the mount's scan (at most CONTENT_PROVIDER_WAIT_TIMEOUT, 20 s):
         *  otherwise the scan inserts a file that is being written meanwhile (DownloadProvider: its insert of the finished
         *  download fails on the UNIQUE _data, the provider dies). Not MediaProvider itself, not the broker. */
        static void awaitMountScan(int uid, String mediaPkg) {
            if (SCANNED.getCount() == 0 || uid == android.os.Process.SYSTEM_UID || Broker.pm.forUid(uid) != null && Broker.pm.forUid(uid).name.equals(mediaPkg)) return;
            try { if (!SCANNED.await(20, java.util.concurrent.TimeUnit.SECONDS)) D.log("broker: the mount scan of MediaProvider still runs after 20 s"); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
        static void mountedOnce() {
            synchronized (Storage.class) { if (mounted) return; mounted = true; }
            android.os.storage.StorageVolume v = ((Storage) Broker.SERVICES.get("mount")).getVolumeList(0, "android", 0)[0];
            BroadcastQueue.system(new android.content.Intent(android.content.Intent.ACTION_MEDIA_MOUNTED, android.net.Uri.fromFile(v.getDirectory()))
                    .putExtra(android.os.storage.StorageVolume.EXTRA_STORAGE_VOLUME, v)
                    .setPackage(Broker.pm.resolveContentProvider(android.provider.MediaStore.AUTHORITY, 0, 0).packageName)
                    .addFlags(android.content.Intent.FLAG_RECEIVER_INCLUDE_BACKGROUND), false, Integer.MAX_VALUE,
                    new String[] {android.Manifest.permission.WRITE_MEDIA_STORAGE}, null);
            // StorageSessionController.notifyVolumeStateChanged: the ExternalStorageService of the media authority's
            // package hears that the volume is mounted (ExternalStorageServiceImpl: attach and scan it); without its
            // FUSE session, which is not started here
            Thread t = new Thread(() -> {
                try {
                    android.content.Context c = D.systemContext();
                    android.content.pm.ProviderInfo pi = Broker.pm.resolveContentProvider(android.provider.MediaStore.AUTHORITY, 0, 0);
                    java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
                    android.content.ServiceConnection sc = new android.content.ServiceConnection() {
                        @Override public void onServiceConnected(android.content.ComponentName n, android.os.IBinder b) {
                            try {
                                android.service.storage.IExternalStorageService.Stub.asInterface(b).notifyVolumeStateChanged(v.getId(), v,
                                        new android.os.RemoteCallback(r -> done.countDown()));
                            } catch (RemoteException e) { D.log("broker: volume state to " + n + ": " + e); done.countDown(); }
                        }
                        @Override public void onServiceDisconnected(android.content.ComponentName n) {}
                    };
                    android.content.Intent i = new android.content.Intent(android.service.storage.ExternalStorageService.SERVICE_INTERFACE).setPackage(pi.packageName);
                    java.util.concurrent.ExecutorService ex = java.util.concurrent.Executors.newSingleThreadExecutor();   // the main thread runs no Looper (Midi.Ctx)
                    if (c.bindService(i, android.content.Context.BIND_AUTO_CREATE, ex, sc)) {
                        D.log("broker: volume " + v.getId() + " mounted: " + (done.await(60, java.util.concurrent.TimeUnit.SECONDS) ? "told" : "no answer from") + " " + pi.packageName);
                        c.unbindService(sc); ex.shutdown();
                    } else D.log("broker: no ExternalStorageService in " + pi.packageName);
                } catch (Throwable e) { D.log("broker: volume state: " + e); }
            }, "volume state");
            t.setDaemon(true);
            t.start();
        }
        static final java.util.regex.Pattern KNOWN_APP_DIR_PATHS = java.util.regex.Pattern.compile(
                "(?i)(^/storage/[^/]+/(?:([0-9]+)/)?Android/(?:data|media|obb|sandbox)/)([^/]+)(/.*)?");
        Storage() { super(Broker.ENF); }
        /** StorageManagerService: credential-encrypted storage of the one user (0, always unlocked: the desktop session);
         *  StrictMode of system apps asks on access to /data/user/0 */
        public boolean isCeStorageUnlocked(int userId) { return userId == 0; }
        /** OBB containers: vold mounts them on a device; not here, so StorageManager's listener hears that it could not
         *  (OnObbStateChangeListener.ERROR_COULD_NOT_MOUNT), an unmount that nothing is mounted. */
        public void mountObb(String rawPath, String canonicalPath, android.os.storage.IObbActionListener token, int nonce, android.content.res.ObbInfo info) throws RemoteException {
            token.onObbResult(rawPath, nonce, android.os.storage.OnObbStateChangeListener.ERROR_COULD_NOT_MOUNT);
        }
        public void unmountObb(String rawPath, boolean force, android.os.storage.IObbActionListener token, int nonce) throws RemoteException {
            token.onObbResult(rawPath, nonce, android.os.storage.OnObbStateChangeListener.ERROR_NOT_MOUNTED);
        }
        public boolean isObbMounted(String rawPath) { return false; }
        public String getMountedObbPath(String rawPath) { return null; }
        @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
        }
        public android.os.storage.StorageVolume[] getVolumeList(int userId, String pkg, int flags) {
            return new android.os.storage.StorageVolume[] { new android.os.storage.StorageVolume("emulated;" + userId,
                    new java.io.File("/storage/emulated/" + userId), new java.io.File("/data/media/" + userId), "Internal shared storage",
                    true, false, true, false, false, 0, android.os.UserHandle.of(userId), null, null, android.os.Environment.MEDIA_MOUNTED) };
        }
        /** The same volume as VolumeInfo (ExternalStorageProvider's roots): emulated, primary, mounted for user 0, path
         *  /storage/emulated (getPathForUser: /storage/emulated/0, which box.sh binds to the broker's shared storage). */
        public android.os.storage.VolumeInfo[] getVolumes(int flags) {
            android.os.storage.VolumeInfo v = new android.os.storage.VolumeInfo(android.os.storage.VolumeInfo.ID_EMULATED_INTERNAL + ";0",
                    android.os.storage.VolumeInfo.TYPE_EMULATED, null, null);
            v.mountFlags = android.os.storage.VolumeInfo.MOUNT_FLAG_PRIMARY | android.os.storage.VolumeInfo.MOUNT_FLAG_VISIBLE_FOR_READ
                    | android.os.storage.VolumeInfo.MOUNT_FLAG_VISIBLE_FOR_WRITE;
            v.mountUserId = 0; v.state = android.os.storage.VolumeInfo.STATE_MOUNTED;
            v.path = "/storage/emulated"; v.internalPath = "/data/media";   // canonical in every sandbox (box.sh: AHL_PATHS)
            // addInternalVolumeLocked: the stub volume of internal storage (/data), e.g. for findPathForUuid(null)
            android.os.storage.VolumeInfo internal = new android.os.storage.VolumeInfo(android.os.storage.VolumeInfo.ID_PRIVATE_INTERNAL,
                    android.os.storage.VolumeInfo.TYPE_PRIVATE, null, null);
            internal.state = android.os.storage.VolumeInfo.STATE_MOUNTED; internal.path = android.os.Environment.getDataDirectory().getAbsolutePath();
            return new android.os.storage.VolumeInfo[] {internal, v};
        }
        /** StorageManagerService.enforceExternalStorageService: WRITE_MEDIA_STORAGE and the app of the "media" authority (MediaProvider). */
        static void enforceExternalStorageService() {
            int uid = Binder.getCallingUid();
            if (Am.checkComponentPermission(android.Manifest.permission.WRITE_MEDIA_STORAGE, Binder.getCallingPid(), uid, 0, -1, true)
                    != android.content.pm.PackageManager.PERMISSION_GRANTED) throw new SecurityException("uid " + uid + " lacks WRITE_MEDIA_STORAGE");
            long id = Binder.clearCallingIdentity();
            try {
                android.content.pm.ProviderInfo pi = Broker.pm.resolveContentProvider(android.provider.MediaStore.AUTHORITY, 0, 0);
                if (pi == null || android.os.UserHandle.getAppId(pi.applicationInfo.uid) != android.os.UserHandle.getAppId(uid))
                    throw new SecurityException("Only the ExternalStorageService is permitted");
            } finally { Binder.restoreCallingIdentity(id); }
        }
        /** The cloud media provider MediaProvider chose for the photo picker, per user (StorageManagerService); only apps
         *  that can see its package get it (here: every app, Pm.canPackageQuery). */
        final java.util.Map<Integer, String> cloud = new java.util.HashMap<>();
        public void setCloudMediaProvider(String authority) {
            enforceExternalStorageService();
            synchronized (cloud) { cloud.put(android.os.UserHandle.getUserId(Binder.getCallingUid()), authority); }
        }
        public String getCloudMediaProvider() {
            int uid = Binder.getCallingUid();
            String a;
            synchronized (cloud) { a = cloud.get(android.os.UserHandle.getUserId(uid)); }
            if (a == null) return null;
            long id = Binder.clearCallingIdentity();
            try {
                android.content.pm.ProviderInfo pi = Broker.pm.resolveContentProvider(a, 0, android.os.UserHandle.getUserId(uid));
                return pi == null ? null : a;   // no package visibility filtering here (Pm.canPackageQuery)
            } finally { Binder.restoreCallingIdentity(id); }
        }
        /** IO of apps is blocked by the FUSE daemon while it transcodes for them (StorageSessionController); there is no
         *  FUSE daemon here, so no app is ever blocked. */
        public void notifyAppIoBlocked(String volumeUuid, int uid, int tid, int reason) { enforceExternalStorageService(); }
        public void notifyAppIoResumed(String volumeUuid, int uid, int tid, int reason) { enforceExternalStorageService(); }
        public boolean isAppIoBlocked(String volumeUuid, int uid, int tid, int reason) { return false; }
        /** StorageManagerService.fixupAppDir (ContextImpl, when an app directory exists but is not writable): vold sets its
         *  owner; here every file of the shared storage is the user's, so only the path check (errors are logged there too). */
        public void fixupAppDir(String path) {
            java.util.regex.Matcher m = KNOWN_APP_DIR_PATHS.matcher(path);
            if (!m.matches()) D.log("broker: fixupAppDir: Path " + path + " is not a valid application-specific directory");
        }
        public android.os.ParcelFileDescriptor openProxyFileDescriptor(int mountId, int fileId, int mode) { return null; }
        /** No storage checkpoints (vold, A/B updates). */
        public boolean supportsCheckpoint() { return false; }
        /** StorageManagerService.getAllocatableBytes: the usable space of the volume's path less the low (aggressive: full)
         *  reserve; no clearable cache (StorageStatsService: quotas not supported, so the cache part is 0 as there). */
        public long getAllocatableBytes(String volumeUuid, int flags, String callingPackage) {
            if ((flags & android.os.storage.StorageManager.FLAG_ALLOCATE_AGGRESSIVE) != 0
                    && Am.checkComponentPermission(android.Manifest.permission.ALLOCATE_AGGRESSIVE, Binder.getCallingPid(), Binder.getCallingUid(), 0, -1, true) != PackageManager.PERMISSION_GRANTED)
                throw new SecurityException("uid " + Binder.getCallingUid() + " does not have " + android.Manifest.permission.ALLOCATE_AGGRESSIVE);
            if ((flags & android.os.storage.StorageManager.FLAG_ALLOCATE_CACHE_ONLY) != 0) return 0;
            android.os.storage.StorageManager sm;
            try { sm = D.systemContext().getSystemService(android.os.storage.StorageManager.class); } catch (Throwable e) { throw new IllegalStateException(e); }
            long id = Binder.clearCallingIdentity();
            try {
                java.io.File path = sm.findPathForUuid(volumeUuid);
                long reserved = (flags & android.os.storage.StorageManager.FLAG_ALLOCATE_AGGRESSIVE) != 0 ? sm.getStorageFullBytes(path) : sm.getStorageLowBytes(path);
                return Math.max(0, path.getUsableSpace() - reserved);
            } catch (java.io.IOException e) { throw new android.os.ParcelableException(e); }
            finally { Binder.restoreCallingIdentity(id); }
        }
        /** StorageManagerService.allocateBytes: refused when the space is not there; otherwise PackageManager.freeStorage
         *  would clear caches until it is, and it is already (no caches cleared here). */
        public void allocateBytes(String volumeUuid, long bytes, int flags, String callingPackage) {
            long a = getAllocatableBytes(volumeUuid, flags | android.os.storage.StorageManager.FLAG_ALLOCATE_NON_CACHE_ONLY, callingPackage);
            if (bytes > a) throw new android.os.ParcelableException(new java.io.IOException("Failed to allocate " + bytes + " because only " + a + " allocatable"));
        }
        /** Volumes never change state here: listeners are kept by nobody (no events to send). */
        public void registerListener(android.os.storage.IStorageEventListener l) {}
        public void unregisterListener(android.os.storage.IStorageEventListener l) {}
        public void mkdirs(String pkg, String appPath) {
            int uid = Binder.getCallingUid();
            Pm.Pkg k = Broker.pm.forUid(uid);
            if (!Broker.pm.ofUid(uid, pkg)) throw new SecurityException("Package " + pkg + " does not belong to " + uid);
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

    /** AppOpsService: only checkPackage (as AOSP: MODE_ALLOWED if the package belongs to the uid, else MODE_ERRORED; a
     *  DocumentsProvider checks its caller with it). Operations themselves are not built. */
    /** OverlayManagerService without runtime resource overlays: none installed (DocumentsUI's ThemeOverlayManager asks). Only
     *  the system and privileged apps find it (Sm.SYSTEM_API). */
    static final class Overlays extends android.content.om.IOverlayManager.Stub {
        @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
        }
        public java.util.List<android.content.om.OverlayInfo> getOverlayInfosForTarget(String target, int userId) { return new java.util.ArrayList<>(); }
        public android.content.om.OverlayInfo getOverlayInfo(String pkg, int userId) { return null; }
    }

    /** NotificationManagerService without a notification shade: channels and groups per package (memory only), posted
     *  notifications are kept as active (getAppActiveNotifications) and logged, not shown (desktop bridge not built).
     *  Posting needs POST_NOTIFICATIONS for targetSdk 33+ (otherwise dropped, as AOSP). No zen mode, no bubbles. */
    static final class Notifications extends android.app.INotificationManager.Stub {
        final java.util.Map<String, java.util.LinkedHashMap<String, android.app.NotificationChannel>> channels = new java.util.HashMap<>();
        final java.util.Map<String, java.util.LinkedHashMap<String, android.app.NotificationChannelGroup>> groups = new java.util.HashMap<>();
        final java.util.Map<String, android.service.notification.StatusBarNotification> active = new java.util.LinkedHashMap<>();
        static Notifications INSTANCE;
        /** Text toasts of the system's (SystemUI's ToastUI on Android): there is no SystemUI here, so apps show text toasts
         *  themselves (bindApplication disables CHANGE_TEXT_TOASTS_IN_THE_SYSTEM, see Am.disabledCompatChanges) and
         *  come through enqueueToast. Should one arrive anyway: logged, the callback hears shown and hidden. */
        public boolean enqueueTextToast(String pkg, android.os.IBinder token, CharSequence text, int duration, boolean isUiContext,
                int displayId, android.app.ITransientNotificationCallback cb) {
            Pm.Pkg k = Broker.pm.forUid(Binder.getCallingUid());
            if (!Broker.pm.ofUid(Binder.getCallingUid(), pkg)) throw new SecurityException("Package " + pkg + " does not belong to " + Binder.getCallingUid());
            D.log("broker: text toast from " + pkg + " (not shown): " + text);
            if (cb != null) {
                try { cb.onToastShown(); } catch (RemoteException e) { return true; }
                DesktopNotifications.HANDLER.postDelayed(() -> { try { cb.onToastHidden(); } catch (RemoteException e) {} }, toastMs(duration));
            }
            return true;
        }
        static long toastMs(int duration) { return duration == android.widget.Toast.LENGTH_LONG ? 3500 : 2000; }   // NMS LONG_DELAY / SHORT_DELAY

        /** NotificationManagerService's toast queue: one toast at a time; the app's ITransientNotification shows it in a
         *  window of its own (TYPE_TOAST with the window token given here; the window layer puts it into the app's
         *  task) and hides it after its duration; at most 5 queued per package (MAX_PACKAGE_TOASTS). */
        static final class ToastRecord {
            String pkg; int uid; android.os.IBinder token, windowToken = new Binder(); android.app.ITransientNotification cb; int duration;
        }
        /** NMS.TOAST_RATE_LIMITS (MultiRateLimiter): toasts of a package not in the foreground, at most 3 in 20 s, 5 in 42 s,
         *  6 in 68 s; a uid with MANAGE_TOAST_RATE_LIMITING can turn it off for itself (setToastRateLimitingEnabled) */
        private static final long[][] TOAST_RATE_LIMITS = {{3, 20000}, {5, 42000}, {6, 68000}};
        private final java.util.Map<String, java.util.ArrayDeque<Long>> toastTimes = new java.util.HashMap<>();
        private final java.util.Set<Integer> toastRateLimitingDisabledUids = new java.util.HashSet<>();
        public void setToastRateLimitingEnabled(boolean enable) {
            if (Am.checkComponentPermission(android.Manifest.permission.MANAGE_TOAST_RATE_LIMITING, Binder.getCallingPid(), Binder.getCallingUid(), 0, -1, true)
                    != PackageManager.PERMISSION_GRANTED) throw new SecurityException("App doesn't have the permission to enable/disable toast rate limiting");
            int uid = Binder.getCallingUid();
            synchronized (toasts) {
                if (!enable) { toastRateLimitingDisabledUids.add(uid); return; }
                toastRateLimitingDisabledUids.remove(uid);
                for (Pm.Pkg k : Broker.pm.byName.values()) if (k.uid == uid) toastTimes.remove(k.name);   // mToastRateLimiter.clear
            }
        }
        /** caller holds toasts: within the package's quota (MultiRateLimiter.isWithinQuota) */
        private boolean withinToastQuota(String pkg, long now) {
            java.util.ArrayDeque<Long> t = toastTimes.get(pkg);
            if (t == null) return true;
            for (long[] l : TOAST_RATE_LIMITS) {
                long n = 0;
                for (long x : t) if (now - x < l[1]) n++;
                if (n >= l[0]) return false;
            }
            return true;
        }
        /** ActivityTaskManagerInternal.hasResumedActivity (isPackageInForegroundForToast): a shown activity of the uid */
        private static boolean foreground(int uid) {
            for (Am.Start x : Am.TOKENS.values()) if (x.uid == uid && Tasks.live(x) && !x.hidden && !x.stopped && !x.released) return true;
            return false;
        }
        final java.util.List<ToastRecord> toasts = new java.util.ArrayList<>();
        public boolean enqueueToast(String pkg, android.os.IBinder token, android.app.ITransientNotification cb, int duration, boolean isUiContext, int displayId) {
            Pm.Pkg k = Broker.pm.forUid(Binder.getCallingUid());
            if (!Broker.pm.ofUid(Binder.getCallingUid(), pkg)) throw new SecurityException("Package " + pkg + " does not belong to " + Binder.getCallingUid());
            if (token == null || cb == null) return false;
            synchronized (toasts) {
                for (ToastRecord r : toasts) if (r.token == token) { r.duration = duration; return true; }   // update in place
                if (toasts.stream().filter(r -> r.pkg.equals(pkg)).count() >= 5) { D.log("broker: toast from " + pkg + " dropped (5 queued)"); return false; }
                ToastRecord r = new ToastRecord(); r.pkg = pkg; r.uid = Binder.getCallingUid(); r.token = token; r.cb = cb; r.duration = duration;
                toasts.add(r);
                if (toasts.size() == 1) showToast(r);
            }
            return true;
        }
        /** caller holds toasts; showNextToastLocked: one above its package's quota is discarded (tryShowToast) */
        void showToast(ToastRecord r) {
            boolean limited = !toastRateLimitingDisabledUids.contains(r.uid), fg = foreground(r.uid);
            long now = android.os.SystemClock.elapsedRealtime();
            if (limited && !fg && !withinToastQuota(r.pkg, now)) {
                D.log("broker: package " + r.pkg + " is above allowed toast quota, the toast was blocked and discarded");
                toasts.remove(r);
                if (!toasts.isEmpty()) showToast(toasts.get(0));
                return;
            }
            if (limited && !fg) {   // noteEvent; what is older than the longest window no longer counts
                java.util.ArrayDeque<Long> t = toastTimes.computeIfAbsent(r.pkg, x -> new java.util.ArrayDeque<>());
                t.removeIf(x -> now - x >= TOAST_RATE_LIMITS[TOAST_RATE_LIMITS.length - 1][1]);
                t.add(now);
            }
            try { r.cb.show(r.windowToken); D.log("broker: toast of " + r.pkg + " shown for " + toastMs(r.duration) + " ms"); }
            catch (RemoteException e) { toasts.remove(r); if (!toasts.isEmpty()) showToast(toasts.get(0)); return; }
            DesktopNotifications.HANDLER.postDelayed(() -> cancel(r), toastMs(r.duration));
        }
        void cancel(ToastRecord r) {
            synchronized (toasts) {
                int i = toasts.indexOf(r);
                if (i < 0) return;
                toasts.remove(i);
                if (i == 0) {
                    try { r.cb.hide(); } catch (RemoteException e) { /* gone */ }
                    if (!toasts.isEmpty()) showToast(toasts.get(0));
                }
            }
        }
        public void cancelToast(String pkg, android.os.IBinder token) {
            ToastRecord f = null;
            synchronized (toasts) { for (ToastRecord r : toasts) if (r.token == token && r.pkg.equals(pkg)) f = r; }
            if (f != null) cancel(f);
        }
        public void finishToken(String pkg, android.os.IBinder token) {}   // window tokens are not registered with a WMS here

        Notifications() {
            super(Broker.ENF);
            INSTANCE = this;
            // a shown one may be clicked
            Broker.PENDING.add(() -> { synchronized (this) { return active.entrySet().stream().anyMatch(e -> e.getValue().getNotification().contentIntent != null && DesktopNotifications.IDS.containsKey(e.getKey())); } });
            DesktopNotifications.onClick = this::clicked;
            DesktopNotifications.onClosed = k -> { removed(k, android.service.notification.NotificationListenerService.REASON_CANCEL); Life.changed(); };
        }
        @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
        }
        static Pm.Pkg own(String pkg) {   // NotificationManagerService.checkCallerIsSystemOrSameApp
            Pm.Pkg k = Broker.pm.forUid(Binder.getCallingUid());
            if (UserHandleAppId() >= android.os.Process.FIRST_APPLICATION_UID && (!Broker.pm.ofUid(Binder.getCallingUid(), pkg)))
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
            synchronized (this) {   // NMS: a blocked channel posts nothing
                java.util.LinkedHashMap<String, android.app.NotificationChannel> m = channels.get(pkg);
                android.app.NotificationChannel c = m == null || n.getChannelId() == null ? null : m.get(n.getChannelId());
                if (c != null && c.getImportance() == android.app.NotificationManager.IMPORTANCE_NONE) { D.log("broker: notification of " + pkg + " id " + id + " dropped (channel blocked)"); return; }
            }
            long ident = Binder.clearCallingIdentity();
            try { post(pkg, Broker.pm.byName.get(pkg).uid, tag, id, n); } finally { Binder.restoreCallingIdentity(ident); }
        }
        /** NotificationManagerService.enqueueNotificationInternal (also for foreground services): kept and shown on the desktop. */
        static void post(String pkg, int uid, String tag, int id, android.app.Notification n) {
            String key = pkg + "|" + tag + "|" + id;
            android.service.notification.StatusBarNotification sbn;
            synchronized (INSTANCE) {
                INSTANCE.active.put(key, sbn = new android.service.notification.StatusBarNotification(pkg, pkg, id, tag, uid, 0, n,
                        android.os.UserHandle.of(0), null, System.currentTimeMillis()));
            }
            NotificationListeners.posted(sbn);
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
                removed(key, android.service.notification.NotificationListenerService.REASON_CLICK);
                DesktopNotifications.close(key);
            }
        }
        public void cancelNotificationWithTag(String pkg, String opPkg, String tag, int id, int u) {
            own(pkg); cancel(pkg + "|" + tag + "|" + id, android.service.notification.NotificationListenerService.REASON_APP_CANCEL);
        }
        public void cancelAllNotifications(String pkg, int u) { own(pkg); clear(pkg); }
        void clear(String pkg) {
            java.util.List<String> keys = new java.util.ArrayList<>();
            synchronized (this) { for (String k : active.keySet()) if (k.startsWith(pkg + "|")) keys.add(k); }
            for (String k : keys) cancel(k, android.service.notification.NotificationListenerService.REASON_APP_CANCEL_ALL);
        }
        /** Removed from the active ones and from the desktop; listeners hear it with the reason. */
        void cancel(String key, int reason) {
            if (removed(key, reason)) DesktopNotifications.HANDLER.post(() -> DesktopNotifications.close(key));
        }
        boolean removed(String key, int reason) {
            android.service.notification.StatusBarNotification sbn;
            synchronized (this) { sbn = active.remove(key); }
            if (sbn != null) NotificationListeners.removed(sbn, reason);
            return sbn != null;
        }
        synchronized java.util.List<android.service.notification.StatusBarNotification> activeList() { return new java.util.ArrayList<>(active.values()); }
        /** The broker's key of a notification by its StatusBarNotification key (what listeners know it by). */
        synchronized String keyOf(String sbnKey) {
            for (java.util.Map.Entry<String, android.service.notification.StatusBarNotification> e : active.entrySet()) if (e.getValue().getKey().equals(sbnKey)) return e.getKey();
            return null;
        }
        public synchronized android.content.pm.ParceledListSlice getAppActiveNotifications(String pkg, int u) {
            own(pkg); java.util.List<android.service.notification.StatusBarNotification> l = new java.util.ArrayList<>();
            for (java.util.Map.Entry<String, android.service.notification.StatusBarNotification> e : active.entrySet()) if (e.getKey().startsWith(pkg + "|")) l.add(e.getValue());
            return slice(l);
        }
        /** NotificationManagerService (PreferencesHelper): the package's groups without their channels; NotificationManager
         *  .getNotificationChannelGroups puts the channels from getNotificationChannels into them. */
        public synchronized android.content.pm.ParceledListSlice getNotificationChannelGroupsWithoutChannels(String pkg) {
            own(pkg);
            java.util.List<android.app.NotificationChannelGroup> l = new java.util.ArrayList<>();
            if (groups.containsKey(pkg)) for (android.app.NotificationChannelGroup g : groups.get(pkg).values()) {
                android.app.NotificationChannelGroup c = g.clone(); c.setChannels(new java.util.ArrayList<>()); l.add(c);
            }
            return slice(l);
        }
        /** NotificationManagerService.getPackageImportance: DEFAULT if the package may post notifications, else NONE. */
        public int getPackageImportance(String pkg) {
            own(pkg);
            return areNotificationsEnabledForPackage(pkg, Binder.getCallingUid()) ? android.app.NotificationManager.IMPORTANCE_DEFAULT
                    : android.app.NotificationManager.IMPORTANCE_NONE;
        }
        /** checkUseFullScreenIntentPermission: always before Android 10, else the (install-time) USE_FULL_SCREEN_INTENT. */
        public boolean canUseFullScreenIntent(android.content.AttributionSource a) {
            Pm.Pkg k = own(a.getPackageName());
            return k != null && (k.p.applicationInfo.targetSdkVersion < android.os.Build.VERSION_CODES.Q
                    || k.granted.contains(android.Manifest.permission.USE_FULL_SCREEN_INTENT));
        }
        /** Granted by the shell (NotificationListeners); no suspended (paused) packages here. */
        public boolean isNotificationListenerAccessGranted(android.content.ComponentName listener) { own(listener.getPackageName()); return NotificationListeners.granted(listener); }
        /** NotificationManagerService.setNotificationDelegate (PreferencesHelper): kept for the broker's lifetime. */
        final java.util.Map<String, String> delegates = new java.util.concurrent.ConcurrentHashMap<>();
        public void setNotificationDelegate(String callingPkg, String delegate) {
            own(callingPkg);
            if (delegate == null) delegates.remove(callingPkg);
            else if (Broker.pm.byName.containsKey(delegate)) delegates.put(callingPkg, delegate);
        }
        public String getNotificationDelegate(String callingPkg) { own(callingPkg); return delegates.get(callingPkg); }
        public boolean isPackagePaused(String pkg) { own(pkg); return false; }
        /** NMS.canBePromoted: the caller's own package; with the rich ongoing UI the POST_PROMOTED_NOTIFICATIONS permission,
         *  else PreferencesHelper's per-package setting, never changed here (no settings screen), so its default */
        public boolean canBePromoted(String pkg) {
            own(pkg);
            if (!android.app.Flags.apiRichOngoing()) return false;
            if (!android.app.Flags.uiRichOngoing()) return true;   // PreferencesHelper.DEFAULT_CAN_HAVE_PROMOTED_NOTIFS
            return Am.checkComponentPermission(android.Manifest.permission.POST_PROMOTED_NOTIFICATIONS, Binder.getCallingPid(), Binder.getCallingUid(), 0, -1, true)
                    == PackageManager.PERMISSION_GRANTED;
        }
        /** NMS.registerListener: a listener of the system itself (registerAsSystemService, e.g. the sensitive content protection) */
        public void registerListener(android.service.notification.INotificationListener l, android.content.ComponentName c, int userId) {
            if (android.os.UserHandle.getAppId(Binder.getCallingUid()) != android.os.Process.SYSTEM_UID)
                throw new SecurityException("Disallowed call for uid " + Binder.getCallingUid());   // enforceSystemOrSystemUI
            NotificationListeners.system(l, c, Binder.getCallingUid());
        }
        public void unregisterListener(android.service.notification.INotificationListener l, int userId) { NotificationListeners.systemGone(l); }
        /** ManagedServices.setComponentState for an own listener component: bound again if it has listener access */
        public void requestBindListener(android.content.ComponentName c) { own(c.getPackageName()); NotificationListeners.bind(c); }
        public void requestUnbindListener(android.service.notification.INotificationListener token) {
            NotificationListeners.Info i = NotificationListeners.check(token);
            NotificationListeners.unbind(i.cn);
        }
        public void requestUnbindListenerComponent(android.content.ComponentName c) { own(c.getPackageName()); NotificationListeners.unbind(c); }

        // ---- the calls of a connected NotificationListenerService (its token: NotificationListeners.check)
        public android.content.pm.ParceledListSlice getActiveNotificationsFromListener(android.service.notification.INotificationListener token, String[] keys, int trim) {
            NotificationListeners.Info i = NotificationListeners.check(token);
            java.util.List<android.service.notification.StatusBarNotification> l = new java.util.ArrayList<>();
            java.util.List<android.service.notification.StatusBarNotification> all = activeList();
            if (keys == null) l.addAll(all);
            else for (String k : keys) for (android.service.notification.StatusBarNotification s : all) if (s.getKey().equals(k)) l.add(s);
            l.removeIf(s -> !NotificationListeners.visible(i, s));
            return slice(l);
        }
        public android.content.pm.ParceledListSlice getSnoozedNotificationsFromListener(android.service.notification.INotificationListener token, int trim) {
            NotificationListeners.check(token);
            synchronized (this) { return slice(snoozed.values()); }
        }
        public void cancelNotificationFromListener(android.service.notification.INotificationListener token, String pkg, String tag, int id) {
            NotificationListeners.check(token);
            cancel(pkg + "|" + tag + "|" + id, android.service.notification.NotificationListenerService.REASON_LISTENER_CANCEL);
        }
        public void cancelNotificationsFromListener(android.service.notification.INotificationListener token, String[] keys) {
            NotificationListeners.check(token);
            if (keys == null) { for (android.service.notification.StatusBarNotification s : activeList()) if (!s.isOngoing()) cancel(keyOf(s.getKey()), android.service.notification.NotificationListenerService.REASON_LISTENER_CANCEL_ALL); }
            else for (String k : keys) { String b = keyOf(k); if (b != null) cancel(b, android.service.notification.NotificationListenerService.REASON_LISTENER_CANCEL); }
        }
        /** Marked as seen by the user: kept by NMS for usage statistics only, none here. */
        public void setNotificationsShownFromListener(android.service.notification.INotificationListener token, String[] keys) { NotificationListeners.check(token); }
        /** SnoozeHelper: until a context the listener's assistant would end (none here) or for a time. */
        final java.util.Map<String, android.service.notification.StatusBarNotification> snoozed = new java.util.LinkedHashMap<>();
        public void snoozeNotificationUntilContextFromListener(android.service.notification.INotificationListener token, String key, String criterion) {
            NotificationListeners.check(token);
            snooze(key, -1);
        }
        public void snoozeNotificationUntilFromListener(android.service.notification.INotificationListener token, String key, long duration) {
            NotificationListeners.check(token);
            snooze(key, duration);
        }
        void snooze(String sbnKey, long duration) {
            String k = keyOf(sbnKey);
            android.service.notification.StatusBarNotification sbn;
            synchronized (this) { sbn = k == null ? null : active.get(k); if (sbn != null) snoozed.put(sbnKey, sbn); }
            if (sbn == null) return;
            cancel(k, android.service.notification.NotificationListenerService.REASON_SNOOZED);
            if (duration > 0) Scheduling.TIMER.schedule(() -> {
                synchronized (this) { if (snoozed.remove(sbnKey) == null) return; }
                post(sbn.getPackageName(), sbn.getUid(), sbn.getTag(), sbn.getId(), sbn.getNotification());
            }, duration, java.util.concurrent.TimeUnit.MILLISECONDS);
        }
        public void requestHintsFromListener(android.service.notification.INotificationListener token, int hints) {
            NotificationListeners.setHints(NotificationListeners.check(token), hints);
        }
        public void clearRequestedListenerHints(android.service.notification.INotificationListener token) {
            NotificationListeners.setHints(NotificationListeners.check(token), 0);
        }
        public int getHintsFromListener(android.service.notification.INotificationListener token) {
            NotificationListeners.check(token);
            return NotificationListeners.hints();
        }
        /** ZenModeHelper.requestFromListener: a listener may set the interruption filter (the zen mode) */
        public void requestInterruptionFilterFromListener(android.service.notification.INotificationListener token, int filter) {
            NotificationListeners.check(token);
            int z = android.app.NotificationManager.zenModeFromInterruptionFilter(filter, -1);
            if (z == -1) return;
            synchronized (this) { if (z == zen) return; zen = z; }
            changed(android.app.NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED);
            NotificationListeners.each(l -> l.onInterruptionFilterChanged(filter, 0));
        }
        public int getInterruptionFilterFromListener(android.service.notification.INotificationListener token) {
            NotificationListeners.check(token);
            synchronized (this) { return android.app.NotificationManager.zenModeToInterruptionFilter(zen); }
        }
        public void setOnNotificationPostedTrimFromListener(android.service.notification.INotificationListener token, int trim) { NotificationListeners.check(token); }
        /** NotificationListeners.migrateToFilter: the listener's own filter, kept while none is set */
        public void migrateNotificationFilter(android.service.notification.INotificationListener token, int defaultTypes, java.util.List<String> disallowedApps) {
            NotificationListeners.Info i = NotificationListeners.check(token);
            android.util.ArraySet<android.content.pm.VersionedPackage> d = new android.util.ArraySet<>();
            if (disallowedApps != null) for (String p : disallowedApps) { Pm.Pkg k = Broker.pm.byName.get(p); if (k != null) d.add(new android.content.pm.VersionedPackage(p, k.uid)); }
            i.filter = new android.service.notification.NotificationListenerFilter(defaultTypes, d);
        }
        // the privileged listener's calls (NMS.verifyPrivilegedListener: a companion device association, none here)
        public android.content.pm.ParceledListSlice getNotificationChannelsFromPrivilegedListener(android.service.notification.INotificationListener token, String pkg, android.os.UserHandle user) {
            NotificationListeners.privileged(NotificationListeners.check(token)); return null;
        }
        public android.content.pm.ParceledListSlice getNotificationChannelGroupsFromPrivilegedListener(android.service.notification.INotificationListener token, String pkg, android.os.UserHandle user) {
            NotificationListeners.privileged(NotificationListeners.check(token)); return null;
        }
        public void updateNotificationChannelFromPrivilegedListener(android.service.notification.INotificationListener token, String pkg, android.os.UserHandle user, android.app.NotificationChannel c) {
            NotificationListeners.privileged(NotificationListeners.check(token));
        }
        public android.app.NotificationChannel createConversationNotificationChannelForPackageFromPrivilegedListener(android.service.notification.INotificationListener token,
                String pkg, android.os.UserHandle user, String parentChannelId, String conversationId) {
            NotificationListeners.privileged(NotificationListeners.check(token)); return null;
        }
        /** NMS.matchesCallFilter: system, a package with a granted listener or READ_CONTACTS; then ZenModeFiltering's
         *  answer: everything without DND, nothing at "none" or "alarms", with priority only when calls from anyone pass
         *  (no contacts here to match starred or known callers) */
        public boolean matchesCallFilter(android.os.Bundle extras) {
            Pm.Pkg k = Broker.pm.forUid(Binder.getCallingUid());
            if (UserHandleAppId() >= android.os.Process.FIRST_APPLICATION_UID && (k == null || !NotificationListeners.grantedPackage(k.name))
                    && Am.checkComponentPermission(android.Manifest.permission.READ_CONTACTS, Binder.getCallingPid(), Binder.getCallingUid(), 0, -1, true) != PackageManager.PERMISSION_GRANTED)
                throw new SecurityException("matchesCallFilter requires listener permission, contacts read access, or system level access");
            synchronized (this) {
                if (zen == android.provider.Settings.Global.ZEN_MODE_OFF) return true;
                if (zen != android.provider.Settings.Global.ZEN_MODE_IMPORTANT_INTERRUPTIONS) return false;
                return policy.allowCalls() && policy.allowCallsFrom() == android.app.NotificationManager.Policy.PRIORITY_SENDERS_ANY;
            }
        }
        // ---- what the settings' switches call (NMS: system or STATUS_BAR_SERVICE); the owner hears of a block state change
        static void systemOrSystemUi(String what) {
            if (UserHandleAppId() != android.os.Process.SYSTEM_UID && Am.checkComponentPermission(android.Manifest.permission.STATUS_BAR_SERVICE,
                    Binder.getCallingPid(), Binder.getCallingUid(), 0, -1, true) != PackageManager.PERMISSION_GRANTED)
                throw new SecurityException("Disallowed call for uid " + Binder.getCallingUid() + ": " + what);
        }
        static void blockStateChanged(String pkg, android.content.Intent i, long delayMs) {
            i.addFlags(android.content.Intent.FLAG_RECEIVER_FOREGROUND).setPackage(pkg);
            Scheduling.TIMER.schedule(() -> BroadcastQueue.system(i, false, Integer.MAX_VALUE), delayMs, java.util.concurrent.TimeUnit.MILLISECONDS);
        }
        /** NMS.setNotificationsEnabledForPackage: POST_NOTIFICATIONS (PermissionHelper), ACTION_APP_BLOCK_STATE_CHANGED 500 ms later */
        public void setNotificationsEnabledForPackage(String pkg, int uid, boolean enabled) {
            systemOrSystemUi("setNotificationsEnabledForPackage");
            if (areNotificationsEnabledForPackage(pkg, uid) == enabled) return;
            long id = Binder.clearCallingIdentity();
            try { Broker.rt.setGranted(pkg, android.Manifest.permission.POST_NOTIFICATIONS, enabled, 0); } finally { Binder.restoreCallingIdentity(id); }
            if (!enabled) clear(pkg);
            blockStateChanged(pkg, new android.content.Intent(android.app.NotificationManager.ACTION_APP_BLOCK_STATE_CHANGED)
                    .putExtra(android.app.NotificationManager.EXTRA_BLOCKED_STATE, !enabled), 500);
        }
        /** PreferencesHelper.updateNotificationChannel from the user: a change to or from IMPORTANCE_NONE blocks or unblocks it
         *  (its notifications go), the owner gets ACTION_NOTIFICATION_CHANNEL_BLOCK_STATE_CHANGED (maybeNotifyChannelOwner) */
        public void updateNotificationChannelForPackage(String pkg, int uid, android.app.NotificationChannel c) {
            systemOrSystemUi("updateNotificationChannelForPackage");
            android.app.NotificationChannel old;
            synchronized (this) {
                java.util.LinkedHashMap<String, android.app.NotificationChannel> m = channels.get(pkg);
                old = m == null ? null : m.get(c.getId());
                if (old == null) throw new IllegalArgumentException("Channel does not exist");
                m.put(c.getId(), c);
            }
            int none = android.app.NotificationManager.IMPORTANCE_NONE;
            if (old.getImportance() == c.getImportance() || (old.getImportance() != none && c.getImportance() != none)) return;
            if (c.getImportance() == none) for (android.service.notification.StatusBarNotification s : activeList())
                if (s.getPackageName().equals(pkg) && c.getId().equals(s.getNotification().getChannelId())) cancel(keyOf(s.getKey()), android.service.notification.NotificationListenerService.REASON_CHANNEL_BANNED);
            blockStateChanged(pkg, new android.content.Intent(android.app.NotificationManager.ACTION_NOTIFICATION_CHANNEL_BLOCK_STATE_CHANGED)
                    .putExtra(android.app.NotificationManager.EXTRA_NOTIFICATION_CHANNEL_ID, c.getId())
                    .putExtra(android.app.NotificationManager.EXTRA_BLOCKED_STATE, c.getImportance() == none), 0);
        }
        /** PreferencesHelper.createNotificationChannelGroup from the user: its blocked state; the owner gets
         *  ACTION_NOTIFICATION_CHANNEL_GROUP_BLOCK_STATE_CHANGED when it changes */
        public void updateNotificationChannelGroupForPackage(String pkg, int uid, android.app.NotificationChannelGroup g) {
            systemOrSystemUi("updateNotificationChannelGroupForPackage");
            android.app.NotificationChannelGroup old;
            synchronized (this) { old = groups.computeIfAbsent(pkg, x -> new java.util.LinkedHashMap<>()).put(g.getId(), g); }
            if (old == null || old.isBlocked() == g.isBlocked()) return;
            blockStateChanged(pkg, new android.content.Intent(android.app.NotificationManager.ACTION_NOTIFICATION_CHANNEL_GROUP_BLOCK_STATE_CHANGED)
                    .putExtra(android.app.NotificationManager.EXTRA_NOTIFICATION_CHANNEL_GROUP_ID, g.getId())
                    .putExtra(android.app.NotificationManager.EXTRA_BLOCKED_STATE, g.isBlocked()), 0);
        }
        /** NMS.canNotifyAsPackage: the target package made the caller its delegate (setNotificationDelegate) */
        public boolean canNotifyAsPackage(String callingPkg, String targetPkg, int userId) {
            own(callingPkg);
            return callingPkg.equals(delegates.get(targetPkg));
        }
        public boolean areBubblesAllowed(String pkg) { return false; }
        public int getBubblePreferenceForPackage(String pkg, int uid) { return android.app.NotificationManager.BUBBLE_PREFERENCE_NONE; }
        public void silenceNotificationSound() {}
        /**
         * Do Not Disturb as ZenModeHelper keeps it: the manual zen mode and the policy (ZenModeConfig defaults at start),
         * readable by every app, changed by apps with notification policy access and told to registered receivers. Only
         * the shell grants that access here (cmd notification allow_dnd, NotificationShellCmd; there is no settings screen),
         * for the broker's lifetime. Not applied here: DND's effects on the ringer, streams and notifications.
         */
        final java.util.Set<String> policyAccess = java.util.concurrent.ConcurrentHashMap.newKeySet();
        int zen = android.provider.Settings.Global.ZEN_MODE_OFF;
        android.app.NotificationManager.Policy policy = new android.service.notification.ZenModeConfig().toNotificationPolicy();
        public synchronized int getZenMode() { return zen; }
        /** NMS: the policy lets priority channels through and a channel may bypass DND (PreferencesHelper.hasPriorityChannels). */
        public synchronized boolean areChannelsBypassingDnd() {
            if (!policy.allowPriorityChannels()) return false;
            for (java.util.LinkedHashMap<String, android.app.NotificationChannel> m : channels.values())
                for (android.app.NotificationChannel c : m.values()) if (c.canBypassDnd() && !c.isDeleted()) return true;
            return false;
        }
        public boolean isNotificationPolicyAccessGranted(String pkg) { own(pkg); return policyAccess.contains(pkg); }
        public synchronized android.app.NotificationManager.Policy getNotificationPolicy(String pkg) { return policy; }
        /** ZenModeHelper.updateAndApplyConsolidatedPolicyAndDeviceEffects with the manual zen mode only (automatic rules do
         *  not activate here, see above): its custom policy (applyCustomPolicy) on top of the global policy */
        public synchronized android.app.NotificationManager.Policy getConsolidatedNotificationPolicy() {
            android.service.notification.ZenPolicy p = new android.service.notification.ZenPolicy();
            if (zen == android.provider.Settings.Global.ZEN_MODE_NO_INTERRUPTIONS)
                p.apply(android.service.notification.ZenPolicy.getBasePolicyInterruptionFilterNone());
            else if (zen == android.provider.Settings.Global.ZEN_MODE_ALARMS)
                p.apply(android.service.notification.ZenPolicy.getBasePolicyInterruptionFilterAlarms());
            else { android.service.notification.ZenModeConfig g = new android.service.notification.ZenModeConfig(); g.applyNotificationPolicy(policy); p.apply(g.getZenPolicy()); }
            android.service.notification.ZenModeConfig c = new android.service.notification.ZenModeConfig();
            c.applyNotificationPolicy(policy);
            return c.toNotificationPolicy(p);
        }
        /** NMS.enforcePolicyAccess */
        void policyAccess(String pkg, String what) {
            if (UserHandleAppId() == android.os.Process.SYSTEM_UID || pkg != null && own(pkg) != null && policyAccess.contains(pkg)) return;
            throw new SecurityException("Notification policy access denied calling " + what);
        }
        static void policyAccess(String what) { throw new SecurityException("Notification policy access denied calling " + what); }
        private static void changed(String action) {
            Wifi.broadcast(new android.content.Intent(action).addFlags(android.content.Intent.FLAG_RECEIVER_REGISTERED_ONLY), false);
        }
        public void setNotificationPolicy(String pkg, android.app.NotificationManager.Policy p, boolean fromUser) {
            policyAccess(pkg, "setNotificationPolicy");
            synchronized (this) { if (p.equals(policy)) return; policy = p; }
            changed(android.app.NotificationManager.ACTION_NOTIFICATION_POLICY_CHANGED);
        }
        public void setInterruptionFilter(String pkg, int filter, boolean fromUser) {
            policyAccess(pkg, "setInterruptionFilter");
            int z = android.app.NotificationManager.zenModeFromInterruptionFilter(filter, -1);
            if (z == -1) throw new IllegalArgumentException("Invalid filter: " + filter);
            synchronized (this) { if (z == zen) return; zen = z; }
            changed(android.app.NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED);
        }
        /** NotificationShellCmd: allow_dnd|disallow_dnd PACKAGE [USER], allow_listener|disallow_listener COMPONENT [USER]
         *  for the shell (and root). */
        @Override public void onShellCommand(java.io.FileDescriptor in, java.io.FileDescriptor out, java.io.FileDescriptor err, String[] a,
                android.os.ShellCallback cb, android.os.ResultReceiver rr) {
            int app = UserHandleAppId(), rc = 0;
            java.io.PrintWriter pw = new java.io.PrintWriter(new java.io.FileOutputStream(err), true);
            if (app != android.os.Process.SHELL_UID && app != android.os.Process.ROOT_UID) { pw.println("Permission denied"); rc = -1; }
            else if (a.length >= 2 && (a[0].equals("allow_dnd") || a[0].equals("disallow_dnd"))) {
                if (a[0].equals("allow_dnd")) policyAccess.add(a[1]);
                else { policyAccess.remove(a[1]); synchronized (this) { zenRules.values().removeIf(z -> z.pkg.equals(a[1])); } }   // its rules go with the access
                Wifi.broadcast(new android.content.Intent(android.app.NotificationManager.ACTION_NOTIFICATION_POLICY_ACCESS_GRANTED_CHANGED).setPackage(a[1]).addFlags(android.content.Intent.FLAG_RECEIVER_REGISTERED_ONLY), false);   // to the package, as ConditionProviders
            } else if (a.length >= 2 && (a[0].equals("allow_listener") || a[0].equals("disallow_listener"))) {
                android.content.ComponentName cn = android.content.ComponentName.unflattenFromString(a[1]);
                if (cn == null) { pw.println("Invalid listener - must be a ComponentName"); rc = -1; }
                else NotificationListeners.allow(cn, a[0].equals("allow_listener"));
            } else { pw.println("Unknown command (here: allow_dnd, disallow_dnd, allow_listener, disallow_listener)"); rc = -1; }
            if (rr != null) rr.send(rc, null);
        }
        /** Automatic zen rules as ZenModeHelper keeps them: by id, each with its owner package and its condition's state,
         *  for apps with policy access, each sees and changes only its own. Their activation does not change the zen mode
         *  here (see above). */
        static final class ZenRule { final String pkg; android.app.AutomaticZenRule rule; int state = android.service.notification.Condition.STATE_FALSE;
            ZenRule(String pkg, android.app.AutomaticZenRule rule) { this.pkg = pkg; this.rule = rule; } }
        final java.util.Map<String, ZenRule> zenRules = new java.util.LinkedHashMap<>();
        /** NMS.enforcePolicyAccess(uid): the calling app's package, if it has policy access */
        String policyApp(String what) {
            Pm.Pkg k = Broker.pm.forUid(Binder.getCallingUid());
            if (k == null || !policyAccess.contains(k.name)) policyAccess(what);
            return k.name;
        }
        synchronized ZenRule ownRule(String id, String pkg) { ZenRule z = zenRules.get(id); return z != null && z.pkg.equals(pkg) ? z : null; }
        static android.app.AutomaticZenRule validate(android.app.AutomaticZenRule r) {   // validateAutomaticZenRule, for apps
            java.util.Objects.requireNonNull(r, "automaticZenRule is null");
            java.util.Objects.requireNonNull(r.getName(), "Name is null");
            if (r.getOwner() == null && r.getConfigurationActivity() == null)
                throw new NullPointerException("Rule must have a ConditionProviderService and/or configuration activity");
            java.util.Objects.requireNonNull(r.getConditionId(), "ConditionId is null");
            if (r.getType() == android.app.AutomaticZenRule.TYPE_MANAGED) throw new IllegalArgumentException("Only Device Owners can use AutomaticZenRules with TYPE_MANAGED");
            if (r.getType() == android.app.AutomaticZenRule.TYPE_BEDTIME) throw new IllegalArgumentException("Only the 'Wellbeing' package can use AutomaticZenRules with TYPE_BEDTIME");
            return r;
        }
        public android.app.AutomaticZenRule getAutomaticZenRule(String id) {
            java.util.Objects.requireNonNull(id, "Id is null");
            ZenRule z = ownRule(id, policyApp("getAutomaticZenRule"));
            return z == null ? null : z.rule;
        }
        public android.content.pm.ParceledListSlice getAutomaticZenRules() {
            String pkg = policyApp("getAutomaticZenRules");
            java.util.List<android.app.AutomaticZenRule.AzrWithId> l = new java.util.ArrayList<>();
            synchronized (this) { for (java.util.Map.Entry<String, ZenRule> e : zenRules.entrySet()) if (e.getValue().pkg.equals(pkg)) l.add(new android.app.AutomaticZenRule.AzrWithId(e.getKey(), e.getValue().rule)); }
            return new android.content.pm.ParceledListSlice<>(l);
        }
        public String addAutomaticZenRule(android.app.AutomaticZenRule r, String pkg, boolean fromUser) {
            validate(r);
            own(pkg);
            if (r.getZenPolicy() != null && r.getInterruptionFilter() != android.app.NotificationManager.INTERRUPTION_FILTER_PRIORITY)
                throw new IllegalArgumentException("ZenPolicy is only applicable to INTERRUPTION_FILTER_PRIORITY filters");
            policyApp("addAutomaticZenRule");
            String id = android.service.notification.ZenModeConfig.newRuleId();
            synchronized (this) { zenRules.put(id, new ZenRule(pkg, r)); }
            return id;
        }
        public boolean updateAutomaticZenRule(String id, android.app.AutomaticZenRule r, boolean fromUser) {
            validate(r);
            String pkg = policyApp("updateAutomaticZenRule");
            synchronized (this) {
                ZenRule z = zenRules.get(id);
                if (z == null) return false;
                if (!z.pkg.equals(pkg)) throw new SecurityException("Cannot update rules not owned by your condition provider");
                z.rule = r;
            }
            return true;
        }
        public boolean removeAutomaticZenRule(String id, boolean fromUser) {
            java.util.Objects.requireNonNull(id, "Id is null");
            String pkg = policyApp("removeAutomaticZenRule");
            synchronized (this) {
                ZenRule z = zenRules.get(id);
                if (z == null) return false;
                if (!z.pkg.equals(pkg)) throw new SecurityException("Cannot delete rules not owned by your condition provider");
                zenRules.remove(id);
            }
            return true;
        }
        public int getAutomaticZenRuleState(String id) {
            java.util.Objects.requireNonNull(id, "id is null");
            ZenRule z = ownRule(id, policyApp("getAutomaticZenRuleState"));
            return z == null ? android.service.notification.Condition.STATE_UNKNOWN : z.state;
        }
        public void setAutomaticZenRuleState(String id, android.service.notification.Condition c) {
            java.util.Objects.requireNonNull(id, "id is null");
            java.util.Objects.requireNonNull(c, "Condition is null");
            c.validate();
            ZenRule z = ownRule(id, policyApp("setAutomaticZenRuleState"));
            if (z != null) synchronized (this) { z.state = c.state; }
        }
        /** Bubbles: the desktop shows none (areBubblesAllowed false). */
        /** PreferencesHelper.bubblesEnabled: Settings.Secure notification_bubbles, default on (DEFAULT_BUBBLES_ENABLED) */
        public boolean areBubblesEnabled(android.os.UserHandle user) {
            long id = Binder.clearCallingIdentity();
            try { return android.provider.Settings.Secure.getInt(Broker.context.getContentResolver(), android.provider.Settings.Secure.NOTIFICATION_BUBBLES, 1) != 0; }
            finally { Binder.restoreCallingIdentity(id); }
        }
        /** NMS: only for notification listeners (none are bound here). */
        public boolean shouldHideSilentStatusIcons(String callingPkg) {
            own(callingPkg);
            throw new SecurityException("Only available for notification listeners");
        }
        /** The conversation's channel of a parent channel; the system makes none here (no shortcut-based conversations), so
         *  the parent if asked for it, else null (PreferencesHelper.getConversationNotificationChannel). */
        public synchronized android.app.NotificationChannel getConversationNotificationChannel(String callingPkg, int u, String pkg, String id,
                boolean parentIfNone, String conversationId) {
            own(pkg);
            java.util.LinkedHashMap<String, android.app.NotificationChannel> m = channels.get(pkg);
            if (m == null) return null;
            if (conversationId != null) for (android.app.NotificationChannel c : m.values())
                if (id.equals(c.getParentChannelId()) && conversationId.equals(c.getConversationId())) return c;
            return conversationId == null || parentIfNone ? m.get(id) : null;
        }
    }

    /**
     * SearchManagerService: an activity's searchable configuration (meta-data android.app.searchable, read as Searchables
     * does); no global or web search activity is installed.
     */
    /**
     * EnhancedConfirmationManager ("ecm_enhanced_confirmation", permission module): restricted settings (SMS and call-log
     * permissions, accessibility, notification listeners ...) of apps from untrusted install sources. Not built: the user
     * picked every APK in the starter, there is no store to trust, so no package is guarded (as for a pre-installed or
     * allow-listed package; EnhancedConfirmationService.isPackageEcmGuarded) and there is nothing to clear.
     */
    static final class Ecm extends android.app.ecm.IEnhancedConfirmationManager.Stub {
        @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
        }
        public boolean isRestricted(String pkg, String setting, int userId) { return false; }
        public String getRestrictionReason(String pkg, String setting, int userId) { return null; }
        public void clearRestriction(String pkg, int userId) {}
        public boolean isClearRestrictionAllowed(String pkg, int userId) { return false; }
        public void setClearRestrictionAllowed(String pkg, int userId) {}
    }

    /** DevicePolicyManager ("device_policy"): an unmanaged device, no device or profile owner, no admins; the permission
     *  policy is the default (prompt the user), no grant state set by a policy. */
    static final class DevicePolicy extends android.app.admin.IDevicePolicyManager.Stub {
        @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
        }
        /** DPMS.hasDeviceOwner: MANAGE_USERS or MANAGE_PROFILE_AND_DEVICE_OWNERS (DevicePolicyManager.isDeviceManaged is a
         *  system API); there is no device owner. */
        public boolean hasDeviceOwner() {
            // the phone uid: in AOSP it holds MANAGE_USERS through TeleService (com.android.phone), for which the broker
            // stands in; its TelephonyProvider asks (Telephony.Sms.isOtpRedactionEnabled)
            if (android.os.UserHandle.getAppId(Binder.getCallingUid()) != android.os.Process.PHONE_UID
                    && !holds(android.Manifest.permission.MANAGE_USERS) && !holds(android.Manifest.permission.MANAGE_PROFILE_AND_DEVICE_OWNERS))
                throw new SecurityException("Calling identity is not authorized");
            return false;
        }
        private static boolean holds(String p) { return Broker.context.checkCallingOrSelfPermission(p) == android.content.pm.PackageManager.PERMISSION_GRANTED; }
        /** The caller's own package (DPMS.getCallerIdentity(packageName)): the package must be the calling uid's. */
        private static void ownPackage(String pkg) {
            Pm.Pkg k = Broker.pm.forUid(Binder.getCallingUid());
            if (pkg != null && (!Broker.pm.ofUid(Binder.getCallingUid(), pkg))) throw new SecurityException("Caller with uid " + Binder.getCallingUid() + " is not " + pkg);
        }
        // DevicePolicyManagerService without FEATURE_DEVICE_ADMIN (mHasFeature false, isDeviceAdminFeatureDisabled): the
        // methods that begin with that check answer with its default; no admin can be active, no owner set.
        public CharSequence getDeviceOwnerOrganizationName() { return null; }
        public CharSequence getOrganizationNameForUser(int userHandle) { return null; }
        public int getKeyguardDisabledFeatures(android.content.ComponentName who, int userHandle, boolean parent) { return 0; }
        public android.content.ComponentName getProfileOwnerOrDeviceOwnerSupervisionComponent(android.os.UserHandle user) { return null; }
        public boolean isNetworkLoggingEnabled(android.content.ComponentName admin, String pkg) { return false; }
        public boolean isOrganizationOwnedDeviceWithManagedProfile() { return false; }
        public boolean getCameraDisabled(android.content.ComponentName who, String callerPackage, int userHandle, boolean parent) { return false; }
        public java.util.List<android.content.ComponentName> getActiveAdmins(int userHandle) { return java.util.Collections.emptyList(); }
        public android.content.ComponentName getProfileOwnerAsUser(int userHandle) { return null; }
        public boolean bindDeviceAdminServiceAsUser(android.content.ComponentName admin, android.app.IApplicationThread caller, IBinder token,
                android.content.Intent service, android.app.IServiceConnection connection, long flags, int targetUserId) { return false; }
        public boolean isAdminActive(android.content.ComponentName admin, int userHandle) { return false; }
        public long getMaximumTimeToLock(android.content.ComponentName who, int userHandle, boolean parent) { return 0; }
        public void setMaximumTimeToLock(android.content.ComponentName who, String callerPackage, long timeMs, boolean parent) { }
        public void removeActiveAdmin(android.content.ComponentName admin, int userHandle) { }
        public int setStorageEncryption(android.content.ComponentName who, boolean encrypt) { return android.app.admin.DevicePolicyManager.ENCRYPTION_STATUS_UNSUPPORTED; }
        public boolean startViewCalendarEventInManagedProfile(String pkg, long eventId, long start, long end, boolean allDay, int flags) { return false; }
        /** DPMS.isProvisioningAllowed: the package must be the caller's; without the feature STATUS_DEVICE_ADMIN_NOT_SUPPORTED */
        public boolean isProvisioningAllowed(String action, String pkg) {
            java.util.Objects.requireNonNull(pkg);
            String[] own = Broker.pm.getPackagesForUid(Binder.getCallingUid());
            if (own == null || !java.util.Arrays.asList(own).contains(pkg)) throw new IllegalArgumentException("Caller uid doesn't match the one for the provided package.");
            return false;
        }
        /** DPMS.getStorageEncryptionStatus: file based encryption (ro.crypto.type), ACTIVE for apps up to Android 6 */
        public int getStorageEncryptionStatus(String callerPackage, int userHandle) {
            if (userHandle < 0) throw new IllegalArgumentException("Invalid userId");
            ownPackage(callerPackage);
            if (!android.os.storage.StorageManager.isFileEncrypted()) return android.app.admin.DevicePolicyManager.ENCRYPTION_STATUS_UNSUPPORTED;
            Pm.Pkg k = Broker.pm.forUid(Binder.getCallingUid());
            return k != null && k.p.applicationInfo.targetSdkVersion <= android.os.Build.VERSION_CODES.M
                    ? android.app.admin.DevicePolicyManager.ENCRYPTION_STATUS_ACTIVE : android.app.admin.DevicePolicyManager.ENCRYPTION_STATUS_ACTIVE_PER_USER;
        }
        /** DPMS.isLockTaskPermitted: no policy-exempt app and no lock task policy set by an owner */
        public boolean isLockTaskPermitted(String pkg) { return false; }
        /** DPMS.getDelegatedScopes: an app asks for its own scopes (without an admin component); none delegated */
        public java.util.List<String> getDelegatedScopes(android.content.ComponentName who, String delegatePkg) {
            java.util.Objects.requireNonNull(delegatePkg, "Delegate package is null");
            if (who != null) throw new SecurityException("Calling identity is not authorized");
            ownPackage(delegatePkg);
            return java.util.Collections.emptyList();
        }
        /** DPMS.getCredentialManagerPolicy: the credential providers an owner allows (CredentialManagerService asks); as DPMS
         *  without FEATURE_DEVICE_ADMIN (not declared here): none */
        public android.app.admin.PackagePolicy getCredentialManagerPolicy(int userId) { return null; }
        /** DPMS.getPasswordComplexity: REQUEST_PASSWORD_COMPLEXITY (no owner); no lock screen credential: NONE */
        public int getPasswordComplexity(boolean parent) {
            if (parent && Binder.getCallingUid() != android.os.Process.SYSTEM_UID)
                throw new SecurityException("Only profile owner, device owner and system may call this method on parent.");
            if (!parent && !holds(android.Manifest.permission.REQUEST_PASSWORD_COMPLEXITY))
                throw new SecurityException("Must have " + android.Manifest.permission.REQUEST_PASSWORD_COMPLEXITY + " permission, or be a profile owner or device owner.");
            return android.app.admin.DevicePolicyManager.PASSWORD_COMPLEXITY_NONE;
        }
        /** DPMS.installKeyPair/removeKeyPair: only an owner, its certificate delegate or the credential management app; none here */
        public boolean installKeyPair(android.content.ComponentName who, String callerPackage, byte[] key, byte[] cert, byte[] chain, String alias,
                boolean requestAccess, boolean isUserSelectable) { throw new SecurityException("Calling identity is not authorized"); }
        public boolean removeKeyPair(android.content.ComponentName who, String callerPackage, String alias) { throw new SecurityException("Calling identity is not authorized"); }
        /** DPMS.acknowledgeDeviceCompliant: only the profile owner of an organization-owned device */
        public void acknowledgeDeviceCompliant() { throw new SecurityException("Calling identity is not authorized"); }
        /** DPMS.clearDeviceOwner: there is no device owner */
        public void clearDeviceOwner(String pkg) {
            java.util.Objects.requireNonNull(pkg, "packageName is null");
            throw new SecurityException("clearDeviceOwner can only be called by the device owner");
        }
        /** DPMS.isUninstallBlocked: the package manager's block, which only an owner sets (setUninstallBlocked): none */
        public boolean isUninstallBlocked(String pkg) { return false; }
        /** DPMS.lockNow without an admin: LOCK_DEVICE (policy USES_POLICY_FORCE_LOCK); a holder locks nothing here, there is
         *  no Android keyguard (the desktop session has its own lock) */
        public void lockNow(int flags, String callerPackage, boolean parent) {
            if (!holds(android.Manifest.permission.LOCK_DEVICE))
                throw new SecurityException("No active admin owned by uid " + Binder.getCallingUid() + " for policy #"
                        + android.app.admin.DeviceAdminInfo.USES_POLICY_FORCE_LOCK + ", which doesn't have [" + android.Manifest.permission.LOCK_DEVICE + "]");
        }
        /**
         * `dumpsys device_policy` (DevicePolicyManagerService.dump, the parts that tools parse, e.g. bedstead's
         * AdbDevicePolicyParser27): the immutable state, no owners (Owners prints nothing then), no admin services and the
         * policy data of user 0 without admins. The constants, statistics, policy engine and caches are not here. DUMP.
         */
        @Override protected void dump(java.io.FileDescriptor fd, java.io.PrintWriter pw, String[] args) {
            Windows.enforceDump();
            android.content.pm.PackageManager pm = Broker.context.getPackageManager();
            pw.println("Current Device Policy Manager state:");
            pw.println("  Immutable state:");
            pw.println("    mHasFeature=" + pm.hasSystemFeature(android.content.pm.PackageManager.FEATURE_DEVICE_ADMIN));
            pw.println("    mIsWatch=" + pm.hasSystemFeature(android.content.pm.PackageManager.FEATURE_WATCH));
            pw.println("    mIsAutomotive=" + pm.hasSystemFeature(android.content.pm.PackageManager.FEATURE_AUTOMOTIVE));
            pw.println("    mHasTelephonyFeature=" + pm.hasSystemFeature(android.content.pm.PackageManager.FEATURE_TELEPHONY));
            pw.println("    mSafetyChecker=null");
            pw.println("  ");   // after the owners, the admin services and before the data of the user (blank lines are indented)
            pw.println("  ");
            pw.println("  ");
            pw.println("  Enabled Device Admins (User 0, provisioningState: " + android.app.admin.DevicePolicyManager.STATE_USER_UNMANAGED + "):");
            pw.println("  ");
            pw.println("    mPasswordOwner=-1");
            pw.println("    mPasswordTokenHandle=0");
            pw.println("    mAppsSuspended=false");
            pw.println("    mUserSetupComplete=" + (android.provider.Settings.Secure.getInt(Broker.context.getContentResolver(), android.provider.Settings.Secure.USER_SETUP_COMPLETE, 0) != 0));
            pw.println("    mAffiliationIds=[]");
            pw.println("  ");
        }
        /** DPMS.startManagedQuickContact: there is no managed profile (getManagedUserId < 0), so nothing starts */
        public void startManagedQuickContact(String lookupKey, long contactId, boolean ignored, long directoryId, android.content.Intent original) { }
        public android.content.ComponentName getDeviceOwnerComponent(boolean callingUserOnly) { return null; }   // DevicePolicyManager.isDeviceOwnerApp: none
        public android.content.ComponentName getDeviceOwnerComponentOnUser(int userId) { return null; }
        public android.content.ComponentName getRestrictionsProvider(int userHandle) { return null; }   // set by a profile owner: none
        /** DevicePolicyManagerService without an admin (no FEATURE_DEVICE_ADMIN): null, no account type is managed */
        public String[] getAccountTypesWithManagementDisabledAsUser(int userId, String callerPackageName, boolean parent) { return null; }
        public int getPermissionPolicy(android.content.ComponentName admin) { return android.app.admin.DevicePolicyManager.PERMISSION_POLICY_PROMPT; }
        /** DevicePolicyResourcesManager: no admin replaced a string, the caller uses its default */
        public android.app.admin.ParcelableResource getString(String stringId) { return null; }
        public int getPermissionGrantState(android.content.ComponentName admin, String caller, String pkg, String perm) {
            return android.app.admin.DevicePolicyManager.PERMISSION_GRANT_STATE_DEFAULT;
        }
        /** Asked when roles are granted: one user, so the device policy management role's qualification may be bypassed
         *  unless the user has an account (hasIncompatibleAccountsOnAnyUser: no owner could be set then). */
        public boolean shouldAllowBypassingDevicePolicyManagementRoleQualification() {
            Roles.enforce(Roles.MANAGE);
            long id = Binder.clearCallingIdentity();
            try { return android.accounts.AccountManager.get(Broker.context).getAccounts().length == 0; }
            finally { Binder.restoreCallingIdentity(id); }
        }
    }

    /** SupervisionManager ("supervision", SupervisionService): one user, the main one, not supervised; no supervising profile,
     *  so no supervision credentials and no app holds supervision. The PermissionController asks it when it grants roles. */
    static final class Supervision extends android.app.supervision.ISupervisionManager.Stub {
        @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
        }
        private static void queryUsers() {
            try { Roles.enforce(android.Manifest.permission.QUERY_USERS); } catch (SecurityException e) { Roles.enforce(android.Manifest.permission.MANAGE_USERS); }
        }
        public boolean isSupervisionEnabledForUser(int userId) { queryUsers(); Roles.user(userId); return false; }
        public String getActiveSupervisionAppPackage(int userId) { Roles.user(userId); return null; }
        public android.content.Intent createConfirmSupervisionCredentialsIntent(int userId) { queryUsers(); Roles.user(userId); return null; }   // not supervised
        public boolean hasSupervisionCredentials() { queryUsers(); return false; }   // no supervising profile
        /** No user but the main one, none supervised: roles' supervision qualification may be bypassed (as there). */
        public boolean shouldAllowBypassingSupervisionRoleQualification() { Roles.enforce(Roles.MANAGE); return true; }
        public android.app.supervision.SupervisionRecoveryInfo getSupervisionRecoveryInfo() { queryUsers(); return null; }   // none set
        /** Supervising is not offered here (no supervising profile, no supervision app). */
        public void setSupervisionEnabledForUser(int userId, boolean enabled) { throw new UnsupportedOperationException("no supervision on this device"); }
        public void setSupervisionRecoveryInfo(android.app.supervision.SupervisionRecoveryInfo info) { throw new UnsupportedOperationException("no supervision on this device"); }
        public void registerSupervisionListener(int userId, android.app.supervision.ISupervisionListener l) {}     // the state does not change
        public void unregisterSupervisionListener(android.app.supervision.ISupervisionListener l) {}
    }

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

    /**
     * WebViewUpdateService ("webviewupdate"): the provider is the installed package of framework-res
     * config_webview_packages (AOSP: com.android.webview); no relro files (WebViewLibraryLoader loads without them),
     * no provider switching (Settings / developer options).
     */
    static final class WebViewUpdate extends android.webkit.IWebViewUpdateService.Stub {
        static final String PROVIDER = "com.android.webview";
        // WebViewUpdateServiceImpl2.PACKAGE_FLAGS
        static final long FLAGS = PackageManager.GET_META_DATA | PackageManager.GET_SIGNATURES | PackageManager.GET_SHARED_LIBRARY_FILES
                | PackageManager.MATCH_DIRECT_BOOT_AWARE | PackageManager.MATCH_DIRECT_BOOT_UNAWARE;
        @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
        }
        android.content.pm.PackageInfo current() {
            return Am.pm.byName.containsKey(PROVIDER) ? Am.pm.getPackageInfo(PROVIDER, FLAGS, 0) : null;
        }
        android.webkit.WebViewProviderInfo info() {
            android.content.pm.PackageInfo pi = current();
            return pi == null ? null : new android.webkit.WebViewProviderInfo(PROVIDER, "Android WebView", true, false, null);
        }
        public void notifyRelroCreationCompleted() {}
        public android.webkit.WebViewProviderResponse waitForAndGetProvider() {
            android.content.pm.PackageInfo pi = current();
            return new android.webkit.WebViewProviderResponse(pi, pi != null ? android.webkit.WebViewFactory.LIBLOAD_SUCCESS
                    : android.webkit.WebViewFactory.LIBLOAD_FAILED_LISTING_WEBVIEW_PACKAGES);
        }
        public String changeProviderAndSetting(String p) { return current() == null ? "" : PROVIDER; }
        public android.webkit.WebViewProviderInfo[] getValidWebViewPackages() { return getAllWebViewPackages(); }
        public android.webkit.WebViewProviderInfo[] getAllWebViewPackages() {
            android.webkit.WebViewProviderInfo i = info();
            return i == null ? new android.webkit.WebViewProviderInfo[0] : new android.webkit.WebViewProviderInfo[] {i};
        }
        public String getCurrentWebViewPackageName() { return current() == null ? null : PROVIDER; }
        public android.content.pm.PackageInfo getCurrentWebViewPackage() { return current(); }
        public android.webkit.WebViewProviderInfo getDefaultWebViewPackage() { return info(); }
    }

    /**
     * PowerManager ("power"): the desktop is always interactive, never in battery saver or device idle (Doze).
     * Wake locks are kept per binder as PowerManagerService does (WAKE_LOCK permission enforced); they do not keep
     * the desktop's screen on (not built: idle inhibition).
     */
    /** PowerManagerService.LocalService for the services in the broker (GameManagerService): a device without a power HAL
     *  (setPowerMode, setPowerBoost: nothing to tell, as PowerManagerService's native wrapper finds none), whose screen,
     *  its timeouts, doze and power key are the desktop's (nothing of WindowManager, DreamManager or device admins to
     *  apply), interactive, never asleep, without battery saver, device idle or low power standby (see Power). */
    static final class PowerInternal extends android.os.PowerManagerInternal {
        final java.util.List<LowPowerModeListener> observers = new java.util.concurrent.CopyOnWriteArrayList<>();
        @Override public void setUserActivityTimeoutOverrideFromWindowManager(long timeoutMillis) { }
        @Override public void setUserInactiveOverrideFromWindowManager() { }
        @Override public void setMaximumScreenOffTimeoutFromDeviceAdmin(int userId, long timeMs) { }
        @Override public void setDozeOverrideFromDreamManager(int screenState, int reason, float screenBrightness, boolean useNormalBrightnessForDoze) { }
        @Override public void setDrawWakeLockOverrideFromSidekick(boolean keepState) { }
        @Override public android.os.PowerSaveState getLowPowerState(int serviceType) { return ((Power) Broker.SERVICES.get("power")).getPowerSaveState(serviceType); }
        /** battery saver never changes here: kept, never called */
        @Override public void registerLowPowerModeObserver(LowPowerModeListener listener) { observers.add(listener); }
        @Override public boolean setDeviceIdleMode(boolean enabled) { return false; }
        @Override public boolean setLightDeviceIdleMode(boolean enabled) { return false; }
        @Override public void setDeviceIdleWhitelist(int[] appids) { }
        @Override public void setDeviceIdleTempWhitelist(int[] appids) { }
        @Override public void setLowPowerStandbyAllowlist(int[] uids) { }
        @Override public void setLowPowerStandbyActive(boolean active) { }
        /** the uid states PowerManagerService keeps to disable wake locks of idle uids: no wake lock is held for real here */
        @Override public void startUidChanges() { }
        @Override public void finishUidChanges() { }
        @Override public void updateUidProcState(int uid, int procState) { }
        @Override public void uidGone(int uid) { }
        @Override public void uidActive(int uid) { }
        @Override public void uidIdle(int uid) { }
        @Override public boolean isGroupInteractive(int groupId) { return groupId == android.view.Display.DEFAULT_DISPLAY_GROUP; }
        @Override public boolean isAnyDefaultAdjacentGroupInteractive() { return true; }
        @Override public boolean isDefaultGroupAdjacent(int groupId) { return false; }
        @Override public void setForceDisableWakelocks(boolean force) { }
        @Override public void setPowerBoost(int boost, int durationMs) { }
        @Override public void setPowerMode(int mode, boolean enabled) { }
        @Override public boolean wasDeviceIdleFor(long ms) { return false; }
        /** awake since boot, never asleep (PowerManagerService's initial values) */
        @Override public android.os.PowerManager.WakeData getLastWakeup() { return new android.os.PowerManager.WakeData(0, android.os.PowerManager.WAKE_REASON_UNKNOWN, 0); }
        @Override public android.os.PowerManager.SleepData getLastGoToSleep() { return new android.os.PowerManager.SleepData(0, android.os.PowerManager.GO_TO_SLEEP_REASON_APPLICATION); }
        @Override public boolean interceptPowerKeyDown(android.view.KeyEvent event) { return false; }
        @Override public void nap(long eventTime, boolean allowWake) { }
        @Override public boolean isAmbientDisplaySuppressed() { return false; }
        @Override public void setDevicePostured(boolean isPostured) { }
        @Override public void updateSettings() { }
    }

    static final class Power extends android.os.IPowerManager.Stub implements Broker.Receives {
        final java.util.Map<IBinder, String> locks = new java.util.concurrent.ConcurrentHashMap<>();
        Power() { super(); }
        @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
        }
        void wakeLock(IBinder lock, String tag) {
            Broker.who("power.acquireWakeLock");
            if (Am.checkComponentPermission(android.Manifest.permission.WAKE_LOCK, Binder.getCallingPid(), Binder.getCallingUid(), 0, -1, true)
                    != PackageManager.PERMISSION_GRANTED)
                throw new SecurityException("Neither user " + Binder.getCallingUid() + " nor current process has android.permission.WAKE_LOCK.");
            java.util.Objects.requireNonNull(lock, "lock must not be null");
            locks.put(lock, Binder.getCallingUid() + " " + tag);
        }
        @Override public void acquireWakeLock(IBinder lock, int flags, String tag, String pkg, android.os.WorkSource ws, String historyTag,
                int displayId, android.os.IWakeLockCallback cb) { wakeLock(lock, tag); }
        @Override public void acquireWakeLockAsync(IBinder lock, int flags, String tag, String pkg, android.os.WorkSource ws, String historyTag) { wakeLock(lock, tag); }
        @Override public void releaseWakeLock(IBinder lock, int flags) { locks.remove(lock); }
        @Override public void releaseWakeLockAsync(IBinder lock, int flags) { locks.remove(lock); }
        @Override public void updateWakeLockUidsAsync(IBinder lock, int[] uids) {}
        @Override public void updateWakeLockWorkSource(IBinder lock, android.os.WorkSource ws, String historyTag) {}
        @Override public boolean isWakeLockLevelSupported(int level) { return true; }
        @Override public boolean isWakeLockLevelSupportedWithDisplayId(int level, int displayId) { return true; }
        /** PowerManagerService.shutdown, only for the shell: the "machine" is the broker with its apps (Life). */
        @Override public void shutdown(boolean confirm, String reason, boolean wait) {
            if (Binder.getCallingUid() != android.os.Process.SHELL_UID) throw new SecurityException("uid " + Binder.getCallingUid() + " may not shut down");
            if ("idle".equals(reason)) Life.leave(); else Life.shutdown();
        }
        /** The desktop's session unlocked and awake (Screen). */
        @Override public boolean isInteractive() { return Screen.interactive(); }
        @Override public boolean isDisplayInteractive(int displayId) { return Screen.interactive(); }
        /** A receiver of SCREEN_ON/OFF or USER_PRESENT: from now on they follow the desktop session (Screen). */
        public void receiver(String action, int uid) { Screen.watch(); }
        @Override public boolean isPowerSaveMode() { return false; }
        @Override public android.os.PowerSaveState getPowerSaveState(int type) {
            return new android.os.PowerSaveState.Builder().setBatterySaverEnabled(false).setGlobalBatterySaverEnabled(false)
                    .setLocationMode(android.os.PowerManager.LOCATION_MODE_NO_CHANGE).setSoundTriggerMode(android.os.PowerManager.SOUND_TRIGGER_MODE_ALL_ENABLED)
                    .setBrightnessFactor(0.5f).build();
        }
        @Override public boolean isDeviceIdleMode() { return false; }
        @Override public boolean isLightDeviceIdleMode() { return false; }
        /** LowPowerStandbyController on a device without it (config_lowPowerStandbySupported false, AOSP's default):
         *  never enabled, so every package is exempt and every reason allowed; its setters check the caller, log and change
         *  nothing (policy null, no active standby ports) */
        public boolean isLowPowerStandbySupported() { lowPowerStandby("isLowPowerStandbySupported"); return false; }
        /** PMS: DEVICE_POWER, else MANAGE_LOW_POWER_STANDBY (enforceCallingOrSelfPermission with the method's name) */
        static void lowPowerStandby(String method) {
            int pid = Binder.getCallingPid(), uid = Binder.getCallingUid();
            if (Am.checkComponentPermission(android.Manifest.permission.DEVICE_POWER, pid, uid, 0, -1, true) == PackageManager.PERMISSION_GRANTED
                    || Am.checkComponentPermission(android.Manifest.permission.MANAGE_LOW_POWER_STANDBY, pid, uid, 0, -1, true) == PackageManager.PERMISSION_GRANTED) return;
            throw new SecurityException(method + ": Neither user " + uid + " nor current process has " + android.Manifest.permission.MANAGE_LOW_POWER_STANDBY + ".");
        }
        private static final String NOT_SUPPORTED = "Low Power Standby is not supported on this device";
        public void setLowPowerStandbyEnabled(boolean enabled) { lowPowerStandby("setLowPowerStandbyEnabled"); android.util.Slog.w("LowPowerStandbyController", NOT_SUPPORTED); }
        public void setLowPowerStandbyActiveDuringMaintenance(boolean active) { lowPowerStandby("setLowPowerStandbyActiveDuringMaintenance"); android.util.Slog.w("LowPowerStandbyController", NOT_SUPPORTED); }
        /** forceActive: active only if supported (LowPowerStandbyController.updateActiveLocked), so never here */
        public void forceLowPowerStandbyActive(boolean active) { lowPowerStandby("forceLowPowerStandbyActive"); }
        public void setLowPowerStandbyPolicy(android.os.IPowerManager.LowPowerStandbyPolicy policy) { lowPowerStandby("setLowPowerStandbyPolicy"); android.util.Slog.w("LowPowerStandbyController", NOT_SUPPORTED); }
        public android.os.IPowerManager.LowPowerStandbyPolicy getLowPowerStandbyPolicy() { lowPowerStandby("getLowPowerStandbyPolicy"); return null; }
        /** SET_LOW_POWER_STANDBY_PORTS, the ports checked (validatePorts); their locks only matter while it is enabled */
        public void acquireLowPowerStandbyPorts(IBinder token, java.util.List<android.os.IPowerManager.LowPowerStandbyPortDescription> ports) {
            standbyPorts("acquireLowPowerStandbyPorts");
            for (android.os.IPowerManager.LowPowerStandbyPortDescription d : ports)
                if (d.portNumber < 0 || d.portNumber > 0xFFFF) throw new IllegalArgumentException("port out of range:" + d.portNumber);
        }
        public void releaseLowPowerStandbyPorts(IBinder token) { standbyPorts("releaseLowPowerStandbyPorts"); }
        public java.util.List<android.os.IPowerManager.LowPowerStandbyPortDescription> getActiveLowPowerStandbyPorts() {
            lowPowerStandby("getActiveLowPowerStandbyPorts");
            return new java.util.ArrayList<>();
        }
        static void standbyPorts(String method) {
            if (Am.checkComponentPermission(android.Manifest.permission.SET_LOW_POWER_STANDBY_PORTS, Binder.getCallingPid(), Binder.getCallingUid(), 0, -1, true) != PackageManager.PERMISSION_GRANTED)
                throw new SecurityException(method + ": Neither user " + Binder.getCallingUid() + " nor current process has " + android.Manifest.permission.SET_LOW_POWER_STANDBY_PORTS + ".");
        }
        public boolean isLowPowerStandbyEnabled() { return false; }
        public boolean isExemptFromLowPowerStandby() { return true; }
        public boolean isReasonAllowedInLowPowerStandby(int reason) { return true; }
        public boolean isFeatureAllowedInLowPowerStandby(String feature) { return true; }
        /** PMS.getBatteryDischargePrediction: null on power; on battery no enhanced (personalized) prediction is set, so
         *  BatteryStatsImpl.computeBatteryTimeRemaining, which is -1 without measured discharge steps (none kept here) */
        public android.os.ParcelDuration getBatteryDischargePrediction() {
            return BatteryProperties.changed().getIntExtra(android.os.BatteryManager.EXTRA_PLUGGED, 0) != 0 ? null : new android.os.ParcelDuration(-1);
        }
        public boolean isBatteryDischargePredictionPersonalized() { return false; }
        /** PMS.reboot: REBOOT (signature|privileged) first; restarting the machine is not built for whoever holds it */
        public void reboot(boolean confirm, String reason, boolean wait) {
            if (Am.checkComponentPermission(android.Manifest.permission.REBOOT, Binder.getCallingPid(), Binder.getCallingUid(), 0, -1, true)
                    != PackageManager.PERMISSION_GRANTED)
                throw new SecurityException("Neither user " + Binder.getCallingUid() + " nor current process has android.permission.REBOOT.");
            throw new UnsupportedOperationException("reboot: not built");
        }
    }

    /** DeviceIdleController ("deviceidle"): no Doze and no app standby, so nothing is exempt from them: the exemption lists
     *  are empty (an app asks with PowerManager.isIgnoringBatteryOptimizations) and their callers are checked as there. */
    /** NetworkPolicyManagerService on a device without network policies (no data saver, no metered limits, no uid rules):
     *  listeners (DownloadProvider's DownloadThread) may register, nothing ever changes for them. Changing policies is
     *  not for apps (MANAGE_NETWORK_POLICY): not here. */
    static final class NetPolicy extends android.net.INetworkPolicyManager.Stub {
        NetPolicy() { super(Broker.ENF); }
        @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
        }
        /** enforceAnyPermissionOf(CONNECTIVITY_INTERNAL, OBSERVE_NETWORK_POLICY) */
        static void observer() {
            for (String p : new String[] {android.Manifest.permission.CONNECTIVITY_INTERNAL, android.Manifest.permission.OBSERVE_NETWORK_POLICY})
                if (Am.checkComponentPermission(p, Binder.getCallingPid(), Binder.getCallingUid(), 0, -1, true) == PackageManager.PERMISSION_GRANTED) return;
            throw new SecurityException("Requires one of the following permissions: " + android.Manifest.permission.CONNECTIVITY_INTERNAL + ", " + android.Manifest.permission.OBSERVE_NETWORK_POLICY + ".");
        }
        @Override public void registerListener(android.net.INetworkPolicyListener l) { java.util.Objects.requireNonNull(l); observer(); }
        @Override public void unregisterListener(android.net.INetworkPolicyListener l) { java.util.Objects.requireNonNull(l); observer(); }
    }

    static final class DeviceIdle extends android.os.IDeviceIdleController.Stub {
        DeviceIdle() { super(Broker.ENF); }
        @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
        }
        static void enforce(String p) {
            if (Am.checkComponentPermission(p, Binder.getCallingPid(), Binder.getCallingUid(), 0, -1, true) != PackageManager.PERMISSION_GRANTED)
                throw new SecurityException("uid " + Binder.getCallingUid() + " does not have " + p);
        }
        static UnsupportedOperationException change() {
            enforce(android.Manifest.permission.DEVICE_POWER);
            return new UnsupportedOperationException("no Doze, no exemptions from it");
        }
        @Override public void addPowerSaveWhitelistApp(String name) { throw change(); }
        @Override public int addPowerSaveWhitelistApps(java.util.List<String> names) { throw change(); }
        @Override public void removePowerSaveWhitelistApp(String name) { throw change(); }
        @Override public void removeSystemPowerWhitelistApp(String name) { throw change(); }
        @Override public void restoreSystemPowerWhitelistApp(String name) { throw change(); }
        @Override public String[] getRemovedSystemPowerWhitelistApps() { return new String[0]; }
        @Override public String[] getSystemPowerWhitelistExceptIdle() { return new String[0]; }
        @Override public String[] getSystemPowerWhitelist() { return new String[0]; }
        @Override public String[] getUserPowerWhitelist() { return new String[0]; }
        @Override public String[] getFullPowerWhitelistExceptIdle() { return new String[0]; }
        @Override public String[] getFullPowerWhitelist() { return new String[0]; }
        @Override public int[] getAppIdWhitelistExceptIdle() { return new int[0]; }
        @Override public int[] getAppIdWhitelist() { return new int[0]; }
        @Override public int[] getAppIdUserWhitelist() { return new int[0]; }
        @Override public int[] getAppIdTempWhitelist() { return new int[0]; }
        @Override public boolean isPowerSaveWhitelistExceptIdleApp(String name) { return false; }
        @Override public boolean isPowerSaveWhitelistApp(String name) { return false; }
        /** The temporary exemptions last as long as the Constants' defaults say; without Doze they change nothing. */
        static long temporary(long ms) { enforce(android.Manifest.permission.CHANGE_DEVICE_IDLE_TEMP_WHITELIST); return ms; }
        @Override public void addPowerSaveTempWhitelistApp(String name, long ms, int user, int reason, String text) { temporary(ms); }
        @Override public long addPowerSaveTempWhitelistAppForMms(String name, int user, int reason, String text) { return temporary(60_000); }
        @Override public long addPowerSaveTempWhitelistAppForSms(String name, int user, int reason, String text) { return temporary(20_000); }
        @Override public long whitelistAppTemporarily(String name, int user, int reason, String text) { return temporary(150_000); }
        @Override public void exitIdle(String reason) { enforce(android.Manifest.permission.DEVICE_POWER); }
    }

    /** DomainVerificationManagerStub ("domain_verification"): no verification agent and no choice of hosts, so web links are
     *  the desktop browser's and no host of a package is verified or selected. */
    static final class DomainVerification extends android.content.pm.verify.domain.IDomainVerificationManager.Stub {
        @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
        }
        /** DomainVerificationService.getDomainVerificationUserState: the hosts as DomainVerificationCollector.collectAllWebDomains. */
        @Override public android.content.pm.verify.domain.DomainVerificationUserState getDomainVerificationUserState(String pkg, int userId) {
            int uid = Binder.getCallingUid();
            if (userId != android.os.UserHandle.getUserId(uid)) throw new SecurityException("Caller is not allowed to edit other users");
            Pm.Pkg k = Broker.pm.byName.get(pkg);
            if (k == null)
                throw new android.os.ServiceSpecificException(android.content.pm.verify.domain.DomainVerificationManager.INTERNAL_ERROR_NAME_NOT_FOUND, "Package " + pkg + " unavailable");
            java.util.Map<String, Integer> hosts = new android.util.ArrayMap<>();
            for (android.content.pm.PackageParser.Activity a : k.p.activities) for (android.content.pm.PackageParser.ActivityIntentInfo i : a.intents) {
                if (!i.hasCategory(android.content.Intent.CATEGORY_DEFAULT) || !i.handlesWebUris(false)) continue;
                for (int n = 0; n < i.countDataAuthorities(); n++) {
                    String h = i.getDataAuthority(n).getHost();
                    if (HOST.matcher(h).matches()) hosts.put(h, android.content.pm.verify.domain.DomainVerificationUserState.DOMAIN_STATE_NONE);
                }
            }
            return new android.content.pm.verify.domain.DomainVerificationUserState(java.util.UUID.nameUUIDFromBytes((pkg + k.uid).getBytes()), pkg,
                    android.os.UserHandle.of(userId), true, hosts);
        }
        static final java.util.regex.Pattern HOST = java.util.regex.Pattern.compile("(\\*\\.)?" + android.util.Patterns.DOMAIN_NAME.pattern());
        /** What verification agents and the Settings app do (DomainVerificationEnforcer). */
        static UnsupportedOperationException no(String p) { DeviceIdle.enforce(p); return new UnsupportedOperationException("no domain verification"); }
        static final String AGENT = android.Manifest.permission.DOMAIN_VERIFICATION_AGENT, SELECT = android.Manifest.permission.UPDATE_DOMAIN_VERIFICATION_USER_SELECTION;
        @Override public java.util.List<String> queryValidVerificationPackageNames() { throw no(AGENT); }
        @Override public android.content.pm.verify.domain.DomainVerificationInfo getDomainVerificationInfo(String pkg) { throw no(AGENT); }
        @Override public int setDomainVerificationStatus(String id, android.content.pm.verify.domain.DomainSet d, int state) { throw no(AGENT); }
        @Override public void setUriRelativeFilterGroups(String pkg, android.os.Bundle b) { throw no(AGENT); }
        @Override public android.os.Bundle getUriRelativeFilterGroups(String pkg, java.util.List<String> d) { throw no(AGENT); }
        @Override public java.util.List<android.content.pm.verify.domain.DomainOwner> getOwnersForDomain(String d, int user) { throw no(SELECT); }
        @Override public void setDomainVerificationLinkHandlingAllowed(String pkg, boolean on, int user) { throw no(SELECT); }
        @Override public int setDomainVerificationUserSelection(String id, android.content.pm.verify.domain.DomainSet d, boolean on, int user) { throw no(SELECT); }
    }

    /** ThermalService ("thermalservice"): no thermal HAL, so status NONE and no temperatures; listeners are accepted and,
     *  as with a status that never changes, called once with the current status (as ThermalManagerService on register). */
    static final class Thermal extends android.os.IThermalService.Stub {
        Thermal() { super(); }
        @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
        }
        @Override public boolean registerThermalStatusListener(android.os.IThermalStatusListener l) {
            try { l.onStatusChange(android.os.Temperature.THROTTLING_NONE); } catch (RemoteException e) { return false; }
            return true;
        }
        @Override public boolean unregisterThermalStatusListener(android.os.IThermalStatusListener l) { return true; }
        @Override public boolean registerThermalEventListener(android.os.IThermalEventListener l) { return true; }
        @Override public boolean unregisterThermalEventListener(android.os.IThermalEventListener l) { return true; }
        @Override public int getCurrentThermalStatus() { return android.os.Temperature.THROTTLING_NONE; }
        @Override public android.os.Temperature[] getCurrentTemperatures() { return new android.os.Temperature[0]; }
        @Override public float getThermalHeadroom(int seconds) { return Float.NaN; }   // no data (as without a HAL)
        @Override public float[] getThermalHeadroomThresholds() { return new float[0]; }
    }

    /** SafetyCenterService of the permission module (always published from Android 13): Safety Center is not enabled
     *  here (no SafetyCenter UI and sources), so PermissionController's privacy sources stay inactive. */
    static final class SafetyCenter extends android.safetycenter.ISafetyCenterManager.Stub {
        @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
        }
        public boolean isSafetyCenterEnabled() { return false; }
    }

    /** BatteryService/healthd on a device without a battery: no battery property is supported (BatteryManager then
     *  answers Integer.MIN_VALUE / Long.MIN_VALUE, as for an unsupported property). */
    static final class BatteryProperties extends android.os.IBatteryPropertiesRegistrar.Stub implements Broker.Receives {
        @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
        }
        public int getProperty(int id, android.os.BatteryProperty prop) { return -19; }   // -ENODEV: not supported
        /** BatteryService's sticky ACTION_BATTERY_CHANGED as it is now (Battery) */
        static android.content.Intent changed() { return Battery.changed(); }
        /** A receiver of the battery's broadcasts: from now on they follow the desktop (Battery). */
        public void receiver(String action, int uid) { Battery.watch(); }
        public void scheduleUpdate() {}
    }
    /**
     * DeviceIdentifiersPolicyService ("device_identifiers", Build.getSerial): ro.serialno for a caller that may read device
     * identifiers (TelephonyPermissions.checkCallingOrSelfReadDeviceIdentifiers with LegacyPermissionManagerService's
     * checkDeviceIdentifierAccess: system or root, READ_PRIVILEGED_PHONE_STATE, the app op READ_DEVICE_IDENTIFIERS; no
     * device owner and no carrier privileges here). Otherwise "unknown" for an app before Q with READ_PHONE_STATE, else
     * the SecurityException.
     */
    static final class DeviceIdentifiers extends android.os.IDeviceIdentifiersPolicyService.Stub {
        @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
        }
        public String getSerial() { return serial(null); }
        public String getSerialForPackage(String pkg, String featureId) {
            int uid = Binder.getCallingUid();
            Pm.Pkg k = pkg == null ? null : Broker.pm.byName.get(pkg);
            if (k == null || k.p == null || android.os.UserHandle.getUid(android.os.UserHandle.getUserId(uid), k.p.applicationInfo.uid) != uid)
                throw new IllegalArgumentException("Invalid callingPackage or callingPackage does not belong to caller's uid:" + uid);
            return serial(k);
        }
        static String serial(Pm.Pkg k) {
            int uid = Binder.getCallingUid(), pid = Binder.getCallingPid(), app = android.os.UserHandle.getAppId(uid);
            boolean ok = app == android.os.Process.SYSTEM_UID || app == android.os.Process.ROOT_UID
                    || Am.checkComponentPermission(android.Manifest.permission.READ_PRIVILEGED_PHONE_STATE, pid, uid, 0, -1, true) == PackageManager.PERMISSION_GRANTED
                    || k != null && Broker.appOps.checkOperation(android.app.AppOpsManager.OP_READ_DEVICE_IDENTIFIERS, uid, k.name) == android.app.AppOpsManager.MODE_ALLOWED;
            if (ok) return android.os.SystemProperties.get("ro.serialno", android.os.Build.UNKNOWN);
            if (k != null && k.p.applicationInfo.targetSdkVersion < android.os.Build.VERSION_CODES.Q
                    && Am.checkComponentPermission(android.Manifest.permission.READ_PHONE_STATE, pid, uid, 0, -1, true) == PackageManager.PERMISSION_GRANTED)
                return android.os.Build.UNKNOWN;
            throw new SecurityException("getSerial: The uid " + uid + " does not meet the requirements to access device identifiers.");
        }
    }
    /** BatteryStatsService ("batterystats"): present, as BatteryManager needs it; no statistics are kept. */
    static final class BatteryStats extends com.android.internal.app.IBatteryStats.Stub {
        BatteryStats() { super(Broker.ENF); }
        @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
        }
        /** BatteryStatsImpl.isCharging (no permission): mCharging starts true and goes false on battery; on power it goes false
         *  only when the level falls, which needs the level history this service does not keep */
        public boolean isCharging() {
            return BatteryProperties.changed().getIntExtra(android.os.BatteryManager.EXTRA_PLUGGED, 0) != 0;
        }
        /** BatteryStatsService.getCellularBatteryStats: UPDATE_DEVICE_STATS or BATTERY_STATS; no modem activity is measured
         *  here (no modem energy reports through ModemManager): all times and counts 0. */
        public android.os.connectivity.CellularBatteryStats getCellularBatteryStats() {
            if (Am.checkComponentPermission(android.Manifest.permission.UPDATE_DEVICE_STATS, Binder.getCallingPid(), Binder.getCallingUid(), 0, -1, true) != PackageManager.PERMISSION_GRANTED
                    && Am.checkComponentPermission(android.Manifest.permission.BATTERY_STATS, Binder.getCallingPid(), Binder.getCallingUid(), 0, -1, true) != PackageManager.PERMISSION_GRANTED)
                throw new SecurityException("Neither user " + Binder.getCallingUid() + " nor current process has android.permission.BATTERY_STATS.");
            return new android.os.connectivity.CellularBatteryStats(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, new long[android.os.BatteryStats.NUM_DATA_CONNECTION_TYPES],
                    new long[android.telephony.CellSignalStrength.getNumSignalStrengthLevels()], new long[android.telephony.ModemActivityInfo.getNumTxPowerLevels()], 0);
        }
        /** BatteryStatsImpl.computeChargeTimeRemaining: -1 on battery, and on power without charge steps measured (none here) */
        public long computeChargeTimeRemaining() { return -1; }
        /** BatteryStatsService.takeUidSnapshotsAsync: BATTERY_STATS unless only the caller's own uid is asked for (a
         *  SecurityException goes to the receiver); a uid without statistics (all here) gets an empty UidHealthStats */
        public void takeUidSnapshotsAsync(int[] uids, android.os.ResultReceiver rr) {
            int caller = Binder.getCallingUid();
            if (!java.util.Arrays.stream(uids).allMatch(u -> u == caller)
                    && Am.checkComponentPermission(android.Manifest.permission.BATTERY_STATS, Binder.getCallingPid(), caller, 0, -1, true) != PackageManager.PERMISSION_GRANTED) {
                rr.send(com.android.internal.app.IBatteryStats.RESULT_SECURITY_EXCEPTION, android.os.Bundle.forPair(com.android.internal.app.IBatteryStats.KEY_EXCEPTION_MESSAGE,
                        "Neither user " + caller + " nor current process has android.permission.BATTERY_STATS."));
                return;
            }
            android.os.health.HealthStatsParceler[] out = new android.os.health.HealthStatsParceler[uids.length];
            for (int i = 0; i < uids.length; i++) out[i] = new android.os.health.HealthStatsParceler(new android.os.health.HealthStatsWriter(android.os.health.UidHealthStats.CONSTANTS));
            android.os.Bundle b = new android.os.Bundle(1);
            b.putParcelableArray(com.android.internal.app.IBatteryStats.KEY_UID_SNAPSHOTS, out);
            rr.send(com.android.internal.app.IBatteryStats.RESULT_OK, b);
        }
    }

    /**
     * PlatformCompat ("platform_compat"), as system services here ask it (CompatChanges), and the changes off for an app
     * (bindApplication, Am): the build's compat changes (system/etc/compatconfig) as CompatChange.isEnabled decides
     * them: a package's override (`am compat`, setOverrides) first, else off when disabled by default or gated by a
     * target SDK above the app's. Overrides are kept for the broker's lifetime (not in compat overrides XML).
     */
    static final class Compat extends com.android.internal.compat.IPlatformCompat.Stub {
        /** id -> the target SDK from which it is on (enableSinceTargetSdk; enableAfterTargetSdk + 1), MAX_VALUE: disabled */
        private static java.util.Map<Long, Integer> gated;
        static synchronized java.util.Map<Long, Integer> gated() {
            if (gated != null) return gated;
            java.util.Map<Long, Integer> m = new java.util.HashMap<>();
            // the host tree's merged file; on the device build (device-ART path) the files CompatConfig.create reads:
            // /system/etc/compatconfig and each /apex/*/etc/compatconfig
            java.util.List<java.io.File> files = new java.util.ArrayList<>();
            java.io.File merged = new java.io.File("/system/etc/compatconfig/merged_compat_config.xml");
            if (merged.exists()) files.add(merged);
            else {
                java.util.List<java.io.File> dirs = new java.util.ArrayList<>(java.util.List.of(new java.io.File("/system/etc/compatconfig")));
                java.io.File[] apexes = new java.io.File("/apex").listFiles();
                if (apexes != null) for (java.io.File a : apexes) dirs.add(new java.io.File(a, "etc/compatconfig"));
                for (java.io.File d : dirs) { java.io.File[] l = d.listFiles((x, n) -> n.endsWith(".xml")); if (l != null) files.addAll(java.util.List.of(l)); }
            }
            for (java.io.File file : files) try (java.io.FileInputStream in = new java.io.FileInputStream(file)) {
                org.xmlpull.v1.XmlPullParser x = android.util.Xml.newPullParser();
                x.setInput(in, null);
                for (int e; (e = x.next()) != org.xmlpull.v1.XmlPullParser.END_DOCUMENT; ) {
                    if (e != org.xmlpull.v1.XmlPullParser.START_TAG || !"compat-change".equals(x.getName())) continue;
                    String since = x.getAttributeValue(null, "enableSinceTargetSdk"), after = x.getAttributeValue(null, "enableAfterTargetSdk");
                    long id = Long.parseLong(x.getAttributeValue(null, "id"));
                    if (x.getAttributeValue(null, "name") != null) NAMES.put(x.getAttributeValue(null, "name"), id);
                    if ("true".equals(x.getAttributeValue(null, "disabled"))) m.put(id, Integer.MAX_VALUE);
                    else if (since != null) m.put(id, Integer.parseInt(since));
                    else if (after != null) m.put(id, Integer.parseInt(after) + 1);
                }
            } catch (java.io.IOException | org.xmlpull.v1.XmlPullParserException e) { throw new RuntimeException(e); }
            return gated = m;
        }
        private static final java.util.Map<String, Long> NAMES = new java.util.HashMap<>();   // CompatConfig.lookupChangeId
        /** per package: change id -> on (CompatChange's package overrides) */
        private static final java.util.Map<String, java.util.Map<Long, Boolean>> OVERRIDES = new java.util.concurrent.ConcurrentHashMap<>();
        /** the changes off for package pkg with this target SDK (CompatConfig.getDisabledChanges) */
        static long[] disabled(String pkg, int targetSdk) {
            java.util.Set<Long> ids = new java.util.HashSet<>(gated().keySet());
            ids.addAll(OVERRIDES.getOrDefault(pkg, java.util.Map.of()).keySet());
            return ids.stream().filter(id -> !enabled(id, pkg, targetSdk)).mapToLong(Long::longValue).sorted().toArray();
        }
        static boolean enabled(long id, String pkg, int targetSdk) {
            Boolean o = pkg == null ? null : OVERRIDES.getOrDefault(pkg, java.util.Map.of()).get(id);
            return o != null ? o : enabled(id, targetSdk);
        }
        /** ActivityManagerShellCommand.runCompat: enable|disable|reset [--no-kill] CHANGE PACKAGE, reset-all [--no-kill]
         *  PACKAGE; the package's processes end unless --no-kill (setOverrides / setOverridesForTest) */
        static int shell(android.os.ShellCommand sh, java.io.PrintWriter pw) {
            if (Am.checkComponentPermission(android.Manifest.permission.OVERRIDE_COMPAT_CHANGE_CONFIG, Binder.getCallingPid(), Binder.getCallingUid(), 0, -1, true)
                    != PackageManager.PERMISSION_GRANTED) { pw.println("Cannot override compat change config, requires OVERRIDE_COMPAT_CHANGE_CONFIG"); return -1; }
            String toggle = sh.getNextArgRequired();
            boolean kill = !"--no-kill".equals(sh.getNextOption());
            long id = -1;
            if (!toggle.equals("reset-all")) {
                if (toggle.endsWith("-all")) { pw.println("Invalid toggle value: '" + toggle + "'."); return -1; }   // by target SDK: not here
                String c = sh.getNextArgRequired();
                try { id = Long.parseLong(c); } catch (NumberFormatException e) { gated(); id = NAMES.getOrDefault(c, -1L); }
                if (id == -1) { pw.println("Unknown or invalid change: '" + c + "'."); return -1; }
            }
            String pkg = sh.getNextArgRequired();
            if (id != -1 && !gated().containsKey(id)) pw.println("Warning! Change " + id + " is not known yet. Enabling/disabling it could have no effect.");
            switch (toggle) {
                case "enable": case "disable":
                    OVERRIDES.computeIfAbsent(pkg, x -> new java.util.concurrent.ConcurrentHashMap<>()).put(id, toggle.equals("enable"));
                    pw.println((toggle.equals("enable") ? "Enabled" : "Disabled") + " change " + id + " for " + pkg + ".");
                    break;
                case "reset": {
                    java.util.Map<Long, Boolean> m = OVERRIDES.get(pkg);
                    if (m != null && m.remove(id) != null) pw.println("Reset change " + id + " for " + pkg + " to default value.");
                    else { pw.println("No override exists for changeId " + id + "."); return 0; }
                    break;
                }
                case "reset-all": OVERRIDES.remove(pkg); pw.println("Reset all changes for " + pkg + " to default value."); break;
                default: pw.println("Invalid toggle value: '" + toggle + "'."); return -1;
            }
            if (kill) { long t = Binder.clearCallingIdentity(); try { Am.forceStop(pkg, "compat change"); } finally { Binder.restoreCallingIdentity(t); } }
            return 0;
        }
        Compat() { super(Broker.ENF); }
        @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
        }
        static void enforce() {
            if (Am.checkComponentPermission(android.Manifest.permission.LOG_COMPAT_CHANGE, Binder.getCallingPid(), Binder.getCallingUid(), 0, -1, true)
                    != PackageManager.PERMISSION_GRANTED) throw new SecurityException("Access denied, requires: android.permission.LOG_COMPAT_CHANGE");
        }
        static boolean enabled(long id, int targetSdk) {
            Integer since = gated().get(id);   // AndroidBuildClassifier.platformTargetSdk: this release's
            return since == null || since != Integer.MAX_VALUE && Math.min(targetSdk, android.os.Build.VERSION.SDK_INT) >= since;
        }
        @Override public boolean isChangeEnabledByUid(long id, int uid) {
            enforce();
            Pm.Pkg k = Broker.pm.forUid(uid);
            return k == null || enabled(id, k.name, k.p.applicationInfo.targetSdkVersion);
        }
        @Override public boolean isChangeEnabled(long id, android.content.pm.ApplicationInfo ai) { enforce(); return enabled(id, ai.packageName, ai.targetSdkVersion); }
        /** PlatformCompat.isChangeEnabledByPackageName: the installed package's target SDK; for an unknown package
         *  CompatConfig.willChangeBeEnabled (on unless disabled by default; no overrides here). */
        @Override public boolean isChangeEnabledByPackageName(long id, String pkg, int userId) {
            enforce();
            Pm.Pkg k = Broker.pm.byName.get(pkg);
            if (k == null || k.p == null) { Integer since = gated().get(id); return since == null || since != Integer.MAX_VALUE; }   // CompatChange.defaultValue: not disabled
            return enabled(id, pkg, k.p.applicationInfo.targetSdkVersion);
        }
        @Override public void reportChangeByUid(long id, int uid) { enforce(); }
        @Override public void reportChange(long id, android.content.pm.ApplicationInfo ai) { enforce(); }
        @Override public void reportChangeByPackageName(long id, String pkg, int userId) { enforce(); }
    }
}
