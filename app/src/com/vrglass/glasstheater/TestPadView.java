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
            {"触摸板", "(保留)", "音量−", "音量+", "Home", "返回"};  // 下标=帧内 bit
    /** 显示顺序:Home / 返回 / 音量+ / 音量− / 触摸板 */
    private static final int[] ROW_BITS = {4, 5, 3, 2, 0};
    private final RectF mExit = new RectF(500, 1300, 1100, 1500);

    private final boolean[] mPressed = new boolean[6];
    private final int[] mCounts = new int[6];
    private final long[] mFlashUntil = new long[6];
    private float mYaw, mPitch, mRoll;
    private float mPtrX = S / 2f, mPtrY = S / 2f;
    private boolean mPtrOn, mPtrInExit;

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
        invalidate();
    }

    /** 按键按下闪烁 */
    public void flash(int bit) {
        if (bit < 0 || bit > 5) return;
        mFlashUntil[bit] = android.os.SystemClock.uptimeMillis() + 350;
        invalidate();
        postInvalidateDelayed(400);
    }

    /** 退出按钮命中测试(内容坐标) */
    public boolean hitExit(float x, float y) { return mExit.contains(x, y); }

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
        c.drawText("指针移动=「滑动」可视化 · 触摸板 x/y 坐标不在 GATT 帧(二阶段 HID,未接入)",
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
        c.drawText(String.format("指针 %d , %d", (int) mPtrX, (int) mPtrY),
                S / 2f, y + 128, mSmall);

        boolean flashExit = now < mFlashUntil[5];
        mBtnP.setStyle(Paint.Style.FILL);
        mBtnP.setColor(flashExit ? 0xFF0A4A2A : (mPtrInExit ? 0xFF0E3320 : 0xFF0A2015));
        c.drawRoundRect(mExit, 36, 36, mBtnP);
        mBtnP.setStyle(Paint.Style.STROKE);
        mBtnP.setStrokeWidth(mPtrInExit || flashExit ? 14f : 6f);
        mBtnP.setColor(flashExit ? 0xFF40FF70 : (mPtrInExit ? 0xFF40FF70 : 0xFF2A6A45));
        c.drawRoundRect(mExit, 36, 36, mBtnP);
        c.drawText("退出测试", S / 2f, mExit.centerY() + 34, mBtnTxt);

        if (mPtrOn) StandbyView.drawCross(c, mPtrX, mPtrY, mPtr, mPtrDot);
    }
}
