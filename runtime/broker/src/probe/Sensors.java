package probe;

import android.content.pm.PackageManager;
import android.hardware.Sensor;
import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import java.io.File;
import java.io.FileDescriptor;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.*;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * SensorService ("sensorservice") with the desktop's sensors as its HAL: the kernel's IIO devices (sysfs, polled, as a
 * HAL for IIO does: accelerometer, gyroscope, magnetometer, pressure, light) and iio-sensor-proxy
 * (net.hadess.SensorProxy on the system bus, also for sensors that are no IIO devices): light, proximity and the device
 * orientation. Both as in ATL (0.9.5). A proxy sensor is claimed while an app has it enabled.
 * As SensorService: an event connection per SensorEventQueue, its events are ASensorEvents on a SOCK_SEQPACKET socket
 * pair (BitTube), an on-change sensor's first event is its current value, periods are clamped to the sensor's minDelay
 * and maxDelay, and a connection ends with its process. Clients: probe.SensorClient (SystemSensorManager's natives) and
 * the NDK (native/wvndk.c). Not built: sensor fusion (rotation vector, gravity ...), direct channels, injection.
 */
final class Sensors extends Binder {
    static final String DESCRIPTOR = "android.gui.SensorServer";
    static final int LIST = IBinder.FIRST_CALL_TRANSACTION, OPEN = LIST + 1;                 // the service
    static final int ENABLE = IBinder.FIRST_CALL_TRANSACTION, FLUSH = ENABLE + 1, CLOSE = ENABLE + 2;   // a connection
    static final int EVENT_SIZE = 104;   // sizeof(ASensorEvent)
    static final int FLAG_WAKE_UP = 1, FLAG_ON_CHANGE = 1 << 1, TYPE_DEVICE_ORIENTATION = 27;

    abstract static class Source {
        int handle, type, minDelay, maxDelay, flags;
        String name, vendor;
        float maxRange, resolution;
        final Map<Conn, Integer> on = new LinkedHashMap<>();   // connection -> period (us)
        abstract boolean activate();
        abstract void deactivate();
        void rate() {}                       // a period changed while active
        abstract float[] current();          // null: none yet
        boolean onChange() { return (flags & FLAG_ON_CHANGE) != 0; }
    }

    final Map<Integer, Source> sources = new LinkedHashMap<>();
    Dbus bus;                 // while a proxy sensor is active
    int claims;

    Sensors() {
        attachInterface(null, DESCRIPTOR);
        File[] devs = new File("/sys/bus/iio/devices").listFiles();
        if (devs != null) { Arrays.sort(devs); for (File d : devs) Iio.probe(d, this); }
        proxy();
        StringBuilder s = new StringBuilder();
        for (Source x : sources.values()) s.append(" [").append(x.handle).append(' ').append(x.name).append(" type ").append(x.type).append(']');
        D.log("broker: sensors:" + (s.length() == 0 ? " none" : s));
    }

    void add(Source s, int type, String name, String vendor, float max, float res) {
        for (Source x : sources.values()) if (x.type == type) return;   // one sensor per type
        s.type = type; s.name = name; s.vendor = vendor; s.maxRange = max; s.resolution = res; s.handle = sources.size() + 1;
        sources.put(s.handle, s);
    }
    static void feature(Map<String, android.content.pm.FeatureInfo> f, String name) {
        android.content.pm.FeatureInfo i = new android.content.pm.FeatureInfo();
        i.name = name;
        f.put(name, i);
    }
    /** The features of the sensors there are (a device's /vendor/etc/permissions/android.hardware.sensor.*.xml). */
    static Map<String, android.content.pm.FeatureInfo> features;
    static synchronized void systemFeatures(Map<String, android.content.pm.FeatureInfo> all) {
        if (features != null) { all.putAll(features); return; }
        Map<String, android.content.pm.FeatureInfo> f = features = new HashMap<>();
        Sensors self = new Sensors();   // the list only, nothing is opened
        Object[] t = {Sensor.TYPE_ACCELEROMETER, PackageManager.FEATURE_SENSOR_ACCELEROMETER, Sensor.TYPE_GYROSCOPE, PackageManager.FEATURE_SENSOR_GYROSCOPE,
                Sensor.TYPE_MAGNETIC_FIELD, PackageManager.FEATURE_SENSOR_COMPASS, Sensor.TYPE_PRESSURE, PackageManager.FEATURE_SENSOR_BAROMETER,
                Sensor.TYPE_LIGHT, PackageManager.FEATURE_SENSOR_LIGHT, Sensor.TYPE_PROXIMITY, PackageManager.FEATURE_SENSOR_PROXIMITY};
        for (int i = 0; i < t.length; i += 2) if (self.has((Integer) t[i])) feature(f, (String) t[i + 1]);
        all.putAll(f);
    }
    boolean has(int type) {
        for (Source x : sources.values()) if (x.type == type) return true;
        return false;
    }

    // ---- IIO devices in sysfs

    static String line(File f) {
        try (java.io.BufferedReader r = new java.io.BufferedReader(new java.io.FileReader(f))) { String l = r.readLine(); return l == null ? null : l.trim(); }
        catch (java.io.IOException e) { return null; }
    }

    static final class Iio extends Source {
        final Sensors service; final File[] files; final float[] scale, offset; final float factor; float[] matrix;
        ScheduledFuture<?> poll;
        Iio(Sensors s, File[] f, float[] scale, float[] offset, float factor) { service = s; files = f; this.scale = scale; this.offset = offset; this.factor = factor; }

        /** IIO units to Android's: m/s^2 (negated: Android reports the force that holds the device), rad/s, Gauss -> uT, kPa -> hPa, lux. */
        static void probe(File d, Sensors s) {
            String n = line(new File(d, "name"));
            if (n == null) n = d.getName();
            channels(d, s, n, "accel", Sensor.TYPE_ACCELEROMETER, -1, 4 * 9.80665f);
            channels(d, s, n, "anglvel", Sensor.TYPE_GYROSCOPE, 1, 35);
            channels(d, s, n, "magn", Sensor.TYPE_MAGNETIC_FIELD, 100, 4900);
            channels(d, s, n, "pressure", Sensor.TYPE_PRESSURE, 10, 1100);
            channels(d, s, n, "illuminance", Sensor.TYPE_LIGHT, 1, 100000);
        }
        static float attr(File d, String ch, String prefix, String a, float def) {
            for (String n : new String[] {ch + "_" + a, prefix + "_" + a}) {
                String v = line(new File(d, n));
                if (v != null) try { return Float.parseFloat(v); } catch (NumberFormatException e) { }
            }
            return def;
        }
        static void channels(File d, Sensors s, String name, String kind, int type, float factor, float max) {
            String p = "in_" + kind;
            String[] ch = type == Sensor.TYPE_PRESSURE || type == Sensor.TYPE_LIGHT ? new String[] {p} : new String[] {p + "_x", p + "_y", p + "_z"};
            File[] f = new File[ch.length]; float[] scale = new float[ch.length], offset = new float[ch.length];
            for (int i = 0; i < ch.length; i++) {
                f[i] = new File(d, ch[i] + "_input");
                boolean input = f[i].isFile();
                if (!input) f[i] = new File(d, ch[i] + "_raw");
                if (!f[i].isFile()) return;
                scale[i] = input ? 1 : attr(d, ch[i], p, "scale", 1);
                offset[i] = input ? 0 : attr(d, ch[i], p, "offset", 0);
            }
            Iio x = new Iio(s, f, scale, offset, factor);
            if (ch.length == 3) for (String n : new String[] {p + "_mount_matrix", "in_mount_matrix", "mount_matrix"}) {
                String v = line(new File(d, n)); String[] e = v == null ? new String[0] : v.split("[,;]");
                if (e.length != 9) continue;
                x.matrix = new float[9];
                for (int i = 0; i < 9; i++) x.matrix[i] = Float.parseFloat(e[i].trim());
                break;
            }
            if (type == Sensor.TYPE_LIGHT) x.flags = FLAG_ON_CHANGE;
            x.minDelay = type == Sensor.TYPE_LIGHT ? 0 : 10000;   // sysfs is polled with at most 100 Hz
            x.maxDelay = 1000000;
            s.add(x, type, name, "Linux IIO", max, Math.abs(scale[0] * factor));
        }
        float[] current() {
            float[] v = new float[files.length];
            for (int i = 0; i < v.length; i++) {
                String l = line(files[i]);
                if (l == null) return null;
                try { v[i] = (Float.parseFloat(l) + offset[i]) * scale[i] * factor; } catch (NumberFormatException e) { return null; }
            }
            if (matrix == null) return v;
            float[] m = new float[3];
            for (int r = 0; r < 3; r++) m[r] = matrix[3 * r] * v[0] + matrix[3 * r + 1] * v[1] + matrix[3 * r + 2] * v[2];
            return m;
        }
        boolean activate() {
            if (current() == null) return false;   // as a HAL that cannot activate the sensor
            rate();
            return true;
        }
        /** As SensorDevice: the HAL runs at the fastest period asked for; every connection gets all of its events. */
        void rate() {
            if (poll != null) poll.cancel(false);
            int us = Integer.MAX_VALUE;
            for (int p : on.values()) us = Math.min(us, p);
            if (onChange()) us = Math.max(us, 200000);
            poll = Scheduling.TIMER.scheduleAtFixedRate(this::sample, 0, us, TimeUnit.MICROSECONDS);
        }
        float[] last;
        void sample() {
            float[] v = current();
            if (v == null || (onChange() && Arrays.equals(v, last))) return;
            last = v;
            service.event(this, v);
        }
        void deactivate() { poll.cancel(false); poll = null; }
    }

    // ---- iio-sensor-proxy

    static final String PROXY = "net.hadess.SensorProxy", PROXY_PATH = "/net/hadess/SensorProxy";
    /** A property of the proxy: values by its changes, claimed while a connection is active. */
    final class Proxy extends Source {
        final String prop, claim;
        Object value;
        Proxy(String prop, String claim, int flags) { this.prop = prop; this.claim = claim; this.flags = flags; maxDelay = 0; }
        boolean activate() {
            synchronized (Sensors.this) {
                try {
                    if (claims == 0) connect();
                    bus.call(PROXY, PROXY_PATH, PROXY, "Claim" + claim, "");
                    value = bus.get(PROXY, PROXY_PATH, PROXY, prop);
                    claims++;
                    return true;
                } catch (Dbus.Error e) {
                    D.log("broker: sensors: Claim" + claim + ": " + e.getMessage());
                    if (claims == 0 && bus != null) { bus.close(); bus = null; }
                    return false;
                }
            }
        }
        void deactivate() {
            synchronized (Sensors.this) {
                try { bus.call(PROXY, PROXY_PATH, PROXY, "Release" + claim, ""); } catch (Dbus.Error e) { D.log("broker: sensors: Release" + claim + ": " + e.getMessage()); }
                if (--claims == 0) { bus.close(); bus = null; }
            }
        }
        float[] current() {
            if (value instanceof Double) return new float[] {((Double) value).floatValue()};
            if (value instanceof Boolean) return new float[] {(Boolean) value ? 0 : maxRange};   // proximity, a binary sensor: near 0, far maxRange
            // device orientation (screen rotation the device's position asks for): 90 degrees counter-clockwise = right edge up
            int i = value == null ? -1 : List.of("normal", "right-up", "bottom-up", "left-up").indexOf(value);
            return i < 0 ? null : new float[] {i};
        }
    }
    void proxy() {
        if (HostHardware.light && !has(Sensor.TYPE_LIGHT))
            add(new Proxy("LightLevel", "Light", FLAG_ON_CHANGE), Sensor.TYPE_LIGHT, "Ambient light", "iio-sensor-proxy", 100000, 1);
        if (HostHardware.proximity)
            add(new Proxy("ProximityNear", "Proximity", FLAG_ON_CHANGE | FLAG_WAKE_UP), Sensor.TYPE_PROXIMITY, "Proximity", "iio-sensor-proxy", 5, 5);
        if (HostHardware.orientation)
            add(new Proxy("AccelerometerOrientation", "Accelerometer", FLAG_ON_CHANGE), TYPE_DEVICE_ORIENTATION, "Device orientation", "iio-sensor-proxy", 3, 1);
    }
    void connect() throws Dbus.Error {
        bus = Dbus.system();
        bus.subscribe(PROXY, PROXY_PATH, Dbus.PROPS, "PropertiesChanged", (path, itf, m, a) -> {
            Map<?, ?> ch = (Map<?, ?>) a[1];
            for (Source s : sources.values()) {
                if (!(s instanceof Proxy) || !ch.containsKey(((Proxy) s).prop)) continue;
                ((Proxy) s).value = ch.get(((Proxy) s).prop);
                float[] v = s.current();
                if (v != null) event(s, v);
            }
        });
    }

    // ---- connections

    final class Conn extends Binder implements IBinder.DeathRecipient {
        final int uid = Binder.getCallingUid();
        final FileDescriptor fd;
        final String pkg;
        Conn(FileDescriptor fd, String pkg) { this.fd = fd; this.pkg = pkg; }
        @Override protected boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
            if (code == ENABLE) {   // handle, period in us; -1: disable
                int h = d.readInt(), us = d.readInt();
                r.writeInt(us < 0 ? disable(h) : enable(h, us));
            } else if (code == FLUSH) r.writeInt(flush());
            else if (code == CLOSE) binderDied();
            else return super.onTransact(code, d, r, f);
            return true;
        }
        int enable(int h, int us) {
            Source s = sources.get(h);
            if (s == null) return -OsConstants.EINVAL;
            synchronized (s) {
                boolean first = s.on.isEmpty();
                us = Math.max(us, s.minDelay);
                if (s.maxDelay > 0) us = Math.min(us, s.maxDelay);
                s.on.put(this, us);
                if (first && !s.activate()) { s.on.remove(this); return -OsConstants.EINVAL; }
                if (!first) s.rate();
                D.log("broker: sensors: uid " + uid + " enables " + s.name + " period " + us + " us");
                if (s.onChange()) { float[] v = s.current(); if (v != null) send(s.handle, s.type, v, SystemClock.elapsedRealtimeNanos()); }
            }
            return 0;
        }
        int disable(int h) {
            Source s = sources.get(h);
            if (s == null) return -OsConstants.EINVAL;
            synchronized (s) {
                if (s.on.remove(this) == null) return -OsConstants.EINVAL;
                if (s.on.isEmpty()) s.deactivate(); else s.rate();
            }
            D.log("broker: sensors: uid " + uid + " disables " + s.name);
            return 0;
        }
        /** SensorEventConnection::flush: a flush-complete event per active sensor (none is one-shot). */
        int flush() {
            for (Source s : sources.values()) synchronized (s) {
                if (!s.on.containsKey(this)) continue;
                ByteBuffer b = ByteBuffer.allocate(EVENT_SIZE).order(ByteOrder.nativeOrder());
                b.putInt(EVENT_SIZE).putInt(0).putInt(0 /* SENSOR_TYPE_META_DATA */).putInt(0).putLong(0)
                        .putInt(1 /* META_DATA_FLUSH_COMPLETE */).putInt(s.handle);
                write(b);
            }
            return 0;
        }
        void send(int handle, int type, float[] v, long ns) {
            ByteBuffer b = ByteBuffer.allocate(EVENT_SIZE).order(ByteOrder.nativeOrder());
            b.putInt(EVENT_SIZE).putInt(handle).putInt(type).putInt(0).putLong(ns);
            for (float x : v) b.putFloat(x);
            if (v.length == 3) b.put((byte) 3);   // ASensorVector.status: SENSOR_STATUS_ACCURACY_HIGH
            write(b);
        }
        void write(ByteBuffer b) {
            try { Os.write(fd, b.array(), 0, EVENT_SIZE); }
            catch (ErrnoException e) { if (e.errno != OsConstants.EAGAIN) Dbus.EXEC.execute(this::binderDied); }   // EAGAIN: the app does not read, the event is dropped
            catch (java.io.InterruptedIOException e) { }
        }
        @Override public void binderDied() {
            for (Source s : sources.values()) if (s.on.containsKey(this)) disable(s.handle);
            synchronized (fd) { if (fd.valid()) try { Os.close(fd); } catch (ErrnoException e) { } }
        }
    }

    void event(Source s, float[] v) {
        long ns = SystemClock.elapsedRealtimeNanos();
        List<Conn> l;
        synchronized (s) { l = new ArrayList<>(s.on.keySet()); }
        for (Conn c : l) c.send(s.handle, s.type, v, ns);
    }

    @Override protected boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
        if (code == LIST) {
            Broker.who("sensorservice.getSensorList");
            r.writeInt(sources.size());
            for (Source s : sources.values()) {
                r.writeInt(s.handle); r.writeInt(s.type); r.writeString(s.name); r.writeString(s.vendor); r.writeFloat(s.maxRange);
                r.writeFloat(s.resolution); r.writeInt(s.minDelay); r.writeInt(s.maxDelay); r.writeInt(s.flags);
            }
            return true;
        }
        if (code == OPEN) {
            Broker.who("sensorservice.createSensorEventConnection");
            FileDescriptor a = new FileDescriptor(), b = new FileDescriptor();
            String pkg = d.readString();
            IBinder token = d.readStrongBinder();
            try {
                Os.socketpair(OsConstants.AF_UNIX, OsConstants.SOCK_SEQPACKET | OsConstants.SOCK_NONBLOCK | OsConstants.SOCK_CLOEXEC, 0, a, b);
                Conn c = new Conn(a, pkg);
                token.linkToDeath(c, 0);
                r.writeStrongBinder(c);
                try (ParcelFileDescriptor p = ParcelFileDescriptor.dup(b)) { r.writeFileDescriptor(p.getFileDescriptor()); }
                Os.close(b);
            } catch (ErrnoException | java.io.IOException e) { throw new RemoteException(e.toString()); }
            return true;
        }
        return super.onTransact(code, d, r, f);
    }
}
