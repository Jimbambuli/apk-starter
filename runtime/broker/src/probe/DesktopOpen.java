package probe;

import android.content.IContentProvider;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ProviderInfo;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.*;

/**
 * The activities of the system package "desktop" (broker/desktop): targets of Android's choosers whose intents the broker hands
 * to the desktop instead of starting a process. VIEW: the OpenURI portal (links, tel: for the dialer; files as a copy, the desktop asks which
 * program), SEND and SENDTO: the e-mail portal. A content Uri is read with the target's rights: a grant of the
 * intent, or what its provider lets every app read.
 */
final class DesktopOpen {
    static final String PKG = "io.github.jimbambuli.apkstarter.desktop", RESOLVER = "com.android.internal.app.ResolverActivity", BLUETOOTH = PKG + ".RequestBluetooth", LOGS = PKG + ".Logs";
    static final String ITF = "org.freedesktop.portal.OpenURI";

    static boolean target(android.content.pm.ActivityInfo ai) { return ai.packageName.equals(PKG) && !ai.name.equals(RESOLVER) && !ai.name.equals(BLUETOOTH) && !ai.name.equals(Biometrics.DIALOG); }

    /** Off the caller's thread (providers start, portals ask); failures are logged, the target "activity" was started. */
    static void start(android.content.pm.ActivityInfo ai, Intent intent, String type, int uid) {
        Thread t = new Thread(() -> {
            try { if (ai.name.equals(LOGS)) logs(intent); else if (ai.name.endsWith(".Mail")) mail(intent, uid); else open(intent, uid); }
            catch (Throwable e) { D.log("broker: desktop open " + intent + ": " + e); }
        }, "desktop-open");
        t.setDaemon(true);
        t.start();
    }

    /** A portal request on a connection of its own, closed with the answer. */
    static void request(String itf, String method, String sig, Object[] args, Map<String, Object> o, String what) throws Dbus.Error {
        Dbus b = Dbus.session();
        try { Portal.request(b, itf, method, sig, args, o, (r, m) -> { done(what, r); b.close(); }); }
        catch (Dbus.Error e) { b.close(); throw e; }
    }
    static void done(String what, long response) { D.log("broker: desktop open: " + what + (response == 0 ? " done" : response == 1 ? " cancelled" : " ended")); }

