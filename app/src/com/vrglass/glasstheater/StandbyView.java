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
 * DEV-V1UX(P0-4) 四段改版(DES-01 §2.3,纯 Canvas 文本/矩形,零 GL 零动画帧循环):
 *   ①身份区(标题,弱化 64px) ②时钟区(230px 大字) ③状态区(3 行)
 *   ④引导区(一条琥珀提示,悬停/点击反馈优先) ⑤模式按钮(▶VR/◀2D 二态) ⑥「🧪 测试」按钮(原样)
 */
public class StandbyView extends View {
    public static final int S = 1600;
    /** 测试按钮(内容坐标) */
    private final RectF mBtn = new RectF(480, 1010, 1120, 1290);
    /** DEV-V1UX(P0-4): 模式按钮(测试按钮下方,DES-01 §2.3⑤ y≈1340) */
    private final RectF mModeBtn = new RectF(480, 1340, 1120, 1540);

    private String mClock = "--:--:--";
    private String[] mInfo = new String[0];
    private String mTipText = "";                            // 引导区一条(④);提示 Paint 仍叫 mTip
    private String mModeLabel = "▶ 进入 VR 桌面";             // 模式按钮二态标签(⑤)
    private float mPtrX = S / 2f, mPtrY = S / 2f;
    private boolean mPtrOn, mPtrInBtn, mPtrInMode, mPtrPressed;
    private long mFlashUntil, mFlashModeUntil;

    private final Paint mTitle = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mBig = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mLine = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mBtnP = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mBtnTxt = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mModeTxt = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mPtr = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mPtrDot = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mTip = new Paint(Paint.ANTI_ALIAS_FLAG);

    public StandbyView(Context c) {
        super(c);
        mTitle.setTextAlign(Paint.Align.CENTER);
        mTitle.setColor(0xFFFF9D3F);
        mTitle.setFakeBoldText(true);
        mTitle.setTextSize(64);   // P0-4: 身份区弱化(84→64)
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
        mModeTxt.setTextAlign(Paint.Align.CENTER);
        mModeTxt.setColor(0xFFFFFFFF);
        mModeTxt.setFakeBoldText(true);
        mModeTxt.setTextSize(64);   // 9 字标签在 640 宽按钮内可容纳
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

    /** DEV-V1UX(P0-4): 引导区一条提示 */
    public void setTip(String s) { mTipText = s == null ? "" : s; invalidate(); }

    /** DEV-V1UX(P0-4): 模式按钮二态标签 */
    public void setModeLabel(String s) { mModeLabel = s; invalidate(); }

    /** 指针更新(内容坐标);自动算按钮悬停高亮 */
    public void setPointer(float x, float y, boolean on) {
        mPtrX = x; mPtrY = y; mPtrOn = on;
        mPtrInBtn = on && mBtn.contains(x, y);
        mPtrInMode = on && mModeBtn.contains(x, y);
        invalidate();
    }

    /** 按下态(触摸接触/扳机按下): 光标三态缩放之 press */
    public void setPtrPressed(boolean p) {
        if (mPtrPressed != p) { mPtrPressed = p; invalidate(); }
    }

    /** 触摸板点击命中测试(内容坐标) */
    public boolean hitTest(float x, float y) { return mBtn.contains(x, y); }

    /** DEV-V1UX(P0-4): 模式按钮命中测试(内容坐标) */
    public boolean hitMode(float x, float y) { return mModeBtn.contains(x, y); }

    /** 点击成功闪烁 */
    public void flashButton() {
        mFlashUntil = android.os.SystemClock.uptimeMillis() + 350;
        invalidate();
        postInvalidateDelayed(400);
    }

    /** DEV-V1UX(P0-4): 模式按钮点击闪烁 */
    public void flashMode() {
        mFlashModeUntil = android.os.SystemClock.uptimeMillis() + 350;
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
        boolean flashMode = android.os.SystemClock.uptimeMillis() < mFlashModeUntil;
        // ① 身份区(弱化)
        c.drawText("GLASSTHEATER", S / 2f, 200, mTitle);
        // ② 时钟区(视野中央,最大视觉元素)
        c.drawText(mClock, S / 2f, 560, mBig);
        // ③ 状态区(3 行,事实型信息)
        float y = 700;
        for (String l : mInfo) {
            c.drawText(l, S / 2f, y, mLine);
            y += 84;
        }
        // ④ 引导区: 一个提示槽(y≈980) —— 悬停/点击反馈优先于常驻引导,一次只说一件事
        String slot = mTipText;
        if (hot) slot = "触摸板确认";
        else if (flash) slot = "✓ 已进入";
        else if (mPtrInMode) slot = "触摸板确认";
        else if (flashMode) slot = "✓ 已切换";
        c.drawText(slot, S / 2f, 980, mTip);
        // ⑥ 「🧪 测试」按钮(原样)
        mBtnP.setStyle(Paint.Style.FILL);
        mBtnP.setColor(flash ? 0xFF7A3A00 : (hot ? 0xFF4A2400 : 0xFF2A1500));
        c.drawRoundRect(mBtn, 40, 40, mBtnP);
        mBtnP.setStyle(Paint.Style.STROKE);
        mBtnP.setStrokeWidth(hot || flash ? 14f : 6f);
        mBtnP.setColor(flash ? 0xFFFFD080 : (hot ? 0xFFFF9D3F : 0xFF8A5A2A));
        c.drawRoundRect(mBtn, 40, 40, mBtnP);
        c.drawText("🧪 测试", S / 2f, mBtn.centerY() + 42, mBtnTxt);
        // ⑤ 模式按钮(矩形样式复用测试按钮绘制法)
        mBtnP.setStyle(Paint.Style.FILL);
        mBtnP.setColor(flashMode ? 0xFF7A3A00 : (mPtrInMode ? 0xFF4A2400 : 0xFF2A1500));
        c.drawRoundRect(mModeBtn, 40, 40, mBtnP);
        mBtnP.setStyle(Paint.Style.STROKE);
        mBtnP.setStrokeWidth(mPtrInMode || flashMode ? 14f : 6f);
        mBtnP.setColor(flashMode ? 0xFFFFD080 : (mPtrInMode ? 0xFFFF9D3F : 0xFF8A5A2A));
        c.drawRoundRect(mModeBtn, 40, 40, mBtnP);
        c.drawText(mModeLabel, S / 2f, mModeBtn.centerY() + 22, mModeTxt);
        if (mPtrOn) {
            boolean hov = mPtrInBtn || mPtrInMode;
            float ps = mPtrPressed ? 0.67f : (hov ? 1.6f : 1f);   // 按下0.10/常态0.15/悬停0.24 比例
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
