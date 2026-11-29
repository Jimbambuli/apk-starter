package probe;

import android.content.Context;
import android.content.res.Resources;
import android.os.Build;
import android.os.Looper;
import android.view.ContextThemeWrapper;
import android.view.View;

import java.nio.file.Files;
import java.nio.file.Paths;

/**
 * Probe c (from a3): desktop keymap -> KeyCharacterMap, text-input-v3 -> InputConnection, Wayland selection <-> ClipboardManager.
 * Probe a3: unchanged AOSP 16 framework.jar on the AOSP 16 host ART with the host libandroid_runtime (hwui + Skia CPU),
 * in an own Wayland window (native/wlwin.c): Choreographer vsync from wl_surface.frame callbacks, ThreadedRenderer
 * drawing on vsync (ProbeRoot), Wayland pointer/keyboard as MotionEvent/KeyEvent.
 * args: outdir w h animFrames   (mode "nb": native bridge test instead, args: outdir nb libpath)
 */
public final class A3 {
    static final long T0 = System.nanoTime();

    static void log(String s) { System.err.printf("A3 %7.1f ms %s%n", (System.nanoTime() - T0) / 1e6, s); }

    /** Called from libprobe_a3_rt before AndroidRuntime::onStarted: what init/build.prop provide on a device. */
    static void setSystemProperties() throws ReflectiveOperationException {
        java.lang.reflect.Method set = Class.forName("android.os.SystemProperties").getMethod("set", String.class, String.class);
        try {
            for (String l : Files.readAllLines(Paths.get("/system/build.prop"))) {
                int e = l.indexOf('=');
                if (!l.startsWith("#") && e > 0) set.invoke(null, l.substring(0, e), l.substring(e + 1));
            }
        } catch (java.io.IOException e) { throw new RuntimeException(e); }
        set.invoke(null, "ro.sf.lcd_density", "320");
    }

    /**
     * In-process stand-ins for system services (what the Vermittler would serve): ServiceManager answers every name
     * with a local Binder; Stub.asInterface() asks it for its AIDL descriptor, and it hands out a java.lang.reflect.Proxy
     * of exactly that unchanged interface. Every method is logged once and answers the Java default (0/false/null).
     */
    static Object defaults(Class<?> r) {
        if (r == boolean.class) return false;
        if (r == int.class) return 0;
        if (r == long.class) return 0L;
        if (r == float.class) return 0f;
        if (r == double.class) return 0d;
        if (r == short.class) return (short) 0;
        if (r == byte.class) return (byte) 0;
        if (r == char.class) return (char) 0;
        return null;
    }

    static final class StandIn extends android.os.Binder {
        final String name; android.os.IInterface itf;
        StandIn(String n) { name = n; }
        @Override public android.os.IInterface queryLocalInterface(String descriptor) {
            if (itf == null) try {
                Class<?> c = Class.forName(descriptor);
                itf = (android.os.IInterface) java.lang.reflect.Proxy.newProxyInstance(c.getClassLoader(), new Class<?>[] {c}, (o, m, args) -> {
                    if (m.getName().equals("asBinder")) return this;
                    if (SEEN.add(name + "." + m.getName())) log("IPC " + name + "." + m.getName());
                    if (m.getName().equals("getDisplayInfo")) return displayInfo();
                    if (m.getName().equals("getDisplayIds")) return new int[] {0};
                    // a3: animator duration scale 1 (device default; 0 would end every ValueAnimator at once)
                    if (m.getName().equals("getCurrentAnimatorScale")) return 1f;
                    // a3: the input devices InputManagerGlobal asks for (KeyEvent.getUnicodeChar -> KeyCharacterMap.load)
                    if (m.getName().equals("getInputDeviceIds")) return new int[] {android.view.KeyCharacterMap.VIRTUAL_KEYBOARD, 1, Win.KEYBOARD_ID};
                    // probe c: the IME side of InputMethodManager = desktop input method over text-input-v3
                    if (!Win.OFF && name.equals("input_method") && m.getName().startsWith("startInputOrWindowGainedFocus")) { WlIme.startInput(args); return defaults(m.getReturnType()); }
                    // probe c: clipboard = Wayland selection
                    if (!Win.OFF && name.equals("clipboard")) { Object r = WlClipboard.call(m.getName(), args); return r != null ? r : defaults(m.getReturnType()); }
                    if (m.getName().equals("getInputDevice")) return inputDevice((Integer) args[0]);
                    return defaults(m.getReturnType());
                });
            } catch (ClassNotFoundException e) { log("IPC " + name + ": no interface " + descriptor); return null; }
            return itf;
        }
    }

