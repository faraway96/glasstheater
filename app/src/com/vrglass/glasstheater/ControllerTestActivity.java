package com.vrglass.glasstheater;

import android.app.Activity;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.os.Bundle;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import android.widget.ViewFlipper;

/**
 * V3: 手机端手柄测试页(与眼镜待机页并存)。
 * 多监听器架构:onCreate addListener / onDestroy removeListener(不调 stop,
 * 不杀眼镜侧连接;仅用户明确点「断开」才 stop)。
 * 内容:5 键沿状态+计数、姿态角、90° 校准迷你向导、轴向预设循环。
 * V3-PAD(DES-05 §5): 参数化三分区——真柄·3DoF(原内容平移,逻辑零改动)/
 * 模拟·触摸(触摸回显+命中测试格+快滑/确认判定回显)/ 模拟·指针(陀螺仪十字随动+
 * 灵敏度三档+回正/确认回执)。任一类型不看眼镜即可自检;默认落当前选择器类型分区。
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

    /* ---- V3-PAD(DES-05 §5): 参数化三分区状态(私有实例字段,零静态新增) ---- */
    private ViewFlipper mFlipper;
    private final Button[] mSegBtns = new Button[3];
    private PadEchoView mPadEcho;                 // 模拟·触摸:回显+命中测试格
    private TextView mPadCoords, mPadGesture;
    private int mPadTaps, mPadSwipes, mPadConfirms;
    private final boolean[] mCellHit = new boolean[3];
    private final int[] mCellCount = new int[3];
    private GazeBoxView mGazeBox;                 // 模拟·指针:十字随动
    private TextView mGazeVal;
    private Button mSensBtn;
    private int mSensIdx;
    private int mGazeConfirms;
    private PhoneGazeSource mGaze;                // 本地回显源(与眼镜端服务源互不影响)
    private float mGazeYaw, mGazePitch;

    /** 手势/状态回显宿主(只观察;dispatch 同时直喂服务,虚拟类型生效时=链路等价验证) */
    private final VirtualPadSource.Host mPadHost = new VirtualPadSource.Host() {
        @Override public void onTouch(int x, int y, boolean contact) {
            mPadCoords.post(new Runnable() { @Override public void run() { refreshPadText(); } });
        }
        @Override public void onButton(int bit, boolean down) {
            if (bit == 1 && down) {
                mPadConfirms++;
                mPadCoords.post(new Runnable() { @Override public void run() { refreshPadText(); } });
            }
        }
        @Override public void onState(String s) { }
        @Override public void onGesture(String desc) {
            if (desc != null && desc.startsWith("轻点")) mPadTaps++;
            if (desc != null && desc.startsWith("快滑")) mPadSwipes++;
            mPadGesture.setText("手势: " + desc + " · 轻点 " + mPadTaps
                    + " · 快滑 " + mPadSwipes + " · 确认沿 " + mPadConfirms);
        }
    };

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
                // V3-PAD 6-2: 诊断临时切换,正式以手机 App 选择器为准(文案标注)
                VrController.setPointerSrcQuiet((VrController.getPointerSrc() + 1) % 3);   // 0/1/2
                VrController.resetAttitude();
                toast("指针源 → " + (VrController.getPointerSrc() == 1 ? "触摸板拖动"
                        : (VrController.getPointerSrc() == 0 ? "倾斜+磁偏航" : "手机陀螺仪"))
                        + "(诊断用,正式以 App 选择器为准)");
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
        setupPadZones();   // V3-PAD §5: 三分区构建+默认落当前选择器类型
    }

    @Override
    protected void onDestroy() {
        VrController.removeListener(mListener);   // 只注销,不 stop(眼镜侧继续用)
        VirtualPadSource.get().detach(mPadHost);  // V3-PAD: 回显宿主注销
        if (mGaze != null) { mGaze.stop(); mGaze = null; }   // 本地陀螺仪源停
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

    /* ==================== V3-PAD(DES-05 §5): 参数化三分区 ==================== */

    /** 分段切换+两块模拟分区构建(原生控件;默认落当前选择器类型分区) */
    private void setupPadZones() {
        mFlipper = (ViewFlipper) findViewById(R.id.ctl_flipper);
        mSegBtns[0] = (Button) findViewById(R.id.seg_real);
        mSegBtns[1] = (Button) findViewById(R.id.seg_touch);
        mSegBtns[2] = (Button) findViewById(R.id.seg_gaze);
        View.OnClickListener seg = new View.OnClickListener() {
            @Override public void onClick(View v) {
                showSeg(v.getId() == R.id.seg_touch ? 1
                        : (v.getId() == R.id.seg_gaze ? 2 : 0));
            }
        };
        mSegBtns[0].setOnClickListener(seg);
        mSegBtns[1].setOnClickListener(seg);
        mSegBtns[2].setOnClickListener(seg);
        mFlipper.addView(buildTouchPage(), addLp());
        mFlipper.addView(buildGazePage(), addLp());
        String t = ConfigStore.getCtrlType(this);
        showSeg(ConfigStore.CTRL_T3.equals(t) ? 1 : (ConfigStore.CTRL_T4.equals(t) ? 2 : 0));
        VirtualPadSource.get().attach(mPadHost);   // 手势/确认沿回显(dispatch 同时直喂服务)
    }

    private ViewFlipper.LayoutParams addLp() {
        return new ViewFlipper.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
    }

    private void showSeg(int i) {
        mFlipper.setDisplayedChild(i);
        for (int k = 0; k < 3; k++) {
            boolean sel = k == i;
            mSegBtns[k].setBackgroundResource(
                    sel ? R.drawable.btn_mode_active : R.drawable.btn_secondary);
            mSegBtns[k].setTextColor(getColor(sel ? R.color.gt_accent
                    : R.color.gt_text_primary));
        }
        if (i == 2 && mGaze == null) {             // 陀螺仪分区首入开本地源(onDestroy 停)
            mGaze = new PhoneGazeSource();
            mGaze.start(this, new PhoneGazeSource.Sink() {
                @Override public void onGaze(float[] qDelta, float yawDeg, float pitchDeg) {
                    mGazeBox.post(new Runnable() {
                        @Override public void run() {
                            mGazeYaw = yawDeg;
                            mGazePitch = pitchDeg;
                            mGazeBox.onGaze(mGazeYaw, mGazePitch);
                            mGazeVal.setText(String.format(
                                    "yaw %+.1f°   pitch %+.1f°   确认 %d 次",
                                    mGazeYaw, mGazePitch, mGazeConfirms));
                        }
                    });
                }
            });
        }
    }

    /** 子页1: 模拟·触摸——触摸回显+命中测试格(链路等价验证)+快滑/确认判定回显 */
    private View buildTouchPage() {
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        int p8 = (int) (8 * getResources().getDisplayMetrics().density);
        page.setPadding(p8, p8, p8, p8);
        mPadEcho = new PadEchoView(this);
        page.addView(mPadEcho, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        mPadCoords = new TextView(this);
        mPadCoords.setTypeface(android.graphics.Typeface.MONOSPACE);
        mPadCoords.setTextSize(12);
        mPadCoords.setTextColor(getColor(R.color.gt_text_secondary));
        mPadCoords.setPadding(0, p8, 0, 0);
        page.addView(mPadCoords, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        mPadGesture = new TextView(this);
        mPadGesture.setTypeface(android.graphics.Typeface.MONOSPACE);
        mPadGesture.setTextSize(12);
        mPadGesture.setTextColor(getColor(R.color.gt_accent));
        page.addView(mPadGesture, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        TextView hint = new TextView(this);
        hint.setText("提示:命中格=链路等价验证(同阈值/同刻度);类型选「模拟·触摸」时"
                + "滑动同时驱动眼镜指针。");
        hint.setTextSize(11);
        hint.setTextColor(getColor(R.color.gt_text_tertiary));
        page.addView(hint, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        refreshPadText();
        return page;
    }

    private void refreshPadText() {
        VirtualPadSource vp = VirtualPadSource.get();
        mPadCoords.setText(String.format("归一触点 (%d,%d)/255 · 内容 (%d,%d)/1600"
                        + " · 命中格 %d/%d/%d",
                vp.lastX255(), vp.lastY255(),
                Math.round(vp.lastX255() / 255f * VirtualPadSource.S),
                Math.round(vp.lastY255() / 255f * VirtualPadSource.S),
                mCellCount[0], mCellCount[1], mCellCount[2]));
    }

    /** 子页2: 模拟·指针——陀螺仪视图+灵敏度三档+回正+确认回执(§4.4) */
    private View buildGazePage() {
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        int p8 = (int) (8 * getResources().getDisplayMetrics().density);
        page.setPadding(p8, p8, p8, p8);
        mGazeBox = new GazeBoxView(this);
        page.addView(mGazeBox, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        mGazeVal = new TextView(this);
        mGazeVal.setTypeface(android.graphics.Typeface.MONOSPACE);
        mGazeVal.setTextSize(13);
        mGazeVal.setTextColor(getColor(R.color.gt_text_secondary));
        mGazeVal.setPadding(0, p8, 0, 0);
        mGazeVal.setText("yaw +0.0°   pitch +0.0°   确认 0 次");
        page.addView(mGazeVal, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        mSensIdx = ConfigStore.getGazeSensIdx(this);
        mSensBtn = gazeBtn(row, "灵敏度:" + sensName(mSensIdx), new View.OnClickListener() {
            @Override public void onClick(View v) {
                mSensIdx = (mSensIdx + 1) % 5;   // DEV-AXIS: 阿西西速度预设 5 档(替代旧 3 档)
                ConfigStore.putGazeSensIdx(ControllerTestActivity.this, mSensIdx);
                GlassService.notifyGazeSens(ControllerTestActivity.this);   // 服务端系数同步
                mSensBtn.setText("灵敏度:" + sensName(mSensIdx));
                toast("指针灵敏度 → " + sensName(mSensIdx));
            }
        });
        gazeBtn(row, "回正", new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (mGaze != null) mGaze.recenter();
                GlassService.notifyPhoneRecenter(ControllerTestActivity.this);
                toast("已回正记参考");
            }
        });
        gazeBtn(row, "确认", new View.OnClickListener() {
            @Override public void onClick(View v) {
                mGazeConfirms++;
                GlassService.notifyPhoneConfirm(ControllerTestActivity.this);  // phoneconfirm 链路验证
                if (mGazeVal != null) mGazeVal.setText(String.format(
                        "yaw %+.1f°   pitch %+.1f°   确认 %d 次",
                        mGazeYaw, mGazePitch, mGazeConfirms));
            }
        });
        page.addView(row, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        TextView hint = new TextView(this);
        hint.setText("灵敏度三档手机端/眼镜端同步生效;确认走 phoneconfirm 同一链路"
                + "(桌面射线/待机页命中)。");
        hint.setTextSize(11);
        hint.setTextColor(getColor(R.color.gt_text_tertiary));
        page.addView(hint, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return page;
    }

    private String sensName(int i) {
        return ConfigStore.gazeSensName(i);   // DEV-AXIS: 5 档命名与 GlassService toast 单源
    }

    private Button gazeBtn(LinearLayout row, String label, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextSize(14);
        b.setTextColor(getColor(R.color.gt_text_primary));
        b.setBackgroundResource(R.drawable.btn_secondary);
        b.setOnClickListener(l);
        row.addView(b, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        return b;
    }

    /** 命中测试格几何(面板比例;三格互不重叠) */
    private static final android.graphics.RectF[] HIT_CELLS = {
            new android.graphics.RectF(0.06f, 0.10f, 0.30f, 0.40f),
            new android.graphics.RectF(0.40f, 0.34f, 0.64f, 0.64f),
            new android.graphics.RectF(0.70f, 0.10f, 0.94f, 0.40f)};

    /** 模拟·触摸回显视图(自绘 Canvas,TestPadView 思路;触摸直喂 VirtualPadSource) */
    private final class PadEchoView extends View {
        private final Paint mBorder = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mCell = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mCellTxt = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mDot = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mLine = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final java.util.ArrayDeque<float[]> mTrail = new java.util.ArrayDeque<float[]>();
        private float mDownFx, mDownFy;
        private boolean mDown;

        PadEchoView(android.content.Context c) {
            super(c);
            mBorder.setStyle(Paint.Style.STROKE);
            mBorder.setStrokeWidth(getResources().getDisplayMetrics().density);
            mBorder.setColor(0xFF48484A);
            mCellTxt.setTextAlign(Paint.Align.CENTER);
            mCellTxt.setColor(0xFFEEEEEE);
            mCellTxt.setTextSize(14 * getResources().getDisplayMetrics().density);
            mDot.setColor(getColor(R.color.gt_accent));
            mLine.setColor(0x40FFFFFF);
            mLine.setStrokeWidth(2f);
        }

        @Override protected void onDraw(Canvas c) {
            c.drawColor(0xFF101014);
            float w = getWidth(), h = getHeight();
            c.drawRoundRect(4, 4, w - 4, h - 4, 24, 24, mBorder);
            for (int i = 0; i < HIT_CELLS.length; i++) {
                android.graphics.RectF r = HIT_CELLS[i];
                mCell.setStyle(Paint.Style.FILL);
                mCell.setColor(mCellHit[i] ? 0xFF9D3F00 : 0xFF1C1C1E);   // 命中=琥珀
                c.drawRoundRect(r.left * w, r.top * h, r.right * w, r.bottom * h, 16, 16, mCell);
                mCell.setStyle(Paint.Style.STROKE);
                mCell.setStrokeWidth(2f);
                mCell.setColor(getColor(R.color.gt_accent));
                c.drawRoundRect(r.left * w, r.top * h, r.right * w, r.bottom * h, 16, 16, mCell);
                c.drawText("格" + (i + 1) + " ×" + mCellCount[i],
                        r.centerX() * w, r.centerY() * h, mCellTxt);
            }
            synchronized (mTrail) {
                for (float[] p : mTrail) c.drawCircle(p[0] * w, p[1] * h, 5, mDot);
            }
            float cx = w / 2f, cy = h / 2f;
            c.drawLine(cx - 30, cy, cx + 30, cy, mLine);
            c.drawLine(cx, cy - 30, cx, cy + 30, mLine);
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            float fx = e.getX() / Math.max(1f, getWidth());
            float fy = e.getY() / Math.max(1f, getHeight());
            int act = e.getActionMasked();
            if (act == MotionEvent.ACTION_DOWN || act == MotionEvent.ACTION_MOVE) {
                if (act == MotionEvent.ACTION_DOWN) {
                    mDown = true;
                    mDownFx = fx;
                    mDownFy = fy;
                }
                synchronized (mTrail) {
                    mTrail.addLast(new float[]{fx, fy});
                    while (mTrail.size() > 40) mTrail.pollFirst();
                }
                VirtualPadSource.get().dispatchTouch(fx, fy, true);
            } else if (act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_CANCEL) {
                VirtualPadSource.get().dispatchTouch(fx, fy, false);
                // 命中测试:轻点(接触位移<40 内容px,与确认同阈值)落格=琥珀+计数
                float disp = Math.max(Math.abs(fx - mDownFx), Math.abs(fy - mDownFy))
                        * VirtualPadSource.S;
                if (mDown && disp < VirtualPadSource.TAP_MAX_DISP) {
                    for (int i = 0; i < HIT_CELLS.length; i++) {
                        if (HIT_CELLS[i].contains(fx, fy)) {
                            mCellHit[i] = true;
                            mCellCount[i]++;
                            postInvalidateDelayed(450);   // 琥珀保持一瞬
                        }
                    }
                }
                mDown = false;
                synchronized (mTrail) { mTrail.clear(); }
            }
            invalidate();
            return true;
        }
    }

    /** 模拟·指针陀螺仪视图(十字随动;纯回显不接收点击) */
    private final class GazeBoxView extends View {
        private final Paint mCross = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mFaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private volatile float mY, mP;

        GazeBoxView(android.content.Context c) {
            super(c);
            mCross.setColor(getColor(R.color.gt_accent));
            mCross.setStrokeWidth(6f);
            mFaint.setColor(0x30FFFFFF);
            mFaint.setStrokeWidth(2f);
        }

        void onGaze(float yawDeg, float pitchDeg) {
            mY = yawDeg;
            mP = pitchDeg;
            invalidate();
        }

        @Override protected void onDraw(Canvas c) {
            c.drawColor(0xFF0A0A0C);
            float cx = getWidth() / 2f, cy = getHeight() / 2f;
            c.drawLine(cx - 50, cy, cx + 50, cy, mFaint);
            c.drawLine(cx, cy - 50, cx, cy + 50, mFaint);
            float sens = ConfigStore.GAZE_SENS_FACTORS[ConfigStore.getGazeSensIdx(getContext())];
            float px = clampf2(cx + mY * 8f * sens, 30, getWidth() - 30);
            float py = clampf2(cy - mP * 8f * sens, 30, getHeight() - 30);
            c.drawLine(px - 30, py, px + 30, py, mCross);
            c.drawLine(px, py - 30, px, py + 30, mCross);
        }

        private float clampf2(float v, float lo, float hi) {
            return v < lo ? lo : (v > hi ? hi : v);
        }
    }
}
