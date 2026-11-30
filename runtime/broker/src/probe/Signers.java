package probe;

import android.content.pm.PackageParser;
import android.content.pm.Signature;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.system.StructStat;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.security.cert.CertificateException;
import java.util.*;

/**
 * The certificates of installed packages, as PackageManagerService has them (packages.xml): an APK is verified in full when it is
 * installed, and again when a file of it changed (size, modification time, inode); else its certificates come from
 * /data/system/signers/PACKAGE, which only the broker sees. A record that is damaged, of another format or not there is none. The
 * system image's own APKs (priv: those apk-starter puts into the registry from the installed tree) are read as PMS scans the system
 * partition: their certificates, without their contents.
 */
final class Signers {
    private static final Path DIR = Paths.get("/data/system/signers");
    private static final String FORMAT = "signers 1";

    /** The package's certificates: verified before it is installed (fresh), and since then while its files stay what they were. */
    static void collect(Pm.Pkg k, boolean fresh) throws PackageParser.PackageParserException {
        if (k.priv && !fresh) { PackageParser.collectCertificates(k.p, true); return; }
        String stamp = stamp(k.p);
        Map<String, String> r = fresh ? null : read(k.name);
        if (r != null && stamp != null && stamp.equals(r.get("files"))) {
            PackageParser.SigningDetails d = details(r);
            if (d != null) { k.p.mSigningDetails = d; return; }
        }
        long t = SystemClock.elapsedRealtime();
        PackageParser.collectCertificates(k.p, false);   // unsigned, or not what was signed: PackageParserException
        String now = Installs.signers(k.p.mSigningDetails.signatures);
        if (r != null && !now.equals(r.get("signer")))
            throw new PackageParser.PackageParserException(android.content.pm.PackageManager.INSTALL_FAILED_UPDATE_INCOMPATIBLE,
                    "signed by " + now + ", was installed signed by " + r.get("signer"));
        D.log("broker: certificates of " + k.name + " verified (" + (SystemClock.elapsedRealtime() - t) + " ms)");
        if (stamp != null && stamp.equals(stamp(k.p))) write(k, stamp, now);
    }

    static void forget(String pkg) { DIR.resolve(pkg).toFile().delete(); }

    /** Not loaded (its files are not what was installed): as uninstalled with its data kept, which waits for the signer it had. */
    static String kept(String pkg) {
        Map<String, String> r = read(pkg);
        return r == null ? "0:-" : r.get("version") + ":" + r.get("signer");
    }

    private static String stamp(PackageParser.Package p) {
        List<String> l = new ArrayList<>(List.of(p.baseCodePath));
        if (p.splitCodePaths != null) l.addAll(List.of(p.splitCodePaths));
        StringBuilder s = new StringBuilder();
        for (String f : l) {
            try {
                StructStat st = Os.stat(f);
                s.append(new File(f).getName()).append(',').append(st.st_size).append(',').append(st.st_mtim.tv_sec).append('.').append(st.st_mtim.tv_nsec)
                        .append(',').append(st.st_ino).append('/');
            } catch (ErrnoException e) { return null; }
        }
        return s.toString();
    }

    private static void write(Pm.Pkg k, String stamp, String signer) {
        PackageParser.SigningDetails d = k.p.mSigningDetails;
        StringBuilder s = new StringBuilder(FORMAT).append("\npackage ").append(k.name).append("\nversion ").append(k.p.getLongVersionCode())
                .append("\nsigner ").append(signer).append("\nfiles ").append(stamp).append("\nscheme ").append(d.signatureSchemeVersion);
        for (Signature x : d.signatures) s.append("\ncert ").append(x.toCharsString());
        if (d.pastSigningCertificates != null) for (Signature x : d.pastSigningCertificates) s.append("\npast ").append(x.getFlags()).append(',').append(x.toCharsString());
        s.append('\n');
        String sum = sum(s.toString());
        s.append("sum ").append(sum).append('\n');
        try {
            Files.createDirectories(DIR);
            Path t = DIR.resolve(k.name + ".tmp");
            Files.write(t, s.toString().getBytes(StandardCharsets.UTF_8));
            Files.move(t, DIR.resolve(k.name), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) { D.log("broker: certificates of " + k.name + " not stored: " + e); }
    }

    private static Map<String, String> read(String pkg) {
        try {
            String s = new String(Files.readAllBytes(DIR.resolve(pkg)), StandardCharsets.UTF_8);
            int e = s.lastIndexOf("sum ");
            if (e < 0 || !s.substring(e).equals("sum " + sum(s.substring(0, e)) + "\n")) throw new IOException("damaged");
            Map<String, String> r = new HashMap<>();
            for (String l : s.substring(0, e).split("\n")) { String[] w = l.split(" ", 2); r.merge(w[0], w[1], (a, b) -> a + " " + b); }
            return FORMAT.equals("signers " + r.get("signers")) && pkg.equals(r.get("package")) ? r : null;
        } catch (java.nio.file.NoSuchFileException e) { return null; }
        catch (IOException | RuntimeException e) { D.log("broker: stored certificates of " + pkg + ": " + e); return null; }
    }
    private static PackageParser.SigningDetails details(Map<String, String> r) {
        try {
            List<Signature> c = new ArrayList<>(), past = new ArrayList<>();
            for (String x : r.get("cert").split(" ")) c.add(new Signature(x));
            if (r.get("past") != null) for (String x : r.get("past").split(" ")) {
                Signature y = new Signature(x.substring(x.indexOf(',') + 1));
                y.setFlags(Integer.parseInt(x.substring(0, x.indexOf(',')))); past.add(y);
            }
            return new PackageParser.SigningDetails(c.toArray(new Signature[0]), Integer.parseInt(r.get("scheme")),
                    past.isEmpty() ? null : past.toArray(new Signature[0]));
        } catch (CertificateException | RuntimeException e) { D.log("broker: stored certificates of " + r.get("package") + ": " + e); return null; }
    }
    private static String sum(String s) { return android.util.PackageUtils.computeSha256Digest(s.getBytes(StandardCharsets.UTF_8)); }
}
