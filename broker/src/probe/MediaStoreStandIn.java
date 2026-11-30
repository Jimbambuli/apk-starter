package probe;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.pm.ProviderInfo;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;

/**
 * The "media" authority without MediaProvider (no media index is built here): MediaStore.scanFile, which
 * FileSystemProvider (ExternalStorageProvider) calls after creating or changing a document, is accepted and indexes
 * nothing (no media Uri in the reply, as MediaProvider for a file it does not index). Every other call is refused as
 * for an unknown authority; queries find nothing.
 */
final class MediaStoreStandIn extends ContentProvider {
    static final String AUTH = android.provider.MediaStore.AUTHORITY;
    ProviderInfo info;

    static MediaStoreStandIn create(android.content.Context ctx) {
        MediaStoreStandIn m = new MediaStoreStandIn();
        ProviderInfo pi = new ProviderInfo();
        pi.authority = AUTH; pi.name = MediaStoreStandIn.class.getName(); pi.packageName = "com.android.providers.media.module";
        pi.exported = true; pi.applicationInfo = new android.content.pm.ApplicationInfo();
        pi.applicationInfo.packageName = pi.packageName; pi.applicationInfo.uid = android.os.Process.SYSTEM_UID;
        pi.processName = "system";
        m.info = pi;
        m.attachInfo(ctx, pi);
        return m;
    }
    android.app.ContentProviderHolder holder() {
        android.app.ContentProviderHolder h = new android.app.ContentProviderHolder(info);
        h.provider = getIContentProvider();
        h.noReleaseNeeded = true;
        return h;
    }
    @Override public boolean onCreate() { return true; }
    @Override public Bundle call(String method, String arg, Bundle extras) {
        if ("scan_file".equals(method)) return new Bundle();   // MediaStore.SCAN_FILE_CALL (@hide)
        throw new IllegalArgumentException("Unsupported call: " + method + " (no media index)");
    }
    @Override public Cursor query(Uri u, String[] p, String s, String[] a, String o) { return null; }
    @Override public String getType(Uri u) { return null; }
    @Override public Uri insert(Uri u, ContentValues v) { return null; }
    @Override public int delete(Uri u, String s, String[] a) { return 0; }
    @Override public int update(Uri u, ContentValues v, String s, String[] a) { return 0; }
}
