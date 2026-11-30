package probe;

import android.hardware.Sensor;
import android.os.Binder;
import android.os.IBinder;
import android.os.MessageQueue;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.ServiceManager;
import android.system.ErrnoException;
import android.system.Os;
import java.io.FileDescriptor;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * libsensor's part in an app process: the natives of SystemSensorManager (android_hardware_SensorManager.cpp; called
 * from libwegc_app, which registers them) and of the NDK's ASensorManager (native/wvndk.c), on the broker's
 * SensorService (probe.Sensors).
 */
final class SensorClient {
    static final class Info { int handle, type, minDelay, maxDelay, flags; String name, vendor; float maxRange, resolution; }
    /** An event queue: its connection, the read end of its socket, the Java queue (null: the NDK's). */
    static final class Queue { IBinder conn; ParcelFileDescriptor fd; WeakReference<?> java; MessageQueue mq; }
    static final Binder TOKEN = new Binder();   // this process, for the service
    static final Map<Long, Queue> QUEUES = new ConcurrentHashMap<>();
    static final AtomicLong ids = new AtomicLong();
    static List<Info> list;
    static Field fName, fVendor, fVersion, fHandle, fMax, fRes, fMin, fMaxDelay, fFlags, fPerm, fStringType;
    static Method mSetType, mSensorEvent, mFlush;

    static IBinder service() { return ServiceManager.getService("sensorservice"); }

    static synchronized List<Info> list() {
        if (list != null) return list;
        List<Info> l = new ArrayList<>();
        IBinder s = service();
        if (s == null) return l;
        Parcel d = Parcel.obtain(s), r = Parcel.obtain(s);
        try {
            s.transact(Sensors.LIST, d, r, 0);
            for (int n = r.readInt(); n > 0; n--) {
                Info i = new Info();
                i.handle = r.readInt(); i.type = r.readInt(); i.name = r.readString(); i.vendor = r.readString(); i.maxRange = r.readFloat();
                i.resolution = r.readFloat(); i.minDelay = r.readInt(); i.maxDelay = r.readInt(); i.flags = r.readInt();
                l.add(i);
            }
        } catch (android.os.RemoteException e) { return l; }
        finally { d.recycle(); r.recycle(); }
        return list = l;
    }

    static Field field(Class<?> c, String n) throws ReflectiveOperationException { Field f = c.getDeclaredField(n); f.setAccessible(true); return f; }

    /** nativeGetDefaultDeviceSensorAtIndex (translateNativeSensorToJavaSensor). */
    static boolean sensorAt(Sensor s, int index) throws ReflectiveOperationException {
        List<Info> l = list();
        if (index >= l.size()) return false;
        Info i = l.get(index);
        synchronized (SensorClient.class) {
            if (mSetType == null) {
                fName = field(Sensor.class, "mName"); fVendor = field(Sensor.class, "mVendor"); fVersion = field(Sensor.class, "mVersion");
                fHandle = field(Sensor.class, "mHandle"); fMax = field(Sensor.class, "mMaxRange"); fRes = field(Sensor.class, "mResolution");
                fMin = field(Sensor.class, "mMinDelay"); fMaxDelay = field(Sensor.class, "mMaxDelay"); fFlags = field(Sensor.class, "mFlags");
                fPerm = field(Sensor.class, "mRequiredPermission"); fStringType = field(Sensor.class, "mStringType");
                mSetType = Sensor.class.getDeclaredMethod("setType", int.class); mSetType.setAccessible(true);
            }
        }
        fName.set(s, i.name.intern()); fVendor.set(s, i.vendor.intern()); fVersion.setInt(s, 1); fHandle.setInt(s, i.handle); fMax.setFloat(s, i.maxRange);
        fRes.setFloat(s, i.resolution); fMin.setInt(s, i.minDelay); fMaxDelay.setInt(s, i.maxDelay); fFlags.setInt(s, i.flags); fPerm.set(s, "");
        if (!(Boolean) mSetType.invoke(s, i.type)) fStringType.set(s, "");
        return true;
    }

    static long open(String pkg) {
        IBinder s = service();
        if (s == null) return 0;
        Queue q = new Queue();
        Parcel d = Parcel.obtain(s), r = Parcel.obtain(s);
        try {
            d.writeString(pkg); d.writeStrongBinder(TOKEN);
            s.transact(Sensors.OPEN, d, r, 0);
            q.conn = r.readStrongBinder(); q.fd = r.readFileDescriptor();
            // the fd the parcel carried keeps the socket's O_NONBLOCK (a file status flag), not its FD_CLOEXEC
        } catch (android.os.RemoteException e) { return 0; }
        finally { d.recycle(); r.recycle(); }
        long id = ids.incrementAndGet();
        QUEUES.put(id, q);
        return id;
    }

