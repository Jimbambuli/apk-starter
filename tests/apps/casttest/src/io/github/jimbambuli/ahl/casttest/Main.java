package io.github.jimbambuli.ahl.casttest;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;

/**
 * Screen capture test (public SDK): the consent (createScreenCaptureIntent), a foreground service of type mediaProjection,
 * a 400x400 virtual display into an ImageReader; logs the colors at the center and near the top edge of a frame (the desktop's
 * 16:9 picture fits with black above and below), that the token cannot make a second display, and the projection's end.
 * Lines "CAST ..." in the log.
 */
public class Main extends Activity {
    static Main self;
    static void log(String s) { Log.i("casttest", s); System.out.println("CAST " + s); }
    MediaProjectionManager mpm;
    Intent data;
    int code;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        self = this;
        mpm = getSystemService(MediaProjectionManager.class);
        startActivityForResult(mpm.createScreenCaptureIntent(), 7);
    }

    @Override protected void onActivityResult(int req, int code, Intent data) {
        log("result " + req + " " + code + " " + (data != null && data.hasExtra("android.media.projection.extra.EXTRA_MEDIA_PROJECTION")));
        if (code != RESULT_OK) { log("done"); return; }
        this.code = code; this.data = data;
        startForegroundService(new Intent(this, Rec.class));   // then capture() from the service
    }

    void capture() {
        Handler h = new Handler(Looper.getMainLooper());
        MediaProjection mp = mpm.getMediaProjection(code, data);
        mp.registerCallback(new MediaProjection.Callback() {
            @Override public void onStop() { log("stopped"); log("done"); }
        }, h);
        ImageReader r = ImageReader.newInstance(400, 400, PixelFormat.RGBA_8888, 2);
        int[] frames = {0};
        r.setOnImageAvailableListener(ir -> {
            Image i = ir.acquireLatestImage();
            if (i == null) return;
            if (++frames[0] == 5) {
                java.nio.ByteBuffer p = i.getPlanes()[0].getBuffer();
                int stride = i.getPlanes()[0].getRowStride();
                log("frame " + i.getWidth() + "x" + i.getHeight() + " center " + rgb(p, stride, 200, 200) + " top " + rgb(p, stride, 200, 10));
                try { mp.createVirtualDisplay("again", 100, 100, 160, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, null, null, null); log("again created"); }
                catch (SecurityException e) { log("again SecurityException"); }
                h.postDelayed(mp::stop, 200);
            }
            i.close();
        }, h);
        VirtualDisplay vd = mp.createVirtualDisplay("cast", 400, 400, 160, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.getSurface(), null, h);
        log("display " + vd.getDisplay().getDisplayId() + " " + vd.getDisplay().getWidth() + "x" + vd.getDisplay().getHeight());
    }
    static String rgb(java.nio.ByteBuffer p, int stride, int x, int y) {
        int o = y * stride + x * 4;
        return String.format("%02x%02x%02x", p.get(o) & 255, p.get(o + 1) & 255, p.get(o + 2) & 255);
    }

    public static class Rec extends Service {
        @Override public IBinder onBind(Intent i) { return null; }
        @Override public int onStartCommand(Intent i, int f, int id) {
            NotificationManager n = getSystemService(NotificationManager.class);
            n.createNotificationChannel(new NotificationChannel("cast", "Cast", NotificationManager.IMPORTANCE_LOW));
            startForeground(1, new Notification.Builder(this, "cast").setSmallIcon(android.R.drawable.ic_menu_camera).setContentTitle("Cast").build(),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
            log("foreground");
            self.capture();
            return START_NOT_STICKY;
        }
    }
}
