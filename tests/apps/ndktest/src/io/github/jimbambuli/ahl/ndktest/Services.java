package io.github.jimbambuli.ahl.ndktest;

import android.app.Activity;
import android.os.IBinder;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/** The managers of Context.getSystemService: which are not there, which binder services their creation did not find. */
final class Services {
    static void run(Activity a) throws Throwable {
        Class<?> sm = Class.forName("android.os.ServiceManager");
        Field f = sm.getDeclaredField("sServiceManager"), cache = sm.getDeclaredField("sCache");
        f.setAccessible(true); cache.setAccessible(true);
        Object real = f.get(null);
        Set<String> none = new TreeSet<>();
        Object spy = Proxy.newProxyInstance(Services.class.getClassLoader(), new Class<?>[] {Class.forName("android.os.IServiceManager")}, (p, m, args) -> {
            Object r;
            try { r = m.invoke(real, args); } catch (InvocationTargetException e) { throw e.getCause(); }
            if (args != null && args.length == 1 && args[0] instanceof String && m.getName().matches("(get|check)Service.*") && !found(r)) none.add((String) args[0]);
            return r;
        });
        ((Map<?, ?>) cache.get(null)).clear();
        f.set(null, spy);
        Field names = Class.forName("android.app.SystemServiceRegistry").getDeclaredField("SYSTEM_SERVICE_NAMES");
        names.setAccessible(true);
        Set<String> all = new TreeSet<>(((Map<?, String>) names.get(null)).values());
        for (String n : all) {
            Object o = null;
            try { o = a.getSystemService(n); } catch (Throwable t) { Main.log("thrown by " + n + ": " + t); }
            if (o == null) Main.log("no-manager " + n);
        }
        f.set(null, real);
        for (String n : none) Main.log("no-service " + n);
        Main.log("managers " + all.size());
    }
    private static boolean found(Object r) throws Exception {
        if (r == null) return false;
        if (r instanceof IBinder) return true;
        Object s = r;   // android.os.Service: accessor, or serviceWithMetadata.service
        try { s = r.getClass().getMethod("getServiceWithMetadata").invoke(r); } catch (InvocationTargetException | NoSuchMethodException e) { return true; }
        if (s == null) return false;
        Field b = s.getClass().getDeclaredField("service"); b.setAccessible(true);
        return b.get(s) != null;
    }
}