    static int W, H;
    static String OUT;

    /** Cursor rectangle of the focused TextView in window coordinates (text-input-v3 set_cursor_rectangle). */
    static int[] cursorRect() {
        View f = Win.root == null ? null : Win.root.focused();
        if (!(f instanceof android.widget.TextView) || ((android.widget.TextView) f).getLayout() == null) return new int[] {0, 0, 0, 0};
        android.widget.TextView tv = (android.widget.TextView) f;
        android.text.Layout l = tv.getLayout();
        int off = Math.max(0, tv.getSelectionEnd()), line = l.getLineForOffset(off);
        int[] loc = new int[2]; tv.getLocationInWindow(loc);
        int x = loc[0] + tv.getTotalPaddingLeft() - tv.getScrollX() + (int) l.getPrimaryHorizontal(off);
        int y = loc[1] + tv.getTotalPaddingTop() - tv.getScrollY() + l.getLineTop(line);
        return new int[] {x, y, 1, l.getLineBottom(line) - l.getLineTop(line)};
    }

    /** Time since the process (dalvikvm) started: /proc/uptime minus starttime from /proc/self/stat (clock ticks, 100 Hz). */
    static double processAgeMs() throws java.io.IOException {
        String st = new String(Files.readAllBytes(Paths.get("/proc/self/stat")));
        String[] f = st.substring(st.lastIndexOf(')') + 2).split(" ");
        double up = Double.parseDouble(new String(Files.readAllBytes(Paths.get("/proc/uptime"))).split(" ")[0]);
        return (up - Long.parseLong(f[19]) / 100.0) * 1000;
    }

    /** The one display, as the display stand-in reports it (window size, 320 dpi, 60 Hz). */
    static android.view.DisplayInfo displayInfo() {
        android.view.DisplayInfo d = new android.view.DisplayInfo();
        d.displayId = 0; d.type = android.view.Display.TYPE_INTERNAL; d.name = "probe-a3"; d.uniqueId = "probe-a3";
        d.state = android.view.Display.STATE_ON;
        d.logicalWidth = d.appWidth = d.largestNominalAppWidth = d.smallestNominalAppWidth = W;
        d.logicalHeight = d.appHeight = d.largestNominalAppHeight = d.smallestNominalAppHeight = H;
        d.logicalDensityDpi = 320; d.physicalXDpi = d.physicalYDpi = 320f;
        d.supportedModes = new android.view.Display.Mode[] {new android.view.Display.Mode(1, W, H, 60f)};
        d.modeId = d.defaultModeId = d.userPreferredModeId = 1; d.renderFrameRate = 60f;
        return d;
    }

    static void services() throws ReflectiveOperationException {
        java.util.Map<String, StandIn> all = new java.util.concurrent.ConcurrentHashMap<>();
        Object sm = java.lang.reflect.Proxy.newProxyInstance(A3.class.getClassLoader(), new Class<?>[] {android.os.IServiceManager.class}, (o, m, args) -> {
            String n = m.getName();
            if (n.equals("getService") || n.equals("checkService")) return all.computeIfAbsent((String) args[0], StandIn::new);
            if (n.equals("getService2") || n.equals("checkService2")) {
                android.os.ServiceWithMetadata w = new android.os.ServiceWithMetadata();
                w.service = all.computeIfAbsent((String) args[0], StandIn::new);
                return android.os.Service.serviceWithMetadata(w);
            }
            if (n.equals("asBinder")) return null;
            if (SEEN.add("servicemanager." + n)) log("IPC servicemanager." + n);
            return defaults(m.getReturnType());
        });
        java.lang.reflect.Field f = Class.forName("android.os.ServiceManager").getDeclaredField("sServiceManager");
        f.setAccessible(true); f.set(null, sm);
    }

