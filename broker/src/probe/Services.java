package probe;

import android.content.pm.PackageManager;
import android.os.Binder;
import android.os.Parcel;
import android.os.RemoteException;

/**
 * System services that every Android device has, answering as AOSP does on a device without the hardware or the
 * optional component (so getSystemService does not return null and apps do not fail on the first call).
 * Unlisted methods: not implemented (logged once).
 */
final class Services {
    /** UiModeManagerService with AOSP defaults: normal mode type, config_defaultNightMode 1 (no), config_lockDayNightMode
     *  true (setNightMode needs MODIFY_DAY_NIGHT_MODE), contrast 0, force invert off. No car mode, no projection. */
    static final class UiMode extends android.app.IUiModeManager.Stub {
        int night = android.app.UiModeManager.MODE_NIGHT_NO;
        UiMode() { super(Broker.ENF); }
        @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
        }
        public void addCallback(android.app.IUiModeManagerCallback cb, int userId) {}   // the values never change here
        public void removeCallback(android.app.IUiModeManagerCallback cb, int userId) {}
        public int getCurrentModeType(int displayId) { return android.content.res.Configuration.UI_MODE_TYPE_NORMAL; }
        public synchronized void setNightMode(int mode) {
            if (Am.checkComponentPermission(android.Manifest.permission.MODIFY_DAY_NIGHT_MODE, Binder.getCallingPid(), Binder.getCallingUid(), 0, -1, true)
                    != PackageManager.PERMISSION_GRANTED) { D.log("broker: uimode: Night mode locked, requires MODIFY_DAY_NIGHT_MODE permission"); return; }
            night = mode;   // not applied to running configurations (not built)
        }
        public synchronized int getNightMode(int displayId) { return night; }
        public void setApplicationNightMode(int mode) { Broker.who("uimode.setApplicationNightMode"); }   // per-app override: not applied yet
        public boolean isUiModeLocked() { return false; }
        public boolean isNightModeLocked() { return true; }
        public int getActiveProjectionTypes() { return 0; }
        public java.util.List<String> getProjectingPackages(int type) { return new java.util.ArrayList<>(); }
        public float getContrast(int userId) { return 0f; }
        public int getForceInvertState(int userId) { return android.app.UiModeManager.FORCE_INVERT_TYPE_OFF; }
        public int getForceInvertOverrideState(int userId, String pkg) { return 0; }
    }

    /** ConnectivityService of a device without network interfaces: no networks, no default network; requests and
     *  listens are registered (unique request ids) and never called back; metered as AOSP without an active network. */
    static final class Connectivity extends android.net.IConnectivityManager.Stub {
        final java.util.concurrent.atomic.AtomicInteger ids = new java.util.concurrent.atomic.AtomicInteger(1);
        @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
        }
        static void enforceAccess() {   // ConnectivityService.enforceAccessPermission
            if (Am.checkComponentPermission(android.Manifest.permission.ACCESS_NETWORK_STATE, Binder.getCallingPid(), Binder.getCallingUid(), 0, -1, true)
                    != PackageManager.PERMISSION_GRANTED)
                throw new SecurityException(Binder.getCallingUid() + " does not have android.permission.ACCESS_NETWORK_STATE.");
        }
        public android.net.Network getActiveNetwork() { enforceAccess(); return null; }
        public android.net.Network getActiveNetworkForUid(int uid, boolean ib) { enforceAccess(); return null; }
        public android.net.NetworkInfo getActiveNetworkInfo() { enforceAccess(); return null; }
        public android.net.NetworkInfo getActiveNetworkInfoForUid(int uid, boolean ib) { enforceAccess(); return null; }
        public android.net.NetworkInfo getNetworkInfo(int type) { enforceAccess(); return null; }
        public android.net.NetworkInfo getNetworkInfoForUid(android.net.Network n, int uid, boolean ib) { enforceAccess(); return null; }
        public android.net.NetworkInfo[] getAllNetworkInfo() { enforceAccess(); return new android.net.NetworkInfo[0]; }
        public android.net.Network getNetworkForType(int type) { enforceAccess(); return null; }
        public android.net.Network[] getAllNetworks() { enforceAccess(); return new android.net.Network[0]; }
        public android.net.LinkProperties getLinkProperties(android.net.Network n) { enforceAccess(); return null; }
        public android.net.NetworkCapabilities getNetworkCapabilities(android.net.Network n, String pkg, String tag) { enforceAccess(); return null; }
        public boolean isActiveNetworkMetered() { enforceAccess(); return true; }
        public android.net.ProxyInfo getGlobalProxy() { return null; }
        public android.net.ProxyInfo getProxyForNetwork(android.net.Network n) { return null; }
        /** As ConnectivityService: new NetworkRequest(nc, legacyType, nextNetworkRequestId(), Type.values()[type]) (hidden). */
        android.net.NetworkRequest request(android.net.NetworkCapabilities nc, int legacy, int type) {
            try {
                Class<?> t = Class.forName("android.net.NetworkRequest$Type");
                Object ty = t.getEnumConstants()[type];
                return (android.net.NetworkRequest) android.net.NetworkRequest.class
                        .getConstructor(android.net.NetworkCapabilities.class, int.class, int.class, t)
                        .newInstance(new android.net.NetworkCapabilities(nc), legacy, ids.getAndIncrement(), ty);
            } catch (ReflectiveOperationException e) { throw new IllegalStateException(e); }
        }
        public android.net.NetworkRequest requestNetwork(int uid, android.net.NetworkCapabilities nc, int reqType, android.os.Messenger m,
                int timeout, android.os.IBinder b, int legacy, int flags, String pkg, String tag, int declared) {
            enforceAccess();
            Broker.who("connectivity.requestNetwork");
            return request(nc != null ? nc : new android.net.NetworkCapabilities(), legacy, reqType);
        }
        public android.net.NetworkRequest listenForNetwork(android.net.NetworkCapabilities nc, android.os.Messenger m, android.os.IBinder b,
                int flags, String pkg, String tag, int declared) {
            enforceAccess();
            Broker.who("connectivity.listenForNetwork");
            return request(nc, -1, 1);   // ConnectivityManager.TYPE_NONE (hidden), Type.LISTEN
        }
        public void releaseNetworkRequest(android.net.NetworkRequest r) {}
        public boolean isDefaultNetworkActive() { return false; }
        public int getRestrictBackgroundStatusByCaller() { return android.net.ConnectivityManager.RESTRICT_BACKGROUND_STATUS_DISABLED; }
        public long getEnabledConnectivityManagerFeatures() { return 0; }   // neither optional callback feature
    }

    /** TextServicesManagerService with no spell checker installed (AOSP default setting: spell checker enabled). */
    static final class TextServices extends com.android.internal.textservice.ITextServicesManager.Stub {
        @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
        }
        public android.view.textservice.SpellCheckerInfo getCurrentSpellChecker(int u, String locale) { return null; }
        public android.view.textservice.SpellCheckerSubtype getCurrentSpellCheckerSubtype(int u, boolean implicit) { return null; }
        public void getSpellCheckerService(int u, String sci, String locale, com.android.internal.textservice.ITextServicesSessionListener ts,
                com.android.internal.textservice.ISpellCheckerSessionListener sc, android.os.Bundle b, int attrs) {}   // unknown id: no answer, as AOSP
        public void finishSpellCheckerService(int u, com.android.internal.textservice.ISpellCheckerSessionListener l) {}
        public boolean isSpellCheckerEnabled(int u) { return true; }
        public android.view.textservice.SpellCheckerInfo[] getEnabledSpellCheckers(int u) { return new android.view.textservice.SpellCheckerInfo[0]; }
    }
}
