package com.vrglass.glasstheater;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.os.IBinder;

/** 眼镜桌面保活前台服务:VD 活跃期间保进程前台优先级(否则 OneUI 以 empty 杀之) */
public class DeskKeepService extends Service {
    private static final String CH = "desk";

    @Override
    public void onCreate() {
        super.onCreate();
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        nm.createNotificationChannel(new NotificationChannel(CH, "眼镜桌面",
                NotificationManager.IMPORTANCE_LOW));
    }

    @Override
    public int onStartCommand(Intent i, int flags, int startId) {
        Notification n = new Notification.Builder(this, CH)
                .setSmallIcon(android.R.drawable.ic_menu_compass)
                .setContentTitle("眼镜桌面运行中")
                .setContentText("虚拟巨幕已接管眼镜屏")
                .setOngoing(true)
                .build();
        startForeground(1, n);
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent i) { return null; }
}
