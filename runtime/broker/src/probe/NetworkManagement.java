package probe;

import android.os.Binder;

/**
 * NetworkManagementService ("network_management") as it is before netd's strict module is connected (mStrictEnabled
 * false): StrictMode's cleartext policy of a uid is kept, not applied. Applying it is netd's (iptables rules that log or
 * reject a uid's cleartext packets, reported over NFLOG); app sockets here go straight to the desktop's network, without
 * netfilter in a Flatpak, so cleartext traffic is neither detected nor rejected, as without netd. Of the interface only
 * this method is reached from apps (data/service-inventory.txt).
 */
final class NetworkManagement extends android.os.INetworkManagementService.Stub {
    @Override public boolean onTransact(int code, android.os.Parcel d, android.os.Parcel r, int f) throws android.os.RemoteException {
        try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
    }
    private final android.util.SparseIntArray cleartext = new android.util.SparseIntArray();
    public void setUidCleartextNetworkPolicy(int uid, int policy) {
        int caller = Binder.getCallingUid(), pid = Binder.getCallingPid();
        if (caller != uid && Am.checkComponentPermission(android.Manifest.permission.NETWORK_STACK, pid, caller, 0, -1, true) != android.content.pm.PackageManager.PERMISSION_GRANTED
                && Am.checkComponentPermission(android.net.NetworkStack.PERMISSION_MAINLINE_NETWORK_STACK, pid, caller, 0, -1, true) != android.content.pm.PackageManager.PERMISSION_GRANTED)
            throw new SecurityException("Requires one of the following permissions: " + android.Manifest.permission.NETWORK_STACK + ", "
                    + android.net.NetworkStack.PERMISSION_MAINLINE_NETWORK_STACK + ".");   // PermissionUtils.enforceNetworkStackPermission
        synchronized (cleartext) { cleartext.put(uid, policy); }
    }
}
