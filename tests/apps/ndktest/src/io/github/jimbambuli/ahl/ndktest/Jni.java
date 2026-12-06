package io.github.jimbambuli.ahl.ndktest;

import dalvik.annotation.optimization.CriticalNative;
import dalvik.annotation.optimization.FastNative;
import dalvik.system.DexFile;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Native methods of the boot class path that nothing is registered for. */
final class Jni {
    @FastNative static native void fast();
    @CriticalNative static native int critical(int i);

    static final Set<Long> stubs = new HashSet<>();        // ART's lookup stubs, of methods that cannot be found
    static final List<long[]> oat = new ArrayList<>();     // boot image: its own copies of them
    static boolean missing(Method m) {
        long e = Main.entry(m);
        if (stubs.contains(e)) return true;
        for (long[] r : oat) if (e >= r[0] && e < r[1]) return true;
        return false;
    }

    static List<Method> natives(Class<?> c) {
        List<Method> l = new ArrayList<>();
        try { for (Method m : c.getDeclaredMethods()) if (Modifier.isNative(m.getModifiers())) l.add(m); }
        catch (Throwable t) { Main.log("class " + c.getName() + ": " + t); }
        return l;
    }

    static void run(android.content.Context ctx) throws Throwable {
        for (String l : Files.readAllLines(Paths.get("/proc/self/maps")))
            if (l.contains(".oat") || l.contains("boot.art")) {
                String[] r = l.split(" ")[0].split("-");
                oat.add(new long[] {Long.parseUnsignedLong(r[0], 16), Long.parseUnsignedLong(r[1], 16)});
            }
        for (String n : new String[] {"fast", "critical"})
            for (Method m : Jni.class.getDeclaredMethods()) if (m.getName().equals(n)) stubs.add(Main.entry(m));
        stubs.add(Main.entry(Main.class.getDeclaredMethod("unregistered")));
        // what loads on first use (ahl.D: sound, player, codecs, camera), as an app's first call does
        Class<?> d = Class.forName("ahl.D", true, ClassLoader.getSystemClassLoader());
        Method load = d.getDeclaredMethod("load", String.class), rec = d.getDeclaredMethod("camera");
        load.setAccessible(true); rec.setAccessible(true);
        for (String l : new String[] {"ahl_audio", "ahl_player", "ahl_media", "ahl_stagefright"}) load.invoke(null, l);
        rec.invoke(null);
        Class.forName("android.os.ServiceManager").getMethod("getService", String.class).invoke(null, "media.camera");   // this process's camera provider
        new android.net.http.HttpEngine.Builder(ctx).build().shutdown();   // HttpEngine: Cronet's library (J.N)
        List<String> jars = new ArrayList<>();
        for (String j : System.getProperty("java.boot.class.path").split(":")) jars.add(j);
        Map<Class<?>, Integer> all = new HashMap<>();
        int total = 0;
        for (String j : jars) {
            DexFile f = new DexFile(j);
            for (String n : Collections.list(f.entries())) {
                Class<?> c;
                try { c = Class.forName(n, false, ClassLoader.getSystemClassLoader()); } catch (Throwable t) { continue; }
                int k = natives(c).size();
                if (k > 0) { all.put(c, k); total += k; }
            }
        }
        // classes whose own initializer loads or registers: initialized, as by an app's first use
        for (Class<?> c : all.keySet()) {
            boolean miss = false;
            for (Method m : natives(c)) miss |= missing(m);
            if (!miss) continue;
            for (Class<?> o = c; o != null; o = o.getEnclosingClass())
                try { Class.forName(o.getName(), true, ClassLoader.getSystemClassLoader()); } catch (Throwable t) { Main.log("init " + o.getName() + ": " + t); }
        }
        List<String> out = new ArrayList<>();
        Map<Long, Integer> same = new HashMap<>();
        for (Class<?> c : all.keySet()) {
            Set<String> seen = new HashSet<>();
            for (Method m : natives(c)) {
                if (missing(m)) { if (seen.add(m.getName())) out.add("missing " + c.getName() + " " + m.getName()); }
                else same.merge(Main.entry(m), 1, Integer::sum);
            }
        }
        Collections.sort(out);
        for (String s : out) Main.log(s);
        int shared = 0;
        for (int k : same.values()) if (k >= 20) shared += k;   // default answers (ahl.Natives): one function for many methods
        Main.log("native methods " + total + " in " + all.size() + " classes, missing " + out.size() + " (overloads once), default answers " + shared);
    }
}
