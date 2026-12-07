package ahl;

import android.content.pm.ApplicationInfo;
import android.content.pm.IPackageManagerNative;
import android.content.pm.IStagedApexObserver;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInfoNative;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.content.pm.SignatureNative;
import android.content.pm.SigningInfoNative;
import android.content.pm.StagedApexInfo;
import android.os.Binder;
import android.os.RemoteException;
import android.os.UserHandle;
import android.text.TextUtils;

/**
 * "package_native": the package manager for native code (MediaCodec asks it whether the device is handheld, audio for
 * playback capture, keystore for signers). AOSP's PackageManagerNative answers from PackageManagerService, which the broker
 * does not host; this is that class over the broker's package manager (Pm), method for method. No APEX is staged here
 * (no StagingManager): no staged APEX infos, and an observer is never called.
 */
final class PmNative extends IPackageManagerNative.Stub {
    private final Pm pm;

    PmNative(Pm pm) { this.pm = pm; }

    /** ComputerEngine.getNamesForUids: "shared:NAME" for a shared user, the package, else null (here ""); null for none */
    @Override public String[] getNamesForUids(int[] uids) {
        if (uids == null || uids.length == 0) return null;
        String[] names = new String[uids.length];
        for (int i = uids.length - 1; i >= 0; i--) {
            Pm.Pkg k = pm.forUid(uids[i]);
            String shared = k != null && k.p != null ? k.p.mSharedUserId : null;
            names[i] = k == null ? "" : shared != null ? "shared:" + shared : k.name;   // massaged for the native binder
        }
        return names;
    }

    @Override public PackageInfoNative getPackageInfoWithSigningInfo(String packageName, int userId) {
        PackageInfo pInfo = pm.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES, userId);
        if (pInfo == null) return null;
        PackageInfoNative result = new PackageInfoNative();
        result.packageName = packageName;
        if (pInfo.signingInfo == null) return result;
        result.signingInfo = new SigningInfoNative();
        Signature[] signatures = pInfo.signingInfo.hasMultipleSigners()
                ? pInfo.signingInfo.getApkContentsSigners() : pInfo.signingInfo.getSigningCertificateHistory();
        if (signatures == null) return result;
        SignatureNative[] apkContentSigners = new SignatureNative[signatures.length];
        for (int i = 0; i < signatures.length; i++) {
            SignatureNative sig = new SignatureNative();
            sig.signature = signatures[i].toByteArray();
            apkContentSigners[i] = sig;
        }
        result.signingInfo.apkContentSigners = apkContentSigners;
        return result;
    }

    @Override public PackageInfoNative[] getPackageInfoWithSigningInfoForUid(int uid) {
        String[] packageNames = pm.getPackagesForUid(uid);
        if (packageNames == null) return null;
        int userId = UserHandle.getUserId(uid);
        PackageInfoNative[] result = new PackageInfoNative[packageNames.length];
        for (int i = 0; i < packageNames.length; i++) result[i] = getPackageInfoWithSigningInfo(packageNames[i], userId);
        return result;
    }

    @Override public int getPackageUid(String packageName, long flags, int userId) { return pm.getPackageUid(packageName, flags, userId); }

    @Override public int checkPermission(String permName, String packageName, int userId) { return pm.checkPermission(permName, packageName, userId); }

    /** the installer of record; "preload" for a system app without one, else "" (a sideload) */
    @Override public String getInstallerForPackage(String packageName) {
        int callingUser = UserHandle.getUserId(Binder.getCallingUid());
        Pm.Pkg k = pm.byName.get(packageName);
        if (k != null && !TextUtils.isEmpty(k.installer)) return k.installer;
        ApplicationInfo appInfo = pm.getApplicationInfo(packageName, 0, callingUser);
        if (appInfo != null && (appInfo.flags & ApplicationInfo.FLAG_SYSTEM) != 0) return "preload";
        return "";
    }

    @Override public long getVersionCodeForPackage(String packageName) {
        try {
            PackageInfo pInfo = pm.getPackageInfo(packageName, 0, UserHandle.getUserId(Binder.getCallingUid()));
            if (pInfo != null) return pInfo.getLongVersionCode();
        } catch (Exception e) {
        }
        return 0;
    }

    @Override public int getTargetSdkVersionForPackage(String packageName) throws RemoteException {
        int targetSdk = pm.getTargetSdkVersion(packageName);
        if (targetSdk != -1) return targetSdk;
        throw new RemoteException("Couldn't get targetSdkVersion for package " + packageName);
    }

    @Override public boolean isPackageDebuggable(String packageName) throws RemoteException {
        ApplicationInfo appInfo = pm.getApplicationInfo(packageName, 0, UserHandle.getCallingUserId());
        if (appInfo != null) return (appInfo.flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0;
        throw new RemoteException("Couldn't get debug flag for package " + packageName);
    }

    @Override public boolean[] isAudioPlaybackCaptureAllowed(String[] packageNames) {
        int callingUser = UserHandle.getUserId(Binder.getCallingUid());
        boolean[] results = new boolean[packageNames.length];
        for (int i = results.length - 1; i >= 0; --i) {
            ApplicationInfo appInfo = pm.getApplicationInfo(packageNames[i], 0, callingUser);
            results[i] = appInfo != null && appInfo.isAudioPlaybackCaptureAllowed();
        }
        return results;
    }

    @Override public int getLocationFlags(String packageName) throws RemoteException {
        ApplicationInfo appInfo = pm.getApplicationInfo(packageName, 0, UserHandle.getUserId(Binder.getCallingUid()));
        if (appInfo == null) throw new RemoteException("Couldn't get ApplicationInfo for package " + packageName);
        return (appInfo.isSystemApp() ? LOCATION_SYSTEM : 0) | (appInfo.isVendor() ? LOCATION_VENDOR : 0)
                | (appInfo.isProduct() ? LOCATION_PRODUCT : 0);
    }

    /** ModuleInfoProvider: the configured module metadata provider */
    @Override public String getModuleMetadataPackageName() {
        return Broker.context.getResources().getString(com.android.internal.R.string.config_defaultModuleMetadataProvider);
    }

    @Override public boolean hasSha256SigningCertificate(String packageName, byte[] certificate) {
        return pm.hasSigningCertificate(packageName, certificate, PackageManager.CERT_INPUT_SHA256);
    }

    @Override public boolean hasSystemFeature(String featureName, int version) { return pm.hasSystemFeature(featureName, version); }

    @Override public void registerStagedApexObserver(IStagedApexObserver observer) {}
    @Override public void unregisterStagedApexObserver(IStagedApexObserver observer) {}
    @Override public StagedApexInfo[] getStagedApexInfos() { return new StagedApexInfo[0]; }
}
