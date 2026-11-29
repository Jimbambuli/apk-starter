package probe;

import android.os.IBinder;
import android.os.IServiceManager;

/**
 * In-process stand-ins (from probe a2) for services that are not the broker's: the window/display layer is step 3's
 * topic. "display" answers getDisplayInfo (840x1520, 320 dpi, 60 Hz); everything else goes to the target.
 */
final class Local {
    static final java.util.Set<String> SEEN = java.util.Collections.synchronizedSet(new java.util.HashSet<>());

    static final class StandIn extends android.os.Binder {
        final String name; android.os.IInterface itf;
        StandIn(String n) { name = n; }
        @Override public android.os.IInterface queryLocalInterface(String descriptor) {
            if (itf == null) try {
                Class<?> c = Class.forName(descriptor);
                itf = (android.os.IInterface) java.lang.reflect.Proxy.newProxyInstance(c.getClassLoader(), new Class<?>[] {c}, (o, m, args) -> {
                    if (m.getName().equals("asBinder")) return this;
                    if (SEEN.add(name + "." + m.getName())) D.log("local " + name + "." + m.getName());
                    if (m.getName().equals("getDisplayInfo")) return displayInfo();
                    if (m.getName().equals("getDisplayIds")) return new int[] {0};
                    Class<?> r = m.getReturnType();
                    return r == boolean.class ? (Object) false : r == int.class ? (Object) 0 : r == long.class ? (Object) 0L
                            : r == float.class ? (Object) 0f : null;
                });
            } catch (ClassNotFoundException e) { return null; }
            return itf;
        }
    }

    static android.view.DisplayInfo displayInfo() {
        int w = 840, h = 1520;
        android.view.DisplayInfo d = new android.view.DisplayInfo();
        d.displayId = 0; d.type = android.view.Display.TYPE_INTERNAL; d.name = "probe-d"; d.uniqueId = "probe-d";
        d.state = android.view.Display.STATE_ON;
        d.logicalWidth = d.appWidth = d.largestNominalAppWidth = d.smallestNominalAppWidth = w;
        d.logicalHeight = d.appHeight = d.largestNominalAppHeight = d.smallestNominalAppHeight = h;
        d.logicalDensityDpi = 320; d.physicalXDpi = d.physicalYDpi = 320f;
        d.supportedModes = new android.view.Display.Mode[] {new android.view.Display.Mode(1, w, h, 60f)};
        d.modeId = d.defaultModeId = d.userPreferredModeId = 1; d.renderFrameRate = 60f;
        return d;
    }

    static final StandIn DISPLAY = new StandIn("display");
    /** "window": headless stand-in (defaults: no navigation bar, no session) until the window layer (step 3) serves it. */
    static final StandIn WINDOW = new StandIn("window");

    /** IServiceManager that answers "display" locally and forwards everything else to target. */
    static Object wrap(Object target) {
        Class<?> c = IServiceManager.class;
        return java.lang.reflect.Proxy.newProxyInstance(c.getClassLoader(), new Class<?>[] {c}, (o, m, args) -> {
            String n = m.getName();
            StandIn local = args == null || args.length != 1 ? null : "display".equals(args[0]) ? DISPLAY : "window".equals(args[0]) ? WINDOW : null;
            if (local != null) {
                if (n.equals("getService") || n.equals("checkService")) return local;
                if (n.equals("getService2") || n.equals("checkService2")) {
                    android.os.ServiceWithMetadata w = new android.os.ServiceWithMetadata();
                    w.service = local;
                    return android.os.Service.serviceWithMetadata(w);
                }
            }
            try { return m.invoke(target, args); }
            catch (java.lang.reflect.InvocationTargetException e) { throw e.getCause(); }
        });
    }
}
