package com.vrglass.hmouse;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Gravity;
import android.graphics.PixelFormat;
import android.view.View;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.widget.FrameLayout;
import android.widget.Toast;

/**
 * APP-MOUSE1: 手柄鼠标无障碍服务——零 root 注入核心。
 *   光标 = TYPE_ACCESSIBILITY_OVERLAY 自绘覆盖层(NOT_TOUCHABLE, 不挡真实触控);
 *   点按/滚动 = dispatchGesture 手势注入; BACK/HOME = performGlobalAction 全局动作。
 * 光标移动合并到 ~60Hz 批量刷新(Handler tick): 输入侧(主线程回调)只写 pending 目标位,
 * tick 统一 apply+重绘——防逐帧 WindowManager/invalidte 洪水(任务书 F1.6 纪律)。
 *
 * 双模式(设置页可切, SharedPreferences 持久化):
 *   0 触摸板模式(v1.1 相对语义, 用户定案参考笔记本触摸板): 拖动=光标增量(满板≈1.6 屏宽,
 *     轻加速≤×2, 接触沿防落点跳变); 轻点(bit1 短脉冲)=左键; 按住触发+滑动=滚动;
 *     返回键=BACK; Home 键=HOME。零姿态依赖。
 *   1 气鼠模式: getTilt 逐帧姿态差(rad)→AirShaper(÷0.34→EMA0.34→死区0.012→限幅±1)
 *     →×半屏×速度档→光标位移; 长按触发 1s=回正; 轻点=左键; 返回/Home 同上。
 *     轴向(v1.1 定稿): X=横滚 roll / Y=俯仰 pitch(加计绝对角零漂移)。
 *     v1.0 的 X=mag yaw 弃用(手柄帧内无陀螺——协议 §15/§16 终审 [8..13]=磁力计;
 *     mag yaw 磁扰漂移实测 +684px/min)。
 *     触发键=bit1(触摸板按压; bit0 扳机本手柄未接线恒 0, 见协议文档 §12.3-1)。
 * 禁 lambda; 无新增 public static 可变字段。
 */
public class MouseAccessibilityService extends AccessibilityService {
    public static final String TAG = "HMouse";

    /* ---- 共享偏好键(设置页/本服务共用; static final 常量不违红线) ---- */
    static final String PREFS = "hmouse";
    static final String KEY_MODE = "mode";          // 0=触摸板 1=气鼠
    static final String KEY_SPEED_IDX = "speedIdx"; // 0..4
    /** 气鼠速度 5 档(任务定案, 同 EXP-07 竞品预设) */
    static final float[] SPEEDS = {0.85f, 0.93f, 1.0f, 1.12f, 1.25f};

    /* ---- 链路常量(标定点集中在此, 手柄实测后可调) ---- */
    private static final float DEG2RAD = (float) Math.PI / 180f;
    private static final long TICK_MS = 16;             // ~60Hz 光标合并刷新
    private static final long SCROLL_GAP_MS = 70;       // 滚动手势最小间隔
    private static final float SCROLL_MIN_PX = 12f;     // 累积滚动低于此不下发(防零碎)
    private static final float SCROLL_MAX_PX = 500f;    // 单次滚动手势行程上限
    private static final long TAP_MAX_MS = 280;         // 触发短按=左键的时长上限
    private static final float TAP_MAX_SLIDE = 20f;     // 轻点允许的 pad 滑动距离
    private static final long RECENTER_HOLD_MS = 1000;  // 气鼠长按触发回正
    /* 触摸板相对模式(用户定案: 参考笔记本触摸板; v1.0 绝对映射已废) */
    private static final float PAD_GAIN = 1.6f;         // 满板行程 ≈ 1.6 屏宽(X/Y 各向同性同增益)
    private static final float PAD_ACCEL_MAX = 2.0f;    // 轻加速上限(快滑省行程, libinput adaptive 简化)
    /* 触摸板方向标定(协议文档未钉死 Y 轴朝向, 手柄实测后如反改常量) */
    private static final boolean PAD_FLIP_X = false;
    private static final boolean PAD_FLIP_Y = false;

    private final Handler mMain = new Handler(Looper.getMainLooper());
    private final Object mPenLock = new Object();   // pending 位/滚动累积的互斥
    private final AirShaper mShaper = new AirShaper();
    private final float[] mTilt3 = new float[3];
    private final float[] mShaped2 = new float[2];

