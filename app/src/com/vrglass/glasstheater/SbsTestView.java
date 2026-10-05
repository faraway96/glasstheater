package com.vrglass.glasstheater;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.view.View;

/** SBS 测试卡: 内容渲染进 1600x1600 方形位图, 再按模式旋转画进左右半区 */
public class SbsTestView extends View {
    /** 0=小方块居中 1=全幅平铺诊断(A/B) 2=SBS-A(左半区逆90/右半区顺90) 3=SBS-B(反向) */
    private int mMode = 1;
    private Bitmap mSquare;
    private final Paint mBmpPaint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
    private final Rect mDst = new Rect();
    private String[] mLines = new String[0];

    public SbsTestView(Context c) {
        super(c);
    }

    public SbsTestView(Context c, android.util.AttributeSet attrs) {
        super(c, attrs);
    }

    public void setMode(int m) {
        mMode = ((m % 4) + 4) % 4;
        invalidate();
    }

    public int getMode() { return mMode; }

    /** 外部每秒调用, 行内容变化时重绘方形位图(复用不重分配) */
    public void setLines(String[] lines) {
        mLines = lines;
        rebuild();
        invalidate();
    }

    private void rebuild() {
        int s = 1600;
        if (mSquare == null) mSquare = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888);
        mSquare.eraseColor(0xFF000000);
        Canvas c = new Canvas(mSquare);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setTextAlign(Paint.Align.CENTER);
        float cx = s / 2f;
        float y = s * 0.26f;
        p.setColor(0xFFFF9D3F);
        p.setFakeBoldText(true);
        p.setTextSize(185);
        c.drawText("GLASSTHEATER", cx, y, p);
        y += 165;
        p.setColor(0xFFFFFFFF);
        p.setTextSize(115);
        c.drawText("✔ 眼镜屏已点亮", cx, y, p);
        y += 130;
        p.setColor(0xFFBBBBBB);
        p.setTextSize(70);
        for (String l : mLines) {
            c.drawText(l, cx, y, p);
            y += 92;
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        int w = getWidth(), h = getHeight();
        canvas.drawColor(0xFF000000);
        if (mSquare == null) return;
        int half = w / 2;
        float s = Math.min(half, h) * 0.96f;
        if (mMode == 0) {
            drawCentered(canvas, w / 2f, h / 2f, 0, Math.min(w, h) * 0.94f);
        } else if (mMode == 1) {
            drawFullDiagnostic(canvas, w, h);
        } else if (mMode == 2) {
            drawCentered(canvas, half / 2f, h / 2f, -90, s);
            drawCentered(canvas, half + half / 2f, h / 2f, 90, s);
        } else {
            drawCentered(canvas, half / 2f, h / 2f, 90, s);
            drawCentered(canvas, half + half / 2f, h / 2f, -90, s);
        }
    }

    private void drawFullDiagnostic(Canvas c, int w, int h) {
        int half = w / 2;
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setTextAlign(Paint.Align.CENTER);
        p.setFakeBoldText(true);
        p.setColor(0xFF3A1500);
        c.drawRect(0, 0, half, h, p);
        p.setColor(0xFF001A3A);
        c.drawRect(half, 0, w, h, p);
        p.setTextSize(h * 0.35f);
        p.setColor(0xFFFF5252);
        c.drawText("A", half / 2f, h / 2f + h * 0.12f, p);
        p.setColor(0xFF40C4FF);
        c.drawText("B", half + half / 2f, h / 2f + h * 0.12f, p);
        p.setColor(0xFFFFFFFF);
        p.setTextSize(h * 0.07f);
        c.drawText("▲ 上", w / 2f, h * 0.08f, p);
        c.drawText("下 ▼", w / 2f, h * 0.95f, p);
        c.drawCircle(w / 2f, h / 2f, h * 0.025f, p);
        p.setTextSize(h * 0.05f);
        p.setColor(0xFFAAAAAA);
        c.drawText("全幅平铺 3200x1600 · 左半区A 右半区B", w / 2f, h * 0.16f, p);
    }

    private void drawCentered(Canvas c, float cx, float cy, float rot, float size) {
        c.save();
        c.translate(cx, cy);
        if (rot != 0) c.rotate(rot);
        mDst.set((int) (-size / 2), (int) (-size / 2), (int) (size / 2), (int) (size / 2));
        c.drawBitmap(mSquare, null, mDst, mBmpPaint);
        c.restore();
    }
}
