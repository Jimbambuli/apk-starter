package io.github.jimbambuli.ahl.permtest;

import android.app.AppOpsManager;
import android.app.admin.DevicePolicyManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApkChecksum;
import android.content.pm.Checksum;
import android.content.pm.PackageManager;
import android.content.pm.ShortcutInfo;
import android.content.pm.ShortcutManager;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Package, device policy, shortcut and app op calls an app makes, each compared with what AOSP answers on a device
 * with or without the device_admin feature, with the starter as the launcher that pins shortcuts and without an owner: one "PT api NAME ok|FAIL
 * ..." line each, then "PT api done failures N". Runs off the main thread (callbacks come on the main executor).
 */
final class Api {
    private final Context c;
    private int failures;
    Api(Context c) { this.c = c; }

    private void check(String name, Object got, Object want) {
        boolean ok = want == null ? got == null : want.equals(got);
        if (!ok) failures++;
        Main.log("api " + name + (ok ? " ok " : " FAIL ") + got + (ok ? "" : " (want " + want + ")"));
    }
    /** what the call throws, or "none" */
    private interface Call { void run() throws Exception; }
    private static String thrown(Call r) {
        try { r.run(); return "none"; } catch (Exception e) { return e.getClass().getSimpleName(); }
    }

    void run() {
        try { devicePolicy(); shortcuts(); appOps(); packages(); session(); }
        catch (Exception e) { failures++; Main.log("api FAIL " + e); }
        Main.log("api done failures " + failures);
    }

    private void devicePolicy() {
        DevicePolicyManager dpm = c.getSystemService(DevicePolicyManager.class);
        ComponentName me = new ComponentName(c, Main.class);
        check("dpm camera disabled", dpm.getCameraDisabled(null), false);
        check("dpm keyguard disabled features", dpm.getKeyguardDisabledFeatures(null), 0);
        List<ComponentName> admins = dpm.getActiveAdmins();
        // DevicePolicyManagerService.getActiveAdmins: null without an admin, with the device admin feature or without it
        // (isDeviceAdminFeatureDisabled: the feature check is removed by the build's flag removeDeviceAdminFeatureChecks)
        check("dpm active admins", admins == null ? "null" : admins.toString(), "null");
        check("dpm admin active", dpm.isAdminActive(me), false);
        check("dpm maximum time to lock", dpm.getMaximumTimeToLock(null), 0L);
        check("dpm lock task permitted", dpm.isLockTaskPermitted(c.getPackageName()), false);
        check("dpm provisioning allowed", dpm.isProvisioningAllowed(DevicePolicyManager.ACTION_PROVISION_MANAGED_PROFILE), false);
        check("dpm delegated scopes", dpm.getDelegatedScopes(null, c.getPackageName()).toString(), "[]");
        check("dpm password complexity", dpm.getPasswordComplexity(), DevicePolicyManager.PASSWORD_COMPLEXITY_NONE);
        check("dpm device owner app", dpm.isDeviceOwnerApp(c.getPackageName()), false);
        check("dpm lock now", thrown(dpm::lockNow), "SecurityException");
        int enc = dpm.getStorageEncryptionStatus();
        check("dpm storage encryption", enc == DevicePolicyManager.ENCRYPTION_STATUS_UNSUPPORTED || enc == DevicePolicyManager.ENCRYPTION_STATUS_ACTIVE_PER_USER, true);
    }

    private void shortcuts() {
        ShortcutManager sm = c.getSystemService(ShortcutManager.class);
        Intent open = new Intent(Intent.ACTION_VIEW).setClass(c, Main.class);
        List<ShortcutInfo> l = new ArrayList<>();
        for (String id : new String[] {"a", "b"}) l.add(new ShortcutInfo.Builder(c, id).setShortLabel(id).setIntent(open).build());
        sm.setDynamicShortcuts(l);
        sm.disableShortcuts(List.of("a"));
        List<String> ids = new ArrayList<>();
        for (ShortcutInfo si : sm.getDynamicShortcuts()) ids.add(si.getId());
        check("shortcut disabled dynamic one removed", ids.toString(), "[b]");
        check("shortcut enable", thrown(() -> sm.enableShortcuts(List.of("b"))), "none");
        check("shortcut report used", thrown(() -> sm.reportShortcutUsed("b")), "none");
        // the world's default launcher (the starter, holder of the HOME role) confirms pin requests (the part shortcut)
        check("shortcut pin supported", sm.isRequestPinShortcutSupported(), true);
        check("shortcut result intent with that launcher", sm.createShortcutResultIntent(sm.getDynamicShortcuts().get(0)) != null, true);
        sm.removeAllDynamicShortcuts();
    }

    /** An op noted on itself reaches the app's OnOpNotedCallback only for the op of a dangerous permission
     *  (AppOpsService.shouldCollectNotes) and only when it is allowed (AppOpsManager.noteOpNoThrow collects MODE_ALLOWED).
     *  READ_CONTACTS, a permission the app does not hold: PermissionPolicyService keeps its op at MODE_IGNORED, no note. */
    private void appOps() throws InterruptedException {
        AppOpsManager ops = c.getSystemService(AppOpsManager.class);
        CountDownLatch noted = new CountDownLatch(1);
        ops.setOnOpNotedCallback(c.getMainExecutor(), new AppOpsManager.OnOpNotedCallback() {
            @Override public void onNoted(android.app.SyncNotedAppOp op) { }
            @Override public void onSelfNoted(android.app.SyncNotedAppOp op) { if (op.getOp().equals(AppOpsManager.OPSTR_READ_CONTACTS)) noted.countDown(); }
            @Override public void onAsyncNoted(android.app.AsyncNotedAppOp op) { }
        });
        int mode = ops.noteOpNoThrow(AppOpsManager.OPSTR_READ_CONTACTS, android.os.Process.myUid(), c.getPackageName(), null, "permtest");
        check("appops op of a permission not held", mode + " noted " + noted.await(2, TimeUnit.SECONDS), AppOpsManager.MODE_IGNORED + " noted false");
        ops.setOnOpNotedCallback(null, null);
    }

