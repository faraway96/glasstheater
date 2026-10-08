package com.vrglass.glasstheater.desk;

import android.content.Context;
import android.content.res.AssetManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.opengl.GLES20;
import android.opengl.Matrix;

import java.util.ArrayList;
import java.util.List;

/**
 * 3D 桌面场景(docs/06 §1/§3):环境球 + Dock + 两侧静态面板。
 * 布局(华为观感): 视频墙由 VrGlRenderer 现有 OES 路径画(z=-3m, 70°, 本类之外);
 *   Dock 俯角 -30° @ z=-2.5 前下方;最近媒体(左, 偏航 40°)/设置(右, -40°)@ r=2.5。
 * 材质:黑色 70% 半透明底 + 白圆角描边(background_1.png, 缺图自绘兜底)。
 * P1 静态展示;hover/rayHit P2 接入, drawEye 顺序 = 环境 → 面板 → (视频墙由外层画)。
 */
public class DeskScene {
    private static final String TAG = "DeskScene";
    /** Dock 五格:库/设置/投屏/巨幕/返回(P1 贴图,P2 接点击) */
    public static final String[] DOCK_ITEMS = {"媒体库", "设置", "投屏", "巨幕", "返回"};

    private final EnvSphere mEnv = new EnvSphere();
    private final List<Panel> mPanels = new ArrayList<Panel>();
    private Panel mDock, mLeft, mRight;
    private final AssetManager mAm;
    private volatile boolean mLoaded;

    private final float[] mProj = new float[16];
    private final float[] mView = new float[16];

    public DeskScene(Context ctx) {
        mAm = ctx != null ? ctx.getAssets() : null;
    }

    /** P2: Dock/面板命中入口(本期为占位) */
    public Panel dock() { return mDock; }
    public List<Panel> panels() { return mPanels; }

    /** GL 线程首帧装载(幂等):环境图 + 面板位图 */
    private void ensureLoaded() {
        if (mLoaded) return;
        mLoaded = true;
        buildPanels();
        if (mAm != null) mEnv.load(mAm);
    }

    private void buildPanels() {
        // Dock:俯角 -30° 迎向用户(docs/06 §3), z=-2.5 前下
        mDock = new Panel(0f, -1.28f, -2.16f, 1.62f, 0.46f, 0f, -30f);
        mDock.setTexture(texOf(drawDockBitmap()), DockW, DockH);
        // 左:最近媒体(竖列 4 项位), 偏航 +40 朝向原点
        mLeft = new Panel(-1.58f, 0.05f, -1.95f, 0.92f, 1.30f, 40f);
        mLeft.setTexture(texOf(drawSideBitmap("最近媒体",
                new String[]{"▶ 未选择", "▶ 未选择", "▶ 未选择", "▶ 未选择"})), SideW, SideH);
        // 右:设置(P1 静态占位, P3 换 ViewPanel)
        mRight = new Panel(1.58f, 0.05f, -1.95f, 0.92f, 1.30f, -40f);
        mRight.setTexture(texOf(drawSideBitmap("设置",
                new String[]{"亮度", "音量", "控制源", "指针灵敏度"})), SideW, SideH);
        mPanels.add(mDock);
        mPanels.add(mLeft);
        mPanels.add(mRight);
    }

    private static int texOf(Bitmap b) {
        if (b == null) return 0;
        int t = DeskGL.bitmapToTexture(b);
        b.recycle();
        return t;
    }