    /** nativeInitBaseEventQueue: the queue's events are read on its Looper's thread. */
    static long init(WeakReference<?> java, MessageQueue mq, String pkg) throws ReflectiveOperationException {
        synchronized (SensorClient.class) {
            if (mSensorEvent == null) {
                Class<?> c = Class.forName("android.hardware.SystemSensorManager$BaseEventQueue");
                mFlush = c.getDeclaredMethod("dispatchFlushCompleteEvent", int.class); mFlush.setAccessible(true);
                mSensorEvent = c.getDeclaredMethod("dispatchSensorEvent", int.class, float[].class, int.class, long.class); mSensorEvent.setAccessible(true);
            }
        }
        long id = open(pkg);
        if (id == 0) throw new RuntimeException("Cannot construct native SensorEventQueue.");
        Queue q = QUEUES.get(id);
        q.java = java; q.mq = mq;
        mq.addOnFileDescriptorEventListener(q.fd.getFileDescriptor(), MessageQueue.OnFileDescriptorEventListener.EVENT_INPUT, (f, ev) -> {
            read(q, f);
            return QUEUES.containsKey(id) ? MessageQueue.OnFileDescriptorEventListener.EVENT_INPUT : 0;
        });
        return id;
    }
    static void read(Queue q, FileDescriptor f) {
        byte[] a = new byte[Sensors.EVENT_SIZE];
        float[] v = new float[16];
        while (f.valid()) {
            try { if (Os.read(f, a, 0, a.length) != a.length) return; }
            catch (ErrnoException | java.io.InterruptedIOException e) { return; }   // EAGAIN: all read
            Object java = q.java.get();
            if (java == null) return;
            ByteBuffer b = ByteBuffer.wrap(a).order(ByteOrder.nativeOrder());
            int handle = b.getInt(4), type = b.getInt(8);
            try {
                if (type == 0) { mFlush.invoke(java, b.getInt(28)); continue; }
                for (int i = 0; i < 16; i++) v[i] = b.getFloat(24 + 4 * i);
                boolean vector = type == Sensor.TYPE_ACCELEROMETER || type == Sensor.TYPE_GYROSCOPE || type == Sensor.TYPE_MAGNETIC_FIELD;
                mSensorEvent.invoke(java, handle, v, vector ? b.get(36) : 3, b.getLong(16));
            } catch (java.lang.reflect.InvocationTargetException e) {   // a listener threw: as any exception on this thread
                throw e.getCause() instanceof RuntimeException ? (RuntimeException) e.getCause() : new RuntimeException(e.getCause());
            } catch (ReflectiveOperationException e) { throw new RuntimeException(e); }
        }
    }

    static int transact(long id, int code, int a, int b) {
        Queue q = QUEUES.get(id);
        if (q == null) return -22;
        Parcel d = Parcel.obtain(q.conn), r = Parcel.obtain(q.conn);
        try {
            d.writeInt(a); d.writeInt(b);
            q.conn.transact(code, d, r, 0);
            return code == Sensors.CLOSE ? 0 : r.readInt();
        } catch (android.os.RemoteException e) { return -32; }
        finally { d.recycle(); r.recycle(); }
    }
    static int enable(long id, int handle, int us) { return transact(id, Sensors.ENABLE, handle, Math.max(0, us)); }
    static int disable(long id, int handle) { return transact(id, Sensors.ENABLE, handle, -1); }
    static int flush(long id) { return transact(id, Sensors.FLUSH, 0, 0); }
    static void close(long id) {
        transact(id, Sensors.CLOSE, 0, 0);
        Queue q = QUEUES.remove(id);
        if (q == null) return;
        if (q.mq != null) q.mq.removeOnFileDescriptorEventListener(q.fd.getFileDescriptor());
        try { q.fd.close(); } catch (java.io.IOException e) { }
    }

    // ---- the NDK (native/wvndk.c)
    static int ndkFd(long id) { return QUEUES.get(id).fd.getFd(); }
    /** Per sensor: {handle, type, minDelay, flags, resolution as int bits}; names: name, vendor per sensor. */
    static int[] ndkInts() {
        List<Info> l = list();
        int[] r = new int[5 * l.size()];
        int k = 0;
        for (Info i : l) { r[k++] = i.handle; r[k++] = i.type; r[k++] = i.minDelay; r[k++] = i.flags; r[k++] = Float.floatToRawIntBits(i.resolution); }
        return r;
    }
    static String[] ndkNames() {
        List<Info> l = list();
        String[] r = new String[3 * l.size()];
        int k = 0;
        for (Info i : l) {
            Sensor s;
            String t = "";
            try { java.lang.reflect.Constructor<Sensor> c = Sensor.class.getDeclaredConstructor(); c.setAccessible(true); s = c.newInstance(); sensorAt(s, l.indexOf(i)); t = s.getStringType(); }
            catch (ReflectiveOperationException e) { }
            r[k++] = i.name; r[k++] = i.vendor; r[k++] = t;
        }
        return r;
    }
}
