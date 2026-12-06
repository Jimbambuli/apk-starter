package io.github.jimbambuli.ahl.isotest;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Message;
import android.os.Messenger;
import android.os.Process;
import java.io.File;
import java.io.FileOutputStream;

/** The app the isolated processes belong to: a secret file; log lines "ISO ..." (tests/smoke/iso.sh). */
public class Main extends Activity {
    static void log(String s) { System.err.println("ISO " + s); }
    File secret;
    @Override public void onCreate(Bundle s) {
        super.onCreate(s);
        android.widget.TextView v = new android.widget.TextView(this); v.setText("Isolated processes"); setContentView(v);
        try {
            secret = new File(getFilesDir(), "secret");
            try (FileOutputStream o = new FileOutputStream(secret)) { o.write("secret".getBytes()); }
            log("app pid " + Process.myPid() + " uid " + Process.myUid() + " other apk " + new File("/data/app/io.github.jimbambuli.ahl.prov/base.apk").exists()
                + " host " + new File(System.getenv("AHL_REG") + "/io.github.jimbambuli.ahl.prov/base.apk").exists() + "," + new File(System.getenv("AHL_APPS") + "/io.github.jimbambuli.ahl.prov").exists()
                + "," + new File(System.getenv("AHL_RUN") + "/sock").exists() + " packages " + java.util.Arrays.toString(new File("/data/app").list()));
        } catch (java.io.IOException e) { log("FAILED " + e); }
        // two instances of one isolated service (bindIsolatedService), then one with useAppZygote
        bind(new Intent(this, Iso.class), "a", x -> {
            int sib = x;
            bind(new Intent(this, Iso.class), "b", y -> log("instances " + (sib != y ? "two processes" : "FAILED one process")), 1, sib);
        }, 0, 0);
        bind(new Intent(this, IsoZ.class), null, z -> { }, 0, 0);
    }
    interface Then { void run(int pid); }
    void bind(Intent i, String instance, Then then, int what, int sibling) {
        ServiceConnection c = new ServiceConnection() {
            public void onServiceConnected(ComponentName n, IBinder b) {
                Message m = Message.obtain(null, what);
                Bundle d = new Bundle();
                d.putInt("app", Process.myPid()); d.putInt("uid", Process.myUid()); d.putInt("zygote", android.system.Os.getppid()); d.putInt("sibling", sibling);
                d.putString("file", secret.getPath()); d.putString("apk", getPackageCodePath());
                d.putString("run", System.getenv("AHL_RUN")); d.putString("apps", System.getenv("AHL_APPS")); d.putString("reg", System.getenv("AHL_REG")); d.putString("home", "" + System.getenv("HOME"));
                d.putString("xdg", "" + System.getenv("XDG_RUNTIME_DIR")); d.putString("wayland", "" + System.getenv("WAYLAND_DISPLAY"));
                m.setData(d);
                m.replyTo = new Messenger(new Handler(getMainLooper()) {
                    @Override public void handleMessage(Message r) {
                        int pid = r.getData().getInt("pid");
                        String name = i.getComponent().getShortClassName() + (instance == null ? "" : ":" + instance);
                        log(name + " answered from uid " + r.sendingUid + " pid " + pid + " preload " + r.getData().getString("preload"));
                        String o = r.getData().getString("out");
                        if (o != null) { for (String l : o.split("\n")) log("try " + l); log("secret " + secret.length() + " dir " + java.util.Arrays.toString(getFilesDir().list())); log("done"); }
                        then.run(pid);
                    }
                });
                try { new Messenger(b).send(m); } catch (android.os.RemoteException e) { log("FAILED " + e); }
            }
            public void onServiceDisconnected(ComponentName n) { log("disconnected " + n.getShortClassName()); }
        };
        try {
            boolean ok = instance == null ? bindService(i, c, Context.BIND_AUTO_CREATE) : bindIsolatedService(i, Context.BIND_AUTO_CREATE, instance, getMainExecutor(), c);
            if (!ok) log("FAILED bind " + i + " " + instance);
        } catch (RuntimeException e) { log("FAILED bind " + i + " " + instance + ": " + e); }
    }
}
