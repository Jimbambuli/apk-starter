package ahl;

import android.os.IBinder;
import com.android.server.LocalServices;
import com.android.server.SystemService;
import java.util.HashMap;
import java.util.List;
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

    // ---- The device-ART broker's boot: AOSP's services in SystemServer's order (data/system-services.txt) ----

    static android.content.Context ctx;
    private static com.android.server.SystemServiceManager ssm;
    private static com.android.server.utils.TimingsTraceAndSlog trace;
    private static com.android.server.compat.PlatformCompat compat;
    private static com.android.server.pm.Installer installer;
    private static com.android.server.wm.ActivityTaskManagerService atm;
    static com.android.server.am.ActivityManagerService ams;
    private static com.android.server.display.DisplayManagerService display;
    private static com.android.server.pm.PackageManagerService pms;
    private static com.android.server.input.InputManagerService input;
    private static com.android.server.wm.WindowManagerService wm;
    private static com.android.server.net.NetworkManagementService networkManagement;
    private static com.android.server.net.NetworkPolicyManagerService networkPolicy;
    private static com.android.server.webkit.WebViewUpdateService webView;

    interface Step { void run() throws Throwable; }

    /** The steps of list (data/system-services.txt) in its order, on this thread (SystemServer's main thread): each as
     *  SystemServer does it at the line the list names; the stand-ins first. A failing step is logged with its stack and
     *  the next ones go on (AOSP's SystemServer would end). The native services start before the steps, as init starts
     *  them before system_server (their binders arrive while the steps run; a step that needs one waits for it). */
    static void boot(String list) throws Throwable {
        List<String> want = new java.util.ArrayList<>();
        for (String line : java.nio.file.Files.readAllLines(java.nio.file.Paths.get(list))) {
            String[] w = line.trim().split("\\s+");
            if (w[0].equals("step")) want.add(w[1]);
            else if (w[0].equals("standin")) Broker.SERVICES.put(w[1], StandIns.of(w[1], w[2], StandIns.zero(w[3])));
            else if (w[0].equals("native")) Hals.startNative(w[1]);
        }
        // as ZygoteInit.prefetchStandaloneSystemServerJars before SystemServer.main: the class loaders of the standalone system
        // server jars (STANDALONE_SYSTEMSERVER_JARS), SystemServerClassLoaderFactory makes none later (startServiceFromJar:
        // statsd); their parent is the loader of this process' system server classes (ZygoteInit's: SYSTEMSERVERCLASSPATH)
        java.lang.reflect.Method loader = Class.forName("com.android.internal.os.SystemServerClassLoaderFactory")
                .getDeclaredMethod("createClassLoader", String.class, ClassLoader.class);
        loader.setAccessible(true);
        String standalone = System.getenv("STANDALONE_SYSTEMSERVER_JARS");
        if (standalone != null) for (String jar : standalone.split(":")) if (!jar.isEmpty()) loader.invoke(null, jar, SystemService.class.getClassLoader());
        Map<String, Step> steps = steps();
        long t0 = System.nanoTime();
        // a step that takes longer than 8 s: where every thread is, once (what it waits for)
        java.util.concurrent.ScheduledExecutorService slow = java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "system-services-watch"); t.setDaemon(true); return t;
        });
        for (String n : want) {
            Step s = steps.get(n);
            if (s == null) throw new IllegalArgumentException(list + ": no step " + n);
            long s0 = System.nanoTime();
            java.util.concurrent.ScheduledFuture<?> w = slow.schedule(() -> {
                StringBuilder b = new StringBuilder("system services: step " + n + " runs 8 s, threads:");
                Thread.getAllStackTraces().forEach((t, st) -> {
                    b.append("\n\"").append(t.getName()).append("\" ").append(t.getState());
                    for (StackTraceElement e : st) b.append("\n  at ").append(e);
                });
                D.log(b.toString());
            }, 8, java.util.concurrent.TimeUnit.SECONDS);
            try {
                s.run();
                D.log("system services: step " + n + " ok " + (System.nanoTime() - s0) / 1000000 + " ms");
            } catch (Throwable e) {
                D.log("system services: step " + n + " FAILED " + (System.nanoTime() - s0) / 1000000 + " ms: " + android.util.Log.getStackTraceString(e));
            }
            w.cancel(false);
        }
        slow.shutdown();
        D.log("system services: " + want.size() + " steps after " + (System.nanoTime() - t0) / 1000000 + " ms");
    }

    private static Map<String, Step> steps() {
        Map<String, Step> steps = new HashMap<>();
        steps.put("ctx", SystemServices::context);
        steps.put("zygote", SystemZygote::serveZygote);
        steps.put("lmkd", SystemZygote::serveLmkd);
        steps.put("art", () -> {
            Class<?> m = Class.forName("android.os.ArtModuleServiceManager");
            call("com.android.server.art.ArtModuleServiceInitializer", "setArtModuleServiceManager", new Class<?>[] {m}, m.getConstructor().newInstance());
        });
        steps.put("compat", () -> {
            compat = new com.android.server.compat.PlatformCompat(ctx);
            android.os.ServiceManager.addService(android.content.Context.PLATFORM_COMPAT_SERVICE, compat);
            android.os.ServiceManager.addService(android.content.Context.PLATFORM_COMPAT_NATIVE_SERVICE, new com.android.server.compat.PlatformCompatNative(compat));
            call("android.app.AppCompatCallbacks", "install", new Class<?>[] {long[].class, long[].class, boolean.class}, new long[0], new long[0], false);
        });
        steps.put("installer", () -> installer = ssm.startService(com.android.server.pm.Installer.class));
        steps.put("deviceidentifiers", () -> ssm.startService(com.android.server.os.DeviceIdentifiersPolicyService.class));
        steps.put("urigrants", () -> ssm.startService(com.android.server.uri.UriGrantsManagerService.Lifecycle.class));
        steps.put("access", () -> {
            LocalServices.addService(com.android.server.pm.permission.PermissionMigrationHelper.class, new com.android.server.pm.permission.PermissionMigrationHelperImpl());
            LocalServices.addService(com.android.server.appop.AppOpMigrationHelper.class, new com.android.server.appop.AppOpMigrationHelperImpl());
            ssm.startService(com.android.server.permission.access.AccessCheckingService.class);
        });
        steps.put("atms", () -> atm = ssm.startService(com.android.server.wm.ActivityTaskManagerService.Lifecycle.class).getService());
        steps.put("ams", () -> {
            ams = com.android.server.am.ActivityManagerService.Lifecycle.startService(ssm, atm);
            ams.setSystemServiceManager(ssm);
            ams.setInstaller(installer);
        });
        steps.put("power", () -> {
            ssm.startService(com.android.server.power.PowerManagerService.class);
            ssm.startService(com.android.server.power.thermal.ThermalManagerService.class);
            ams.initPowerManagement();
        });
        steps.put("lights", () -> ssm.startService(com.android.server.lights.LightsService.class));
        steps.put("display", () -> display = ssm.startService(com.android.server.display.DisplayManagerService.class));
        steps.put("phase_display", () -> ssm.startBootPhase(trace, SystemService.PHASE_WAIT_FOR_DEFAULT_DISPLAY));
        steps.put("pms", () -> {
            com.android.server.pm.verify.domain.DomainVerificationService dv = new com.android.server.pm.verify.domain.DomainVerificationService(
                    ctx, com.android.server.SystemConfig.getInstance(), compat);
            ssm.startService(dv);
            pms = com.android.server.pm.PackageManagerService.main(ctx, installer, dv, false);
            Class<?> du = Class.forName("com.android.server.art.DexUseManagerLocal");   // service-art.jar: not on the compile path
            call(com.android.server.LocalManagerRegistry.class.getName(), "addManager", new Class<?>[] {Class.class, Object.class},
                    du, call(du.getName(), "createInstance", new Class<?>[] {android.content.Context.class}, ctx));
        });
        steps.put("users", () -> ssm.startService(com.android.server.pm.UserManagerService.LifeCycle.class));
        steps.put("setsys", () -> {
            call("com.android.internal.policy.AttributeCache", "init", new Class<?>[] {android.content.Context.class}, ctx);
            ams.setSystemProcess();
        });
        steps.put("sensorprivacy", () -> ssm.startService(new com.android.server.sensorprivacy.SensorPrivacyService(ctx)));
        steps.put("sensor", () -> ssm.startService("com.android.server.sensors.SensorService"));
        steps.put("sysconfig", () -> ssm.startService("com.android.server.SystemConfigService"));
        steps.put("battery", () -> ssm.startService(com.android.server.BatteryService.class));
        steps.put("usage", () -> {
            ssm.startService(com.android.server.usage.UsageStatsService.class);
            ams.setUsageStatsManager(LocalServices.getService(android.app.usage.UsageStatsManagerInternal.class));
        });
        steps.put("webview", () -> {
            if (ctx.getPackageManager().hasSystemFeature(android.content.pm.PackageManager.FEATURE_WEBVIEW))
                webView = ssm.startService(com.android.server.webkit.WebViewUpdateService.class);
        });
        steps.put("tombstones", () -> ssm.startService(com.android.server.os.NativeTombstoneManagerService.class));
        steps.put("telephonyregistry", () -> android.os.ServiceManager.addService("telephony.registry",
                new com.android.server.TelephonyRegistry(ctx, new com.android.server.TelephonyRegistry.ConfigurationProvider())));
        steps.put("accounts", () -> ssm.startService("com.android.server.accounts.AccountManagerService$Lifecycle"));
        steps.put("content", () -> ssm.startService("com.android.server.content.ContentService$Lifecycle"));
        steps.put("providers", () -> ams.getContentProviderHelper().installSystemProviders());
        steps.put("dropbox", () -> ssm.startService(com.android.server.DropBoxManagerService.class));
        steps.put("role", () -> {
            com.android.server.LocalManagerRegistry.addManager(com.android.server.role.RoleServicePlatformHelper.class,
                    new com.android.server.policy.role.RoleServicePlatformHelperImpl(ctx));
            ssm.startService("com.android.role.RoleService");
            ssm.startService("com.android.server.supervision.SupervisionService$Lifecycle");
        });
        steps.put("alarm", () -> ssm.startService("com.android.server.alarm.AlarmManagerService"));
        steps.put("input", () -> input = ssm.startService(com.android.server.input.InputManagerService.Lifecycle.class).getService());
        steps.put("devicestate", () -> ssm.startService(com.android.server.devicestate.DeviceStateManagerService.class));
        steps.put("wms", () -> {
            ssm.startBootPhase(trace, SystemService.PHASE_WAIT_FOR_SENSOR_SERVICE);
            wm = com.android.server.wm.WindowManagerService.main(ctx, input, true, new com.android.server.policy.PhoneWindowManager(), atm);
            android.os.ServiceManager.addService(android.content.Context.WINDOW_SERVICE, wm);
            ams.setWindowManager(wm);
            wm.onInitReady();
            input.setWindowManagerCallbacks(wm.getInputManagerCallback());
            input.start();
            display.windowManagerAndInputReady();
            DesktopTasks.serve(atm, ctx);   // AHL: the desktop's close and focus of a task's window (the Wayland bridge)
        });
        steps.put("pinner", () -> ssm.startService(com.android.server.pinner.PinnerService.class));
        steps.put("inputmethod", () -> ssm.startService("com.android.server.inputmethod.InputMethodManagerService$Lifecycle"));
        steps.put("displayready", () -> wm.displayReady());
        steps.put("storage", () -> ssm.startService("com.android.server.StorageManagerService$Lifecycle"));
        steps.put("storagestats", () -> ssm.startService("com.android.server.usage.StorageStatsService$Lifecycle"));
        steps.put("uimode", () -> ssm.startService("com.android.server.UiModeManagerService"));
        steps.put("hibernation", () -> ssm.startService(com.android.server.apphibernation.AppHibernationService.class));
        steps.put("artmanager", () -> call("com.android.server.pm.DexOptHelper", "initializeArtManagerLocal",
                new Class<?>[] {android.content.Context.class, com.android.server.pm.PackageManagerService.class}, ctx, pms));
        steps.put("locksettings", () -> ssm.startService("com.android.server.locksettings.LockSettingsService$Lifecycle"));
        steps.put("devicepolicy", () -> ssm.startService("com.android.server.devicepolicy.DevicePolicyManagerService$Lifecycle"));
        steps.put("deviceidle", () -> ssm.startService("com.android.server.DeviceIdleController"));
        steps.put("netmanagement", () -> {
            networkManagement = com.android.server.net.NetworkManagementService.create(ctx);
            android.os.ServiceManager.addService(android.content.Context.NETWORKMANAGEMENT_SERVICE, networkManagement);
        });
        steps.put("fonts", () -> ssm.startService(new com.android.server.graphics.fonts.FontManagerService.Lifecycle(ctx, false)));
        steps.put("netpolicy", () -> {
            // NetworkStatsServiceInitializer.onStart initializes TrafficStats for system_server (its service: a stand-in here)
            call("android.net.TrafficStats", "init", new Class<?>[] {android.content.Context.class}, ctx);
            networkPolicy = new com.android.server.net.NetworkPolicyManagerService(ctx, ams, networkManagement);
            android.os.ServiceManager.addService(android.content.Context.NETWORK_POLICY_SERVICE, networkPolicy);
        });
        steps.put("connectivity", () -> {
            // ConnectivityService's BPF maps in memory, set in the class loader of its jar before startServiceFromJar
            // constructs it (the loader of the standalone jar, made in boot as ZygoteInit prefetches it)
            String jar = "/apex/com.android.tethering/javalib/service-connectivity.jar";
            java.lang.reflect.Method loader = Class.forName("com.android.internal.os.SystemServerClassLoaderFactory")
                    .getDeclaredMethod("getOrCreateClassLoader", String.class, ClassLoader.class, boolean.class);
            loader.setAccessible(true);
            BpfMapsInMemory.install((ClassLoader) loader.invoke(null, jar, SystemService.class.getClassLoader(), false));
            ssm.startServiceFromJar("com.android.server.ConnectivityServiceInitializer", jar);
            networkPolicy.bindConnectivityManager();
        });
        steps.put("network", () -> {
            android.os.ServiceManager.addService("network_stack", new NetworkStack());
            new NetworkAgents(ctx);
        });
        steps.put("notification", () -> ssm.startService(com.android.server.notification.NotificationManagerService.class));
        steps.put("audio", () -> {
            ssm.startService("com.android.server.audio.AudioService$Lifecycle");
            AppAudio.start(ctx, ams);   // AHL: each app's sound on a bus of the audio HAL of its own (AppAudio)
        });
        steps.put("jobscheduler", () -> ssm.startService("com.android.server.job.JobSchedulerService"));
        steps.put("mediasession", () -> ssm.startService(com.android.server.media.MediaSessionService.class));
        steps.put("colordisplay", () -> ssm.startService(com.android.server.display.color.ColorDisplayService.class));
        steps.put("grammatical", () -> ssm.startService("com.android.server.grammaticalinflection.GrammaticalInflectionService"));
        steps.put("stats", () -> ssm.startServiceFromJar("com.android.server.stats.StatsCompanion$Lifecycle",
                "/apex/com.android.os.statsd/javalib/service-statsd.jar"));
        steps.put("mediacommunication", () -> ssm.startService("com.android.server.media.MediaCommunicationService"));
        steps.put("ready", () -> {
            com.android.internal.widget.ILockSettings ls = com.android.internal.widget.ILockSettings.Stub.asInterface(android.os.ServiceManager.getService("lock_settings"));
            if (ls != null) ls.systemReady();
            ssm.startBootPhase(trace, SystemService.PHASE_LOCK_SETTINGS_READY);
            ssm.startBootPhase(trace, SystemService.PHASE_SYSTEM_SERVICES_READY);
            wm.systemReady();
            ssm.startService(com.android.server.policy.PermissionPolicyService.class);
            pms.systemReady();
            display.systemReady(false);
            ssm.startBootPhase(trace, SystemService.PHASE_DEVICE_SPECIFIC_SERVICES_READY);
            ams.systemReady(() -> {
                ssm.startBootPhase(trace, SystemService.PHASE_ACTIVITY_MANAGER_READY);
                // :3360-3372, the WebView provider's preparation (relro files) on the init thread pool, done before :3471
                java.util.concurrent.Future<?> webViewPrep = webView == null ? null
                        : com.android.server.SystemServerInitThreadPool.submit(webView::prepareWebViewInSystemServer, "WebViewFactoryPreparation");
                try {
                    java.util.concurrent.CountDownLatch np = networkPolicy.networkScoreAndNetworkManagementServiceReady();
                    networkManagement.systemReady();
                    networkPolicy.systemReady(np);
                } catch (Throwable e) { D.log("system services: network services ready: " + android.util.Log.getStackTraceString(e)); }
                if (webViewPrep != null) com.android.internal.util.ConcurrentUtils.waitForFutureNoInterrupt(webViewPrep, "WebViewFactoryPreparation");
                ssm.startBootPhase(trace, SystemService.PHASE_THIRD_PARTY_APPS_CAN_START);
            }, trace);
            // the synthetic password of unsecured users (first boot: user 0), before the user can be unlocked
            Class<?> lsc = Class.forName("com.android.server.locksettings.LockSettingsInternal");
            Object lsi = LocalServices.getService(lsc);
            if (lsi != null) lsc.getMethod("onThirdPartyAppsStarted").invoke(lsi);
        });
        // There is no home activity whose first idle ends the boot (ActivityTaskSupervisor.checkFinishBootingLocked ->
        // AMS.postFinishBooting): AMS' entry of that path, once its boot animation counts as done. finishBooting gives phase
        // 1000 and unlocks user 0 (no credential, vold reports its storage unlocked: StandIns.Vold)
        steps.put("boot", () -> {
            ams.bootAnimationComplete();
            java.lang.reflect.Method m = com.android.server.am.ActivityManagerService.class.getDeclaredMethod("ensureBootCompleted");
            m.setAccessible(true);
            m.invoke(ams);
        });
        return steps;
    }

    /** SystemServer.run's setup (SystemServer.java:968-1031) as far as the services need it */
    private static void context() throws Throwable {
        android.app.ActivityThread at = android.app.ActivityThread.systemMain();
        ctx = at.getSystemContext();
        ctx.setTheme(com.android.internal.R.style.Theme_DeviceDefault_System);
        android.app.ActivityThread.initializeMainlineModules();
        ssm = new com.android.server.SystemServiceManager(ctx);
        LocalServices.addService(com.android.server.SystemServiceManager.class, ssm);
        call("com.android.server.SystemServerInitThreadPool", "start", new Class<?>[0]);
        Class<?> shm = Class.forName("com.android.internal.os.ApplicationSharedMemory");
        call(shm.getName(), "setInstance", new Class<?>[] {shm}, call(shm.getName(), "create", new Class<?>[0]));
        trace = new com.android.server.utils.TimingsTraceAndSlog("SystemServerTiming");
        // :986-991 load the system fonts here only without the optimized loading in FontManagerService (step fonts), which
        // loads them itself, once only. That flag (com.android.text.flags.use_optimized_boottime_font_loading) is fixed read
        // only and on in this build, inlined in services.jar: FontManagerService logs "Using optimized boot-time font loading"
        // :846, the Perfetto producer (else a later DataSource.register aborts: "Tracing not initialized")
        Class<?> ia = Class.forName("android.tracing.perfetto.InitArguments");
        call("android.tracing.perfetto.Producer", "init", new Class<?>[] {ia},
                ia.getConstructor(int.class, int.class).newInstance(ia.getField("PERFETTO_BACKEND_SYSTEM").getInt(null), 4 * 1024));
        android.os.SystemProperties.set("sys.system_server.start_count", "1");   // :851
    }

    /** a static method the broker's compile SDK does not have or hides */
    static Object call(String cls, String name, Class<?>[] types, Object... args) throws Throwable {
        java.lang.reflect.Method m = Class.forName(cls).getDeclaredMethod(name, types);
        m.setAccessible(true);
        try { return m.invoke(null, args); } catch (java.lang.reflect.InvocationTargetException e) { throw e.getCause(); }
    }
}