    static void dial(Uri number, int uid) {
        Thread t = new Thread(() -> { try { open(new Intent(Intent.ACTION_CALL, number), uid); } catch (Exception e) { D.log("broker: desktop dialer: " + e); } }, "desktop-open");
        t.setDaemon(true);
        t.start();
    }
    static void open(Intent intent, int uid) throws Exception {
        Uri u = Intent.ACTION_SEND.equals(intent.getAction()) ? intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri.class) : intent.getData();
        if (u == null) throw new IllegalArgumentException("no data");
        if ("tel".equals(u.getScheme())) u = Uri.parse("tel:" + u.getSchemeSpecificPart());   // dialers take it as it is (+41, not %2B41)
        if (!"content".equals(u.getScheme())) {
            D.log("broker: desktop open: OpenURI " + u.getScheme() + " link from uid " + uid);
            request(ITF, "OpenURI", "ssa{sv}", new Object[] {"", u.toString()}, new HashMap<>(), "link");
            return;
        }
        File f = copy(u);
        D.log("broker: desktop open: OpenFile " + f.getName() + " from uid " + uid);
        try (ParcelFileDescriptor p = ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)) {
            Map<String, Object> o = new HashMap<>();
            o.put("ask", true);
            request(ITF, "OpenFile", "sha{sv}", new Object[] {"", p.getFd()}, o, "file");
        }
    }

    /** The folder with the app's log (and its recordings) in the desktop's file manager. */
    static void logs(Intent i) throws Exception {
        String pkg = i.getData().getSchemeSpecificPart();
        if (Broker.pm.byName.get(pkg) == null) return;
        File f = new File(System.getenv("WEGC_RUN") + "/apps/" + pkg + ".log");
        try (ParcelFileDescriptor p = ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)) {
            request(ITF, "OpenDirectory", "sha{sv}", new Object[] {"", p.getFd()}, new HashMap<>(), "log folder");
        }
    }

    static void mail(Intent i, int uid) throws Exception {
        Map<String, Object> o = new HashMap<>();
        List<Uri> streams = new ArrayList<>();
        if (Intent.ACTION_SENDTO.equals(i.getAction()) && i.getData() != null) {
            android.net.MailTo m = android.net.MailTo.parse(i.getDataString());
            if (m.getTo() != null && !m.getTo().isEmpty()) o.put("addresses", List.of(m.getTo().split(",\\s*")));
            if (m.getCc() != null && !m.getCc().isEmpty()) o.put("cc", List.of(m.getCc().split(",\\s*")));
            if (m.getSubject() != null) o.put("subject", m.getSubject());
            if (m.getBody() != null) o.put("body", m.getBody());
        }
        String[] keys = {Intent.EXTRA_EMAIL, "addresses", Intent.EXTRA_CC, "cc", Intent.EXTRA_BCC, "bcc"};
        for (int k = 0; k < keys.length; k += 2) { String[] a = i.getStringArrayExtra(keys[k]); if (a != null && a.length > 0) o.put(keys[k + 1], List.of(a)); }
        CharSequence s = i.getCharSequenceExtra(Intent.EXTRA_SUBJECT), t = i.getCharSequenceExtra(Intent.EXTRA_TEXT);
        if (s != null) o.put("subject", s.toString());
        if (t != null) o.put("body", t.toString());
        if (Intent.ACTION_SEND_MULTIPLE.equals(i.getAction())) { List<Uri> l = i.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri.class); if (l != null) streams.addAll(l); }
        else if (i.getParcelableExtra(Intent.EXTRA_STREAM, Uri.class) != null) streams.add(i.getParcelableExtra(Intent.EXTRA_STREAM, Uri.class));
        List<ParcelFileDescriptor> files = new ArrayList<>();
        List<Integer> fds = new ArrayList<>();
        for (Uri u : streams) { ParcelFileDescriptor p = ParcelFileDescriptor.open(copy(u), ParcelFileDescriptor.MODE_READ_ONLY); files.add(p); fds.add(p.getFd()); }
        if (!fds.isEmpty()) o.put("attachment_fds", new Dbus.Var("ah", fds));
        D.log("broker: desktop open: ComposeEmail with " + fds.size() + " attachment(s) from uid " + uid);
        try { request("org.freedesktop.portal.Email", "ComposeEmail", "sa{sv}", new Object[] {""}, o, "e-mail"); }
        finally { for (ParcelFileDescriptor p : files) p.close(); }
    }

    /** The content as a file with its display name, where the desktop can read it (the broker's run directory); copies
     *  of earlier opens are removed after a day. */
    static File copy(Uri u) throws Exception {
        if (!"content".equals(u.getScheme())) throw new SecurityException("not a content Uri: " + u);
        Pm.Pkg me = Broker.pm.byName.get(PKG);
        ProviderInfo pi = Broker.pm.resolveContentProvider(u.getAuthority(), PackageManager.GET_URI_PERMISSION_PATTERNS, 0);
        if (pi == null || !UriGrants.hasAccess(pi, u, me.uid, Intent.FLAG_GRANT_READ_URI_PERMISSION)) throw new SecurityException("no access to " + u);
        IContentProvider p = ((Am.Ams) Broker.SERVICES.get("activity")).getContentProvider(null, "android", u.getAuthority(), 0, false).provider;
        android.content.AttributionSource src = new android.content.AttributionSource.Builder(android.os.Process.SYSTEM_UID).setPackageName("android").build();
        String name = null;
        try (android.database.Cursor c = p.query(src, u, new String[] {android.provider.OpenableColumns.DISPLAY_NAME}, null, null)) {
            if (c != null && c.moveToFirst()) name = c.getString(0);
        } catch (RuntimeException e) { D.log("broker: desktop open: name of " + u + ": " + e); }
        if (name == null) name = u.getLastPathSegment() == null ? "file" : u.getLastPathSegment();
        name = name.replaceAll("[/\\x00-\\x1f]", "_");
        if (name.startsWith(".")) name = "_" + name;
        if (name.indexOf('.') < 0) {
            String ext = android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(p.getType(src, u));
            if (ext != null) name += "." + ext;
        }
        // at its path on the host: the portal finds the file by it (/data is RUN/broker)
        File base = new File(System.getenv("WEGC_RUN") + "/broker/desktop-open");
        base.mkdirs();
        File[] old = base.listFiles();
        if (old != null) for (File d : old) if (System.currentTimeMillis() - d.lastModified() > 86400000L) { File[] l = d.listFiles(); if (l != null) for (File x : l) x.delete(); d.delete(); }
        File dir = new File(base, Long.toString(System.nanoTime(), 36));
        dir.mkdir();
        File f = new File(dir, name);
        try (ParcelFileDescriptor in = p.openFile(src, u, "r", null); FileInputStream is = new FileInputStream(in.getFileDescriptor()); FileOutputStream os = new FileOutputStream(f)) {
            is.transferTo(os);
        } finally { UriGrants.end(me.uid, u); }
        return f;
    }
}
