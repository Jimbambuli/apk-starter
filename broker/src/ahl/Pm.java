package ahl;

import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.PackageParser;
import android.content.pm.ParceledListSlice;
import android.content.pm.PermissionInfo;
import android.content.pm.ResolveInfo;
import android.content.pm.Signature;
import android.content.pm.SigningDetails;
import android.content.pm.SigningInfo;
import android.content.pm.pkg.FrameworkPackageUserState;
import android.os.Build;
import android.os.Bundle;
import android.os.UserHandle;
import android.text.TextUtils;
import android.util.PackageUtils;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.*;

/**
 * PackageManager ("package") over an on-disk registry: REG/packages.conf ("PACKAGE UID [PERMISSION=granted|denied]
 * [abi=ABI] [priv] [installer=PACKAGE]...") and REG/PACKAGE/base.apk + split_NAME.apk, seen by broker and apps as
 * /data/app. "priv": a privileged app of the system image (/system/priv-app). Installs and uninstalls at run time go
 * through the PackageInstaller (Installs), which rewrites packages.conf. APKs and framework-res.apk are parsed with the
 * unchanged PackageParser of framework.jar; PackageInfo/ApplicationInfo/ActivityInfo come from its generate* methods,
 * intent matching from IntentFilter.match.
 */
final class Pm extends android.content.pm.IPackageManager.Stub {
    static final class Pkg {
        String name; int uid; PackageParser.Package p;
        String[] ownOverlays = {};   // its static overlays (staticOverlays); the framework's come first (setFrameworkOverlays)
        final Set<String> granted = java.util.concurrent.ConcurrentHashMap.newKeySet();
        Map<String, Boolean> runtime = new HashMap<>();   // packages.conf decisions (as `pm install -g` / the test's)
        String abi;          // `pm install --abi`
        boolean started;     // some process of it ran once (PackageUserState: not stopped); also the system image's apps begin stopped (config_stopSystemPackagesByDefault)
        boolean priv;        // privileged app of the system image (priv-app): FLAG_SYSTEM, PRIVATE_FLAG_PRIVILEGED
        String installer;    // installer of record (InstallSource), null: preinstalled / the shell
        int category = ApplicationInfo.CATEGORY_UNDEFINED;   // its installer's setApplicationCategoryHint (PackageSetting.categoryOverride)
        int manifestCategory;                                // android:appCategory, what an undefined hint leaves
        long firstInstall, lastUpdate;
        com.android.server.pm.PackageProperty props;   // its manifest <property> tags (properties(), on first use)
        boolean neverForLocation;                      // likewise
        boolean noAbi;       // has native code, none for this device
        String kept;         // uninstalled, its data kept (DELETE_KEEP_DATA): "VERSION:SIGNER,..."; p is null then
        boolean notLoaded;   // likewise (kept), for this broker: its files are not what was installed
        String apex;         // an app of the system image outside the registry: its APK (APEX_APPS, the phone package)
    }
    /** Apps of APEXes this runtime has (components/aosp.sh): NsdService finds its resources by this path (DeviceConfigUtils). */
    static final String[][] APEX_APPS = {{"com.android.connectivity.resources",
            "/apex/com.android.tethering/priv-app/ServiceConnectivityResources/ServiceConnectivityResources.apk"}};
    /** The package of the phone process (broker/phone): what TeleService declares of the broker's telephony. */
    static final String PHONE_PACKAGE = "com.android.phone";
    /** Installed packages; replaced as a whole on install/uninstall (copy on write), so readers never see a half change. */
    volatile Map<String, Pkg> byName = new LinkedHashMap<>();
    volatile Map<Integer, Pkg> byUid = new HashMap<>();
    /** Uninstalled with their data kept (DELETE_KEEP_DATA): uid, signers and permission decisions wait for a reinstall. */
    final Map<String, Pkg> kept = new java.util.concurrent.ConcurrentHashMap<>();
    String reg;   // the registry as the broker sees it (/data/app)
    final Map<String, Integer> platform = new HashMap<>(); // permission -> protection level (framework-res)
    final Set<String> protectedBroadcasts = new HashSet<>(); // <protected-broadcast> of framework-res (only the system sends them)
    final Map<String, PermissionInfo> platformInfo = new HashMap<>();
    final Map<String, com.android.internal.pm.pkg.component.ParsedPermissionGroup> platformGroups = new HashMap<>();
    android.content.pm.SigningDetails platformSigner;
    com.android.internal.pm.parsing.pkg.ParsedPackage platformPkg;   // framework-res.apk = package "android" (uid 1000)   // framework-res.apk's certificate (the platform key of the AOSP build)

    /** Signature spoofing for microG, as microG-enabled ROMs have it (lineageos4microg signature_spoofing_patches; LineageOS
     *  ComputerEngine.generateFakeSignature): the permission is a runtime (dangerous) permission of the platform there. */
    static final String FAKE_PACKAGE_SIGNATURE = "android.permission.FAKE_PACKAGE_SIGNATURE";
    /** SHA-256 of microG's signing certificate (NOGAPPS Project; LineageOS MICROG_REAL_SIGNATURE, the starter's MICROG_SIGNER) */
    static final String MICROG_SIGNER = "9bd06727e62796c0130eb6dab39b73157451582cbd138e86c468acc395d14165";
    /** SHA-256 of Google's certificate, the only one that may be faked (LineageOS MICROG_FAKE_SIGNATURE) */
    static final String GOOGLE_SIGNER = "f0fd6c5b410f25cb25c3b53346c8972fae30f8ee7411df910480ad6b2d60db83";

    Pm() { super(Broker.ENF); }

    @Override public boolean onTransact(int code, android.os.Parcel d, android.os.Parcel r, int f) throws android.os.RemoteException {
        try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
    }

    /**
     * Manifest elements behind an aconfig flag (android:featureFlag, e.g. the RANGING permission of framework-res): the
     * parser asks the flag storage, which the host does not have (/metadata/aconfig: ERROR_PACKAGE_NOT_FOUND), and then
     * drops the element, while the generated flag code of the same build (android.permission.flags.Flags ...) answers
     * its built-in value in every process, so PermissionController expects the permission. Until the storage exists,
     * the parser gets the flag values that code answers (AconfigFlags' value map), for the flags framework-res names.
     */
    static void manifestFlagsFromCode(String apk) {
        Map<String, Boolean> v = new HashMap<>();
        int unresolved = 0;
        android.content.res.AssetManager am = new android.content.res.AssetManager();
        am.addAssetPath(apk);
        try (android.content.res.XmlResourceParser x = am.openXmlResourceParser("AndroidManifest.xml")) {
            for (int e; (e = x.next()) != org.xmlpull.v1.XmlPullParser.END_DOCUMENT; ) {
                if (e != org.xmlpull.v1.XmlPullParser.START_TAG) continue;
                String f = x.getAttributeValue("http://schemas.android.com/apk/res/android", "featureFlag");
                if (f == null) continue;
                f = f.strip(); if (f.startsWith("!")) f = f.substring(1).strip();
                if (v.containsKey(f)) continue;
                int dot = f.lastIndexOf('.');
                StringBuilder m = new StringBuilder();
                for (String w : f.substring(dot + 1).split("_")) m.append(m.length() == 0 ? w : Character.toUpperCase(w.charAt(0)) + w.substring(1));
                // framework.jar has its copy of each flag package renamed (jarjar) to hidden_from_bootclasspath
                Boolean b = null;
                for (String c : new String[] {"com.android.internal.hidden_from_bootclasspath." + f.substring(0, dot) + ".Flags", f.substring(0, dot) + ".Flags"}) {
                    try { b = (Boolean) Class.forName(c).getMethod(m.toString()).invoke(null); break; }
                    catch (ReflectiveOperationException | RuntimeException ex) { /* next */ }
                }
                if (b != null) v.put(f, b); else unresolved++;
            }
        } catch (Exception e) { D.log("broker: manifest flags of " + apk + " not read: " + e); return; }
        finally { am.close(); }
        com.android.internal.pm.pkg.parsing.ParsingPackageUtils.getAconfigFlags().addFlagValuesForTesting(v);
        D.log("broker: " + v.size() + " manifest feature flags of " + apk + " from the build's flag code (" + unresolved + " without code)");
    }

    void load(String reg) throws Exception {
        long t = System.nanoTime();
        manifestFlagsFromCode("/system/framework/framework-res.apk");
        // framework-res: the current parser (PackageParser rejects its protection levels); permissions only
        android.content.pm.parsing.result.ParseResult<com.android.internal.pm.parsing.pkg.ParsedPackage> fw =
                com.android.internal.pm.pkg.parsing.ParsingPackageUtils.parseDefault(
                        android.content.pm.parsing.result.ParseTypeImpl.forDefaultParsing(), new File("/system/framework/framework-res.apk"),
                        0, Collections.emptyList(), false, new ParseCallback());
        if (fw.isError()) throw new IllegalStateException("framework-res: " + fw.getErrorMessage());
        // of the system image: its certificates, as PackageManagerService scans the system partition (Signers)
        android.content.pm.parsing.result.ParseResult<android.content.pm.SigningDetails> fs = android.util.apk.ApkSignatureVerifier.unsafeGetCertsWithoutVerification(
                android.content.pm.parsing.result.ParseTypeImpl.forDefaultParsing(), "/system/framework/framework-res.apk",
                android.content.pm.SigningDetails.SignatureSchemeVersion.JAR);
        if (fs.isError()) throw new IllegalStateException("framework-res signature: " + fs.getErrorMessage());
        platformSigner = fs.getResult();
        for (com.android.internal.pm.pkg.component.ParsedPermission p : fw.getResult().getPermissions())
            platform.put(p.getName(), p.getProtectionLevel());
        protectedBroadcasts.addAll(fw.getResult().getProtectedBroadcasts());
        platform.put(FAKE_PACKAGE_SIGNATURE, PermissionInfo.PROTECTION_DANGEROUS); // as in the framework-res of microG ROMs
        platformPkg = fw.getResult();
        PackageInfo fwi = com.android.internal.pm.parsing.PackageInfoCommonUtils.generate(fw.getResult(), PackageManager.GET_PERMISSIONS, 0);
        for (PermissionInfo i : fwi.permissions) platformInfo.put(i.name, i);
        PermissionInfo fake = new PermissionInfo();   // lineageos4microg core/res: label and description, no group of its own
        fake.name = FAKE_PACKAGE_SIGNATURE; fake.packageName = "android"; fake.protectionLevel = PermissionInfo.PROTECTION_DANGEROUS;
        fake.group = "android.permission-group.UNDEFINED"; fake.nonLocalizedLabel = "Spoof package signature";
        fake.nonLocalizedDescription = "Allows the app to pretend to be a different app. Malicious applications might be able to use this"
                + " to access private application data. Legitimate uses include an emulator pretending to be what it emulates. Grant this"
                + " permission with caution only!";
        platformInfo.put(fake.name, fake);
        for (com.android.internal.pm.pkg.component.ParsedPermissionGroup g : fw.getResult().getPermissionGroups())
            platformGroups.put(g.getName(), g);
        D.log("broker: " + platform.size() + " platform permissions from framework-res.apk in " + D.ms(t) + " ms");
        this.reg = reg;
        privappAllowlist();
        Installs.cleanStaging(reg);
        java.nio.file.Path conf = Paths.get(reg, "packages.conf");
        Map<String, Pkg> names = new LinkedHashMap<>(); Map<Integer, Pkg> uids = new HashMap<>();
        for (String l : Files.exists(conf) ? Files.readAllLines(conf) : List.<String>of()) {
            String[] f = l.trim().split("\\s+");
            if (f.length < 2 || f[0].startsWith("#")) continue;
            t = System.nanoTime();
            Pkg k = new Pkg(); k.name = f[0]; k.uid = Integer.parseInt(f[1]);
            for (int i = 2; i < f.length; i++) {
                String[] p = f[i].split("=", 2);
                switch (p[0]) {
                    case "abi": k.abi = p[1]; break;   // as `pm install --abi`
                    case "priv": k.priv = true; break;
                    case "started": k.started = true; break;
                    case "kept": k.kept = p[1]; break;
                    case "installer": k.installer = p[1]; break;
                    case "category": k.category = Integer.parseInt(p[1]); break;
                    case "time": k.firstInstall = Long.parseLong(p[1].split(",")[0]); k.lastUpdate = Long.parseLong(p[1].split(",")[1]); break;
                    default: k.runtime.put(p[0], p[1].equals("granted"));
                }
            }
            if (k.kept != null) { kept.put(k.name, k); continue; }
            try { scan(k, false); }
            catch (Exception e) {   // not what was installed
                if (k.priv) throw e;
                D.log("broker: " + k.name + " not loaded: " + e);
                k.kept = Signers.kept(k.name); k.notLoaded = true; k.p = null; kept.put(k.name, k);
                continue;
            }
            names.put(k.name, k);
            // a shared uid stays its first package's (android.uid.system's: the platform's, "android")
            if (k.uid != android.os.Process.SYSTEM_UID) uids.putIfAbsent(k.uid, k);
            D.log("broker: installed " + k.name + " uid " + k.uid + " versionCode " + k.p.mVersionCode + " activities "
                    + k.p.activities.size() + (k.p.splitNames != null ? " splits " + Arrays.toString(k.p.splitNames) : "") + (k.priv ? " privileged" : "")
                    + " requested " + k.p.requestedPermissions + " granted " + k.granted + " (parse " + D.ms(t) + " ms)");
        }
        // the apps of APEXes (system image, not the registry): found by their path as PackageManagerService scans /apex/*/priv-app
        for (String[] a : APEX_APPS) {
            if (!new File(a[1]).exists()) continue;
            Pkg k = new Pkg(); k.name = a[0]; k.apex = a[1]; k.priv = true;
            for (k.uid = android.os.Process.FIRST_APPLICATION_UID; uids.containsKey(k.uid) || kept.values().stream().anyMatch(x -> x.uid == k.uid); k.uid++) {}
            scan(k, false);
            names.put(k.name, k); uids.put(k.uid, k);
        }
        // the phone process's package (com.android.phone, android.uid.phone): its TelephonyConnectionService is the broker's
        // (ahl.Pstn, ActiveServices.IN_BROKER), which Telecom binds for the SIM's account; the uid's package stays TelephonyProvider
        Pkg phone = new Pkg(); phone.name = PHONE_PACKAGE; phone.apex = System.getenv("AHL_B") + "/phone/phone.apk"; phone.priv = true; phone.uid = android.os.Process.PHONE_UID;
        if (new File(phone.apex).exists()) { scan(phone, false); names.put(phone.name, phone); uids.putIfAbsent(phone.uid, phone); }
        byName = names; byUid = uids;
        regrant();   // permissions apps define: their definers are all known now
        staticOverlays();
    }

    /**
     * As PackageManagerService's scan of an installed package dir (/data/app/PACKAGE: base.apk and split_*.apk, parsed
     * as one cluster by the unchanged PackageParser, certificates of Signers, splits signed as the base): paths, uid, data
     * dirs, native libraries (base and splits), install-time permission state.
     */
    void scan(Pkg k, boolean fresh) throws Exception {
        String dir = k.apex != null ? new File(k.apex).getParent() : reg + "/" + k.name, apk = k.apex != null ? k.apex : dir + "/base.apk";
        k.p = new PackageParser().parsePackage(new File(dir), 0);
        if (!k.name.equals(k.p.packageName)) throw new IllegalStateException(apk + " is " + k.p.packageName);
        Signers.collect(k, fresh);
        // what PackageManagerService sets at install (scan): paths, uid, data dir
        k.p.setApplicationInfoCodePath(dir); k.p.setApplicationInfoBaseCodePath(apk);
        k.p.setApplicationInfoResourcePath(dir); k.p.setApplicationInfoBaseResourcePath(apk);
        if (k.p.splitCodePaths != null) { k.p.setApplicationInfoSplitCodePaths(k.p.splitCodePaths); k.p.setApplicationInfoSplitResourcePaths(k.p.splitCodePaths); }
        ApplicationInfo ai = k.p.applicationInfo;
        // PackageParser leaves the default process name out, PackageInfoUtils gives it (Instrumentation.startActivitySync compares)
        if (ai.processName == null) ai.processName = k.name;
        k.manifestCategory = ai.category;
        if (k.category != ApplicationInfo.CATEGORY_UNDEFINED) ai.category = k.category;   // PackageInfoUtils: the override wins
        for (PackageParser.Activity c : k.p.activities) if (c.info.processName == null) c.info.processName = ai.processName;
        for (PackageParser.Activity c : k.p.receivers) if (c.info.processName == null) c.info.processName = ai.processName;
        for (PackageParser.Service c : k.p.services) if (c.info.processName == null) c.info.processName = ai.processName;
        for (PackageParser.Provider c : k.p.providers) if (c.info.processName == null) c.info.processName = ai.processName;
        ai.uid = k.uid; ai.dataDir = ai.credentialProtectedDataDir = "/data/user/0/" + k.name;
        ai.deviceProtectedDataDir = "/data/user_de/0/" + k.name; ai.nativeLibraryDir = dir + "/lib";
        if (k.priv) { ai.flags |= ApplicationInfo.FLAG_SYSTEM; ai.privateFlags |= ApplicationInfo.PRIVATE_FLAG_PRIVILEGED; }
        try { SharedLibs.apply(k.p, k.priv); }
        catch (Installs.PackageManagerException e) { D.log("broker: " + e.getMessage()); }   // checked at the install (Installs); it is gone since
        installNativeLibraries(k, k.abi);
        k.granted.clear();
        for (String r : k.p.requestedPermissions) if (grantedAtInstall(k, r, k.runtime)) k.granted.add(r);
    }

