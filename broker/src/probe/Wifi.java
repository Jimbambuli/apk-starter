package probe;

import android.Manifest;
import android.app.AppOpsManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.DhcpInfo;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.wifi.IScanResultsCallback;
import android.net.wifi.IWifiStateChangedListener;
import android.net.wifi.ScanResult;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import android.os.SystemClock;
import android.os.UserHandle;
import android.os.WorkSource;
import com.android.wifi.x.com.android.modules.utils.ParceledListSlice;
import java.util.*;

/**
 * WifiService ("wifi") on NetworkManager (WifiHost), as AOSP's WifiServiceImpl (startScan, getScanResults,
 * getConnectionInfo, setWifiEnabled), ScanRequestProxy (throttling, results cache, SCAN_RESULTS_AVAILABLE_ACTION, callbacks)
 * and WifiPermissionsUtil.enforceCanAccessScanResults (location switch, location permission and op, WIFI_SCAN op).
 * Without a Wi-Fi device (HostHardware.wifi): no FEATURE_WIFI, so apps get no WifiManager, as on a device without Wi-Fi;
 * with one that NetworkManager does not show: Wi-Fi switched off. Saved networks: NetworkManager's saved Wi-Fi connections.
 * Suggestions, hotspot, P2P, locks' power saving: none.
 */
final class Wifi extends android.net.wifi.IWifiManager.Stub implements WifiHost.Events, Broker.Receives, Broker.Died {
    static final int WINDOW_MS = 120 * 1000, MAX_SCANS = 4;   // ScanRequestProxy: foreground apps
    static Wifi self;
    final WifiHost host = new WifiHost();
    final Map<String, LinkedList<Long>> scans = new HashMap<>();
    final Map<String, ScanResult> cache = new LinkedHashMap<>();
    boolean filled;
    int state = -1;
    final List<IScanResultsCallback> callbacks = new java.util.concurrent.CopyOnWriteArrayList<>();
    final List<IWifiStateChangedListener> stateListeners = new java.util.concurrent.CopyOnWriteArrayList<>();
    final Map<IBinder, String> multicast = new java.util.concurrent.ConcurrentHashMap<>();

    Wifi() { self = this; Broker.ON_PROCESS_DIED.add(this); }

    // ---- the host side is there while a process of an app uses Wi-Fi (calls, or a receiver of its broadcasts)
    final Set<Integer> users = new HashSet<>();   // uids
    static final Set<String> ACTIONS = Set.of(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION, WifiManager.WIFI_STATE_CHANGED_ACTION);
    static Wifi service() { return (Wifi) Broker.service("wifi"); }
    synchronized void use(int uid) {
        if (uid < android.os.Process.FIRST_APPLICATION_UID || !users.add(uid) || users.size() > 1) return;   // the shell's processes are not followed
        D.log("broker: wifi: first user uid " + uid);
        long id = Binder.clearCallingIdentity();
        try { host.start(this); changed(); } finally { Binder.restoreCallingIdentity(id); }
    }
    public synchronized void processDied(int uid, int pid, boolean last) {
        if (!last || !users.remove(uid) || !users.isEmpty()) return;
        D.log("broker: wifi: no users");
        host.stop();
        state = -1; cache.clear(); filled = false;
    }
    /** A receiver is registered (the sticky state is there before it is asked). */
    public void receiver(String action, int uid) { use(uid); }

