package ahl;

import android.os.IBinder;
import com.android.server.LocalServices;
import com.android.server.SystemService;
import java.util.HashMap;
import java.util.Map;

/**
 * AOSP's system services of services.jar, run in the broker as SystemServiceManager runs them: constructor, onStart
 * (publishBinderService ends up in PUBLISHED instead of servicemanager, Broker.Sm.addService), the boot phases and the
 * one user's start. What they take from LocalServices and AMS has no own module for: Ami.
 */
final class SystemServices {
    /** publishBinderService of the service being started on this thread */
    static final ThreadLocal<Map<String, IBinder>> PUBLISHED = new ThreadLocal<>();
    private static final int[] PHASES = {SystemService.PHASE_WAIT_FOR_DEFAULT_DISPLAY, SystemService.PHASE_LOCK_SETTINGS_READY,
            SystemService.PHASE_SYSTEM_SERVICES_READY, SystemService.PHASE_DEVICE_SPECIFIC_SERVICES_READY,
            SystemService.PHASE_ACTIVITY_MANAGER_READY, SystemService.PHASE_THIRD_PARTY_APPS_CAN_START, SystemService.PHASE_BOOT_COMPLETED};

    /** The binder the service make makes publishes as name, after it went through every boot phase and the start of user 0 (it is late: the
     *  broker makes a service on its first lookup). */
    static IBinder start(java.util.function.Supplier<SystemService> make, String name) {
        IBinder[] b = new IBinder[1];
        Throwable[] e = new Throwable[1];
        // on the thread with the looper the services expect (SystemServer's main thread: new Handler() in boot phases)
        MAIN.runWithScissors(() -> { try { b[0] = startHere(make, name); } catch (Throwable x) { e[0] = x; } }, 0);   // an Error too: the thread must stay
        if (e[0] != null) throw new RuntimeException(e[0]);
        return b[0];
    }
    private static final android.os.Handler MAIN;
    static {
        System.loadLibrary("android_servers");   // the natives of these services (SystemServer.run): jni/servers_jni.c
        android.os.HandlerThread t = new android.os.HandlerThread("system_server");
        t.start();
        MAIN = t.getThreadHandler();
    }
    /** c, with ServiceConnection callbacks of a binding and broadcasts to a receiver without its own handler on
     *  SystemServer's main thread, as there: the broker's main thread does not run its looper (Broker.main sleeps) */
    static android.content.Context onMain(android.content.Context c) {
        return new android.content.ContextWrapper(c) {
            @Override public boolean bindServiceAsUser(android.content.Intent service, android.content.ServiceConnection conn, int flags, android.os.UserHandle user) {
                return getBaseContext().bindServiceAsUser(service, conn, flags, MAIN, user);
            }
            @Override public android.content.Intent registerReceiver(android.content.BroadcastReceiver r, android.content.IntentFilter f) {
                return registerReceiver(r, f, null, null, 0);
            }
            @Override public android.content.Intent registerReceiver(android.content.BroadcastReceiver r, android.content.IntentFilter f, int flags) {
                return registerReceiver(r, f, null, null, flags);
            }
            @Override public android.content.Intent registerReceiver(android.content.BroadcastReceiver r, android.content.IntentFilter f, String perm, android.os.Handler h) {
                return registerReceiver(r, f, perm, h, 0);
            }
            @Override public android.content.Intent registerReceiver(android.content.BroadcastReceiver r, android.content.IntentFilter f, String perm, android.os.Handler h, int flags) {
                return getBaseContext().registerReceiver(r, f, perm, h != null ? h : MAIN, flags);
            }
            @Override public android.content.Intent registerReceiverAsUser(android.content.BroadcastReceiver r, android.os.UserHandle u, android.content.IntentFilter f, String perm, android.os.Handler h) {
                return registerReceiverAsUser(r, u, f, perm, h, 0);
            }
            @Override public android.content.Intent registerReceiverAsUser(android.content.BroadcastReceiver r, android.os.UserHandle u, android.content.IntentFilter f, String perm, android.os.Handler h, int flags) {
                return getBaseContext().registerReceiverAsUser(r, u, f, perm, h != null ? h : MAIN, flags);
            }
        };
    }
    /** a service SystemServer makes itself (not a SystemService), on its main thread, with the natives and LocalServices of the others */
    static IBinder binder(java.util.function.Supplier<IBinder> make) {
        IBinder[] b = new IBinder[1];
        Throwable[] e = new Throwable[1];
        MAIN.runWithScissors(() -> { try { local(); b[0] = make.get(); } catch (Throwable x) { e[0] = x; } }, 0);
        if (e[0] != null) throw new RuntimeException(e[0]);
        return b[0];
    }
    static IBinder startHere(java.util.function.Supplier<SystemService> make, String name) {
        local();   // before the constructor: it takes them from LocalServices
        SystemService s = make.get();
        Map<String, IBinder> published = new HashMap<>();
        PUBLISHED.set(published);
        try { s.onStart(); } finally { PUBLISHED.remove(); }
        for (int p : PHASES) s.onBootPhase(p);
        SystemService.TargetUser user = new SystemService.TargetUser(new android.content.pm.UserInfo(0, null,
                android.content.pm.UserInfo.FLAG_PRIMARY | android.content.pm.UserInfo.FLAG_FULL));
        s.onUserStarting(user);
        s.onUserUnlocking(user);
        s.onUserUnlocked(user);
        IBinder b = published.remove(name);
        if (b == null) throw new IllegalStateException(s + " published " + published.keySet() + ", not " + name);
        published.forEach(Broker.SERVICES::putIfAbsent);   // its other binder services
        return b;
    }

