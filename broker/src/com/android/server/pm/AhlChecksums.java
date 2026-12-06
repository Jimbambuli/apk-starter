package com.android.server.pm;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.IOnChecksumsReadyListener;
import android.content.pm.InstallSourceInfo;
import android.util.Pair;
import com.android.internal.os.BackgroundThread;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * PMS.requestChecksumsInternal from the package's ApplicationInfo on: the files (base, splits), the installer of record
 * and the trusted installers' certificates, then ApkChecksums (services.jar, unchanged) on the background thread. No
 * incremental file system and no checksums stored by an installer (PackageInstaller.Session.setChecksums), so only the
 * checksums computed from the files and the APK Signature Scheme's own digests come back.
 */
public final class AhlChecksums {
    private AhlChecksums() { }

    public static void request(Context c, ApplicationInfo ai, InstallSourceInfo source, boolean includeSplits, int optional, int required,
            List trustedInstallers, IOnChecksumsReadyListener listener) {
        Objects.requireNonNull(listener);
        String installer = null;
        if (source != null)
            installer = PackageManagerServiceUtils.isInstalledByAdb(source.getInitiatingPackageName())
                    ? source.getInstallingPackageName() : source.getInitiatingPackageName();
        List<Pair<String, File>> files = new ArrayList<>();
        files.add(Pair.create(null, new File(ai.sourceDir)));
        if (includeSplits && ai.splitNames != null)
            for (int i = 0; i < ai.splitNames.length; i++) files.add(Pair.create(ai.splitNames[i], new File(ai.splitSourceDirs[i])));
        Certificate[] trusted = trustedInstallers != null ? decode(trustedInstallers) : null;
        String from = installer;
        BackgroundThread.getExecutor().execute(() -> ApkChecksums.getChecksums(files, optional, required, from, trusted, listener,
                new ApkChecksums.Injector(() -> c, BackgroundThread::getHandler, () -> null, () -> null)));
    }

    /** PMS.decodeCertificates: X.509 in their encoded form */
    private static Certificate[] decode(List certs) {
        try {
            CertificateFactory cf = CertificateFactory.getInstance("X.509");
            Certificate[] r = new Certificate[certs.size()];
            for (int i = 0; i < r.length; i++) r[i] = cf.generateCertificate(new ByteArrayInputStream((byte[]) certs.get(i)));
            return r;
        } catch (CertificateException e) {
            throw new IllegalArgumentException(e);
        }
    }
}
