package io.github.jimbambuli.ahl.ndktest;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.opengl.EGL14;
import android.opengl.EGL15;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.ETC1Util;
import android.opengl.GLES20;
import android.opengl.GLUtils;
import android.opengl.Visibility;
import android.os.Binder;
import android.os.Debug;
import android.os.Parcel;
import android.os.Process;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.UUID;

/** What is there works (the lines tests/smoke/ndk.sh expects). */
final class Works {
    static native String nativeCheck(String what, Object a, Object b);
    static native String writable(int fd);
    static native String mappedWritable(long from, long to, String file);

    interface Check { Object run() throws Throwable; }
    interface Cond { boolean met(); }
    /** waits up to 5 s for c (a configuration change comes asynchronously) */
    // a configuration change reaches the app after the service call; under load (L6-1, three CPUs) later than 5 s: up to 30 s
    static void waitFor(Cond c) throws InterruptedException { for (int i = 0; i < 600 && !c.met(); i++) Thread.sleep(50); }
    static void check(String what, Check c) {
        Object r;
        try { r = c.run(); } catch (Throwable t) { r = t; }
        Main.log("works " + what + ": " + r);
    }

    static void run(Activity a) throws Throwable {
        Bitmap two = Bitmap.createBitmap(2, 1, Bitmap.Config.ARGB_8888);
        two.setPixel(0, 0, Color.RED); two.setPixel(1, 0, Color.BLUE);
        ByteArrayOutputStream png = new ByteArrayOutputStream();
        two.compress(Bitmap.CompressFormat.PNG, 100, png);
        check("pixels", () -> { ByteBuffer b = ByteBuffer.allocate(8); two.copyPixelsToBuffer(b); return Arrays.toString(b.array()); });
        check("fonts", () -> nativeCheck("fonts", null, null));
        check("decode", () -> nativeCheck("decode", png.toByteArray(), null));
        check("bitmap", () -> nativeCheck("bitmap", two, null) + ", then " + Integer.toHexString(two.getPixel(1, 0)));
        check("sharedmem", () -> nativeCheck("sharedmem", null, null));
        check("binder", () -> nativeCheck("binder", new Binder(), Process.myUid()));
        check("input", () -> nativeCheck("input", MotionEvent.obtain(0, 0, MotionEvent.ACTION_DOWN, 7, 8, 0), new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A)));
        check("rest", () -> nativeCheck("rest", null, null));
        check("procnet", () -> {   // one process network for Java (ConnectivityManager) and the NDK (android/multinetwork.h)
            android.net.ConnectivityManager cm = a.getSystemService(android.net.ConnectivityManager.class);
            android.net.Network n = cm.getActiveNetwork();
            boolean bound = cm.bindProcessToNetwork(n);
            return "bound " + bound + " " + nativeCheck("procnet", n == null ? 0L : n.getNetworkHandle(), null) + ", java now " + cm.getBoundNetworkForProcess();
        });
        // RenderScript (the CPU driver): an intrinsic, and a script (rs/invert.rscript) compiled by bcc and linked by ld.mc
        check("renderscript", () -> {
            android.renderscript.RenderScript rs = android.renderscript.RenderScript.create(a);
            Bitmap rb = Bitmap.createBitmap(2, 1, Bitmap.Config.ARGB_8888);   // not "two": the bitmap check changes it
            rb.setPixel(0, 0, Color.RED); rb.setPixel(1, 0, Color.BLUE);
            android.renderscript.Allocation in = android.renderscript.Allocation.createFromBitmap(rs, rb);
            android.renderscript.Allocation out = android.renderscript.Allocation.createTyped(rs, in.getType());
            android.renderscript.ScriptIntrinsicColorMatrix m = android.renderscript.ScriptIntrinsicColorMatrix.create(rs);
            m.setGreyscale();
            m.forEach(in, out);
            Bitmap g = Bitmap.createBitmap(2, 1, Bitmap.Config.ARGB_8888);
            out.copyTo(g);
            new ScriptC_invert(rs).forEach_invert(in, out);
            Bitmap i = Bitmap.createBitmap(2, 1, Bitmap.Config.ARGB_8888);
            out.copyTo(i);
            rs.destroy();
            return "grey " + Integer.toHexString(g.getPixel(0, 0)) + " " + Integer.toHexString(g.getPixel(1, 0))
                    + ", inverted " + Integer.toHexString(i.getPixel(0, 0)) + " " + Integer.toHexString(i.getPixel(1, 0));
        });
        check("signals", () -> nativeCheck("signals", null, null));
        check("libc", () -> nativeCheck("libc", null, null));
        check("buffers", () -> nativeCheck("buffers", null, null));
        check("hints", () -> nativeCheck("hints", Class.forName("android.window.InputTransferToken").getDeclaredConstructor().newInstance(), null));
        check("java hints", () -> {
            android.os.PerformanceHintManager m = a.getSystemService(android.os.PerformanceHintManager.class);
            String h;
            try { h = "" + a.getSystemService(android.os.health.SystemHealthManager.class).getCpuHeadroom(null); } catch (UnsupportedOperationException e) { h = "unsupported"; }
            return m.createHintSession(new int[] {Process.myTid()}, 16666667) + " " + m.getPreferredUpdateRateNanos() + " headroom " + h;
        });
        check("transfer token", () -> {
            Object t = Class.forName("android.window.InputTransferToken").getDeclaredConstructor().newInstance();
            android.os.Parcel p = android.os.Parcel.obtain();
            ((android.os.Parcelable) t).writeToParcel(p, 0);
            p.setDataPosition(0);
            Object r = ((android.os.Parcelable.Creator<?>) t.getClass().getField("CREATOR").get(null)).createFromParcel(p);
            p.recycle();
            return t.equals(r) + " " + t.equals(t.getClass().getDeclaredConstructor().newInstance());
        });
        // managers without hardware (each as on an AOSP device): an app's own languages and grammatical gender reach its
        // configuration and go again; DropBox, restrictions, USB device names, sensor privacy, profiles
        android.content.res.Resources res = a.getApplicationContext().getResources();
        check("locales", () -> {
            android.app.LocaleManager m = a.getSystemService(android.app.LocaleManager.class);
            m.setApplicationLocales(android.os.LocaleList.forLanguageTags("fr-FR"));
            waitFor(() -> res.getConfiguration().getLocales().get(0).toLanguageTag().equals("fr-FR"));
            String r = m.getApplicationLocales().toLanguageTags() + " config " + res.getConfiguration().getLocales().get(0).toLanguageTag();
            m.setApplicationLocales(android.os.LocaleList.getEmptyLocaleList());
            waitFor(() -> !res.getConfiguration().getLocales().get(0).toLanguageTag().equals("fr-FR"));
            return r + ", reset " + m.getApplicationLocales().isEmpty() + " " + !res.getConfiguration().getLocales().get(0).toLanguageTag().equals("fr-FR");
        });
        check("gender", () -> {
            android.app.GrammaticalInflectionManager m = a.getSystemService(android.app.GrammaticalInflectionManager.class);
            m.setRequestedApplicationGrammaticalGender(android.content.res.Configuration.GRAMMATICAL_GENDER_FEMININE);
            waitFor(() -> res.getConfiguration().getGrammaticalGender() == android.content.res.Configuration.GRAMMATICAL_GENDER_FEMININE);
            String r = m.getApplicationGrammaticalGender() + " config " + res.getConfiguration().getGrammaticalGender();
            m.setRequestedApplicationGrammaticalGender(android.content.res.Configuration.GRAMMATICAL_GENDER_NOT_SPECIFIED);
            waitFor(() -> res.getConfiguration().getGrammaticalGender() != android.content.res.Configuration.GRAMMATICAL_GENDER_FEMININE);
            return r + ", reset " + m.getApplicationGrammaticalGender() + " config " + res.getConfiguration().getGrammaticalGender();
        });
        check("dropbox", () -> {
            android.os.DropBoxManager d = a.getSystemService(android.os.DropBoxManager.class);
            d.addText("ahl_test", "hello");
            Object next;
            try { next = d.getNextEntry("ahl_test", 0); } catch (SecurityException e) { next = "SecurityException"; }
            return d.isTagEnabled("ahl_test") + " next " + next;
        });
        check("media projection", () -> {   // AOSP's service: the consent dialog's component; the active projection only for MANAGE_MEDIA_PROJECTION
            android.media.projection.MediaProjectionManager m = a.getSystemService(android.media.projection.MediaProjectionManager.class);
            String r = m.createScreenCaptureIntent().getComponent().flattenToShortString();
            try { r += " " + m.getClass().getMethod("getActiveProjectionInfo").invoke(m); }
            catch (java.lang.reflect.InvocationTargetException e) { r += " " + e.getCause().getClass().getSimpleName(); }
            return r;
        });
        check("restrictions", () -> {
            android.content.RestrictionsManager r = a.getSystemService(android.content.RestrictionsManager.class);
            return r.getApplicationRestrictions().isEmpty() + " " + r.hasRestrictionsProvider();
        });
        check("usb names", () -> android.hardware.usb.UsbDevice.getDeviceId("/dev/bus/usb/001/002") + " " + android.hardware.usb.UsbDevice.getDeviceName(1002));
        check("sensor privacy", () -> {
            android.hardware.SensorPrivacyManager m = a.getSystemService(android.hardware.SensorPrivacyManager.class);
            return m.supportsSensorToggle(android.hardware.SensorPrivacyManager.Sensors.MICROPHONE) + " " + m.supportsSensorToggle(android.hardware.SensorPrivacyManager.Sensors.CAMERA);
        });
        check("hardware properties", () -> {
            android.os.HardwarePropertiesManager m = a.getSystemService(android.os.HardwarePropertiesManager.class);
            try { return "allowed " + m.getDeviceTemperatures(android.os.HardwarePropertiesManager.DEVICE_TEMPERATURE_CPU, android.os.HardwarePropertiesManager.TEMPERATURE_CURRENT).length; }
            catch (SecurityException e) { return "SecurityException"; }
        });
        check("security state", () -> {
            String k = a.getSystemService(android.os.SecurityStateManager.class).getGlobalSecurityState().getString(android.os.SecurityStateManager.KEY_KERNEL_VERSION);
            return k + " " + System.getProperty("os.version").startsWith(k);
        });
        check("slices", () -> a.getSystemService(android.app.slice.SliceManager.class).getPinnedSlices().size());
        check("profiles", () -> a.getSystemService(android.content.pm.CrossProfileApps.class).getTargetUserProfiles().size());
        // the options panel's place and the rotation (PhoneWindow catches only RemoteException)
        check("options panel", () -> {
            android.view.IWindowManager wm = android.view.WindowManagerGlobal.getWindowManagerService();
            return wm.getPreferredOptionsPanelGravity(0) + " rotation " + wm.watchRotation(new android.view.IRotationWatcher.Stub() {
                @Override public void onRotationChanged(int r) {}
            }, 0);
        });
        // charging (BatteryManager)
        check("battery", () -> {
            android.os.BatteryManager b = a.getSystemService(android.os.BatteryManager.class);
            return b.isCharging() + " " + b.computeChargeTimeRemaining();
        });
        // the own tasks (ActivityManager.getRunningTasks, getAppTasks)
        check("tasks", () -> {
            android.app.ActivityManager am = a.getSystemService(android.app.ActivityManager.class);
            java.util.List<android.app.ActivityManager.RunningTaskInfo> r = am.getRunningTasks(5);
            java.util.List<android.app.ActivityManager.AppTask> t = am.getAppTasks();
            android.app.ActivityManager.RecentTaskInfo i = t.isEmpty() ? null : t.get(0).getTaskInfo();
            return r.size() + " " + (r.isEmpty() ? "-" : r.get(0).topActivity.getShortClassName() + " " + (r.get(0).taskId == a.getTaskId()))
                    + ", app tasks " + t.size() + " " + (i == null ? "-" : i.topActivity.getShortClassName() + " " + (i.taskId == a.getTaskId()));
        });
        // a PendingIntent's tag (LocationManager via AppOpsManager.toReceiverId)
        check("pending tag", () -> android.app.PendingIntent.getBroadcast(a, 0, new android.content.Intent("io.github.jimbambuli.ahl.TAG"), android.app.PendingIntent.FLAG_IMMUTABLE).getTag("p:"));
        // the serial without permission (Build.getSerial)
        check("serial", () -> { try { return android.os.Build.getSerial(); } catch (SecurityException e) { return "SecurityException"; } });
        // features of a PC (pc_core_hardware.xml): both orientations, no home screen here
        check("features", () -> {
            android.content.pm.PackageManager pm = a.getPackageManager();
            return pm.hasSystemFeature(android.content.pm.PackageManager.FEATURE_SCREEN_PORTRAIT) + " " + pm.hasSystemFeature(android.content.pm.PackageManager.FEATURE_SCREEN_LANDSCAPE)
                    + " " + pm.hasSystemFeature(android.content.pm.PackageManager.FEATURE_HOME_SCREEN);
        });
        check("predictor", () -> {
            android.view.MotionPredictor m = new android.view.MotionPredictor(a);
            boolean stylus = m.isPredictionAvailable(1, android.view.InputDevice.SOURCE_STYLUS), mouse = m.isPredictionAvailable(1, android.view.InputDevice.SOURCE_MOUSE);
            long t0 = android.os.SystemClock.uptimeMillis();
            MotionEvent.PointerProperties pp = new MotionEvent.PointerProperties();
            pp.toolType = MotionEvent.TOOL_TYPE_STYLUS;
            for (int i = 0; i < 12; i++) {
                MotionEvent.PointerCoords pc = new MotionEvent.PointerCoords();
                pc.x = 10 + 8 * i; pc.y = 20 + 4 * i; pc.pressure = 0.5f;
                m.record(MotionEvent.obtain(t0, t0 + 5 * i, i == 0 ? MotionEvent.ACTION_DOWN : MotionEvent.ACTION_MOVE, 1, new MotionEvent.PointerProperties[] {pp},
                        new MotionEvent.PointerCoords[] {pc}, 0, 0, 1, 1, 1, 0, android.view.InputDevice.SOURCE_STYLUS, 0));
            }
            MotionEvent p = m.predict((t0 + 55 + 12) * 1000000L);
            return stylus + " " + mouse + " " + (p == null ? "none" : "ahead " + (p.getX() > 98) + " " + (p.getX() < 200));
        });
        check("memory", () -> {
            Debug.MemoryInfo m = new Debug.MemoryInfo();
            Debug.getMemoryInfo(m);
            return (Debug.getNativeHeapAllocatedSize() > 0) + " " + (Debug.getPss() > 1000) + " " + (m.getTotalPss() > 1000) + " exclusive " + Process.getExclusiveCores().length;
        });
        // the system's figures of the own process (ActivityManagerService: Debug.getMemoryInfo of the pid), none of a pid that is not its
        check("process memory", () -> {
            Debug.MemoryInfo[] m = a.getSystemService(android.app.ActivityManager.class).getProcessMemoryInfo(new int[] {Process.myPid(), 4194304});
            return m.length + " " + (m[0].getTotalPss() > 1000) + " " + (m[0].getTotalPss() > Debug.getPss() / 2) + " other " + m[1].getTotalPss();
        });
        check("priority", () -> { Process.setThreadPriority(19); Process.setThreadPriority(-16); return Process.getThreadPriority(Process.myTid()) <= 19; });   // not allowed here: no error
        // shared memory that comes from the system is nobody's to write: the descriptor system_server sends (made here the same way), the
        // font map's, and what is mapped of both
        check("system memory", () -> {
            Class<?> c = Class.forName("com.android.internal.os.ApplicationSharedMemory");
            java.io.FileDescriptor ro = (java.io.FileDescriptor) c.getMethod("getReadOnlyFileDescriptor").invoke(c.getMethod("create").invoke(null));
            String s = "descriptor " + writable(android.os.ParcelFileDescriptor.dup(ro).detachFd());
            for (File f : new File("/proc/self/fd").listFiles())
                try { if (android.system.Os.readlink(f.getPath()).startsWith("/memfd:fontMap")) s += " fonts " + writable(Integer.parseInt(f.getName())); }
                catch (android.system.ErrnoException e) { }
            for (String l : java.nio.file.Files.readAllLines(java.nio.file.Paths.get("/proc/self/maps")))
                if (l.contains("memfd:ApplicationSharedMemory") && l.contains(" r--s")) {
                    String[] r = l.split(" ")[0].split("-");
                    s += " mapping " + mappedWritable(Long.parseLong(r[0], 16), Long.parseLong(r[1], 16), "/proc/self/map_files/" + l.split(" ")[0]);
                }
            return s;
        });
        // what a process sends of its own: the receiver reads it (AOSP: ashmem made read-only)
        check("cursor", () -> {
            android.database.CursorWindow w = new android.database.CursorWindow("ndktest", 1 << 20);
            w.setNumColumns(1); w.allocRow(); w.putBlob(new byte[100000], 0, 0);
            String s = "";
            for (File f : new File("/proc/self/fd").listFiles())
                try {
                    String n = android.system.Os.readlink(f.getPath());
                    if (n.startsWith("/memfd:CursorWindow")) s += writable(Integer.parseInt(f.getName())) + " ";
                } catch (android.system.ErrnoException e) { }
            return s + w.getBlob(0, 0).length;
        });
        check("surface parcel", () -> {
            Parcel p = Parcel.obtain();
            android.media.ImageReader r = android.media.ImageReader.newInstance(8, 8, android.graphics.PixelFormat.RGBA_8888, 2);
            String full;
            try { r.getSurface().writeToParcel(p, 0); full = "written"; } catch (RuntimeException e) { full = e.getClass().getName(); }
            Surface empty = new Surface(new android.graphics.SurfaceTexture(0));
            empty.release();
            p = Parcel.obtain();
            empty.writeToParcel(p, 0); p.writeInt(42); p.setDataPosition(0);
            Surface back = Surface.CREATOR.createFromParcel(p);
            return full + ", empty valid " + back.isValid() + " rest " + p.readInt();
        });
        UUID widevine = new UUID(0xedef8ba979d64aceL, 0xa3c827dcd51d21edL);
        check("drm", () -> {
            String s = android.media.MediaDrm.isCryptoSchemeSupported(widevine) + " " + android.media.MediaDrm.getSupportedCryptoSchemes() + " ";
            try { new android.media.MediaDrm(widevine); s += "made"; } catch (android.media.UnsupportedSchemeException e) { s += "unsupported"; }
            s += " " + android.media.MediaCrypto.isCryptoSchemeSupported(widevine) + " ";
            try { new android.media.MediaCrypto(widevine, new byte[0]); return s + "made"; } catch (android.media.MediaCryptoException e) { return s + "unsupported"; }
        });
        // media routes as on a device without remote ones: the device's own route (MediaRouterService, MediaRouter2ServiceImpl)
        check("media router", () -> {
            android.media.MediaRouter r = a.getSystemService(android.media.MediaRouter.class);
            android.media.MediaRouter.RouteInfo d = r.getDefaultRoute();
            android.media.MediaRouter2.RoutingController c = android.media.MediaRouter2.getInstance(a).getSystemController();
            android.media.MediaRoute2Info s = c.getSelectedRoutes().get(0);
            return r.getRouteCount() + " " + (r.getSelectedRoute(android.media.MediaRouter.ROUTE_TYPE_LIVE_AUDIO) == d) + " " + d.getName()
                    + ", router2 " + c.getSelectedRoutes().size() + " " + s.isSystemRoute() + " " + s.getType() + " " + s.getName();
        });
        // DngCreator's natives (DngCreator.<clinit>) on the metadata of CameraMetadataNative: two sizes that do not fit the image
        check("dng", () -> {
            Class.forName("android.os.ServiceManager").getMethod("getService", String.class).invoke(null, "media.camera");   // camera2's natives
            Class<?> n = Class.forName("android.hardware.camera2.impl.CameraMetadataNative");
            Object c = n.getConstructor().newInstance(), r = n.getConstructor().newInstance();
            java.lang.reflect.Method set = n.getMethod("set", android.hardware.camera2.CameraCharacteristics.Key.class, Object.class);
            set.invoke(c, android.hardware.camera2.CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE, 0);
            set.invoke(c, android.hardware.camera2.CameraCharacteristics.SENSOR_INFO_PRE_CORRECTION_ACTIVE_ARRAY_SIZE, new android.graphics.Rect(0, 0, 4, 2));
            set.invoke(c, android.hardware.camera2.CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE, new android.util.Size(4, 2));
            n.getMethod("set", android.hardware.camera2.CaptureResult.Key.class, Object.class).invoke(r, android.hardware.camera2.CaptureResult.SENSOR_TIMESTAMP, 1L);   // not empty
            android.hardware.camera2.CameraCharacteristics cc = android.hardware.camera2.CameraCharacteristics.class.getConstructor(n).newInstance(c);
            android.hardware.camera2.CaptureResult cr = android.hardware.camera2.CaptureResult.class.getConstructor(n, int.class).newInstance(r, 0);
            try (android.hardware.camera2.DngCreator d = new android.hardware.camera2.DngCreator(cc, cr)) {
                d.writeByteBuffer(new java.io.ByteArrayOutputStream(), new android.util.Size(2, 2), ByteBuffer.allocateDirect(8), 0);
                return "written";
            } catch (AssertionError e) { return "AssertionError " + e.getMessage().substring(0, 40); }
        });
        // CAS: a system id no plugin has (MediaDescrambler.<clinit> and constructor)
        check("cas", () -> {
            String s = android.media.MediaCas.isSystemIdSupported(0x4ad4) + " ";
            try { new android.media.MediaDescrambler(0x4ad4); return s + "made"; }
            catch (android.media.MediaCasException.UnsupportedCasException e) { return s + "unsupported"; }
        });
        // MediaParser's library (MediaParser.<clinit>) and its metrics on release
        check("media parser", () -> {
            android.media.MediaParser p = android.media.MediaParser.createByName(android.media.MediaParser.PARSER_NAME_MP4, new android.media.MediaParser.OutputConsumer() {
                @Override public void onSeekMapFound(android.media.MediaParser.SeekMap m) { }
                @Override public void onTrackCountFound(int n) { }
                @Override public void onTrackDataFound(int i, android.media.MediaParser.TrackData d) { }
                @Override public void onSampleDataFound(int i, android.media.MediaParser.InputReader r) { }
                @Override public void onSampleCompleted(int i, long t, int f, int s, int o, android.media.MediaCodec.CryptoInfo c) { }
            });
            String n = p.getParserName();
            p.release();
            return n + " released";
        });
        // ConnectivityManager's default network activity (NetworkActivityTracker without idle timers)
        check("network activity", () -> {
            android.net.ConnectivityManager c = a.getSystemService(android.net.ConnectivityManager.class);
            android.net.ConnectivityManager.OnNetworkActiveListener l = () -> { };
            c.addDefaultNetworkActiveListener(l);
            boolean active = c.isDefaultNetworkActive();
            c.removeDefaultNetworkActiveListener(l);
            return active + " removed";
        });
        // network stats without the usage access: the device summary is refused, the own history is empty (no counters)
        check("netstats", () -> {
            android.app.usage.NetworkStatsManager m = a.getSystemService(android.app.usage.NetworkStatsManager.class);
            String device;
            try { m.querySummaryForDevice(android.net.ConnectivityManager.TYPE_WIFI, null, 0, System.currentTimeMillis()); device = "allowed"; }
            catch (SecurityException e) { device = "SecurityException"; }
            android.app.usage.NetworkStats own = m.queryDetailsForUid(android.net.ConnectivityManager.TYPE_WIFI, null, 0, System.currentTimeMillis(), android.os.Process.myUid());
            int n = 0;
            for (android.app.usage.NetworkStats.Bucket b = new android.app.usage.NetworkStats.Bucket(); own.hasNextBucket(); n++) own.getNextBucket(b);
            own.close();
            android.app.usage.NetworkStatsManager.UsageCallback cb = new android.app.usage.NetworkStatsManager.UsageCallback() {
                @Override public void onThresholdReached(int type, String subscriberId) { }
            };
            m.registerUsageCallback(android.net.ConnectivityManager.TYPE_WIFI, null, 1, cb);
            m.unregisterUsageCallback(cb);
            return device + ", own " + n + " buckets, usage callback removed";
        });
        // connection owner (only for the network stack and a VPN app) and diagnostics callbacks (only for a network's owner)
        check("net owner", () -> {
            android.net.ConnectivityManager c = a.getSystemService(android.net.ConnectivityManager.class);
            int owner = c.getConnectionOwnerUid(android.system.OsConstants.IPPROTO_TCP, new java.net.InetSocketAddress("127.0.0.1", 1), new java.net.InetSocketAddress("127.0.0.1", 2));
            android.net.ConnectivityDiagnosticsManager d = a.getSystemService(android.net.ConnectivityDiagnosticsManager.class);
            android.net.ConnectivityDiagnosticsManager.ConnectivityDiagnosticsCallback cb = new android.net.ConnectivityDiagnosticsManager.ConnectivityDiagnosticsCallback() { };
            d.registerConnectivityDiagnosticsCallback(new android.net.NetworkRequest.Builder().build(), Runnable::run, cb);
            d.unregisterConnectivityDiagnosticsCallback(cb);
            return owner + ", diagnostics removed";
        });
        // HttpEngine (Cronet of the Tethering APEX): one request to a server of this process, which the cleartext policy refuses
        check("http engine", () -> {
            try (java.net.ServerSocket s = new java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())) {
                new Thread(() -> {
                    try (java.net.Socket c = s.accept()) {
                        java.io.BufferedReader r = new java.io.BufferedReader(new java.io.InputStreamReader(c.getInputStream()));
                        for (String l = r.readLine(); l != null && !l.isEmpty(); l = r.readLine()) { }
                        c.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok".getBytes());
                    } catch (java.io.IOException e) { Main.log("http server " + e); }
                }).start();
                android.net.http.HttpEngine e = new android.net.http.HttpEngine.Builder(a).build();
                java.util.concurrent.CompletableFuture<String> done = new java.util.concurrent.CompletableFuture<>();
                ByteArrayOutputStream body = new ByteArrayOutputStream();
                e.newUrlRequestBuilder("http://127.0.0.1:" + s.getLocalPort() + "/", java.util.concurrent.Executors.newSingleThreadExecutor(), new android.net.http.UrlRequest.Callback() {
                    @Override public void onRedirectReceived(android.net.http.UrlRequest q, android.net.http.UrlResponseInfo i, String u) { q.cancel(); }
                    @Override public void onResponseStarted(android.net.http.UrlRequest q, android.net.http.UrlResponseInfo i) { q.read(ByteBuffer.allocateDirect(64)); }
                    @Override public void onReadCompleted(android.net.http.UrlRequest q, android.net.http.UrlResponseInfo i, ByteBuffer b) {
                        b.flip(); while (b.hasRemaining()) body.write(b.get()); b.clear(); q.read(b);
                    }
                    @Override public void onSucceeded(android.net.http.UrlRequest q, android.net.http.UrlResponseInfo i) { done.complete(i.getHttpStatusCode() + " " + body); }
                    @Override public void onFailed(android.net.http.UrlRequest q, android.net.http.UrlResponseInfo i, android.net.http.HttpException x) { done.complete("failed " + x); }
                    @Override public void onCanceled(android.net.http.UrlRequest q, android.net.http.UrlResponseInfo i) { done.complete("canceled"); }
                }).build().start();
                String r = done.get(10, java.util.concurrent.TimeUnit.SECONDS);
                e.shutdown();
                return r;
            }
        });
        check("etc1", () -> {
            ByteBuffer in = ByteBuffer.allocateDirect(4 * 4 * 3).order(ByteOrder.nativeOrder());
            for (int i = 0; i < 48; i++) in.put(i, (byte) (i % 3 == 0 ? 200 : 8));
            ETC1Util.ETC1Texture t = ETC1Util.compressTexture(in, 4, 4, 3, 12);
            ByteBuffer o = ByteBuffer.allocateDirect(48).order(ByteOrder.nativeOrder());
            android.opengl.ETC1.decodeImage(t.getData(), o, 4, 4, 3, 12);
            return t.getWidth() + "x" + t.getHeight() + " " + ((o.get(0) & 255) > 180) + " " + ((o.get(1) & 255) < 40);
        });
        check("visibility", () -> Visibility.visibilityTest(new float[] {1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1}, 0,
                new float[] {0, 0, 0, 1, 0, 0, 0, 1, 0}, 0, new char[] {0, 1, 2}, 0, 3));
        check("pdf", () -> {
            android.graphics.pdf.PdfDocument d = new android.graphics.pdf.PdfDocument();
            android.graphics.pdf.PdfDocument.Page p = d.startPage(new android.graphics.pdf.PdfDocument.PageInfo.Builder(100, 100, 1).create());
            p.getCanvas().drawText("Ahl", 10, 50, new android.graphics.Paint());
            d.finishPage(p);
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            d.writeTo(o);
            d.close();
            return o.toString("ISO-8859-1").startsWith("%PDF") + " " + (o.size() > 1000);
        });
        check("gl", Works::gl);
        // a static final field can be written by apps that target Android 16 and before
        check("final field", () -> {
            Field f = Final.class.getDeclaredField("VALUE"), m = null;
            f.setAccessible(true);
            f.set(null, "written");
            return f.get(null);
        });
    }
    static final class Final { static final Object VALUE = new StringBuilder("as built"); }

    /** EGL 1.4 pbuffer with GLES 2: GLUtils uploads a bitmap; EGL 1.5's calls. */
    static String gl() {
        EGLDisplay d = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        int[] v = new int[2], n = new int[1];
        EGL14.eglInitialize(d, v, 0, v, 1);
        EGLConfig[] c = new EGLConfig[1];
        EGL14.eglChooseConfig(d, new int[] {EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT, EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL14.EGL_NONE}, 0, c, 0, 1, n, 0);
        EGLContext x = EGL14.eglCreateContext(d, c[0], EGL14.EGL_NO_CONTEXT, new int[] {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
        EGLSurface s = EGL14.eglCreatePbufferSurface(d, c[0], new int[] {EGL14.EGL_WIDTH, 4, EGL14.EGL_HEIGHT, 4, EGL14.EGL_NONE}, 0);
        EGL14.eglMakeCurrent(d, s, s, x);
        int[] t = new int[1], fb = new int[1];
        GLES20.glGenTextures(1, t, 0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t[0]);
        Bitmap b = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888);
        b.eraseColor(0xffff8000);
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, b, 0);
        GLES20.glGenFramebuffers(1, fb, 0);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fb[0]);
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, t[0], 0);
        ByteBuffer p = ByteBuffer.allocateDirect(4);
        GLES20.glReadPixels(1, 1, 1, 1, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, p);
        String r = "texture " + (p.get(0) & 255) + "," + (p.get(1) & 255) + "," + (p.get(2) & 255) + " " + GLUtils.getInternalFormat(b) + " " + GLUtils.getEGLErrorString(EGL14.EGL_BAD_MATCH)
                + " no sync " + (EGL15.EGL_NO_SYNC != null) + " no context " + EGL15.EGL_NO_CONTEXT.equals(EGL14.EGL_NO_CONTEXT);
        EGL14.eglMakeCurrent(d, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
        return r + " 0x" + Integer.toHexString(GLES20.glGetError());
    }
}
