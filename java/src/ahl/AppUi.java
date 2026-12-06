package ahl;

import java.nio.file.Files;
import java.nio.file.Paths;

/**
 * Window layer inside an app process started by the broker (broker/box.sh zygote, ahl.D): the app is its own Wayland
 * client (its surfaces, its EGL/dmabufs), the desktop is the only window manager. IWindowManager/IWindowSession,
 * display, input and IME are answered here in-process (WindowLayer, as step 3); activities, packages and permissions
 * come from the broker. Called by ahl.D before the broker connection and ActivityThread.main.
 */
public final class AppUi {
    /** Services of this process's window layer (not the broker's). */
    static final java.util.Set<String> LOCAL = new java.util.HashSet<>(java.util.Arrays.asList(
            "window", "display", "input", "input_method", "clipboard"));
    static final java.util.Map<String, A3.StandIn> STANDINS = new java.util.concurrent.ConcurrentHashMap<>();

    public static void setup() throws Throwable {
        String out = System.getenv("AHL_OUT");
        A3.OUT = out != null ? out : "/tmp";
        System.loadLibrary("wlwin");             // window layer + DisplayEventReceiver natives (before any Choreographer)
        Natives.install();                       // SurfaceControl, BLASTBufferQueue, InputChannel, ... (before their <clinit>)
        WindowLayer.connect();                   // output size/scale for the display; Looper attached at the first openSession
        System.loadLibrary("ahl_kcm");        // A3.nKcmParcel (libahl_a3_rt is not loaded here)
        A3.inputDevices();
        Win.loadKeyLayout("/system/usr/keylayout/Generic.kl");
        WindowLayer.frameListener = (w, avail, copy) -> {
            if (w.frames != 1) return;
            A3.log(String.format("TIME first_frame window %d ms=%.0f process_age_ms=%.0f gpu=%b", w.id, (System.nanoTime() - A3.T0) / 1e6, A3.processAgeMsSafe(), Gpu.ON));
            A3.touch(A3.OUT, "ready");
        };
        if (out != null) hooks();   // only under a test: the thread polls ten times a second
        A3.log("app window layer ready (gpu=" + Gpu.ON + ")");
    }

    /** Local service binder for name, or null if the broker serves it. */
    public static android.os.IBinder local(String name) { return LOCAL.contains(name) ? STANDINS.computeIfAbsent(name, A3.StandIn::new) : null; }

    /** Test hooks in OUT: dump-PACKAGE -> views-PACKAGE.txt (windows, views), stack -> main thread stack, quit -> exit. */
    static void hooks() {
        final Thread mainThread = Thread.currentThread();   // ActivityThread.main runs on this thread
        Thread t = new Thread(() -> {
            while (true) {
                try { Thread.sleep(100); } catch (InterruptedException e) { return; }
                try {
                    if (Files.exists(Paths.get(A3.OUT, "stack"))) {
                        Files.delete(Paths.get(A3.OUT, "stack"));
                        StringBuilder sb = new StringBuilder("STACK main\n");
                        for (StackTraceElement e : mainThread.getStackTrace()) sb.append("    at ").append(e).append('\n');
                        System.err.print(sb);
                    }
                    String pkg = android.app.ActivityThread.currentPackageName();   // several app processes share OUT
                    if (WindowLayer.main != null && pkg != null && Files.exists(Paths.get(A3.OUT, "dump-" + pkg))) {
                        Files.delete(Paths.get(A3.OUT, "dump-" + pkg));
                        WindowLayer.main.post(() -> {
                            try { Files.write(Paths.get(A3.OUT, "views-" + pkg + ".tmp"), WindowLayer.dump().getBytes());
                                  Files.move(Paths.get(A3.OUT, "views-" + pkg + ".tmp"), Paths.get(A3.OUT, "views-" + pkg + ".txt"), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE); }
                            catch (java.io.IOException e) { A3.log("DUMP " + e); }
                        });
                    }
                    if (Files.exists(Paths.get(A3.OUT, "quit"))) {
                        A3.log("END windows=" + WindowLayer.byId.size());
                        A3.rss();
                        java.util.TreeSet<String> gl = new java.util.TreeSet<>();   // which GL driver is mapped (GPU path: Mesa)
                        for (String l : Files.readAllLines(Paths.get("/proc/self/maps")))
                            if (l.matches(".*/(libEGL[^/]*|libGLESv2[^/]*|libgallium[^/]*|[a-z0-9]+_dri\\.so|libahl_gl\\.so)$")) gl.add(l.substring(l.lastIndexOf('/') + 1));
                        A3.log("GL libraries mapped: " + (gl.isEmpty() ? "none" : String.join(" ", gl)));
                        System.err.flush(); Runtime.getRuntime().halt(0);
                    }
                } catch (java.io.IOException e) { A3.log("HOOK " + e); }
            }
        }, "ahl-hooks");
        t.setDaemon(true); t.start();
    }
}