    /** What parsing APKs left: their ApkAssets keep them mapped until they are finalized (no other garbage collection may come
     *  for long). A moment later, not while an app starts. */
    static void collectGarbage() {
        Zygote.IDLE.schedule(() -> {
            if (Dexopt.startedLately()) { collectGarbage(); return; }
            long t = System.nanoTime();
            System.gc();
            D.log("broker: garbage of the package parser collected (" + D.ms(t) + " ms)");
        }, 2000, java.util.concurrent.TimeUnit.MILLISECONDS);
    }

    /** packages.conf as it is now (atomic rewrite), so the next broker start sees the same packages. */
    synchronized void saveConf() throws java.io.IOException {
        StringBuilder sb = new StringBuilder("# PACKAGE UID [PERMISSION=granted|denied] [abi=ABI] [priv] [started] [installer=PACKAGE] [category=N] [time=FIRST,LAST] [kept=VERSION:SIGNER,...] (broker)\n");
        List<Pkg> all = new ArrayList<>(byName.values()); all.addAll(kept.values());
        all.removeIf(k -> k.apex != null);   // part of the system image
        for (Pkg k : all) {
            sb.append(k.name).append(' ').append(k.uid);
            for (Map.Entry<String, Boolean> e : new TreeMap<>(k.runtime).entrySet()) sb.append(' ').append(e.getKey()).append(e.getValue() ? "=granted" : "=denied");
            if (k.abi != null) sb.append(" abi=").append(k.abi);
            if (k.priv) sb.append(" priv");
            if (k.started) sb.append(" started");
            if (k.kept != null && !k.notLoaded) sb.append(" kept=").append(k.kept);
            if (k.installer != null) sb.append(" installer=").append(k.installer);
            if (k.category != ApplicationInfo.CATEGORY_UNDEFINED) sb.append(" category=").append(k.category);
            if (k.firstInstall != 0) sb.append(" time=").append(k.firstInstall).append(',').append(k.lastUpdate);
            sb.append('\n');
        }
        if (dynamic().values().removeIf(i -> !byName.containsKey(i.packageName))) saveDynamic();
        java.nio.file.Path f = Paths.get(reg, "packages.conf"), t = Paths.get(reg, "packages.conf.tmp");
        Files.write(t, sb.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Files.move(t, f, java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
    }

    /** Its first process starts: not stopped any more. */
    void started(Pkg k) {
        if (k.started) return;
        k.started = true;
        try { if (byName.get(k.name) == k) saveConf(); } catch (java.io.IOException e) { D.log("broker: packages.conf not written: " + e); }
        Broker.manifestReceivers(k);
    }

    /** Adds or replaces a package (copy on write of both maps). */
    synchronized void publish(Pkg k) {
        Map<String, Pkg> n = new LinkedHashMap<>(byName); Map<Integer, Pkg> u = new HashMap<>(byUid);
        Pkg old = n.put(k.name, k); if (old != null) u.remove(old.uid, old);
        overlays(k);
        changed(k.name);
        u.putIfAbsent(k.uid, k);   // a shared uid stays its first package's
        byName = n; byUid = u;
        if (!k.p.permissions.isEmpty()) regrant();   // PermissionManagerServiceImpl.onPackageInstalled: all packages, for its definitions
    }
    /** The install-time grants of every package again (restorePermissionState of all packages), as permission definitions
     *  changed; a runtime permission that is still defined keeps its state (the user's decision), one whose definition
     *  went is no longer held */
    void regrant() {
        for (Pkg o : byName.values()) {
            Set<String> g = new HashSet<>();
            for (String r : o.p.requestedPermissions)
                if (RuntimePermissions.isRuntime(permissionInfo(r, 0)) ? o.granted.contains(r) : grantedAtInstall(o, r, o.runtime)) g.add(r);
            o.granted.retainAll(g); o.granted.addAll(g);
        }
    }
    synchronized void unpublish(Pkg k) {
        Map<String, Pkg> n = new LinkedHashMap<>(byName); Map<Integer, Pkg> u = new HashMap<>(byUid);
        n.remove(k.name);
        if (u.remove(k.uid, k)) for (Pkg o : n.values()) if (o.uid == k.uid) { u.put(o.uid, o); break; }   // another of its shared user
        changed(k.name);
        byName = n; byUid = u;
        if (!k.p.permissions.isEmpty()) regrant();   // its definitions are gone, and the grants of them
    }

    /**
     * SystemConfig's privapp-permissions: the signature|privileged permissions each privileged app may get (AOSP
     * /system/etc/permissions/privapp-permissions-*.xml; with ro.control_privapp_permissions=enforce nothing else).
     * Here the system image's /system/etc/permissions (AOSP's files, e.g. MediaProvider's) and the broker component's
     * etc/permissions (the starter as the system's installer).
     */
    final Map<String, Set<String>> privapp = new HashMap<>();
    void privappAllowlist() {
        List<File> l = new ArrayList<>();
        for (String d : new String[] {"/system/etc/permissions", System.getenv("AHL_B") + "/etc/permissions"}) {
            File[] fs = new File(d).listFiles();
            if (fs != null) l.addAll(Arrays.asList(fs));
        }
        for (File f : l) {
            if (!f.getName().startsWith("privapp-permissions") || !f.getName().endsWith(".xml")) continue;
            try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
                org.xmlpull.v1.XmlPullParser x = android.util.Xml.newPullParser(); x.setInput(in, "UTF-8");
                String pkg = null;
                for (int e; (e = x.next()) != org.xmlpull.v1.XmlPullParser.END_DOCUMENT; ) {
                    if (e != org.xmlpull.v1.XmlPullParser.START_TAG) continue;
                    if (x.getName().equals("privapp-permissions")) pkg = x.getAttributeValue(null, "package");
                    else if (x.getName().equals("permission") && pkg != null)
                        privapp.computeIfAbsent(pkg, p -> new HashSet<>()).add(x.getAttributeValue(null, "name"));
                }
            } catch (Exception e) { D.log("broker: " + f + " not read: " + e); }
        }
        D.log("broker: privapp-permissions " + privapp);
    }

    /**
     * Static runtime resource overlays of the system image (/system/product/overlay), as OverlayManagerService with
     * idmap2d enables them: for each overlay whose target is installed, the unchanged idmap2 writes the idmap to
     * /data/resource-cache (path as ResourcesManager.overlayPathToIdmapPath; box.sh shows it to apps read-only) with
     * the policies of its partition (product, public), and the target's ApplicationInfo.overlayPaths names the overlay.
     */
    /** The enabled overlays of target "android" (fabricated: DesktopAccent), as OMS.updatePackageManagerLocked puts them
     *  into every package's overlay paths before its own, and PMS.applyUpdatedSystemOverlayPaths into the platform's. */
    static volatile String[] frameworkOverlays = {};
    static void setFrameworkOverlays(String[] paths) {
        frameworkOverlays = paths;
        Pm p = Am.pm;
        if (p != null) for (Pkg k : p.byName.values()) overlays(k);
    }
    static void overlays(Pkg k) { k.p.applicationInfo.overlayPaths = overlayPaths(k); }
    static String[] overlayPaths(Pkg k) {
        String[] f = frameworkOverlays, o = k == null ? new String[0] : k.ownOverlays;
        if (f.length + o.length == 0) return null;
        String[] r = java.util.Arrays.copyOf(f, f.length + o.length);
        System.arraycopy(o, 0, r, f.length, o.length);
        return r;
    }

    void staticOverlays() {
        File[] l = new File("/system/product/overlay").listFiles();
        if (l == null) return;
        for (File f : l) {
            if (!f.getName().endsWith(".apk")) continue;
            try {
                PackageParser.Package o = new PackageParser().parsePackage(f, 0);
                Pkg t = o.mOverlayTarget == null ? null : byName.get(o.mOverlayTarget);
                if (t == null || !o.mOverlayIsStatic) continue;
                String idmap = "/data/resource-cache/" + f.getPath().substring(1).replace('/', '@') + "@idmap";
                new File("/data/resource-cache").mkdirs();
                Process p = new ProcessBuilder(System.getenv("AHL_A") + "/bin/idmap2", "create", "--target-apk-path",
                        t.p.applicationInfo.sourceDir, "--overlay-apk-path", f.getPath(), "--idmap-path", idmap,
                        "--policy", "public", "--policy", "product").redirectErrorStream(true).start();
                String out = new String(p.getInputStream().readAllBytes()).trim();
                if (p.waitFor() != 0) { D.log("broker: overlay " + f + ": idmap2 failed: " + out); continue; }
                t.ownOverlays = new String[] {f.getPath()};
                overlays(t);
                D.log("broker: static overlay " + o.packageName + " on " + t.name + " (" + o.mOverlayTargetName + "), idmap " + idmap);
            } catch (Exception e) { D.log("broker: overlay " + f + ": " + e); }
        }
    }

    /**
     * Native libraries as PackageManagerService installs them (PackageAbiHelperImpl.derivePackageAbi, NativeLibraryHelper):
     * the first ABI of Build.SUPPORTED_64_BIT_ABIS (x86_64, then arm64-v8a through the native bridge) the APK has libraries
     * for, or the one given at install (`pm install --abi`); its lib/ABI/*.so copied into the package's native library dir.
     * That is /data/app-lib/PACKAGE/ISA (as on Android: outside the code dir); box.sh shows it to the app at the same path.
     * Libraries are always extracted: the bionic linkers here cannot map them from inside the APK (extractNativeLibs=false).
     */
    void installNativeLibraries(Pkg k, String abiOverride) throws java.io.IOException {
        List<String> apks = new ArrayList<>(); apks.add(k.p.baseCodePath);
        if (k.p.splitCodePaths != null) apks.addAll(Arrays.asList(k.p.splitCodePaths));   // ABI splits (config.x86_64.apk)
        List<java.util.zip.ZipFile> zips = new ArrayList<>();
        try {
            Map<String, List<java.util.zip.ZipEntry>> libs = new HashMap<>();
            Map<java.util.zip.ZipEntry, java.util.zip.ZipFile> from = new HashMap<>();
            for (String apk : apks) {
                java.util.zip.ZipFile z = new java.util.zip.ZipFile(apk); zips.add(z);
                for (Enumeration<? extends java.util.zip.ZipEntry> e = z.entries(); e.hasMoreElements(); ) {
                    java.util.zip.ZipEntry en = e.nextElement(); String[] n = en.getName().split("/");
                    if (n.length == 3 && n[0].equals("lib") && n[2].endsWith(".so") && !en.isDirectory()) {
                        libs.computeIfAbsent(n[1], x -> new ArrayList<>()).add(en); from.put(en, z);
                    }
                }
            }
            if (libs.isEmpty()) return;
            String abi = null;
            for (String a : abiOverride != null ? new String[] {abiOverride} : Build.SUPPORTED_64_BIT_ABIS)
                if (libs.containsKey(a)) { abi = a; break; }
            if (abi == null) { k.noAbi = true; D.log("broker: " + k.name + " has native code only for " + libs.keySet() + " (supported " + Arrays.toString(Build.SUPPORTED_64_BIT_ABIS) + ")"); return; }
            String isa, root = "/data/app-lib/" + k.name;
            try { isa = (String) Class.forName("dalvik.system.VMRuntime").getMethod("getInstructionSet", String.class).invoke(null, abi); } // not in the SDK jars
            catch (ReflectiveOperationException e) { throw new IllegalStateException(e); }
            File d = new File(root, isa); d.mkdirs();
            long t = System.nanoTime(); int copied = 0;
            for (java.util.zip.ZipEntry en : libs.get(abi)) {
                File o = new File(d, en.getName().substring(en.getName().lastIndexOf('/') + 1));
                if (o.length() == en.getSize() && o.lastModified() >= new File(from.get(en).getName()).lastModified()) continue;
                try (java.io.InputStream in = from.get(en).getInputStream(en)) { Files.copy(in, o.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING); }
                copied++;
            }
            ApplicationInfo ai = k.p.applicationInfo;
            ai.primaryCpuAbi = abi; ai.nativeLibraryRootDir = root; ai.nativeLibraryRootRequiresIsa = true; ai.nativeLibraryDir = d.getPath();
            D.log("broker: " + k.name + " native libraries " + abi + " -> " + d + " (" + libs.get(abi).size() + ", copied " + copied + " in " + D.ms(t) + " ms)");
        } finally { for (java.util.zip.ZipFile z : zips) z.close(); }
    }

    /**
     * Install-time state as PermissionManagerService derives it from the protection level (framework-res manifest):
     * normal -> granted; dangerous (runtime) -> the user's decision (registry); signature -> if the app is signed with
     * the platform certificate (framework-res.apk's: the unchanged AOSP apps of the same build, e.g. DocumentsUI) or
     * defines the permission itself; internal and others -> not granted; unknown permission -> not granted.
     */
    /** DefaultPermissionGrantPolicy's STORAGE_PERMISSIONS and NOTIFICATION_PERMISSIONS (grantDefaultSystemHandlerPermissions:
     *  the packages of the "media" and "downloads" providers). */
    static final Set<String> DEFAULT_GRANTS = new HashSet<>(Arrays.asList(android.Manifest.permission.READ_EXTERNAL_STORAGE,
            android.Manifest.permission.WRITE_EXTERNAL_STORAGE, android.Manifest.permission.ACCESS_MEDIA_LOCATION, android.Manifest.permission.READ_MEDIA_AUDIO,
            android.Manifest.permission.READ_MEDIA_VIDEO, android.Manifest.permission.READ_MEDIA_IMAGES, android.Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED,
            android.Manifest.permission.POST_NOTIFICATIONS));
    /** DefaultPermissionGrantPolicy.STORAGE_PERMISSIONS */
    static final List<String> DEFAULT_GRANTS_STORAGE = List.of(android.Manifest.permission.READ_EXTERNAL_STORAGE,
            android.Manifest.permission.WRITE_EXTERNAL_STORAGE, android.Manifest.permission.ACCESS_MEDIA_LOCATION, android.Manifest.permission.READ_MEDIA_AUDIO,
            android.Manifest.permission.READ_MEDIA_VIDEO, android.Manifest.permission.READ_MEDIA_IMAGES, android.Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED);
    // DefaultPermissionGrantPolicy's groups and what grantDefaultSystemHandlerPermissions gives the contacts and calendar
    // providers (system fixed, or granted: the user may revoke) and the system apps of CATEGORY_APP_CONTACTS/_CALENDAR
    static final List<String> CONTACTS = List.of(android.Manifest.permission.READ_CONTACTS, android.Manifest.permission.WRITE_CONTACTS,
            android.Manifest.permission.GET_ACCOUNTS);
    static final List<String> CALENDAR = List.of(android.Manifest.permission.READ_CALENDAR, android.Manifest.permission.WRITE_CALENDAR);
    static final List<String> CALL_LOG = List.of(android.Manifest.permission.READ_CALL_LOG, android.Manifest.permission.WRITE_CALL_LOG);
    static final List<String> PHONE = List.of(android.Manifest.permission.READ_PHONE_STATE, android.Manifest.permission.CALL_PHONE,
            android.Manifest.permission.READ_CALL_LOG, android.Manifest.permission.WRITE_CALL_LOG, android.Manifest.permission.ADD_VOICEMAIL,
            android.Manifest.permission.USE_SIP, android.Manifest.permission.PROCESS_OUTGOING_CALLS, android.Manifest.permission.ANSWER_PHONE_CALLS);
    @SafeVarargs static Set<String> union(List<String>... groups) {
        Set<String> s = new HashSet<>(); for (List<String> g : groups) s.addAll(g); return s;
    }
    /** DefaultPermissionGrantPolicy's ALWAYS_LOCATION_PERMISSIONS and NEARBY_DEVICES_PERMISSIONS (without ACCESS_LOCAL_NETWORK,
     *  which only comes with the flag access_local_network_permission_enabled) */
    static final List<String> ALWAYS_LOCATION = List.of(android.Manifest.permission.ACCESS_FINE_LOCATION, android.Manifest.permission.ACCESS_COARSE_LOCATION,
            android.Manifest.permission.ACCESS_BACKGROUND_LOCATION);
    static final List<String> NEARBY_DEVICES = List.of(android.Manifest.permission.BLUETOOTH_ADVERTISE, android.Manifest.permission.BLUETOOTH_CONNECT,
            android.Manifest.permission.BLUETOOTH_SCAN, android.Manifest.permission.UWB_RANGING, android.Manifest.permission.NEARBY_WIFI_DEVICES,
            android.Manifest.permission.RANGING);
    static final Map<String, Set<String>> SYSTEM_FIXED = Map.of(
            "contacts-provider", union(CONTACTS, PHONE, CALL_LOG),
            "calendar-provider", union(CALENDAR),
            "companion-devices", union(ALWAYS_LOCATION, NEARBY_DEVICES));
    static final Map<String, Set<String>> SYSTEM_DEFAULT = Map.of(
            "contacts-provider", union(DEFAULT_GRANTS_STORAGE),
            "calendar-provider", union(CONTACTS, DEFAULT_GRANTS_STORAGE),
            "contacts-app", union(CONTACTS, PHONE),
            "calendar-app", union(CALENDAR, CONTACTS, List.of(android.Manifest.permission.POST_NOTIFICATIONS)));
    /** Which of the default handlers above the package is: getDefaultProviderAuthorityPackage(ContactsContract/CalendarContract
     *  .AUTHORITY), getDefaultSystemHandlerActivityPackageForCategory(CATEGORY_APP_CONTACTS/_CALENDAR), the companion device
     *  dialogs (config_companionDeviceManagerPackage); else "". */
    static String defaultHandler(Pkg k) {
        if (k.name.equals(android.content.res.Resources.getSystem().getString(com.android.internal.R.string.config_companionDeviceManagerPackage))) return "companion-devices";
        if (hostsAuthority(k, android.provider.ContactsContract.AUTHORITY)) return "contacts-provider";
        if (hostsAuthority(k, android.provider.CalendarContract.AUTHORITY)) return "calendar-provider";
        for (PackageParser.Activity a : k.p.activities)
            for (PackageParser.ActivityIntentInfo f : a.intents) {
                if (!f.hasAction(android.content.Intent.ACTION_MAIN)) continue;
                if (f.hasCategory(android.content.Intent.CATEGORY_APP_CONTACTS)) return "contacts-app";
                if (f.hasCategory(android.content.Intent.CATEGORY_APP_CALENDAR)) return "calendar-app";
            }
        return "";
    }
    /** getDefaultProviderAuthorityPackage: the package has a provider of one of these authorities. */
    static boolean hostsAuthority(Pkg k, String... auths) {
        for (PackageParser.Provider p : k.p.providers)
            for (String a : p.info.authority.split(";")) if (Arrays.asList(auths).contains(a)) return true;
        return false;
    }
    boolean grantedAtInstall(Pkg k, String perm, Map<String, Boolean> runtime) {
        Integer level = platform.get(perm);
        if (level == null) for (PackageParser.Permission own : k.p.permissions) if (own.info.name.equals(perm)) return true;
        if (level == null) {   // a permission another app defines (PermissionManagerServiceImpl: its definition counts as the platform's)
            Pkg owner = null; PackageParser.Permission def = null;
            for (Pkg o : byName.values()) for (PackageParser.Permission d : o.p.permissions) if (d.info.name.equals(perm)) { owner = o; def = d; }
            if (def == null) return false;
            level = def.info.protectionLevel;
            // shouldGrantPermissionBySignature: signed as the app that defines it
            if ((level & PermissionInfo.PROTECTION_MASK_BASE) == PermissionInfo.PROTECTION_SIGNATURE) return compareSigning(signing(k), signing(owner)) == PackageManager.SIGNATURE_MATCH;
        }
        switch (level & PermissionInfo.PROTECTION_MASK_BASE) {
            case PermissionInfo.PROTECTION_NORMAL: return true;
            case PermissionInfo.PROTECTION_DANGEROUS:
                // FAKE_PACKAGE_SIGNATURE only for microG itself (what the starter's microG setup installs), unless revoked
                if (perm.equals(FAKE_PACKAGE_SIGNATURE)) return isMicrogSigned(k) && !Boolean.FALSE.equals(runtime.get(perm));
                // a permission split from others (PackageParser added it): granted as those (AppIdPermissionPolicy.inheritImplicitPermissionStates)
                if (perm.startsWith("android.permission.BLUETOOTH_") && k.p.implicitPermissions.contains(perm) && !runtime.containsKey(perm)) return true;
                // DefaultPermissionGrantPolicy: the system packages of the "media" and "downloads" providers, system fixed
                if (k.priv && DEFAULT_GRANTS.contains(perm) && hostsAuthority(k, "media", "downloads")) return true;
                // ... of the contacts and calendar providers and the default contacts and calendar apps
                if (k.priv) {
                    if (SYSTEM_FIXED.getOrDefault(defaultHandler(k), Collections.emptySet()).contains(perm)) return true;
                    if (SYSTEM_DEFAULT.getOrDefault(defaultHandler(k), Collections.emptySet()).contains(perm)) return !Boolean.FALSE.equals(runtime.get(perm));
                }
                return Boolean.TRUE.equals(runtime.get(perm));
            case PermissionInfo.PROTECTION_SIGNATURE:   // PermissionManagerServiceImpl.shouldGrantPermissionBySignature
                // LineageOS for microG: microG Services is a privileged app holding INSTALL_LOCATION_PROVIDER, the system's network
                // and fused provider (AhlLocation); here no app is privileged, so microG itself only (isMicrogSigned)
                if (perm.equals(android.Manifest.permission.INSTALL_LOCATION_PROVIDER) && isMicrogSigned(k)) return true;
                if (platformSigner != null && k.p.mSigningDetails.signatures != null
                        && new android.util.ArraySet<>(k.p.mSigningDetails.signatures).equals(new android.util.ArraySet<>(platformSigner.getSignatures())))
                    return true;
                // shouldGrantPermissionByProtectionFlags: privileged permissions for privileged apps on the allowlist only
                if ((level & PermissionInfo.PROTECTION_FLAG_PRIVILEGED) != 0 && k.priv) {
                    if (privapp.getOrDefault(k.name, Collections.emptySet()).contains(perm)) return true;
                    D.log("broker: privileged permission " + perm + " for " + k.name + " not in privapp-permissions allowlist");
                }
                // PROTECTION_FLAG_INSTALLER: the required installer package, here the starter
                // shouldGrantPermissionByProtectionFlags: preinstaller permissions for any system app (DownloadProvider: MANAGE_EXTERNAL_STORAGE)
                if ((level & PermissionInfo.PROTECTION_FLAG_PREINSTALLED) != 0 && k.priv) return true;
                return (level & PermissionInfo.PROTECTION_FLAG_INSTALLER) != 0 && k.priv && k.name.equals(AppConfig.STARTER);
            default: return false;
        }
    }

    /** As PackageParser2's callback in system_server: PackageImpl for every parsed package, no features. */
    static final class ParseCallback implements com.android.internal.pm.pkg.parsing.ParsingPackageUtils.Callback {
        public boolean hasFeature(String f) { return false; }
        public com.android.internal.pm.pkg.parsing.ParsingPackage startParsingPackage(String name, String base, String code,
                android.content.res.TypedArray manifest, boolean isCoreApp) {
            return com.android.internal.pm.parsing.pkg.PackageImpl.forParsing(name, base, code, manifest, isCoreApp, this);
        }
        public Set<String> getHiddenApiWhitelistedApps() { return Collections.emptySet(); }
        public Set<String> getInstallConstraintsAllowlist() { return Collections.emptySet(); }
    }

    /** As PackageManagerService.updateFlags: the user is always unlocked, so match direct-boot aware and unaware. */
    static long updateFlags(long flags) {
        if ((flags & (PackageManager.MATCH_DIRECT_BOOT_UNAWARE | PackageManager.MATCH_DIRECT_BOOT_AWARE)) == 0)
            flags |= PackageManager.MATCH_DIRECT_BOOT_AWARE | PackageManager.MATCH_DIRECT_BOOT_UNAWARE;
        return flags;
    }

    /** Isolated uids count as their owner (PackageManagerService: getIsolatedOwner). */
    Pkg forUid(int uid) {
        Integer owner = Am.ISOLATED_OWNER.get(UserHandle.getAppId(uid));
        return byUid.get(owner != null ? owner : UserHandle.getAppId(uid));
    }
    /** Whether the package is one of the uid's: its own, or for a shared user any package of the shared user
     *  (AppOpsService.checkPackage: getPackageUid of the package). */
    boolean ofUid(int uid, String pkg) {
        Pkg k = forUid(uid);
        if (k == null || pkg == null) return false;
        if (k.name.equals(pkg)) return true;
        Pkg o = byName.get(pkg);
        return o != null && o.uid == k.uid && k.p != null && k.p.mSharedUserId != null;
    }
    /** The permission state of a package: a package of a shared user has the shared user's (SharedUserSetting), which
     *  holds what any of its packages was granted. */
    boolean holds(Pkg k, String perm) {
        if (k.granted.contains(perm)) return true;
        if (k.p == null || k.p.mSharedUserId == null) return false;
        for (Pkg o : byName.values()) if (o != k && o.uid == k.uid && o.granted.contains(perm)) return true;
        return false;
    }

    /** LineageOS isMicrogSigned: microG Services or Companion, signed with exactly microG's certificate. */
    static boolean isMicrogSigned(Pkg k) {
        Signature[] s = k.p.mSigningDetails.signatures;
        return (k.name.equals("com.google.android.gms") || k.name.equals("com.android.vending"))
                && s != null && s.length == 1 && MICROG_SIGNER.equalsIgnoreCase(PackageUtils.computeSha256Digest(s[0].toByteArray()));
    }

    /**
     * lineageos4microg mayFakeSignature with LineageOS' restriction: a package holding FAKE_PACKAGE_SIGNATURE, targeting
     * API 23+, with the "fake-signature" meta-data, is seen with that signature (signatures and signingInfo), and only
     * microG itself (isMicrogSigned) may fake, and only Google's certificate. Nothing else is spoofed.
     */
    static PackageInfo mayFakeSignature(Pkg k, PackageInfo pi) {
        Bundle md = k.p.mAppMetaData;
        if (pi == null || md == null || !k.granted.contains(FAKE_PACKAGE_SIGNATURE) || !isMicrogSigned(k)
                || k.p.applicationInfo.targetSdkVersion <= Build.VERSION_CODES.LOLLIPOP_MR1) return pi;
        String fake = md.getString("fake-signature");
        if (TextUtils.isEmpty(fake)) return pi;
        try {
            Signature sig = new Signature(fake);
            if (!GOOGLE_SIGNER.equalsIgnoreCase(PackageUtils.computeSha256Digest(sig.toByteArray()))) return pi;
            pi.signatures = new Signature[] {sig};
            pi.signingInfo = new SigningInfo(new SigningDetails(pi.signatures, SigningDetails.SignatureSchemeVersion.SIGNING_BLOCK_V3,
                    SigningDetails.toSigningKeys(pi.signatures), null));
        } catch (Exception e) {
            D.log("broker: " + k.name + ": fake-signature not used: " + e);
        }
        return pi;
    }

    public PackageInfo getPackageInfo(String pkg, long flags, int userId) {
        flags = updateFlags(flags);
        Broker.who("package.getPackageInfo");
        Pkg k = byName.get(pkg);
        if (k == null && "android".equals(pkg)) {   // the platform package (framework-res): its permissions, system uid
            PackageInfo i = com.android.internal.pm.parsing.PackageInfoCommonUtils.generate(platformPkg, flags, userId);
            if (i != null && i.applicationInfo != null) i.applicationInfo.uid = android.os.Process.SYSTEM_UID;
            return i;
        }
        if (k == null) return null; // ApplicationPackageManager -> NameNotFoundException
        return packageInfo(k, flags, userId);
    }
    /** PMS.getInstalledPackages: every installed package (no package visibility filtering here; QUERY_ALL_PACKAGES). */
    @Override public void onShellCommand(java.io.FileDescriptor in, java.io.FileDescriptor out, java.io.FileDescriptor err, String[] a,
            android.os.ShellCallback cb, android.os.ResultReceiver rr) {
        new PmShell(this).run(this, in, out, err, a, cb, rr);
    }
    public ParceledListSlice<PackageInfo> getInstalledPackages(long flags, int userId) {
        Broker.who("package.getInstalledPackages");
        List<PackageInfo> l = new ArrayList<>();
        // ComputerEngine.getInstalledPackagesBody: the packages the flags exclude (no PackageInfo for them) are left out
        for (Pkg k : byName.values()) { PackageInfo i = packageInfo(k, flags, userId); if (i != null) l.add(i); }
        return new ParceledListSlice<>(l);
    }
    public ParceledListSlice<ApplicationInfo> getInstalledApplications(long flags, int userId) {
        Broker.who("package.getInstalledApplications");
        List<ApplicationInfo> l = new ArrayList<>();
        for (Pkg k : byName.values()) l.add(PackageParser.generateApplicationInfo(k.p, (int) updateFlags(flags), FrameworkPackageUserState.DEFAULT, userId));
        return new ParceledListSlice<>(l);
    }
    /** PackageInfo with the install times of the package (PackageSetting firstInstallTime/lastUpdateTime). */
    PackageInfo packageInfo(Pkg k, long flags, int userId) {
        PackageInfo pi = mayFakeSignature(k, PackageParser.generatePackageInfo(k.p, null, (int) updateFlags(flags), k.firstInstall, k.lastUpdate, k.granted, FrameworkPackageUserState.DEFAULT, userId));
        if (pi != null && pi.requestedPermissions != null && neverForLocation(k))
            pi.requestedPermissionsFlags[Arrays.asList(pi.requestedPermissions).indexOf(Bluetooth.SCAN)] |= PackageInfo.REQUESTED_PERMISSION_NEVER_FOR_LOCATION;
        return pi;
    }
    final Installs installs = new Installs(this);
    public android.content.pm.IPackageInstaller getPackageInstaller() { return installs; }

    /** PermissionManagerService.getPermissionInfo: a permission of the platform or of an installed app, else null. */
    PermissionInfo permissionInfo(String name, int flags) {
        PermissionInfo i = platformInfo.get(name);
        if (i != null) return installed(new PermissionInfo(i));
        for (Pkg k : byName.values())
            for (PackageParser.Permission own : k.p.permissions)
                if (own.info.name.equals(name)) return installed(PackageParser.generatePermissionInfo(own, flags));
        i = dynamic().get(name);
        return i == null ? null : installed(new PermissionInfo(i));
    }

    /** Dynamic permissions (PermissionService.addPermission, Permission.TYPE_DYNAMIC): added at run time by the app that
     *  declares their <permission-tree>, kept in dynamic-permissions.conf beside packages.conf; they go with the tree's
     *  package (saveConf drops those whose package is gone, as the policy's trimPermissions on its removal). */
    private Map<String, PermissionInfo> dynamic;
    private static final int MAX_PERMISSION_TREE_FOOTPRINT = 32768;
    private synchronized Map<String, PermissionInfo> dynamic() {
        if (dynamic != null) return dynamic;
        dynamic = new LinkedHashMap<>();
        android.os.Parcel in = android.os.Parcel.obtain();
        try {
            byte[] b = Files.readAllBytes(Paths.get(reg, "dynamic-permissions.conf"));
            in.unmarshall(b, 0, b.length); in.setDataPosition(0);
            for (int n = in.readInt(); n > 0; n--) { PermissionInfo i = PermissionInfo.CREATOR.createFromParcel(in); dynamic.put(i.name, i); }
        } catch (java.io.IOException | RuntimeException e) { /* none yet */ }
        finally { in.recycle(); }
        return dynamic;
    }
    private void saveDynamic() throws java.io.IOException {
        android.os.Parcel out = android.os.Parcel.obtain();
        try {
            out.writeInt(dynamic.size());
            for (PermissionInfo i : dynamic.values()) i.writeToParcel(out, 0);
            java.nio.file.Path f = Paths.get(reg, "dynamic-permissions.conf"), t = Paths.get(reg, "dynamic-permissions.conf.tmp");
            Files.write(t, out.marshall());
            Files.move(t, f, java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        } finally { out.recycle(); }
    }
    /** getAndEnforcePermissionTree: the tree whose name the permission's begins with (and a dot) must be the caller's */
    private Pkg permissionTree(String name, int uid) {
        find: for (Pkg k : byName.values())
            if (k.p != null) for (PackageParser.Permission t : k.p.permissions)
                if (t.tree && name.length() > t.info.name.length() && name.startsWith(t.info.name) && name.charAt(t.info.name.length()) == '.') {
                    if (UserHandle.getAppId(k.uid) == UserHandle.getAppId(uid)) return k;
                    break find;
                }
        throw new SecurityException("Calling UID " + uid + " is not allowed to add to or remove from the permission tree");
    }
    private static boolean isStatic(Pkg k, String name) {
        for (PackageParser.Permission p : k.p.permissions) if (!p.tree && p.info.name.equals(name)) return true;
        return false;
    }
    /** PermissionService.addPermission: true if it is new */
    synchronized boolean addPermission(PermissionInfo info) throws java.io.IOException {
        Objects.requireNonNull(info.name, "permissionName cannot be null");
        int uid = android.os.Binder.getCallingUid();
        if (info.labelRes == 0 && info.nonLocalizedLabel == null) throw new SecurityException("Label must be specified in permission");
        Pkg tree = permissionTree(info.name, uid);
        if (UserHandle.getAppId(tree.uid) != android.os.Process.SYSTEM_UID) {   // enforcePermissionTreeSize: all of the tree's app
            int size = info.calculateFootprint();
            for (PackageParser.Permission p : tree.p.permissions) if (!p.tree) size += p.info.calculateFootprint();
            for (PermissionInfo p : dynamic().values()) if (tree.name.equals(p.packageName)) size += p.calculateFootprint();
            if (size > MAX_PERMISSION_TREE_FOOTPRINT) throw new SecurityException("Permission tree size cap exceeded");
        }
        if (platformInfo.containsKey(info.name) || byName.values().stream().anyMatch(k -> k.p != null && isStatic(k, info.name)))
            throw new SecurityException("Not allowed to modify non-dynamic permission " + info.name);
        PermissionInfo i = new PermissionInfo(info);
        i.packageName = tree.name;
        i.protectionLevel = PermissionInfo.fixProtectionLevel(i.protectionLevel);
        boolean added = dynamic().put(i.name, i) == null;
        saveDynamic();
        return added;
    }
    /** PermissionService.removePermission */
    synchronized void removePermission(String name) throws java.io.IOException {
        permissionTree(name, android.os.Binder.getCallingUid());
        if (platformInfo.containsKey(name) || byName.values().stream().anyMatch(k -> k.p != null && isStatic(k, name)))
            throw new SecurityException("Not allowed to modify non-dynamic permission " + name);
        if (dynamic().remove(name) != null) saveDynamic();
    }
    /** PermissionService.generatePermissionInfo: every registered permission is installed. */
    static PermissionInfo installed(PermissionInfo i) { if (i != null) i.flags |= PermissionInfo.FLAG_INSTALLED; return i; }
    /** PermissionService.queryPermissionsByGroup: platform and app-defined permissions whose group is that one (null:
     *  permissions without a group). */
    List<PermissionInfo> permissionsByGroup(String group, int flags) {
        List<PermissionInfo> l = new ArrayList<>();
        for (PermissionInfo i : platformInfo.values()) if (Objects.equals(i.group, group)) l.add(installed(new PermissionInfo(i)));
        for (Pkg k : byName.values())
            for (PackageParser.Permission own : k.p.permissions)
                if (Objects.equals(own.info.group, group)) l.add(installed(PackageParser.generatePermissionInfo(own, flags)));
        for (PermissionInfo i : dynamic().values()) if (Objects.equals(i.group, group)) l.add(installed(new PermissionInfo(i)));
        return l;
    }
    /** PermissionService.getAllPermissionGroups: the platform's and the installed apps' groups. */
    List<android.content.pm.PermissionGroupInfo> allPermissionGroups(int flags) {
        List<android.content.pm.PermissionGroupInfo> l = new ArrayList<>();
        for (String g : platformGroups.keySet()) l.add(permissionGroupInfo(g, flags));
        for (Pkg k : byName.values())
            for (PackageParser.PermissionGroup own : k.p.permissionGroups) l.add(PackageParser.generatePermissionGroupInfo(own, flags));
        return l;
    }
    /** PermissionManagerService.getPermissionGroupInfo (PackageInfoUtils.generatePermissionGroupInfo) for the platform's groups
     *  and those of installed apps; else null. */
    android.content.pm.PermissionGroupInfo permissionGroupInfo(String name, int flags) {
        com.android.internal.pm.pkg.component.ParsedPermissionGroup g = platformGroups.get(name);
        if (g != null) {
            android.content.pm.PermissionGroupInfo i = new android.content.pm.PermissionGroupInfo(g.getRequestDetailRes(),
                    g.getBackgroundRequestRes(), g.getBackgroundRequestDetailRes());
            i.name = g.getName(); i.packageName = g.getPackageName(); i.labelRes = g.getLabelRes();
            i.nonLocalizedLabel = g.getNonLocalizedLabel(); i.icon = g.getIcon(); i.banner = g.getBanner(); i.logo = g.getLogo();
            i.descriptionRes = g.getDescriptionRes(); i.priority = g.getPriority(); i.requestRes = g.getRequestRes(); i.flags = g.getFlags();
            return i;
        }
        for (Pkg k : byName.values())
            for (PackageParser.PermissionGroup own : k.p.permissionGroups)
                if (own.info.name.equals(name)) return PackageParser.generatePermissionGroupInfo(own, flags);
        return null;
    }
    public int getPackageUid(String pkg, long flags, int userId) {
        Pkg k = byName.get(pkg);
        if (k == null && "android".equals(pkg)) return UserHandle.getUid(userId, android.os.Process.SYSTEM_UID);   // the platform package (framework-res)
        if (k != null && (flags & PackageManager.MATCH_SYSTEM_ONLY) != 0 && !k.priv) return -1;   // ComputerEngine: MATCH_SYSTEM_ONLY, system apps only
        return k == null ? -1 : UserHandle.getUid(userId, k.uid);
    }
    public ApplicationInfo getApplicationInfo(String pkg, long flags, int userId) {
        flags = updateFlags(flags);
        Broker.who("package.getApplicationInfo");
        Pkg k = byName.get(pkg);
        if (k == null && "android".equals(pkg)) {   // the platform package: labels of its permission groups
            ApplicationInfo p = com.android.internal.pm.parsing.PackageInfoCommonUtils.generate(platformPkg, 0, userId).applicationInfo;
            p.uid = android.os.Process.SYSTEM_UID;
            p.overlayPaths = overlayPaths(null);   // PMS.applyUpdatedSystemOverlayPaths
            p.sourceDir = p.publicSourceDir = "/system/framework/framework-res.apk";
            return p;
        }
        return k == null ? null : PackageParser.generateApplicationInfo(k.p, (int) flags, FrameworkPackageUserState.DEFAULT, userId);
    }
    public ActivityInfo getActivityInfo(ComponentName cn, long flags, int userId) {
        flags = updateFlags(flags);
        Broker.who("package.getActivityInfo");
        Pkg k = byName.get(cn.getPackageName());
        if (k != null) for (PackageParser.Activity a : k.p.activities)
            if (a.className.equals(cn.getClassName())) return PackageParser.generateActivityInfo(a, (int) flags, FrameworkPackageUserState.DEFAULT, userId);
        return null;
    }
    // the other component kinds as PackageManagerService.getReceiverInfo/getServiceInfo/getProviderInfo (same flags)
    public ActivityInfo getReceiverInfo(ComponentName cn, long flags, int userId) {
        flags = updateFlags(flags);
        Broker.who("package.getReceiverInfo");
        Pkg k = byName.get(cn.getPackageName());
        if (k != null) for (PackageParser.Activity a : k.p.receivers)
            if (a.className.equals(cn.getClassName())) return PackageParser.generateActivityInfo(a, (int) flags, FrameworkPackageUserState.DEFAULT, userId);
        return null;
    }
    public android.content.pm.InstrumentationInfo getInstrumentationInfoAsUser(ComponentName c, int flags, int userId) { return Instrument.info(c, flags); }
    public android.content.pm.ServiceInfo getServiceInfo(ComponentName cn, long flags, int userId) {
        flags = updateFlags(flags);
        Broker.who("package.getServiceInfo");
        Pkg k = byName.get(cn.getPackageName());
        if (k != null) for (PackageParser.Service x : k.p.services)
            if (x.className.equals(cn.getClassName())) return PackageParser.generateServiceInfo(x, (int) flags, FrameworkPackageUserState.DEFAULT, userId);
        if (k == null && "android".equals(cn.getPackageName()))   // the platform package's services (framework-res: system jobs, Jobs)
            for (com.android.internal.pm.pkg.component.ParsedService x : platformPkg.getServices())
                if (x.getClassName().equals(cn.getClassName())) {
                    android.content.pm.ServiceInfo si = new android.content.pm.ServiceInfo();
                    si.packageName = "android"; si.name = x.getClassName(); si.permission = x.getPermission(); si.exported = x.isExported();
                    si.applicationInfo = getApplicationInfo("android", flags, userId);
                    return si;
                }
        return null;
    }
    public android.content.pm.ProviderInfo getProviderInfo(ComponentName cn, long flags, int userId) {
        flags = updateFlags(flags);
        Broker.who("package.getProviderInfo");
        Pkg k = byName.get(cn.getPackageName());
        if (k != null) for (PackageParser.Provider x : k.p.providers)
            if (x.className.equals(cn.getClassName())) return PackageParser.generateProviderInfo(x, (int) flags, FrameworkPackageUserState.DEFAULT, userId);
        return null;
    }
    /** android:enabled with the package's own setting (setComponentEnabledSetting), as PackageUserState.isEnabled. */
    boolean enabled(PackageParser.Provider x) { return enabled(x.info); }
    /** PackageUserStateUtils.isEnabled: the app's setting (setApplicationEnabledSetting) first, then the component's, else
     *  android:enabled of both */
    boolean enabled(android.content.pm.ComponentInfo c) {
        switch (appEnabledStates.getOrDefault(c.packageName, PackageManager.COMPONENT_ENABLED_STATE_DEFAULT)) {
            case PackageManager.COMPONENT_ENABLED_STATE_DISABLED: case PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER:
            case PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED: return false;
            case PackageManager.COMPONENT_ENABLED_STATE_DEFAULT: if (!c.applicationInfo.enabled) return false; break;
            default: break;
        }
        int st = enabledStates.getOrDefault(new ComponentName(c.packageName, c.name), PackageManager.COMPONENT_ENABLED_STATE_DEFAULT);
        return st == PackageManager.COMPONENT_ENABLED_STATE_ENABLED || (st == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT && c.enabled);
    }
    /** PackageStateUtils.isMatch for queries: a disabled component only with MATCH_DISABLED_COMPONENTS */
    boolean matches(ResolveInfo r, long flags) {
        return (flags & PackageManager.MATCH_DISABLED_COMPONENTS) != 0 || enabled(r.getComponentInfo());
    }
    /** As ComponentResolver.queryProvider: the provider whose android:authorities list contains the authority. */
    public android.content.pm.ProviderInfo resolveContentProvider(String auth, long flags, int userId) {
        flags = updateFlags(flags);
        Broker.who("package.resolveContentProvider");
        for (Pkg k : byName.values()) for (PackageParser.Provider x : k.p.providers)
            if (x.info.authority != null && enabled(x) && java.util.Arrays.asList(x.info.authority.split(";")).contains(auth))
                return PackageParser.generateProviderInfo(x, (int) flags, FrameworkPackageUserState.DEFAULT, userId);
        return null;
    }
    /** As ActivityManagerService.generateApplicationProvidersLocked (queryContentProviders by process name and uid): the
     *  providers that run in process proc of the package and of the other packages of its shared user. */
    java.util.List<android.content.pm.ProviderInfo> providersFor(Pkg k, String proc) {
        java.util.List<android.content.pm.ProviderInfo> l = new java.util.ArrayList<>();
        java.util.List<PackageParser.Provider> all = new java.util.ArrayList<>(k.p.providers);
        if (k.p.mSharedUserId != null) for (Pkg o : byName.values()) if (o != k && o.uid == k.uid && o.p != null) all.addAll(o.p.providers);
        for (PackageParser.Provider x : all) {
            if (!enabled(x)) continue;   // AMS generateApplicationProvidersLocked: enabled components only
            android.content.pm.ProviderInfo pi = PackageParser.generateProviderInfo(x,
                    (int) updateFlags(PackageManager.GET_SHARED_LIBRARY_FILES | PackageManager.GET_URI_PERMISSION_PATTERNS),
                    FrameworkPackageUserState.DEFAULT, 0);
            if (pi != null && proc.equals(pi.processName != null ? pi.processName : pi.packageName)) l.add(pi);
        }
        return l;
    }
    public String[] getPackagesForUid(int uid) {
        // the packages of a shared user too (android.uid.system: the platform and Telecom; android.uid.phone; android.uid.shared)
        int app = UserHandle.getAppId(uid);
        List<String> l = new ArrayList<>();
        if (app == android.os.Process.SYSTEM_UID) l.add("android");
        Pkg k = forUid(uid);
        if (k != null) l.add(k.name);
        if (app < android.os.Process.FIRST_APPLICATION_UID || k != null && k.p != null && k.p.mSharedUserId != null)
            for (Pkg o : byName.values()) if (o.uid == app && o != k) l.add(o.name);
        return l.isEmpty() ? null : l.toArray(new String[0]);
    }
    public String getNameForUid(int uid) { Pkg k = forUid(uid); return k == null ? null : k.name; }
    public String getSdkSandboxPackageName() { return null; } // no SDK sandbox package installed
    /** PMS: the package holding the permission controller role; AOSP's PermissionController (AHL plan) by its AOSP name */
    public String getPermissionControllerPackageName() { return "com.android.permissioncontroller"; }
    /** PMS: no instant apps are installed here (every package is a full app) */
    public boolean isInstantApp(String pkg, int userId) { return false; }
    /** As PMS for packages without a recorded installer (preinstalled / installed by the shell): null; unknown package:
     *  IllegalArgumentException. */
    /** ComputerEngine.getPackageGids: PermissionService.getGidsForUid of an installed package (SystemConfig's global gids
     *  and those of each permission it holds, etc/permissions); null for an unknown one */
    public int[] getPackageGids(String pkg, long flags, int userId) {
        Pkg k = byName.get(pkg);
        if (k == null || k.p == null) return null;
        com.android.server.SystemConfig sc = com.android.server.SystemConfig.getInstance();
        android.util.IntArray gids = android.util.IntArray.wrap(sc.getGlobalGids().clone());
        int uid = UserHandle.getUid(userId, k.uid);
        for (Map.Entry<String, com.android.server.SystemConfig.PermissionEntry> e : sc.getPermissions().entrySet()) {
            int[] g = e.getValue().gids;
            if (g == null || g.length == 0 || Am.checkComponentPermission(e.getKey(), -1, uid, 0, -1, true) != PackageManager.PERMISSION_GRANTED) continue;
            for (int x : g) gids.add(e.getValue().perUser ? UserHandle.getUid(userId, x) : x);
        }
        return gids.toArray();
    }
    /** ResolveIntentHelper.getLaunchIntentSenderForPackage: the caller's own package; the package's info activity, else its
     *  launcher activity (no component if none: sending fails), as an immutable activity PendingIntent of the caller */
    public android.content.IntentSender getLaunchIntentSenderForPackage(String pkg, String callingPkg, String featureId, int userId) throws android.os.RemoteException {
        Objects.requireNonNull(pkg);
        int uid = android.os.Binder.getCallingUid();
        if (!UserHandle.isSameApp(uid, getPackageUid(callingPkg, 0, userId)))
            throw new SecurityException("getLaunchIntentSenderForPackage() from calling uid: " + uid + " does not own package: " + callingPkg);
        Intent i = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_INFO).setPackage(pkg);
        List<ResolveInfo> l = query(i, null, 0, userId);
        if (l.isEmpty()) { i.removeCategory(Intent.CATEGORY_INFO); i.addCategory(Intent.CATEGORY_LAUNCHER); l = query(i, null, 0, userId); }
        Intent out = new Intent(i).setFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (!l.isEmpty()) { out.setPackage(null); out.setClassName(l.get(0).activityInfo.packageName, l.get(0).activityInfo.name); }
        return new android.content.IntentSender(((android.app.IActivityManager) Broker.SERVICES.get("activity")).getIntentSenderWithFeature(
                android.app.ActivityManager.INTENT_SENDER_ACTIVITY, callingPkg, featureId, null, null, 1, new Intent[] {out}, null,
                android.app.PendingIntent.FLAG_IMMUTABLE, null, userId));
    }
    /** ComputerEngine: no package is renamed here (no original-package), so every name stays */
    public String[] canonicalToCurrentPackageNames(String[] names) { return names.clone(); }
    public String[] currentToCanonicalPackageNames(String[] names) { return names.clone(); }
    /** PackageManagerService with HIDE_EPHEMERAL_APIS (true in AOSP): no instant app cookies */
    public byte[] getInstantAppCookie(String pkg, int userId) { return null; }
    public boolean setInstantAppCookie(String pkg, byte[] cookie, int userId) { return true; }
    /** PreferredActivityHelper.getPreferredActivities: every entry, or a package's "always" choices */
    public int getPreferredActivities(List<android.content.IntentFilter> filters, List<ComponentName> activities, String pkg) {
        int n = 0;
        synchronized (preferred) {
            for (Preferred.P p : preferred.list) {
                if (pkg != null && !(p.activity.getPackageName().equals(pkg) && p.always)) continue;
                if (filters != null) filters.add(new android.content.IntentFilter(p.filter));
                if (activities != null) activities.add(p.activity);
                n++;
            }
        }
        return n;
    }
    /** PackageArchiver.isAppArchivable: not for system apps; else the installer of record must handle unarchival
     *  (ACTION_UNARCHIVE_PACKAGE receiver) and the app have a launcher activity */
    public boolean isAppArchivable(String pkg, UserHandle user) {
        Objects.requireNonNull(pkg); Objects.requireNonNull(user);
        Pkg k = byName.get(pkg);
        if (k == null || k.p == null) throw new android.os.ParcelableException(new PackageManager.NameNotFoundException("Package " + pkg + " not found."));
        if ((k.p.applicationInfo.flags & (ApplicationInfo.FLAG_SYSTEM | ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0) return false;
        if (k.installer == null || !byName.containsKey(k.installer)) return false;
        if (android.os.Binder.getCallingUid() != android.os.Process.SHELL_UID
                && queryReceivers(new Intent(Intent.ACTION_UNARCHIVE_PACKAGE).setPackage(k.installer), null, 0, user.getIdentifier()).isEmpty()) return false;
        return !query(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(pkg), null, 0, user.getIdentifier()).isEmpty();
    }
    /** PMS.setApplicationCategoryHint: the caller's own package must be the target's installer of record; the hint
     *  overrides the manifest's category (CATEGORY_UNDEFINED: no override) and is kept */
    public void setApplicationCategoryHint(String pkg, int hint, String callerPkg) {
        int uid = android.os.Binder.getCallingUid();
        if (getPackageUid(callerPkg, 0, UserHandle.getUserId(uid)) != uid) throw new SecurityException("Package " + callerPkg + " does not belong to " + uid);
        Pkg k = byName.get(pkg);
        if (k == null || k.p == null) throw new IllegalArgumentException("Unknown target package " + pkg);
        if (!Objects.equals(callerPkg, k.installer)) throw new IllegalArgumentException("Calling package " + callerPkg + " is not installer for " + pkg);
        synchronized (this) {
            if (k.category == hint) return;
            k.category = hint;
            k.p.applicationInfo.category = hint != ApplicationInfo.CATEGORY_UNDEFINED ? hint : k.manifestCategory;
            try { saveConf(); } catch (java.io.IOException e) { D.log("broker: packages.conf not written: " + e); }
        }
    }
    /** PMS.setInstallerPackageName: the caller must share its certificate with the new installer and with the old one;
     *  without an old one it needs INSTALL_PACKAGES (targetSdk above Q: SecurityException, else nothing happens,
     *  THROW_EXCEPTION_ON_REQUIRE_INSTALL_PACKAGES_TO_ADD_INSTALLER_PACKAGE) */
    public void setInstallerPackageName(String target, String installer) {
        int uid = android.os.Binder.getCallingUid();
        Pkg k = byName.get(target);
        if (k == null || k.p == null) throw new IllegalArgumentException("Unknown target package: " + target);
        Pkg inst = installer == null ? null : byName.get(installer);
        if (installer != null && (inst == null || inst.p == null)) throw new IllegalArgumentException("Unknown installer package: " + installer);
        int app = UserHandle.getAppId(uid);
        Pkg caller = forUid(uid);
        // the system and the shell (com.android.shell) carry the platform certificate
        SigningDetails mine = app == android.os.Process.SYSTEM_UID || app == android.os.Process.SHELL_UID ? platformSigner : caller == null ? null : signing(caller);
        if (mine == null) throw new SecurityException("Unknown calling UID: " + uid);
        if (inst != null && compareSigning(mine, signing(inst)) != PackageManager.SIGNATURE_MATCH)
            throw new SecurityException("Caller does not have same cert as new installer package " + installer);
        Pkg old = k.installer == null ? null : byName.get(k.installer);
        if (old != null && old.p != null) {
            if (compareSigning(mine, signing(old)) != PackageManager.SIGNATURE_MATCH)
                throw new SecurityException("Caller does not have same cert as old installer package " + k.installer);
        } else if (Am.checkComponentPermission(android.Manifest.permission.INSTALL_PACKAGES, android.os.Binder.getCallingPid(), uid, 0, -1, true) != PackageManager.PERMISSION_GRANTED) {
            if (caller != null && caller.p.applicationInfo.targetSdkVersion > android.os.Build.VERSION_CODES.Q)
                throw new SecurityException("Neither user " + uid + " nor current process has " + android.Manifest.permission.INSTALL_PACKAGES);
            return;
        }
        synchronized (this) {
            k.installer = installer;
            try { saveConf(); } catch (java.io.IOException e) { D.log("broker: packages.conf not written: " + e); }
        }
    }
    /** PMS.getArchivedPackageInternal for a package that is installed (none is archived here): what reinstalling it needs
     *  to keep its data, and its launcher activities; null for an unknown one */
    public android.content.pm.ArchivedPackageParcel getArchivedPackage(String pkg, int userId) {
        Objects.requireNonNull(pkg);
        ((Am.Ams) Broker.SERVICES.get("activity")).handleIncomingUser(android.os.Binder.getCallingPid(), android.os.Binder.getCallingUid(), userId, true, true, "getArchivedPackage", null);
        Pkg k = byName.get(pkg);
        if (k == null || k.p == null) return null;
        ApplicationInfo ai = k.p.applicationInfo;
        android.content.pm.ArchivedPackageParcel a = new android.content.pm.ArchivedPackageParcel();
        a.packageName = pkg;
        a.signingDetails = signing(k);
        a.versionCodeMajor = k.p.mVersionCodeMajor;
        a.versionCode = k.p.mVersionCode;
        a.targetSdkVersion = ai.targetSdkVersion;
        a.defaultToDeviceProtectedStorage = String.valueOf((ai.privateFlags & ApplicationInfo.PRIVATE_FLAG_DEFAULT_TO_DEVICE_PROTECTED_STORAGE) != 0);
        a.requestLegacyExternalStorage = String.valueOf((ai.privateFlags & ApplicationInfo.PRIVATE_FLAG_REQUEST_LEGACY_EXTERNAL_STORAGE) != 0);
        a.userDataFragile = String.valueOf((ai.privateFlags & ApplicationInfo.PRIVATE_FLAG_HAS_FRAGILE_USER_DATA) != 0);
        android.content.Context c;
        try { c = D.systemContext(); } catch (Throwable e) { throw new IllegalStateException(e); }
        a.archivedActivities = com.android.server.pm.AhlArchive.activities(c, pkg, android.os.UserHandle.of(userId));
        return a;
    }
    public String getInstallerPackageName(String pkg) {
        Pkg k = byName.get(pkg);
        if (k == null) throw new IllegalArgumentException("Unknown package: " + pkg);
        return k.installer;
    }
    public android.content.pm.InstallSourceInfo getInstallSourceInfo(String pkg, int userId) {
        Pkg k = byName.get(pkg);
        if (k == null) throw new IllegalArgumentException("Unknown package: " + pkg);
        return new android.content.pm.InstallSourceInfo(k.installer, null, null, k.installer);
    }
    /** The shell (uid 2000, package com.android.shell) holds the permissions its manifest requests
     *  (frameworks/base/packages/Shell/AndroidManifest.xml, platform-signed): broker/shell-permissions.txt, read on first use. */
    private static Set<String> shellPermissions;
    static synchronized boolean shellHolds(String p) {
        if (shellPermissions == null) {
            Set<String> s = new HashSet<>();
            for (String e : System.getProperty("java.class.path", "").split(":"))
                if (e.endsWith("/broker.dex")) try {
                    for (String l : Files.readAllLines(Paths.get(e.substring(0, e.length() - "broker.dex".length()) + "shell-permissions.txt")))
                        if (!l.isEmpty() && !l.startsWith("#")) s.add(l);
                } catch (java.io.IOException x) { D.log("broker: shell permissions: " + x); }
            shellPermissions = s;
        }
        return shellPermissions.contains(p);
    }
    /** System features (PackageManagerService: from /system/etc/permissions): a touchscreen as the configuration says
     *  (Am.config: TOUCHSCREEN_FINGER; apps are made for touch, the desktop's pointer comes as mouse events) and faketouch,
     *  as handheld_core_hardware.xml, multitouch with a touch seat (VLC takes a device without a touchscreen for a TV), an
     *  external camera (Camera), Vulkan as the driver meets it, the WebView if a provider is installed. */
    android.util.ArrayMap<String, android.content.pm.FeatureInfo> systemFeatures() {
        android.util.ArrayMap<String, android.content.pm.FeatureInfo> f = new android.util.ArrayMap<>(Camera.systemFeatures());
        HostHardware.done();
        Sensors.systemFeatures(f);
        if (HostHardware.wifi) Sensors.feature(f, PackageManager.FEATURE_WIFI);   // as a device without Wi-Fi: no WifiManager then
        if (HostHardware.bluetooth) Sensors.feature(f, PackageManager.FEATURE_BLUETOOTH);
        if (HostHardware.bluetoothLe) Sensors.feature(f, PackageManager.FEATURE_BLUETOOTH_LE);
        if (HostHardware.modemText != null) Telephony.features(f);
        if (HostHardware.nfc) Sensors.feature(f, PackageManager.FEATURE_NFC);
        if (HostHardware.fingerprint()) Sensors.feature(f, PackageManager.FEATURE_FINGERPRINT);
        if (HostHardware.location) for (String n : new String[] {PackageManager.FEATURE_LOCATION, PackageManager.FEATURE_LOCATION_NETWORK}) Sensors.feature(f, n);
        Sensors.feature(f, PackageManager.FEATURE_AUDIO_OUTPUT);   // the sound server's, or none (output dropped, as muted)
        if (System.getenv("AHL_PULSE") != null) {
            Sensors.feature(f, PackageManager.FEATURE_MICROPHONE);   // the sound server's sources
            Sensors.feature(f, PackageManager.FEATURE_TELECOM);      // CDD 7.4.1.2: microphone and audio output, so VoIP calls through Telecom (TelecomLoader)
        }
        Sensors.feature(f, PackageManager.FEATURE_MIDI);   // MidiService (ahl.Midi)
        Sensors.feature(f, PackageManager.FEATURE_APP_WIDGETS);   // AppWidgetService (ahl.AppWidgets) with the starter app as host
        Sensors.feature(f, PackageManager.FEATURE_INPUT_METHODS);   // InputMethodManagerService (ahl.InputMethods): installable input methods
        // handheld_core_hardware.xml: autofill and credentials; AOSP's services (Broker: "autofill", "credential"), the providers are apps
        for (String n : new String[] {PackageManager.FEATURE_AUTOFILL, PackageManager.FEATURE_CREDENTIALS}) Sensors.feature(f, n);
        Sensors.feature(f, PackageManager.FEATURE_COMPANION_DEVICE_SETUP);   // handheld_core_hardware.xml: CompanionDeviceManagerService (Broker)
        // pc_core_hardware.xml: both orientations (a desktop window can be either); no home_screen: there is no Android home screen
        for (String n : new String[] {PackageManager.FEATURE_SCREEN_PORTRAIT, PackageManager.FEATURE_SCREEN_LANDSCAPE}) Sensors.feature(f, n);
        for (String n : new String[] {PackageManager.FEATURE_TOUCHSCREEN, PackageManager.FEATURE_FAKETOUCH}) {
            android.content.pm.FeatureInfo fi = new android.content.pm.FeatureInfo(); fi.name = n; f.put(n, fi);
        }
        // a seat with touch: Wayland touch tracks every point on its own (android.hardware.touchscreen.multitouch.distinct.xml)
        if (HostHardware.touch)
            for (String n : new String[] {PackageManager.FEATURE_TOUCHSCREEN_MULTITOUCH, PackageManager.FEATURE_TOUCHSCREEN_MULTITOUCH_DISTINCT}) Sensors.feature(f, n);
        // android.hardware.vulkan.level-N.xml, .version-1_X.xml, .compute-0.xml as the device's Vulkan driver meets them: of
        // its best device, the version with patch 0; a device below level 0 (no ETC2) declares none of them
        int[] vk = HostHardware.vulkan;
        if (vk != null && vk[0] >= 0) {
            versioned(f, PackageManager.FEATURE_VULKAN_HARDWARE_LEVEL, vk[0]);
            int v = vk[2] & ~0xfff;
            versioned(f, PackageManager.FEATURE_VULKAN_HARDWARE_VERSION, v == 0x400000 ? 0x400003 : v);   // 1.0 is declared as 1.0.3
            if (vk[1] >= 0) versioned(f, PackageManager.FEATURE_VULKAN_HARDWARE_COMPUTE, vk[1]);
        }
        if (byName.containsKey(Services.WebViewUpdate.PROVIDER)) {
            android.content.pm.FeatureInfo fi = new android.content.pm.FeatureInfo(); fi.name = PackageManager.FEATURE_WEBVIEW;
            f.put(fi.name, fi);
        }
        return f;
    }
    private static void versioned(Map<String, android.content.pm.FeatureInfo> f, String name, int version) {
        android.content.pm.FeatureInfo fi = new android.content.pm.FeatureInfo(); fi.name = name; fi.version = version; f.put(name, fi);
    }
    /** As PMS: the features, then one FeatureInfo with the GLES version (ro.opengles.version). */
    public ParceledListSlice<android.content.pm.FeatureInfo> getSystemAvailableFeatures() {
        java.util.List<android.content.pm.FeatureInfo> l = new java.util.ArrayList<>(systemFeatures().values());
        android.content.pm.FeatureInfo gl = new android.content.pm.FeatureInfo();
        gl.reqGlEsVersion = android.os.SystemProperties.getInt("ro.opengles.version", android.content.pm.FeatureInfo.GL_ES_VERSION_UNDEFINED);
        l.add(gl);
        return new ParceledListSlice<>(l);
    }
    public String[] getSystemSharedLibraryNames() { return SharedLibs.all().keySet().toArray(new String[0]); }
    public Map<String, String> getSystemSharedLibraryNamesAndPaths() {
        Map<String, String> m = new HashMap<>();
        for (android.content.pm.SharedLibraryInfo i : SharedLibs.all().values()) m.put(i.getName(), i.getPath());
        return m;
    }
    public ParceledListSlice getSharedLibraries(String pkg, long flags, int userId) { return new ParceledListSlice<>(SharedLibs.withDependents(byName.values())); }
    public ParceledListSlice getDeclaredSharedLibraries(String pkg, long flags, int userId) { return ParceledListSlice.emptyList(); }   // packages declare none here
    /** PackageManagerService.hasSystemFeature: present, with at least that version */
    public boolean hasSystemFeature(String name, int version) {
        android.content.pm.FeatureInfo fi = systemFeatures().get(name);
        return fi != null && fi.version >= version;
    }
    public void notifyPackageUse(String pkg, int reason) {}

    // The rest of IPackageManager as PMS answers it (IPackageManagerImpl, ComputerEngine): mostly the holders of a system
    // permission; for an app its own package (enforceOwnerRights).
    private static boolean holds(String p) { return Broker.context.checkCallingOrSelfPermission(p) == PackageManager.PERMISSION_GRANTED; }
    private static void enforce(String p, String msg) { Broker.context.enforceCallingOrSelfPermission(p, msg); }
    /** PMS.enforceOwnerRights: the system, or the uid of the package itself */
    private Pkg owner(String pkg) {
        int uid = android.os.Binder.getCallingUid();
        Pkg k = byName.get(pkg);
        if (UserHandle.getAppId(uid) == android.os.Process.SYSTEM_UID) return k;
        Pkg me = forUid(uid);
        if (me == null || !me.name.equals(pkg)) throw new SecurityException("Calling uid " + uid + " does not own package " + pkg);
        return me;
    }
    /** PackageArchiver.getArchivedAppIcon: the icon of an archived package; none is archived here, so null */
    public android.graphics.Bitmap getArchivedAppIcon(String pkg, UserHandle user, String callingPkg) {
        Objects.requireNonNull(pkg); Objects.requireNonNull(user);
        return null;
    }
    /** PMS.requestChecksumsInternal: the files' checksums from ApkChecksums (com.android.server.pm.AhlChecksums) */
    public void requestPackageChecksums(String pkg, boolean includeSplits, int optional, int required, List trustedInstallers,
            android.content.pm.IOnChecksumsReadyListener listener, int userId) {
        Objects.requireNonNull(pkg); Objects.requireNonNull(listener);
        ApplicationInfo ai = getApplicationInfo(pkg, 0, userId);
        if (ai == null) throw new android.os.ParcelableException(new PackageManager.NameNotFoundException(pkg));
        android.content.Context c;
        try { c = D.systemContext(); } catch (Throwable e) { throw new IllegalStateException(e); }
        com.android.server.pm.AhlChecksums.request(c, ai, getInstallSourceInfo(pkg, userId), includeSplits, optional, required, trustedInstallers, listener);
    }
    /** PMS.setSplashScreenTheme: the caller's own package; kept for its next start (ActivityStarter asks getSplashScreenTheme) */
    final Map<String, String> splashThemes = new java.util.concurrent.ConcurrentHashMap<>();
    public void setSplashScreenTheme(String pkg, String themeId, int userId) {
        RuntimePermissions.user(userId);
        if (owner(pkg) == null) return;
        if (themeId == null) splashThemes.remove(pkg); else splashThemes.put(pkg, themeId);
    }
    public String getSplashScreenTheme(String pkg, int userId) { RuntimePermissions.user(userId); owner(pkg); return splashThemes.get(pkg); }
    /** ComputerEngine.isPackageAvailable: installed for the user (not hidden, none is here) */
    public boolean isPackageAvailable(String pkg, int userId) {
        if (userId != 0) return false;
        Pkg k = byName.get(pkg);
        return k != null && k.p != null;
    }
    /** PMS: only package verification agents (PACKAGE_VERIFICATION_AGENT); there is no verifier here, so no pending
     *  verification the ids could name */
    public void extendVerificationTimeout(int id, int codeAtTimeout, long delay) {
        if (id >= 0) enforce(android.Manifest.permission.PACKAGE_VERIFICATION_AGENT, "Only package verification agents can extend verification timeouts");
    }
    public void verifyPendingInstall(int id, int code) {
        if (id >= 0) enforce(android.Manifest.permission.PACKAGE_VERIFICATION_AGENT, "Only package verification agents can verify applications");
    }
    /** MIME groups (PMS.setMimeGroup/getMimeGroup): the groups the package's intent filters declare; setting one gives
     *  those filters its types (IntentFilter's dynamic data types), as PackageSetting.mimeGroups. In memory. */
    private final Map<String, Map<String, Set<String>>> mimeGroups = new HashMap<>();
    private static List<android.content.IntentFilter> filters(Pkg k) {
        List<android.content.IntentFilter> l = new ArrayList<>();
        for (List<? extends PackageParser.Component<? extends PackageParser.IntentInfo>> cs : List.of(k.p.activities, k.p.receivers, k.p.services, k.p.providers))
            for (PackageParser.Component<? extends PackageParser.IntentInfo> c : cs) l.addAll(c.intents);
        return l;
    }
    /** PackageParser does not read android:mimeGroup; as for the properties, the current parser's filters give their
     *  groups to PackageParser's ones (component by component, filter by filter), on first use */
    private synchronized Map<String, Set<String>> mimeGroups(Pkg k) {
        Map<String, Set<String>> m = mimeGroups.get(k.name);
        if (m != null) return m;
        m = new HashMap<>();
        long id = android.os.Binder.clearCallingIdentity();
        try {
            android.content.pm.parsing.result.ParseResult<com.android.internal.pm.parsing.pkg.ParsedPackage> r =
                    com.android.internal.pm.pkg.parsing.ParsingPackageUtils.parseDefault(android.content.pm.parsing.result.ParseTypeImpl.forDefaultParsing(),
                            new File(k.p.applicationInfo.getCodePath()), 0, Collections.emptyList(), false, new ParseCallback());
            if (r.isError()) throw new IllegalStateException(r.getErrorMessage());
            com.android.server.pm.pkg.AndroidPackage a = r.getResult();
            Map<String, List<com.android.internal.pm.pkg.component.ParsedIntentInfo>> parsed = new HashMap<>();
            for (List<? extends com.android.internal.pm.pkg.component.ParsedComponent> cs : List.of(a.getActivities(), a.getReceivers(), a.getServices(), a.getProviders()))
                for (com.android.internal.pm.pkg.component.ParsedComponent c : cs) parsed.put(c.getName(), c.getIntents());
            for (List<? extends PackageParser.Component<? extends PackageParser.IntentInfo>> cs : List.of(k.p.activities, k.p.receivers, k.p.services, k.p.providers))
                for (PackageParser.Component<? extends PackageParser.IntentInfo> c : cs) {
                    List<com.android.internal.pm.pkg.component.ParsedIntentInfo> l = parsed.getOrDefault(c.className, List.of());
                    for (int i = 0; i < Math.min(l.size(), c.intents.size()); i++) {
                        android.content.IntentFilter f = l.get(i).getIntentFilter();
                        for (int j = 0; j < f.countMimeGroups(); j++) { c.intents.get(i).addMimeGroup(f.getMimeGroup(j)); m.put(f.getMimeGroup(j), new HashSet<>()); }
                    }
                }
        } catch (Exception e) { D.log("broker: MIME groups of " + k.name + " not read: " + e); }
        finally { android.os.Binder.restoreCallingIdentity(id); }
        mimeGroups.put(k.name, m);
        return m;
    }
    public List<String> getMimeGroup(String pkg, String group) {
        Pkg k = owner(pkg);
        if (k == null) throw new IllegalArgumentException("Unknown package " + pkg);
        Set<String> t;
        synchronized (this) { t = mimeGroups(k).get(group); }
        if (t == null) throw new IllegalArgumentException("Unknown MIME group " + group + " for package " + pkg);
        return new ArrayList<>(t);
    }
    public void setMimeGroup(String pkg, String group, List<String> types) {
        Pkg k = owner(pkg);
        if (k == null) throw new IllegalArgumentException("Unknown package " + pkg);
        List<String> l = types == null ? List.of() : types;
        for (String t : l) if (t.length() > 255) throw new IllegalArgumentException("MIME type length exceeds 255 characters");
        synchronized (this) {
            Map<String, Set<String>> m = mimeGroups(k);
            if (!m.containsKey(group)) throw new IllegalArgumentException("Unknown MIME group " + group + " for package " + pkg);
            m.put(group, new HashSet<>(l));
            for (android.content.IntentFilter f : filters(k)) {
                if (f.countMimeGroups() == 0) continue;
                f.clearDynamicDataTypes();
                for (int i = 0; i < f.countMimeGroups(); i++)
                    for (String t : m.get(f.getMimeGroup(i)))
                        try { f.addDynamicDataType(t); } catch (android.content.IntentFilter.MalformedMimeTypeException e) { D.log("broker: mime group " + group + ": " + e); }
            }
        }
    }
    /** PMS.getSuspendedPackageAppExtras: the caller's own package; no package is suspended here, so no extras */
    public Bundle getSuspendedPackageAppExtras(String pkg, int userId) {
        int uid = android.os.Binder.getCallingUid();
        if (getPackageUid(pkg, 0, userId) != uid) throw new SecurityException("Calling package " + pkg + " does not belong to calling uid " + uid);
        return null;
    }
    /** ComputerEngine.isPackageQuarantinedForUser: quarantine comes from suspending with a quarantine flag; none here */
    public boolean isPackageQuarantinedForUser(String pkg, int userId) {
        if (byName.get(pkg) == null) throw new IllegalArgumentException("Unknown target package: " + pkg);
        return false;
    }
    /** PMS.relinquishUpdateOwnership: only the update owner gives it up; no installer here asks for update ownership */
    public void relinquishUpdateOwnership(String target) {
        if (byName.get(target) == null) throw new IllegalArgumentException("Unknown target package: " + target);
        throw new SecurityException("Caller is not the current update owner.");
    }
    /** ComputerEngine.getUidForSharedUser: the app id of the shared user a package declares, else INVALID_UID */
    public int getUidForSharedUser(String name) {
        if (name == null) return android.os.Process.INVALID_UID;
        for (Pkg k : byName.values()) if (k.p != null && name.equals(k.p.mSharedUserId)) return k.uid;
        return android.os.Process.INVALID_UID;
    }
    /** Key sets (KeySetManagerService): one token per set of public keys, the package's signing keys and the sets its
     *  manifest names (<key-sets>) */
    private final Map<Set<java.security.PublicKey>, android.os.Binder> keySets = new HashMap<>();
    private synchronized android.os.IBinder keySet(Set<java.security.PublicKey> keys) {
        return keys == null ? null : keySets.computeIfAbsent(keys, x -> new android.os.Binder());
    }
    private synchronized Set<java.security.PublicKey> keysOf(android.os.IBinder token) {
        for (Map.Entry<Set<java.security.PublicKey>, android.os.Binder> e : keySets.entrySet()) if (e.getValue() == token) return e.getKey();
        return null;
    }
    private Pkg keyPackage(String pkg) {
        Pkg k = byName.get(pkg);
        if (k == null || k.p == null) throw new IllegalArgumentException("Unknown package: " + pkg);
        return k;
    }
    private static Set<java.security.PublicKey> signingKeys(Pkg k) {
        Set<java.security.PublicKey> s = new HashSet<>();
        if (k.p.mSigningDetails.publicKeys != null) s.addAll(k.p.mSigningDetails.publicKeys);
        return s;
    }
    public android.content.pm.KeySet getKeySetByAlias(String pkg, String alias) {
        if (pkg == null || alias == null) return null;
        Pkg k = keyPackage(pkg);
        android.util.ArraySet<java.security.PublicKey> keys = k.p.mKeySetMapping == null ? null : k.p.mKeySetMapping.get(alias);
        return new android.content.pm.KeySet(keySet(keys == null ? null : new HashSet<>(keys)));
    }
    public android.content.pm.KeySet getSigningKeySet(String pkg) {
        if (pkg == null) return null;
        Pkg k = keyPackage(pkg);
        int uid = android.os.Binder.getCallingUid();
        if (UserHandle.getAppId(uid) != k.uid && uid != android.os.Process.SYSTEM_UID) throw new SecurityException("May not access signing KeySet of other apps.");
        return new android.content.pm.KeySet(keySet(signingKeys(k)));
    }
    public boolean isPackageSignedByKeySet(String pkg, android.content.pm.KeySet ks) {
        if (pkg == null || ks == null) return false;
        Set<java.security.PublicKey> keys = keysOf(ks.getToken());
        return keys != null && signingKeys(keyPackage(pkg)).containsAll(keys);
    }
    public boolean isPackageSignedByKeySetExactly(String pkg, android.content.pm.KeySet ks) {
        if (pkg == null || ks == null) return false;
        Set<java.security.PublicKey> keys = keysOf(ks.getToken());
        return keys != null && signingKeys(keyPackage(pkg)).equals(keys);
    }
    /** ComputerEngine.getApplicationHiddenSettingAsUser (MANAGE_USERS): an unknown package counts as hidden */
    public boolean getApplicationHiddenSettingAsUser(String pkg, int userId) {
        enforce(android.Manifest.permission.MANAGE_USERS, null);
        Pkg k = byName.get(pkg);
        return k == null || k.p == null || hidden.contains(pkg);
    }
    /** PMS.setApplicationHiddenSettingAsUser (MANAGE_USERS): a hidden package stays installed but is left out like an
     *  uninstalled one; here it is only recorded (in memory), the queries do not leave it out (see the round's report) */
    final Set<String> hidden = java.util.concurrent.ConcurrentHashMap.newKeySet();
    public boolean setApplicationHiddenSettingAsUser(String pkg, boolean hide, int userId) {
        enforce(android.Manifest.permission.MANAGE_USERS, null);
        Pkg k = byName.get(pkg);
        if (k == null || k.p == null) return false;
        return hide ? hidden.add(pkg) : hidden.remove(pkg);
    }
    /** ComputerEngine.getAllIntentFilters: the intent filters of the package's activities */
    public ParceledListSlice<android.content.IntentFilter> getAllIntentFilters(String pkg) {
        Pkg k = TextUtils.isEmpty(pkg) ? null : byName.get(pkg);
        if (k == null || k.p == null || k.p.activities.isEmpty()) return ParceledListSlice.emptyList();
        List<android.content.IntentFilter> l = new ArrayList<>();
        for (PackageParser.Activity a : k.p.activities) l.addAll(a.intents);
        return new ParceledListSlice<>(l);
    }
    /** The pre-Android 12 domain verification (DomainVerificationLegacySettings): no verifier, no user state set, so
     *  undefined; updating it needs SET_PREFERRED_APPLICATIONS (DomainVerificationService.setLegacyUserState) */
    public int getIntentVerificationStatus(String pkg, int userId) { return PackageManager.INTENT_FILTER_DOMAIN_VERIFICATION_STATUS_UNDEFINED; }
    public boolean updateIntentVerificationStatus(String pkg, int status, int userId) {
        enforce(android.Manifest.permission.SET_PREFERRED_APPLICATIONS, "Caller " + android.os.Binder.getCallingUid() + " does not hold " + android.Manifest.permission.SET_PREFERRED_APPLICATIONS);
        return byName.containsKey(pkg);
    }
    /** DomainVerificationProxyV1.queueLegacyVerifyResult: only the verification agent (INTENT_FILTER_VERIFICATION_AGENT) */
    public void verifyIntentFilter(int id, int code, List<String> failedDomains) {
        enforce(android.Manifest.permission.INTENT_FILTER_VERIFICATION_AGENT, "Caller " + android.os.Binder.getCallingUid() + " is not allowed to change verification status");
    }
    /** Moving packages between volumes (MOUNT_UNMOUNT_FILESYSTEMS): there is one volume, no move ever runs */
    public int getMoveStatus(int moveId) { enforce(android.Manifest.permission.MOUNT_UNMOUNT_FILESYSTEMS, null); return PackageManager.MOVE_FAILED_INTERNAL_ERROR; }
    public void registerMoveCallback(android.content.pm.IPackageMoveObserver cb) { enforce(android.Manifest.permission.MOUNT_UNMOUNT_FILESYSTEMS, null); }
    public void unregisterMoveCallback(android.content.pm.IPackageMoveObserver cb) { enforce(android.Manifest.permission.MOUNT_UNMOUNT_FILESYSTEMS, null); }
    /** PMS.freeStorage (ALLOCATE_AGGRESSIVE etc.): the apps' caches are what installd frees first; the caller needs
     *  CLEAR_APP_CACHE */
    public void freeStorage(String volumeUuid, long bytes, int flags, android.content.IntentSender pi) {
        enforce(android.Manifest.permission.CLEAR_APP_CACHE, null);
        boolean ok = freeCaches(bytes);
        if (pi != null) try { pi.sendIntent(null, ok ? 1 : 0, null, null, null); } catch (android.content.IntentSender.SendIntentException e) { }
    }
    public void freeStorageAndNotify(String volumeUuid, long bytes, int flags, android.content.pm.IPackageDataObserver observer) {
        enforce(android.Manifest.permission.CLEAR_APP_CACHE, null);
        boolean ok = freeCaches(bytes);
        if (observer != null) try { observer.onRemoveCompleted(null, ok); } catch (android.os.RemoteException e) { }
    }
    /** installd freeCache: the apps' caches, one app after the other, until enough is free; true if it is */
    private boolean freeCaches(long bytes) {
        File d = new File(System.getenv("AHL_APPS"));
        for (Pkg k : new ArrayList<>(byName.values())) {
            if (d.getUsableSpace() >= bytes) return true;
            if (k.p != null) installs.deleteCaches(k);
        }
        return d.getUsableSpace() >= bytes;
    }
    /** PMS.deleteApplicationCacheFilesAsUser: INTERNAL_DELETE_CACHE_FILES, or DELETE_CACHE_FILES for the own package
     *  (else, as AOSP, only a warning and nothing is deleted) */
    public void deleteApplicationCacheFiles(String pkg, android.content.pm.IPackageDataObserver observer) { deleteApplicationCacheFilesAsUser(pkg, UserHandle.getCallingUserId(), observer); }
    public void deleteApplicationCacheFilesAsUser(String pkg, int userId, android.content.pm.IPackageDataObserver observer) {
        int uid = android.os.Binder.getCallingUid();
        if (!holds(android.Manifest.permission.INTERNAL_DELETE_CACHE_FILES)) {
            if (holds(android.Manifest.permission.DELETE_CACHE_FILES)) {
                D.log("broker: calling uid " + uid + " does not have " + android.Manifest.permission.INTERNAL_DELETE_CACHE_FILES + ", silently ignoring");
                return;
            }
            enforce(android.Manifest.permission.INTERNAL_DELETE_CACHE_FILES, null);
        }
        RuntimePermissions.user(userId);
        Pkg k = byName.get(pkg);
        if (k != null && k.p != null) installs.deleteCaches(k);
        if (observer != null) try { observer.onRemoveCompleted(pkg, true); } catch (android.os.RemoteException e) { }
    }
    /** PMS.clearApplicationUserData (CLEAR_APP_USER_DATA): as ActivityManager's, without ending the app first */
    public void clearApplicationUserData(String pkg, android.content.pm.IPackageDataObserver observer, int userId) {
        enforce(android.Manifest.permission.CLEAR_APP_USER_DATA, null);
        RuntimePermissions.user(userId);
        Pkg k = byName.get(pkg);
        if (k == null || k.p == null) {
            if (observer != null) try { observer.onRemoveCompleted(pkg, false); } catch (android.os.RemoteException e) { }
            return;
        }
        installs.clearData(k, observer);
    }
    /** IPackageManagerBase.deletePackageAsUser: deletePackageVersioned (DELETE_PACKAGES), the result to the legacy observer */
    public void deletePackageAsUser(String pkg, int versionCode, android.content.pm.IPackageDeleteObserver observer, int userId, int flags) {
        enforce(android.Manifest.permission.DELETE_PACKAGES, null);
        RuntimePermissions.user(userId);
        Installs.WORK.execute(() -> {
            int code;
            try { synchronized (Installs.INSTALL_LOCK) { code = installs.deleteLocked(pkg, versionCode, (flags & PackageManager.DELETE_KEEP_DATA) != 0); } }
            catch (Exception | Error e) { code = PackageManager.DELETE_FAILED_INTERNAL_ERROR; D.log("broker: delete " + pkg + ": " + android.util.Log.getStackTraceString(e)); }
            D.log("broker: delete " + pkg + " -> " + PackageManager.deleteStatusToString(code, null));
            if (observer != null) try { observer.packageDeleted(pkg, code); } catch (android.os.RemoteException e) { }
        });
    }
    /** PMS.flushPackageRestrictionsAsUser: the per-user package state is written as it changes here */
    public void flushPackageRestrictionsAsUser(int userId) { RuntimePermissions.user(userId); }
    /** PMS.installExistingPackageAsUser (INSTALL_PACKAGES or INSTALL_EXISTING_PACKAGES): one user, so a package is
     *  either installed for it already (INSTALL_SUCCEEDED) or not there at all */
    public int installExistingPackageAsUser(String pkg, int userId, int installFlags, int installReason, List<String> allowlisted) {
        if (!holds(android.Manifest.permission.INSTALL_PACKAGES)) enforce(android.Manifest.permission.INSTALL_EXISTING_PACKAGES, null);
        RuntimePermissions.user(userId);
        Pkg k = byName.get(pkg);
        return k != null && k.p != null ? PackageManager.INSTALL_SUCCEEDED : PackageManager.INSTALL_FAILED_INVALID_URI;
    }
    /** Cross profile intent filters (INTERACT_ACROSS_USERS_FULL, MANAGE_PROFILE_AND_DEVICE_OWNERS to clear them): there is
     *  no other profile, so there is nothing a filter could forward to */
    public void addCrossProfileIntentFilter(android.content.IntentFilter filter, String owner, int sourceUserId, int targetUserId, int flags) {
        enforce(android.Manifest.permission.INTERACT_ACROSS_USERS_FULL, null);
        owner(owner);
    }
    public void clearCrossProfileIntentFilters(int sourceUserId, String owner) {
        enforce(android.Manifest.permission.MANAGE_PROFILE_AND_DEVICE_OWNERS, null);
        owner(owner);
    }
    /** The packages of the shared libraries "android.ext.services" and "android.ext.shared" (ComputerEngine
     *  getRequiredSharedLibrary): neither is declared on this system */
    public String getServicesSystemSharedLibraryPackageName() { return null; }
    public String getSharedSystemSharedLibraryPackageName() { return null; }
    public int checkPermission(String perm, String pkg, int userId) {
        Broker.who("package.checkPermission");
        if ("com.android.shell".equals(pkg) || Instrument.Delegate.forPackage(pkg, perm))   // AccessCheckDelegate.checkPermission
            return shellHolds(perm) ? PackageManager.PERMISSION_GRANTED : PackageManager.PERMISSION_DENIED;
        Pkg k = byName.get(pkg);
        return k != null && holds(k, perm) ? PackageManager.PERMISSION_GRANTED : PackageManager.PERMISSION_DENIED;
    }

    /**
     * Manifest &lt;property&gt; tags, kept by PackageProperty of services.jar (unchanged) as PMS does: PackageParser, whose
     * result Pkg keeps, does not read them, so the package is parsed once more with the current parser on first use.
     */
    static com.android.server.pm.PackageProperty properties(Pkg k) {
        synchronized (k) {
            if (k.props != null) return k.props;
            com.android.server.pm.PackageProperty pp = new com.android.server.pm.PackageProperty();
            long id = android.os.Binder.clearCallingIdentity();   // it asks platform_compat as PMS does, not as the app that called
            try {
                android.content.pm.parsing.result.ParseResult<com.android.internal.pm.parsing.pkg.ParsedPackage> r =
                        com.android.internal.pm.pkg.parsing.ParsingPackageUtils.parseDefault(android.content.pm.parsing.result.ParseTypeImpl.forDefaultParsing(),
                                new File(k.p.applicationInfo.getCodePath()), 0, Collections.emptyList(), false, new ParseCallback());
                if (r.isError()) throw new IllegalStateException(r.getErrorMessage());
                java.lang.reflect.Method add = pp.getClass().getDeclaredMethod("addAllProperties", com.android.server.pm.pkg.AndroidPackage.class);
                add.setAccessible(true);
                add.invoke(pp, r.getResult());
                com.android.internal.pm.pkg.component.ParsedUsesPermission u = ((com.android.internal.pm.pkg.parsing.ParsingPackage) r.getResult()).getUsesPermissionMapping().get(Bluetooth.SCAN);
                k.neverForLocation = u != null && (u.getUsesPermissionFlags() & com.android.internal.pm.pkg.component.ParsedUsesPermission.FLAG_NEVER_FOR_LOCATION) != 0;
            } catch (Exception e) { D.log("broker: properties of " + k.name + " not read: " + e); }
            finally { android.os.Binder.restoreCallingIdentity(id); }
            return k.props = pp;
        }
    }
    /** BLUETOOTH_SCAN with usesPermissionFlags="neverForLocation" */
    static boolean neverForLocation(Pkg k) { return k.p.requestedPermissions.contains(Bluetooth.SCAN) && properties(k) != null && k.neverForLocation; }
    /** IPackageManagerBase.getPropertyAsUser: the property of the package or its component, null if none. */
    public PackageManager.Property getPropertyAsUser(String name, String pkg, String className, int userId) {
        Objects.requireNonNull(name); Objects.requireNonNull(pkg);
        Pkg k = byName.get(pkg);
        return k == null ? null : properties(k).getProperty(name, pkg, className);
    }
    /** PackageManagerService.queryProperty: the property wherever it is defined at that location type. */
    public ParceledListSlice<PackageManager.Property> queryProperty(String name, int type) {
        Objects.requireNonNull(name);
        List<PackageManager.Property> l = new ArrayList<>();
        for (Pkg k : byName.values()) { List<PackageManager.Property> r = properties(k).queryProperty(name, type, x -> false); if (r != null) l.addAll(r); }
        return new ParceledListSlice<>(l);
    }
    /** PackageManagerService.isProtectedBroadcast: the &lt;protected-broadcast&gt; actions of framework-res, and AOSP's
     *  fixed prefixes. */
    public boolean isProtectedBroadcast(String action) {
        if (action != null && (action.startsWith("android.net.netmon.lingerExpired") || action.startsWith("com.android.server.sip.SipWakeupTimer")
                || action.startsWith("com.android.internal.telephony.data-reconnect") || action.startsWith("android.net.netmon.launchCaptivePortalApp")))
            return true;
        return protectedBroadcasts.contains(action);
    }
    /** The signing details PMS compares: the package's ("android": framework-res'), null if not installed. */
    SigningDetails signing(String pkg) {
        if ("android".equals(pkg)) return platformSigner;
        Pkg k = byName.get(pkg);
        return k == null ? null : signing(k);
    }
    /** PackageParser's signing details as the current class (the one PMS keeps). */
    static SigningDetails signing(Pkg k) {
        PackageParser.SigningDetails d = k.p.mSigningDetails;
        return d == null || d.signatures == null ? null : new SigningDetails(d.signatures, d.signatureSchemeVersion, d.publicKeys, d.pastSigningCertificates);
    }
    /** ComputerEngine.checkSignaturesInternal (with the oldest signer of a lineage for pre-rotation callers). */
    static int compareSigning(SigningDetails a, SigningDetails b) {
        if (a == null || b == null) return PackageManager.SIGNATURE_UNKNOWN_PACKAGE;
        int r = com.android.server.pm.PackageManagerServiceUtils.compareSignatures(a, b);
        if (r == PackageManager.SIGNATURE_MATCH || !(a.hasPastSigningCertificates() || b.hasPastSigningCertificates())) return r;
        Signature[] x = a.hasPastSigningCertificates() ? new Signature[] {a.getPastSigningCertificates()[0]} : a.getSignatures();
        Signature[] y = b.hasPastSigningCertificates() ? new Signature[] {b.getPastSigningCertificates()[0]} : b.getSignatures();
        return com.android.server.pm.PackageManagerServiceUtils.compareSignatures(new SigningDetails(x, SigningDetails.SignatureSchemeVersion.UNKNOWN, null, null),
                new SigningDetails(y, SigningDetails.SignatureSchemeVersion.UNKNOWN, null, null));
    }
    public int checkSignatures(String pkg1, String pkg2, int userId) { return compareSigning(signing(pkg1), signing(pkg2)); }
    public int checkUidSignatures(int uid1, int uid2) {
        Pkg a = forUid(uid1), b = forUid(uid2);
        SigningDetails x = UserHandle.getAppId(uid1) == android.os.Process.SYSTEM_UID ? platformSigner : a == null ? null : signing(a);
        SigningDetails y = UserHandle.getAppId(uid2) == android.os.Process.SYSTEM_UID ? platformSigner : b == null ? null : signing(b);
        return compareSigning(x, y);
    }
    /** ComputerEngine.hasSigningCertificate / hasUidSigningCertificate: raw X.509 or its SHA-256. */
    static boolean hasCert(SigningDetails d, byte[] cert, int type) {
        if (d == null) return false;
        switch (type) {
            case PackageManager.CERT_INPUT_RAW_X509: return d.hasCertificate(cert);
            case PackageManager.CERT_INPUT_SHA256: return d.hasSha256Certificate(cert);
            default: return false;
        }
    }
    public boolean hasSigningCertificate(String pkg, byte[] cert, int type) { return hasCert(signing(pkg), cert, type); }
    public boolean hasUidSigningCertificate(int uid, byte[] cert, int type) { Pkg k = forUid(uid); return k != null && hasCert(signing(k), cert, type); }
    /** ComputerEngine.getTargetSdkVersion: -1 for an unknown package. */
    public int getTargetSdkVersion(String pkg) { Pkg k = byName.get(pkg); return k == null ? -1 : k.p.applicationInfo.targetSdkVersion; }
    /** Application enabled states set by the apps (as component states: for the broker's lifetime). */
    final Map<String, Integer> appEnabledStates = new java.util.concurrent.ConcurrentHashMap<>();
    public int getApplicationEnabledSetting(String pkg, int userId) {
        if (!byName.containsKey(pkg)) throw new IllegalArgumentException("Unknown package: " + pkg);
        return appEnabledStates.getOrDefault(pkg, PackageManager.COMPONENT_ENABLED_STATE_DEFAULT);
    }
    /** PMS.setApplicationEnabledSetting: an app may change its own state (CHANGE_COMPONENT_ENABLED_STATE is not for apps).
     *  Kept and reported; a disabled app is not hidden or stopped here. */
    public void setApplicationEnabledSetting(String pkg, int state, int flags, int userId, String callingPackage) {
        Pkg k = byName.get(pkg);
        if (k == null) throw new IllegalArgumentException("Unknown package: " + pkg);
        if (state < PackageManager.COMPONENT_ENABLED_STATE_DEFAULT || state > PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED)
            throw new IllegalArgumentException("Invalid new component state: " + state);
        if (UserHandle.getAppId(android.os.Binder.getCallingUid()) != k.uid)
            throw new SecurityException("Attempt to change component state; pid=" + android.os.Binder.getCallingPid() + ", uid="
                    + android.os.Binder.getCallingUid() + ", package=" + pkg);
        appEnabledStates.put(pkg, state);
    }
    /** PMS.setComponentEnabledSettings: each setting as setComponentEnabledSetting; none twice. */
    public void setComponentEnabledSettings(List<android.content.pm.PackageManager.ComponentEnabledSetting> settings, int userId, String callingPackage) {
        if (settings == null || settings.isEmpty()) throw new IllegalArgumentException("The list of enabled settings is empty");
        Set<String> seen = new HashSet<>();
        for (PackageManager.ComponentEnabledSetting s : settings) {
            String key = s.isComponent() ? s.getComponentName().flattenToString() : s.getPackageName();
            if (!seen.add(key)) throw new IllegalArgumentException("The component " + key + " is duplicated");
        }
        for (PackageManager.ComponentEnabledSetting s : settings)
            if (s.isComponent()) setComponentEnabledSetting(s.getComponentName(), s.getEnabledState(), s.getEnabledFlags(), userId, callingPackage);
            else setApplicationEnabledSetting(s.getPackageName(), s.getEnabledState(), s.getEnabledFlags(), userId, callingPackage);
    }
    /** PMS.getPackagesHoldingPermissions: packages to which one of the permissions is granted. */
    public ParceledListSlice<PackageInfo> getPackagesHoldingPermissions(String[] perms, long flags, int userId) {
        List<PackageInfo> l = new ArrayList<>();
        for (Pkg k : byName.values()) for (String p : perms) if (k.granted.contains(p)) { l.add(packageInfo(k, flags, userId)); break; }
        return new ParceledListSlice<>(l);
    }
    /** ComponentResolver.queryProviders: enabled providers, of a process and uid if given, with a meta-data key if given. */
    public ParceledListSlice<android.content.pm.ProviderInfo> queryContentProviders(String proc, int uid, long flags, String metaDataKey) {
        flags = updateFlags(flags);
        List<android.content.pm.ProviderInfo> l = new ArrayList<>();
        for (Pkg k : byName.values()) {
            if (uid >= 0 && UserHandle.getAppId(uid) != UserHandle.getAppId(k.uid)) continue;
            for (PackageParser.Provider x : k.p.providers) {
                if (!enabled(x) || metaDataKey != null && (x.metaData == null || !x.metaData.containsKey(metaDataKey))) continue;
                android.content.pm.ProviderInfo pi = PackageParser.generateProviderInfo(x, (int) flags, FrameworkPackageUserState.DEFAULT, 0);
                if (pi != null && (proc == null || proc.equals(pi.processName))) l.add(pi);
            }
        }
        l.sort((a, b) -> a.name.compareTo(b.name));   // as the AOSP list (sorted by name)
        return new ParceledListSlice<>(l);
    }
    /** PMS.getChangedPackages: packages installed, updated or removed since the sequence number (this boot), else null. */
    final List<String> changes = new ArrayList<>();
    public android.content.pm.ChangedPackages getChangedPackages(int seq, int userId) {
        synchronized (changes) {
            if (seq < 0) throw new IllegalArgumentException("sequenceNumber must be >= 0");
            if (seq >= changes.size()) return null;
            return new android.content.pm.ChangedPackages(changes.size(), new ArrayList<>(new LinkedHashSet<>(changes.subList(seq, changes.size()))));
        }
    }
    void changed(String pkg) { synchronized (changes) { changes.add(pkg); } }
    /** PMS.canPackageQuery (ComputerEngine): any caller may ask for a source package it sees, not only its own (MediaProvider
     *  asks for the app that queries it); no package visibility filtering here (getInstalledPackages), every installed
     *  package is seen. An unknown source or target: NameNotFoundException. */
    public boolean[] canPackageQuery(String source, String[] targets, int userId) {
        boolean[] r = new boolean[targets.length];
        if (userId != 0) return r;   // only user 0 exists
        boolean missing = byName.get(source) == null;
        for (int i = 0; !missing && i < targets.length; i++) missing = byName.get(targets[i]) == null;
        if (missing) throw new android.os.ParcelableException(new PackageManager.NameNotFoundException("Package(s) " + source
                + " and/or " + Arrays.toString(targets) + " not found."));
        Arrays.fill(r, true);
        return r;
    }
    /** PackageUserState.isStopped: not started since its install (system image apps begin stopped). */
    public boolean isPackageStoppedForUser(String pkg, int userId) {
        Pkg k = byName.get(pkg);
        if (k == null) throw new IllegalArgumentException("Unknown target package: " + pkg);
        return !k.started;
    }
    /** ModuleInfoProvider: no mainline modules are listed here. */
    public List<android.content.pm.ModuleInfo> getInstalledModules(int flags) { return new ArrayList<>(); }
    public android.content.pm.ModuleInfo getModuleInfo(String pkg, int flags) { return null; }
    /** No OTA upgrade runs here. */
    public boolean isDeviceUpgrading() { return false; }
    /** PMS.getPackageInfoVersioned: the package if its version code matches (VERSION_CODE_HIGHEST: any). */
    public PackageInfo getPackageInfoVersioned(android.content.pm.VersionedPackage v, long flags, int userId) {
        Pkg k = byName.get(v.getPackageName());
        if (k == null || v.getLongVersionCode() != PackageManager.VERSION_CODE_HIGHEST && v.getLongVersionCode() != k.p.getLongVersionCode()) return null;
        return packageInfo(k, flags, userId);
    }
    /** PMS.queryInstrumentationAsUser: the instrumentations of the installed packages (of one target package if given). */
    public ParceledListSlice<android.content.pm.InstrumentationInfo> queryInstrumentationAsUser(String target, int flags, int userId) {
        List<android.content.pm.InstrumentationInfo> l = new ArrayList<>();
        for (Pkg k : byName.values()) for (PackageParser.Instrumentation i : k.p.instrumentation)
            if (target == null || target.equals(i.info.targetPackage)) l.add(Instrument.info(new ComponentName(k.name, i.info.name), flags));
        return new ParceledListSlice<>(l);
    }
    /** ResolveIntentHelper.queryIntentActivityOptionsInternal: the specific intents first (each with its index), then the
     *  general query without the activities already listed. */
    public ParceledListSlice<ResolveInfo> queryIntentActivityOptions(ComponentName caller, Intent[] specifics, String[] specificTypes,
            Intent intent, String type, long flags, int userId) {
        List<ResolveInfo> l = new ArrayList<>();
        Set<ComponentName> have = new HashSet<>();
        if (specifics != null) for (int i = 0; i < specifics.length; i++) {
            Intent s = specifics[i];
            if (s == null) continue;
            ResolveInfo ri = resolveIntent(s, specificTypes != null ? specificTypes[i] : null, flags, userId);
            if (ri == null || ri.activityInfo == null) continue;
            ComponentName cn = new ComponentName(ri.activityInfo.packageName, ri.activityInfo.name);
            if (cn.equals(caller) || !have.add(cn)) continue;
            ri.specificIndex = i;
            l.add(ri);
        }
        for (ResolveInfo ri : query(intent, type, flags, userId)) {
            if (ri.activityInfo == null) continue;
            ComponentName cn = new ComponentName(ri.activityInfo.packageName, ri.activityInfo.name);
            if (!cn.equals(caller) && have.add(cn)) l.add(ri);
        }
        return new ParceledListSlice<>(l);
    }
    /** No safe mode boot, no suspended packages, no device admin. */
    public boolean isSafeMode() { return false; }
    public boolean isPackageSuspendedForUser(String pkg, int userId) {
        if (!byName.containsKey(pkg)) throw new IllegalArgumentException("Unknown target package: " + pkg);
        return false;
    }
    /** PMS.canRequestPackageInstalls (ComputerEngine, throwIfPermNotDeclared): targetSdk O or later, REQUEST_INSTALL_PACKAGES
     *  declared, and the user's "install unknown apps" (OP_REQUEST_INSTALL_PACKAGES, AppOpsService's ExternalSourcesPolicy:
     *  trusted only when allowed; the starter app's page for ACTION_MANAGE_UNKNOWN_APP_SOURCES sets it). */
    public boolean canRequestPackageInstalls(String pkg, int userId) {
        Pkg k = byName.get(pkg);
        int caller = android.os.Binder.getCallingUid(), app = UserHandle.getAppId(caller);
        boolean system = app == android.os.Process.SYSTEM_UID || app == android.os.Process.ROOT_UID;
        if (!system && (k == null || app != k.uid))
            throw new SecurityException("Caller uid " + caller + " does not own package " + pkg);
        if (k == null || k.p.applicationInfo.targetSdkVersion < android.os.Build.VERSION_CODES.O) return false;
        if (!k.p.requestedPermissions.contains(android.Manifest.permission.REQUEST_INSTALL_PACKAGES))
            throw new SecurityException("Need to declare " + android.Manifest.permission.REQUEST_INSTALL_PACKAGES + " to call this api");
        return Broker.appOps.checkOperation(android.app.AppOpsManager.OP_REQUEST_INSTALL_PACKAGES, k.uid, pkg) == android.app.AppOpsManager.MODE_ALLOWED;
    }
    /** PMS.getAppMetadataSource (GET_APP_METADATA): no app metadata (safety labels) is kept, so its source is unknown. */
    public int getAppMetadataSource(String pkg, int userId) {
        if (Am.checkComponentPermission(android.Manifest.permission.GET_APP_METADATA, android.os.Binder.getCallingPid(), android.os.Binder.getCallingUid(), 0, -1, true)
                != PackageManager.PERMISSION_GRANTED) throw new SecurityException("getAppMetadataSource requires GET_APP_METADATA");
        if (!byName.containsKey(pkg)) throw new android.os.ParcelableException(new PackageManager.NameNotFoundException(pkg));
        return PackageManager.APP_METADATA_SOURCE_UNKNOWN;
    }
    /** PMS.getAppMetadataFd: no app metadata file is kept (see getAppMetadataSource): null. */
    public android.os.ParcelFileDescriptor getAppMetadataFd(String pkg, int userId) { getAppMetadataSource(pkg, userId); return null; }
    /** Auto revoke of unused permissions is not built: no package is exempt (allowlisted) from it either. */
    /** PMS.isAutoRevokeWhitelisted: the caller's own package, exempted by the app op AUTO_REVOKE_PERMISSIONS_IF_UNUSED */
    public boolean isAutoRevokeWhitelisted(String pkg) {
        int uid = android.os.Binder.getCallingUid();
        long id = android.os.Binder.clearCallingIdentity();
        try { return ((AppOps) Broker.service("appops")).checkOperation(android.app.AppOpsManager.OP_AUTO_REVOKE_PERMISSIONS_IF_UNUSED, uid, pkg) == android.app.AppOpsManager.MODE_IGNORED; }
        finally { android.os.Binder.restoreCallingIdentity(id); }
    }
    /** InstallSource reason: unknown (the user's own install), as for `pm install` and installers without a reason. */
    public int getInstallReason(String pkg, int userId) { return PackageManager.INSTALL_REASON_UNKNOWN; }

    /** Dex usage reports (PackageDexUsage for background dexopt): not used, there is no dexopt service. */
    public void notifyDexLoad(String pkg, Map<String, String> classLoaderContextMap, String loaderIsa) {}

    /** Component enabled states set by the apps (PackageManagerService keeps them in package-restrictions.xml; here
     *  for the broker's lifetime). The manifest's android:enabled is the default state. */
    final Map<ComponentName, Integer> enabledStates = new java.util.concurrent.ConcurrentHashMap<>();
    public int getComponentEnabledSetting(ComponentName cn, int userId) {
        Pkg k = byName.get(cn.getPackageName());
        if (k == null) throw new IllegalArgumentException("Unknown component: " + cn);
        return enabledStates.getOrDefault(cn, PackageManager.COMPONENT_ENABLED_STATE_DEFAULT);
    }
    public void setComponentEnabledSetting(ComponentName cn, int state, int flags, int userId, String callingPackage) {
        Pkg k = byName.get(cn.getPackageName());
        if (k == null) throw new IllegalArgumentException("Unknown component: " + cn);
        if (UserHandle.getAppId(android.os.Binder.getCallingUid()) != k.uid)
            throw new SecurityException("Attempt to change component state; pid=" + android.os.Binder.getCallingPid() + ", uid="
                    + android.os.Binder.getCallingUid() + ", package=" + cn.getPackageName());
        Integer old = enabledStates.put(cn, state);
        if (old != null ? old == state : state == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT) return;
        // BroadcastHelper.sendPackageChangedBroadcast: ACTION_PACKAGE_CHANGED with the changed component (AppWidgetService,
        // launchers and the package itself hear of it)
        Bundle b = new Bundle();
        b.putStringArray(Intent.EXTRA_CHANGED_COMPONENT_NAME_LIST, new String[] { cn.getClassName() });
        b.putInt(Intent.EXTRA_UID, k.uid);
        b.putBoolean(Intent.EXTRA_DONT_KILL_APP, (flags & PackageManager.DONT_KILL_APP) != 0);
        Installs.packageBroadcast(Intent.ACTION_PACKAGE_CHANGED, cn.getPackageName(), b);
    }

    public ResolveInfo resolveIntent(Intent intent, String type, long flags, int userId) {
        Broker.who("package.resolveIntent");
        List<ResolveInfo> l = query(intent, type, flags, userId);
        return best(intent, type, flags, l);
    }
    /** ResolveIntentHelper.chooseBestActivity: one match, a better first one (priority, default), the user's preferred
     *  one, else the "open with" chooser (ResolverActivity, in the package "desktop"). */
    ResolveInfo best(Intent intent, String type, long flags, List<ResolveInfo> l) {
        if (l.isEmpty()) return null;
        ResolveInfo r0 = l.get(0);
        if (l.size() == 1 || intent.getComponent() != null) return r0;
        ResolveInfo r1 = l.get(1);
        if (r0.priority != r1.priority || r0.isDefault != r1.isDefault) return r0;
        ResolveInfo p = preferred.find(intent, type, l);
        if (p != null) return p;
        ResolveInfo h = home(intent, l);
        if (h != null) return h;
        Pkg d = byName.get(DesktopOpen.PKG);
        if (d != null) for (PackageParser.Activity a : d.p.activities) if (a.className.equals(DesktopOpen.RESOLVER)) return resolveInfo(a, null, updateFlags(flags), 0);
        return r0;
    }
    final Preferred preferred = new Preferred();
    /** A home intent among several home screens: the one of the HOME role's holder (as PackageManagerService takes the
     *  default home from the role, DefaultAppProvider.getDefaultHome), null: none of them holds it. */
    static ResolveInfo home(Intent intent, List<ResolveInfo> l) {
        if (!Intent.ACTION_MAIN.equals(intent.getAction()) || !intent.hasCategory(Intent.CATEGORY_HOME)) return null;
        String holder = ((Roles) Broker.service("role")).first(android.app.role.RoleManager.ROLE_HOME);
        for (ResolveInfo r : l) if (r.activityInfo != null && r.activityInfo.packageName.equals(holder)) return r;
        return null;
    }
    /** ComputerEngine.getHomeActivitiesAsUser: the home screens; the HOME role holder's, null: none holds it. */
    public ComponentName getHomeActivities(List<ResolveInfo> out) {
        Intent i = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
        List<ResolveInfo> l = query(i, null, PackageManager.MATCH_DEFAULT_ONLY, 0);
        out.addAll(l);
        ResolveInfo h = home(i, l);
        return h == null ? null : new ComponentName(h.activityInfo.packageName, h.activityInfo.name);
    }
    public String getAppPredictionServicePackageName() { return null; }   // config_defaultAppPredictionService: none
    /** PackageMonitor of the choosers: accepted, packages do not change under an open chooser here (not told of changes). */
    /** PackageMonitorCallbackHelper: PackageMonitors (of the broker's modules, as of system_server's services) hear of package changes. */
    final android.os.RemoteCallbackList<android.os.IRemoteCallback> monitors = new android.os.RemoteCallbackList<>();
    public void registerPackageMonitorCallback(android.os.IRemoteCallback callback, int userId) { monitors.register(callback, userId); }
    public void unregisterPackageMonitorCallback(android.os.IRemoteCallback callback) { monitors.unregister(callback); }
    void notifyMonitors(Intent intent) {
        Intent i = new Intent(intent).putExtra(Intent.EXTRA_USER_HANDLE, 0);
        synchronized (monitors) {
            int n = monitors.beginBroadcast();
            try {
                for (int k = 0; k < n; k++) {
                    android.os.Bundle b = new android.os.Bundle();
                    b.putParcelable(PackageManager.EXTRA_PACKAGE_MONITOR_CALLBACK_RESULT, i);
                    try { monitors.getBroadcastItem(k).sendResult(b); } catch (android.os.RemoteException e) { /* gone */ }
                }
            } finally { monitors.finishBroadcast(); }
        }
    }
    /** The choosers' "always" (SET_PREFERRED_APPLICATIONS) and "last chosen". */
    static void enforcePreferred() {
        if (Am.checkComponentPermission(android.Manifest.permission.SET_PREFERRED_APPLICATIONS, android.os.Binder.getCallingPid(), android.os.Binder.getCallingUid(), 0, -1, true)
                != PackageManager.PERMISSION_GRANTED) throw new SecurityException(android.os.Binder.getCallingUid() + " does not have android.permission.SET_PREFERRED_APPLICATIONS.");
    }
    public void addPreferredActivity(android.content.IntentFilter filter, int match, ComponentName[] set, ComponentName activity, int userId, boolean removeExisting) {
        enforcePreferred();
        preferred.add(filter, match, set, activity, true);
    }
    public void replacePreferredActivity(android.content.IntentFilter filter, int match, ComponentName[] set, ComponentName activity, int userId) { enforcePreferred(); preferred.add(filter, match, set, activity, true); }
    public void setLastChosenActivity(Intent intent, String type, int flags, android.content.IntentFilter filter, int match, ComponentName activity) { preferred.add(filter, match, null, activity, false); }
    public ResolveInfo getLastChosenActivity(Intent intent, String type, int flags) { return preferred.last(intent, type, query(intent, type, flags, 0)); }
    public void clearPackagePreferredActivities(String pkg) {
        Pkg k = byName.get(pkg);
        if (k == null || k.uid != android.os.Binder.getCallingUid()) enforcePreferred();
        preferred.clear(pkg);
    }
    public ParceledListSlice queryIntentActivities(Intent intent, String type, long flags, int userId) {
        Broker.who("package.queryIntentActivities");
        return new ParceledListSlice<>(query(intent, type, flags, userId));
    }
    public ParceledListSlice queryIntentReceivers(Intent intent, String type, long flags, int userId) {
        Broker.who("package.queryIntentReceivers");
        return new ParceledListSlice<>(queryReceivers(intent, type, flags, userId));
    }
    public ResolveInfo resolveService(Intent intent, String type, long flags, int userId) {
        Broker.who("package.resolveService");
        List<ResolveInfo> l = queryServices(intent, type, flags, userId);
        return l.isEmpty() ? null : l.get(0);
    }
    public ParceledListSlice queryIntentServices(Intent intent, String type, long flags, int userId) {
        Broker.who("package.queryIntentServices");
        return new ParceledListSlice<>(queryServices(intent, type, flags, userId));
    }

    /** Providers with a matching intent filter (as ComponentResolver.queryProviders: DocumentsUI finds the
     *  DOCUMENTS_PROVIDER roots), by priority. */
    public ParceledListSlice queryIntentContentProviders(Intent intent, String type, long flags, int userId) {
        Broker.who("package.queryIntentContentProviders");
        long f = updateFlags(flags);
        java.util.function.Function<Pkg, List<PackageParser.Provider>> on = k -> { List<PackageParser.Provider> l = new ArrayList<>(); for (PackageParser.Provider x : k.p.providers) if (enabled(x)) l.add(x); return l; };
        return new ParceledListSlice<>(match(intent, type, f, on, (x, fi) -> {
            ResolveInfo ri = new ResolveInfo();
            ri.userHandle = UserHandle.of(0);
            ri.providerInfo = PackageParser.generateProviderInfo(x, (int) f, FrameworkPackageUserState.DEFAULT, userId);
            if (fi != null) { ri.priority = fi.getPriority(); if ((f & PackageManager.GET_RESOLVED_FILTER) != 0) ri.filter = fi; }
            return ri;
        }));
    }
    /** Manifest receivers matching the intent (as ComponentResolver.queryReceivers), by priority. */
    List<ResolveInfo> queryReceivers(Intent intent, String type, long flags, int userId) {
        long f = updateFlags(flags);
        return match(intent, type, f, k -> k.p.receivers, (a, fi) -> resolveInfo(a, fi, f, userId));
    }
    /** Services matching the intent (as ComponentResolver.queryServices), by priority. */
    List<ResolveInfo> queryServices(Intent intent, String type, long flags, int userId) {
        long f = updateFlags(flags);
        return match(intent, type, f, k -> k.p.services, (x, fi) -> {
            ResolveInfo ri = new ResolveInfo();
            ri.userHandle = UserHandle.of(0);
            ri.serviceInfo = PackageParser.generateServiceInfo(x, (int) f, FrameworkPackageUserState.DEFAULT, userId);
            if (fi != null) { ri.priority = fi.getPriority(); if ((f & PackageManager.GET_RESOLVED_FILTER) != 0) ri.filter = fi; }
            return ri;
        });
    }

    /** Components of one kind matching the intent: explicit component, else every IntentFilter that matches. */
    <C extends PackageParser.Component<? extends PackageParser.IntentInfo>> List<ResolveInfo> match(Intent intent, String type, long flags,
            java.util.function.Function<Pkg, List<C>> kind, java.util.function.BiFunction<C, PackageParser.IntentInfo, ResolveInfo> info) {
        List<ResolveInfo> out = new ArrayList<>();
        ComponentName cn = intent.getComponent();
        for (Pkg k : byName.values()) {
            if (cn != null ? !cn.getPackageName().equals(k.name) : intent.getPackage() != null && !intent.getPackage().equals(k.name)) continue;
            for (C c : kind.apply(k)) {
                if (cn != null) {
                    if (c.className.equals(cn.getClassName())) { ResolveInfo r = info.apply(c, null); if (matches(r, flags)) out.add(r); }
                    continue;
                }
                for (PackageParser.IntentInfo fi : c.intents) {
                    if (fi.match(intent.getAction(), type != null ? type : intent.getType(), intent.getScheme(), intent.getData(),
                            intent.getCategories(), "ahl") < 0) continue;
                    ResolveInfo r = info.apply(c, fi);
                    if (matches(r, flags)) out.add(r);
                    break;
                }
            }
        }
        out.sort((x, y) -> y.priority - x.priority);
        return out;
    }

    /** Activities matching the intent: explicit component, else every IntentFilter that matches (IntentFilter.match). */
    List<ResolveInfo> query(Intent intent, String type, long flags, int userId) {
        flags = updateFlags(flags);
        List<ResolveInfo> out = new ArrayList<>();
        ComponentName cn = intent.getComponent();
        for (Pkg k : byName.values()) {
            if (cn != null ? !cn.getPackageName().equals(k.name) : intent.getPackage() != null && !intent.getPackage().equals(k.name)) continue;
            for (PackageParser.Activity a : k.p.activities) {
                if (cn != null) {
                    if (a.className.equals(cn.getClassName())) { ResolveInfo r = resolveInfo(a, null, flags, userId); if (matches(r, flags)) out.add(r); }
                    continue;
                }
                for (PackageParser.ActivityIntentInfo f : a.intents) {
                    if ((flags & PackageManager.MATCH_DEFAULT_ONLY) != 0 && !f.hasCategory(Intent.CATEGORY_DEFAULT)) continue;
                    int m = f.match(intent.getAction(), type, intent.getScheme(), intent.getData(), intent.getCategories(), "ahl");
                    if (m < 0) continue;
                    ResolveInfo ri = resolveInfo(a, f, flags, userId);
                    ri.match = m;
                    if (matches(ri, flags)) out.add(ri);
                    break;
                }
            }
        }
        out.sort((x, y) -> y.priority - x.priority);
        return out;
    }

    ResolveInfo resolveInfo(PackageParser.Activity a, PackageParser.IntentInfo f, long flags, int userId) {
        ResolveInfo ri = new ResolveInfo();
        ri.userHandle = UserHandle.of(0);
        ri.activityInfo = PackageParser.generateActivityInfo(a, (int) flags, FrameworkPackageUserState.DEFAULT, userId);
        if (f != null) {
            if ((flags & PackageManager.GET_RESOLVED_FILTER) != 0) ri.filter = f;
            ri.priority = f.getPriority(); ri.isDefault = f.hasCategory(Intent.CATEGORY_DEFAULT);
            ri.labelRes = f.labelRes; ri.nonLocalizedLabel = f.nonLocalizedLabel; ri.icon = f.icon;
        }
        return ri;
    }
}
