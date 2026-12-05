package io.github.jimbambuli.apkstarter;

import android.app.AppOpsManager;
import android.app.usage.StorageStatsManager;
import android.app.usage.UsageStats;
import android.app.usage.UsageStatsManager;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.PermissionInfo;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.os.Process;
import android.os.storage.StorageManager;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.TreeSet;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** The installed apps, read from PackageManager (no own app store). */
final class Apps {
    private Apps() {
    }

    record App(String pkg, String label, Drawable icon, PackageInfo info, long lastStarted, long size) {
    }

    /** The apps the user installed (not the system's), with their last start (0 = never or no usage access) and the
     *  size of their data (-1 = unknown). */
    static List<App> load(Context c) {
        PackageManager pm = c.getPackageManager();
        boolean access = usageAccess(c);
        Map<String, UsageStats> usage = access ? c.getSystemService(UsageStatsManager.class)
                .queryAndAggregateUsageStats(0, System.currentTimeMillis()) : Map.of();
        List<App> out = new ArrayList<>();
        for (PackageInfo p : pm.getInstalledPackages(PackageManager.PackageInfoFlags.of(PackageManager.GET_PERMISSIONS))) {
            ApplicationInfo ai = p.applicationInfo;
            if (ai == null || (ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0 || p.packageName.equals(c.getPackageName())) {
                continue;
            }
            UsageStats u = usage.get(p.packageName);
            out.add(new App(p.packageName, ai.loadLabel(pm).toString(), ai.loadIcon(pm), p,
                    u == null ? 0 : u.getLastTimeUsed(), access ? dataBytes(c, p.packageName) : -1));
        }
        return out;
    }

    /** Usage access (PACKAGE_USAGE_STATS): data size and last start. Granted by the user in the system settings, or
     *  by the system to a privileged app (the op then stays at its default and the permission decides, as
     *  UsageStatsService does). */
    static boolean usageAccess(Context c) {
        int mode = c.getSystemService(AppOpsManager.class).unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(), c.getPackageName());
        return mode == AppOpsManager.MODE_ALLOWED || (mode == AppOpsManager.MODE_DEFAULT
                && c.checkSelfPermission(android.Manifest.permission.PACKAGE_USAGE_STATS) == PackageManager.PERMISSION_GRANTED);
    }

    /** Bytes of the app's data (StorageStats.getDataBytes, cache included), or -1 without usage access. */
    static long dataBytes(Context c, String pkg) {
        try {
            return c.getSystemService(StorageStatsManager.class)
                    .queryStatsForPackage(StorageManager.UUID_DEFAULT, pkg, Process.myUserHandle()).getDataBytes();
        } catch (SecurityException | IOException | PackageManager.NameNotFoundException e) {
            return -1;
        }
    }

    /** The ABIs of the native code (lib/ABI/ folders) in an APK. */
    static Set<String> libAbis(ZipFile z) {
        Set<String> abis = new TreeSet<>();
        for (Enumeration<? extends ZipEntry> e = z.entries(); e.hasMoreElements(); ) {
            String n = e.nextElement().getName();
            int slash = n.indexOf('/', 4);
            if (n.startsWith("lib/") && slash > 4) abis.add(n.substring(4, slash));
        }
        return abis;
    }

    /** The architecture row: which of the app's native code this device runs, as Android chooses it (the first of
     *  Build.SUPPORTED_ABIS the app has); «translated» when that is not the processor's own ABI. */
    static String architecture(Context c, ApplicationInfo ai) {
        Set<String> abis = new TreeSet<>();
        List<String> files = new ArrayList<>(List.of(ai.sourceDir));
        if (ai.splitSourceDirs != null) files.addAll(List.of(ai.splitSourceDirs));
        for (String f : files) {
            try (ZipFile z = new ZipFile(f)) {
                abis.addAll(libAbis(z));
            } catch (IOException e) {
                return c.getString(R.string.unknown);
            }
        }
        if (abis.isEmpty()) return c.getString(R.string.java_only);
        String own = Build.SUPPORTED_ABIS[0];
        for (String abi : Build.SUPPORTED_ABIS) {
            if (!abis.contains(abi)) continue;
            if (!abi.equals(own)) return c.getString(R.string.translated, name(abi));
            for (String other : abis) {
                if (!other.equals(abi) && List.of(Build.SUPPORTED_64_BIT_ABIS).contains(other)) {
                    return c.getString(R.string.also_contains, name(abi), name(other));
                }
            }
            return name(abi);
        }
        return c.getString(R.string.not_supported, String.join(", ", abis));
    }

    private static String name(String abi) {
        return switch (abi) {
            case "arm64-v8a" -> "ARM64";
            case "armeabi-v7a" -> "ARM";
            default -> abi;
        };
    }

    /** The runtime («dangerous») permissions the app asks for, by permission group as Android's settings show them
     *  (Location, Camera …): group label -> granted if any permission of the group is. Read now from the system, not from
     *  the list's PackageInfo (that is as when the list was loaded). Blocks; not on the UI thread. */
    record Group(List<String> permissions, boolean granted) {
    }

    static Map<String, Group> permissions(Context c, String pkg) {
        PackageManager pm = c.getPackageManager();
        Map<String, Group> out = new LinkedHashMap<>();
        PackageInfo p;
        try {
            p = pm.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(PackageManager.GET_PERMISSIONS));
        } catch (PackageManager.NameNotFoundException e) {
            return out;
        }
        if (p.requestedPermissions == null) return out;
        for (int i = 0; i < p.requestedPermissions.length; i++) {
            String name = p.requestedPermissions[i];
            PermissionInfo pi;
            try {
                pi = pm.getPermissionInfo(name, 0);
            } catch (PackageManager.NameNotFoundException e) {
                continue;
            }
            if (pi.getProtection() != PermissionInfo.PROTECTION_DANGEROUS) continue;
            boolean granted = (p.requestedPermissionsFlags[i] & PackageInfo.REQUESTED_PERMISSION_GRANTED) != 0;
            out.merge(groupLabel(pm, pi), new Group(new ArrayList<>(List.of(name)), granted), (x, y) -> {
                x.permissions().addAll(y.permissions());
                return new Group(x.permissions(), x.granted() || y.granted());
            });
        }
        return out;
    }

    /** PackageManager.grant/revokeRuntimePermission (hidden; GRANT/REVOKE_RUNTIME_PERMISSIONS, as the system's settings)
     *  for every permission of the group. Returns false if one of them could not be changed. */
    static boolean grant(Context c, String pkg, List<String> permissions, boolean on) {
        boolean all = true;
        for (String p : permissions) {
            try {
                PackageManager.class.getMethod(on ? "grantRuntimePermission" : "revokeRuntimePermission", String.class,
                        String.class, android.os.UserHandle.class).invoke(c.getPackageManager(), pkg, p, Process.myUserHandle());
            } catch (ReflectiveOperationException | RuntimeException e) {
                android.util.Log.e("Apps", p, e);
                all = false;
            }
        }
        return all;
    }

    private static String groupLabel(PackageManager pm, PermissionInfo pi) {
        CompletableFuture<String> group = new CompletableFuture<>();
        pm.getGroupOfPlatformPermission(pi.name, Runnable::run, group::complete);
        try {
            String g = group.get(5, TimeUnit.SECONDS);
            if (g != null) return pm.getPermissionGroupInfo(g, 0).loadLabel(pm).toString();
        } catch (InterruptedException | ExecutionException | TimeoutException
                 | PackageManager.NameNotFoundException ignored) {
            // not a platform permission: its own label
        }
        return pi.loadLabel(pm).toString();
    }
}
