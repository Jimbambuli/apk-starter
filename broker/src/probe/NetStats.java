package probe;

import android.net.connectivity.android.net.netstats.StatsResult;
import android.net.connectivity.android.net.netstats.TrafficStatsRateLimitCacheConfig;
import android.os.Binder;
import java.io.File;
import java.nio.file.Files;

/**
 * NetworkStatsService ("netstats") for TrafficStats: the counters of the host's interfaces (/sys/class/net/IFACE/statistics,
 * what the kernel counts for every interface, the loopback not in the total). Counters per uid are what the device's BPF
 * programs count; Linux has none for a process: null as NetworkStatsService gives without them (UNSUPPORTED). No history
 * (sessions of NetworkStatsManager's queries answer as NetworkStatsService does from empty recorders), no providers, no
 * mobile interfaces, no client-side cache. The parcelables are the
 * module's internal classes, named as its jarjar rules rename them.
 */
final class NetStats extends android.net.INetworkStatsService.Stub {
    static final File NET = new File("/sys/class/net");

    @Override public boolean onTransact(int code, android.os.Parcel d, android.os.Parcel r, int f) throws android.os.RemoteException {
        try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
    }

    static long read(File iface, String name) {
        try { return Long.parseLong(Files.readString(new File(iface, "statistics/" + name).toPath()).trim()); }
        catch (Exception e) { return -1; }
    }
    static long[] counters(File iface) {
        long[] c = {read(iface, "rx_bytes"), read(iface, "rx_packets"), read(iface, "tx_bytes"), read(iface, "tx_packets")};
        for (long v : c) if (v < 0) return null;
        return c;
    }
    static StatsResult result(long[] c) { return c == null ? null : new StatsResult(c[0], c[1], c[2], c[3]); }

    public StatsResult getIfaceStats(String iface) {
        java.util.Objects.requireNonNull(iface);
        if (iface.isEmpty() || iface.contains("/") || iface.startsWith(".")) return null;
        return result(counters(new File(NET, iface)));
    }
    public StatsResult getTotalStats() {
        long[] t = new long[4];
        File[] all = NET.listFiles();
        if (all == null) return null;
        for (File f : all) {
            if (f.getName().equals("lo")) continue;
            long[] c = counters(f);
            if (c != null) for (int i = 0; i < 4; i++) t[i] += c[i];
        }
        return result(t);
    }
    public StatsResult getUidStats(int uid) { return null; }
    public android.net.NetworkStats getDataLayerSnapshotForUid(int uid) {   // none per uid, as getUidStats
        if (Binder.getCallingUid() != uid) RuntimePermissions.enforce(android.Manifest.permission.ACCESS_NETWORK_STATE, "getDataLayerSnapshotForUid");
        return new android.net.NetworkStats(android.os.SystemClock.elapsedRealtime(), 0);
    }
    public TrafficStatsRateLimitCacheConfig getRateLimitCacheConfig() {
        return new TrafficStatsRateLimitCacheConfig.Builder().setIsCacheEnabled(false).setExpiryDurationMs(0).setMaxEntries(0).build();
    }
    public String[] getMobileIfaces() { return new String[0]; }
    public void incrementOperationCount(int uid, int tag, int operationCount) {
        if (Binder.getCallingUid() != uid) throw new SecurityException("android.permission.UPDATE_DEVICE_STATS");
        if (operationCount < 0) throw new IllegalArgumentException("operation count can only be incremented");
        if (tag == 0) throw new IllegalArgumentException("operation count must have specific tag");
    }
    public void forceUpdate() {}

