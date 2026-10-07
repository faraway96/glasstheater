package com.vrglass.glasstheater;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.widget.Button;
import android.widget.TextView;
import android.widget.Toast;

/**
 * V2 IMU 调试屏:验证 12d1:107E 接口1.3 免激活推流(956Hz)、帧解析、
 * Mahony 姿态、回正与镜像开关。手机屏直接看数据,眼镜无需参与。
 */
public class ImuTestActivity extends Activity {
    private static final String ACT_USB_PERM = "com.vrglass.glasstheater.USB_PERM";

    private ImuReader mImu;
    private TextView mStatus, mData;
    private Button mBtn, mBtnMirror;
    private final Handler mHandler = new Handler(Looper.getMainLooper());

    private final BroadcastReceiver mUsbPerm = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            UsbDevice d = (UsbDevice) i.getParcelableExtra(UsbManager.EXTRA_DEVICE);
            boolean ok = i.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false);
            if (ok && d != null) startImu();
            else toast("USB 权限被拒");
        }
    };

    private final Runnable mTick = new Runnable() {
        @Override public void run() {
            if (mImu != null) {
                ImuReader.Stats s = mImu.stats();
                float[] e = new float[3];
                mImu.getEulerDeg(e);
                mStatus.setText(String.format("%s\n%s | %dHz | 帧=%d 错=%d",
                        s.running ? "● 读流中" : "○ 已停止",
                        s.running ? s.ifaceDesc : s.phase, s.hz, s.frames, s.errs));
                mData.setText(String.format(
                        "accel[g]  %+.3f %+.3f %+.3f  |a|=%.3f\n"
                                + "gyro[r/s] %+.4f %+.4f %+.4f\n"
                                + "mag[µT]   %+.1f %+.1f %+.1f  |m|=%.1f\n"
                                + "姿态 yaw=%+.1f° pitch=%+.1f° roll=%+.1f°",
                        s.ax, s.ay, s.az, (float) Math.sqrt(s.ax * s.ax + s.ay * s.ay + s.az * s.az),
                        s.gx, s.gy, s.gz,
                        s.mx, s.my, s.mz, (float) Math.sqrt(s.mx * s.mx + s.my * s.my + s.mz * s.mz),
                        e[0], e[1], e[2]));
            } else {
                UsbDevice d = ImuReader.findDevice(
                        (UsbManager) getSystemService(USB_SERVICE));
                mStatus.setText(d == null
                        ? "○ 未发现 12d1:107E(眼镜没插/DP 未点亮?)"
                        : "○ 发现 " + d.getDeviceName() + " 12d1:" 
                            + Integer.toHexString(d.getProductId()).toUpperCase()
                            + ",点「开始读取」");
                mData.setText("-");
            }
            mHandler.postDelayed(this, 200);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_imu_test);
        mStatus = (TextView) findViewById(R.id.imustatus);
        mData = (TextView) findViewById(R.id.imudata);
        mBtn = (Button) findViewById(R.id.btnimu);
        mBtnMirror = (Button) findViewById(R.id.btnmirror);

        mBtn.setOnClickListener(new android.view.View.OnClickListener() {
            @Override public void onClick(android.view.View v) {
                if (mImu != null) {
                    mImu.stop();
                    mImu = null;
                    mBtn.setText("开始读取");
                    return;
                }
                UsbManager um = (UsbManager) getSystemService(USB_SERVICE);
                UsbDevice d = ImuReader.findDevice(um);
                if (d == null) {
                    toast("未发现 12d1:107E");
                    return;
                }
                if (!um.hasPermission(d)) {
                    try {
                        Intent pi = new Intent(ACT_USB_PERM).setPackage(getPackageName());
                        um.requestPermission(d, PendingIntent.getBroadcast(
                                ImuTestActivity.this, 1, pi, PendingIntent.FLAG_MUTABLE));
                    } catch (Exception e) {
                        toast("权限请求失败: " + e);
                    }
                    return;
                }
                startImu();
            }
        });
        findViewById(R.id.btnrecenter).setOnClickListener(new android.view.View.OnClickListener() {
            @Override public void onClick(android.view.View v) {
                if (mImu != null) { mImu.recenter(); toast("已回正"); }
            }
        });
        mBtnMirror.setOnClickListener(new android.view.View.OnClickListener() {
            @Override public void onClick(android.view.View v) {
                AttitudeSolver.MIRROR = AttitudeSolver.MIRROR == 0 ? 1 : 0;
                mBtnMirror.setText("镜像:" + (AttitudeSolver.MIRROR != 0 ? "开" : "关"));
            }
        });

        registerReceiver(mUsbPerm, new IntentFilter(ACT_USB_PERM));
        mHandler.post(mTick);
    }

    private void startImu() {
        UsbManager um = (UsbManager) getSystemService(USB_SERVICE);
        UsbDevice d = ImuReader.findDevice(um);
        if (d == null || !um.hasPermission(d)) return;
        mImu = new ImuReader();
        mImu.setListener(new ImuReader.Listener() {
            @Override public void onImuEvent(String what) { toast("IMU: " + what); }
        }, new Handler(Looper.getMainLooper()));
        mImu.start(um, d);
        mBtn.setText("停止");
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        mHandler.removeCallbacks(mTick);
        unregisterReceiver(mUsbPerm);
        if (mImu != null) {
            mImu.stop();
            mImu = null;
        }
    }
}
