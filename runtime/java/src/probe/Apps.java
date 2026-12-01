package probe;

import android.app.ActivityThread;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.os.Binder;
import android.os.IBinder;

import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;

/**
 * The application and its activities, run through the unchanged ActivityThread (handleLaunchActivity,
 * handleStartActivity, handleResumeActivity, handleDestroyActivity) as ClientTransactions from ActivityTaskManager
 * would. Stand-in for the activity part of the Vermittler (step 4): no PackageManager yet, so an activity is described
 * by its class name (label = simple class name; the activity sets its title itself). Every activity is its own task
 * (desktop: one window each), all stay resumed (multi-resume, as freeform tasks).
 */
final class Apps {
    static ActivityThread at;
    static ApplicationInfo app;
    static final Map<IBinder, Object> records = new HashMap<>();   // token -> ActivityThread.ActivityClientRecord
    static int ident;

    static boolean isActivity(IBinder token) {
        if (records.containsKey(token)) return true;
        ActivityThread t = ActivityThread.currentActivityThread();   // broker-started app: ActivityThread's own records
        return at == null && t != null && t.getActivity(token) != null;
    }

    /** As handleBindApplication: ApplicationInfo of the APK, its LoadedApk, the Application from makeApplicationInner. */
    static android.app.Application init(ActivityThread thread, String apk, String pkg) throws ReflectiveOperationException {
        at = thread;
        ApplicationInfo ai = new ApplicationInfo();
        ai.packageName = ai.processName = pkg;
        ai.uid = android.os.Process.myUid();
        ai.sourceDir = ai.publicSourceDir = apk;
        java.io.File d = new java.io.File(System.getenv("ANDROID_DATA"), "user/0/" + pkg); d.mkdirs();
        java.io.File de = new java.io.File(System.getenv("ANDROID_DATA"), "user_de/0/" + pkg); de.mkdirs();
        ai.dataDir = ai.credentialProtectedDataDir = d.getPath(); ai.deviceProtectedDataDir = de.getPath();
        ai.nativeLibraryDir = new java.io.File(d, "lib").getPath();
        ai.primaryCpuAbi = "x86_64";
        ai.targetSdkVersion = 36; ai.minSdkVersion = 26; ai.enabled = true;
        ai.flags = ApplicationInfo.FLAG_INSTALLED | ApplicationInfo.FLAG_HAS_CODE | ApplicationInfo.FLAG_HARDWARE_ACCELERATED;
        ai.theme = android.R.style.Theme_DeviceDefault_Light;
        app = ai;
        Object vmr = Class.forName("dalvik.system.VMRuntime").getMethod("getRuntime").invoke(null);
        vmr.getClass().getMethod("setTargetSdkVersion", int.class).invoke(vmr, ai.targetSdkVersion);
        android.app.Instrumentation in = new android.app.Instrumentation();
        Method bi = android.app.Instrumentation.class.getDeclaredMethod("basicInit", ActivityThread.class); bi.setAccessible(true);
        bi.invoke(in, thread);
        java.lang.reflect.Field fi = ActivityThread.class.getDeclaredField("mInstrumentation"); fi.setAccessible(true); fi.set(thread, in);
        Object la = thread.getPackageInfoNoCheck(ai);
        Method mk = la.getClass().getMethod("makeApplicationInner", boolean.class, android.app.Instrumentation.class);
        android.app.Application a = (android.app.Application) mk.invoke(la, false, in);
        A3.log("APP " + pkg + " from " + apk + ": " + a.getClass().getName() + ", class loader " + a.getClassLoader());
        return a;
    }

    static void start(Intent i) { WindowLayer.main.post(() -> launch(i)); }

    static ActivityInfo info(ComponentName cn) {
        ActivityInfo ai = new ActivityInfo();
        ai.name = cn.getClassName(); ai.packageName = cn.getPackageName(); ai.applicationInfo = app;
        ai.processName = app.processName; ai.exported = true; ai.enabled = true;
        ai.nonLocalizedLabel = cn.getClassName().substring(cn.getClassName().lastIndexOf('.') + 1);
        ai.theme = app.theme;
        ai.flags = ActivityInfo.FLAG_HARDWARE_ACCELERATED;
        ai.resizeMode = ActivityInfo.RESIZE_MODE_RESIZEABLE;
        ai.screenOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED;
        // a desktop window changes size and density at any time; without a broker that relaunches, the activity
        // handles these itself (onConfigurationChanged), as an app declaring them in android:configChanges
        ai.configChanges = ActivityInfo.CONFIG_SCREEN_SIZE | ActivityInfo.CONFIG_SMALLEST_SCREEN_SIZE | ActivityInfo.CONFIG_SCREEN_LAYOUT
                | ActivityInfo.CONFIG_ORIENTATION | ActivityInfo.CONFIG_DENSITY | ActivityInfo.CONFIG_WINDOW_CONFIGURATION;
        return ai;
    }

