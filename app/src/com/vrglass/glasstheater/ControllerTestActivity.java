package com.vrglass.glasstheater;

import android.app.Activity;
import android.os.Bundle;
import android.view.View;
import android.widget.Button;
import android.widget.TextView;
import android.widget.Toast;

/**
 * V3: 手机端手柄测试页(与眼镜待机页并存)。
 * 多监听器架构:onCreate addListener / onDestroy removeListener(不调 stop,
 * 不杀眼镜侧连接;仅用户明确点「断开」才 stop)。
 * 内容:5 键沿状态+计数、姿态角、90° 校准迷你向导、轴向预设循环。
 */
public class ControllerTestActivity extends Activity {
    /** 显示顺序(与眼镜测试页一致):Home/返回/音量+/音量−/扳机 */
    private static final int[] ROW_BITS = {4, 5, 3, 2, 0};
    private static final int[] ROW_STATE = {
            R.id.st_home, R.id.st_back, R.id.st_volup, R.id.st_voldn, R.id.st_pad};
    private static final int[] ROW_COUNT = {
            R.id.ct_home, R.id.ct_back, R.id.ct_volup, R.id.ct_voldn, R.id.ct_pad};

    private final int[] mCounts = new int[6];
    private final boolean[] mPressed = new boolean[6];
    private final TextView[] mStateTv = new TextView[5];
    private final TextView[] mCountTv = new TextView[5];

    private TextView mStatus, mTvYaw, mTvPitch, mTvRoll, mGyro, mCalibInfo;
    private TextView mTouch, mTrail, mBatt, mGlFrames;   // mGlFrames: DEV-T1 GL 帧统计行
    private TextView mRawGyro, mRawBias, mRawAccel;
    private final float[] mG3 = new float[3], mB3 = new float[3], mA3 = new float[3];
    private final float[] mT3 = new float[3];
    private Button mConnect, mCalib, mAxis, mPredict, mSmooth;
    /** 预测档位(ms)与平滑三档参数(低/中/高) */
    private static final int[] PREDICT_STEPS = {0, 20, 45, 70};
    private static final String[] SMOOTH_NAMES = {"低(最跟手)", "中", "高(最稳)"};
    private static final float[][] SMOOTH_PARAMS = {
            {0.5f, 0.012f, 1.2f}, {1.0f, 0.007f, 1.0f}, {2.0f, 0.003f, 0.8f}};
    private int mPredictIdx = 2;   // 默认 45ms
    // ARCH-1③: PREDICT_MS 死旋钮已删(倾斜解无积分源,预测无作用,全仓无算法消费者);
    // 按钮保留本地回显状态(初值 0 对齐原字段初值,循环序列/文案逐位一致)。
    private int mPredictMs = 0;
    private int mSmoothIdx = 1;    // 默认 中
    private boolean mStarted;         // 本页视角:控制器是否被要求运行
    private int mCalibStep;           // 0=未开始 1=已记起点待终点
    private float mCalibYaw1;
    private float mYaw, mPitch, mRoll;
    private long mLastUiMs;
    private final java.util.ArrayDeque<String> mTrailQ = new java.util.ArrayDeque<String>();
    private long mLastTouchUiMs;