    static final java.util.Set<String> SEEN = java.util.Collections.synchronizedSet(new java.util.HashSet<>());

    static android.content.IContentProvider provider(String auth) {
        final android.os.Binder b = new android.os.Binder();
        return (android.content.IContentProvider) java.lang.reflect.Proxy.newProxyInstance(A3.class.getClassLoader(),
                new Class<?>[] {android.content.IContentProvider.class}, (o, m, args) -> {
                    if (m.getName().equals("asBinder")) return b;
                    if (SEEN.add(auth + "." + m.getName())) log("IPC provider " + auth + "." + m.getName());
                    Class<?> r = m.getReturnType();
                    return r == boolean.class ? (Object) false : r == int.class ? (Object) 0 : r == long.class ? (Object) 0L : null;
                });
    }

    static native byte[] nKcmParcel(String path); // libprobe_a3_rt: KeyCharacterMap::load + writeToParcel

    static android.view.InputDevice kbd, mouse;

    static android.view.InputDevice inputDevice(int id) {
        return id == android.view.KeyCharacterMap.VIRTUAL_KEYBOARD ? kbd : id == 1 ? mouse : id == Win.KEYBOARD_ID ? Win.keyboard : null;
    }

    /** What InputReader reports to apps for the virtual keyboard (-1, Virtual.kcm) and one mouse. */
    static void inputDevices() {
        byte[] b = nKcmParcel("/system/usr/keychars/Virtual.kcm");
        android.os.Parcel p = android.os.Parcel.obtain();
        p.unmarshall(b, 0, b.length); p.setDataPosition(0);
        android.view.KeyCharacterMap kcm = android.view.KeyCharacterMap.CREATOR.createFromParcel(p);
        p.recycle();
        kbd = new android.view.InputDevice.Builder().setId(android.view.KeyCharacterMap.VIRTUAL_KEYBOARD).setName("Virtual")
                .setDescriptor("virtual").setSources(android.view.InputDevice.SOURCE_KEYBOARD)
                .setKeyboardType(android.view.InputDevice.KEYBOARD_TYPE_ALPHABETIC).setKeyCharacterMap(kcm).build();
        mouse = new android.view.InputDevice.Builder().setId(1).setName("wayland-pointer").setDescriptor("wayland-pointer")
                .setSources(android.view.InputDevice.SOURCE_MOUSE).build();
        log("KeyCharacterMap Virtual.kcm: type=" + kcm.getKeyboardType() + " 'a'=" + (char) kcm.get(android.view.KeyEvent.KEYCODE_A, 0)
                + " shift+'a'=" + (char) kcm.get(android.view.KeyEvent.KEYCODE_A, android.view.KeyEvent.META_SHIFT_ON));
    }

    static double pct(long[] v, int n, double q) {
        long[] c = java.util.Arrays.copyOf(v, n); java.util.Arrays.sort(c);
        return n == 0 ? 0 : c[Math.min(n - 1, (int) (q * n))] / 1e6;
    }

    static String stats(String name, long[] v, int n) {
        return String.format("%s n=%d median=%.2f p5=%.2f p95=%.2f max=%.2f ms", name, n, pct(v, n, .5), pct(v, n, .05), pct(v, n, .95), pct(v, n, 1));
    }

    /** step 2: CPU time in ms (utime+stime, clock ticks of 10 ms) of the process and of its RenderThread. */
    static long[] cpuMs() {
        long[] r = new long[2];
        try {
            r[0] = ticks(Paths.get("/proc/self/stat")) * 10;
            java.io.File[] ts = new java.io.File("/proc/self/task").listFiles();
            if (ts != null) for (java.io.File t : ts)
                if (new String(Files.readAllBytes(t.toPath().resolve("comm"))).trim().equals("RenderThread")) r[1] = ticks(t.toPath().resolve("stat")) * 10;
        } catch (java.io.IOException e) { r[0] = r[1] = -1; }
        return r;
    }
    static long ticks(java.nio.file.Path stat) throws java.io.IOException {
        String st = new String(Files.readAllBytes(stat));
        String[] f = st.substring(st.lastIndexOf(')') + 2).split(" ");
        return Long.parseLong(f[11]) + Long.parseLong(f[12]);
    }

