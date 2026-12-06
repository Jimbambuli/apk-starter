package com.android.server.uri;
/** Compile-time stub of services.jar's UriGrantsManagerInternal: the part the broker implements (ahl.AppWidgets, ahl.Shortcuts). */
public interface UriGrantsManagerInternal {
    boolean checkUriPermission(GrantUri grantUri, int uid, int modeFlags, boolean isFullAccessForContentUri);
    int checkGrantUriPermission(int callingUid, String targetPkg, android.net.Uri uri, int modeFlags, int userId);
    android.os.IBinder newUriPermissionOwner(String name);
    void revokeUriPermissionFromOwner(android.os.IBinder token, android.net.Uri uri, int mode, int userId);
}
