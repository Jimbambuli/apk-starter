package probe;

import android.os.Binder;
import android.os.UserHandle;

/**
 * VpnManagerService ("vpn_management") of a user without a VPN (VpnService for apps is not there): no app is prepared
 * and none can be, so prepareVpn is false as in VpnManagerService when the user has no Vpn, and VpnService.prepare gives
 * apps the confirmation intent (com.android.vpndialogs, not installed here); no always-on VPN app.
 */
final class Vpns extends android.net.IVpnManager.Stub {
    @Override public boolean onTransact(int code, android.os.Parcel d, android.os.Parcel r, int f) throws android.os.RemoteException {
        try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
    }
    static void enforceCrossUser(int userId) {   // VpnManagerService.enforceCrossUserPermission
        if (userId != UserHandle.getCallingUserId())
            RuntimePermissions.enforce(android.Manifest.permission.INTERACT_ACROSS_USERS_FULL, "vpn_management");
    }
    public boolean prepareVpn(String oldPackage, String newPackage, int userId) { enforceCrossUser(userId); return false; }
    public boolean isCallerCurrentAlwaysOnVpnApp() { return false; }
    public boolean isCallerCurrentAlwaysOnVpnLockdownApp() { return false; }
}
