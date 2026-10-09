package com.vrglass.glasstheater;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.View;

/**
 * 眼镜手柄测试页(V3):5 键按下态+计数、姿态角实时数值、指针十字(=滑动的可视化;
 * 触摸板 x/y 坐标不在 GATT 帧内,属二阶段 HID,本页不显示坐标轨迹并已注明)。
 * SBS-B 几何同 StandbyView:1600x1600 内容逻辑坐标,左右半区 ±90° 旋转。
 * 数据由 GlassService 的 VrController.Listener 推送(update/flash)。
 */
public class TestPadView extends View {
    public static final int S = 1600;
    private static final String[] BTN_NAMES =
            {"扳机", "(保留)", "音量−", "音量+", "Home", "返回"};  // 下标=帧内 bit;bit0 实体=扳机键
    /** 显示顺序:Home / 返回 / 音量+ / 音量− / 扳机 */
    private static final int[] ROW_BITS = {4, 5, 3, 2, 0};
    private final RectF mExit = new RectF(1080, 1250, 1520, 1450);   // 退出测试(右下)
    private final RectF mCalib = new RectF(100, 1250, 580, 1450);    // 量程校准(左下)
    private final RectF mSrc = new RectF(610, 1250, 1050, 1450);     // 指针源切换(下中)
    private final RectF mAxis = new RectF(1180, 60, 1500, 160);      // 轴向预设循环(右上,小)

    private final boolean[] mPressed = new boolean[6];
    private final int[] mCounts = new int[6];
    private final long[] mFlashUntil = new long[6];
    private float mYaw, mPitch, mRoll;
    private float mPtrX = S / 2f, mPtrY = S / 2f;
    private boolean mPtrOn, mPtrInExit, mPtrInCalib, mPtrInSrc, mPtrInAxis, mPtrPressed;
    private int mTouchX, mTouchY;                    // 触点 0..255
    private boolean mTouchOn;                        // 接触状态
    private final java.util.ArrayDeque<String> mTrail = new java.util.ArrayDeque<String>();
    /** 校准向导横幅:0=无 1=第一步 2=第二步 4=失误提示 */
    private int mCalibState;

    private final Paint mTitle = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mHint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mRow = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mState = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mCount = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mAtt = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mSmall = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mBtnP = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mBtnTxt = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mPtr = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mRowBg = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mPtrDot = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mBanner = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mBtnSml = new Paint(Paint.ANTI_ALIAS_FLAG);

    public TestPadView(Context c) {
        super(c);
        mTitle.setTextAlign(Paint.Align.CENTER);
        mTitle.setColor(0xFFFF9D3F);
        mTitle.setFakeBoldText(true);
        mTitle.setTextSize(92);
        mHint.setTextAlign(Paint.Align.CENTER);
        mHint.setColor(0xFF888888);
        mHint.setTextSize(44);
        mRow.setTextAlign(Paint.Align.LEFT);
        mRow.setColor(0xFFEEEEEE);
        mRow.setFakeBoldText(true);
        mRow.setTextSize(72);
        mState.setTextAlign(Paint.Align.CENTER);
        mState.setTextSize(66);
        mCount.setTextAlign(Paint.Align.RIGHT);
        mCount.setColor(0xFF9DB8FF);
        mCount.setTextSize(72);
        mAtt.setTextAlign(Paint.Align.CENTER);
        mAtt.setColor(0xFFFFB35C);
        mAtt.setTextSize(58);
        mSmall.setTextAlign(Paint.Align.CENTER);
        mSmall.setColor(0xFF888888);
        mSmall.setTextSize(44);
        mBtnTxt.setTextAlign(Paint.Align.CENTER);
        mBtnTxt.setColor(0xFFFFFFFF);
        mBtnTxt.setFakeBoldText(true);
        mBtnTxt.setTextSize(96);
        mPtr.setColor(0xFF40FF70);
        mPtr.setStrokeWidth(16f);
        mPtr.setStyle(Paint.Style.STROKE);
        mPtrDot.setColor(0xFF40FF70);
        mPtrDot.setStyle(Paint.Style.FILL);
        mRowBg.setStyle(Paint.Style.FILL);
        mBanner.setTextAlign(Paint.Align.CENTER);
        mBanner.setFakeBoldText(true);
        mBanner.setTextSize(58);
        mBtnSml.setTextAlign(Paint.Align.CENTER);
        mBtnSml.setColor(0xFFCCCCCC);
        mBtnSml.setTextSize(52);
    }