    @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
        try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
    }
    /** WifiServiceImpl.stopLocalOnlyHotspot: stops the hotspots the calling process started; startLocalOnlyHotspot is not
     *  there, so it has none. */
    public void stopLocalOnlyHotspot() {}

    // ---- permissions
    static boolean granted(String p, int uid) { return Am.checkComponentPermission(p, -1, uid, 0, -1, true) == PackageManager.PERMISSION_GRANTED; }
    static void enforce(String p) {
        if (!granted(p, Binder.getCallingUid()))
            throw new SecurityException("WifiService: Neither user " + Binder.getCallingUid() + " nor current process has " + p + ".");
    }
    void enforceAccess() { enforce(Manifest.permission.ACCESS_WIFI_STATE); use(Binder.getCallingUid()); }
    void enforceChange() { enforce(Manifest.permission.CHANGE_WIFI_STATE); use(Binder.getCallingUid()); }
    static int targetSdk(int uid) { Pm.Pkg k = Broker.pm.forUid(uid); return k == null ? Build.VERSION_CODES.CUR_DEVELOPMENT : k.p.applicationInfo.targetSdkVersion; }
    static void checkPackage(int uid, String pkg) {
        if (Broker.appOps.checkPackage(uid, pkg) != AppOpsManager.MODE_ALLOWED && !(uid == android.os.Process.SHELL_UID && "com.android.shell".equals(pkg)))
            throw new SecurityException("Package " + pkg + " does not belong to " + uid);
    }
    /** WifiPermissionsUtil.enforceCanAccessScanResults; null or why not. */
    static String noScanAccess(int uid, String pkg) {
        if (granted(Manifest.permission.NETWORK_SETTINGS, uid) || granted(Manifest.permission.NETWORK_SETUP_WIZARD, uid)) return null;
        boolean on;
        try { on = android.location.ILocationManager.Stub.asInterface(Broker.service("location")).isLocationEnabledForUser(0); }
        catch (RemoteException | RuntimeException e) { on = false; }
        if (!on) return "Location mode is disabled for the device";
        boolean fine = granted(Manifest.permission.ACCESS_FINE_LOCATION, uid) && Broker.appOps.checkOperation(AppOpsManager.OP_FINE_LOCATION, uid, pkg) == AppOpsManager.MODE_ALLOWED;
        boolean coarse = targetSdk(uid) < Build.VERSION_CODES.Q && granted(Manifest.permission.ACCESS_COARSE_LOCATION, uid)
                && Broker.appOps.checkOperation(AppOpsManager.OP_COARSE_LOCATION, uid, pkg) == AppOpsManager.MODE_ALLOWED;
        if (!fine && !coarse) return "UID " + uid + " has no location permission";
        if (Broker.appOps.checkOperation(AppOpsManager.OP_WIFI_SCAN, uid, pkg) != AppOpsManager.MODE_ALLOWED) return "UID " + uid + " has no wifi scan permission";
        return null;
    }
    /** The caller's view of i: without the location permission no SSID/BSSID, without LOCAL_MAC_ADDRESS (no app) no MAC. */
    static WifiInfo redacted(WifiInfo i, int uid, String pkg, boolean includeLocation) {
        long red = i.getApplicableRedactions();
        if (granted(Manifest.permission.LOCAL_MAC_ADDRESS, uid)) red &= ~NetworkCapabilities.REDACT_FOR_LOCAL_MAC_ADDRESS;
        if (granted(Manifest.permission.NETWORK_SETTINGS, uid)) red &= ~NetworkCapabilities.REDACT_FOR_NETWORK_SETTINGS;
        if (includeLocation && noScanAccess(uid, pkg) == null) red &= ~NetworkCapabilities.REDACT_FOR_ACCESS_FINE_LOCATION;
        return i.makeCopy(red);
    }

    // ---- scans
    public boolean startScan(String pkg, String tag) {
        Broker.who("wifi.startScan");
        enforceChange();
        int uid = Binder.getCallingUid();
        checkPackage(uid, pkg);
        String why = noScanAccess(uid, pkg);
        if (why != null) { D.log("broker: wifi: startScan not allowed for " + pkg + ": " + why); return false; }
        if (!host.enabled() || throttled(pkg)) { broadcastResults(false, pkg); return false; }
        host.requestScan();
        return true;
    }
    synchronized boolean throttled(String pkg) {
        LinkedList<Long> t = scans.computeIfAbsent(pkg, k -> new LinkedList<>());
        long now = SystemClock.elapsedRealtime();
        while (!t.isEmpty() && now - t.getFirst() > WINDOW_MS) t.removeFirst();
        if (t.size() >= MAX_SCANS) { D.log("broker: wifi: scan request from " + pkg + " throttled"); return true; }
        t.addLast(now);
        return false;
    }
    static void broadcast(Intent i, boolean sticky) {
        long id = Binder.clearCallingIdentity();
        try {
            android.content.Context c = android.app.ActivityThread.currentApplication();
            if (sticky) c.sendStickyBroadcastAsUser(i, UserHandle.ALL); else c.sendBroadcastAsUser(i, UserHandle.ALL);
        } finally { Binder.restoreCallingIdentity(id); }
    }
    static void broadcastResults(boolean updated, String pkg) {
        Intent i = new Intent(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION);
        i.addFlags(Intent.FLAG_RECEIVER_REGISTERED_ONLY_BEFORE_BOOT);
        i.putExtra(WifiManager.EXTRA_RESULTS_UPDATED, updated);
        if (pkg != null) i.setPackage(pkg);
        broadcast(i, false);
    }
    /** GlobalScanListener.onResults: every scan of NetworkManager, also its own. */
    @Override public void scanDone(boolean ok) {
        if (ok) synchronized (this) { fill(); }
        broadcastResults(ok, null);
        if (ok) for (IScanResultsCallback c : callbacks)
            try { c.onScanResultsAvailable(); } catch (RemoteException e) { callbacks.remove(c); }
    }
    synchronized void fill() {
        cache.clear();
        for (ScanResult s : host.scanResults()) {
            ScanResult o = cache.get(s.BSSID);
            if (o == null || android.text.TextUtils.isEmpty(o.SSID) || !android.text.TextUtils.isEmpty(s.SSID)) cache.put(s.BSSID, s);
        }
        filled = true;
    }
    public synchronized ParceledListSlice getScanResults(String pkg, String tag) {
        Broker.who("wifi.getScanResults");
        enforceAccess();
        int uid = Binder.getCallingUid();
        checkPackage(uid, pkg);
        String why = noScanAccess(uid, pkg);
        if (why != null) { D.log("broker: wifi: getScanResults not allowed for " + pkg + ": " + why); return null; }
        List<ScanResult> l = new ArrayList<>();
        if (host.enabled()) {
            if (!filled) fill();
            l.addAll(cache.values());
        }
        return new ParceledListSlice<>(l);
    }
    public void registerScanResultsCallback(IScanResultsCallback c) { enforceAccess(); if (c == null) throw new IllegalArgumentException("callback must not be null"); callbacks.add(c); }
    public void unregisterScanResultsCallback(IScanResultsCallback c) { enforceAccess(); callbacks.removeIf(x -> x.asBinder() == c.asBinder()); }
    public boolean isScanThrottleEnabled() { enforceAccess(); return true; }
    public boolean isScanAlwaysAvailable() { enforceAccess(); return false; }

    // ---- state and connection
    public int getWifiEnabledState() { enforceAccess(); return host.enabled() ? WifiManager.WIFI_STATE_ENABLED : WifiManager.WIFI_STATE_DISABLED; }
    /** WifiServiceImpl.isPrivileged: the network settings, setup wizard, network stack or provisioning permission (the shell). */
    static boolean privileged(int uid) {
        return granted(Manifest.permission.NETWORK_SETTINGS, uid) || granted(Manifest.permission.NETWORK_SETUP_WIZARD, uid)
                || granted(Manifest.permission.NETWORK_STACK, uid) || granted(Manifest.permission.NETWORK_MANAGED_PROVISIONING, uid);
    }
    /** isTargetSdkLessThanQOrPrivileged (no device owner, no system apps here). */
    static boolean belowQOrPrivileged(int uid) { return targetSdk(uid) < Build.VERSION_CODES.Q || privileged(uid); }
    /** Refused for apps targeting Q or later that are not privileged, as AOSP; else the radio switch of NetworkManager
     *  (polkit decides). The shell switches it with `svc wifi enable|disable` (cmd wifi set-wifi-enabled). */
    public boolean setWifiEnabled(String pkg, boolean on) {
        enforce(Manifest.permission.CHANGE_WIFI_STATE);
        int uid = Binder.getCallingUid();
        checkPackage(uid, pkg);
        if (!belowQOrPrivileged(uid)) return false;
        use(uid);
        long id = Binder.clearCallingIdentity();
        try { if (HostHardware.wifi) host.setEnabled(on); } finally { Binder.restoreCallingIdentity(id); }
        return true;
    }
    /** WifiShellCommand: set-wifi-enabled enabled|disabled (the shell's `svc wifi`). */
    @Override public void onShellCommand(java.io.FileDescriptor in, java.io.FileDescriptor out, java.io.FileDescriptor err, String[] a,
            android.os.ShellCallback cb, android.os.ResultReceiver rr) {
        ShellCmd.shellOnly();
        int rc = 0;
        java.io.PrintWriter e = new java.io.PrintWriter(new java.io.FileOutputStream(err), true);
        if (a.length == 2 && a[0].equals("set-wifi-enabled") && (a[1].equals("enabled") || a[1].equals("disabled"))) setWifiEnabled("com.android.shell", a[1].equals("enabled"));
        else { e.println("Unknown command: " + String.join(" ", a) + " (here: set-wifi-enabled enabled|disabled)"); rc = -1; }
        if (rr != null) rr.send(rc, null);
    }
    /** ActiveModeWarden.setWifiStateForApiCalls: the sticky WIFI_STATE_CHANGED_ACTION, listeners. */
    @Override public void changed() {
        int now = host.enabled() ? WifiManager.WIFI_STATE_ENABLED : WifiManager.WIFI_STATE_DISABLED, old;
        synchronized (this) { old = state; state = now; if (now != WifiManager.WIFI_STATE_ENABLED) { cache.clear(); filled = false; } }
        if (old == now || android.app.ActivityThread.currentApplication() == null) return;
        Intent i = new Intent(WifiManager.WIFI_STATE_CHANGED_ACTION);
        i.addFlags(Intent.FLAG_RECEIVER_REGISTERED_ONLY_BEFORE_BOOT);
        i.putExtra(WifiManager.EXTRA_WIFI_STATE, now);
        i.putExtra(WifiManager.EXTRA_PREVIOUS_WIFI_STATE, old >= 0 ? old : now == WifiManager.WIFI_STATE_ENABLED ? WifiManager.WIFI_STATE_ENABLING : WifiManager.WIFI_STATE_DISABLING);
        broadcast(i, true);
        for (IWifiStateChangedListener l : stateListeners) try { l.onWifiStateChanged(); } catch (RemoteException e) { stateListeners.remove(l); }
    }
    public void addWifiStateChangedListener(IWifiStateChangedListener l) { enforceAccess(); stateListeners.add(l); }
    public void removeWifiStateChangedListener(IWifiStateChangedListener l) { enforceAccess(); stateListeners.removeIf(x -> x.asBinder() == l.asBinder()); }

    public WifiInfo getConnectionInfo(String pkg, String tag) {
        Broker.who("wifi.getConnectionInfo");
        enforceAccess();
        int uid = Binder.getCallingUid();
        checkPackage(uid, pkg);
        return host.enabled() ? redacted(host.connectionInfo(), uid, pkg, true) : new WifiInfo();
    }
    /** The network's TransportInfo for an app (ConnectivityService), not redacted. */
    static WifiInfo transportInfo(int uid, String iface) {
        Wifi w = service();
        w.use(uid);
        return w.host.enabled() ? w.host.connectionInfo(iface) : null;
    }
    public Network getCurrentNetwork() { enforceAccess(); return Connectivity.service().wifiNetwork(); }
    /** WifiServiceImpl.getDhcpInfo from the addresses of the Wi-Fi network, also when another one is the default
     *  (NetworkManager's lease data is not asked). */
    public DhcpInfo getDhcpInfo(String pkg) {
        enforceAccess();
        DhcpInfo d = new DhcpInfo();
        HostNetwork.State s = host.iface == null ? null : Connectivity.service().state(host.iface);
        if (s == null || !"wifi".equals(s.transport)) return d;
        for (String[] a : s.addrs) if (a[0].indexOf(':') < 0) {
            d.ipAddress = htl(a[0]);
            d.netmask = Integer.reverseBytes(Integer.parseInt(a[1]) == 0 ? 0 : -1 << (32 - Integer.parseInt(a[1])));
            break;
        }
        if (s.gateway4 != null) d.gateway = htl(s.gateway4);
        int n = 0;
        for (String x : s.dns) if (x.indexOf(':') < 0) { if (n++ == 0) d.dns1 = htl(x); else if (n == 2) d.dns2 = htl(x); }
        return d;
    }
    static int htl(String a) {   // Inet4AddressUtils.inet4AddressToIntHTL
        int r = 0;
        String[] p = a.split("\\.");
        for (int i = 0; i < 4; i++) r |= Integer.parseInt(p[i]) << 8 * i;
        return r;
    }
    public boolean is24GHzBandSupported() { return host.band(WifiHost.CAP_2GHZ); }
    public boolean is5GHzBandSupported() { return host.band(WifiHost.CAP_5GHZ); }
    public boolean is6GHzBandSupported() { return host.band(WifiHost.CAP_6GHZ); }
    public boolean is60GHzBandSupported() { return false; }
    public boolean isWifiStandardSupported(int standard) { return standard == ScanResult.WIFI_STANDARD_LEGACY; }   // not reported
    public int getVerboseLoggingLevel() { return WifiManager.VERBOSE_LOGGING_LEVEL_DISABLED; }
    public boolean isFeatureSupported(int feature) { return false; }
    /** RssiUtil.calculateSignalLevel with AOSP's config_wifiRssiLevelThresholds */
    public int calculateSignalLevel(int rssi) {
        int[] t = {-88, -77, -66, -55};
        int l = 0;
        while (l < t.length && rssi >= t[l]) l++;
        return l;
    }
    // ---- saved networks: NetworkManager's saved Wi-Fi connections (WifiHost.saved), as WifiServiceImpl gives them
    public ParceledListSlice getConfiguredNetworks(String pkg, String tag, boolean callerNetworksOnly) {
        enforceAccess();
        int uid = Binder.getCallingUid();
        List<android.net.wifi.WifiConfiguration> none = new ArrayList<>();
        if (UserHandle.getAppId(uid) != android.os.Process.SHELL_UID && uid != android.os.Process.ROOT_UID) {
            checkPackage(uid, pkg);
            if (!callerNetworksOnly && noScanAccess(uid, pkg) != null) return new ParceledListSlice<>(none);
        }
        if (callerNetworksOnly && !privileged(uid)) throw new SecurityException("Not a DO, PO, carrier or privileged app");
        if (!belowQOrPrivileged(uid) || callerNetworksOnly) return new ParceledListSlice<>(none);   // an app saves none here
        return new ParceledListSlice<>(host.saved());
    }
    /** With READ_WIFI_CREDENTIAL; the secrets stay with NetworkManager (GetSecrets is not asked): none in the list. */
    public ParceledListSlice getPrivilegedConfiguredNetworks(String pkg, String tag, Bundle extras) {
        enforce(Manifest.permission.READ_WIFI_CREDENTIAL);
        enforceAccess();
        int uid = Binder.getCallingUid();
        checkPackage(uid, pkg);
        if (targetSdk(uid) < Build.VERSION_CODES.TIRAMISU ? noScanAccess(uid, pkg) != null : !granted(Manifest.permission.NEARBY_WIFI_DEVICES, uid)) return null;
        return new ParceledListSlice<>(host.saved());
    }
    android.net.wifi.WifiConfiguration savedNetwork(int netId) {
        for (android.net.wifi.WifiConfiguration c : host.saved()) if (c.networkId == netId) return c;
        return null;
    }
    public boolean enableNetwork(int netId, boolean disableOthers, String pkg) {
        enforceChange();
        if (pkg == null) throw new IllegalArgumentException("packageName must not be null");
        int uid = Binder.getCallingUid();
        checkPackage(uid, pkg);
        if (!belowQOrPrivileged(uid)) return false;
        long id = Binder.clearCallingIdentity();
        try { return savedNetwork(netId) != null && (!disableOthers || host.activate(netId) == null); }   // nothing blocks a saved network here
        finally { Binder.restoreCallingIdentity(id); }
    }
    /** For privileged callers: a saved network (by netId, or by the SSID of config), NetworkManager activates it. A network
     *  not saved yet is not added (that would write a connection of the desktop): the listener's onFailure. */
    public void connect(android.net.wifi.WifiConfiguration config, int netId, android.net.wifi.IActionListener l, String pkg, Bundle extras) {
        int uid = Binder.getCallingUid();
        if (!privileged(uid)) throw new SecurityException("WifiService: Permission denied");
        if (pkg == null) throw new IllegalArgumentException("packageName must not be null");
        use(uid);
        long id = Binder.clearCallingIdentity();
        String why;
        try {
            android.net.wifi.WifiConfiguration c = null;
            if (config == null) c = savedNetwork(netId);
            else for (android.net.wifi.WifiConfiguration s : host.saved()) if (s.SSID.equals(config.SSID)) c = s;
            why = c == null ? "not a saved network" : host.activate(c.networkId);
        } finally { Binder.restoreCallingIdentity(id); }
        D.log("broker: wifi: connect " + (config != null ? config.SSID : netId) + (why == null ? "" : ": " + why));
        if (l != null) try { if (why == null) l.onSuccess(); else l.onFailure(0 /* WifiManager.ACTION_LISTENER_FAILURE_INTERNAL_ERROR */); }
        catch (RemoteException e) { }   // the caller is gone
    }
    public boolean disconnect(String pkg) { enforceChange(); return false; }
    public boolean reconnect(String pkg) { enforceChange(); return false; }
    public boolean reassociate(String pkg) { enforceChange(); return false; }
    public int getWifiApEnabledState() { enforceAccess(); return WifiManager.WIFI_AP_STATE_DISABLED; }
    public boolean acquireWifiLock(IBinder lock, int type, String tag, WorkSource ws, String pkg, Bundle extras) { enforce(Manifest.permission.WAKE_LOCK); return true; }
    public void updateWifiLockWorkSource(IBinder lock, WorkSource ws, String pkg, Bundle extras) {}
    public boolean releaseWifiLock(IBinder lock) { enforce(Manifest.permission.WAKE_LOCK); return true; }
    public void initializeMulticastFiltering() { enforce(Manifest.permission.CHANGE_WIFI_MULTICAST_STATE); }
    public boolean isMulticastEnabled() { enforceAccess(); return !multicast.isEmpty(); }
    public void acquireMulticastLock(IBinder b, String tag, String attr, String pkg) { enforce(Manifest.permission.CHANGE_WIFI_MULTICAST_STATE); multicast.put(b, tag); }   // a Linux host does not filter multicast
    public void releaseMulticastLock(IBinder b, String tag) { enforce(Manifest.permission.CHANGE_WIFI_MULTICAST_STATE); multicast.remove(b); }
}