    private WindowManager mWm;
    private FrameLayout mOverlay;
    private CursorView mCursorView;
    private int mCursorHalf = 0;
    private int mScreenW = 1080, mScreenH = 2400;
    private float mCurX, mCurY;          // 已生效光标位(主线程)

    private boolean mTicking;
    private float mPenX, mPenY;          // 待刷新目标位
    private boolean mPenDirty;
    private float mScrollAccum;          // 待下发滚动 px(正=前进/下翻)
    private long mLastScrollAt;

    private int mMode = 0;
    private float mSpeed = 1.0f;
    private int mSpeedIdx = 2;

    /* 气鼠逐帧增量基准(v1.1: X=横滚 roll, Y=俯仰 pitch——手柄帧内无陀螺(协议 §15/§16 终审),
     * v1.0 用 mag yaw 实测磁扰漂移 +684px/min 且转腕行程大, 弃用) */
    private boolean mPrevTiltOk;
    private float mPrevPitch, mPrevRoll;

    /* 触摸板相对模式状态(接触沿后才有增量, 防落点跳变) */
    private boolean mPadContact;

    /* 触发键(bit1)按住会话 */
    private boolean mTrigDown;
    private long mTrigDownAt;
    private float mTrigPadX, mTrigPadY;
    private float mLastPadX = 128f, mLastPadY = 128f;
    private boolean mRecenteredThisHold;

    /* 手势单飞队列(在发手势未完成时, 新手势挂起, 最新待发优先) */
    private boolean mGestureBusy;
    private Runnable mGesturePending;

    /* ---- 手柄事件入口(VrController 多监听之一) ---- */
    private final VrController.Listener mCtrlListener = new VrController.Listener() {
        @Override public void onButton(int bit, boolean down) { handleButton(bit, down); }
        @Override public void onTouch(int x, int y, boolean contact) { handleTouch(x, y, contact); }
        @Override public void onTilt(float pitch, float roll, float yaw) { handleTilt(pitch, roll, yaw); }
        @Override public void onBattery(int pct) {
            Log.i(TAG, "BLE battery=" + pct + "%");
        }
        @Override public void onState(String s) {
            Log.i(TAG, "BLE state: " + s);
        }
    };

    /** 长按触发回正检查(气鼠) */
    private final Runnable mRecenterCheck = new Runnable() {
        @Override public void run() {
            if (mTrigDown && !mRecenteredThisHold && mMode == 1) {
                mRecenteredThisHold = true;
                doRecenter("长按触发1s");
            }
        }
    };

    /* ================= 生命周期 ================= */

    @Override protected void onServiceConnected() {
        super.onServiceConnected();
        mWm = (WindowManager) getSystemService(WINDOW_SERVICE);
        readScreenSize();
        mCurX = mScreenW / 2f;
        mCurY = mScreenH / 2f;
        mPenX = mCurX;
        mPenY = mCurY;
        setupOverlay();
        reloadPrefs();
        VrController.addListener(mCtrlListener);
        Hub.setA11y(this);
        Log.i(TAG, "无障碍服务已连接 overlay=" + (mOverlay != null)
                + " screen=" + mScreenW + "x" + mScreenH);
    }

