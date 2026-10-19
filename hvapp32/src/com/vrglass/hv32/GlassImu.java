package com.vrglass.hv32;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.util.Log;

/**
 * 眼镜 IMU 姿态源（12d1:107E，走 Android USB Host API，**免 root**）。
 *
 * 复用产品侧已验证的 {@link ImuReader}：接口选择三级策略 + 激活阶梯（新枚举上 IMU MCU
 * 睡眠，必须发 SET_REPORT 才推流）+ Mahony 姿态解算；激活后 956~1000Hz。
 * 帧格式：60B = ReportID 01 + 59B，[16..27]=accel、[32..43]=gyro、[48..59]=mag。
 *
 * 权限：首次需要 USB 授权弹窗（PendingIntent 广播），授权后自动续跑。
 */
public final class GlassImu {
    private static final String TAG = "HV32-IMU-GLASS";
    private static final String ACT = "com.vrglass.hv32.USB_PERM";

    private final Context mCtx;
    private final ImuReader mReader = new ImuReader();
    private UsbManager mUm;
    private BroadcastReceiver mRx;
    private volatile boolean mRunning;
    private volatile String mStatus = "未启动";

    public GlassImu(Context c) {
        mCtx = c;
    }

    /** 启动（必要时先申请 USB 权限，授权回调里自动续跑）。 */
    public synchronized String start() {
        if (mRunning) {
            return "已在运行";
        }
        mUm = (UsbManager) mCtx.getSystemService(Context.USB_SERVICE);
        if (mUm == null) {
            mStatus = "无 UsbManager";
            return mStatus;
        }
        UsbDevice dev = ImuReader.findDevice(mUm);
        if (dev == null) {
            mStatus = "未找到眼镜 (12d1:107E) —— 请插上眼镜";
            Log.w(TAG, mStatus);
            return mStatus;
        }
        if (!mUm.hasPermission(dev)) {
            askPermission(dev);
            return mStatus;
        }
        return startReader(dev);
    }

    public synchronized void stop() {
        if (mRunning) {
            mReader.stop();
            mRunning = false;
        }
        mStatus = "已停止";
        if (mRx != null) {
            try {
                mCtx.unregisterReceiver(mRx);
            } catch (Throwable ignored) {
            }
            mRx = null;
        }
    }

    public boolean running() {
        return mRunning;
    }

    /** 眼镜当前是否插着（不看运行态，只看 USB 上有没有 12d1:107E）。 */
    public boolean found() {
        try {
            UsbManager um = (UsbManager) mCtx.getSystemService(Context.USB_SERVICE);
            return um != null && ImuReader.findDevice(um) != null;
        } catch (Throwable t) {
            return false;
        }
    }

    public void recenter() {
        if (mRunning) {
            mReader.recenter();
        }
    }

    /** 原始 60B 报文旁路（喂回厂商运行时用）。 */
    public void setRawSink(ImuReader.RawSink s) {
        mReader.setRawSink(s);
    }

    /** 回正后的姿态四元数 (x,y,z,w)；无数据时返回单位四元数。 */
    public void getPose(float[] out4) {
        ImuReader.Stats s = mReader.stats();
        if (!mRunning || s == null || s.frames == 0) {
            out4[0] = 0f;
            out4[1] = 0f;
            out4[2] = 0f;
            out4[3] = 1f;
            return;
        }
        mReader.getPose(out4);
    }

    public String status() {
        ImuReader.Stats s = mReader.stats();
        if (!mRunning || s == null) {
            return mStatus;
        }
        return mStatus + "  " + s.phase + " " + s.hz + "Hz frames=" + s.frames
                + " errs=" + s.errs + " iface=" + s.ifaceDesc;
    }

    private String startReader(UsbDevice dev) {
        try {
            mReader.start(mUm, dev);
            mRunning = true;
            mStatus = "已启动 dev=" + dev.getDeviceName();
            Log.i(TAG, mStatus);
        } catch (Throwable t) {
            mStatus = "启动失败: " + t;
            Log.e(TAG, mStatus);
        }
        return mStatus;
    }

    private void askPermission(UsbDevice dev) {
        if (mRx == null) {
            mRx = new BroadcastReceiver() {
                @Override
                public void onReceive(Context c, Intent i) {
                    boolean ok = i.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false);
                    UsbDevice d = i.getParcelableExtra(UsbManager.EXTRA_DEVICE);
                    if (ok && d != null) {
                        startReader(d);
                    } else {
                        mStatus = "USB 权限被拒";
                        Log.w(TAG, mStatus);
                    }
                }
            };
            IntentFilter f = new IntentFilter(ACT);
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                mCtx.registerReceiver(mRx, f, Context.RECEIVER_NOT_EXPORTED);
            } else {
                mCtx.registerReceiver(mRx, f);
            }
        }
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (android.os.Build.VERSION.SDK_INT >= 31) {
            flags |= PendingIntent.FLAG_MUTABLE;
        }
        PendingIntent pi = PendingIntent.getBroadcast(mCtx, 0,
                new Intent(ACT).setPackage(mCtx.getPackageName()), flags);
        mUm.requestPermission(dev, pi);
        mStatus = "等待 USB 授权弹窗…";
        Log.i(TAG, mStatus);
    }
}
