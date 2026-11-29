package probe;

import android.os.Looper;
import android.os.MessageQueue;

import java.io.FileDescriptor;

/** Java side of ALooper_* in native/wvndk.c: fd callbacks on the calling thread's Looper (same Looper as Android's ALooper). */
final class ALooperBridge {
    static native int nCall(long cb, long data, int fd, int events);

    static MessageQueue queue() {
        Looper l = Looper.myLooper();
        return l == null ? null : l.getQueue();
    }

    static FileDescriptor fd(int fd) {
        FileDescriptor f = new FileDescriptor();
        try { FileDescriptor.class.getMethod("setInt$", int.class).invoke(f, fd); }
        catch (ReflectiveOperationException e) { throw new RuntimeException(e); }
        return f;
    }

    // ALOOPER_EVENT_INPUT/OUTPUT/ERROR = 1/2/4 = MessageQueue.OnFileDescriptorEventListener.EVENT_*
    static void add(MessageQueue q, int fd, int events, long cb, long data) {
        if (System.getenv("WLWIN_DEBUG") != null) System.err.println("ALOOPER addFd " + fd + " events=" + events + " thread=" + Thread.currentThread().getName());
        q.addOnFileDescriptorEventListener(fd(fd), events & 7, (f, ev) -> nCall(cb, data, fd, ev) == 1 ? events & 7 : 0);
    }

    static boolean remove(MessageQueue q, int fd) {
        if (System.getenv("WLWIN_DEBUG") != null) System.err.println("ALOOPER removeFd " + fd + " thread=" + Thread.currentThread().getName());
        q.removeOnFileDescriptorEventListener(fd(fd));
        return true;
    }
}
