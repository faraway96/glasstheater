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
                if (mIdle != null && !mTestMode) {
                    updateStandbyInfo();   // 每秒刷时钟/状态行
                }
                if (mIdle != null) {       // V3 诊断:定位指针不显示问题
                    long dN = mPoseN - mPoseNLast;
                    mPoseNLast = mPoseN;
                    android.util.Log.i("GlassService",
                            "dbg pose/s=" + dN + " ptr=(" + (int) mPtrX + "," + (int) mPtrY
                                    + ") on=" + (mStandby != null && mStandby.isPointerOn())
                                    + " conn=" + VrController.isConnected()
                                    + " ang=(" + String.format("%.0f,%.0f,%.0f", mYaw, mPitch, mRoll) + ")"
                                    + " test=" + mTestMode);
                }
            } catch (Throwable ignored) { }
            mHandler.postDelayed(this, 1000);
        }
    };

    /* ---- V3: 待机页手柄交互 ---- */
    private static final int S = 1600;              // 内容逻辑坐标(与 StandbyView 一致)
    private static final float PTR_PER_DEG = 18f;   // 每°像素(yaw/pitch→指针,±44°覆盖全屏)
    /** 方向反转身开关(实测若左右/上下反了,置 1) */
    public static volatile int PTR_INVERT_X = 0;
    public static volatile int PTR_INVERT_Y = 0;

    private StandbyView mStandby;
    private TestPadView mTestPad;
    private boolean mTestMode;
    /** 待机页是否为 VrController 的启动者(hideIdle 时只停自己启的,防误杀播放页连接) */
    private boolean mVrOwned;
    private final int[] mCounts = new int[6];
    private final boolean[] mPressed = new boolean[6];
    private String mVrState = "未启用";
    private float mPtrX = S / 2f, mPtrY = S / 2f;
    private float mYaw, mPitch, mRoll;
    private long mLastPoseMs;
    private long mPoseN, mPoseNLast;   // 诊断:位姿回调计数
    private float mYaw0, mPitch0;      // 指针参考朝向(长按 Home 回正)
    private boolean mWasConn;

    /** 长按 Home(0.6s)= 指针回正:把手柄当前朝向定义为屏幕中心 */
    private final Runnable mRecenterRun = new Runnable() {
        @Override public void run() {
            mYaw0 = mYaw;
            mPitch0 = mPitch;
            pushPose();
            android.util.Log.i("GlassService", "手柄: 指针回正 yaw0=" + (int) mYaw0
                    + " pitch0=" + (int) mPitch0);
        }
    };

    private final VrController.Listener mVrListener = new VrController.Listener() {
        @Override public void onButton(int bit, boolean down) { handleButton(bit, down); }
        @Override public void onPose(float[] q) { handlePose(q); }
        @Override public void onState(String s) {
            mVrState = s;
            boolean c = VrController.isConnected();
            if (c && !mWasConn) {
                mYaw0 = 0; mPitch0 = 0;   // 重连后求解器已重置回正,参考同步归零
            }
            mWasConn = c;
            if (!c && mStandby != null && !mTestMode) {
                mStandby.setPointer(mPtrX, mPtrY, false);   // 断连即隐藏指针
            }
            updateStandbyInfo();
        }
    };

    private static float clampf(float v, float lo, float hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    /** 姿态→内容坐标指针(yaw→x,pitch→y;与 DeskActivity 的 DeskActivity.PTR_PER_DEG 同思路) */
    private void handlePose(float[] q) {
        float x = q[0], y = q[1], z = q[2], w = q[3];
        float fwx = -2f * (x * z + w * y);
        float fwy = -2f * (y * z - w * x);
        float fwz = -(1f - 2f * (x * x + y * y));
        mYaw = (float) Math.toDegrees(Math.atan2(fwx, -fwz));
        mPitch = (float) Math.toDegrees(Math.asin(Math.max(-1f, Math.min(1f, fwy))));
        float ry = 2f * (x * y + w * z);
        mRoll = (float) Math.toDegrees(Math.atan2(ry,
                (float) Math.sqrt(Math.max(1e-6f, 1f - ry * ry))));
        float sx = PTR_INVERT_X != 0 ? -1f : 1f;
        float sy = PTR_INVERT_Y != 0 ? -1f : 1f;
        float dyaw = mYaw - mYaw0;                // 相对参考朝向(±180° 回绕)
        if (dyaw > 180f) dyaw -= 360f;
        if (dyaw < -180f) dyaw += 360f;
        float dpit = mPitch - mPitch0;
        mPtrX = clampf(S / 2f + dyaw * PTR_PER_DEG * sx, 120, S - 120);   // 钳在光学清晰区内
        mPtrY = clampf(S / 2f - dpit * PTR_PER_DEG * sy, 120, S - 120);
        mPoseN++;
        long now = android.os.SystemClock.uptimeMillis();
        if (now - mLastPoseMs < 16) return;   // ~60Hz 节流
        mLastPoseMs = now;
        pushPose();
    }

    private void pushPose() {
        if (mIdle == null) return;
        if (mTestMode && mTestPad != null) {
            mTestPad.update(mPressed, mCounts, mYaw, mPitch, mRoll,
                    mPtrX, mPtrY, VrController.isConnected());
        } else if (mStandby != null) {
            mStandby.setPointer(mPtrX, mPtrY, VrController.isConnected());
        }
    }

    private void handleButton(int bit, boolean down) {
        if (bit < 0 || bit > 5) return;
        mPressed[bit] = down;
        if (bit == 4) {   // Home:长按=指针回正
            if (down) mHandler.postDelayed(mRecenterRun, 600);
            else mHandler.removeCallbacks(mRecenterRun);
        }
        if (!down) return;
        mCounts[bit]++;
        if (mTestMode) {
            if (mTestPad != null) mTestPad.flash(bit);
            if (bit == 5) {                       // 返回键=退出测试页
                exitTest();
            } else if (bit == 0 && mTestPad != null && mTestPad.hitExit(mPtrX, mPtrY)) {
                exitTest();                       // 指针命中「退出测试」+触摸板
            } else {
                pushPose();                       // 立即刷新按下态
            }
        } else {
            if (bit == 0 && mStandby != null && mStandby.hitTest(mPtrX, mPtrY)) {
                mStandby.flashButton();
                enterTest();                      // 指针命中「🧪 测试」+触摸板
            }
        }
    }

    private void enterTest() {
        mTestMode = true;
        if (mStandby != null) mStandby.setVisibility(View.GONE);
        if (mTestPad != null) {
            mTestPad.setVisibility(View.VISIBLE);
            mTestPad.update(mPressed, mCounts, mYaw, mPitch, mRoll,
                    mPtrX, mPtrY, VrController.isConnected());
        }
        android.util.Log.i("GlassService", "手柄: 进入测试页");
    }

    private void exitTest() {
        mTestMode = false;
        if (mTestPad != null) mTestPad.setVisibility(View.GONE);
        if (mStandby != null) {
            mStandby.setVisibility(View.VISIBLE);
            updateStandbyInfo();
            pushPose();
        }
        android.util.Log.i("GlassService", "手柄: 退出测试页");
    }

    private void updateStandbyInfo() {
        if (mStandby == null) return;
        mStandby.setClock(mFmt.format(new Date()));
        boolean c = VrController.isConnected();
        mStandby.setInfo(new String[]{
                "GlassTheater 待机中",
                "🎮 手柄: " + mVrState,
                c ? "指向「🧪 测试」按钮,触摸板确认" : "等待手柄连接…",
                "display " + mGlassId + " · SBS-B"});
    }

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
            FrameLayout root = new FrameLayout(this);
            mStandby = new StandbyView(this);
            mTestPad = new TestPadView(this);
            mTestPad.setVisibility(View.GONE);
            root.addView(mStandby, new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
            root.addView(mTestPad, new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
            p.setContentView(root, new ViewGroup.LayoutParams(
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
            mTestMode = false;
            java.util.Arrays.fill(mCounts, 0);
            java.util.Arrays.fill(mPressed, false);
            mVrOwned = true;
            VrController.start(this, mVrListener);   // 手柄一连,待机页即出指针
            updateStandbyInfo();
        } catch (Throwable t) {
            android.util.Log.e("GlassService", "showIdle 失败", t);
            mIdle = null;
        }
    }

    private void hideIdle() {
        if (mIdle != null) {
            try { mIdle.dismiss(); } catch (Throwable ignored) { }
            mIdle = null;
            mStandby = null;
            mTestPad = null;
            mTestMode = false;
            if (mVrOwned) {
                mVrOwned = false;
                // 播放页接管期间(sPlaying)连接归播放页管,不停
                if (!sPlaying) VrController.stop();
            }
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
