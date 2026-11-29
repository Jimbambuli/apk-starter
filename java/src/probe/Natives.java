package probe;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;

/**
 * Natives of framework classes that the host libandroid_runtime does not register, because their native side is a
 * system service that does not exist here (SurfaceFlinger: SurfaceControl, BLASTBufferQueue; InputFlinger:
 * InputChannel, InputEventReceiver; ...). Every native method gets a default answer by its return type (0, false,
 * null, void); handles (create/copy/read/init) get fresh non-zero values and *Finalizer a no-op free function, as
 * NativeAllocationRegistry requires. What the window layer must really answer is registered on top (wlwin.c
 * nRegisterSpecial: BLASTBufferQueue surface/update/sync).
 */
final class Natives {
    static final String[] CLASSES = {
        "android.view.SurfaceControl", "android.graphics.BLASTBufferQueue", "android.view.InputChannel",
        "android.view.InputEventReceiver", "com.android.internal.os.ClassLoaderFactory", "android.view.SurfaceSession",
        "android.window.ScreenCapture", "android.view.InputMonitor", "android.view.SurfaceControlRegistry",
        "android.os.GraphicsEnvironment", "android.view.InputQueue", "android.app.ActivityThread",
        "android.view.CompositionSamplingListener", "android.view.SurfaceControlHdrLayerInfoListener",
        "android.view.TunnelModeEnabledListener", "android.window.TaskFpsCallback",
        "android.hardware.OverlayProperties",   // SurfaceFlinger's overlay support: none (default object)
    };
    static final int ZERO = 0, ZEROF = 1, ZEROD = 2, HANDLE = 3, FINALIZER = 4;

    static String desc(Class<?> c) {
        if (c == void.class) return "V"; if (c == boolean.class) return "Z"; if (c == byte.class) return "B";
        if (c == char.class) return "C"; if (c == short.class) return "S"; if (c == int.class) return "I";
        if (c == long.class) return "J"; if (c == float.class) return "F"; if (c == double.class) return "D";
        if (c.isArray()) return "[" + desc(c.getComponentType());
        return "L" + c.getName().replace('.', '/') + ";";
    }

    static void install() {
        int total = 0;
        StringBuilder sum = new StringBuilder();
        for (String cn : CLASSES) {
            Class<?> c;
            try { c = Class.forName(cn, false, Natives.class.getClassLoader()); } catch (ClassNotFoundException e) { continue; }
            ArrayList<String> names = new ArrayList<>(), sigs = new ArrayList<>();
            ArrayList<Integer> kinds = new ArrayList<>();
            for (Method m : c.getDeclaredMethods()) {
                if (!Modifier.isNative(m.getModifiers())) continue;
                StringBuilder s = new StringBuilder("(");
                for (Class<?> p : m.getParameterTypes()) s.append(desc(p));
                Class<?> r = m.getReturnType();
                s.append(')').append(desc(r));
                String n = m.getName();
                int k = r == float.class ? ZEROF : r == double.class ? ZEROD : ZERO;
                if (r == long.class && (n.endsWith("Finalizer") || n.equals("nGetDestructor"))) k = FINALIZER;
                else if (r == long.class && (n.matches("native(Create|Copy|ReadFrom|Mirror|Dup|Init|Obtain|Open).*")
                        || n.matches("n(CreateDefault|Read[A-Za-z]*FromParcel)"))) k = HANDLE;
                names.add(n); sigs.add(s.toString()); kinds.add(k);
            }
            int[] ka = new int[kinds.size()];
            for (int i = 0; i < ka.length; i++) ka[i] = kinds.get(i);
            int ok = Win.nRegisterDefaults(c, names.toArray(new String[0]), sigs.toArray(new String[0]), ka);
            total += ok;
            sum.append(' ').append(cn.substring(cn.lastIndexOf('.') + 1)).append('=').append(ok);
        }
        int sp = Win.nRegisterSpecial();
        A3.log("NATIVES defaults " + total + ":" + sum + "; BLASTBufferQueue special " + (sp == 0 ? "ok" : "FAILED"));
    }
}
