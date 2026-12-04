package com.android.server.location;

import android.app.AlarmManager.OnAlarmListener;
import android.content.Context;
import android.location.Location;
import android.location.LocationManager;
import android.location.LocationRequest;
import android.location.LocationResult;
import android.location.provider.ProviderProperties;
import android.location.provider.ProviderRequest;
import android.location.util.identity.CallerIdentity;
import android.os.Bundle;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.WorkSource;
import com.android.server.DeviceIdleInternal;
import com.android.server.FgThread;
import com.android.server.LocalServices;
import com.android.server.location.injector.*;
import com.android.server.location.provider.AbstractLocationProvider;
import com.android.server.location.provider.LocationProviderManager;
import com.android.server.location.provider.proxy.ProxyLocationProvider;
import com.android.server.servicewatcher.CurrentUserServiceSupplier;
import com.android.server.servicewatcher.ServiceWatcher;
import com.android.server.location.settings.LocationSettings;
import java.io.FileDescriptor;
import java.io.PrintWriter;
import java.util.Collections;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * AOSP's LocationManagerService (services.jar: permissions, coarse locations, intervals, last location, the location
 * setting ...) with the desktop's position as its source: what the SystemInjector asks system_server's services for comes
 * from the broker's, and the network and the fused provider are an app's (microG, appProvider) or else the desktop's
 * (probe.DesktopLocation). There is no GNSS
 * hardware, so there is no "gps" provider (onSystemThirdPartyAppsCanStart without GnssNative). In this package for the
 * service's package-private constructor and provider list.
 */
public final class WegcLocation {
    /** The broker's side: what the helpers of the injector ask. */
    public interface Host {
        boolean hasPermission(String permission, int pid, int uid);
        boolean opAllowed(int op, int uid, String pkg);
        /** r.run(uid) after a change of a uid's permissions or app ops */
        void onPermissionsChanged(java.util.function.IntConsumer r);
        String packageOf(int uid);
        /** the desktop's session: quality LocationRequest.QUALITY_* or -1 (no request) */
        void setRequest(int quality);
        boolean available();
        void log(String s);
    }

    static Host host;
    static final Map<String, DesktopProvider> providers = new ConcurrentHashMap<>();
    static final java.util.List<AbstractLocationProvider> apps = new java.util.concurrent.CopyOnWriteArrayList<>();

    /** The service's binder. */
    public static IBinder start(Context c, Host h) {
        host = h;
        Class<?> pm = com.android.server.pm.permission.LegacyPermissionManagerInternal.class;   // default grants: none here
        LocalServices.addService((Class) pm, java.lang.reflect.Proxy.newProxyInstance(pm.getClassLoader(), new Class<?>[] {pm}, (o, m, a) -> null));
        BrokerInjector injector = new BrokerInjector(c);
        LocationManagerService s = new LocationManagerService(c, injector);
        injector.settings.onSystemReady();
        String[][] kinds = {{LocationManager.NETWORK_PROVIDER, android.location.provider.LocationProviderBase.ACTION_NETWORK_PROVIDER},
                {LocationManager.FUSED_PROVIDER, android.location.provider.LocationProviderBase.ACTION_FUSED_PROVIDER}};
        for (String[] kind : kinds) {
            String name = kind[0];
            AbstractLocationProvider p = appProvider(c, name, kind[1]);
            if (p != null) apps.add(p);
            if (p == null && h.available()) providers.put(name, (DesktopProvider) (p = new DesktopProvider(c, name)));
            if (p == null) continue;
            h.log("broker: location: " + name + " provider " + (p instanceof DesktopProvider ? "of the desktop" : "of an app"));
            s.addLocationProviderManager(new LocationProviderManager(c, injector, name, (com.android.server.location.provider.PassiveLocationProviderManager)
                    s.getLocationProviderManager(LocationManager.PASSIVE_PROVIDER)), p);
        }
        return s;
    }

    /**
     * A device binds the apps' providers at boot, before any app asks; here the service starts on first use, so the caller
     * that started it waits until they are initialized (at most 10 s for the app's process), not to find them disabled.
     * After the service is published: the provider's app asks for it while it starts.
     */
    public static void awaitAppProviders() {
        for (AbstractLocationProvider p : apps)
            for (int i = 0; i < 100 && p.getState().identity == null; i++) android.os.SystemClock.sleep(100);
    }

