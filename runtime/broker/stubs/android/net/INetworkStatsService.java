package android.net;
public interface INetworkStatsService extends android.os.IInterface {
    String[] getMobileIfaces() throws android.os.RemoteException;
    void incrementOperationCount(int uid, int tag, int operationCount) throws android.os.RemoteException;
    void forceUpdate() throws android.os.RemoteException;
    NetworkStats getDataLayerSnapshotForUid(int uid) throws android.os.RemoteException;
    android.net.connectivity.android.net.netstats.StatsResult getUidStats(int uid) throws android.os.RemoteException;
    android.net.connectivity.android.net.netstats.StatsResult getIfaceStats(String iface) throws android.os.RemoteException;
    android.net.connectivity.android.net.netstats.StatsResult getTotalStats() throws android.os.RemoteException;
    android.net.connectivity.android.net.netstats.TrafficStatsRateLimitCacheConfig getRateLimitCacheConfig() throws android.os.RemoteException;
    abstract class Stub extends android.os.Binder implements INetworkStatsService {
        public Stub() {}
        public android.os.IBinder asBinder() { return this; }
    }
}
