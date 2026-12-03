package probe;

import android.Manifest;
import android.app.AppOpsManager;
import android.app.SyncNotedAppOp;
import android.content.pm.PackageManager;
import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import android.os.UserHandle;
import com.android.internal.app.IAppOpsCallback;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.*;

/**
 * AppOpsService ("appops"), the mode part: every op has its default mode (AppOpsManager.opToDefaultMode) until the
 * permission controller (holder of MANAGE_APP_OPS_MODES) sets a uid or package mode, which wins as in
 * AppOpsService.checkOperationUnchecked (uid mode first, then the package's). Watchers hear of changes (opChanged).
 * Modes persist in /data/system/appops-modes.txt (AOSP: appops.xml). Not kept: the op history and access times
 * (noteOperation/startOperation only answer the mode), attribution chains. MODE_FOREGROUND of
 * the camera and the microphone depends on the process state (Am.uidForeground); for other ops it counts as allowed outside
 * the raw checks: a running desktop app is treated as in the foreground.
 */
final class AppOps extends com.android.internal.app.IAppOpsService.Stub {
    static final String FILE = "/data/system/appops-modes.txt";
    final Map<Integer, Map<Integer, Integer>> uidModes = new HashMap<>();            // uid -> op -> mode
    final Map<String, Map<Integer, Integer>> pkgModes = new HashMap<>();             // "uid pkg" -> op -> mode
    final List<Object[]> watchers = new ArrayList<>();                                // {op, pkg, IAppOpsCallback}

