package probe;

import android.content.pm.PackageManager;
import android.content.pm.PackageParser;
import android.content.pm.SharedLibraryInfo;
import android.content.pm.VersionedPackage;
import com.android.internal.pm.parsing.pkg.PackageImpl;
import com.android.internal.pm.parsing.pkg.ParsedPackage;
import com.android.internal.pm.pkg.parsing.ParsingPackage;
import com.android.server.SystemConfig;
import com.android.server.pm.parsing.library.PackageBackwardCompatibility;
import java.util.*;

/**
 * The shared libraries of the system image (&lt;uses-library&gt;), as PackageManagerService and its SharedLibrariesImpl keep
 * them: SystemConfig's &lt;library&gt; entries (/system/etc/permissions). Which of them a package uses: its manifest, changed
 * by the unchanged PackageBackwardCompatibility (apps for old versions: org.apache.http.legacy, android.test.base).
 * Packages that are libraries themselves (static, SDK) are not supported, so nothing that requires one can be installed.
 */
final class SharedLibs {
    private static Map<String, SharedLibraryInfo> all;

    /** As PackageManagerService's constructor: the built-in libraries, then their dependencies. */
    static synchronized Map<String, SharedLibraryInfo> all() {
        if (all != null) return all;
        long t = System.nanoTime();
        Map<String, SharedLibraryInfo> m = new TreeMap<>();
        Map<String, SystemConfig.SharedLibraryEntry> entries = SystemConfig.getInstance().getSharedLibraries();
        for (SystemConfig.SharedLibraryEntry e : entries.values())
            m.put(e.name, new SharedLibraryInfo(e.filename, null, null, e.name, SharedLibraryInfo.VERSION_UNDEFINED, SharedLibraryInfo.TYPE_BUILTIN,
                    new VersionedPackage("android", 0L), null, null, e.isNative));
        for (SystemConfig.SharedLibraryEntry e : entries.values())
            for (String d : e.dependencies) { SharedLibraryInfo i = m.get(d); if (i != null) m.get(e.name).addDependency(i); }
        D.log("broker: shared libraries " + m.keySet() + " (" + D.ms(t) + " ms)");
        return all = m;
    }

    /** SharedLibrariesImpl.collectSharedLibraryInfos, for what there is: {@code p}'s libraries (usesLibraryInfos, usesLibraryFiles). */
    static void apply(PackageParser.Package p, boolean system) throws Installs.PackageManagerException {
        p.usesLibraryInfos = null; p.usesLibraryFiles = null;
        if (p.usesStaticLibraries != null && !p.usesStaticLibraries.isEmpty()) missing(p, "static", p.usesStaticLibraries.get(0));
        List<String> req = p.usesLibraries != null ? p.usesLibraries : List.of(), opt = p.usesOptionalLibraries != null ? p.usesOptionalLibraries : List.of();
        int target = p.applicationInfo.targetSdkVersion;
        if (req.isEmpty() && opt.isEmpty() && target > android.os.Build.VERSION_CODES.Q) return;   // nothing that would be changed
        ParsingPackage g = PackageImpl.forTesting(p.packageName).setTargetSdkVersion(target);
        for (String l : req) g.addUsesLibrary(l);
        for (String l : opt) g.addUsesOptionalLibrary(l);
        ParsedPackage u = (ParsedPackage) g.hideAsParsed();
        long id = android.os.Binder.clearCallingIdentity();   // it asks platform_compat
        try { PackageBackwardCompatibility.modifySharedLibraries(u, system, false); }
        finally { android.os.Binder.restoreCallingIdentity(id); }
        ArrayList<SharedLibraryInfo> infos = new ArrayList<>();
        Set<String> files = new LinkedHashSet<>();
        for (String l : u.getUsesLibraries()) {
            SharedLibraryInfo i = all().get(l);
            if (i == null) missing(p, "shared", l);
            infos.add(i); files.add(i.getPath());
        }
        for (String l : u.getUsesOptionalLibraries()) {
            SharedLibraryInfo i = all().get(l);
            if (i != null) { infos.add(i); files.add(i.getPath()); }
        }
        if (infos.isEmpty()) return;
        p.usesLibraryInfos = infos; p.usesLibraryFiles = files.toArray(new String[0]);
    }
    private static void missing(PackageParser.Package p, String type, String lib) throws Installs.PackageManagerException {
        throw new Installs.PackageManagerException(PackageManager.INSTALL_FAILED_MISSING_SHARED_LIBRARY,
                "Package " + p.packageName + " requires unavailable " + type + " library " + lib + "; failing!");
    }

    /** ComputerEngine.getSharedLibraries: with the packages that use them. */
    static List<SharedLibraryInfo> withDependents(Collection<Pm.Pkg> packages) {
        List<SharedLibraryInfo> l = new ArrayList<>();
        for (SharedLibraryInfo i : all().values()) {
            List<VersionedPackage> by = new ArrayList<>();
            for (Pm.Pkg k : packages)
                if (k.p.usesLibraryInfos != null && k.p.usesLibraryInfos.contains(i)) by.add(new VersionedPackage(k.name, k.p.getLongVersionCode()));
            l.add(new SharedLibraryInfo(i.getPath(), null, i.getAllCodePaths(), i.getName(), i.getLongVersion(), i.getType(), i.getDeclaringPackage(),
                    i.getDependencies() == null ? null : new ArrayList<>(i.getDependencies()), i.isNative(), android.util.Pair.create(by, null)));
        }
        return l;
    }

    /** The class loader context of the package's code (PrimaryDexUtils.encodeSharedLibraries): "{PCL[...]{...}#...}", and in
     *  {@code files} the jars in the order dex2oat opens them (ClassLoaderContext::OpenDexFiles: a stack, the last library first). */
    static String context(Pm.Pkg k, List<String> files) {
        if (k.p.usesLibraryInfos == null) return "";
        ArrayDeque<SharedLibraryInfo> stack = new ArrayDeque<>();
        for (SharedLibraryInfo i : k.p.usesLibraryInfos) stack.push(i);
        while (!stack.isEmpty()) {
            SharedLibraryInfo i = stack.pop();
            if (i.isNative()) continue;
            files.addAll(i.getAllCodePaths());
            if (i.getDependencies() != null) for (SharedLibraryInfo d : i.getDependencies()) stack.push(d);
        }
        return encode(k.p.usesLibraryInfos);
    }
    private static String encode(List<SharedLibraryInfo> l) {
        if (l == null || l.isEmpty()) return "";
        StringJoiner s = new StringJoiner("#", "{", "}");
        for (SharedLibraryInfo i : l) if (!i.isNative()) s.add("PCL[" + String.join(":", i.getAllCodePaths()) + "]" + encode(i.getDependencies()));
        return s.toString();
    }
}