    private final VrController.Listener mListener = new VrController.Listener() {
        @Override public void onButton(int bit, boolean down) {
            if (bit < 0 || bit > 5) return;
            mPressed[bit] = down;
            if (down) mCounts[bit]++;
            refreshRows();
        }
        @Override public void onPose(float[] q) {
            VrController.getTilt(mT3);
            mYaw = mT3[2];
            mPitch = mT3[0];
            mRoll = mT3[1];
            long now = android.os.SystemClock.uptimeMillis();
            if (now - mLastUiMs < 50) return;   // 文本 20Hz 足够,省电
            mLastUiMs = now;
            mTvYaw.setText(String.format("yaw   %+.1f°", mYaw));
            mTvPitch.setText(String.format("pitch %+.1f°", mPitch));
            mTvRoll.setText(String.format("roll  %+.1f°", mRoll));
            int pct = VrController.getBattery();
            mBatt.setText(pct >= 0 ? "电量: " + pct + "%" : "电量: --");
            VrController.getImuSnapshot(mG3, mB3, mA3);
            float mag = (float) Math.sqrt(mA3[0] * mA3[0] + mA3[1] * mA3[1] + mA3[2] * mA3[2]);
            mRawGyro.setText(String.format("磁力计 raw: %+.0f / %+.0f / %+.0f",
                    mG3[0], mG3[1], mG3[2]));
            mRawBias.setText(String.format("(遗留)零偏: %+.2f / %+.2f / %+.2f",
                    mB3[0], mB3[1], mB3[2]));
            mRawAccel.setText(String.format(
                    "加计 g: %+.2f / %+.2f / %+.2f (模长 %.2f)",
                    mA3[0], mA3[1], mA3[2], mag));
            refreshGlFrames();                       // DEV-T1: 帧统计随 20Hz 文本刷新
        }
        @Override public void onState(String s) {
            boolean c = VrController.isConnected();
            mStatus.setText((c ? "手柄 · " : "") + s);   // DEV-UIR(毯式规则:去 emoji)
            mStatus.setTextColor(c ? 0xFF30D158 : 0xFF8E8E93);   // gt_success / gt_text_tertiary
            refreshConnectBtn();
        }
        @Override public void onTouch(int x, int y, boolean contact) {
            if (contact) {
                mTrailQ.addLast("(" + x + "," + y + ")");
                while (mTrailQ.size() > 16) mTrailQ.pollFirst();
            } else {
                mTrailQ.clear();
            }
            long now = android.os.SystemClock.uptimeMillis();
            if (now - mLastTouchUiMs < 50) return;   // 20Hz 刷文本
            mLastTouchUiMs = now;
            mTouch.setText(String.format("触点: %3d , %3d   %s",
                    x, y, contact ? "●接触" : "○抬起"));
            mTrail.setText("轨迹: " + android.text.TextUtils.join("→", mTrailQ));
        }
    };

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        setContentView(R.layout.activity_controller_test);
        mStatus = (TextView) findViewById(R.id.ctl_status);
        mTvYaw = (TextView) findViewById(R.id.att_yaw);
        mTvPitch = (TextView) findViewById(R.id.att_pitch);
        mTvRoll = (TextView) findViewById(R.id.att_roll);
        mGyro = (TextView) findViewById(R.id.gyro_val);
        mBatt = (TextView) findViewById(R.id.batt_val);
        mRawGyro = (TextView) findViewById(R.id.raw_gyro);
        mRawBias = (TextView) findViewById(R.id.raw_bias);
        mRawAccel = (TextView) findViewById(R.id.raw_accel);
        mGlFrames = (TextView) findViewById(R.id.gl_frames);   // DEV-T1: GL 帧统计(VrGlRenderer 只读查询)
        mCalibInfo = (TextView) findViewById(R.id.calib_info);
        mConnect = (Button) findViewById(R.id.ctl_connect);
        mCalib = (Button) findViewById(R.id.btn_calib);
        mAxis = (Button) findViewById(R.id.btn_axis);
        mPredict = (Button) findViewById(R.id.btn_predict);
        mSmooth = (Button) findViewById(R.id.btn_smooth);
        for (int i = 0; i < 5; i++) {
            mStateTv[i] = (TextView) findViewById(ROW_STATE[i]);
            mCountTv[i] = (TextView) findViewById(ROW_COUNT[i]);
        }

