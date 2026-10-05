package com.vrglass.glasstheater;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Presentation;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.display.DisplayManager;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.view.Display;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** 眼镜常驻服务: 插入即接管显示待机页(正确 SBS 几何), 拔线即退出 */
public class GlassService extends Service {
    public static volatile boolean sPlaying = false;  // 播放器接管期间为 true
    private static final String CH = "glass";

    private DisplayManager mDm;
    private Presentation mIdle;
    private volatile int mGlassId = -1;
    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private final SimpleDateFormat mFmt = new SimpleDateFormat("HH:mm:ss", Locale.CHINA);

    private final Runnable mReconcile = new Runnable() {
        @Override public void run() {
            try {
                Display glass = findGlass();
                mGlassId = glass != null ? glass.getDisplayId() : -1;
                boolean wantIdle = glass != null && !sPlaying;
                boolean haveIdle = mIdle != null;
                if (wantIdle && !haveIdle) {
                    android.util.Log.i("GlassService", "reconcile: 显示待机页 disp=" + mGlassId);
                    showIdle(glass);
                } else if ((!wantIdle || glass == null) && haveIdle) {
                    android.util.Log.i("GlassService", "reconcile: 收起待机页");
                    hideIdle();
                }
                if (mIdle != null && mSbs != null) {
                    mSbs.setLines(new String[]{
                            "GlassTheater 待机中",
                            mFmt.format(new Date()),
                            "在手机上选择内容播放",
                            "display " + mGlassId + " · SBS-B"});
                }
            } catch (Throwable ignored) { }
            mHandler.postDelayed(this, 1000);
        }
    };

    private SbsTestView mSbs;

    private final BroadcastReceiver mDetach = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            UsbDevice d = (UsbDevice) i.getParcelableExtra(UsbManager.EXTRA_DEVICE);
            if (d != null && d.getVendorId() == 0x12d1) {
                hideIdle();
                stopSelf();
            }
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        mDm = (DisplayManager) getSystemService(DISPLAY_SERVICE);
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        nm.createNotificationChannel(new NotificationChannel(CH, "眼镜服务",
                NotificationManager.IMPORTANCE_MIN));
        Notification n = new Notification.Builder(this, CH)
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle("GlassTheater")
                .setContentText("眼镜服务运行中")
                .setOngoing(true)
                .build();
        if (Build.VERSION.SDK_INT >= 29)
            startForeground(1, n, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
        else
            startForeground(1, n);
        registerReceiver(mDetach, new IntentFilter(UsbManager.ACTION_USB_DEVICE_DETACHED));
        mHandler.post(mReconcile);
    }

    @Override
    public int onStartCommand(Intent i, int f, int id) { return START_STICKY; }

    private Display findGlass() {
        for (Display d : mDm.getDisplays()) {
            if (d.getDisplayId() == Display.DEFAULT_DISPLAY) continue;
            String nm = d.getName();
            if (nm == null) continue;
            String u = nm.toUpperCase();
            if (u.contains("HUAWEI") || u.contains("AV03") || u.contains("CV10")) return d;
        }
        return null;
    }

    private void showIdle(Display glass) {
        try {
            Presentation p = new Presentation(this, glass);
            mSbs = new SbsTestView(this);
            mSbs.setMode(2);  // SBS-B 实测正确几何
            p.setContentView(mSbs, new ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            p.getWindow().setLayout(ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT);
            p.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            if (Build.VERSION.SDK_INT >= 28) {
                try {
                    p.getWindow().getAttributes().layoutInDisplayCutoutMode =
                            WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
                } catch (Throwable ignored) { }
            }
            p.getWindow().getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_FULLSCREEN);
            p.show();
            mIdle = p;
        } catch (Throwable t) {
            android.util.Log.e("GlassService", "showIdle 失败", t);
            mIdle = null;
        }
    }

    private void hideIdle() {
        if (mIdle != null) {
            try { mIdle.dismiss(); } catch (Throwable ignored) { }
            mIdle = null;
            mSbs = null;
        }
    }

    public static void start(Context c) {
        try {
            Intent i = new Intent(c, GlassService.class);
            if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i);
            else c.startService(i);
        } catch (Throwable ignored) {
            /* 后台启动受限时静默;前台再试 */
        }
    }

    @Override
    public IBinder onBind(Intent i) { return null; }

    @Override
    public void onDestroy() {
        mHandler.removeCallbacks(mReconcile);
        unregisterReceiver(mDetach);
        hideIdle();
        super.onDestroy();
    }
}
