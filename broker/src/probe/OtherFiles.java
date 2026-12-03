package probe;

import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.provider.DocumentsContract.Document;
import android.provider.DocumentsContract.Root;
import java.io.File;
import java.io.FileNotFoundException;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * DocumentsUI's root "Other files" (declared by the desktop package, served here in the broker): files outside the shared
 * storage. Listing the root asks the desktop for a folder (FileChooser portal, OpenFile with directory; in a Flatpak the
 * folder comes through the document portal); the folders picked so far are its children. Below them it is a
 * FileSystemProvider as ExternalStorageProvider (open, create, rename, delete, trees and isChildDocument), so
 * OPEN_DOCUMENT, CREATE_DOCUMENT, OPEN_DOCUMENT_TREE and GET_CONTENT work as on the shared storage. The picked folders
 * are kept (/data/system/other-files.txt), so kept Uri permissions open again after a restart. Document ids:
 * "root", or "N:RELATIVE/PATH" (N: the folder's index). Only DocumentsUI (MANAGE_DOCUMENTS) queries; apps get its
 * documents by the grants DocumentsUI gives. No visible (media) path: opening does not go through MediaStore.
 */
final class OtherFiles extends com.android.internal.content.FileSystemProvider {
    static final String AUTH = DesktopOpen.PKG + ".documents", ROOT = "root";
    static final File KEPT = new File("/data/system/other-files.txt");
    private static OtherFiles instance;
    android.content.pm.ProviderInfo info;
    final List<File> picked = new ArrayList<>();

    /** The broker's instance (created on first use), as SettingsStore. */
    static synchronized android.app.ContentProviderHolder holder(android.content.pm.ProviderInfo pi) {
        if (instance == null) {
            OtherFiles o = new OtherFiles();
            android.content.Context ctx;
            try { ctx = D.systemContext(); } catch (Throwable e) { throw new IllegalStateException(e); }
            // FileSystemProvider's handler (written files, directory observers) on a thread of its own with a Looper
            android.os.HandlerThread t = new android.os.HandlerThread("other-files");
            t.start();
            new android.os.Handler(t.getLooper()).runWithScissors(() -> o.attachInfo(ctx, pi), 0);
            o.info = pi;
            instance = o;
            D.log("broker: other files provider, " + o.picked.size() + " folder(s) kept");
        }
        android.app.ContentProviderHolder h = new android.app.ContentProviderHolder(instance.info);
        h.provider = instance.getIContentProvider();
        h.noReleaseNeeded = true;
        return h;
    }

    @Override public boolean onCreate() {
        super.onCreate(columns(null));   // the default projection of its queries
        try { for (String l : Files.readAllLines(KEPT.toPath())) if (!l.isEmpty()) picked.add(new File(l)); }
        catch (java.io.IOException e) { /* none yet */ }
        return true;
    }

    String text(String name, String fallback) {
        try {
            android.content.res.Resources r = getContext().getPackageManager().getResourcesForApplication(DesktopOpen.PKG);
            int id = r.getIdentifier(name, "string", DesktopOpen.PKG);
            return id == 0 ? fallback : r.getString(id);
        } catch (Exception e) { return fallback; }
    }
    int icon() {
        try { return getContext().getPackageManager().getResourcesForApplication(DesktopOpen.PKG).getIdentifier("desktop", "drawable", DesktopOpen.PKG); }
        catch (Exception e) { return 0; }
    }

    @Override public Cursor queryRoots(String[] projection) {
        MatrixCursor c = new MatrixCursor(projection != null ? projection : new String[] {Root.COLUMN_ROOT_ID, Root.COLUMN_FLAGS, Root.COLUMN_ICON,
                Root.COLUMN_TITLE, Root.COLUMN_DOCUMENT_ID, Root.COLUMN_MIME_TYPES});
        c.newRow().add(Root.COLUMN_ROOT_ID, "others").add(Root.COLUMN_FLAGS, Root.FLAG_SUPPORTS_CREATE | Root.FLAG_SUPPORTS_IS_CHILD | Root.FLAG_LOCAL_ONLY)
                .add(Root.COLUMN_ICON, icon()).add(Root.COLUMN_TITLE, text("other_files", "Other files")).add(Root.COLUMN_DOCUMENT_ID, ROOT)
                .add(Root.COLUMN_MIME_TYPES, "*/*");
        return c;
    }

    // ---- files the command line gave (an app started with a file of the desktop, AppConfig "file"): "f:N", read only.
    // The broker holds the open file and opens it again for each use (/proc/self/fd/N): it need not see the path
    // (natively it sees only the desktop's folders, in a Flatpak the file comes through the document portal). Not kept
    // over a restart: the next start gives it again.
    static final class Given { final android.os.ParcelFileDescriptor fd; final String name; Given(android.os.ParcelFileDescriptor f, String n) { fd = f; name = n; } }
    final List<Given> given = new ArrayList<>();

    /** An open file the command line gave: its document Uri. */
    static Uri forFile(android.os.ParcelFileDescriptor fd, String name) {
        android.content.pm.ProviderInfo pi = Broker.pm.resolveContentProvider(AUTH, android.content.pm.PackageManager.GET_URI_PERMISSION_PATTERNS, 0);
        if (pi == null) throw new IllegalStateException("no provider " + AUTH);
        holder(pi);
        try { if (!android.system.OsConstants.S_ISREG(android.system.Os.fstat(fd.getFileDescriptor()).st_mode)) throw new IllegalArgumentException("not a file: " + name); }
        catch (android.system.ErrnoException e) { throw new IllegalArgumentException(name + ": " + e.getMessage()); }
        synchronized (instance.given) {
            instance.given.add(new Given(fd, name.replace('/', '_')));
            return android.provider.DocumentsContract.buildDocumentUri(AUTH, "f:" + (instance.given.size() - 1));
        }
    }
    Given given(String docId) throws FileNotFoundException {
        int n = docId.startsWith("f:") ? parse(docId.substring(2)) : -1;
        synchronized (given) {
            if (n < 0 || n >= given.size()) throw new FileNotFoundException("No such document " + docId);
            return given.get(n);
        }
    }
    static String type(String name) {
        int d = name.lastIndexOf('.');
        String t = d < 0 ? null : android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substring(d + 1).toLowerCase(java.util.Locale.ROOT));
        return t != null ? t : "application/octet-stream";
    }
    @Override public android.os.ParcelFileDescriptor openDocument(String docId, String mode, android.os.CancellationSignal signal) throws FileNotFoundException {
        if (docId.startsWith("f:") && android.os.ParcelFileDescriptor.parseMode(mode) != android.os.ParcelFileDescriptor.MODE_READ_ONLY)
            throw new SecurityException("read only: " + docId);
        return super.openDocument(docId, mode, signal);
    }

    @Override protected File getFileForDocId(String docId, boolean visible) throws FileNotFoundException {
        if (visible) return null;   // not a MediaStore path
        if (docId.startsWith("f:")) return new File("/proc/self/fd/" + given(docId).fd.getFd());
        int i = docId.indexOf(':');
        File base;
        synchronized (picked) {
            int n = i < 0 ? -1 : parse(docId.substring(0, i));
            if (n < 0 || n >= picked.size()) throw new FileNotFoundException("No such document " + docId);
            base = picked.get(n);
        }
        File f = docId.length() == i + 1 ? base : new File(base, docId.substring(i + 1));
        // nothing outside the picked folder (as ExternalStorageProvider: canonical, no "..")
        try {
            String b = base.getCanonicalPath(), p = f.getCanonicalPath();
            if (!p.equals(b) && !p.startsWith(b + "/")) throw new FileNotFoundException("Not in a picked folder: " + docId);
        } catch (java.io.IOException e) { throw new FileNotFoundException(e.toString()); }
        return f;
    }
    static int parse(String s) { try { return Integer.parseInt(s); } catch (NumberFormatException e) { return -1; } }
    @Override protected String getDocIdForFile(File f) throws FileNotFoundException {
        String p = f.getAbsolutePath();
        synchronized (picked) {
            for (int n = 0; n < picked.size(); n++) {
                String b = picked.get(n).getAbsolutePath();
                if (p.equals(b)) return n + ":";
                if (p.startsWith(b + "/")) return n + ":" + p.substring(b.length() + 1);
            }
        }
        throw new FileNotFoundException("Not in a picked folder: " + f);
    }
    @Override protected Uri buildNotificationUri(String docId) { return android.provider.DocumentsContract.buildChildDocumentsUri(AUTH, docId); }

    static String[] columns(String[] projection) {
        return projection != null ? projection : new String[] {Document.COLUMN_DOCUMENT_ID, Document.COLUMN_MIME_TYPE, Document.COLUMN_DISPLAY_NAME,
                Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS, Document.COLUMN_SIZE};
    }
    @Override public Cursor queryDocument(String docId, String[] projection) throws FileNotFoundException {
        if (docId.startsWith("f:")) {
            Given g = given(docId);
            MatrixCursor c = new MatrixCursor(columns(projection));
            c.newRow().add(Document.COLUMN_DOCUMENT_ID, docId).add(Document.COLUMN_MIME_TYPE, type(g.name)).add(Document.COLUMN_DISPLAY_NAME, g.name)
                    .add(Document.COLUMN_SIZE, g.fd.getStatSize()).add(Document.COLUMN_FLAGS, 0);
            return c;
        }
        if (!ROOT.equals(docId)) return super.queryDocument(docId, projection);
        MatrixCursor c = new MatrixCursor(columns(projection));
        c.newRow().add(Document.COLUMN_DOCUMENT_ID, ROOT).add(Document.COLUMN_MIME_TYPE, Document.MIME_TYPE_DIR)
                .add(Document.COLUMN_DISPLAY_NAME, text("other_files", "Other files")).add(Document.COLUMN_FLAGS, 0);
        return c;
    }
    /** The root's children: after asking the desktop for a folder, the folders picked so far. */
    @Override public Cursor queryChildDocuments(String docId, String[] projection, String sortOrder) throws FileNotFoundException {
        if (!ROOT.equals(docId)) return super.queryChildDocuments(docId, projection, sortOrder);
        File f = ask();
        MatrixCursor c = new MatrixCursor(columns(projection));
        List<File> l;
        if (f != null) keep(f);
        synchronized (picked) { l = new ArrayList<>(picked); }
        for (File p : l) if (p.isDirectory()) includeFile(c, getDocIdForFile(p), p);
        return c;
    }
    /** A folder of the desktop the user gave (portal): kept. */
    String keep(File f) throws FileNotFoundException {
        synchronized (picked) {
            if (!picked.contains(f)) {
                picked.add(f);
                StringBuilder s = new StringBuilder();
                for (File p : picked) s.append(p.getPath()).append('\n');
                try { KEPT.getParentFile().mkdirs(); Files.write(KEPT.toPath(), s.toString().getBytes()); }
                catch (java.io.IOException e) { D.log("broker: other files: " + e); }
            }
            return picked.indexOf(f) + ":";
        }
    }
    @Override public boolean isChildDocument(String parent, String docId) {
        if (parent.startsWith("f:") || docId.startsWith("f:")) return false;
        if (ROOT.equals(parent)) return !ROOT.equals(docId);
        return !ROOT.equals(docId) && super.isChildDocument(parent, docId);
    }
    @Override public String getDocumentType(String docId) throws FileNotFoundException {
        if (docId.startsWith("f:")) return type(given(docId).name);
        return ROOT.equals(docId) ? Document.MIME_TYPE_DIR : super.getDocumentType(docId);
    }

    /** FileChooser portal: a folder (OpenFile, directory); null if the user cancelled or there is no portal. */
    File ask() {
        Map<String, Object> o = new HashMap<>();
        o.put("directory", true);
        o.put("modal", true);
        String[] got = {null};
        java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
        Dbus b = null;
        try {
            b = Dbus.session();
            Portal.request(b, "org.freedesktop.portal.FileChooser", "OpenFile", "ssa{sv}", new Object[] {"", text("other_files", "Other files")}, o, (r, m) -> {
                Object u = r == 0 ? m.get("uris") : null;
                if (u instanceof List && !((List<?>) u).isEmpty()) got[0] = String.valueOf(((List<?>) u).get(0));
                D.log("broker: other files: FileChooser " + (r == 0 ? "done" : r == 1 ? "cancelled" : "ended") + (got[0] != null ? " " + got[0] : ""));
                done.countDown();
            });
            if (!done.await(10, java.util.concurrent.TimeUnit.MINUTES)) D.log("broker: other files: no answer of the FileChooser portal");
        } catch (Exception e) { D.log("broker: other files: FileChooser: " + e); }
        finally { if (b != null) b.close(); }
        if (got[0] == null || !got[0].startsWith("file:")) return null;
        return new File(Uri.parse(got[0]).getPath());
    }
}
