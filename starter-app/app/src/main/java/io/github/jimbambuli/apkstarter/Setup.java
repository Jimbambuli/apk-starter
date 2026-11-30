package io.github.jimbambuli.apkstarter;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** «Get apps (Aurora Store)» and «Set up microG»: downloaded from their official sources and checked as the GTK
 *  starter does (aurora.py, microg.py), then installed through PackageInstaller like any APK. */
final class Setup {
    static final String AURORA = "com.aurora.store";
    // F-Droid's signer of com.aurora.store (reproducible builds signed by Aurora OSS), checked 2.11.2026 with 4.8.4 (76)
    static final String AURORA_SIGNER = "5c83c7672b929955dc0a1db89a5e6ae4389e2eae7ec939956041694e5815f532";
    static final String AURORA_API = "https://f-droid.org/api/v1/packages/" + AURORA;
    static final String AURORA_APK = "https://f-droid.org/repo/%s_%d.apk";

    static final String GMS = "com.google.android.gms", GSF = "com.google.android.gsf", VENDING = "com.android.vending";
    /** Order of installation: GsfProxy and Companion before GmsCore, as in microg.py. */
    static final List<String> MICROG = List.of(GSF, VENDING, GMS);
    static final String MICROG_INDEX = "https://microg.org/fdroid/repo/index-v1.json";
    static final String MICROG_APK = "https://microg.org/fdroid/repo/";
    // GmsCore and Companion: signed by the NOGAPPS Project (checked 3.11. and 22.11.2026); GsfProxy 8 has only a v1
    // signature, its file checksum is pinned instead
    static final String MICROG_SIGNER = "9bd06727e62796c0130eb6dab39b73157451582cbd138e86c468acc395d14165";
    static final Map<String, String> PINNED_SHA256 =
            Map.of(GSF, "86891b174301f06a1c84187b545a0a2a57044c6b768f3e84e865908743349692");
    static final Map<String, Long> MAX_SIZE = Map.of(GMS, 200L << 20, GSF, 1L << 20, VENDING, 32L << 20, AURORA, 100L << 20);
    private static final Pattern APK_NAME = Pattern.compile("[A-Za-z0-9._-]+\\.apk");
    private static final int TIMEOUT_MS = 60_000;

    private Setup() {
    }

    /** Aurora Store's APK from F-Droid (the version F-Droid suggests) into dest, checked: signer, package, version. */
    static File aurora(Context c, File dir) throws IOException {
        long code;
        try {
            code = new JSONObject(new String(get(AURORA_API, 1 << 20), StandardCharsets.UTF_8)).getLong("suggestedVersionCode");
        } catch (JSONException e) {
            throw new IOException("F-Droid gave no version of Aurora Store");
        }
        File apk = new File(dir, AURORA + ".apk");
        download(String.format(java.util.Locale.ROOT, AURORA_APK, AURORA, code), apk, MAX_SIZE.get(AURORA));
        check(c, apk, AURORA, code, AURORA_SIGNER);
        return apk;
    }

    /** One microG package from the microG repository into dir, checked: SHA-256 (from the index, pinned for GsfProxy),
     *  signer (GmsCore, Companion), package and version. */
    static File microg(Context c, String pkg, byte[] index, File dir) throws IOException {
        String name, hash;
        long code;
        try {
            JSONArray versions = new JSONObject(new String(index, StandardCharsets.UTF_8)).getJSONObject("packages")
                    .getJSONArray(pkg);
            JSONObject best = null;
            for (int i = 0; i < versions.length(); i++) {
                JSONObject v = versions.getJSONObject(i);
                if (best == null || v.getLong("versionCode") > best.getLong("versionCode")) best = v;
            }
            if (best == null) throw new JSONException("empty");
            name = best.getString("apkName");
            hash = best.getString("hash");
            code = best.getLong("versionCode");
            if (!"sha256".equals(best.optString("hashType")) || !APK_NAME.matcher(name).matches()
                    || !hash.matches("[0-9a-f]{64}")) {
                throw new JSONException("unusable");
            }
        } catch (JSONException e) {
            throw new IOException("the microG repository lists no usable version of " + pkg);
        }
        File apk = new File(dir, pkg + ".apk");
        String digest = download(MICROG_APK + name, apk, MAX_SIZE.get(pkg));
        if (!digest.equals(hash) || !digest.equals(PINNED_SHA256.getOrDefault(pkg, hash))) {
            throw new IOException("the downloaded " + pkg + " does not match its checksum; it was not installed");
        }
        check(c, apk, pkg, code, PINNED_SHA256.containsKey(pkg) ? null : MICROG_SIGNER);
        return apk;
    }

