package io.github.jimbambuli.apkstarter;

import android.app.PendingIntent;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** Installing through PackageInstaller sessions: one APK, several split APKs, or a bundle (.apks from bundletool or
 *  SAI, .xapk from APKPure, .apkm from APKMirror) whose *.apk members are the parts. Android itself checks the parts
 *  (a missing required split ends in INSTALL_FAILED_MISSING_SPLIT) and asks the user to confirm. */
final class Installer {
    static final String ACTION_STATUS = "io.github.jimbambuli.apkstarter.INSTALL_STATUS";
    static final String EXTRA_NAME = "name";
    static final String EXTRA_SETUP = "setup";     // part of «Get apps» / «Set up microG»
    private static final int MAX_PARTS = 200;

    private Installer() {
    }

    static String displayName(ContentResolver cr, Uri uri) {
        try (Cursor c = cr.query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst() && c.getString(0) != null) return c.getString(0);
        } catch (RuntimeException ignored) {
            // a provider without OpenableColumns: fall back to the last path segment
        }
        String last = uri.getLastPathSegment();
        return last == null ? "file" : last;
    }

    /** Copies the files into dir (sessions need their sizes) and unpacks bundles; returns the APK parts. */
    static List<File> prepare(Context c, List<Uri> uris, File dir) throws IOException {
        if (!dir.mkdirs() && !dir.isDirectory()) throw new IOException("cannot create " + dir);
        List<File> out = new ArrayList<>();
        for (Uri uri : uris) {
            File f = new File(dir, out.size() + "-" + displayName(c.getContentResolver(), uri).replace('/', '_'));
            try (InputStream in = c.getContentResolver().openInputStream(uri);
                 OutputStream o = new FileOutputStream(f)) {
                if (in == null) throw new IOException("cannot open " + uri);
                in.transferTo(o);
            }
            if (isBundle(f)) {
                out.addAll(unpack(f, dir));
                f.delete();
            } else {
                out.add(f);
            }
        }
        return select(out);
    }

    /** A bundle by its name, or a ZIP without AndroidManifest.xml at the top (an APK always has one). */
    private static boolean isBundle(File f) throws IOException {
        String n = f.getName().toLowerCase(Locale.ROOT);
        if (n.endsWith(".apks") || n.endsWith(".xapk") || n.endsWith(".apkm")) return true;
        if (n.endsWith(".apk")) return false;
        try (ZipFile z = new ZipFile(f)) {
            return z.getEntry("AndroidManifest.xml") == null;
        }
    }

    private static List<File> unpack(File bundle, File dir) throws IOException {
        List<File> out = new ArrayList<>();
        try (ZipFile z = new ZipFile(bundle)) {
            for (Enumeration<? extends ZipEntry> e = z.entries(); e.hasMoreElements(); ) {
                ZipEntry m = e.nextElement();
                if (m.isDirectory() || !m.getName().toLowerCase(Locale.ROOT).endsWith(".apk")) continue;
                if (out.size() == MAX_PARTS) throw new IOException("too many parts in " + bundle.getName());
                String name = m.getName().substring(m.getName().lastIndexOf('/') + 1);
                File f = new File(dir, bundle.getName() + "-" + out.size() + "-" + name);
                try (InputStream in = z.getInputStream(m); OutputStream o = new FileOutputStream(f)) {
                    in.transferTo(o);
                }
                out.add(f);
            }
        }
        if (out.isEmpty()) throw new IOException("no APK in " + bundle.getName());
        return out;
    }

    /** The parts for this device: without the ABI parts (no code, only lib/ABI/) of ABIs other than the one Android
     *  would choose (the first of Build.SUPPORTED_ABIS the app has). Everything else goes to Android unchanged. */
    static List<File> select(List<File> apks) throws IOException {
        List<Set<String>> abis = new ArrayList<>();
        List<Boolean> code = new ArrayList<>();
        for (File f : apks) {
            try (ZipFile z = new ZipFile(f)) {
                abis.add(Apps.libAbis(z));
                code.add(z.getEntry("classes.dex") != null);
            }
        }
        String chosen = null;
        for (String abi : Build.SUPPORTED_ABIS) {
            for (Set<String> s : abis) if (chosen == null && s.contains(abi)) chosen = abi;
        }
        if (chosen == null) return apks;        // no native code, or none this device runs: Android decides
        List<File> keep = new ArrayList<>();
        for (int i = 0; i < apks.size(); i++) {
            if (code.get(i) || abis.get(i).isEmpty() || abis.get(i).contains(chosen)) keep.add(apks.get(i));
        }
        return keep;
    }

    /** The base APK as a package (a split has no application), its paths set for label and icon; null if there is none. */
    static PackageInfo base(PackageManager pm, List<File> apks) {
        for (File f : apks) {
            PackageInfo p = pm.getPackageArchiveInfo(f.getPath(), 0);
            if (p != null && p.applicationInfo != null) {
                p.applicationInfo.sourceDir = p.applicationInfo.publicSourceDir = f.getPath();
                return p;
            }
        }
        return null;
    }

    /** Built for an old Android version: below PackageManagerService.MIN_INSTALLABLE_TARGET_SDK, Android installs it only
     *  when the installer asks for it (INSTALL_BYPASS_LOW_TARGET_SDK_BLOCK), here after the user said so. */
    static boolean old(PackageInfo p) {
        return p.applicationInfo.targetSdkVersion < Build.VERSION_CODES.N;
    }

    /** Native code only for 32-bit processors, none for this device: Android does not install it. */
    static boolean only32Bit(List<File> apks) throws IOException {
        Set<String> abis = new TreeSet<>();
        for (File f : apks) {
            try (ZipFile z = new ZipFile(f)) {
                abis.addAll(Apps.libAbis(z));
            }
        }
        if (abis.isEmpty()) return false;
        for (String abi : Build.SUPPORTED_ABIS) if (abis.contains(abi)) return false;
        return Set.of("armeabi", "armeabi-v7a", "x86", "mips").containsAll(abis);
    }

    /** PackageManager.INSTALL_BYPASS_LOW_TARGET_SDK_BLOCK (hidden flag of SessionParams.installFlags). */
    private static final int INSTALL_BYPASS_LOW_TARGET_SDK_BLOCK = 0x01000000;

    /** Writes the parts into a new session and commits it; the result arrives as ACTION_STATUS broadcast. old: built for
     *  an old Android version, installed anyway as the user said (pm install --bypass-low-target-sdk-block). */
    static void commit(Context c, List<File> apks, String name, boolean setup, boolean old) throws IOException {
        PackageInstaller pi = c.getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams params =
                new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        if (old) {
            try {
                java.lang.reflect.Field f = PackageInstaller.SessionParams.class.getField("installFlags");
                f.setInt(params, f.getInt(params) | INSTALL_BYPASS_LOW_TARGET_SDK_BLOCK);
            } catch (ReflectiveOperationException e) {
                throw new IOException(e);
            }
        }
        int id = pi.createSession(params);
        try (PackageInstaller.Session s = pi.openSession(id)) {
            for (int i = 0; i < apks.size(); i++) {
                File f = apks.get(i);
                try (InputStream in = new FileInputStream(f); OutputStream o = s.openWrite("part" + i, 0, f.length())) {
                    in.transferTo(o);
                    s.fsync(o);
                }
            }
            Intent status = new Intent(ACTION_STATUS).setPackage(c.getPackageName()).putExtra(EXTRA_NAME, name)
                    .putExtra(EXTRA_SETUP, setup);
            PendingIntent p = PendingIntent.getBroadcast(c, id, status,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_MUTABLE);
            s.commit(p.getIntentSender());
        } catch (IOException | RuntimeException e) {
            pi.abandonSession(id);
            throw e;
        }
    }

    static void deleteTree(File f) {
        File[] children = f.listFiles();
        if (children != null) for (File ch : children) deleteTree(ch);
        f.delete();
    }
}