    private static synchronized void local() {
        com.android.server.accounts.AhlAccounts.packageManagerInternal(Broker.PMI);
        if (LocalServices.getService(com.android.server.pm.UserManagerInternal.class) == null)
            LocalServices.addService(com.android.server.pm.UserManagerInternal.class, new com.android.server.pm.AhlUsers((android.os.IUserManager) Broker.SERVICES.get("user")));
        if (LocalServices.getService(android.app.ActivityManagerInternal.class) == null) LocalServices.addService(android.app.ActivityManagerInternal.class, new Ami());
        if (LocalServices.getService(android.app.usage.UsageStatsManagerInternal.class) == null)
            LocalServices.addService(android.app.usage.UsageStatsManagerInternal.class, new AppWidgets.UsageEvents());
        if (LocalServices.getService(com.android.server.uri.UriGrantsManagerInternal.class) == null)
            LocalServices.addService(com.android.server.uri.UriGrantsManagerInternal.class, new AppWidgets.Uris());
        if (LocalServices.getService(com.android.server.wm.ActivityTaskManagerInternal.class) == null)
            LocalServices.addService(com.android.server.wm.ActivityTaskManagerInternal.class, new com.android.server.wm.AhlPackageConfigs());
        // SystemService.isSafeMode asks the manager: no safe mode here (PackageManager.isSafeMode, ahl.Pm)
        if (LocalServices.getService(com.android.server.SystemServiceManager.class) == null)
            LocalServices.addService(com.android.server.SystemServiceManager.class, new com.android.server.SystemServiceManager(Broker.context));
        if (LocalServices.getService(android.os.PowerManagerInternal.class) == null) LocalServices.addService(android.os.PowerManagerInternal.class, new Services.PowerInternal());
        if (LocalServices.getService(com.android.server.statusbar.StatusBarManagerInternal.class) == null)
            LocalServices.addService(com.android.server.statusbar.StatusBarManagerInternal.class, new StatusBar.Internal());
        com.android.server.wm.AhlPackageConfigs.host = Am::packageConfigurationChanged;
        com.android.server.wm.AhlPackageConfigs.activities = t -> { Am.Start s = Am.TOKENS.get(t); return s == null || s.ai == null ? null : s.ai.getComponentName(); };
        if (LocalServices.getService(com.android.server.UiModeManagerInternal.class) == null)
            LocalServices.addService(com.android.server.UiModeManagerInternal.class, new UiModeInternal());
        if (com.android.server.LocalManagerRegistry.getManager(com.android.server.usage.StorageStatsManagerLocal.class) == null)
            com.android.server.LocalManagerRegistry.addManager(com.android.server.usage.StorageStatsManagerLocal.class, StorageStatsService.LOCAL);
        if (LocalServices.getService(com.android.server.wm.WindowManagerInternal.class) == null) {
            InputMethods.wm = new com.android.server.wm.AhlWindowManager(new com.android.server.wm.AhlWindowManager.Host() {
                public String windowName(IBinder token) { return Windows.title(token); }
                public boolean shown(IBinder token, int uid) { return Windows.shown(token, uid); }
            });
            LocalServices.addService(com.android.server.wm.WindowManagerInternal.class, InputMethods.wm);
        }
        if (LocalServices.getService(com.android.server.input.InputManagerInternal.class) == null)
            LocalServices.addService(com.android.server.input.InputManagerInternal.class, new com.android.server.input.AhlInputManager());
        InputMethods.ensure();   // last: it takes the others; first of the services that use its InputMethodManagerInternal (SystemServer)
    }

    /** UiModeManagerService's local service: the desktop's night mode and contrast, as the configuration has them (Am.config) */
    static final class UiModeInternal extends com.android.server.UiModeManagerInternal {
        @Override public boolean isNightMode(int displayId) {
            return (getDisplayUiMode(displayId) & android.content.res.Configuration.UI_MODE_NIGHT_MASK) == android.content.res.Configuration.UI_MODE_NIGHT_YES;
        }
        @Override public int getDisplayUiMode(int displayId) { return Am.config().uiMode; }
        /** a display's own mode is for virtual devices; the desktop's display follows the desktop */
        @Override public void setDisplayUiMode(int displayId, int uiMode) { }
        @Override public float getContrast(int userId) { return DesktopLook.contrast(); }
        @Override public void addContrastListener(ContrastListenerInternal l, java.util.concurrent.Executor e) { }
    }