    /** 单眼绘制(每眼一次;proj/view 由外层按 eye 视口构建)。 */
    public void drawEye(int vpX, int vpY, int vpW, int vpH, float[] proj, float[] view) {
        ensureLoaded();
        DeskGL.consumeDeletes();
        GLES20.glDisable(GLES20.GL_DEPTH_TEST);
        GLES20.glDisable(GLES20.GL_CULL_FACE);
        // 1) 环境球(内部关混合)
        mEnv.draw(vpX, vpY, vpW, vpH, proj, view);
        // 2) 面板(半透明, 远→近:侧板 → Dock)
        GLES20.glEnable(GLES20.GL_BLEND);
        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA);
        if (mLeft != null) mLeft.draw(vpX, vpY, vpW, vpH, proj, view);
        if (mRight != null) mRight.draw(vpX, vpY, vpW, vpH, proj, view);
        if (mDock != null) mDock.draw(vpX, vpY, vpW, vpH, proj, view);
        GLES20.glDisable(GLES20.GL_BLEND);
    }

    /* ---- 面板位图合成(CPU 一次性, GL 线程) ---- */

    private static final int DockW = 1024, DockH = 288;   // ≈1.62m/0.46m 比例
    private static final int SideW = 640, SideH = 896;

    private Bitmap panelBase(int w, int h) {
        Bitmap bg = mAm != null ? DeskAssets.readBitmap(mAm, DeskAssets.PANEL_BG) : null;
        Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        if (bg != null) {
            Paint p = new Paint(Paint.FILTER_BITMAP_FLAG);
            RectF dst = new RectF(0, 0, w, h);
            c.drawBitmap(bg, null, dst, p);
            bg.recycle();
        } else {
            // 兜底:黑色 70% 圆角 + 白描边(docs/06 §3 华为观感)
            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            p.setColor(Color.argb(178, 10, 10, 12));
            float rad = h / 12f;
            c.drawRoundRect(new RectF(4, 4, w - 4, h - 4), rad, rad, p);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(6f);
            p.setColor(Color.argb(230, 245, 245, 245));
            c.drawRoundRect(new RectF(10, 10, w - 10, h - 10), rad, rad, p);
        }
        return b;
    }

    private Bitmap drawSideBitmap(String title, String[] rows) {
        try {
            Bitmap b = panelBase(SideW, SideH);
            Canvas c = new Canvas(b);
            Paint t = new Paint(Paint.ANTI_ALIAS_FLAG);
            t.setColor(Color.WHITE);
            t.setTextSize(64f);
            t.setFakeBoldText(true);
            c.drawText(title, 56f, 110f, t);
            Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
            line.setColor(Color.argb(90, 255, 255, 255));
            line.setStrokeWidth(3f);
            c.drawLine(48f, 148f, SideW - 48f, 148f, line);
            t.setTextSize(52f);
            t.setColor(Color.argb(225, 240, 240, 240));
            float rowH = (SideH - 210f) / rows.length;
            for (int i = 0; i < rows.length; i++) {
                float y = 210f + rowH * i + rowH * 0.62f;
                c.drawText(rows[i], 64f, y, t);
            }
            return b;
        } catch (Throwable e) {
            return null;
        }
    }

    private Bitmap drawDockBitmap() {
        try {
            Bitmap b = panelBase(DockW, DockH);
            Canvas c = new Canvas(b);
            int n = DOCK_ITEMS.length;
            float cellW = DockW / (float) n;
            Paint icon = new Paint(Paint.ANTI_ALIAS_FLAG);
            icon.setColor(Color.argb(235, 250, 250, 250));
            Paint label = new Paint(Paint.ANTI_ALIAS_FLAG);
            label.setColor(Color.argb(215, 235, 235, 235));
            label.setTextSize(40f);
            label.setTextAlign(Paint.Align.CENTER);
            float cy = DockH * 0.40f;                     // 图标中心
            float s = DockH * 0.34f;                      // 图标半边
            for (int i = 0; i < n; i++) {
                float cx = cellW * i + cellW / 2f;
                drawGlyph(c, icon, i, cx, cy, s);
                float tw = label.measureText(DOCK_ITEMS[i]);
                c.drawText(DOCK_ITEMS[i], cx, DockH - 26f, label);
                // 命中区刻度(P2 UV 映射直接可用):每格竖分隔线
                Paint sep = new Paint(Paint.ANTI_ALIAS_FLAG);
                sep.setColor(Color.argb(50, 255, 255, 255));
                sep.setStrokeWidth(2f);
                if (i > 0) c.drawLine(cellW * i, DockH * 0.12f, cellW * i, DockH * 0.82f, sep);
            }
            return b;
        } catch (Throwable e) {
            return null;
        }
    }

    /** 极简线条图标(华为 Dock 原版在 ETC2 图集未解出 → 自绘, docs/06 §8) */
    private void drawGlyph(Canvas c, Paint p, int which, float cx, float cy, float s) {
        switch (which) {
            case 0:  // 媒体库:2×2 胶片格
                float g = s * 0.42f, o = s * 0.16f;
                c.drawRect(cx - g - o, cy - g - o, cx - o, cy - o, p);
                c.drawRect(cx + o, cy - g - o, cx + g + o, cy - o, p);
                c.drawRect(cx - g - o, cy + o, cx - o, cy + g + o, p);
                c.drawRect(cx + o, cy + o, cx + g + o, cy + g + o, p);
                break;
            case 1:  // 设置:齿圈(外圆+内孔+四齿)
                c.drawCircle(cx, cy, s * 0.8f, p);
                Paint hole = new Paint(Paint.ANTI_ALIAS_FLAG);
                // 用目标底色近似抠孔:直接画深色内圆
                hole.setColor(Color.argb(255, 20, 20, 24));
                c.drawCircle(cx, cy, s * 0.34f, hole);
                c.drawRect(cx - s * 0.12f, cy - s, cx + s * 0.12f, cy - s * 0.62f, p);
                c.drawRect(cx - s * 0.12f, cy + s * 0.62f, cx + s * 0.12f, cy + s, p);
                break;
            case 2:  // 投屏:屏 + 波
                c.drawRect(cx - s * 0.85f, cy - s * 0.62f, cx + s * 0.85f, cy + s * 0.55f, p);
                Paint arc = new Paint(Paint.ANTI_ALIAS_FLAG);
                arc.setStyle(Paint.Style.STROKE);
                arc.setStrokeWidth(s * 0.14f);
                arc.setColor(Color.argb(255, 20, 20, 24));
                c.drawLine(cx - s * 0.5f, cy + s * 0.85f, cx + s * 0.5f, cy + s * 0.85f, arc);
                break;
            case 3: { // 巨幕:播放三角
                Path t = new Path();
                t.moveTo(cx - s * 0.45f, cy - s * 0.75f);
                t.lineTo(cx + s * 0.75f, cy);
                t.lineTo(cx - s * 0.45f, cy + s * 0.75f);
                t.close();
                c.drawPath(t, p);
                break;
            }
            default: // 返回:‹ 箭头
                Path a = new Path();
                a.moveTo(cx + s * 0.4f, cy - s * 0.7f);
                a.lineTo(cx - s * 0.45f, cy);
                a.lineTo(cx + s * 0.4f, cy + s * 0.7f);
                Paint st = new Paint(p);
                st.setStyle(Paint.Style.STROKE);
                st.setStrokeWidth(s * 0.28f);
                st.setStrokeJoin(Paint.Join.ROUND);
                st.setStrokeCap(Paint.Cap.ROUND);
                c.drawPath(a, st);
                break;
        }
    }
}