    static byte[] microgIndex() throws IOException {
        IOException last = null;
        for (int attempt = 0; attempt < 3; attempt++) {     // a cut-off index is fetched again, as in microg.py
            try {
                byte[] index = get(MICROG_INDEX, 8 << 20);
                new JSONObject(new String(index, StandardCharsets.UTF_8));
                return index;
            } catch (IOException | JSONException e) {
                last = new IOException("the microG repository index was downloaded incompletely: " + e.getMessage());
            }
        }
        throw last;
    }

    /** Package, version and (if signer is given) the only signing certificate, as Android reads them from the APK. */
    private static void check(Context c, File apk, String pkg, long code, String signer) throws IOException {
        PackageInfo p = c.getPackageManager().getPackageArchiveInfo(apk.getPath(),
                PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES));
        if (p == null || !pkg.equals(p.packageName) || p.getLongVersionCode() != code) {
            throw new IOException("the downloaded file is not " + pkg + " " + code);
        }
        if (signer == null) return;
        Signature[] signers = p.signingInfo == null || p.signingInfo.hasMultipleSigners() ? null
                : p.signingInfo.getApkContentsSigners();
        String found = signers != null && signers.length == 1 ? sha256(signers[0].toByteArray()) : "none";
        if (!found.equals(signer)) {
            throw new IOException("the downloaded " + pkg + " is not signed by its publisher (certificate " + found
                    + "); it was not installed");
        }
    }

    private static HttpURLConnection open(String url) throws IOException {
        HttpURLConnection h = (HttpURLConnection) new URL(url).openConnection();
        h.setConnectTimeout(TIMEOUT_MS);
        h.setReadTimeout(TIMEOUT_MS);
        h.setRequestProperty("User-Agent", "apk-starter");
        if (h.getResponseCode() != 200) throw new IOException(url + ": HTTP " + h.getResponseCode());
        return h;
    }

    private static byte[] get(String url, long limit) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        copy(open(url), out, limit, null);
        return out.toByteArray();
    }

    /** Downloads url into dest and returns its SHA-256 (hex). */
    private static String download(String url, File dest, long limit) throws IOException {
        MessageDigest md = sha256();
        try (OutputStream out = new FileOutputStream(dest)) {
            copy(open(url), out, limit, md);
        }
        return HexFormat.of().formatHex(md.digest());
    }

    private static void copy(HttpURLConnection h, OutputStream out, long limit, MessageDigest md) throws IOException {
        long total = 0, expected = h.getContentLengthLong();
        try (InputStream in = h.getInputStream()) {
            byte[] buf = new byte[1 << 16];
            for (int n; (n = in.read(buf)) > 0; ) {
                total += n;
                if (total > limit) throw new IOException("the download is larger than expected: " + h.getURL());
                if (md != null) md.update(buf, 0, n);
                out.write(buf, 0, n);
            }
        } finally {
            h.disconnect();
        }
        if (expected >= 0 && total < expected) {
            throw new IOException("the download ended early (" + total + " of " + expected + " bytes)");
        }
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String sha256(byte[] b) {
        return HexFormat.of().formatHex(sha256().digest(b));
    }
}