    static void rss() throws java.io.IOException {
        for (String l : Files.readAllLines(Paths.get("/proc/self/status")))
            if (l.startsWith("VmRSS") || l.startsWith("VmHWM") || l.startsWith("Threads")) log("RSS " + l.replaceAll("\\s+", " "));
        // step 2: which GL driver is mapped (GPU path: Mesa EGL/gallium)
        java.util.TreeSet<String> gl = new java.util.TreeSet<>();
        for (String l : Files.readAllLines(Paths.get("/proc/self/maps")))
            if (l.matches(".*/(libEGL[^/]*|libGLESv2[^/]*|libgallium[^/]*|[a-z0-9]+_dri\\.so|libwegc_gl\\.so|libvulkan_[^/]*)$")) gl.add(l.substring(l.lastIndexOf('/') + 1));
        log("GL libraries mapped: " + (gl.isEmpty() ? "none" : String.join(" ", gl)));
    }

    public static void main(String[] a) throws Throwable {
        String out = a[0]; OUT = out;
        boolean nb = "nb".equals(a[1]);
        if (nb) { Nb.run(a[2]); Runtime.getRuntime().halt(0); }
        int w = Integer.parseInt(a[1]), h = Integer.parseInt(a[2]); W = w; H = h;
        int animFrames = Integer.parseInt(a[3]);
        String[] jni = (System.getProperty("core_native_classes") + "," + System.getProperty("graphics_native_classes")).split(",");
        for (String n : jni) try { Class.forName(n, false, A3.class.getClassLoader()); } catch (Throwable e) { log("LOAD " + n + ": " + e); }
        System.loadLibrary("android_runtime");   // with -Duse_base_native_hostruntime=false: registers nothing yet
        System.loadLibrary("probe_a3_rt");       // AndroidRuntime start: JNI registration, setSystemProperties(), ICU
        System.loadLibrary("wlwin");             // window layer + DisplayEventReceiver natives (before any Choreographer)
        for (String n : jni) try { Class.forName(n, true, A3.class.getClassLoader()); }
            catch (Throwable e) { log("INIT " + n + ": " + e + (e.getCause() != null ? " / cause " + e.getCause() : "")); }
        log("libandroid_runtime loaded, sdk=" + Build.VERSION.SDK_INT + " " + Build.ID);
        Looper.prepareMainLooper();
        services();
        inputDevices();
        Win.loadKeyLayout("/system/usr/keylayout/Generic.kl");
        Resources sys = Resources.getSystem();
        java.lang.reflect.Constructor<?> k = Class.forName("android.app.ActivityThread").getDeclaredConstructor(); k.setAccessible(true);
        java.lang.reflect.Method csc = Class.forName("android.app.ContextImpl").getDeclaredMethod("createSystemContext", Class.forName("android.app.ActivityThread"));
        csc.setAccessible(true);
        Context base = (Context) csc.invoke(null, k.newInstance());
        Context c = new ContextThemeWrapper(base, android.R.style.Theme_Material_Light_NoActionBar);
        java.lang.reflect.Constructor<?> atk = android.app.ActivityThread.class.getDeclaredConstructor(); atk.setAccessible(true);
        Object at = atk.newInstance();
        java.lang.reflect.Field cur = android.app.ActivityThread.class.getDeclaredField("sCurrentActivityThread"); cur.setAccessible(true); cur.set(null, at);
        android.app.Application app = new android.app.Application();
        java.lang.reflect.Method att = android.app.Application.class.getDeclaredMethod("attach", Context.class); att.setAccessible(true); att.invoke(app, base);
        java.lang.reflect.Field ia = android.app.ActivityThread.class.getDeclaredField("mInitialApplication"); ia.setAccessible(true); ia.set(at, app);
        java.lang.reflect.Method lf = android.graphics.Typeface.class.getDeclaredMethod("loadPreinstalledSystemFontMap");
        lf.setAccessible(true); lf.invoke(null);
        android.content.pm.SystemFeaturesCache.setInstance(new android.content.pm.SystemFeaturesCache(new android.util.ArrayMap<>()));

        View content = DemoViews.build(c);
        int ep = Win.nOpen(w, h);
        if (ep < 0) throw new IllegalStateException("no wayland window");
        java.io.FileDescriptor fd = android.os.ParcelFileDescriptor.adoptFd(ep).getFileDescriptor();
        Looper.myQueue().addOnFileDescriptorEventListener(fd, android.os.MessageQueue.OnFileDescriptorEventListener.EVENT_INPUT,
                (f, ev) -> { Win.nDispatch(); return android.os.MessageQueue.OnFileDescriptorEventListener.EVENT_INPUT; });
        // step 2: GPU pipeline (hwui SkiaOpenGLPipeline, Mesa EGL on the window) with WEGC_HWUI_RENDERER=skiagl
        android.view.Surface gpu = "skiagl".equals(System.getenv("WEGC_HWUI_RENDERER")) ? Gpu.surface(w, h) : null;
        android.view.ProbeRoot root = new android.view.ProbeRoot(c, content, w, h, Win::nPresent, gpu);
        Win.root = root;
        log("window open, ProbeRoot attached");

        // per presented frame: vsync interval, traversal (measure/layout/record/sync), vsync->image available, native copy
        final int N = 4096; long[] vs = new long[N], trv = new long[N], lat = new long[N], cpy = new long[N], prs = new long[N];
        final int[] n = {0}; final long[] lastAvail = {0};
        android.os.Handler hd = new android.os.Handler(Looper.getMainLooper());
        android.animation.ValueAnimator anim = android.animation.ValueAnimator.ofFloat(0f, 360f);
        anim.setDuration(2000); anim.setRepeatCount(android.animation.ValueAnimator.INFINITE);
        anim.setInterpolator(new android.view.animation.LinearInterpolator());
        anim.addUpdateListener(va -> { DemoViews.icon.setRotation((Float) va.getAnimatedValue()); DemoViews.list.scrollListBy(3); });
        final boolean[] animOn = {false};
        final long[][] cpu0 = new long[2][1];
        final long[] keyFrame = new long[1024]; final int[] nk = {0};
        root.frameListener = (vsync, traversal, avail, copy) -> {
            int i = n[0];
            if (Win.keyNs != 0 && nk[0] < keyFrame.length) { keyFrame[nk[0]++] = avail - Win.keyNs; Win.keyNs = 0; }
            if (root.frames == 1) {
                log(String.format("TIME first_frame_ms=%.0f process_age_ms=%.0f", (System.nanoTime() - T0) / 1e6, processAgeMsSafe()));
                targets(out, content); touch(out, "ready");
                // the click changes the title (layout moves): keep the targets current for the test driver
                content.getViewTreeObserver().addOnGlobalLayoutListener(() -> targets(out, content));
                if (animFrames > 0) { cpu0[0] = cpuMs(); cpu0[1][0] = System.nanoTime(); anim.start(); animOn[0] = true; }
                return;
            }
            if (animOn[0] && i < N) {
                trv[i] = traversal; lat[i] = avail - vsync; cpy[i] = copy;
                prs[i] = lastAvail[0] == 0 ? 0 : avail - lastAvail[0];
                n[0]++;
                if (n[0] == animFrames) {
                    anim.end(); animOn[0] = false;
                    int[] st = Win.nStats();
                    long[] c1 = cpuMs();
                    log(String.format("CPU during animation: wall_ms=%d process_ms=%d renderthread_ms=%d", (System.nanoTime() - cpu0[1][0]) / 1000000,
                            c1[0] - cpu0[0][0], c1[1] - cpu0[0][1]));
                    log(String.format("FRAMES anim=%d dropped=%d vsyncs=%d by_frame_callback=%d by_timer=%d refresh_mHz=%d", n[0], root.dropped, st[0], st[1], st[2], st[3]));
                    long[] gap = java.util.Arrays.copyOfRange(prs, 1, n[0]);
                    log(stats("FRAMEGAP image-to-image", gap, gap.length));
                    log(stats("TRAVERSAL measure+layout+draw(sync)", trv, n[0]));
                    log(stats("LATENCY vsync->image available", lat, n[0]));
                    log(stats("COPY native memcpy->shm", cpy, n[0]));
                    long[] dn = new long[Win.nDone]; for (int j = 1; j < Win.nDone; j++) dn[j - 1] = Win.doneTimes[j] - Win.doneTimes[j - 1];
                    log(stats("FRAMEDONE interval (all frame callbacks)", dn, Math.max(0, Win.nDone - 1)));
                    touch(out, "animdone");
                }
            }
            lastAvail[0] = avail;
        };
        final long[] keyText = new long[1024]; final int[] nt = {0};
        for (android.widget.EditText et : new android.widget.EditText[] {DemoViews.edit, DemoViews.edit2}) {
            final String nm = et == DemoViews.edit ? "EDIT" : "EDIT2";
            et.addTextChangedListener(new android.text.TextWatcher() {
                public void beforeTextChanged(CharSequence s, int st, int co, int af) {}
                public void onTextChanged(CharSequence s, int st, int be, int co) {}
                public void afterTextChanged(android.text.Editable s) {
                    long d = Win.keyNs != 0 ? System.nanoTime() - Win.keyNs : -1;
                    if (d >= 0 && nt[0] < keyText.length) keyText[nt[0]++] = d;
                    int cs = android.view.inputmethod.BaseInputConnection.getComposingSpanStart(s), ce = android.view.inputmethod.BaseInputConnection.getComposingSpanEnd(s);
                    log(nm + " text=\"" + s + "\"" + (cs >= 0 ? " composing=" + cs + "-" + ce : "") + String.format(" key->text %.2f ms", d / 1e6));
                }
            });
        }
        Runnable poll = new Runnable() { public void run() {
            if (Files.exists(Paths.get(out, "quit"))) {
                log(stats("KEYLATENCY key event -> afterTextChanged", keyText, nt[0]));
                log(stats("KEYLATENCY key event -> next frame image", keyFrame, nk[0]));
                log("END title=\"" + DemoViews.title.getText() + "\" edit=\"" + DemoViews.edit.getText() + "\" edit2=\"" + DemoViews.edit2.getText() + "\" editFocused=" + DemoViews.edit.isFocused()
                        + " listFirstVisible=" + DemoViews.list.getFirstVisiblePosition() + " frames=" + root.frames);
                try { rss(); } catch (java.io.IOException e) { }
                System.out.flush(); Runtime.getRuntime().halt(0);
            }
            hd.postDelayed(this, 100);
        }};
        hd.post(poll);
        Looper.loop();
    }

    static double processAgeMsSafe() { try { return processAgeMs(); } catch (java.io.IOException e) { return -1; } }

    static void touch(String out, String name) {
        try { Files.write(Paths.get(out, name), new byte[0]); } catch (java.io.IOException e) { throw new RuntimeException(e); }
    }

    /** Centers of the views the input test clicks, in window coordinates (= compositor coordinates, fullscreen). */
    static void targets(String out, View root) {
        StringBuilder sb = new StringBuilder();
        View[] v = {DemoViews.button, DemoViews.edit, DemoViews.edit2, DemoViews.list};
        String[] nm = {"button", "edit", "edit2", "list"};
        for (int i = 0; i < v.length; i++) {
            int[] l = new int[2]; v[i].getLocationInWindow(l);
            sb.append(nm[i]).append(' ').append(l[0] + v[i].getWidth() / 2).append(' ').append(l[1] + v[i].getHeight() / 2).append('\n');
        }
        try { Files.write(Paths.get(out, "targets.txt"), sb.toString().getBytes()); } catch (java.io.IOException e) { throw new RuntimeException(e); }
        log("TARGETS " + sb.toString().replace('\n', ';'));
    }
}
