package io.github.jimbambuli.ahl.work;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import androidx.annotation.NonNull;
import androidx.work.ForegroundInfo;
import androidx.work.Worker;
import androidx.work.WorkerParameters;

/** A download as app stores run it: the worker goes into the foreground (SystemForegroundService, startForeground with
 *  type dataSync) with a notification holding a large icon and a big picture (64 KB bitmaps: ashmem blobs in the parcel),
 *  progress and an action. */
public class Fg extends Worker {
    public Fg(@NonNull Context ctx, @NonNull WorkerParameters p) {
        super(ctx, p);
    }

    @NonNull
    @Override
    public Result doWork() {
        Context ctx = getApplicationContext();
        NotificationManager nm = ctx.getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel("dl", "Download", NotificationManager.IMPORTANCE_LOW));
        Bitmap b = Bitmap.createBitmap(128, 128, Bitmap.Config.ARGB_8888);
        b.eraseColor(0xff2196f3);
        PendingIntent pi = PendingIntent.getActivity(ctx, 0, new Intent(ctx, Main.class), PendingIntent.FLAG_IMMUTABLE);
        Notification n = new Notification.Builder(ctx, "dl").setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle("Download").setLargeIcon(b).setStyle(new Notification.BigPictureStyle().bigPicture(b))
                .setProgress(100, 40, false).setOngoing(true)
                .addAction(new Notification.Action.Builder(null, "Cancel", pi).build()).build();
        try {
            nm.notify(8, n);
            System.err.println("WORK notify ok");
        } catch (Throwable e) {
            System.err.println("WORK notify " + e);
        }
        try {
            setForegroundAsync(new ForegroundInfo(7, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)).get();
            System.err.println("WORK foreground ok");
        } catch (Throwable e) {
            System.err.println("WORK foreground " + e);
        }
        return Result.success();
    }
}
