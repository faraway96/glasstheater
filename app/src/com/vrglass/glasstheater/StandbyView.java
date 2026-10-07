package com.vrglass.glasstheater;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.View;

/**
 * 眼镜待机交互页(V3 手柄版,替代待机场景的 SbsTestView;SbsTestView 本身不动,
 * TestCardActivity 仍在用)。SBS-B 几何与 SbsTestView 一致:内容画在 1600x1600
 * 逻辑坐标,左右半区 ±90° 旋转。指针与命中判定由 GlassService 驱动。
 * 页面元素:标题 + 时钟 + 状态行 + 「🧪 测试」大按钮 + 手柄指针十字。
 */
public class StandbyView extends View {
    public static final int S = 1600;
    /** 测试按钮(内容坐标) */
    private final RectF mBtn = new RectF(480, 1010, 1120, 1290);

    private String mClock = "--:--:--";
    private String[] mInfo = new String[0];
    private float mPtrX = S / 2f, mPtrY = S / 2f;
    private boolean mPtrOn, mPtrInBtn, mPtrPressed;
    private long mFlashUntil;

    private final Paint mTitle = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mBig = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mLine = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mBtnP = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mBtnTxt = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mPtr = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mPtrDot = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mTip = new Paint(Paint.ANTI_ALIAS_FLAG);

    public StandbyView(Context c) {
        super(c);
        mTitle.setTextAlign(Paint.Align.CENTER);
        mTitle.setColor(0xFFFF9D3F);
        mTitle.setFakeBoldText(true);
        mTitle.setTextSize(84);
        mBig.setTextAlign(Paint.Align.CENTER);
        mBig.setColor(0xFFFFFFFF);
        mBig.setFakeBoldText(true);
        mBig.setTextSize(230);
        mLine.setTextAlign(Paint.Align.CENTER);
        mLine.setColor(0xFFBBBBBB);
        mLine.setTextSize(62);
        mBtnTxt.setTextAlign(Paint.Align.CENTER);
        mBtnTxt.setColor(0xFFFFFFFF);
        mBtnTxt.setFakeBoldText(true);
        mBtnTxt.setTextSize(118);
        mPtr.setColor(0xFF40FF70);
        mPtr.setStrokeWidth(16f);
        mPtr.setStyle(Paint.Style.STROKE);
        mPtrDot.setColor(0xFF40FF70);
        mPtrDot.setStyle(Paint.Style.FILL);
        mTip.setTextAlign(Paint.Align.CENTER);
        mTip.setColor(0xFFFFD080);
        mTip.setTextSize(52);
    }

    /** 诊断用:指针当前是否可见 */
    public boolean isPointerOn() { return mPtrOn; }

    public void setClock(String s) { mClock = s; invalidate(); }

    public void setInfo(String[] lines) { mInfo = lines; invalidate(); }

    /** 指针更新(内容坐标);自动算按钮悬停高亮 */
    public void setPointer(float x, float y, boolean on) {
        mPtrX = x; mPtrY = y; mPtrOn = on;
        mPtrInBtn = on && mBtn.contains(x, y);
        invalidate();
    }

    /** 按下态(触摸接触/扳机按下): 光标三态缩放之 press */
    public void setPtrPressed(boolean p) {
        if (mPtrPressed != p) { mPtrPressed = p; invalidate(); }
    }

    /** 触摸板点击命中测试(内容坐标) */
    public boolean hitTest(float x, float y) { return mBtn.contains(x, y); }

    /** 点击成功闪烁 */
    public void flashButton() {
        mFlashUntil = android.os.SystemClock.uptimeMillis() + 350;
        invalidate();
        postInvalidateDelayed(400);
    }

    /** 内容占半屏比例:越小画面显得越远(原 0.96 太近看不全,用户可调) */
    public static volatile float CONTENT_SCALE = 0.72f;

    @Override
    protected void onDraw(Canvas canvas) {
        canvas.drawColor(0xFF000000);
        int w = getWidth(), h = getHeight();
        int half = w / 2;
        float sz = Math.min(half, h) * CONTENT_SCALE;
        drawHalf(canvas, half / 2f, h / 2f, -90, sz);          // 左眼(SBS-B)
        drawHalf(canvas, half + half / 2f, h / 2f, 90, sz);    // 右眼
    }

    private void drawHalf(Canvas c, float cx, float cy, float rot, float size) {
        c.save();
        c.translate(cx, cy);
        c.rotate(rot);
        float k = size / (float) S;
        c.scale(k, k);
        c.translate(-S / 2f, -S / 2f);   // 内容(0..S)中心对准半区中心(同 SbsTestView 位图居中)
        drawContent(c);
        c.restore();
    }

    private void drawContent(Canvas c) {
        boolean hot = mPtrInBtn;
        boolean flash = android.os.SystemClock.uptimeMillis() < mFlashUntil;
        c.drawText("GLASSTHEATER 待机", S / 2f, 200, mTitle);
        c.drawText(mClock, S / 2f, 560, mBig);
        float y = 700;
        for (String l : mInfo) {
            c.drawText(l, S / 2f, y, mLine);
            y += 84;
        }
        mBtnP.setStyle(Paint.Style.FILL);
        mBtnP.setColor(flash ? 0xFF7A3A00 : (hot ? 0xFF4A2400 : 0xFF2A1500));
        c.drawRoundRect(mBtn, 40, 40, mBtnP);
        mBtnP.setStyle(Paint.Style.STROKE);
        mBtnP.setStrokeWidth(hot || flash ? 14f : 6f);
        mBtnP.setColor(flash ? 0xFFFFD080 : (hot ? 0xFFFF9D3F : 0xFF8A5A2A));
        c.drawRoundRect(mBtn, 40, 40, mBtnP);
        c.drawText("🧪 测试", S / 2f, mBtn.centerY() + 42, mBtnTxt);
        if (hot) {
            c.drawText("触摸板确认", S / 2f, mBtn.top - 40, mTip);
        } else if (flash) {
            c.drawText("✓ 已进入", S / 2f, mBtn.top - 40, mTip);
        }
        if (mPtrOn) {
            float ps = mPtrPressed ? 0.67f : (mPtrInBtn ? 1.6f : 1f);   // 按下0.10/常态0.15/悬停0.24 比例
            drawCross(c, mPtrX, mPtrY, mPtr, mPtrDot, ps);
        }
    }

    /** 指针十字(臂140/线宽16/环r36+实心圆心; s=三态缩放: 悬停1.6 按下0.67) */
    static void drawCross(Canvas c, float x, float y, Paint p, Paint dot, float s) {
        c.drawLine(x - 140 * s, y, x + 140 * s, y, p);
        c.drawLine(x, y - 140 * s, x, y + 140 * s, p);
        c.drawCircle(x, y, 36 * s, p);
        c.drawCircle(x, y, 12 * s, dot);
    }
}
