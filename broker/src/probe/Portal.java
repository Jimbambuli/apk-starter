package probe;

import android.os.SystemClock;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

/** Requests of xdg-desktop-portal: a call whose answer is the Response signal of its request object. */
final class Portal {
    static final String NAME = "org.freedesktop.portal.Desktop", PATH = "/org/freedesktop/portal/desktop";
    interface Response { void on(long response, Map<String, Object> results) throws Exception; }   // 0 done, 1 the user said no, 2 ended

    static void request(Dbus bus, String itf, String method, String sig, Object[] args, Response r) throws Dbus.Error {
        request(bus, itf, method, sig, args, new HashMap<>(), r);
    }
    /** args without the options (a{sv}, last in sig). The handler runs on the "dbus" thread. */
    @SuppressWarnings("unchecked")
    static void request(Dbus bus, String itf, String method, String sig, Object[] args, Map<String, Object> options, Response r) throws Dbus.Error {
        options.put("handle_token", "wegc" + SystemClock.elapsedRealtimeNanos());
        // any request's Response is subscribed first: the answer may come before the call returns the object's path
        String[] mine = {null};
        int[] sub = {0};
        synchronized (mine) {
            sub[0] = bus.subscribe(NAME, null, "org.freedesktop.portal.Request", "Response", (path, i, m, a) -> {
                synchronized (mine) { if (!path.equals(mine[0])) return; }
                bus.unsubscribe(sub[0]);
                r.on(((Number) a[0]).longValue(), (Map<String, Object>) a[1]);
            });
            Object[] full = Arrays.copyOf(args, args.length + 1);
            full[args.length] = options;
            try { mine[0] = (String) bus.call(NAME, PATH, itf, method, sig, full)[0]; }
            catch (Dbus.Error e) { bus.unsubscribe(sub[0]); throw e; }
        }
    }
}
