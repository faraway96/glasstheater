package com.vrglass.glasstheater;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import java.util.concurrent.CountDownLatch;
import android.os.IBinder;

/** Android 14+ 要求: MediaProjection 必须持有 mediaProjection 类型前台服务 */
public class MirrorService extends Service {
    public static final CountDownLatch READY = new CountDownLatch(1);
    private static final String CH = "mirror";

    @Override
    public void onCreate() {
        super.onCreate();
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        nm.createNotificationChannel(new NotificationChannel(CH, "屏幕投眼镜",
                NotificationManager.IMPORTANCE_MIN));
        Notification n = new Notification.Builder(this, CH)
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle("GlassTheater 镜像")
                .setContentText("正在投放手机画面到眼镜")
                .setOngoing(true)
                .build();
        if (Build.VERSION.SDK_INT >= 29)
            startForeground(2, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        else
            startForeground(2, n);
        READY.countDown();
    }

    public static void start(Context c) {
        try {
            c.startForegroundService(new Intent(c, MirrorService.class));
        } catch (Throwable ignored) { }
    }

    @Override
    public IBinder onBind(Intent i) { return null; }
}