        mConnect.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (mStarted) {
                    VrController.stop();          // 用户明确断开:双端一起停
                    mStarted = false;
                    toast("手柄已断开(眼镜侧指针同时失效)");
                } else {
                    VrController.start(ControllerTestActivity.this, mListener);
                    mStarted = true;
                    toast("手柄连接中…");
                }
                refreshConnectBtn();
            }
        });

        mCalib.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (mCalibStep == 0) {
                    mCalibYaw1 = mYaw;
                    mCalibStep = 1;
                    mCalib.setText("📐 90° 校准:② 转 90° 后记终点");
                    mCalibInfo.setText("已记起点,沿桌边缓慢转 90° 后再按");
                } else {
                    float d = mYaw - mCalibYaw1;
                    if (d > 180f) d -= 360f;
                    if (d < -180f) d += 360f;
                    d = Math.abs(d);
                    mCalibStep = 0;
                    mCalib.setText("📐 90° 校准:① 记起点");
                    if (Math.abs(d - 90f) > 40f) {
                        mCalibInfo.setText("失误:Δ=" + Math.round(d)
                                + "°(需≈90°),未修改量程");
                        toast("校准失误,未计入");
                    } else {
                        float factor = 90f / d;
                        VrController.calibrateGyroScale(factor);
                        mCalibInfo.setText("成功:Δ=" + Math.round(d) + "°,量程 ×"
                                + String.format("%.2f", factor));
                        refreshGyro();
                        toast("量程校准成功,已持久化");
                    }
                }
            }
        });

        mTouch = (TextView) findViewById(R.id.touch_val);
        mTrail = (TextView) findViewById(R.id.touch_trail);
        mTouch.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                // ARCH-1②: 诊断页静默变体(历史无 syncPhoneGaze 副作用,行为保持不回调宿主)
                VrController.setPointerSrcQuiet((VrController.getPointerSrc() + 1) % 3);   // 0/1/2
                VrController.resetAttitude();
                toast("指针源 → " + (VrController.getPointerSrc() == 1 ? "触摸板拖动"
                        : (VrController.getPointerSrc() == 0 ? "倾斜+磁偏航" : "手机陀螺仪")));
            }
        });
        mPredict.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                mPredictIdx = (mPredictIdx + 1) % PREDICT_STEPS.length;
                mPredictMs = PREDICT_STEPS[mPredictIdx];
                mPredict.setText("预测: " + mPredictMs + "ms");
                toast("姿态预测 " + mPredictMs + "ms"
                        + (mPredictMs == 0 ? "(关闭)" : ""));
            }
        });
        mSmooth.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                mSmoothIdx = (mSmoothIdx + 1) % SMOOTH_NAMES.length;
                float[] pp = SMOOTH_PARAMS[mSmoothIdx];
                GlassService.setEuroParams(pp[0], pp[1], pp[2]);
                mSmooth.setText("平滑: " + SMOOTH_NAMES[mSmoothIdx]);
                toast("指针平滑 → " + SMOOTH_NAMES[mSmoothIdx]);
            }
        });
        mAxis.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                VrController.AXIS_PRESET = (VrController.AXIS_PRESET + 1) % 6;
                VrController.resetAttitude();     // 轴向变了,姿态作废重初始化
                refreshAxis();
                toast("轴向预设 → " + VrController.AXIS_PRESET);
            }
        });

        VrController.start(this, mListener);      // 确保连接运行 + 注册本页监听
        mStarted = true;
        refreshRows();
        refreshGyro();
        refreshAxis();
        refreshBatt();
        refreshGlFrames();                           // DEV-T1: 进页先给一次初值
        refreshConnectBtn();
        mPredict.setText("预测: " + mPredictMs + "ms");
        mSmooth.setText("平滑: " + SMOOTH_NAMES[mSmoothIdx]);
    }

    @Override
    protected void onDestroy() {
        VrController.removeListener(mListener);   // 只注销,不 stop(眼镜侧继续用)
        super.onDestroy();
    }

    private void refreshRows() {
        for (int i = 0; i < 5; i++) {
            int bit = ROW_BITS[i];
            boolean lit = mPressed[bit];
            mStateTv[i].setText(lit ? "● 按下" : "○");
            mStateTv[i].setTextColor(lit ? 0xFF30D158 : 0xFF8E8E93);   /* DEV-UIR: 语义色对齐 */
            mCountTv[i].setText("×" + mCounts[bit]);
        }
    }

    private void refreshGyro() {
        mGyro.setText(String.format("量程:%.4f dps/LSB", VrController.GYRO_DPS_PER_LSB));
    }

    private void refreshBatt() {
        int pct = VrController.getBattery();
        mBatt.setText(pct >= 0 ? "电量: " + pct + "%" : "电量: --");
    }

    /** DEV-T1: GL 帧统计一行显示(静态只读查询; VrGlRenderer 计数经方法暴露, 无 public static 可变字段) */
    private void refreshGlFrames() {
        mGlFrames.setText(String.format("GL帧: %d (慢帧>11ms: %d)",
                VrGlRenderer.statFrames(), VrGlRenderer.statSlowFrames()));
    }

    private void refreshAxis() {
        mAxis.setText("轴向: " + VrController.AXIS_PRESET
                + (VrController.AXIS_PRESET == 0 ? "(默认)" : ""));
    }

    private void refreshConnectBtn() {
        mConnect.setText(mStarted ? "断开手柄" : "连接手柄");
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }
}
