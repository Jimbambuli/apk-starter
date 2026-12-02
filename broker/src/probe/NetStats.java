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
 * (NetworkStatsManager's queries), no providers, no mobile interfaces, no client-side cache. The parcelables are the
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
}