    /** 全量刷新(指针/姿态 60Hz 节流后推送;按键沿立即推送) */
    public void update(boolean[] pressed, int[] counts,
                       float yaw, float pitch, float roll,
                       float px, float py, boolean ptrOn) {
        System.arraycopy(pressed, 0, mPressed, 0, 6);
        System.arraycopy(counts, 0, mCounts, 0, 6);
        mYaw = yaw; mPitch = pitch; mRoll = roll;
        mPtrX = px; mPtrY = py; mPtrOn = ptrOn;
        mPtrInExit = ptrOn && mExit.contains(px, py);
        mPtrInCalib = ptrOn && mCalib.contains(px, py);
        mPtrInSrc = ptrOn && mSrc.contains(px, py);
        mPtrInAxis = ptrOn && mAxis.contains(px, py);
        invalidate();
    }

    /** 触点状态(GlassService 推送):更新轨迹(保留最近 8 点) */
    public void setTouch(int x, int y, boolean on) {
        mTouchX = x; mTouchY = y; mTouchOn = on;
        if (on) {
            mTrail.addLast("(" + x + "," + y + ")");
            while (mTrail.size() > 8) mTrail.pollFirst();
        } else {
            mTrail.clear();
        }
        invalidate();
    }

    /** 指针源按钮命中测试 */
    public boolean hitSrc(float x, float y) { return mSrc.contains(x, y); }

    /** 按下态(触摸接触/扳机按下): 光标三态缩放之 press */
    public void setPtrPressed(boolean pr) {
        if (mPtrPressed != pr) { mPtrPressed = pr; invalidate(); }
    }

    /** 校准向导横幅状态(0=无 1=第一步 2=第二步 4=失误提示) */
    public void setCalib(int state) { mCalibState = state; invalidate(); }

    /** 按键按下闪烁 */
    public void flash(int bit) {
        if (bit < 0 || bit > 5) return;
        mFlashUntil[bit] = android.os.SystemClock.uptimeMillis() + 350;
        invalidate();
        postInvalidateDelayed(400);
    }

    /** 退出按钮命中测试(内容坐标) */
    public boolean hitExit(float x, float y) { return mExit.contains(x, y); }

    /** 量程校准按钮命中测试 */
    public boolean hitCalib(float x, float y) { return mCalib.contains(x, y); }

    /** 轴向预设小按钮命中测试 */
    public boolean hitAxis(float x, float y) { return mAxis.contains(x, y); }

    @Override
    protected void onDraw(Canvas canvas) {
        canvas.drawColor(0xFF000000);
        int w = getWidth(), h = getHeight();
        int half = w / 2;
        float sz = Math.min(half, h) * StandbyView.CONTENT_SCALE;   // 与待机页共用缩放旋钮
        drawHalf(canvas, half / 2f, h / 2f, -90, sz);
        drawHalf(canvas, half + half / 2f, h / 2f, 90, sz);
    }

    private void drawHalf(Canvas c, float cx, float cy, float rot, float size) {
        c.save();
        c.translate(cx, cy);
        c.rotate(rot);
        float k = size / (float) S;
        c.scale(k, k);
        c.translate(-S / 2f, -S / 2f);   // 内容(0..S)中心对准半区中心(同 StandbyView)
        drawContent(c);
        c.restore();
    }

