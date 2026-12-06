package ahl;

import android.content.Intent;
import android.content.IntentSender;
import android.content.pm.IPackageInstallerCallback;
import android.content.pm.IPackageInstallerSession;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.content.pm.PackageParser;
import android.content.pm.ParceledListSlice;
import android.content.pm.VersionedPackage;
import android.content.pm.parsing.ApkLite;
import android.content.pm.parsing.ApkLiteParseUtils;
import android.content.pm.parsing.result.ParseResult;
import android.content.pm.parsing.result.ParseTypeImpl;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.FileBridge;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.os.UserHandle;
import android.system.Os;
import android.system.OsConstants;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * PackageInstaller ("package" -> getPackageInstaller), as PackageInstallerService/PackageInstallerSession: sessions
 * staged in /data/app/vmdlID.tmp (the registry), written through FileBridge (the client's openWrite stream), checked
 * at commit as validateApkInstallLocked does (one base, same package and version in every part, no split twice,
 * required splits present, certificates of every part as the base's, an update signed as the installed package, no
 * version downgrade, a target SDK not below the minimum unless the session may bypass that), then installed as
 * /data/app/PACKAGE (base.apk, split_NAME.apk). Results go to the session's IntentSender with the extras of PackageInstallerSession.sendOnPackageInstalled; package broadcasts as
 * BroadcastHelper (PACKAGE_ADDED/REPLACED, PACKAGE_REMOVED/FULLY_REMOVED). An installer holding INSTALL_PACKAGES (a
 * privileged app on the privapp allowlist, the shell) needs no user action; others get STATUS_PENDING_USER_ACTION
 * with ACTION_CONFIRM_INSTALL for the starter app, which asks. Uninstall with DELETE_PACKAGES
 * directly, else STATUS_PENDING_USER_ACTION with ACTION_UNINSTALL_PACKAGE (the starter app too). Only user 0, MODE_FULL_INSTALL, no
 * multi-package/staged sessions, no install constraints, no verification.
 */
final class Installs extends android.content.pm.IPackageInstaller.Stub {
    final Pm pm;
    final Map<Integer, Session> sessions = new ConcurrentHashMap<>();
    final List<IPackageInstallerCallback> callbacks = new ArrayList<>();
    static final Random RNG = new java.security.SecureRandom();
    /** installs and uninstalls one after the other (PackageManagerService mInstallLock) */
    static final Object INSTALL_LOCK = new Object();
    /** SilentUpdatePolicy: the last update without user action of "installer/package" (uptime) */
    static final Map<String, Long> SILENT_UPDATES = new ConcurrentHashMap<>();
    static final long SILENT_UPDATE_THROTTLE_MS = 30_000;
    static final java.util.concurrent.ExecutorService WORK =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> new Thread(() -> {
                android.os.Looper.prepare();   // framework code on this thread (icons for desktop entries) creates Handlers
                r.run();
            }, "package-installer"));

    Installs(Pm pm) {
        super(Broker.ENF); this.pm = pm;
        Broker.PENDING.add(() -> sessions.values().stream().anyMatch(s -> s.committed && !s.asking));   // an install runs
    }

    @Override public boolean onTransact(int code, android.os.Parcel d, android.os.Parcel r, int f) throws android.os.RemoteException {
        try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
    }

    /** As PackageInstallerService at boot: staging dirs of an earlier run are removed. */
    static void cleanStaging(String reg) {
        File[] l = new File(reg).listFiles();
        if (l != null) for (File f : l) if (f.getName().startsWith("vmdl") || f.getName().startsWith(".old-")) delete(f);
    }

    /** Deletes a tree without following symlinks (the registry and the broker's data hold no mounts). */
    static void delete(File f) {
        Path p = f.toPath();
        if (!Files.exists(p, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return;
        try (java.util.stream.Stream<Path> s = Files.walk(p)) {
            s.sorted(Comparator.reverseOrder()).forEach(x -> x.toFile().delete());
        } catch (IOException | RuntimeException e) { D.log("broker: cannot delete " + f + ": " + e); }
    }

    static boolean holds(String perm, int uid, int pid) {
        return Am.checkComponentPermission(perm, pid, uid, 0, -1, true) == PackageManager.PERMISSION_GRANTED;
    }

    /** AppOpsManager.checkPackage: the caller's package must be the one it names (the shell: com.android.shell). */
    String callerPackage(int uid, String named) {
        if (UserHandle.getAppId(uid) == Process.SHELL_UID || uid == Process.ROOT_UID) return "com.android.shell";
        Pm.Pkg k = pm.forUid(uid);
        if (k == null || !k.name.equals(named)) throw new SecurityException("Package " + named + " does not belong to " + uid);
        return named;
    }

    final class Session extends IPackageInstallerSession.Stub {
        final int id; final PackageInstaller.SessionParams params; final int installerUid; final String installer;
        final File dir; final long created = System.currentTimeMillis();
        final List<FileBridge> bridges = new ArrayList<>();
        volatile boolean sealed, committed, destroyed, permissionsAccepted;
        volatile boolean asking;
        volatile float progress; String pkgName; IntentSender receiver;

        Session(int id, PackageInstaller.SessionParams params, int uid, String installer) {
            super(Broker.ENF);
            this.id = id; this.params = params; this.installerUid = uid; this.installer = installer;
            dir = new File(pm.reg, "vmdl" + id + ".tmp");
        }
        @Override public boolean onTransact(int code, android.os.Parcel d, android.os.Parcel r, int f) throws android.os.RemoteException {
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
        }
        void caller() {   // PackageInstallerSession.assertCallerIsOwnerOrRoot
            int uid = Binder.getCallingUid();
            if (uid != installerUid && uid != Process.ROOT_UID && uid != Process.myUid()) throw new SecurityException("Session does not belong to uid " + uid);
        }
        void open() {
            if (sealed) throw new SecurityException("Session " + id + " is sealed");
            if (destroyed) throw new IllegalStateException("Session " + id + " destroyed");
        }
        public void setClientProgress(float p) { caller(); progress = p; }
        public void addClientProgress(float p) { caller(); progress += p; }
        public String[] getNames() { caller(); String[] l = dir.list(); return l == null ? new String[0] : l; }

        /** doWriteInternal: the file in the stage dir, written by the client through a FileBridge (fw.revocable_fd off). */
        public ParcelFileDescriptor openWrite(String name, long offset, long length) {
            caller();
            if (!android.os.FileUtils.isValidExtFilename(name)) throw new IllegalArgumentException("Invalid name: " + name);
            synchronized (this) {
                open();
                try {
                    dir.mkdirs();
                    java.io.FileDescriptor fd = Os.open(new File(dir, name).getPath(), OsConstants.O_CREAT | OsConstants.O_WRONLY, 0644);
                    if (offset > 0) Os.lseek(fd, offset, OsConstants.SEEK_SET);
                    FileBridge b = new FileBridge();
                    b.setTargetFile(new ParcelFileDescriptor(fd));
                    b.start(); bridges.add(b);
                    return b.getClientSocket();
                } catch (android.system.ErrnoException e) { throw new IllegalStateException("Failed to write " + name + ": " + e, e); }
            }
        }
        /** write: the client's file descriptor copied into the stage dir (pm install-write with a file). */
        public void write(String name, long offset, long length, ParcelFileDescriptor in) {
            caller();
            if (!android.os.FileUtils.isValidExtFilename(name)) throw new IllegalArgumentException("Invalid name: " + name);
            synchronized (this) { open(); dir.mkdirs(); }
            try (java.io.InputStream i = new ParcelFileDescriptor.AutoCloseInputStream(in);
                 java.io.RandomAccessFile o = new java.io.RandomAccessFile(new File(dir, name), "rw")) {
                o.seek(Math.max(offset, 0));
                byte[] buf = new byte[1 << 16];
                for (int n; (n = i.read(buf)) > 0; ) o.write(buf, 0, n);
            } catch (IOException e) { throw new IllegalStateException("Failed to write " + name + ": " + e, e); }
        }
        public void close() { caller(); }
        public void seal() { caller(); sealed = true; }
        public java.util.List<String> fetchPackageNames() { return pkgName == null ? List.of() : List.of(pkgName); }
        public boolean isMultiPackage() { return params.isMultiPackage; }
        public int[] getChildSessionIds() { return new int[0]; }
        public int getParentSessionId() { return PackageInstaller.SessionInfo.INVALID_ID; }
        public boolean isStaged() { return params.isStaged; }
        public boolean isApplicationEnabledSettingPersistent() { return params.applicationEnabledSettingPersistent; }
        public boolean isRequestUpdateOwnership() { return (params.installFlags & PackageManager.INSTALL_REQUEST_UPDATE_OWNERSHIP) != 0; }
        /** child sessions: only a multi-package session has them, and createSession makes none */
        public void addChildSessionId(int child) { throw new IllegalStateException("Single-session " + id + " can't have child."); }
        public void removeChildSessionId(int child) { caller(); synchronized (this) { open(); } }
        /** openRead: a file written to the session so far */
        public ParcelFileDescriptor openRead(String name) {
            caller();
            if (!android.os.FileUtils.isValidExtFilename(name)) throw new IllegalArgumentException("Invalid name: " + name);
            synchronized (this) {
                if (committed || destroyed) throw new SecurityException("Session " + id + " is " + (destroyed ? "destroyed" : "committed"));
                try { return ParcelFileDescriptor.open(new File(dir, name), ParcelFileDescriptor.MODE_READ_ONLY); }
                catch (IOException e) { throw new IllegalStateException(e.getMessage(), e); }
            }
        }
        /** The app metadata (PackageInstaller.Session.setAppMetadata): a file of the session (APP_METADATA_FILE_NAME) */
        static final String APP_METADATA = "app.metadata";
        public ParcelFileDescriptor openWriteAppMetadata() { return openWrite(APP_METADATA, 0, -1); }
        public ParcelFileDescriptor getAppMetadataFd() {
            caller();
            File f = new File(dir, APP_METADATA);
            if (committed || destroyed || !f.exists()) return null;
            try { return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY); } catch (IOException e) { throw new IllegalStateException(e.getMessage(), e); }
        }
        public void removeAppMetadata() { new File(dir, APP_METADATA).delete(); }
        /** requestChecksums of a file written to the session: ApkChecksums as for an installed package */
        public void requestChecksums(String name, int optional, int required, List trusted, android.content.pm.IOnChecksumsReadyListener l) {
            caller();
            File f = new File(dir, name);
            if (!f.exists()) throw new android.os.ParcelableException(new java.io.FileNotFoundException(f.getPath()));
            android.content.pm.ApplicationInfo ai = new android.content.pm.ApplicationInfo(); ai.sourceDir = f.getPath();
            android.content.Context c;
            try { c = D.systemContext(); } catch (Throwable e) { throw new IllegalStateException(e); }
            com.android.server.pm.AhlChecksums.request(c, ai, null, false, optional, required, trusted, l);
        }
        /** requestUserPreapproval: pre-approval needs the installer app's support (isPreapprovalRequestAvailable); not here */
        public void requestUserPreapproval(PackageInstaller.PreapprovalDetails details, IntentSender receiver) {
            caller();
            java.util.Objects.requireNonNull(details); java.util.Objects.requireNonNull(receiver);
            send(receiver, new Intent().putExtra(PackageInstaller.EXTRA_SESSION_ID, id).putExtra(PackageInstaller.EXTRA_PRE_APPROVAL, true)
                    .putExtra(PackageInstaller.EXTRA_STATUS, PackageManager.installStatusToPublicStatus(PackageManager.INSTALL_FAILED_PRE_APPROVAL_NOT_AVAILABLE))
                    .putExtra(PackageInstaller.EXTRA_STATUS_MESSAGE, "Request user pre-approval is currently not available.")
                    .putExtra(PackageInstaller.EXTRA_LEGACY_STATUS, PackageManager.INSTALL_FAILED_PRE_APPROVAL_NOT_AVAILABLE));
        }
        public int getInstallFlags() { return params.installFlags; }
        public void abandon() {
            caller();
            destroy();
            if (committed) result(PackageManager.INSTALL_FAILED_ABORTED, "Session was abandoned", null);
        }
        void destroy() {
            destroyed = true; sessions.remove(id);
            synchronized (this) { for (FileBridge b : bridges) b.forceClose(); }
            delete(dir);
            finished(id, false);
        }

        /** commit: sealed; every write stream closed; then the install (or the user's confirmation first). */
        public void commit(IntentSender statusReceiver, boolean forTransfer) {
            caller();
            synchronized (this) {
                if (committed) throw new IllegalStateException("Session " + id + " already committed");
                for (FileBridge b : bridges) if (!b.isClosed()) throw new SecurityException("Files still open");
                sealed = committed = true; receiver = statusReceiver;
            }
            int uid = Binder.getCallingUid(), pid = Binder.getCallingPid();
            if (!permissionsAccepted && userActionRequired(uid, pid)) {
                Intent confirm = new Intent(PackageInstaller.ACTION_CONFIRM_INSTALL).setPackage(AppConfig.STARTER).putExtra(PackageInstaller.EXTRA_SESSION_ID, id);
                confirm.setIdentifier(String.valueOf(id));   // one task for each (filterEquals)
                Intent fillIn = new Intent().putExtra(PackageInstaller.EXTRA_SESSION_ID, id)
                        .putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_PENDING_USER_ACTION).putExtra(Intent.EXTRA_INTENT, confirm);
                D.log("broker: session " + id + " of " + installer + ": user action required (no INSTALL_PACKAGES)");
                asking = true;
                send(receiver, fillIn);
                return;
            }
            WORK.execute(this::install);
        }

        /** computeUserActionRequirement and checkUserActionRequirement: an installer with INSTALL_PACKAGES installs
         *  without asking the user; so does one that asked for no user action (USER_ACTION_NOT_REQUIRED) and holds
         *  UPDATE_PACKAGES_WITHOUT_USER_ACTION, for an update of an app it installed (installer of record) or of itself,
         *  when the new version targets API 34 or higher (SILENT_INSTALL_ALLOWED) and not twice within 30 s
         *  (SilentUpdatePolicy). Everyone else: the user is asked (the PackageInstaller app checks the unknown source). */
        boolean userActionRequired(int uid, int pid) {
            if (holds(android.Manifest.permission.INSTALL_PACKAGES, uid, pid)) return false;
            if (params.requireUserAction != PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED
                    || !holds(android.Manifest.permission.UPDATE_PACKAGES_WITHOUT_USER_ACTION, uid, pid)) return true;
            ApkLite base = null;
            File[] files = dir.listFiles();
            for (File f : files == null ? new File[0] : files) {
                ParseResult<ApkLite> r = ApkLiteParseUtils.parseApkLite(ParseTypeImpl.forDefaultParsing().reset(), f, 0);
                if (!r.isError() && r.getResult().getSplitName() == null) { base = r.getResult(); break; }
            }
            if (base == null) return true;   // the install fails later with its reason
            Pm.Pkg k = pm.byName.get(base.getPackageName());
            boolean update = k != null && k.p != null;
            if (!update || !(installer.equals(k.installer) || k.uid == installerUid)
                    || base.getTargetSdkVersion() < android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return true;
            String key = installer + "/" + base.getPackageName();
            long now = android.os.SystemClock.uptimeMillis();
            Long last = SILENT_UPDATES.get(key);
            if (last != null && now - last <= SILENT_UPDATE_THROTTLE_MS) return true;
            SILENT_UPDATES.put(key, now);
            D.log("broker: session " + id + " of " + installer + ": update of " + base.getPackageName() + " without user action");
            return false;
        }

        void install() {
            int[] code = {PackageManager.INSTALL_SUCCEEDED}; String[] msg = {null}; Bundle extras = new Bundle();
            long t0 = System.nanoTime();
            try {
                synchronized (INSTALL_LOCK) { installLocked(extras); }
            } catch (PackageManagerException e) { code[0] = e.code; msg[0] = e.getMessage(); }
            catch (PackageParser.PackageParserException e) { code[0] = e.error; msg[0] = e.getMessage(); }
            // also Errors (a missing native: UnsatisfiedLinkError): the session ends with a status, the client never waits forever
            catch (Exception | Error e) { code[0] = PackageManager.INSTALL_FAILED_INTERNAL_ERROR; msg[0] = String.valueOf(e); D.log("broker: install: " + android.util.Log.getStackTraceString(e)); }
            if (code[0] == PackageManager.INSTALL_SUCCEEDED) Dexopt.installed(pm.byName.get(pkgName));
            D.log("broker: session " + id + " of " + installer + " -> " + PackageManager.installStatusToString(code[0], msg[0]) + " (" + D.ms(t0) + " ms)");
            destroyed = true; sessions.remove(id); delete(dir);
            finished(id, code[0] == PackageManager.INSTALL_SUCCEEDED);
            result(code[0], msg[0], extras);
        }

        /** sendOnPackageInstalled */
        void result(int code, String msg, Bundle extras) {
            Intent fillIn = new Intent().putExtra(PackageInstaller.EXTRA_PACKAGE_NAME, pkgName).putExtra(PackageInstaller.EXTRA_SESSION_ID, id)
                    .putExtra(PackageInstaller.EXTRA_STATUS, PackageManager.installStatusToPublicStatus(code))
                    .putExtra(PackageInstaller.EXTRA_STATUS_MESSAGE, PackageManager.installStatusToString(code, msg))
                    .putExtra(PackageInstaller.EXTRA_LEGACY_STATUS, code);
            if (extras != null && extras.getString(PackageManager.EXTRA_FAILURE_EXISTING_PACKAGE) != null)
                fillIn.putExtra(PackageInstaller.EXTRA_OTHER_PACKAGE_NAME, extras.getString(PackageManager.EXTRA_FAILURE_EXISTING_PACKAGE));
            send(receiver, fillIn);
        }

        void installLocked(Bundle extras) throws Exception {
            File[] files = dir.listFiles();
            if (files == null || files.length == 0) throw new PackageManagerException(PackageManager.INSTALL_FAILED_INVALID_APK, "No packages staged in " + dir);
            // validateApkInstallLocked: parse every staged file (certificates verified)
            ApkLite base = null; Map<String, ApkLite> splits = new TreeMap<>(); Map<ApkLite, File> fileOf = new HashMap<>();
            for (File f : files) {
                ParseResult<ApkLite> r = ApkLiteParseUtils.parseApkLite(ParseTypeImpl.forDefaultParsing().reset(), f,
                        com.android.internal.pm.pkg.parsing.ParsingPackageUtils.PARSE_COLLECT_CERTIFICATES);
                if (r.isError()) throw new PackageManagerException(r.getErrorCode(), "Failed to parse " + f.getName() + ": " + r.getErrorMessage());
                ApkLite a = r.getResult(); fileOf.put(a, f);
                if (pkgName == null) pkgName = a.getPackageName();
                if (!pkgName.equals(a.getPackageName())) throw new PackageManagerException(PackageManager.INSTALL_FAILED_INVALID_APK,
                        "Inconsistent package " + a.getPackageName() + " in " + f.getName() + "; expected " + pkgName);
                if (a.getSplitName() == null) {
                    if (base != null) throw new PackageManagerException(PackageManager.INSTALL_FAILED_INVALID_APK, "Base was defined multiple times");
                    base = a;
                } else if (splits.put(a.getSplitName(), a) != null)
                    throw new PackageManagerException(PackageManager.INSTALL_FAILED_INVALID_APK, "Split " + a.getSplitName() + " was defined multiple times");
            }
            if (base == null) throw new PackageManagerException(PackageManager.INSTALL_FAILED_INVALID_APK, "Full install must include a base package");
            // InstallPackageHelper.preparePackageLI: no app below the minimum target SDK, unless the session may bypass it
            if ((params.installFlags & PackageManager.INSTALL_BYPASS_LOW_TARGET_SDK_BLOCK) == 0 && base.getTargetSdkVersion() < MIN_INSTALLABLE_TARGET_SDK) {
                D.log("broker: app " + pkgName + " targets deprecated sdk version");
                throw new PackageManagerException(PackageManager.INSTALL_FAILED_DEPRECATED_SDK_VERSION, "App package must target at least SDK version "
                        + MIN_INSTALLABLE_TARGET_SDK + ", but found " + base.getTargetSdkVersion());
            }
            for (ApkLite a : splits.values()) {
                if (a.getLongVersionCode() != base.getLongVersionCode()) throw new PackageManagerException(PackageManager.INSTALL_FAILED_INVALID_APK,
                        "Inconsistent version " + a.getLongVersionCode() + " in " + fileOf.get(a).getName() + "; expected " + base.getLongVersionCode());
                if (!base.getSigningDetails().signaturesMatchExactly(a.getSigningDetails()))
                    throw new PackageManagerException(PackageManager.INSTALL_FAILED_INVALID_APK, "Inconsistent signing in " + fileOf.get(a).getName());
            }
            Set<String> types = new HashSet<>();
            for (ApkLite a : splits.values()) if (a.getSplitTypes() != null) types.addAll(a.getSplitTypes());
            if (base.isSplitRequired() && (splits.isEmpty() || (base.getRequiredSplitTypes() != null && !types.containsAll(base.getRequiredSplitTypes()))))
                throw new PackageManagerException(PackageManager.INSTALL_FAILED_MISSING_SPLIT, "Missing split for " + pkgName);
            Pm.Pkg old = pm.byName.get(pkgName);
            Pm.Pkg was = old != null ? old : pm.kept.get(pkgName);   // what it was: installed, or uninstalled with its data kept
            if (old == null && was != null) {   // as for an update: the data belongs to whoever signed it
                if (!was.kept.substring(was.kept.indexOf(':') + 1).equals(signers(base.getSigningDetails().getSignatures()))) throw new PackageManagerException(
                        PackageManager.INSTALL_FAILED_UPDATE_INCOMPATIBLE, "Existing package " + pkgName + " signatures do not match newer version; ignoring!");
                long v = Long.parseLong(was.kept.substring(0, was.kept.indexOf(':')));
                if (base.getLongVersionCode() < v && (params.installFlags & PackageManager.INSTALL_REQUEST_DOWNGRADE) == 0)
                    throw new PackageManagerException(PackageManager.INSTALL_FAILED_VERSION_DOWNGRADE, "Downgrade detected: Update version code "
                            + base.getLongVersionCode() + " is older than that of the kept data " + v);
            }
            if (old != null) {   // an update: same certificates (no key rotation here), no downgrade
                if (old.p.mSigningDetails.signatures == null || !new android.util.ArraySet<>(old.p.mSigningDetails.signatures)
                        .equals(new android.util.ArraySet<>(base.getSigningDetails().getSignatures()))) {
                    extras.putString(PackageManager.EXTRA_FAILURE_EXISTING_PACKAGE, pkgName);
                    throw new PackageManagerException(PackageManager.INSTALL_FAILED_UPDATE_INCOMPATIBLE,
                            "Existing package " + pkgName + " signatures do not match newer version; ignoring!");
                }
                if (base.getLongVersionCode() < old.p.getLongVersionCode() && (params.installFlags & PackageManager.INSTALL_REQUEST_DOWNGRADE) == 0)
                    throw new PackageManagerException(PackageManager.INSTALL_FAILED_VERSION_DOWNGRADE, "Downgrade detected: Update version code "
                            + base.getLongVersionCode() + " is older than current " + old.p.getLongVersionCode());
            }
            // the package dir: base.apk, split_NAME.apk (as PackageInstallerSession names them)
            File code = new File(pm.reg, "vmdl" + id + ".pkg");
            code.mkdirs();
            Files.move(fileOf.get(base).toPath(), new File(code, "base.apk").toPath());
            for (ApkLite a : splits.values()) Files.move(fileOf.get(a).toPath(), new File(code, "split_" + a.getSplitName() + ".apk").toPath());
            for (File f : code.listFiles()) f.setReadable(true, false);
            SharedLibs.apply(new android.content.pm.PackageParser().parsePackage(code, 0), old != null && old.priv);   // those it requires are there
            // the old one's processes end (an update kills the app, as installPackageLI without DONT_KILL_APP)
            if (old != null) Am.forceStop(pkgName, "update");
            File dest = new File(pm.reg, pkgName), aside = new File(pm.reg, ".old-" + id);
            if (dest.exists()) Files.move(dest.toPath(), aside.toPath());
            Files.move(code.toPath(), dest.toPath());
            delete(aside);
            delete(new File("/data/app-lib/" + pkgName));   // the new libraries only
            Pm.Pkg k = new Pm.Pkg(); k.name = pkgName;
            k.uid = was != null ? was.uid : newUid();
            long now = System.currentTimeMillis();
            k.installer = installer; k.firstInstall = old != null ? old.firstInstall : now; k.lastUpdate = now;
            k.abi = params.abiOverride;
            if (was != null) k.runtime = was.runtime;
            if (old != null) { k.priv = old.priv; k.started = old.started; k.category = old.category; }
            try {
                pm.scan(k, true);
                if (k.noAbi) throw new PackageManagerException(PackageManager.INSTALL_FAILED_NO_MATCHING_ABIS,
                        "Failed to extract native libraries, res=" + PackageManager.INSTALL_FAILED_NO_MATCHING_ABIS);
            }
            catch (Exception e) {   // not installable after all: nothing of it stays (an update: the old one is gone too)
                delete(dest); Signers.forget(pkgName); if (old != null) { pm.unpublish(old); pm.saveConf(); }
                throw e;
            }
            pm.kept.remove(pkgName);
            pm.publish(k);
            Broker.rt.load();   // runtime decisions kept over an update (runtime-permissions.txt)
            pm.saveConf();
            Zygote.viewUpdate(pkgName);   // before PACKAGE_ADDED: launchers read its label and icon then
            D.log("broker: installed " + k.name + " uid " + k.uid + " versionCode " + k.p.mVersionCode
                    + (k.p.splitNames != null ? " splits " + Arrays.toString(k.p.splitNames) : "") + " by " + installer + (old != null ? " (update)" : ""));
            Bundle b = new Bundle(); b.putInt(Intent.EXTRA_UID, k.uid);
            if (old != null) b.putBoolean(Intent.EXTRA_REPLACING, true);
            if (old != null) packageBroadcast(Intent.ACTION_PACKAGE_REMOVED, pkgName, b);
            packageBroadcast(Intent.ACTION_PACKAGE_ADDED, pkgName, b);
            if (old != null) packageBroadcast(Intent.ACTION_PACKAGE_REPLACED, pkgName, b);
            DesktopEntries.installed(k);
            Pm.collectGarbage();
        }
    }

    /** A free app id: the lowest from FIRST_APPLICATION_UID that no package has (and none had since the broker started:
     *  its socket may still be served). */
    final Set<Integer> retired = ConcurrentHashMap.newKeySet();
    int newUid() {
        Set<Integer> used = new HashSet<>(pm.byUid.keySet()); used.addAll(retired);
        for (Pm.Pkg k : pm.kept.values()) used.add(k.uid);
        for (int u = Process.FIRST_APPLICATION_UID; u <= Process.LAST_APPLICATION_UID; u++) if (!used.contains(u)) return u;
        throw new IllegalStateException("no free uid");
    }

    static final class PackageManagerException extends Exception {
        final int code;
        PackageManagerException(int code, String msg) { super(msg); this.code = code; }
    }

    /** IntentSender.sendIntent from the system: our PendingIntents (fillIn merged as for any sender) or the shell's own sender. */
    static void send(IntentSender target, Intent fillIn) {
        if (target == null) return;
        long id = Binder.clearCallingIdentity();
        try { target.getTarget().send(0, fillIn, null, null, null, null, null); }
        catch (android.os.RemoteException | RuntimeException e) { D.log("broker: status not delivered: " + e); }
        finally { Binder.restoreCallingIdentity(id); }
    }

    /** BroadcastHelper.sendPackageBroadcast: data package:NAME, from the system, also to stopped/background apps. */
    static void packageBroadcast(String action, String pkg, Bundle extras) {
        Intent i = new Intent(action, Uri.fromParts("package", pkg, null)).putExtras(extras).addFlags(Intent.FLAG_RECEIVER_INCLUDE_BACKGROUND);
        Am.pm.notifyMonitors(i);
        if (Intent.ACTION_PACKAGE_ADDED.equals(action) || Intent.ACTION_PACKAGE_REMOVED.equals(action) && !extras.getBoolean(Intent.EXTRA_REPLACING))
            Roles.maybeGrantDefaultRoles();   // RoleService's package receiver
        long id = Binder.clearCallingIdentity();
        try { BroadcastQueue.broadcast(null, i, null, null, 0, null, null, null, null, null, false, false, Process.myUid(), Process.myPid(), 0); }
        finally { Binder.restoreCallingIdentity(id); }
    }

    // --- IPackageInstaller ---

    public int createSession(PackageInstaller.SessionParams params, String installerPackageName, String attributionTag, int userId) {
        Broker.who("package.installer.createSession");
        RuntimePermissions.user(userId);
        int uid = Binder.getCallingUid();
        String installer = callerPackage(uid, installerPackageName);
        if (UserHandle.getAppId(uid) == Process.SHELL_UID) params.installFlags |= PackageManager.INSTALL_FROM_ADB;
        // createSessionInternal: only the system, root and the shell keep the bypass of the low target SDK block (not every
        // app on a debuggable build); besides them the starter app, the system's installer, after the user confirmed it
        if ((params.installFlags & PackageManager.INSTALL_BYPASS_LOW_TARGET_SDK_BLOCK) != 0 && !mayBypassLowTargetSdk(uid)) {
            params.installFlags &= ~PackageManager.INSTALL_BYPASS_LOW_TARGET_SDK_BLOCK;
            D.log("broker: " + installer + " uid " + uid + " may not bypass the low target SDK block: dropped");
        }
        if (params.mode != PackageInstaller.SessionParams.MODE_FULL_INSTALL)   // MODE_INHERIT_EXISTING (add splits): not built
            throw new IllegalArgumentException("Invalid install mode: " + params.mode);
        if (params.isMultiPackage || params.isStaged) throw new IllegalArgumentException("multi-package and staged sessions are not supported");
        int id;
        do id = RNG.nextInt(Integer.MAX_VALUE - 1) + 1; while (sessions.containsKey(id));
        Session s = new Session(id, params, uid, installer);
        sessions.put(id, s);
        D.log("broker: session " + id + " created by " + installer + " uid " + uid);
        synchronized (callbacks) { for (IPackageInstallerCallback c : callbacks) try { c.onSessionCreated(id); } catch (android.os.RemoteException e) {} }
        return id;
    }
    /** PackageManagerService.MIN_INSTALLABLE_TARGET_SDK, by the aconfig flag min_target_sdk_24 (the framework's generated
     *  flag code: not on the broker's compile class path, as in Pm) */
    static final int MIN_INSTALLABLE_TARGET_SDK = minTargetSdk24() ? android.os.Build.VERSION_CODES.N : android.os.Build.VERSION_CODES.M;
    static boolean minTargetSdk24() {
        // framework.jar has its copy of the flag package renamed (jarjar) to hidden_from_bootclasspath
        for (String c : new String[] {"com.android.internal.hidden_from_bootclasspath.android.content.pm.Flags", "android.content.pm.Flags"}) {
            try { return (Boolean) Class.forName(c).getMethod("minTargetSdk24").invoke(null); }
            catch (ReflectiveOperationException | RuntimeException e) { /* next */ }
        }
        return false;
    }

    /** isSystemOrRootOrShell, or the starter app (privileged, on the privapp allowlist) */
    boolean mayBypassLowTargetSdk(int uid) {
        int app = UserHandle.getAppId(uid);
        if (app == Process.SYSTEM_UID || app == Process.ROOT_UID || app == Process.SHELL_UID) return true;
        Pm.Pkg k = pm.forUid(uid);
        return k != null && k.priv && k.name.equals(AppConfig.STARTER);
    }

    Session session(int id) {
        Session s = sessions.get(id);
        if (s == null) throw new SecurityException("Caller has no access to session " + id);
        s.caller();
        return s;
    }
    public IPackageInstallerSession openSession(int id) { Session s = session(id); s.open(); return s; }
    public void abandonSession(int id) { session(id).abandon(); }
    public PackageInstaller.SessionInfo getSessionInfo(int id) { Session s = sessions.get(id); return s == null ? null : info(s); }
    PackageInstaller.SessionInfo info(Session s) {
        PackageInstaller.SessionInfo i = new PackageInstaller.SessionInfo();
        i.sessionId = s.id; i.userId = 0; i.installerPackageName = s.installer; i.installerUid = s.installerUid; i.progress = s.progress;
        i.sealed = s.sealed; i.isCommitted = s.committed; i.active = !s.destroyed; i.mode = s.params.mode; i.sizeBytes = s.params.sizeBytes;
        i.appPackageName = s.pkgName != null ? s.pkgName : s.params.appPackageName; i.installFlags = s.params.installFlags;
        i.createdMillis = s.created; i.updatedMillis = s.created;
        return i;
    }
    public ParceledListSlice<PackageInstaller.SessionInfo> getAllSessions(int userId) {
        List<PackageInstaller.SessionInfo> l = new ArrayList<>();
        for (Session s : sessions.values()) l.add(info(s));
        return new ParceledListSlice<>(l);
    }
    /** staged sessions (installed at the next boot): createSession makes none */
    public ParceledListSlice<PackageInstaller.SessionInfo> getStagedSessions() { return ParceledListSlice.emptyList(); }
    /** PackageInstallerService.updateSessionAppIcon/Label: the installer's own session, not yet sealed */
    public void updateSessionAppIcon(int sid, android.graphics.Bitmap icon) {
        Session s = session(sid);
        if (s.installerUid != Binder.getCallingUid()) throw new SecurityException("Caller has no access to session " + sid);
        s.params.appIcon = icon; s.params.appIconLastModified = -1;
    }
    public void updateSessionAppLabel(int sid, String label) {
        Session s = session(sid);
        if (s.installerUid != Binder.getCallingUid()) throw new SecurityException("Caller has no access to session " + sid);
        s.params.appLabel = label;
    }
    public ParceledListSlice<PackageInstaller.SessionInfo> getMySessions(String installerPackageName, int userId) {
        String me = callerPackage(Binder.getCallingUid(), installerPackageName);
        List<PackageInstaller.SessionInfo> l = new ArrayList<>();
        for (Session s : sessions.values()) if (s.installer.equals(me)) l.add(info(s));
        return new ParceledListSlice<>(l);
    }
    public void registerCallback(IPackageInstallerCallback c, int userId) { synchronized (callbacks) { callbacks.add(c); } }
    public void unregisterCallback(IPackageInstallerCallback c) { synchronized (callbacks) { callbacks.removeIf(x -> x.asBinder() == c.asBinder()); } }
    void finished(int id, boolean ok) {
        synchronized (callbacks) { for (IPackageInstallerCallback c : callbacks) try { c.onSessionFinished(id, ok); } catch (android.os.RemoteException e) {} }
    }

    /** Who wants to know when the user uninstalled it (asked by the starter app). */
    final Map<String, IntentSender> asked = new ConcurrentHashMap<>();

    /** For the starter app's question: the app in a session that waits for the user. Not for an installer that does not
     *  declare REQUEST_INSTALL_PACKAGES (PackageInstallerActivity: ignored). */
    Bundle asked(int id) {
        Session s = sessions.get(id);
        Pm.Pkg by = s == null ? null : pm.forUid(s.installerUid);
        if (s == null || !s.asking || by == null || !by.p.requestedPermissions.contains(android.Manifest.permission.REQUEST_INSTALL_PACKAGES)) return null;
        android.content.pm.PackageManager m = Am.settings.getContext().getPackageManager();   // the system context
        File[] l = s.dir.listFiles();
        Bundle b = new Bundle();
        for (File f : l == null ? new File[0] : l) {
            android.content.pm.PackageInfo i = m.getPackageArchiveInfo(f.getPath(), 0);
            if (i == null) continue;
            i.applicationInfo.sourceDir = i.applicationInfo.publicSourceDir = f.getPath();
            b.putString("package", i.packageName); b.putString("version", i.versionName); b.putString("installer", s.installer);
            b.putString("label", i.applicationInfo.loadLabel(m).toString());
            break;
        }
        return b.isEmpty() ? null : b;
    }

    /** The PackageInstaller app's answer to ACTION_CONFIRM_INSTALL (INSTALL_PACKAGES). */
    public void setPermissionsResult(int id, boolean accepted) {
        if (!holds(android.Manifest.permission.INSTALL_PACKAGES, Binder.getCallingUid(), Binder.getCallingPid()))
            throw new SecurityException("setPermissionsResult requires " + android.Manifest.permission.INSTALL_PACKAGES);
        Session s = sessions.get(id);
        if (s == null || !s.asking) return;
        s.asking = false;
        if (accepted) { s.permissionsAccepted = true; WORK.execute(s::install); }
        else { s.destroy(); s.result(PackageManager.INSTALL_FAILED_ABORTED, "User rejected permissions", null); }
    }

    /** PackageInstallerService.uninstall: with DELETE_PACKAGES at once, else the user is asked (ACTION_UNINSTALL_PACKAGE). */
    public void uninstall(VersionedPackage vp, String callerPackageName, int flags, IntentSender statusReceiver, int userId) {
        Broker.who("package.installer.uninstall");
        RuntimePermissions.user(userId);
        int uid = Binder.getCallingUid(), pid = Binder.getCallingPid();
        callerPackage(uid, callerPackageName);
        String name = vp.getPackageName();
        if (!holds(android.Manifest.permission.DELETE_PACKAGES, uid, pid)) {
            Pm.Pkg me = pm.forUid(uid);
            if (me != null && me.p.applicationInfo.targetSdkVersion >= android.os.Build.VERSION_CODES.P
                    && !holds(android.Manifest.permission.REQUEST_DELETE_PACKAGES, uid, pid))
                throw new SecurityException("Neither user " + uid + " nor current process has " + android.Manifest.permission.REQUEST_DELETE_PACKAGES + ".");
            Intent ask = new Intent(Intent.ACTION_UNINSTALL_PACKAGE, Uri.fromParts("package", name, null)).setPackage(AppConfig.STARTER);
            if (statusReceiver != null) asked.put(name, statusReceiver);
            send(statusReceiver, new Intent().putExtra(PackageInstaller.EXTRA_PACKAGE_NAME, name)
                    .putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_PENDING_USER_ACTION).putExtra(Intent.EXTRA_INTENT, ask));
            return;
        }
        WORK.execute(() -> {
            int code;
            String msg = null;
            try { synchronized (INSTALL_LOCK) { code = deleteLocked(name, vp.getLongVersionCode(), (flags & PackageManager.DELETE_KEEP_DATA) != 0); } }
            catch (Exception | Error e) { code = PackageManager.DELETE_FAILED_INTERNAL_ERROR; msg = String.valueOf(e); D.log("broker: uninstall: " + android.util.Log.getStackTraceString(e)); }
            D.log("broker: uninstall " + name + " -> " + PackageManager.deleteStatusToString(code, msg));
            for (IntentSender to : new IntentSender[] {statusReceiver, code == PackageManager.DELETE_SUCCEEDED ? asked.remove(name) : null})
                send(to, new Intent().putExtra(PackageInstaller.EXTRA_PACKAGE_NAME, name)
                    .putExtra(PackageInstaller.EXTRA_STATUS, PackageManager.deleteStatusToPublicStatus(code))
                    .putExtra(PackageInstaller.EXTRA_STATUS_MESSAGE, PackageManager.deleteStatusToString(code, msg))
                    .putExtra(PackageInstaller.EXTRA_LEGACY_STATUS, code));
        });
    }

    /** deletePackageVersioned: processes, code, native libraries, desktop entry, broadcasts; and its data, keys, permission
     *  state, unless they are kept (DELETE_KEEP_DATA: a reinstall has the same uid and finds them). */
    int deleteLocked(String name, long version, boolean keep) {
        Pm.Pkg k = pm.byName.get(name);
        if (k == null && !keep && (k = pm.kept.remove(name)) != null) {   // only its data is left
            try { pm.saveConf(); } catch (IOException e) { D.log("broker: packages.conf not written: " + e); }
            delete(new File(pm.reg, name)); Signers.forget(name);   // not loaded (Pm.load)
            deleteData(k);
            return PackageManager.DELETE_SUCCEEDED;
        }
        if (k == null) return PackageManager.DELETE_FAILED_INTERNAL_ERROR;   // AOSP: "not installed" for the user
        if (version != PackageManager.VERSION_CODE_HIGHEST && k.p.getLongVersionCode() != version) return PackageManager.DELETE_FAILED_INTERNAL_ERROR;
        if (k.priv) return PackageManager.DELETE_FAILED_INTERNAL_ERROR;   // a system app (no updated system app to remove here)
        Am.stopAndWait(k, "uninstall");
        if (keep) {
            Pm.Pkg d = new Pm.Pkg(); d.name = name; d.uid = k.uid; d.runtime = k.runtime;
            d.kept = k.p.getLongVersionCode() + ":" + signers(k.p.mSigningDetails.signatures);
            pm.kept.put(name, d);
        } else retired.add(k.uid);
        forgetPending(k);
        pm.unpublish(k);
        try { pm.saveConf(); } catch (IOException e) { D.log("broker: packages.conf not written: " + e); }
        delete(new File(pm.reg, name));
        delete(new File("/data/app-lib/" + name));
        Signers.forget(name);
        delete(new File(System.getenv("AHL_RUN") + "/view/" + name));   // Flatpak: the package dirs it reads (box-flatpak.sh)
        Zygote.viewUpdate(name);
        if (!keep) deleteData(k);
        DesktopEntries.removed(name);
        Bundle b = new Bundle(); b.putInt(Intent.EXTRA_UID, k.uid); b.putBoolean(Intent.EXTRA_DATA_REMOVED, !keep); b.putBoolean(Intent.EXTRA_REMOVED_FOR_ALL_USERS, true);
        packageBroadcast(Intent.ACTION_PACKAGE_REMOVED, name, b);
        if (!keep) packageBroadcast(Intent.ACTION_PACKAGE_FULLY_REMOVED, name, b);
        return PackageManager.DELETE_SUCCEEDED;
    }

    /** SHA-256 of the signing certificates, sorted. */
    static String signers(android.content.pm.Signature[] l) {
        Set<String> s = new TreeSet<>();
        if (l != null) for (android.content.pm.Signature x : l) s.add(android.util.PackageUtils.computeSha256Digest(x.toByteArray()));
        return String.join(",", s);
    }

    /** What the package set up for later: jobs, alarms, notifications, Uri grants. */
    static void forgetPending(Pm.Pkg k) {
        ((Jobs) Broker.SERVICES.get("jobscheduler")).cancelWhere(k.uid + "|");
        ((Scheduling.Alarms) Broker.SERVICES.get("alarm")).forget(k.name);
        ((Services.Notifications) Broker.SERVICES.get("notification")).clear(k.name);
        UriGrants.forget(k.name, k.uid);
    }

    /** Where the package's data is (box.sh zygote), its shared storage directories (AOSP: Android/data, media, obb). */
    static File data(String pkg) { return new File(System.getenv("AHL_APPS"), pkg); }
    static List<File> external(String pkg) {
        List<File> l = new ArrayList<>();
        for (String d : new String[] {"data", "media", "obb"}) l.add(new File("/storage/emulated/0/Android/" + d + "/" + pkg));
        return l;
    }
    /** installd deleteAppCacheFiles: what is in its cache and code_cache directories (credential and device protected)
     *  and in its external cache directory; the directories stay */
    void deleteCaches(Pm.Pkg k) {
        File d = data(k.name);
        for (File c : new File[] {new File(d, "ce/cache"), new File(d, "ce/code_cache"), new File(d, "de/cache"), new File(d, "de/code_cache"),
                new File(external(k.name).get(0), "cache")}) {
            File[] l = c.listFiles();
            if (l != null) for (File f : l) delete(f);
        }
    }
    void deleteData(Pm.Pkg k) {
        delete(data(k.name));
        for (File f : external(k.name)) delete(f);
        Broker.keystore.forgetUid(k.uid);
        Broker.rt.forget(k.name);
        AppConfig.forget(k.name);
        UsageLog.forget(k.name);
    }

    /** ActivityManagerService.clearApplicationUserData with PackageManagerService's part: the app ends, its data, keys and
     *  runtime permission decisions go (installd clearAppData: shared storage without obb, as AOSP), what it set up too. */
    void clearData(Pm.Pkg k, android.content.pm.IPackageDataObserver observer) {
        WORK.execute(() -> {
            boolean ok = true;
            synchronized (INSTALL_LOCK) {
                if (pm.byName.get(k.name) != k) ok = false;
                else {
                    Am.stopAndWait(k, "clear data");
                    for (String d : new String[] {"ce", "de"}) { File[] l = new File(data(k.name), d).listFiles(); if (l != null) for (File f : l) delete(f); }
                    for (File f : external(k.name).subList(0, 2)) delete(f);
                    Broker.keystore.forgetUid(k.uid);
                    Broker.rt.reset(k);
                    forgetPending(k);
                }
            }
            D.log("broker: data of " + k.name + (ok ? " cleared" : " not cleared"));
            if (observer != null) try { observer.onRemoveCompleted(k.name, ok); } catch (android.os.RemoteException e) { }
            if (!ok) return;
            Bundle b = new Bundle(); b.putInt(Intent.EXTRA_UID, k.uid); b.putInt(Intent.EXTRA_USER_HANDLE, 0);
            packageBroadcast(Intent.ACTION_PACKAGE_DATA_CLEARED, k.name, b);
        });
    }
}
