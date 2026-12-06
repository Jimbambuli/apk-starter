package io.github.jimbambuli.ahl.files;

import android.app.Activity;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import java.io.File;
import java.io.OutputStream;

/**
 * Files test app (tests/smoke/files.sh): io.github.jimbambuli.ahl.files and io.github.jimbambuli.ahl.files2 (same dex, another uid). Commands in the extra
 * "url", comma separated: own (MediaStore: an own picture and download, pending -> written -> published, read back,
 * renamed, one deleted), probe:URI (another app's item: visible? readable? deletable? its file path?), then "next:PKG"
 * starts PKG with what follows. Every result is a line "FILES ..." in the app's log.
 */
public class Main extends Activity {
    static void log(String s) { System.err.println("FILES " + s); }
    /** a 1x1 PNG, as an app makes one (Bitmap.compress) */
    static final byte[] PNG;
    static {
        java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
        android.graphics.Bitmap.createBitmap(1, 1, android.graphics.Bitmap.Config.ARGB_8888).compress(android.graphics.Bitmap.CompressFormat.PNG, 100, o);
        PNG = o.toByteArray();
    }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        String cmd = getIntent().getStringExtra("url");
        log(getPackageName() + " cmd " + cmd);
        if (cmd == null) return;
        new Thread(() -> run(cmd), "files").start();
    }

    void run(String cmd) {
        String[] cs = cmd.split(",");
        for (int i = 0; i < cs.length; i++) {
            String c = cs[i];
            try {
                if (c.equals("own")) own();
                else if (c.startsWith("probe:")) probe(Uri.parse(c.substring(6)));
                else if (c.equals("ro")) readOnly();
                else if (c.equals("ext")) ext();
                else if (c.equals("space")) space();
                else if (c.equals("pick")) choose(new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("text/plain"), 1);
                else if (c.equals("create")) choose(new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("text/plain").putExtra(Intent.EXTRA_TITLE, "created.txt"), 2);
                else if (c.equals("tree")) choose(new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), 3);
                else if (c.equals("get")) choose(new Intent(Intent.ACTION_GET_CONTENT).addCategory(Intent.CATEGORY_OPENABLE).setType("text/plain"), 4);
                else if (c.startsWith("openprobe:")) openProbe(Uri.parse(c.substring(10)));
                else if (c.equals("reopen")) reopen();
                else if (c.startsWith("dl:")) download(Uri.parse(c.substring(3)));
                else if (c.startsWith("dlprobe:")) dlProbe(Uri.parse(c.substring(8)));
                else if (c.startsWith("next:")) {
                    String rest = String.join(",", java.util.Arrays.copyOfRange(cs, i + 1, cs.length)).replace("@URI", String.valueOf(lastImage)).replace("@DL", String.valueOf(lastDownload)).replace("@PICK", String.valueOf(lastPicked));
                    startActivity(new Intent().setClassName(c.substring(5), Main.class.getName()).putExtra("url", rest).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                    log("next " + c.substring(5));
                    break;
                } else log("unknown " + c);
            } catch (Throwable e) { log(c + " error " + e); }
        }
        log("done " + getPackageName());
    }

    /** Free space as an app store asks before a download: the volume of a directory in its cache, its allocatable bytes;
     *  StatFs of the data dir for comparison; the volume of its directory in the shared storage. */
    void space() throws Exception {
        android.os.storage.StorageManager sm = getSystemService(android.os.storage.StorageManager.class);
        java.io.File d = new java.io.File(getCacheDir(), "Downloads"); d.mkdirs();
        java.util.UUID u = sm.getUuidForPath(d);
        log("space uuid " + u + " allocatable " + sm.getAllocatableBytes(u) + " statfs " + new android.os.StatFs(getDataDir().getPath()).getAvailableBytes()
            + " ext " + sm.getUuidForPath(getExternalFilesDir(null)));
    }

    static Uri lastImage, lastDownload;
    static Uri lastPicked;
    java.util.concurrent.CountDownLatch chosen;
    /** A file picker of the Storage Access Framework; the next command after its answer (onActivityResult). */
    void choose(Intent i, int req) throws InterruptedException {
        chosen = new java.util.concurrent.CountDownLatch(1);
        runOnUiThread(() -> startActivityForResult(i, req));
        if (!chosen.await(180, java.util.concurrent.TimeUnit.SECONDS)) log(NAMES[req] + " no answer");
    }
    static final String[] NAMES = {"", "pick", "create", "tree", "get"};
    /** Another app's document (content Uri of a file picker) without a grant: refused. */
    void openProbe(Uri u) {
        try (java.io.InputStream in = getContentResolver().openInputStream(u)) { log("openprobe read " + new String(in.readAllBytes()).trim()); }
        catch (Exception e) { log("openprobe refused " + e.getClass().getSimpleName()); }
    }

    /** An own picture (DCIM/AhlFiles) and an own download, as an app on Android 10+ saves them (IS_PENDING). */
    void own() throws Exception {
        ContentResolver r = getContentResolver();
        ContentValues v = new ContentValues();
        v.put(MediaStore.MediaColumns.DISPLAY_NAME, getPackageName() + ".png");
        v.put(MediaStore.MediaColumns.MIME_TYPE, "image/png");
        v.put(MediaStore.MediaColumns.RELATIVE_PATH, "DCIM/AhlFiles");
        v.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri u = r.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), v);
        log("own image insert " + u);
        try (OutputStream o = r.openOutputStream(u)) { o.write(PNG); }
        v.clear(); v.put(MediaStore.MediaColumns.IS_PENDING, 0);
        log("own image publish " + r.update(u, v, null, null));
        lastImage = u;
        try (Cursor c = r.query(u, new String[] {MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.RELATIVE_PATH,
                MediaStore.MediaColumns.OWNER_PACKAGE_NAME, MediaStore.Images.ImageColumns.WIDTH}, null, null)) {
            if (c != null && c.moveToFirst()) log("own image row " + c.getString(0) + " " + c.getLong(1) + " " + c.getString(2) + " owner " + c.getString(3) + " width " + c.getInt(4));
            else log("own image row none");
        }
        ContentValues d = new ContentValues();
        d.put(MediaStore.MediaColumns.DISPLAY_NAME, getPackageName() + ".txt");
        d.put(MediaStore.MediaColumns.MIME_TYPE, "text/plain");
        Uri du = r.insert(MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), d);
        try (OutputStream o = r.openOutputStream(du)) { o.write("hallo\n".getBytes()); }
        // Closing the file starts MediaProvider's scan of its path in the background. A rename that overtakes it leaves the
        // scan looking at a path that is gone: it deletes the row, which the rename has just moved. Wait for the scan's result.
        awaitSize(du, 6);
        log("own download " + du + " path " + path(du));
        d.clear(); d.put(MediaStore.MediaColumns.DISPLAY_NAME, getPackageName() + "-2.txt");
        log("own download rename " + r.update(du, d, null, null) + " path " + path(du));
        Uri tmp = r.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), v(getPackageName() + "-tmp.png"));
        try (OutputStream o = r.openOutputStream(tmp)) { o.write(PNG); }
        String tp = path(tmp);
        log("own delete " + r.delete(tmp, null, null) + " file gone " + !new File(tp).exists());
        log("own images visible " + count(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)));
    }
    static ContentValues v(String name) {
        ContentValues v = new ContentValues();
        v.put(MediaStore.MediaColumns.DISPLAY_NAME, name); v.put(MediaStore.MediaColumns.MIME_TYPE, "image/png");
        v.put(MediaStore.MediaColumns.RELATIVE_PATH, "DCIM/AhlFiles");
        return v;
    }
    /** Waits until MediaProvider's scan has put the size of the written file into the row of u (at most 10 s). */
    void awaitSize(Uri u, long size) throws InterruptedException {
        for (int i = 0; i < 200; i++) {
            try (Cursor c = getContentResolver().query(u, new String[] {MediaStore.MediaColumns.SIZE}, null, null)) {
                if (c != null && c.moveToFirst() && c.getLong(0) == size) return;
            }
            Thread.sleep(50);
        }
        log("scan did not finish " + u);
    }

    String path(Uri u) {
        try (Cursor c = getContentResolver().query(u, new String[] {MediaStore.MediaColumns.DATA}, null, null)) {
            return c != null && c.moveToFirst() ? c.getString(0) : null;
        }
    }
    int count(Uri u) {
        try (Cursor c = getContentResolver().query(u, new String[] {MediaStore.MediaColumns._ID}, null, null)) { return c == null ? -1 : c.getCount(); }
    }

    /** The file picker's answer: a picked document is read, changed and saved, its access kept over a restart
     *  (takePersistableUriPermission); a created one written; of a tree the children listed and a file made in it;
     *  GET_CONTENT read (no persistable access). Then the next command (choose). */
    @Override protected void onActivityResult(int req, int res, Intent data) {
        Uri u = data == null ? null : data.getData();
        String n = req < NAMES.length ? NAMES[req] : "?";
        if (u == null) { log(n + " nothing " + res); if (chosen != null) chosen.countDown(); return; }
        new Thread(() -> {
            try {
                ContentResolver r = getContentResolver();
                if (req != 4) r.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                if (req == 1) {
                    String old;
                    try (java.io.InputStream in = r.openInputStream(u)) { old = new String(in.readAllBytes()); }
                    try (OutputStream o = r.openOutputStream(u, "wt")) { o.write((old + "+edited\n").getBytes()); }
                    getSharedPreferences("files", MODE_PRIVATE).edit().putString("picked", u.toString()).commit();
                    lastPicked = u;
                    log("pick " + u + " read " + old.trim() + " saved persisted " + r.getPersistedUriPermissions().size());
                } else if (req == 2) {
                    try (OutputStream o = r.openOutputStream(u)) { o.write("created\n".getBytes()); }
                    log("create " + u + " written");
                } else if (req == 3) {
                    String doc = android.provider.DocumentsContract.getTreeDocumentId(u);
                    java.util.List<String> names = new java.util.ArrayList<>();
                    try (Cursor c = r.query(android.provider.DocumentsContract.buildChildDocumentsUriUsingTree(u, doc),
                            new String[] {android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME}, null, null, null)) {
                        while (c != null && c.moveToNext()) names.add(c.getString(0));
                    }
                    java.util.Collections.sort(names);
                    Uri made = android.provider.DocumentsContract.createDocument(r, android.provider.DocumentsContract.buildDocumentUriUsingTree(u, doc), "text/plain", "tree.txt");
                    try (OutputStream o = r.openOutputStream(made)) { o.write("tree\n".getBytes()); }
                    log("tree " + u + " children " + names + " made " + made);
                } else {
                    try (java.io.InputStream in = r.openInputStream(u)) { log("get " + u + " read " + new String(in.readAllBytes()).trim()); }
                }
            } catch (Exception e) { log(n + " error " + e); }
            finally { if (chosen != null) chosen.countDown(); }
        }).start();
    }
    /** After a restart of the broker: the picked document again, with the kept access only. */
    void reopen() throws Exception {
        Uri u = Uri.parse(getSharedPreferences("files", MODE_PRIVATE).getString("picked", ""));
        boolean kept = false;
        for (android.content.UriPermission p : getContentResolver().getPersistedUriPermissions()) kept |= p.getUri().equals(u) && p.isReadPermission() && p.isWritePermission();
        String s;
        try (java.io.InputStream in = getContentResolver().openInputStream(u)) { s = new String(in.readAllBytes()).replace("\n", "|"); }
        log("reopen kept " + kept + " read " + s);
    }
    /** DownloadManager: SRC into the public Download folder with a notification when done; waits for
     *  ACTION_DOWNLOAD_COMPLETE, then the row (content://downloads/my_downloads) and the file as the app gets them. */
    void download(Uri src) throws Exception {
        android.app.DownloadManager dm = getSystemService(android.app.DownloadManager.class);
        java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
        long[] got = {-1};
        registerReceiver(new android.content.BroadcastReceiver() {
            @Override public void onReceive(android.content.Context c, Intent i) { got[0] = i.getLongExtra(android.app.DownloadManager.EXTRA_DOWNLOAD_ID, -1); done.countDown(); }
        }, new android.content.IntentFilter(android.app.DownloadManager.ACTION_DOWNLOAD_COMPLETE), RECEIVER_EXPORTED);
        long id = dm.enqueue(new android.app.DownloadManager.Request(src).setTitle("ahl-dl.txt")
                .setDestinationInExternalPublicDir(android.os.Environment.DIRECTORY_DOWNLOADS, "ahl-dl.txt")
                .setNotificationVisibility(android.app.DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED));
        log("dl enqueue " + id);
        log("dl complete broadcast " + (done.await(60, java.util.concurrent.TimeUnit.SECONDS) ? got[0] : "none"));
        try (Cursor c = dm.query(new android.app.DownloadManager.Query().setFilterById(id))) {
            if (c != null && c.moveToFirst())
                log("dl row status " + c.getInt(c.getColumnIndexOrThrow(android.app.DownloadManager.COLUMN_STATUS))
                        + " bytes " + c.getLong(c.getColumnIndexOrThrow(android.app.DownloadManager.COLUMN_TOTAL_SIZE_BYTES))
                        + " local " + c.getString(c.getColumnIndexOrThrow(android.app.DownloadManager.COLUMN_LOCAL_URI)));
            else log("dl row none");
        }
        lastDownload = dm.getUriForDownloadedFile(id);
        String s;
        try (ParcelFileDescriptor p = dm.openDownloadedFile(id); java.io.InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(p)) {
            s = new String(in.readAllBytes()).trim();
        }
        log("dl file " + lastDownload + " type " + dm.getMimeTypeForDownloadedFile(id) + " read " + s);
    }
    /** Another app's download (content://downloads/...): not visible, not readable. */
    void dlProbe(Uri u) {
        try (Cursor c = getContentResolver().query(u, null, null, null, null)) { log("dlprobe rows " + (c == null ? -1 : c.getCount())); }
        catch (Exception e) { log("dlprobe query refused " + e.getClass().getSimpleName()); }
        try (ParcelFileDescriptor p = getContentResolver().openFileDescriptor(u, "r")) { log("dlprobe read ok"); }
        catch (Exception e) { log("dlprobe read refused " + e.getClass().getSimpleName()); }
    }
    /** A picture into Pictures (the desktop's folder, read only as in 0.9.5): refused. */
    void readOnly() {
        ContentResolver r = getContentResolver();
        ContentValues v = v(getPackageName() + "-ro.png");
        v.put(MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/AhlFiles");
        try {
            Uri u = r.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), v);
            try (OutputStream o = r.openOutputStream(u)) { o.write(PNG); }
            log("ro written " + u);
        } catch (Exception e) { log("ro refused " + e.getClass().getSimpleName()); }
    }
    /** Its own directory in the shared storage (getExternalFilesDir), by path. */
    void ext() throws Exception {
        File f = new File(getExternalFilesDir(null), "own.txt");
        try (java.io.FileOutputStream o = new java.io.FileOutputStream(f)) { o.write("own".getBytes()); }
        log("ext " + f + " " + f.length() + " media dir " + getExternalMediaDirs()[0].isDirectory());
    }
    /** Another app's picture: what this app sees of it. */
    void probe(Uri u) {
        ContentResolver r = getContentResolver();
        // the desktop's picture (files.sh puts desktop.png into its Pictures folder): indexed by MediaProvider's volume scan
        Uri imgs = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
        int desk = 0;
        for (int i = 0; i < 200 && desk == 0; i++) {
            try (Cursor c = r.query(imgs, new String[] {MediaStore.MediaColumns._ID}, MediaStore.MediaColumns.DISPLAY_NAME + "=?", new String[] {"desktop.png"}, null)) {
                desk = c == null ? 0 : c.getCount();
            }
            if (desk == 0) android.os.SystemClock.sleep(100);
        }
        log("probe desktop picture visible " + desk);
        log("probe images visible " + count(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY))
                + " downloads visible " + count(MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)));
        try (ParcelFileDescriptor p = r.openFileDescriptor(u, "r")) { log("probe read ok " + p.getStatSize()); }
        catch (Exception e) { log("probe read refused " + e.getClass().getSimpleName()); }
        try (ParcelFileDescriptor p = r.openFileDescriptor(u, "w")) { log("probe write ok"); }
        catch (Exception e) { log("probe write refused " + e.getClass().getSimpleName()); }
        try { log("probe delete " + r.delete(u, null, null)); }
        catch (Exception e) { log("probe delete refused " + e.getClass().getSimpleName()); }
        File f = new File("/storage/emulated/0/DCIM/AhlFiles/io.github.jimbambuli.ahl.files.png");
        log("probe path exists " + f.exists() + " readable " + f.canRead() + " list " + java.util.Arrays.toString(new File("/storage/emulated/0").list()));
    }
}