    private void drawContent(Canvas c) {
        long now = android.os.SystemClock.uptimeMillis();
        c.drawText("🧪 手柄测试", S / 2f, 170, mTitle);
        int batt = VrController.getBattery();
        c.drawText(batt >= 0 ? "🔋 " + batt + "%" : "🔋 --%",
                130, 110, mBtnSml);
        c.drawText("触摸板已接入(GATT 触点)· 滑动=拖动指针 · 轻点=确认",
                S / 2f, 248, mHint);

        float y = 356;
        for (int i = 0; i < ROW_BITS.length; i++) {
            int bit = ROW_BITS[i];
            boolean lit = mPressed[bit] || now < mFlashUntil[bit];
            if (lit) {
                mRowBg.setColor(0xFF22303A);
                c.drawRoundRect(140, y - 78, S - 140, y + 26, 24, 24, mRowBg);
            }
            mRow.setColor(lit ? 0xFF40FF70 : 0xFFEEEEEE);
            c.drawText(BTN_NAMES[bit], 220, y, mRow);
            mState.setColor(lit ? 0xFF40FF70 : 0xFF444444);
            c.drawText(lit ? "▼ 按下" : "────", S / 2f + 40, y, mState);
            c.drawText("×" + mCounts[bit], S - 220, y, mCount);
            y += 138;
        }

        c.drawText(String.format("yaw %+.1f°   pitch %+.1f°   roll %+.1f°",
                mYaw, mPitch, mRoll), S / 2f, y + 60, mAtt);
        c.drawText(String.format("指针 %d , %d   量程 %.4f dps/LSB",
                (int) mPtrX, (int) mPtrY, VrController.GYRO_DPS_PER_LSB),
                S / 2f, y + 128, mSmall);
        StringBuilder tr = new StringBuilder();
        for (String pt : mTrail) tr.append(tr.length() == 0 ? "" : "→").append(pt);
        c.drawText(String.format("触点 %3d,%3d %s   轨迹: %s",
                mTouchX, mTouchY, mTouchOn ? "●接触" : "○抬起", tr),
                S / 2f, y + 186, mSmall);

        // 校准向导横幅
        if (mCalibState != 0) {
            mBanner.setColor(mCalibState == 4 ? 0xFFFF5252 : 0xFF40FF70);
            String t = mCalibState == 1 ? "① 把任一条棱对准桌面边角 → 按扳机"
                    : mCalibState == 2 ? "② 沿桌面边缓慢转 90° → 到位按扳机"
                    : "Δ 偏差过大(>40°),未计入 · 再点「📐」重试";
            c.drawText(t, S / 2f, 320, mBanner);
        }

        // 右上小按钮:轴向预设循环(实时生效)
        mBtnP.setStyle(Paint.Style.FILL);
        mBtnP.setColor(mPtrInAxis ? 0xFF203040 : 0xFF101820);
        c.drawRoundRect(mAxis, 20, 20, mBtnP);
        mBtnP.setStyle(Paint.Style.STROKE);
        mBtnP.setStrokeWidth(mPtrInAxis ? 10f : 4f);
        mBtnP.setColor(mPtrInAxis ? 0xFF9DB8FF : 0xFF3A5A7A);
        c.drawRoundRect(mAxis, 20, 20, mBtnP);
        c.drawText("轴向:" + VrController.AXIS_PRESET,
                mAxis.centerX(), mAxis.centerY() + 18, mBtnSml);

        // 底部三按钮:📐量程校准 / 指针源 / 退出测试
        drawBigBtn(c, mCalib, mPtrInCalib, now < mFlashUntil[0],
                "📐 校准", 0xFF2A1030, 0xFF4A2050, 0xFF5A2A6A, 0xFFFF9DE0);
        drawBigBtn(c, mSrc, mPtrInSrc, false,
                VrController.getPointerSrc() == 1 ? "指针:触摸" : "指针:指向",
                0xFF10202A, 0xFF1A3444, 0xFF3A5A7A, 0xFF9DB8FF);
        drawBigBtn(c, mExit, mPtrInExit, now < mFlashUntil[5],
                "退出测试", 0xFF0A2015, 0xFF0E3320, 0xFF2A6A45, 0xFF40FF70);

        if (mPtrOn) {
            boolean hover = mPtrInExit || mPtrInCalib || mPtrInSrc || mPtrInAxis;
            float ps = mPtrPressed ? 0.67f : (hover ? 1.6f : 1f);   // 三态: 按下0.10/悬停0.24/常态0.15
            StandbyView.drawCross(c, mPtrX, mPtrY, mPtr, mPtrDot, ps);
        }
    }

    private void drawBigBtn(Canvas c, RectF r, boolean hot, boolean flash,
                            String label, int fill, int fillHot,
                            int stroke, int strokeHot) {
        mBtnP.setStyle(Paint.Style.FILL);
        mBtnP.setColor(flash ? 0xFF3A3A3A : (hot ? fillHot : fill));
        c.drawRoundRect(r, 36, 36, mBtnP);
        mBtnP.setStyle(Paint.Style.STROKE);
        mBtnP.setStrokeWidth(hot || flash ? 14f : 6f);
        mBtnP.setColor(flash ? strokeHot : (hot ? strokeHot : stroke));
        c.drawRoundRect(r, 36, 36, mBtnP);
        mBtnTxt.setTextSize(72);
        c.drawText(label, r.centerX(), r.centerY() + 26, mBtnTxt);
    }
}