    static void launch(Intent intent) {
        try {
            ComponentName cn = intent.getComponent();
            ActivityInfo ai = info(cn);
            IBinder token = new Binder();
            Class<?> acr = Class.forName("android.app.ActivityThread$ActivityClientRecord");
            Class<?> sti = Class.forName("android.app.ActivityOptions$SceneTransitionInfo");
            java.lang.reflect.Constructor<?> k = acr.getConstructor(IBinder.class, Intent.class, int.class, ActivityInfo.class,
                    android.content.res.Configuration.class, String.class, com.android.internal.app.IVoiceInteractor.class,
                    android.os.Bundle.class, android.os.PersistableBundle.class, java.util.List.class, java.util.List.class, sti,
                    boolean.class, android.app.ProfilerInfo.class, android.app.ClientTransactionHandler.class, IBinder.class,
                    IBinder.class, boolean.class, IBinder.class, IBinder.class, android.window.ActivityWindowInfo.class);
            WindowLayer.Task t = new WindowLayer.Task(0, null);   // the size a new window gets (the toplevel's configure can change it)
            android.content.res.Configuration override = WindowLayer.taskConfig(t);
            Object r = k.newInstance(token, intent, ++ident, ai, override, app.packageName, null, null, null, null, null, null,
                    true, null, at, new Binder(), new Binder(), false, null, new Binder(), new android.window.ActivityWindowInfo());
            records.put(token, r);
            Object pa = new android.app.servertransaction.PendingTransactionActions();
            long t0 = System.nanoTime();
            ActivityThread.class.getMethod("handleLaunchActivity", acr, pa.getClass(), int.class, Intent.class).invoke(at, r, pa, 0, null);
            ActivityThread.class.getMethod("handleStartActivity", acr, pa.getClass(), sti).invoke(at, r, pa, null);
            ActivityThread.class.getMethod("handleResumeActivity", acr, boolean.class, boolean.class, boolean.class, String.class)
                    .invoke(at, r, true, true, false, "wegc-launch");
            A3.log(String.format("APP launched %s in %.1f ms", cn.getClassName(), (System.nanoTime() - t0) / 1e6));
        } catch (ReflectiveOperationException e) {
            Throwable c = e instanceof java.lang.reflect.InvocationTargetException ? e.getCause() : e;
            A3.log("APP launch failed: " + c); c.printStackTrace();
        }
    }

    /** Activity.finish / desktop close -> the destroy transaction (pause, stop, destroy; the window is removed). */
    static void finish(IBinder token) {
        if (at == null) {   // broker-started app: Activity.finish -> IActivityClientController.finishActivity (broker)
            WindowLayer.main.post(() -> {
                android.app.Activity a = ActivityThread.currentActivityThread().getActivity(token);
                if (a != null) { A3.log("APP close -> finish " + a.getComponentName()); a.finish(); }
            });
            return;
        }
        WindowLayer.main.post(() -> {
            Object r = records.remove(token);
            if (r == null) return;
            try {
                Class<?> acr = r.getClass();
                ActivityThread.class.getMethod("handleDestroyActivity", acr, boolean.class, boolean.class, String.class)
                        .invoke(at, r, true, false, "wegc-finish");
                A3.log("APP destroyed " + token);
            } catch (ReflectiveOperationException e) {
                Throwable c = e instanceof java.lang.reflect.InvocationTargetException ? e.getCause() : e;
                A3.log("APP finish failed: " + c); c.printStackTrace();
            }
        });
    }

    /** Hooks of the service stand-ins: ActivityTaskManager.startActivity and the ActivityClientController. */
    static Object answer(String svc, Method m, Object[] a) {
        String n = m.getName();
        if (svc.equals("activity_task") && n.equals("startActivity")) {
            for (Object o : a) if (o instanceof Intent) { A3.log("APP startActivity " + o); start((Intent) o); break; }
            return 0;   // ActivityManager.START_SUCCESS
        }
        if (svc.equals("activity_client")) {
            switch (n) {
                case "willActivityBeVisible": return true;
                case "finishActivity": finish((IBinder) a[0]); return true;
                case "getTaskForActivity": {
                    WindowLayer.Task t = WindowLayer.taskByToken.get((IBinder) a[0]);
                    return t == null ? -1 : t.id;
                }
            }
        }
        if (svc.equals("package") && app != null) {   // the one installed app, as PackageManagerService reports it
            switch (n) {
                case "getPackageInfo":
                    if (!app.packageName.equals(a[0])) break;
                    android.content.pm.PackageInfo pi = new android.content.pm.PackageInfo();
                    pi.packageName = app.packageName; pi.applicationInfo = app; pi.versionName = "1"; pi.setLongVersionCode(1);
                    return pi;
                case "getApplicationInfo": if (app.packageName.equals(a[0])) return app; break;
                case "getActivityInfo":
                    if (a[0] instanceof ComponentName && app.packageName.equals(((ComponentName) a[0]).getPackageName())) return info((ComponentName) a[0]);
                    break;
            }
        }
        return A3.NONE;
    }
}