    /** ActivityManagerInternal as far as the services here use it (one user; ahl.Am) */
    static final class Ami extends android.app.ActivityManagerInternal {
        /** ActiveServices.startForegroundServiceDelegateLocked (Telecom's VoipCallMonitor for a transactional call's app): the
         *  app is in the foreground anyway here (desktop apps count as foreground, ActiveServices), so the delegate is a
         *  name only; its connection is told it is connected, on the main thread as a bound service's would be. */
        private final Map<android.content.ServiceConnection, android.app.ForegroundServiceDelegationOptions> delegates = new java.util.concurrent.ConcurrentHashMap<>();
        @Override public boolean startForegroundServiceDelegate(android.app.ForegroundServiceDelegationOptions o, android.content.ServiceConnection c) {
            if (c != null) {
                delegates.put(c, o);
                android.os.Handler.getMain().post(() -> c.onServiceConnected(o.getComponentName(), new android.os.Binder()));
            }
            return true;
        }
        @Override public void stopForegroundServiceDelegate(android.app.ForegroundServiceDelegationOptions o) { delegates.values().remove(o); }
        @Override public void stopForegroundServiceDelegate(android.content.ServiceConnection c) {
            if (delegates.remove(c) != null) android.os.Handler.getMain().post(() -> c.onServiceDisconnected(null));
        }
        @Override public int handleIncomingUser(int pid, int uid, int userId, boolean allowAll, int allowMode, String name, String pkg) {
            return ((Am.Ams) Broker.SERVICES.get("activity")).handleIncomingUser(pid, uid, userId, allowAll, allowMode == 2 /* ALLOW_FULL_ONLY */, name, pkg);
        }
        /** ActivityTaskManagerService.getTaskForActivity, as the activity client controller answers it (Am.Acc) */
        @Override public int getTaskIdForActivity(IBinder token, boolean onlyRoot) {
            Am.Start s = Am.TOKENS.get(token);
            return s == null || s.task == null || (onlyRoot && !Tasks.isRoot(s)) ? -1 : s.task.id;
        }
        /** the one user, always in the foreground (CurrentUserServiceSupplier) */
        @Override public int getCurrentUserId() { return 0; }
        /** the broker serves apps as soon as it runs (SystemServer's systemReady is behind it) */
        @Override public boolean isSystemReady() { return true; }
        /** UserController.ensureNotSpecialUser */
        @Override public void ensureNotSpecialUser(int userId) {
            if (userId < 0) throw new IllegalArgumentException("Call does not support special user #" + userId);
        }
        /** a process of uid is there (Am: every running process is TOP, UidObservers) */
        @Override public boolean isAppForeground(int uid) {
            for (Am.Start s : Am.ATTACHED.values()) if (s.uid == uid) return true;
            return false;
        }
        /** ProcessList: a running process is TOP here (see isAppForeground), else the uid has none */
        @Override public int getUidProcessState(int uid) {
            return isAppForeground(uid) ? android.app.ActivityManager.PROCESS_STATE_TOP : android.app.ActivityManager.PROCESS_STATE_NONEXISTENT;
        }
        /** AMS only logs the foreground service API use (statsd) */
        @Override public void logFgsApiBegin(int apiType, int uid, int pid) { }
        @Override public void logFgsApiEnd(int apiType, int uid, int pid) { }
        /** ProcessList's process observers, as far as foreground services go (Am.setServiceForeground) */
        static final android.os.RemoteCallbackList<android.app.IProcessObserver> OBSERVERS = new android.os.RemoteCallbackList<>();
        @Override public void registerProcessObserver(android.app.IProcessObserver o) { OBSERVERS.register(o); }
        @Override public void unregisterProcessObserver(android.app.IProcessObserver o) { OBSERVERS.unregister(o); }
        /** ActiveServices.updateServiceForegroundLocked: the foreground service types of a process changed */
        static synchronized void foregroundServicesChanged(int pid, int uid, int types) {
            for (int i = OBSERVERS.beginBroadcast() - 1; i >= 0; i--)
                try { OBSERVERS.getBroadcastItem(i).onForegroundServicesChanged(pid, uid, types); } catch (android.os.RemoteException e) { }
            OBSERVERS.finishBroadcast();
        }
        @Override public boolean hasRunningForegroundService(int uid, int foregroundServiceType) {
            synchronized (ActiveServices.LOCK) {
                return ActiveServices.SERVICES.values().stream().anyMatch(r -> r.foreground && r.pkg.uid == uid && (r.fgsType & foregroundServiceType) != 0);
            }
        }
        /** AMS keeps a projecting app's process from being frozen; no freezer here */
        @Override public void notifyMediaProjectionEvent(int uid, android.os.IBinder projectionToken, int event) { }
    }
}