    @Override public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        // 折叠屏(cover/main)切换屏尺寸, 重建边界
        readScreenSize();
        synchronized (mPenLock) {
            mPenX = clampf(mPenX, 0, mScreenW);
            mPenY = clampf(mPenY, 0, mScreenH);
            mPenDirty = true;
        }
        kickTick();
        Log.i(TAG, "onConfigurationChanged screen=" + mScreenW + "x" + mScreenH);
    }

    @Override public void onInterrupt() {
        // 无 TTS/事件消费, 不需要动作
    }

    @Override public boolean onUnbind(android.content.Intent intent) {
        teardown();
        return super.onUnbind(intent);
    }

    @Override public void onDestroy() {
        teardown();
        super.onDestroy();
    }

    private void teardown() {
        VrController.removeListener(mCtrlListener);
        Hub.setA11y(null);
        if (mWm != null && mOverlay != null) {
            try { mWm.removeView(mOverlay); } catch (Exception ignored) { }
            mOverlay = null;
            mCursorView = null;
        }
        Log.i(TAG, "无障碍服务已断开");
    }

    /** v1.2: 全屏物理边界(含状态/导航栏区)。app 视口(1920x937)会比真实屏
     *  (1920x1200)少底部 263px——用户实测「光标到不了屏幕最下面」即此因。 */
    private void readScreenSize() {
        try {
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                android.graphics.Rect b = mWm.getMaximumWindowMetrics().getBounds();
                if (b.width() > 0) mScreenW = b.width();
                if (b.height() > 0) mScreenH = b.height();
            } else {
                DisplayMetrics dm = getResources().getDisplayMetrics();
                if (dm.widthPixels > 0) mScreenW = dm.widthPixels;
                if (dm.heightPixels > 0) mScreenH = dm.heightPixels;
            }
        } catch (Exception e) {
            DisplayMetrics dm = getResources().getDisplayMetrics();
            mScreenW = dm.widthPixels;
            mScreenH = dm.heightPixels;
        }
        mCursorHalf = (int) (12 * getResources().getDisplayMetrics().density);   // 光标图 24dp
    }

    /* ================= 光标覆盖层 ================= */

    private void setupOverlay() {
        try {
            mOverlay = new FrameLayout(this);
            // v1.2: 显式全屏尺寸(不再 MATCH_PARENT——实测该窗口被放进 app 视口,
            // 显式边界保证光标可达屏幕四角, 原点补偿仍由 getLocationOnScreen 自适应)
            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    mScreenW, mScreenH,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                            | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.TOP | Gravity.LEFT;
            mCursorView = new CursorView(this, mCursorHalf * 2);
            FrameLayout.LayoutParams clp = new FrameLayout.LayoutParams(
                    mCursorHalf * 2, mCursorHalf * 2);
            mOverlay.addView(mCursorView, clp);
            mWm.addView(mOverlay, lp);
            applyCursorPos();
        } catch (Exception e) {
            Log.e(TAG, "overlay 创建失败: " + e);
            mOverlay = null;
        }
    }

    /**
     * 光标绘制 = 逻辑屏幕坐标(mCurX/Y, 即手势注入坐标系) − 覆盖层窗口原点。
     * 实测(SM-F7310 折叠横屏): TYPE_ACCESSIBILITY_OVERLAY 窗口原点不在屏幕 (0,0)
     * (纵向偏移约 +170px, 疑为系统把系统窗口放进 app 视口所致)——不补偿会导致
     * 「箭头画的点 ≠ 手势点的点」。每帧反解窗口原点(getLocationOnScreen 本地遍历, 零 IPC),
     * 折叠展开/旋转变窗口原点自动跟随。
     */
    private void applyCursorPos() {
        if (mCursorView == null) return;
        float winOx = 0f, winOy = 0f;
        try {
            if (mCursorView.isAttachedToWindow()) {
                int[] loc = new int[2];
                mCursorView.getLocationOnScreen(loc);
                winOx = loc[0] - mCursorView.getTranslationX();
                winOy = loc[1] - mCursorView.getTranslationY();
            }
        } catch (Exception ignored) { }
        mCursorView.setCursorXY(mCurX - mCursorHalf - winOx, mCurY - mCursorHalf - winOy);
    }

    /** 光标视图: 经典箭头(白填充+黑描边), 平移定位(硬件加速下 translation 免 invalidate) */
    private static class CursorView extends View {
        private final Paint mFill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mStroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path mArrow = new Path();
        private float mVx, mVy;

        CursorView(android.content.Context c, int sizePx) {
            super(c);
            mFill.setStyle(Paint.Style.FILL);
            mFill.setColor(Color.WHITE);
            mStroke.setStyle(Paint.Style.STROKE);
            mStroke.setColor(Color.BLACK);
            mStroke.setStrokeWidth(Math.max(2f, sizePx / 20f));
            float s = sizePx / 24f;
            mArrow.moveTo(2 * s, 1 * s);
            mArrow.lineTo(2 * s, 17 * s);
            mArrow.lineTo(6.4f * s, 13.2f * s);
            mArrow.lineTo(9.2f * s, 19.6f * s);
            mArrow.lineTo(12f * s, 18.3f * s);
            mArrow.lineTo(9.2f * s, 12f * s);
            mArrow.lineTo(15f * s, 12f * s);
            mArrow.close();
        }

        void setCursorXY(float x, float y) {
            mVx = x;
            mVy = y;
            setTranslationX(x);
            setTranslationY(y);
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            canvas.drawPath(mArrow, mFill);
            canvas.drawPath(mArrow, mStroke);
        }
    }

    /* ================= 光标移动(60Hz 合并) ================= */

    private static float clampf(float v, float lo, float hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    private void requestMoveTo(float x, float y) {
        synchronized (mPenLock) {
            mPenX = clampf(x, 0, mScreenW);
            mPenY = clampf(y, 0, mScreenH);
            mPenDirty = true;
        }
        kickTick();
    }

    private void requestMoveBy(float dx, float dy) {
        synchronized (mPenLock) {
            mPenX = clampf(mPenX + dx, 0, mScreenW);
            mPenY = clampf(mPenY + dy, 0, mScreenH);
            mPenDirty = true;
        }
        kickTick();
    }

    /** 立即生效 pending 位(点按前同步冲刷, 免 16ms 错位) */
    private void flushCursor() {
        synchronized (mPenLock) {
            if (mPenDirty) {
                mPenDirty = false;
                mCurX = mPenX;
                mCurY = mPenY;
            }
        }
        applyCursorPos();
    }

    private final Runnable mTick = new Runnable() {
        @Override public void run() {
            boolean again = false;
            float x, y;
            synchronized (mPenLock) {
                if (mPenDirty) {
                    mPenDirty = false;
                    x = mPenX; y = mPenY;
                    mCurX = x; mCurY = y;
                    again = true;
                }
            }
            if (again) applyCursorPos();
            maybeScroll();
            synchronized (mPenLock) {
                if (mPenDirty) again = true;
            }
            if (again) {
                mMain.postDelayed(mTick, TICK_MS);
            } else {
                mTicking = false;
            }
        }
    };

    private void kickTick() {
        if (!mTicking) {
            mTicking = true;
            mMain.post(mTick);
        }
    }

    /* ================= 模式/速度(设置页写入后回调) ================= */

    /** 重读 SharedPreferences(设置页改模式/速度后调用; onServiceConnected 也调) */
    public void reloadPrefs() {
        SharedPreferences sp = getSharedPreferences(PREFS, MODE_PRIVATE);
        int mode = sp.getInt(KEY_MODE, 0);
        if (mode < 0 || mode > 1) mode = 0;
        int idx = sp.getInt(KEY_SPEED_IDX, 2);
        if (idx < 0 || idx >= SPEEDS.length) idx = 2;
        boolean modeChanged = mode != mMode;
        mMode = mode;
        mSpeedIdx = idx;
        mSpeed = SPEEDS[idx];
        if (modeChanged) {
            mShaper.reset();
            mPrevTiltOk = false;
            synchronized (mPenLock) { mScrollAccum = 0; }
        }
        Log.i(TAG, "prefs: mode=" + (mMode == 0 ? "触摸板" : "气鼠")
                + " speed=" + mSpeed + "x");
    }

    /** 回正(气鼠): 姿态参考+整形链+增量基准全清, 当前握姿=新的「屏幕中心方向」 */
    public void doRecenter(String why) {
        VrController.recenter();
        mShaper.reset();
        mPrevTiltOk = false;
        Log.i(TAG, "回正(" + why + ")");
        try {
            Toast.makeText(this, "光标已回正", Toast.LENGTH_SHORT).show();
        } catch (Exception ignored) { }
    }

    /* ================= 手柄输入处理(主线程) ================= */

    private void handleTouch(int x, int y, boolean contact) {
        if (!contact || (x == 0 && y == 0)) {   // (0,0)=抬手哨兵
            mPadContact = false;                 // 接触会话结束, 下次落点重新基准
            return;
        }
        float px = PAD_FLIP_X ? (255 - x) : x;
        float py = PAD_FLIP_Y ? (255 - y) : y;
        if (mMode == 0) {
            if (mTrigDown) {
                // 按住触发+滑动=滚动(触摸板纵向增量累积)
                float refY = PAD_FLIP_Y ? (255 - mLastPadY) : mLastPadY;
                float delta = (refY - py) * (mScreenH / 255f);
                if (delta != 0f) {
                    synchronized (mPenLock) {
                        mScrollAccum = clampf(mScrollAccum + delta, -SCROLL_MAX_PX * 2,
                                SCROLL_MAX_PX * 2);
                    }
                    kickTick();
                }
            } else if (mPadContact) {
                // 触摸板拖动=光标移动(相对增量, 笔记本触摸板语义——用户定案 v1.1;
                // 落点跳变防护: 仅接触会话内出增量; 轻加速: 快滑增益最高 ×2)
                float dxu = px - (PAD_FLIP_X ? (255 - mLastPadX) : mLastPadX);
                float dyu = py - (PAD_FLIP_Y ? (255 - mLastPadY) : mLastPadY);
                float mag = (float) Math.sqrt(dxu * dxu + dyu * dyu);
                float gain = mScreenW / 255f * PAD_GAIN
                        * (1f + Math.min(PAD_ACCEL_MAX - 1f, mag / 40f));
                requestMoveBy(dxu * gain, dyu * gain);
            }
        }
        // 气鼠模式: 触摸板不参与(v1; 触发点按/长按回正走 handleButton)
        mLastPadX = x;
        mLastPadY = y;
        mPadContact = true;
    }

    private void handleTilt(float pitch, float roll, float yaw) {
        if (mMode != 1) return;   // 触摸板模式零姿态依赖
        if (!mPrevTiltOk) {
            mPrevPitch = pitch;
            mPrevRoll = roll;
            mPrevTiltOk = true;
            return;
        }
        float dPitch = pitch - mPrevPitch;
        float dRoll = roll - mPrevRoll;
        mPrevPitch = pitch;
        mPrevRoll = roll;
        // 轴向(v1.1 定稿, 协议 §15/§16 终审联动): X=横滚 roll(右倾+=光标右, 转腕如旋钮,
        // 加计绝对角零漂移); Y=俯仰 pitch(抬头+=光标上, 屏幕 y 向下取负)。
        // v1.0 的 X=mag yaw 弃用: 磁扰漂移实测 +684px/min, 且 yaw 无陀螺支撑本就不可积分。
        float dRadX = dRoll * DEG2RAD;
        float dRadY = -dPitch * DEG2RAD;
        mShaper.step(dRadX, dRadY, mShaped2);
        float dx = mShaped2[0] * (mScreenW / 2f) * mSpeed;
        float dy = mShaped2[1] * (mScreenH / 2f) * mSpeed;
        if (dx != 0f || dy != 0f) requestMoveBy(dx, dy);
    }

    private void handleButton(int bit, boolean down) {
        long now = SystemClock.uptimeMillis();
        if (bit == 1) {   // 触发键(触摸板按压)
            if (down) {
                mTrigDown = true;
                mTrigDownAt = now;
                mTrigPadX = mLastPadX;
                mTrigPadY = mLastPadY;
                mRecenteredThisHold = false;
                mMain.postDelayed(mRecenterCheck, RECENTER_HOLD_MS);
            } else {
                mTrigDown = false;
                mMain.removeCallbacks(mRecenterCheck);
                long dt = now - mTrigDownAt;
                float slideX = mLastPadX - mTrigPadX;
                float slideY = mLastPadY - mTrigPadY;
                float slide = (float) Math.sqrt(slideX * slideX + slideY * slideY);
                if (!mRecenteredThisHold && dt < TAP_MAX_MS && slide < TAP_MAX_SLIDE) {
                    clickAtCursor("触发轻点 dt=" + dt + "ms slide=" + (int) slide);
                }
                synchronized (mPenLock) { mScrollAccum = 0; }   // 松开丢弃滚动残量
            }
        } else if (bit == 4 && down) {   // Home
            Log.i(TAG, "全局动作 HOME");
            performGlobalAction(GLOBAL_ACTION_HOME);
        } else if (bit == 5 && down) {   // 返回
            Log.i(TAG, "全局动作 BACK");
            performGlobalAction(GLOBAL_ACTION_BACK);
        }
        // bit0 扳机(未接线)/bit2/3 音量: v1 不绑定
    }

    /* ================= 手势注入(单飞队列, 最新待发优先) ================= */

    private GestureDescription strokeDesc(float x0, float y0, float x1, float y1, long durMs) {
        Path p = new Path();
        p.moveTo(x0, y0);
        p.lineTo(x1, y1);
        GestureDescription.Builder b = new GestureDescription.Builder();
        b.addStroke(new GestureDescription.StrokeDescription(p, 0, durMs));
        return b.build();
    }

    private void dispatchQueued(GestureDescription g, String what) {
        if (mOverlay == null) return;
        if (mGestureBusy) {
            // 只保留最新待发(直接覆盖旧待发): 语义=最新输入优先, 防 stale 手势突刺
            mGesturePending = new DispatchLater(g, what);
            return;
        }
        mGestureBusy = true;
        GestureResultCallback cb = new GestureResultCallback() {
            @Override public void onCompleted(GestureDescription gesture) {
                mGestureBusy = false;
                runPending();
            }
            @Override public void onCancelled(GestureDescription gesture) {
                mGestureBusy = false;
                runPending();
            }
        };
        boolean ok = dispatchGesture(g, cb, null);
        Log.i(TAG, "手势下发 " + what + " ok=" + ok);
        if (!ok) {
            mGestureBusy = false;
            runPending();
        }
    }

    /** 挂起的下发任务(匿名内部类需要 final 快照) */
    private class DispatchLater implements Runnable {
        final GestureDescription mG;
        final String mWhat;
        DispatchLater(GestureDescription g, String what) { mG = g; mWhat = what; }
        @Override public void run() { dispatchQueued(mG, mWhat); }
    }

    private void runPending() {
        Runnable p = mGesturePending;
        mGesturePending = null;
        if (p != null) mMain.post(p);
    }

    private void clickAtCursor(String why) {
        flushCursor();
        long dur = 60;
        dispatchQueued(strokeDesc(mCurX, mCurY, mCurX, mCurY, dur),
                "CLICK(" + why + ") @(" + (int) mCurX + "," + (int) mCurY + ")");
    }

    /** 滚动: amount>0=前进(内容下翻, 手指上滑) */
    private void dispatchScroll(float amount) {
        float amt = clampf(amount, -SCROLL_MAX_PX, SCROLL_MAX_PX);
        long dur = (long) clampf(60f + Math.abs(amt) * 0.4f, 60f, 400f);
        dispatchQueued(strokeDesc(mCurX, mCurY, mCurX, mCurY - amt, dur),
                "SCROLL(" + (int) amt + "px) @(" + (int) mCurX + "," + (int) mCurY + ")");
    }

    private void maybeScroll() {
        long now = SystemClock.uptimeMillis();
        float acc;
        synchronized (mPenLock) { acc = mScrollAccum; }
        if (acc == 0f) return;
        if (Math.abs(acc) < SCROLL_MIN_PX) {
            if (now - mLastScrollAt > 400) {
                synchronized (mPenLock) { mScrollAccum = 0; }   // 残量超时丢弃
            }
            return;
        }
        if (mGestureBusy || now - mLastScrollAt < SCROLL_GAP_MS) return;
        mLastScrollAt = now;
        dispatchScroll(acc);
        synchronized (mPenLock) {
            mScrollAccum -= clampf(acc, -SCROLL_MAX_PX, SCROLL_MAX_PX);
        }
    }

    /* ================= 调试广播入口(CmdMouseReceiver 调用, 免手柄自测) ================= */

    /** HMOUSE_MOVE: 相对位移 px(已钳位) */
    public void debugMoveBy(int dx, int dy) {
        Log.i(TAG, "CMD MOVE dx=" + dx + " dy=" + dy);
        requestMoveBy(dx, dy);
    }

    /** HMOUSE_CLICK: x/y>=0 时先绝对定位再点按; -1=点当前光标位 */
    public void debugClickAt(int x, int y) {
        Log.i(TAG, "CMD CLICK @(" + x + "," + y + ")");
        if (x >= 0 && y >= 0) requestMoveTo(x, y);
        clickAtCursor("cmd");
    }

    /** HMOUSE_SCROLL: amount px(正=前进/下翻) */
    public void debugScroll(int amount) {
        Log.i(TAG, "CMD SCROLL " + amount + "px");
        synchronized (mPenLock) {
            mScrollAccum = clampf(amount, -SCROLL_MAX_PX * 2, SCROLL_MAX_PX * 2);
        }
        kickTick();
    }

    /** HMOUSE_STATE: 状态取证(logcat HMouse 标签) */
    public void debugDumpState() {
        Log.i(TAG, "STATE a11y=connected"
                + " cursor=(" + (int) mCurX + "," + (int) mCurY + ")"
                + " screen=" + mScreenW + "x" + mScreenH
                + " mode=" + (mMode == 0 ? "touchpad" : "airmouse")
                + " speed=" + mSpeed + "x"
                + " gestureBusy=" + mGestureBusy
                + " ble=" + (VrController.isConnected() ? "connected" : "down")
                + " battery=" + VrController.getBattery() + "%"
                + " rawFrames=" + VrController.statRawFrames()
                + " frameGaps=" + VrController.statFrameGaps());
    }

    /* ================= 事件(不需要) ================= */

    @Override public void onAccessibilityEvent(AccessibilityEvent event) {
        // canRetrieveWindowContent=false: 不读屏内容, 零隐私面
    }
}
