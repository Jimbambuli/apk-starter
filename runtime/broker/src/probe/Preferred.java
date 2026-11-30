package probe;

import android.content.ComponentName;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ResolveInfo;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.*;

/**
 * Preferred activities (PackageManagerService's PreferredIntentResolver): what the user chose with "always" in the open-with
 * chooser, valid as long as the set of candidates it was chosen from is the same, and the last choice. "Always" persists in
 * /data/system/preferred-activities.txt (filter as IntentFilter's XML, base64).
 */
final class Preferred {
    static final class P { IntentFilter filter; int match; Set<String> set; ComponentName activity; boolean always; }
    static final String FILE = "/data/system/preferred-activities.txt";
    final List<P> list = new ArrayList<>();

    static Set<String> names(ComponentName[] set) {
        Set<String> s = new TreeSet<>();
        if (set != null) for (ComponentName c : set) s.add(c.flattenToString());
        return s;
    }
    static boolean matches(P p, Intent i, String type) {
        return p.filter.match(i.getAction(), type, i.getScheme(), i.getData(), i.getCategories(), "wegc") >= 0;
    }
    synchronized void add(IntentFilter f, int match, ComponentName[] set, ComponentName a, boolean always) {
        P p = new P();
        p.filter = f; p.match = match & (IntentFilter.MATCH_CATEGORY_MASK | IntentFilter.MATCH_ADJUSTMENT_MASK); p.set = names(set); p.activity = a; p.always = always;
        list.removeIf(x -> x.always == always && xml(x.filter).equals(xml(f)));   // replaceExisting
        list.add(p);
        D.log("broker: " + (always ? "preferred" : "last chosen") + " activity " + a.flattenToShortString() + " for " + f);
        if (always) save();
    }
    synchronized void clear(String pkg) { if (list.removeIf(p -> p.activity.getPackageName().equals(pkg))) save(); }

    /** PreferredActivityHelper.findPreferredActivityBody: match category and candidate set as when chosen. */
    synchronized ResolveInfo find(Intent i, String type, List<ResolveInfo> l) {
        int match = 0;
        Set<String> have = new TreeSet<>();
        for (ResolveInfo r : l) { match = Math.max(match, r.match); have.add(new ComponentName(r.activityInfo.packageName, r.activityInfo.name).flattenToString()); }
        match &= IntentFilter.MATCH_CATEGORY_MASK | IntentFilter.MATCH_ADJUSTMENT_MASK;
        for (P p : list) {
            if (!p.always || p.match != match || !matches(p, i, type) || !p.set.containsAll(have)) continue;   // a new candidate: ask again
            for (ResolveInfo r : l) if (r.activityInfo.name.equals(p.activity.getClassName()) && r.activityInfo.packageName.equals(p.activity.getPackageName())) return r;
        }
        return null;
    }
    synchronized ResolveInfo last(Intent i, String type, List<ResolveInfo> l) {
        for (P p : list) if (!p.always && matches(p, i, type))
            for (ResolveInfo r : l) if (r.activityInfo.name.equals(p.activity.getClassName()) && r.activityInfo.packageName.equals(p.activity.getPackageName())) return r;
        return null;
    }

    static String xml(IntentFilter f) {
        try {
            java.io.StringWriter w = new java.io.StringWriter();
            org.xmlpull.v1.XmlSerializer s = android.util.Xml.newSerializer();
            s.setOutput(w);
            s.startTag(null, "f"); f.writeToXml(s); s.endTag(null, "f"); s.endDocument();
            return w.toString();
        } catch (java.io.IOException e) { throw new IllegalStateException(e); }
    }
    void save() {
        StringBuilder b = new StringBuilder("# MATCH ACTIVITY SET FILTER (broker: preferred activities)\n");
        for (P p : list) if (p.always) b.append(p.match).append(' ').append(p.activity.flattenToString()).append(' ').append(String.join(",", p.set)).append(' ')
                .append(Base64.getEncoder().encodeToString(xml(p.filter).getBytes(StandardCharsets.UTF_8))).append('\n');
        try {
            Path f = Paths.get(FILE), t = Paths.get(FILE + ".tmp");
            Files.createDirectories(f.getParent());
            Files.write(t, b.toString().getBytes(StandardCharsets.UTF_8));
            Files.move(t, f, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (java.io.IOException e) { D.log("broker: " + FILE + " not written: " + e); }
    }
    synchronized void load() {
        if (!Files.exists(Paths.get(FILE))) return;
        try {
            for (String l : Files.readAllLines(Paths.get(FILE))) {
                String[] x = l.split(" ");
                if (l.startsWith("#") || x.length != 4) continue;
                P p = new P();
                p.match = Integer.parseInt(x[0]); p.activity = ComponentName.unflattenFromString(x[1]); p.set = new TreeSet<>(List.of(x[2].split(","))); p.always = true;
                org.xmlpull.v1.XmlPullParser q = android.util.Xml.newPullParser();
                q.setInput(new java.io.StringReader(new String(Base64.getDecoder().decode(x[3]), StandardCharsets.UTF_8)));
                q.next();
                p.filter = new IntentFilter();
                p.filter.readFromXml(q);
                list.add(p);
            }
        } catch (java.io.IOException | RuntimeException | org.xmlpull.v1.XmlPullParserException e) { D.log("broker: " + FILE + " not read: " + e); }
    }
}
