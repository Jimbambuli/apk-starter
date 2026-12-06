package ahl;

import android.os.IBinder;
import android.os.IServiceManager;

/**
 * In-process stand-ins for services that are not the broker's: the window/display layer is step 3's
 * topic. "display" answers getDisplayInfo (the broker: the desktop's output once known, else 840x1520, 320 dpi; 60 Hz);
 * everything else goes to the target.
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
                    if (m.getName().equals("openSession") && name.equals("window")) return SystemWindows.session;   // the system code's windows (null: none)
                    if (m.getName().equals("getDisplayInfo")) return displayInfo();
                    if (m.getName().equals("getDisplayIds")) return new int[] {0};
                    if (m.getName().equals("getWifiDisplayStatus")) return new android.hardware.display.WifiDisplayStatus();   // no Wi-Fi display (as A3)
                    Class<?> r = m.getReturnType();
                    return r == boolean.class ? (Object) false : r == int.class ? (Object) 0 : r == long.class ? (Object) 0L
                            : r == float.class ? (Object) 0f : null;
                });
            } catch (ClassNotFoundException e) { return null; }
            return itf;
        }
    }

    static android.view.DisplayInfo displayInfo() {
        int w = 840, h = 1520, dpi = 320;
        int[] o = WlFocus.display;   // in the broker once the desktop's output is known: its size and density, as apps get them (Am.config)
        if (o != null) { w = o[0]; h = o[1]; dpi = Am.config().densityDpi; }
        android.view.DisplayInfo d = new android.view.DisplayInfo();
        d.displayId = 0; d.type = android.view.Display.TYPE_INTERNAL; d.name = "ahl"; d.uniqueId = "ahl";
        d.state = android.view.Display.STATE_ON;
        d.logicalWidth = d.appWidth = d.largestNominalAppWidth = d.smallestNominalAppWidth = w;
        d.logicalHeight = d.appHeight = d.largestNominalAppHeight = d.smallestNominalAppHeight = h;
        d.logicalDensityDpi = dpi; d.physicalXDpi = d.physicalYDpi = dpi;
        d.supportedModes = new android.view.Display.Mode[] {new android.view.Display.Mode(1, w, h, 60f)};
        d.modeId = d.defaultModeId = d.userPreferredModeId = 1; d.renderFrameRate = 60f;
        return d;
    }

    static final StandIn DISPLAY = new StandIn("display");
    /** "window": headless stand-in (defaults: no navigation bar); in the broker the session of its system windows (SystemWindows). */
    static final StandIn WINDOW = new StandIn("window");
    /** "input_method" for the system windows' ViewRootImpls (SystemWindows): no Android input method, as there is none */
    static final StandIn INPUT_METHOD = new StandIn("input_method");

    /**
     * App process with the window layer (ahl.AppUi in ahl.dex, set by D): its local services (window, display,
     * input, IME, clipboard). Null: headless (display/window stand-ins above).
     */
    static java.lang.reflect.Method uiLocal;

    static IBinder ui(java.lang.reflect.Method m, String name) throws Throwable {
        try { return (IBinder) m.invoke(null, name); }
        catch (java.lang.reflect.InvocationTargetException e) { throw e.getCause(); }
    }

    static Object found(String method, IBinder b) {
        if (method.equals("getService") || method.equals("checkService")) return b;
        android.os.ServiceWithMetadata w = new android.os.ServiceWithMetadata();
        w.service = b;
        return android.os.Service.serviceWithMetadata(w);
    }

    /** The binder a lookup found: getService/checkService answer it, getService2/checkService2 a Service union (empty if none). */
    static IBinder binder(Object r) {
        if (r == null || r instanceof IBinder) return (IBinder) r;
        try { return ((android.os.Service) r).getServiceWithMetadata().service; }
        catch (IllegalStateException e) { return null; }   // another union member: no binder
    }

    /** IServiceManager that answers the process-local services and forwards everything else to target. */
    static Object wrap(Object target) {
        Class<?> c = IServiceManager.class;
        return java.lang.reflect.Proxy.newProxyInstance(c.getClassLoader(), new Class<?>[] {c}, (o, m, args) -> {
            String n = m.getName();
            boolean lookup = args != null && args.length == 1 && args[0] instanceof String
                    && (n.equals("getService") || n.equals("checkService") || n.equals("getService2") || n.equals("checkService2"));
            if (lookup && uiLocal != null) {
                IBinder l = ui(uiLocal, (String) args[0]);
                if (l != null) return found(n, l);
            } else if (lookup) {
                StandIn local = "display".equals(args[0]) ? DISPLAY : "window".equals(args[0]) ? WINDOW
                        : "input_method".equals(args[0]) && SystemWindows.session != null ? INPUT_METHOD : null;
                if (local != null) return found(n, local);
            }
            // everything else from the broker; a service it does not have stays absent (null), as on a device without it
            Object r;
            try { r = m.invoke(target, args); }
            catch (java.lang.reflect.InvocationTargetException e) { throw e.getCause(); }
            // telephony: the system properties of the phone process come with the first look at it (ahl.Telephony.Props)
            if (lookup && java.util.Arrays.asList("phone", "isub").contains(args[0]) && binder(r) != null && !(target instanceof Broker.Sm)) Telephony.Props.register(android.os.ServiceManager.getService("telephony.registry"));
            // camera: this process's provider (the HAL's place, ahl.Camera) registers with the broker's CameraService
            if (lookup && "media.camera".equals(args[0]) && binder(r) != null) Camera.registerProvider(binder(r));
            return r;
        });
    }
}