    /** an installer session: what was written is read back, the launcher's view lists it */
    private void session() throws Exception {
        android.content.pm.PackageInstaller pi = c.getPackageManager().getPackageInstaller();
        int id = pi.createSession(new android.content.pm.PackageInstaller.SessionParams(android.content.pm.PackageInstaller.SessionParams.MODE_FULL_INSTALL));
        try (android.content.pm.PackageInstaller.Session s = pi.openSession(id)) {
            try (java.io.OutputStream o = s.openWrite("x.apk", 0, 5)) { o.write("hallo".getBytes()); s.fsync(o); }
            try (java.io.InputStream in = s.openRead("x.apk")) { check("session read back", new String(in.readAllBytes()), "hallo"); }
            check("session update ownership", s.isRequestUpdateOwnership(), false);
            boolean listed = false;
            for (android.content.pm.PackageInstaller.SessionInfo i : c.getSystemService(android.content.pm.LauncherApps.class).getAllPackageInstallerSessions())
                listed |= i.getSessionId() == id;
            check("session listed for launchers", listed, true);
            s.abandon();
        }
        // a multi-package session with a child that inherits an installed package's files
        android.content.pm.PackageInstaller.SessionParams mp = new android.content.pm.PackageInstaller.SessionParams(android.content.pm.PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        mp.setMultiPackage();
        int parent = pi.createSession(mp);
        android.content.pm.PackageInstaller.SessionParams ip = new android.content.pm.PackageInstaller.SessionParams(android.content.pm.PackageInstaller.SessionParams.MODE_INHERIT_EXISTING);
        ip.setAppPackageName(c.getPackageName());
        int child = pi.createSession(ip);
        // (PackageInstallerService removes an abandoned session on its handler and tells its callbacks after that: onFinished)
        java.util.concurrent.CountDownLatch finished = new java.util.concurrent.CountDownLatch(1);
        android.content.pm.PackageInstaller.SessionCallback cb = new android.content.pm.PackageInstaller.SessionCallback() {
            @Override public void onCreated(int i) { }
            @Override public void onBadgingChanged(int i) { }
            @Override public void onActiveChanged(int i, boolean a) { }
            @Override public void onProgressChanged(int i, float f) { }
            @Override public void onFinished(int i, boolean ok) { if (i == parent) finished.countDown(); }
        };
        pi.registerSessionCallback(cb, new android.os.Handler(android.os.Looper.getMainLooper()));
        try (android.content.pm.PackageInstaller.Session p = pi.openSession(parent); android.content.pm.PackageInstaller.Session ch = pi.openSession(child)) {
            p.addChildSessionId(child);
            check("session child", Arrays.toString(p.getChildSessionIds()) + " parent " + (ch.getParentSessionId() == parent), "[" + child + "] parent true");
            check("session remove split", thrown(() -> ch.removeSplit("none")), "none");
            check("session child not committed alone", thrown(() -> ch.commit(null)), "IllegalStateException");
            p.abandon();
        }
        boolean told = finished.await(10, java.util.concurrent.TimeUnit.SECONDS);
        pi.unregisterSessionCallback(cb);
        check("session children abandoned with the parent", told ? pi.getSessionInfo(child) : "onFinished did not come", null);
    }

    private void packages() throws Exception {
        PackageManager pm = c.getPackageManager();
        // checksums of the installed APK (ApkChecksums): the whole file's SHA-256 as computed here
        CountDownLatch done = new CountDownLatch(1);
        List<ApkChecksum> got = new ArrayList<>();
        pm.requestChecksums(c.getPackageName(), false, Checksum.TYPE_WHOLE_SHA256, PackageManager.TRUST_NONE, l -> { got.addAll(l); done.countDown(); });
        done.await(20, TimeUnit.SECONDS);
        byte[] want = MessageDigest.getInstance("SHA-256").digest(java.nio.file.Files.readAllBytes(java.nio.file.Paths.get(c.getApplicationInfo().sourceDir)));
        byte[] sha = null;
        for (ApkChecksum a : got) if (a.getType() == Checksum.TYPE_WHOLE_SHA256) sha = a.getValue();
        check("checksums whole sha256", sha != null && Arrays.equals(sha, want), true);
        // MIME groups: declared in the manifest (Handles), empty at first, their types then resolve to the activity
        check("mime group initial", new ArrayList<>(pm.getMimeGroup("pt")).toString(), "[]");
        pm.setMimeGroup("pt", Set.of("image/png"));
        check("mime group set", new ArrayList<>(pm.getMimeGroup("pt")).toString(), "[image/png]");
        Intent view = new Intent(Intent.ACTION_VIEW).setType("image/png").setPackage(c.getPackageName());
        check("mime group resolves", pm.queryIntentActivities(view, 0).size(), 1);
        check("mime group unknown", thrown(() -> pm.getMimeGroup("none")), "IllegalArgumentException");
    }
}