    // NetworkStatsService's sessions. Its recorders keep what the poller reads from the BPF maps; without them there is
    // nothing to poll and nothing recorded, so every query answers as NetworkStatsCollection does when empty, with the
    // service's access levels.
    private static final long HOUR = 3600 * 1000L;
    public android.net.INetworkStatsSession openSession() { return session(null); }
    public android.net.INetworkStatsSession openSessionForUsageStats(int flags, String callingPackage) {
        java.util.Objects.requireNonNull(callingPackage);
        Pm.Pkg k = Broker.pm.forUid(Binder.getCallingUid());   // PermissionUtils.enforcePackageNameMatchesUid
        if (Binder.getCallingUid() != android.os.Process.SYSTEM_UID && (k == null || !k.name.equals(callingPackage)))
            throw new SecurityException(callingPackage + " does not belong to uid " + Binder.getCallingUid());
        return session(callingPackage);
    }
    /** NetworkStatsAccess.checkAccessLevel: here without device or profile owner and carrier privileges */
    private static int accessLevel(String pkg) {
        int uid = Binder.getCallingUid(), pid = Binder.getCallingPid();
        if (android.os.UserHandle.getAppId(uid) == android.os.Process.SYSTEM_UID) return android.net.connectivity.android.net.NetworkStatsAccess.Level.DEVICE;
        for (String p : new String[] {android.Manifest.permission.NETWORK_STACK, android.net.NetworkStack.PERMISSION_MAINLINE_NETWORK_STACK})
            if (Am.checkComponentPermission(p, pid, uid, 0, -1, true) == android.content.pm.PackageManager.PERMISSION_GRANTED)
                return android.net.connectivity.android.net.NetworkStatsAccess.Level.DEVICE;
        if (pkg != null && Usage.access(pkg) || Am.checkComponentPermission(android.Manifest.permission.READ_NETWORK_USAGE_HISTORY, pid, uid, 0, -1, true)
                == android.content.pm.PackageManager.PERMISSION_GRANTED)
            return android.net.connectivity.android.net.NetworkStatsAccess.Level.DEVICESUMMARY;
        return android.net.connectivity.android.net.NetworkStatsAccess.Level.DEFAULT;
    }
    /** enforceTemplatePermissions: Wi-Fi network keys tell where the user was (LocationPermissionChecker, fine only) */
    private static void templatePermissions(android.net.NetworkTemplate t, String pkg) {
        if (t.getWifiNetworkKeys().isEmpty() || t.getMatchRule() == android.net.NetworkTemplate.MATCH_TEST) return;
        int uid = Binder.getCallingUid();
        boolean on;
        try { on = android.location.ILocationManager.Stub.asInterface(Broker.service("location")).isLocationEnabledForUser(0); }
        catch (android.os.RemoteException | RuntimeException e) { on = false; }
        if (!on || Am.checkComponentPermission(android.Manifest.permission.ACCESS_FINE_LOCATION, Binder.getCallingPid(), uid, 0, -1, true)
                != android.content.pm.PackageManager.PERMISSION_GRANTED
                || Broker.appOps.checkOperation(android.app.AppOpsManager.OP_FINE_LOCATION, uid, pkg) != android.app.AppOpsManager.MODE_ALLOWED)
            throw new SecurityException("Access fine location is required when querying with wifi network keys, make sure the app has the necessary"
                    + "permissions and the location toggle is on.");
    }
    /** registerUsageCallback (NetworkStatsObservers): kept with the threshold made safe, called back only when the bytes
     *  counted since the last report reach it, so never here (no counter per network). */
    private final java.util.concurrent.atomic.AtomicInteger nextRequest = new java.util.concurrent.atomic.AtomicInteger();
    private final java.util.Map<Integer, Integer> usageRequests = new java.util.HashMap<>();   // request id -> uid
    public android.net.DataUsageRequest registerUsageCallback(String callingPackage, android.net.DataUsageRequest request,
            android.net.connectivity.android.net.netstats.IUsageCallback callback) {
        java.util.Objects.requireNonNull(callingPackage, "calling package is null");
        java.util.Objects.requireNonNull(request, "DataUsageRequest is null");
        java.util.Objects.requireNonNull(request.template, "NetworkTemplate is null");
        java.util.Objects.requireNonNull(callback, "callback is null");
        int uid = Binder.getCallingUid();
        Pm.Pkg k = Broker.pm.forUid(uid);
        if (uid != android.os.Process.SYSTEM_UID && (k == null || !k.name.equals(callingPackage)))
            throw new SecurityException(callingPackage + " does not belong to uid " + uid);
        boolean stack = Am.checkComponentPermission(android.net.NetworkStack.PERMISSION_MAINLINE_NETWORK_STACK, -1, uid, 0, -1, true) == android.content.pm.PackageManager.PERMISSION_GRANTED;
        long threshold = stack ? request.thresholdInBytes : Math.max(2 * 1024 * 1024L, request.thresholdInBytes);   // MIN_THRESHOLD_BYTES
        android.net.DataUsageRequest r = new android.net.DataUsageRequest(nextRequest.incrementAndGet(), request.template, threshold);
        synchronized (usageRequests) { usageRequests.put(r.requestId, uid); }
        return r;
    }
    public void unregisterUsageRequest(android.net.DataUsageRequest request) {
        java.util.Objects.requireNonNull(request, "DataUsageRequest is null");
        synchronized (usageRequests) {   // NetworkStatsObservers.unregister: only the caller's own
            Integer uid = usageRequests.get(request.requestId);
            if (uid != null && uid == Binder.getCallingUid()) usageRequests.remove(request.requestId);
        }
    }
    /** NetworkStatsCollection.getHistory of an empty collection: the access check, then no buckets */
    private static android.net.NetworkStatsHistory emptyHistory(long bucket, int uid, int fields, int level, int caller) {
        if (!android.net.connectivity.android.net.NetworkStatsAccess.isAccessibleToUser(uid, caller, level))
            throw new SecurityException("Network stats history of uid " + uid + " is forbidden for caller " + caller);
        return new android.net.NetworkStatsHistory(bucket, 0, fields);
    }
    /** NetworkStatsCollection.getSummary of an empty collection */
    private static android.net.NetworkStats emptySummary(long start, long end) { return new android.net.NetworkStats(end - start, 24); }
    private static android.net.INetworkStatsSession session(String pkg) {
        final int caller = Binder.getCallingUid(), level = accessLevel(pkg);
        // the recorders' bucket durations (NetworkStatsService's settings): xt 1 h, uid and uid-tag 2 h
        return new android.net.INetworkStatsSession.Stub() {
            public int[] getRelevantUids() { return new int[0]; }
            private android.net.NetworkStatsHistory network(android.net.NetworkTemplate t, int fields, long start, long end) {
                templatePermissions(t, pkg);
                return emptyHistory(HOUR, android.net.NetworkStats.UID_ALL, fields, level, caller);
            }
            private android.net.NetworkStats summary(android.net.NetworkTemplate t, long start, long end) {   // internalGetSummaryForNetwork
                android.net.NetworkStatsHistory.Entry e = network(t, android.net.NetworkStatsHistory.FIELD_ALL, Long.MIN_VALUE, Long.MAX_VALUE)
                        .getValues(start, end, System.currentTimeMillis(), null);
                android.net.NetworkStats s = new android.net.NetworkStats(end - start, 1);
                s.insertEntry(new android.net.NetworkStats.Entry(android.net.NetworkStats.IFACE_ALL, android.net.NetworkStats.UID_ALL, android.net.NetworkStats.SET_ALL,
                        android.net.NetworkStats.TAG_NONE, android.net.NetworkStats.METERED_ALL, android.net.NetworkStats.ROAMING_ALL, android.net.NetworkStats.DEFAULT_NETWORK_ALL,
                        e.rxBytes, e.rxPackets, e.txBytes, e.txPackets, e.operations));
                return s;
            }
            public android.net.NetworkStats getDeviceSummaryForNetwork(android.net.NetworkTemplate t, long start, long end) { return summary(t, start, end); }
            public android.net.NetworkStats getSummaryForNetwork(android.net.NetworkTemplate t, long start, long end) { return summary(t, start, end); }
            public android.net.NetworkStatsHistory getHistoryForNetwork(android.net.NetworkTemplate t, int fields) { return network(t, fields, Long.MIN_VALUE, Long.MAX_VALUE); }
            public android.net.NetworkStatsHistory getHistoryIntervalForNetwork(android.net.NetworkTemplate t, int fields, long start, long end) { return network(t, fields, start, end); }
            public android.net.NetworkStats getSummaryForAllUid(android.net.NetworkTemplate t, long start, long end, boolean includeTags) {
                templatePermissions(t, pkg);
                return emptySummary(start, end);   // the tags' summary added to it: empty as well
            }
            public android.net.NetworkStats getTaggedSummaryForAllUid(android.net.NetworkTemplate t, long start, long end) {
                templatePermissions(t, pkg);
                return emptySummary(start, end);
            }
            public android.net.NetworkStatsHistory getHistoryForUid(android.net.NetworkTemplate t, int uid, int set, int tag, int fields) {
                templatePermissions(t, pkg);
                return emptyHistory(2 * HOUR, uid, fields, level, caller);
            }
            public android.net.NetworkStatsHistory getHistoryIntervalForUid(android.net.NetworkTemplate t, int uid, int set, int tag, int fields, long start, long end) {
                templatePermissions(t, pkg);
                if (tag != android.net.NetworkStats.TAG_NONE && uid != Binder.getCallingUid())
                    throw new SecurityException("Calling package " + pkg + " cannot access tag information from a different uid");
                return emptyHistory(2 * HOUR, uid, fields, level, caller);
            }
            public void close() {}
        };
    }
}