    /**
     * As onSystemThirdPartyAppsCanStart: the provider service of an app (com.android.location.service.v3.NetworkLocationProvider,
     * ...FusedLocationProvider) bound by AOSP's ProxyLocationProvider, the highest serviceVersion first; null if there is
     * none, and the desktop's position is the source. AOSP takes system apps only (MATCH_SYSTEM_ONLY; on LineageOS for
     * microG, microG Services as a privileged app); no app here is one, so the service's package must hold
     * INSTALL_LOCATION_PROVIDER instead, which Pm gives microG with microG's own certificate and nothing else.
     */
    static AbstractLocationProvider appProvider(Context c, String name, String action) {
        CurrentUserServiceSupplier supplier = CurrentUserServiceSupplier.createUnsafeForTestsOnly(c, action, null, null,
                android.Manifest.permission.INSTALL_LOCATION_PROVIDER);
        if (supplier.getServiceInfo() == null) return null;
        try {   // its constructor takes the config's choice of package; the watcher is the one above
            java.lang.reflect.Constructor<ProxyLocationProvider> k = ProxyLocationProvider.class.getDeclaredConstructor(Context.class,
                    String.class, String.class, int.class, int.class);
            k.setAccessible(true);
            ProxyLocationProvider p = k.newInstance(c, name, action, com.android.internal.R.bool.config_enableNetworkLocationOverlay,
                    com.android.internal.R.string.config_networkLocationProviderPackageName);
            java.lang.reflect.Field w = ProxyLocationProvider.class.getDeclaredField("mServiceWatcher");
            w.setAccessible(true);
            w.set(p, ServiceWatcher.create(c, name, supplier, p));
            return p;
        } catch (ReflectiveOperationException e) { throw new RuntimeException(e); }
    }

    /** A position of the desktop: every provider with an active request reports it (the fused one builds on the network one's). */
    public static void report(Location l) {
        for (DesktopProvider p : providers.values()) p.report(l);
    }
    /** The desktop refuses (portal dialog, GeoClue's agent) or allows: the providers are off or on. */
    public static void setAllowed(boolean allowed) {
        for (DesktopProvider p : providers.values()) p.allow(allowed);
    }

    static final class DesktopProvider extends AbstractLocationProvider {
        final String name;
        ProviderRequest request = ProviderRequest.EMPTY_REQUEST;
        DesktopProvider(Context c, String name) {
            // a network location provider's properties (needs a network, may have altitude, speed and bearing)
            super(FgThread.getExecutor(), CallerIdentity.fromContext(c), new ProviderProperties.Builder().setHasNetworkRequirement(true)
                    .setHasAltitudeSupport(true).setHasSpeedSupport(true).setHasBearingSupport(true).setPowerUsage(ProviderProperties.POWER_USAGE_LOW)
                    .setAccuracy(name.equals(LocationManager.FUSED_PROVIDER) ? ProviderProperties.ACCURACY_FINE : ProviderProperties.ACCURACY_COARSE).build(),
                    Collections.emptySet());
            this.name = name;
        }
        @Override protected void onStart() { setAllowed(true); }
        void allow(boolean a) { FgThread.getExecutor().execute(() -> setAllowed(a)); }
        void report(Location l) {
            FgThread.getExecutor().execute(() -> {
                if (!request.isActive()) return;
                Location x = new Location(l);
                x.setProvider(name);
                reportLocation(LocationResult.wrap(x));
            });
        }
        @Override protected void onSetRequest(ProviderRequest r) {
            request = r;
            int q = -1;
            for (DesktopProvider p : providers.values())   // the best quality asked for (lower value: more accurate)
                if (p.request.isActive()) q = q < 0 ? p.request.getQuality() : Math.min(q, p.request.getQuality());
            host.setRequest(q);
        }
        @Override protected void onFlush(Runnable cb) { cb.run(); }
        @Override protected void onExtraCommand(int uid, int pid, String command, Bundle extras) {}
        @Override protected void dump(FileDescriptor fd, PrintWriter pw, String[] args) {}
    }