    AppOps() { super(Broker.ENF); load(); }   // the generated Stub() asks a Context for the PermissionEnforcer
    @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
        try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
    }

    public int checkPackage(int uid, String pkg) {
        int app = UserHandle.getAppId(uid);
        if (app == android.os.Process.ROOT_UID || app == android.os.Process.SYSTEM_UID) return AppOpsManager.MODE_ALLOWED;
        if (app == android.os.Process.SHELL_UID) return "com.android.shell".equals(pkg) ? AppOpsManager.MODE_ALLOWED : AppOpsManager.MODE_ERRORED;
        Pm.Pkg k = Broker.pm.forUid(uid);
        return k != null && k.name.equals(pkg) ? AppOpsManager.MODE_ALLOWED : AppOpsManager.MODE_ERRORED;
    }

    synchronized int raw(int op, int uid, String pkg) {
        Map<Integer, Integer> u = uidModes.get(uid);
        if (u != null && u.containsKey(op)) return u.get(op);
        Map<Integer, Integer> p = pkg == null ? null : pkgModes.get(uid + " " + pkg);
        if (p != null && p.containsKey(op)) return p.get(op);
        // PermissionPolicyService: while in use, without the background permission (which only roles get)
        return whileInUse(op) && UserHandle.isApp(uid) ? AppOpsManager.MODE_FOREGROUND : AppOpsManager.opToDefaultMode(op);
    }
    static boolean whileInUse(int op) { return op == AppOpsManager.OP_CAMERA || op == AppOpsManager.OP_RECORD_AUDIO; }
    int eval(int op, int uid, String pkg) {
        int m = raw(op, uid, pkg);
        if (m != AppOpsManager.MODE_FOREGROUND) return m;
        return whileInUse(op) && !Am.uidForeground(uid) ? AppOpsManager.MODE_IGNORED : AppOpsManager.MODE_ALLOWED;
    }
    /** AppOpsService: an op for a package that is not the uid's is ignored (verifyAndGetBypass). */
    int checked(int op, int uid, String pkg, boolean raw) {
        if (pkg != null && checkPackage(uid, pkg) != AppOpsManager.MODE_ALLOWED) return AppOpsManager.MODE_IGNORED;
        // AccessCheckDelegate.checkOperation: an op of the shell's permissions lent to a test counts as the shell's
        if (Instrument.Delegate.forOp(uid, op)) { uid = UserHandle.getUid(UserHandle.getUserId(uid), android.os.Process.SHELL_UID); pkg = "com.android.shell"; }
        if (restricted(op, pkg)) return AppOpsManager.MODE_IGNORED;
        return raw ? raw(op, uid, pkg) : eval(op, uid, pkg);
    }

    /** User restrictions (AppOpsService.ClientUserRestrictionState): e.g. the location ops while location is switched off. */
    final Map<IBinder, Map<Integer, android.os.PackageTagsList>> restrictions = new HashMap<>();   // token -> op -> packages not restricted
    synchronized boolean restricted(int op, String pkg) {
        for (Map<Integer, android.os.PackageTagsList> m : restrictions.values())
            if (m.containsKey(op) && (m.get(op) == null || pkg == null || !m.get(op).includes(pkg))) return true;
        return false;
    }
    public void setUserRestriction(int op, boolean restricted, IBinder token, int userId, android.os.PackageTagsList excluded) {
        if (Binder.getCallingUid() != android.os.Process.SYSTEM_UID && Binder.getCallingPid() != android.os.Process.myPid()) enforceManage();
        synchronized (this) {
            Map<Integer, android.os.PackageTagsList> m = restrictions.computeIfAbsent(token, t -> new HashMap<>());
            if (restricted == m.containsKey(op) && (!restricted || Objects.equals(m.get(op), excluded))) return;
            if (restricted) m.put(op, excluded); else m.remove(op);
        }
        D.log("broker: appops restriction " + AppOpsManager.opToName(op) + " " + restricted);
        for (Pm.Pkg k : Broker.pm.byName.values()) notifyChanged(op, k.uid, k.name);
    }

    public int checkOperation(int op, int uid, String pkg) { return checked(op, uid, pkg, false); }
    public int checkOperationRaw(int op, int uid, String pkg, String tag) { return checked(op, uid, pkg, true); }
    public int checkOperationRawForDevice(int op, int uid, String pkg, String tag, int dev) { return checked(op, uid, pkg, true); }
    public int checkOperationForDevice(int op, int uid, String pkg, String tag, int dev) { return checked(op, uid, pkg, false); }
    public int checkAudioOperation(int op, int usage, int uid, String pkg) { return checked(op, uid, pkg, false); }
    public SyncNotedAppOp noteOperation(int op, int uid, String pkg, String tag, boolean async, String msg, boolean collect) {
        return new SyncNotedAppOp(checked(op, uid, pkg, false), op, tag, pkg);
    }
    public SyncNotedAppOp noteOperationForDevice(int op, int uid, String pkg, String tag, int dev, boolean async, String msg, boolean collect) {
        return noteOperation(op, uid, pkg, tag, async, msg, collect);
    }
    public SyncNotedAppOp startOperation(IBinder client, int op, int uid, String pkg, String tag, boolean startIfModeDefault,
            boolean async, String msg, boolean collect, int attributionFlags, int chainId) {
        return new SyncNotedAppOp(checked(op, uid, pkg, false), op, tag, pkg);
    }
    public SyncNotedAppOp startOperationForDevice(IBinder client, int op, int uid, String pkg, String tag, int dev, boolean startIfModeDefault,
            boolean async, String msg, boolean collect, int attributionFlags, int chainId) {
        return startOperation(client, op, uid, pkg, tag, startIfModeDefault, async, msg, collect, attributionFlags, chainId);
    }
    public void finishOperation(IBinder client, int op, int uid, String pkg, String tag) {}
    public void finishOperationForDevice(IBinder client, int op, int uid, String pkg, String tag, int dev) {}
    public int permissionToOpCode(String perm) { return AppOpsManager.permissionToOpCode(perm); }
    public boolean shouldCollectNotes(int op) { return false; }   // no op history kept

    static void enforceManage() {
        if (Am.checkComponentPermission(Manifest.permission.MANAGE_APP_OPS_MODES, Binder.getCallingPid(), Binder.getCallingUid(), 0, -1, true)
                != PackageManager.PERMISSION_GRANTED)
            throw new SecurityException("uid " + Binder.getCallingUid() + " does not have " + Manifest.permission.MANAGE_APP_OPS_MODES);
    }

    /** A mode equal to the op's default is no entry (AppOpsService removes it); true if the effective entry changed. */
    static boolean put(Map<Integer, Integer> m, int op, int mode) {
        Integer before = m.get(op);
        if (mode == AppOpsManager.opToDefaultMode(op)) m.remove(op); else m.put(op, mode);
        return !Objects.equals(before, m.get(op));
    }

    public void setUidMode(int op, int uid, int mode) {
        enforceManage();
        op = AppOpsManager.opToSwitch(op);
        boolean changed;
        synchronized (this) { changed = put(uidModes.computeIfAbsent(uid, x -> new HashMap<>()), op, mode); }
        D.log("broker: appops uid " + uid + " " + AppOpsManager.opToName(op) + " = " + AppOpsManager.modeToName(mode) + " by uid " + Binder.getCallingUid());
        if (changed) { save(); notifyChanged(op, uid, null); }
    }
    public void setMode(int op, int uid, String pkg, int mode) {
        enforceManage();
        op = AppOpsManager.opToSwitch(op);
        boolean changed;
        synchronized (this) { changed = put(pkgModes.computeIfAbsent(uid + " " + pkg, x -> new HashMap<>()), op, mode); }
        D.log("broker: appops " + pkg + " uid " + uid + " " + AppOpsManager.opToName(op) + " = " + AppOpsManager.modeToName(mode) + " by uid " + Binder.getCallingUid());
        if (changed) { save(); notifyChanged(op, uid, pkg); }
    }
    public void resetAllModes(int userId, String pkg) {
        enforceManage();
        synchronized (this) {
            if (pkg == null) { uidModes.clear(); pkgModes.clear(); }
            else { Pm.Pkg k = Broker.pm.byName.get(pkg); pkgModes.keySet().removeIf(s -> s.endsWith(" " + pkg)); if (k != null) uidModes.remove(k.uid); }
        }
        save();
    }
    public List<String> getPackagesWithNonDefaultUidMode(int op, int mode, int userId) {
        List<String> l = new ArrayList<>();
        synchronized (this) {
            for (Map.Entry<Integer, Map<Integer, Integer>> e : uidModes.entrySet()) {
                Integer m = e.getValue().get(op);
                Pm.Pkg k = Broker.pm.forUid(e.getKey());
                if (m != null && m == mode && k != null) l.add(k.name);
            }
        }
        return l;
    }
    /** no op history: nothing to report (AppOpsService answers null without recorded ops) */
    public List<AppOpsManager.PackageOps> getPackagesForOps(int[] ops) { return null; }
    public List<AppOpsManager.PackageOps> getOpsForPackage(int uid, String pkg, int[] ops) { return null; }
    public List<AppOpsManager.PackageOps> getUidOps(int uid, int[] ops) { return null; }

    public void startWatchingMode(int op, String pkg, IAppOpsCallback cb) { startWatchingModeWithFlags(op, pkg, 0, cb); }
    public synchronized void startWatchingModeWithFlags(int op, String pkg, int flags, IAppOpsCallback cb) {
        if (cb != null) watchers.add(new Object[] {op < 0 ? -1 : AppOpsManager.opToSwitch(op), pkg, cb});
    }
    public synchronized void stopWatchingMode(IAppOpsCallback cb) { watchers.removeIf(w -> ((IAppOpsCallback) w[2]).asBinder() == cb.asBinder()); }

    void notifyChanged(int op, int uid, String pkg) {
        List<Object[]> l;
        synchronized (this) { l = new ArrayList<>(watchers); }
        List<String> pkgs = new ArrayList<>();
        if (pkg != null) pkgs.add(pkg); else { Pm.Pkg k = Broker.pm.forUid(uid); if (k != null) pkgs.add(k.name); }
        for (Object[] w : l) {
            int wop = (Integer) w[0]; String wpkg = (String) w[1];
            if (wop != -1 && wop != op) continue;
            for (String p : pkgs) {
                if (wpkg != null && !wpkg.equals(p)) continue;
                try { ((IAppOpsCallback) w[2]).opChanged(op, uid, p, android.companion.virtual.VirtualDeviceManager.PERSISTENT_DEVICE_ID_DEFAULT); }
                catch (RemoteException e) { stopWatchingMode((IAppOpsCallback) w[2]); }
            }
        }
    }

    synchronized void load() {
        Path f = Paths.get(FILE);
        if (!Files.exists(f)) return;
        try {
            for (String l : Files.readAllLines(f)) {
                String[] x = l.trim().split("\\s+");
                if (x.length == 4 && x[0].equals("uid"))
                    uidModes.computeIfAbsent(Integer.parseInt(x[1]), k -> new HashMap<>()).put(AppOpsManager.strOpToOp(x[2]), Integer.parseInt(x[3]));
                else if (x.length == 5 && x[0].equals("pkg"))
                    pkgModes.computeIfAbsent(x[1] + " " + x[2], k -> new HashMap<>()).put(AppOpsManager.strOpToOp(x[3]), Integer.parseInt(x[4]));
            }
        } catch (java.io.IOException | RuntimeException e) { D.log("broker: " + FILE + " not read: " + e); }
    }
    void save() {
        StringBuilder sb = new StringBuilder("# uid UID OP MODE | pkg UID PACKAGE OP MODE (broker: app op modes)\n");
        synchronized (this) {
            for (Map.Entry<Integer, Map<Integer, Integer>> e : uidModes.entrySet())
                for (Map.Entry<Integer, Integer> m : e.getValue().entrySet())
                    sb.append("uid ").append(e.getKey()).append(' ').append(AppOpsManager.opToPublicName(m.getKey())).append(' ').append(m.getValue()).append('\n');
            for (Map.Entry<String, Map<Integer, Integer>> e : pkgModes.entrySet())
                for (Map.Entry<Integer, Integer> m : e.getValue().entrySet())
                    sb.append("pkg ").append(e.getKey()).append(' ').append(AppOpsManager.opToPublicName(m.getKey())).append(' ').append(m.getValue()).append('\n');
        }
        try {
            Path f = Paths.get(FILE), t = Paths.get(FILE + ".tmp");
            Files.createDirectories(f.getParent());
            Files.write(t, sb.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            Files.move(t, f, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (java.io.IOException e) { D.log("broker: " + FILE + " not written: " + e); }
    }
}
