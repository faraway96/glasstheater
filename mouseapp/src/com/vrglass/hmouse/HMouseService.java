package com.vrglass.hmouse;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

/**
 * APP-MOUSE1: 手柄鼠标前台服务——BLE 连接的生命周期属主(connectedDevice 型通知)。
 * 职责单一: 开/停 VrController(BLE 扫描连接) + 持常驻通知显示连接状态与电量。
 * 数据消费不在此(无障碍服务自注册 VrController 监听), 两组件经单例解耦。
 *
 * 「让位」语义(v1 手动互斥协调): ACTION_YIELD → VrController.stop()(断 BLE、停扫描)
 *  → 停前台+停服务——手柄让还给 GlassTheater。两 APP 手柄连接互斥由用户手动保证,
 *  BLE 层实际可并存 GATT(未验证, 见报告 EXP-06 联动小节), v1 不做系统级抢占检测。
 * 禁 lambda; 无新增 public static 可变字段。
 */
public class HMouseService extends Service {
    public static final String TAG = "HMouse";
    public static final String ACTION_CONNECT = "com.vrglass.hmouse.CONNECT";
    public static final String ACTION_YIELD = "com.vrglass.hmouse.YIELD";
    private static final String CH_ID = "hmouse_status";
    private static final int NOTI_ID = 1;

    private String mLastState = "初始化…";

    private final VrController.Listener mCtrlListener = new VrController.Listener() {
        @Override public void onButton(int bit, boolean down) { }
        @Override public void onTouch(int x, int y, boolean contact) { }
        @Override public void onTilt(float pitch, float roll, float yaw) { }
        @Override public void onBattery(int pct) { updateNoti(null); }
        @Override public void onState(String s) {
            mLastState = s;
            updateNoti(null);
        }
    };

    @Override public void onCreate() {
        super.onCreate();
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null) {
            nm.createNotificationChannel(new NotificationChannel(CH_ID, "手柄鼠标状态",
                    NotificationManager.IMPORTANCE_LOW));
        }
        startFg();
        Log.i(TAG, "前台服务已起");
    }

    private void startFg() {
        Notification n = buildNoti();
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTI_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
            } else {
                startForeground(NOTI_ID, n);
            }
        } catch (Throwable t) {
            // 蓝牙运行时权限未授予时 connectedDevice 型可能被拒: 降级无型声明再试
            Log.w(TAG, "typed startForeground 失败, 降级: " + t);
            try { startForeground(NOTI_ID, buildNoti()); } catch (Throwable ignored) { }
        }
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String a = intent != null ? intent.getAction() : null;
        if (ACTION_YIELD.equals(a)) {
            VrController.stop();
            mLastState = "已让位(手柄还给 GlassTheater)";
            Log.i(TAG, "让位: BLE 已断开, 服务退出");
            stopForeground(true);
            stopSelf();
            return START_NOT_STICKY;
        }
        // 默认/CONNECT: 持有手柄并连接(start 幂等; 重复调用只重触发扫描状态机)
        VrController.start(this, mCtrlListener);
        return START_STICKY;
    }

    @Override public void onDestroy() {
        // 服务退场即释放 BLE(让位/系统回收均覆盖; 与 ACTION_YIELD 幂等)
        VrController.removeListener(mCtrlListener);
        VrController.stop();
        Log.i(TAG, "前台服务已退");
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    private Notification buildNoti() {
        int bat = VrController.getBattery();
        String text = mLastState + (bat >= 0 ? " · 电量 " + bat + "%" : "");
        return new Notification.Builder(this, CH_ID)
                .setSmallIcon(R.drawable.ic_launcher)
                .setContentTitle("手柄鼠标")
                .setContentText(text)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .build();
    }

    private void updateNoti(String state) {
        if (state != null) mLastState = state;
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null) {
            try { nm.notify(NOTI_ID, buildNoti()); } catch (Exception ignored) { }
        }
    }

    /** 启动连接(设置页入口; FGS 必须 startForegroundService) */
    public static void start(Context c) {
        Intent i = new Intent(c, HMouseService.class).setAction(ACTION_CONNECT);
        if (Build.VERSION.SDK_INT >= 26) {
            c.startForegroundService(i);
        } else {
            c.startService(i);
        }
    }

    /** 让位: 断开 BLE 还手柄给 GlassTheater, 并停本服务 */
    public static void yieldToGlassTheater(Context c) {
        c.startService(new Intent(c, HMouseService.class).setAction(ACTION_YIELD));
    }
}
