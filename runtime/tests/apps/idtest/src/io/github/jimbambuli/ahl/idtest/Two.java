package io.github.jimbambuli.ahl.idtest;

import android.app.Service;
import android.content.Intent;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;

/** The app's second process: who calls it, a callback, a descriptor, its session descriptors handed on, its end. */
public class Two extends Service {
    @Override public IBinder onBind(Intent i) {
        return new Binder() {
            @Override protected boolean onTransact(int code, Parcel d, Parcel r, int f) {
                try {
                    switch (code) {
                        case 1:
                            r.writeString("caller uid " + getCallingUid() + " pid " + getCallingPid() + ", own pid " + Process.myPid() + " " + N.describe(Two.this));
                            return true;
                        case 2: {
                            IBinder cb = d.readStrongBinder();
                            Parcel a = Parcel.obtain(), b = Parcel.obtain();
                            cb.transact(1, a, b, 0);
                            r.writeString("callback answered by pid " + b.readInt());
                            a.recycle(); b.recycle();
                            return true;
                        }
                        case 3:
                            try (ParcelFileDescriptor p = d.readFileDescriptor(); FileInputStream in = new FileInputStream(p.getFileDescriptor())) {
                                byte[] b = new byte[64];
                                int n = in.read(b);
                                r.writeString("read " + new String(b, 0, Math.max(n, 0), StandardCharsets.UTF_8));
                            }
                            return true;
                        case 4: {   // its session descriptors to the app's main process (SCM_RIGHTS on an abstract socket)
                            String s = N.sessions();
                            int[] fds = N.fds(s);
                            ParcelFileDescriptor[] keep = new ParcelFileDescriptor[fds.length];
                            FileDescriptor[] send = new FileDescriptor[fds.length];
                            for (int k = 0; k < fds.length; k++) { keep[k] = ParcelFileDescriptor.fromFd(fds[k]); send[k] = keep[k].getFileDescriptor(); }
                            try (LocalSocket l = new LocalSocket()) {
                                l.connect(new LocalSocketAddress(d.readString()));
                                l.setFileDescriptorsForSend(send);
                                l.getOutputStream().write(("pid " + Process.myPid() + " " + s).getBytes(StandardCharsets.UTF_8));
                                l.getOutputStream().flush();
                                Thread.sleep(500);
                            }
                            for (ParcelFileDescriptor p : keep) p.close();
                            r.writeString("sent " + s);
                            return true;
                        }
                        case 9:
                            Process.killProcess(Process.myPid());
                            return true;
                    }
                } catch (Exception e) {
                    r.writeString("FAILED " + e);
                    return true;
                }
                return false;
            }
        };
    }
}