    /** LocationManagerService.SystemInjector: one user, always in the foreground, never idle, no emergency calls. */
    static final class BrokerInjector implements Injector {
        final SystemSettingsHelper settings;
        final LocationSettings locationSettings;
        final AppOps ops = new AppOps();
        final Permissions permissions = new Permissions(ops);
        final LocationUsageLogger usage = new LocationUsageLogger();
        BrokerInjector(Context c) {
            settings = new SystemSettingsHelper(c);
            locationSettings = new LocationSettings(c);
            host.onPermissionsChanged(uid -> { permissions.changed(uid); String p = host.packageOf(uid); if (p != null) ops.changed(p); });
        }
        static final class AppOps extends AppOpsHelper {
            void changed(String pkg) { notifyAppOpChanged(pkg); }
            public boolean startOpNoThrow(int op, CallerIdentity c) { return host.opAllowed(op, c.getUid(), c.getPackageName()); }
            public void finishOp(int op, CallerIdentity c) {}
            public boolean checkOpNoThrow(int op, CallerIdentity c) { return startOpNoThrow(op, c); }
            public boolean noteOp(int op, CallerIdentity c) { return startOpNoThrow(op, c); }
            public boolean noteOpNoThrow(int op, CallerIdentity c) { return startOpNoThrow(op, c); }
        }
        static final class Permissions extends LocationPermissionsHelper {
            Permissions(AppOpsHelper o) { super(o); }
            void changed(int uid) { notifyLocationPermissionsChanged(uid); }
            @Override protected boolean hasPermission(String p, CallerIdentity c) { return host.hasPermission(p, c.getPid(), c.getUid()); }
        }
        final UserInfoHelper users = new UserInfoHelper() {
            public int[] getRunningUserIds() { return new int[] {0}; }
            public boolean isCurrentUserId(int u) { return u == 0; }
            public int getCurrentUserId() { return 0; }
            public boolean isVisibleUserId(int u) { return u == 0; }
            protected int[] getProfileIds(int u) { return new int[] {0}; }
            public void dump(FileDescriptor fd, android.util.IndentingPrintWriter pw, String[] args) {}
        };
        final AlarmHelper alarms = new AlarmHelper() {
            final Map<OnAlarmListener, Runnable> set = new ConcurrentHashMap<>();
            protected void setDelayedAlarmInternal(long delayMs, OnAlarmListener l, WorkSource ws) {
                cancel(l);
                Runnable r = () -> { set.remove(l); l.onAlarm(); };
                set.put(l, r);
                FgThread.getHandler().postDelayed(r, delayMs);
            }
            public void cancel(OnAlarmListener l) { Runnable r = set.remove(l); if (r != null) FgThread.getHandler().removeCallbacks(r); }
        };
        final AppForegroundHelper foreground = new AppForegroundHelper() { public boolean isAppForeground(int uid) { return true; } };
        final LocationPowerSaveModeHelper power = new LocationPowerSaveModeHelper() { public int getLocationPowerSaveMode() { return PowerManager.LOCATION_MODE_NO_CHANGE; } };
        final ScreenInteractiveHelper screen = new ScreenInteractiveHelper() { public boolean isInteractive() { return true; } };
        final DeviceStationaryHelper stationary = new DeviceStationaryHelper() {
            public void addListener(DeviceIdleInternal.StationaryListener l) {}
            public void removeListener(DeviceIdleInternal.StationaryListener l) {}
        };
        final DeviceIdleHelper idle = new DeviceIdleHelper() {
            protected void registerInternal() {}
            protected void unregisterInternal() {}
            public boolean isDeviceIdle() { return false; }
        };
        final EmergencyHelper emergency = new EmergencyHelper() { public boolean isInEmergency(long ext) { return false; } };
        final PackageResetHelper reset = new PackageResetHelper() { protected void onRegister() {} protected void onUnregister() {} };

        public UserInfoHelper getUserInfoHelper() { return users; }
        public AlarmHelper getAlarmHelper() { return alarms; }
        public AppOpsHelper getAppOpsHelper() { return ops; }
        public LocationPermissionsHelper getLocationPermissionsHelper() { return permissions; }
        public SettingsHelper getSettingsHelper() { return settings; }
        public LocationSettings getLocationSettings() { return locationSettings; }
        public AppForegroundHelper getAppForegroundHelper() { return foreground; }
        public LocationPowerSaveModeHelper getLocationPowerSaveModeHelper() { return power; }
        public ScreenInteractiveHelper getScreenInteractiveHelper() { return screen; }
        public DeviceStationaryHelper getDeviceStationaryHelper() { return stationary; }
        public DeviceIdleHelper getDeviceIdleHelper() { return idle; }
        public EmergencyHelper getEmergencyHelper() { return emergency; }
        public LocationUsageLogger getLocationUsageLogger() { return usage; }
        public PackageResetHelper getPackageResetHelper() { return reset; }
    }
}
