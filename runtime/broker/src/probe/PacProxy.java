package probe;

import android.Manifest;
import android.net.IPacProxyInstalledListener;
import android.net.ProxyInfo;
import android.os.RemoteCallbackList;

/**
 * PacProxyService ("pac_proxy") as AOSP checks it (the network stack or NETWORK_SETTINGS, which apps do not hold). The host
 * has no PAC proxy (no PacProcessor): a script URL is kept, none is downloaded, no listener is told of an installed proxy.
 */
final class PacProxy extends android.net.IPacProxyManager.Stub {
    final RemoteCallbackList<IPacProxyInstalledListener> listeners = new RemoteCallbackList<>();
    android.net.Uri url = android.net.Uri.EMPTY;

    @Override public boolean onTransact(int code, android.os.Parcel d, android.os.Parcel r, int f) throws android.os.RemoteException {
        try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
    }

    static void enforce(String method) {   // PermissionUtils.enforceNetworkStackPermissionOr(NETWORK_SETTINGS)
        try { RuntimePermissions.enforce(Manifest.permission.NETWORK_STACK, method); }
        catch (SecurityException e) {
            try { RuntimePermissions.enforce("android.permission.MAINLINE_NETWORK_STACK", method); }
            catch (SecurityException e2) { RuntimePermissions.enforce(Manifest.permission.NETWORK_SETTINGS, method); }
        }
    }
    public void addListener(IPacProxyInstalledListener l) { enforce("addListener"); listeners.register(l); }
    public void removeListener(IPacProxyInstalledListener l) { enforce("removeListener"); listeners.unregister(l); }
    public synchronized void setCurrentProxyScriptUrl(ProxyInfo proxy) {
        enforce("setCurrentProxyScriptUrl");
        url = proxy != null && !android.net.Uri.EMPTY.equals(proxy.getPacFileUrl()) ? proxy.getPacFileUrl() : android.net.Uri.EMPTY;
    }
}
