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

import com.vrglass.glasstheater.VrController;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.List;

/**
 * 3D 桌面场景(docs/06 §1/§3 + docs/07 P2 交互):
 *   环境 → 侧板/Dock 面板 → (视频墙由外层 OES 路径画) → 射线段 + 表面光标(最后, 关深度)。
 * 射线(docs/07):O=R(headQ)·锚点, D=R(handleQ)·(0,0,-1);命中取最近面板;
 *   hover 60ms 去抖;bit0/bit1=确认, bit5=返回(HOME 组), 双击触摸板=回正(service 侧)。
 * 组切换:Dock 五格 库/设置/投屏/巨幕/返回 → 侧板组内容切换(位图预构建, GL 线程换纹理)。
 */
public class DeskScene {
    private static final String TAG = "DeskScene";
    private static volatile boolean sBootPlayed;   // P4: 开机动画进程级只播一次
    /** Dock 五格(P1 贴图定序;P2 点击路由同序) */
    public static final String[] DOCK_ITEMS = {"媒体库", "设置", "投屏", "巨幕", "返回"};

    /** 面板组 */
    public static final int G_HOME = 0, G_LIBRARY = 1, G_SETTINGS = 2, G_CAST = 3;

    /** 上层回调(GlassService 实现;service 主线程调用) */
    public interface Host {
        void onLaunchTheater();              // Dock「巨幕」
        void onPlayMedia(int libIndex);      // 媒体库行点击
        void onPointerSrcCycle();            // 设置「控制源」行点击
        void onPhoneRecenter();              // C2: 「回正」行点击(手机源记参考)
        void onLaunchApp(String pkg);        // P3: 应用网格点击
        void onViewPanelReady(ViewPanel vp, android.view.Display d, int w, int h);  // P3: 设置 VD 就绪
    }

    private final EnvSphere mEnv = new EnvSphere();
    private final List<Panel> mPanels = new ArrayList<Panel>();
    private final Context mCtx;
    private final AssetManager mAm;
    private final Host mHost;
    private volatile boolean mLoaded;

    private Panel mDock, mLeft;
    private ViewPanel mViewPanel;                      // P3: 右面板=设置 ViewPanel
    private Panel mHud;                                // P3: 电量 HUD(无深度小面板)
    private volatile int mGroup = G_HOME;

    /* ---- 输入状态(service 写 / GL 读, mInputLock 保护) ---- */
    private final Object mInputLock = new Object();
    private final float[] mHeadQ = {0, 0, 0, 1};
    private final float[] mHandleQ = {0, 0, 0, 1};   // 手柄回正系(VrController)
    private Panel mLastPanel;                          // 最近一帧命中(点击判定)
    private float mLastHitU, mLastHitV;

    /* ---- 射线/hover(GL 线程私有) ---- */
    private final Ray.Hit mHit = new Ray.Hit();
    private final Ray.Hit mBest = new Ray.Hit();
    private final float[] mRayO = new float[3];
    private final float[] mRayD = new float[3];
    private boolean mHasHit;
    private Panel mHover, mPendingHover;
    private long mPendingSince;
    /* ---- DEV-T1(A1) 跨线程字段族: 主线程(service)与 GL 线程双向读写, volatile 保可见性与
     *   引用/32 位写的原子性(mActiveUntil 为 volatile long, JLS 17.7 保 64 位原子)。
     *   注意: volatile 只解决可见性, 不做复合操作互斥——动画态的 RMW 竞窗与既有行为同级, 见 DEV-T1 报告。 ---- */
    private volatile long mActiveUntil;                // 主线程写(onButton 闪亮窗)/GL 读写(updateRayAndHover)

    /* ---- 组纹理(预构建;P3 起右面板为 ViewPanel, 组纹理仅左面板) ---- */
    private final int[] mTexL = new int[4];
    private volatile boolean mRelibPending;            // 媒体库到位重建
    private volatile boolean mResetPending;            // 设置面板重绘(控制源轮换)
    private volatile String[] mLibTitles;              // DEV-T1(A1): 主线程写(setLibrary)/GL 读(sideBitmapFor)
    /* ---- P3: 应用网格 + 电量 HUD ---- */
    private volatile String[] mAppNames, mAppPkgs;     // DEV-T1(A1 同类): 主线程写(setApps)/GL 读(drawAppsGrid/maxAppPage)
    private volatile android.graphics.Bitmap[] mAppIcons;   // DEV-T1(N3): 图标线程写/GL 读, 仅 mAppsPending volatile 不保数组引用可见
    private volatile boolean mAppsPending;             // 图标线程装载完成 → 重建 HOME 左
    private volatile String mHudText = "…";
    private volatile boolean mHudPending;
    private volatile boolean mVpPressed;               // DEV-T1(A1): 主线程写(onButton)/GL 读(maybeVpMove)
    private long mLastVpMoveMs;
    /* ---- P4: 开机动画 + 组切换渐变 + 应用翻页 ---- */
    private volatile BootAnimPlayer mBoot;             // DEV-T1(A4/N2): GL 线程建(ensureLoaded)/主线程读(onButton)
    private volatile int mBootRoll;                    // 本眼 boot roll(渲染器按 rL/rR 注入)
    private volatile int mAnimPhase;                   // DEV-T1(A1): 0 无 1 淡出 2 淡入; 主线程写(switchGroup/onTouch)/GL 读写(stepGroupAnim)
    private volatile float mGroupAlpha = 1f;           // DEV-T1(A1): 主线程写(onTouch)/GL 读写(stepGroupAnim/drawEye)
    private volatile int mPendingGroup = -1;           // DEV-T1(A1): 主线程写(switchGroup)/GL 读写(stepGroupAnim)
    private long mLastFrameNs;
    private volatile int mAppPage;                     // DEV-T1(A1): 主线程写(onTouch/setApps)/GL 读(drawAppsGrid)
    private int mLastTouchX = -1;
    private long mLastFlipMs;

    /* ---- 光标/射线资源 ---- */
    private int mGazeTex, mLineTex;
    private float mGazeAspect = 1f;
    private final FloatBuffer mLineVtx = ByteBuffer.allocateDirect(4 * 5 * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer();
    private final float[] mVP = new float[16];
    private final float[] mModel = new float[16];
    private final float[] mMVP = new float[16];

    public DeskScene(Context ctx, Host host) {
        mCtx = ctx;
        mAm = ctx != null ? ctx.getAssets() : null;
        mHost = host;
    }

    /* ================= 输入入口(service 主线程) ================= */

    /** GL 线程每帧喂头位姿(渲染器 mQ 快照) */
    public void setHeadPose(float[] q) {
        synchronized (mInputLock) { System.arraycopy(q, 0, mHeadQ, 0, 4); }
    }

    /** 手柄位姿(回正系, VrController.onPose 直通) */
    public void onHandlePose(float[] q) {
        synchronized (mInputLock) { System.arraycopy(q, 0, mHandleQ, 0, 4); }
    }

    /** 手柄按键(docs/07 §4:bit0 触摸板/bit1 扳机=确认, bit5 返回) */
    public void onButton(int bit, boolean down) {
        BootAnimPlayer boot = mBoot;                 // DEV-T1(A4): volatile 读快照 + 空判守卫, 读处不再二次解引用
        if (boot != null && boot.isActive()) {       // P4: 开机动画任意键跳过
            if (down) boot.skip();
            return;
        }
        if (!down) {                                 // 释放:ViewPanel 拖动收尾(滑条)
            if ((bit == 0 || bit == 1) && mVpPressed && mViewPanel != null) {
                mVpPressed = false;
                float u, v;
                synchronized (mInputLock) { u = mLastHitU; v = mLastHitV; }
                mViewPanel.dispatchTouch(u, v, android.view.MotionEvent.ACTION_UP);
            }
            return;
        }
        Panel p;
        float u, v;
        synchronized (mInputLock) {
            p = mLastPanel;
            u = mLastHitU;
            v = mLastHitV;
        }
        if (bit == 5) {                              // 返回 → 回 HOME 组
            if (mGroup != G_HOME) switchGroup(G_HOME);
            return;
        }
        if (bit != 0 && bit != 1) return;
        if (p == null) return;
        mActiveUntil = android.os.SystemClock.uptimeMillis() + 180;   // 按下闪亮
        if (p == mDock) {
            int idx = (int) (u * DOCK_ITEMS.length);
            if (idx < 0) idx = 0;
            if (idx >= DOCK_ITEMS.length) idx = DOCK_ITEMS.length - 1;
            android.util.Log.i(TAG, "dock click: " + DOCK_ITEMS[idx]);
            switch (idx) {
                case 0: switchGroup(G_LIBRARY); break;
                case 1: switchGroup(G_SETTINGS); break;
                case 2: switchGroup(G_CAST); break;
                case 3:
                    if (mHost != null) mHost.onLaunchTheater();
                    break;
                default: switchGroup(G_HOME); break;
            }
        } else if (p == mViewPanel) {
            // P3: 设置 ViewPanel 射线确认 → MotionEvent 注入(滑条拖动沿途 MOVE)
            if (mViewPanel != null) {
                mVpPressed = true;
                mViewPanel.dispatchTouch(u, v, android.view.MotionEvent.ACTION_DOWN);
            }
        } else if (mGroup == G_HOME && p == mLeft) {
            // P3/P4: 应用网格 2×4 × N 页
            int col = u < 0.5f ? 0 : 1;
            int row = rowOf(v);
            if (row >= 0 && mAppPkgs != null) {
                int i = mAppPage * 8 + row * 2 + col;
                if (i < mAppPkgs.length && mHost != null) mHost.onLaunchApp(mAppPkgs[i]);
            }
        } else if (mGroup == G_LIBRARY && p == mLeft && mLibTitles != null) {
            int row = rowOf(v);
            if (row >= 0 && mHost != null) mHost.onPlayMedia(row);
        } else if (mGroup == G_SETTINGS && p == mLeft) {
            int row = rowOf(v);
            if (row == 0 && mHost != null) mHost.onPointerSrcCycle();    // 「控制源」行
            else if (row == 2 && mHost != null) mHost.onPhoneRecenter(); // 「回正」行(C2)
        }
    }

    /** P4: 组切换带渐变(淡出 150ms → 换纹理 → 淡入 200ms) */
    private void switchGroup(int g) {
        if (g == mGroup && mAnimPhase == 0) return;
        mPendingGroup = g;
        mAnimPhase = 1;
    }

    /** P4: 触摸板滑动 → 应用网格翻页(dx<0 左滑=下一页;docs/07 §4.4 管线) */
    public void onTouch(int x, int y, boolean contact) {
        if (!contact) { mLastTouchX = -1; return; }
        if (mLastTouchX >= 0 && mGroup == G_HOME && mAnimPhase == 0) {
            int dx = x - mLastTouchX;
            long now = android.os.SystemClock.uptimeMillis();
            if (Math.abs(dx) > 45 && now - mLastFlipMs > 400) {
                int max = maxAppPage();
                int np = mAppPage + (dx < 0 ? 1 : -1);
                if (np >= 0 && np <= max && np != mAppPage) {
                    mAppPage = np;
                    mAppsPending = true;           // GL 帧头重建当前页
                    mGroupAlpha = 0.2f;            // 轻渐变
                    mAnimPhase = 2;
                }
                mLastFlipMs = now;
            }
        }
        mLastTouchX = x;
    }

    private int maxAppPage() {
        int n = mAppNames != null ? mAppNames.length : 0;
        return Math.max(0, (n - 1) / 8);
    }

    /** DeskMedia 扫库完成 → 重建媒体库面板(GL 帧头消费) */
    public void setLibrary(String[] titles) {
        mLibTitles = titles;
        mRelibPending = true;
    }

    /** P3: 应用清单(名字+包名对齐;图标后台线程加载, 完成后重建 HOME 左) */
    public void setApps(String[] names, String[] pkgs) {
        mAppNames = names;
        mAppPkgs = pkgs;
        mAppIcons = null;
        mAppPage = 0;
        mAppsPending = true;
        if (mCtx == null || pkgs == null || pkgs.length == 0) return;
        final android.content.pm.PackageManager pm = mCtx.getPackageManager();
        final String[] pk = pkgs;
        new Thread(new Runnable() { @Override public void run() {
            android.graphics.Bitmap[] icons = new android.graphics.Bitmap[pk.length];
            android.content.pm.PackageManager pmm = pm;
            for (int i = 0; i < pk.length; i++) {
                try {
                    android.graphics.drawable.Drawable dr = pmm.getApplicationIcon(pk[i]);
                    icons[i] = drawableToBitmap(dr, 128);
                } catch (Throwable t) {
                    icons[i] = null;
                }
            }
            mAppIcons = icons;
            mAppsPending = true;   // GL 帧头消费(docs/06 §2 IconLoader 同款)
        }}, "desk-appicons").start();
    }

    private static android.graphics.Bitmap drawableToBitmap(
            android.graphics.drawable.Drawable d, int size) {
        if (d instanceof android.graphics.drawable.BitmapDrawable) {
            android.graphics.Bitmap src = ((android.graphics.drawable.BitmapDrawable) d)
                    .getBitmap();
            if (src != null) {
                android.graphics.Bitmap r = android.graphics.Bitmap
                        .createScaledBitmap(src, size, size, true);
                return r;
            }
        }
        android.graphics.Bitmap b = android.graphics.Bitmap.createBitmap(size, size,
                android.graphics.Bitmap.Config.ARGB_8888);
        android.graphics.Canvas c = new android.graphics.Canvas(b);
        d.setBounds(0, 0, size, size);
        d.draw(c);
        return b;
    }

    /** P3: 电量 HUD 文本(手柄+手机电量;service 1s tick 比对后调) */
    public void setBatteryHud(String text) {
        if (text != null && !text.equals(mHudText)) {
            mHudText = text;
            mHudPending = true;
        }
    }

    /** P3: 桌面下屏释放 GL 资源(ViewPanel VD/纹理) */
    public void releaseGl() {
        if (mViewPanel != null) mViewPanel.releaseGl();
    }

    /** 设置面板重绘请求(控制源轮换后调) */
    public void invalidateSettings() { mResetPending = true; }

    /** 侧板行判定:与 drawSideBitmap 行几何精确对齐(标题区 210px, 4 行均分), v 左上原点
     *  DEV-T2: private→包私有(仅测试可见性放宽, 逻辑零改动)。 */
    static int rowOf(float v) {
        float top = 210f / SideH;
        float rh = (SideH - 210f) / 4f / SideH;
        if (v < top || v > top + rh * 4f) return -1;
        int r = (int) ((v - top) / rh);
        return r < 0 ? 0 : (r > 3 ? 3 : r);
    }

    /* ================= 场景构建(GL 线程) ================= */

    /** GL 线程首帧装载(幂等):环境图 + 面板 + ViewPanel + 光标/射线贴图 */
    private void ensureLoaded() {
        if (mLoaded) return;
        mLoaded = true;
        buildPanels();
        if (mAm != null) {
            mEnv.load(mAm);
            loadGaze();
        }
        mLineTex = buildLineTex();
        rebuildGroupTex();
        // P4: 开机动画(每次进程开机播一遍;任意手柄键跳过;巨幕退出回桌面不重播)
        if (mBoot == null && mAm != null && !sBootPlayed) {
            sBootPlayed = true;
            mBoot = new BootAnimPlayer(mAm);
            mBoot.prepare();
            mBoot.start();
            mGroupAlpha = 0f;                          // 播完 → 面板渐入
            mAnimPhase = 0;
        }
    }

    private void buildPanels() {
        mDock = new Panel(0f, -1.28f, -2.16f, 1.62f, 0.46f, 0f, -30f);
        mLeft = new Panel(-1.18f, 0.05f, -2.22f, 0.92f, 1.30f, 28f);   // yaw 28deg: inside 78deg FOV (40deg fell off-screen)
        // P3: 右面板 = 设置 ViewPanel(16:9 实际绘制 1.46×0.82m, docs/06 §3 偏航 +40° 对侧)
        mViewPanel = new ViewPanel(1.18f, 0.10f, -2.22f, 1.46f, 0.90f, -28f, 
                new ViewPanel.ViewHost() {
                    @Override public void onViewDisplayReady(android.view.Display d,
                            int w, int h) {
                        if (mHost != null) mHost.onViewPanelReady(mViewPanel, d, w, h);
                    }
                });
        if (mCtx != null) {
            Object svc = mCtx.getSystemService(Context.DISPLAY_SERVICE);
            if (svc instanceof android.hardware.display.DisplayManager) {
                mViewPanel.initGl((android.hardware.display.DisplayManager) svc);
            }
        }
        // P3: 电量 HUD(顶部小面板)
        mHud = new Panel(0f, 1.05f, -2.2f, 0.86f, 0.13f, 0f);
        mHud.setTexture(texOf(drawHudBitmap()), HudW, HudH);
        Bitmap d = drawDockBitmap();
        if (d != null) mDock.setTexture(texOf(d), DockW, DockH);
        rebuildGroupTex();
        mPanels.add(mDock);
        mPanels.add(mLeft);
        mPanels.add(mViewPanel);
        mPanels.add(mHud);
    }

    /** P3: 电量 HUD 位图 */
    private static final int HudW = 512, HudH = 76;
    private Bitmap drawHudBitmap() {
        Bitmap b = Bitmap.createBitmap(HudW, HudH, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(Color.argb(150, 10, 10, 12));
        c.drawRoundRect(new RectF(0, 0, HudW, HudH), 30f, 30f, p);
        Paint t = new Paint(Paint.ANTI_ALIAS_FLAG);
        t.setColor(Color.argb(235, 245, 245, 245));
        t.setTextSize(44f);
        t.setTextAlign(Paint.Align.CENTER);
        c.drawText(mHudText, HudW / 2f, HudH * 0.68f, t);
        return b;
    }

    private void applyGroupTex() {
        int g = mGroup;
        if (mLeft != null && mTexL[g] != 0) {
            mLeft.setTexture(mTexL[g], SideW, SideH);
        }
        // P3: 右面板为 ViewPanel(常驻设置), 组切换只换左面板
    }

    /** 预构建组位图纹理(仅左面板)并应用当前组 */
    private void rebuildGroupTex() {
        for (int g = 0; g < 4; g++) {
            Bitmap bl = sideBitmapFor(g);
            if (mTexL[g] != 0) DeskGL.deleteTextureLater(mTexL[g]);
            mTexL[g] = texOf(bl);
        }
        applyGroupTex();
    }

    /** P3/P4: 应用网格位图(2×4 × N 页, 触摸板左右滑翻页) */
    private Bitmap drawAppsGrid() {
        if (mAppNames == null) {
            return drawSideBitmap("应用", new String[]{"扫描中…", "——", "——", "——"});
        }
        try {
            Bitmap b = panelBase(SideW, SideH);
            Canvas c = new Canvas(b);
            Paint t = new Paint(Paint.ANTI_ALIAS_FLAG);
            t.setColor(Color.WHITE);
            t.setTextSize(64f);
            t.setFakeBoldText(true);
            c.drawText("应用", 56f, 110f, t);
            Paint pg = new Paint(Paint.ANTI_ALIAS_FLAG);
            pg.setColor(Color.argb(180, 220, 220, 220));
            pg.setTextSize(36f);
            pg.setTextAlign(Paint.Align.RIGHT);
            int max = maxAppPage();
            c.drawText((mAppPage + 1) + "/" + (max + 1) + (max > 0 ? "  ←滑" : ""),
                    SideW - 48f, 110f, pg);
            Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
            line.setColor(Color.argb(90, 255, 255, 255));
            line.setStrokeWidth(3f);
            c.drawLine(48f, 148f, SideW - 48f, 148f, line);
            Paint lb = new Paint(Paint.ANTI_ALIAS_FLAG);
            lb.setColor(Color.argb(225, 240, 240, 240));
            lb.setTextSize(34f);
            lb.setTextAlign(Paint.Align.CENTER);
            float top = 210f, rh = (SideH - 210f) / 4f;
            float cw = SideW / 2f;
            for (int i = 0; i < 8; i++) {
                int idx = mAppPage * 8 + i;
                float cx = cw * (i % 2) + cw / 2f;
                float cy = top + rh * (i / 2) + rh / 2f - 22f;
                boolean has = idx < mAppNames.length;
                android.graphics.Bitmap[] icons = mAppIcons;   // DEV-T1(N3): 单次 volatile 读快照, 防图标线程/主线程中途换数组致 NPE
                android.graphics.Bitmap ic = has && icons != null
                        && idx < icons.length ? icons[idx] : null;
                if (ic != null) {
                    c.drawBitmap(ic, null, new RectF(cx - 58f, cy - 58f, cx + 58f, cy + 58f),
                            new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG));
                } else {
                    Paint ph = new Paint(Paint.ANTI_ALIAS_FLAG);
                    ph.setColor(has ? Color.argb(70, 255, 255, 255)
                            : Color.argb(28, 255, 255, 255));
                    c.drawCircle(cx, cy, 52f, ph);
                }
                String nm = has ? mAppNames[idx] : "";
                if (nm.length() > 9) nm = nm.substring(0, 9);
                c.drawText(nm, cx, top + rh * (i / 2) + rh - 26f, lb);
            }
            return b;
        } catch (Throwable e) {
            return null;
        }
    }

    private Bitmap sideBitmapFor(int group) {
        switch (group) {
            case G_HOME: return drawAppsGrid();
            case G_LIBRARY: {
                String[] t = mLibTitles;
                String[] rows = new String[4];
                for (int i = 0; i < 4; i++) {
                    String s = t != null && i < t.length ? t[i] : "——";
                    if (s.length() > 14) s = s.substring(0, 14) + "…";
                    rows[i] = "▶ " + (i + 1) + ". " + s;
                }
                return drawSideBitmap("媒体库", rows);
            }
            case G_SETTINGS: {
                int src = VrController.getPointerSrc();   // ARCH-1②: 读走 getter
                String name = src == 1 ? "触摸板拖动"
                        : (src == 0 ? "倾斜+磁偏航" : "手机陀螺仪");
                return drawSideBitmap("控制",
                        new String[]{"控制源 ←点我", "当前: " + name,
                                "回正 ←点我(手机源)", "灵敏度 1.0"});
            }
            default: return drawSideBitmap("投屏",
                    new String[]{"手机镜像", "P4 转场接入", "——", "——"});
        }
    }

    private void loadGaze() {
        Bitmap b = DeskAssets.readBitmap(mAm, DeskAssets.GAZE);
        if (b == null) {                                  // 兜底:白圆环
            b = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(b);
            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(6f);
            p.setColor(Color.WHITE);
            c.drawCircle(32f, 32f, 22f, p);
        }
        mGazeAspect = b.getWidth() / (float) b.getHeight();
        mGazeTex = DeskGL.bitmapToTexture(b);
        b.recycle();
    }

    /** 射线渐变贴图:1D 白→透明(4×64,v0=强) */
    private int buildLineTex() {
        Bitmap b = Bitmap.createBitmap(4, 64, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        Paint p = new Paint();
        for (int y = 0; y < 64; y++) {
            int a = (int) (255f * (1f - y / 63f));
            p.setColor(Color.argb(a, 255, 255, 255));
            c.drawRect(0, y, 4, y + 1, p);
        }
        int t = DeskGL.bitmapToTexture(b);
        b.recycle();
        return t;
    }

    private static int texOf(Bitmap b) {
        if (b == null) return 0;
        int t = DeskGL.bitmapToTexture(b);
        b.recycle();
        return t;
    }

    /* ================= 每帧(GL 线程) ================= */

    /** 单眼绘制。proj/view 由外层按本眼视口构建。 */
    public void drawEye(int vpX, int vpY, int vpW, int vpH, float[] proj, float[] view) {
        ensureLoaded();
        DeskGL.consumeDeletes();
        // P4: 开机动画期只画动画(update 每帧一次, 左眼视口先到)
        if (mBoot != null && mBoot.isActive()) {
            if (vpX == 0 && !mBoot.update()) {
                mBoot.releaseTex();
                mGroupAlpha = 0f;                  // 播完 → 面板渐入
                mAnimPhase = 2;
            } else if (mBoot.isActive()) {
                mBoot.draw(vpX, vpY, vpW, vpH, mBootRoll);
                return;                            // 动画期跳过整场景渲染(功耗)
            }
        }
        stepGroupAnim();
        if (mRelibPending) { mRelibPending = false; rebuildGroupTex(); }
        if (mResetPending) { mResetPending = false; rebuildGroupTex(); }
        if (mAppsPending) { mAppsPending = false; rebuildGroupTex(); }
        if (mHudPending) {
            mHudPending = false;
            int old = mHud.getTexture();
            mHud.setTexture(texOf(drawHudBitmap()), HudW, HudH);
            if (old != 0) DeskGL.deleteTextureLater(old);
        }
        GLES20.glDisable(GLES20.GL_DEPTH_TEST);
        GLES20.glDisable(GLES20.GL_CULL_FACE);
        mEnv.draw(vpX, vpY, vpW, vpH, proj, view);            // 1) 环境球
        updateRayAndHover();                                   // 2) 射线求交 + hover
        GLES20.glEnable(GLES20.GL_BLEND);                      // 3) 面板
        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA);
        if (mLeft != null) {
            mLeft.setAlphaMul(mGroupAlpha);                    // P4: 组渐变
            mLeft.draw(vpX, vpY, vpW, vpH, proj, view);
        }
        if (mViewPanel != null) {
            maybeVpMove();                                     // 按压中沿途 MOVE(~30Hz)
            mViewPanel.draw(vpX, vpY, vpW, vpH, proj, view);   // OES 自绘
        }
        if (mDock != null) mDock.draw(vpX, vpY, vpW, vpH, proj, view);
        if (mHud != null) mHud.draw(vpX, vpY, vpW, vpH, proj, view);
        Matrix.multiplyMM(mVP, 0, proj, 0, view, 0);           // 4) 射线+光标(最后)
        drawRayAndCursor(vpX, vpY, vpW, vpH);
        GLES20.glDisable(GLES20.GL_BLEND);
    }

    /** 渲染器每眼注入 boot roll(左 rL/右 rR, 与视频墙同规则) */
    public void setBootRoll(int r) { mBootRoll = r; }

    /** P4: 组渐变步进(帧间隔驱动;150ms 出 / 200ms 入) */
    private void stepGroupAnim() {
        long now = android.os.SystemClock.uptimeMillis();
        long dt = mLastFrameNs == 0 ? 16 : Math.min(100, now - mLastFrameNs);
        mLastFrameNs = now;
        if (mAnimPhase == 1) {
            mGroupAlpha -= dt / 150f;
            if (mGroupAlpha <= 0f) {
                mGroupAlpha = 0f;
                if (mPendingGroup >= 0) {
                    mGroup = mPendingGroup;
                    mPendingGroup = -1;
                    applyGroupTex();
                }
                mAnimPhase = 2;
            }
        } else if (mAnimPhase == 2) {
            mGroupAlpha += dt / 200f;
            if (mGroupAlpha >= 1f) {
                mGroupAlpha = 1f;
                mAnimPhase = 0;
            }
        }
    }

    /** ViewPanel 按压拖动:射线在面板上持续 MOVE(滑条跟手), ~30Hz 节流 */
    private void maybeVpMove() {
        if (!mVpPressed || mViewPanel == null) return;
        if (mHit.panel != mViewPanel) return;
        long now = android.os.SystemClock.uptimeMillis();
        if (now - mLastVpMoveMs < 33) return;
        mLastVpMoveMs = now;
        mViewPanel.dispatchTouch(mHit.u, mHit.v, android.view.MotionEvent.ACTION_MOVE);
    }

    private void updateRayAndHover() {
        synchronized (mInputLock) {
            Ray.qRotInto(mHeadQ, Ray.ANCHOR, mRayO);
            Ray.qRotInto(mHandleQ, Ray.FORWARD, mRayD);
        }
        mHasHit = false;
        mHit.panel = null;
        for (int i = 0; i < mPanels.size(); i++) {
            Panel p = mPanels.get(i);
            if (p.rayHit(mRayO, mRayD, mBest)
                    && (!mHasHit || mBest.t < mHit.t)) {
                mHasHit = true;
                mHit.panel = mBest.panel;
                mHit.t = mBest.t;
                mHit.u = mBest.u; mHit.v = mBest.v;
                mHit.px = mBest.px; mHit.py = mBest.py; mHit.pz = mBest.pz;
            }
        }
        // hover 60ms 去抖(docs/07 §4.5)
        Panel cand = mHasHit ? mHit.panel : null;
        long now = android.os.SystemClock.uptimeMillis();
        if (cand != mHover) {
            if (cand != mPendingHover) {
                mPendingHover = cand;
                mPendingSince = now;
            } else if (now - mPendingSince >= 60) {
                mHover = cand;
                reapplyHover();
            }
        }
        if (mActiveUntil != 0 && now > mActiveUntil) {         // 按下闪亮结束
            mActiveUntil = 0;
            reapplyHover();
        }
        synchronized (mInputLock) {
            mLastPanel = mHit.panel;
            mLastHitU = mHit.u;
            mLastHitV = mHit.v;
        }
    }

    private void reapplyHover() {
        for (int i = 0; i < mPanels.size(); i++) {
            Panel p = mPanels.get(i);
            p.setState(p == mHover ? Panel.HOVER : Panel.NORMAL);
        }
    }

    private void drawRayAndCursor(int vpX, int vpY, int vpW, int vpH) {
        if (mGazeTex == 0) return;
        GLES20.glViewport(vpX, vpY, vpW, vpH);
        int prog = DeskGL.program();
        if (prog == 0) return;
        GLES20.glUseProgram(prog);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glUniform1i(DeskGL.uniformTex(), 0);
        GLES20.glUniformMatrix4fv(DeskGL.uniformMVP(), 1, false, mVP, 0);
        float ex, ey, ez;
        if (mHasHit) {
            ex = mHit.px; ey = mHit.py; ez = mHit.pz;          // 只画到命中点(docs/07 §4.1)
        } else {
            ex = mRayO[0] + mRayD[0] * Ray.MISS_LEN;
            ey = mRayO[1] + mRayD[1] * Ray.MISS_LEN;
            ez = mRayO[2] + mRayD[2] * Ray.MISS_LEN;
        }
        // 射线段:相机朝向广告条(相机在原点)
        float mx = (mRayO[0] + ex) / 2f, my = (mRayO[1] + ey) / 2f, mz = (mRayO[2] + ez) / 2f;
        float ax = ex - mRayO[0], ay = ey - mRayO[1], az = ez - mRayO[2];
        float sx = my * az - mz * ay, sy = mz * ax - mx * az, sz = mx * ay - my * ax;
        float sl = (float) Math.sqrt(sx * sx + sy * sy + sz * sz);
        if (sl > 1e-4f) {
            float halfW = 0.004f;
            sx = sx / sl * halfW; sy = sy / sl * halfW; sz = sz / sl * halfW;
            mLineVtx.position(0);
            mLineVtx.put(new float[]{
                    mRayO[0] + sx, mRayO[1] + sy, mRayO[2] + sz, 0f, 0f,
                    ex + sx, ey + sy, ez + sz, 0f, 1f,
                    mRayO[0] - sx, mRayO[1] - sy, mRayO[2] - sz, 0f, 0f,
                    ex - sx, ey - sy, ez - sz, 0f, 1f}).position(0);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, mLineTex);
            GLES20.glUniform4f(DeskGL.uniformTint(), 1f, 1f, 1f, 0.9f);
            GLES20.glVertexAttribPointer(DeskGL.attribPos(), 3, GLES20.GL_FLOAT,
                    false, 20, mLineVtx);
            GLES20.glEnableVertexAttribArray(DeskGL.attribPos());
            GLES20.glVertexAttribPointer(DeskGL.attribUV(), 2, GLES20.GL_FLOAT,
                    false, 20, mLineVtx.position(3));
            GLES20.glEnableVertexAttribArray(DeskGL.attribUV());
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
            mLineVtx.position(0);
        }
        // 光标贴面板表面(docs/07 §4.2):命中点 + 法向微抬, 随面板朝向
        if (mHasHit && mHit.panel != null) {
            float du = (mHit.u - 0.5f) * mHit.panel.drawW();
            float dv = (0.5f - mHit.v) * mHit.panel.drawH();
            Matrix.setIdentityM(mModel, 0);
            Matrix.translateM(mModel, 0, mHit.panel.x, mHit.panel.y, mHit.panel.z);
            Matrix.rotateM(mModel, 0, mHit.panel.yawDeg, 0, 1, 0);
            Matrix.rotateM(mModel, 0, mHit.panel.pitchDeg, 1, 0, 0);
            Matrix.translateM(mModel, 0, du, dv, 0.006f);
            float cs = 0.055f;
            Matrix.scaleM(mModel, 0, cs * mGazeAspect, cs, 1);
            Matrix.multiplyMM(mMVP, 0, mVP, 0, mModel, 0);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, mGazeTex);
            GLES20.glUniformMatrix4fv(DeskGL.uniformMVP(), 1, false, mMVP, 0);
            GLES20.glUniform4f(DeskGL.uniformTint(), 1f, 1f, 1f, 1f);
            FloatBuffer fb = DeskGL.unitQuad();
            GLES20.glVertexAttribPointer(DeskGL.attribPos(), 3, GLES20.GL_FLOAT,
                    false, 20, fb);
            GLES20.glEnableVertexAttribArray(DeskGL.attribPos());
            GLES20.glVertexAttribPointer(DeskGL.attribUV(), 2, GLES20.GL_FLOAT,
                    false, 20, fb.position(3));
            GLES20.glEnableVertexAttribArray(DeskGL.attribUV());
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
            fb.position(0);
        }
    }

    /* ================= 面板位图(华为观感, 沿用 P1) ================= */

    private static final int DockW = 1024, DockH = 288;
    private static final int SideW = 640, SideH = 896;

    private Bitmap panelBase(int w, int h) {
        Bitmap bg = mAm != null ? DeskAssets.readBitmap(mAm, DeskAssets.PANEL_BG) : null;
        Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        if (bg != null) {
            Paint p = new Paint(Paint.FILTER_BITMAP_FLAG);
            c.drawBitmap(bg, null, new RectF(0, 0, w, h), p);
            bg.recycle();
        } else {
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
                c.drawText(rows[i], 64f, 210f + rowH * i + rowH * 0.62f, t);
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
            // 实测(2026-10-08 预览): background_1.png 是白色面板 → 图标/文字用深色
            Paint icon = new Paint(Paint.ANTI_ALIAS_FLAG);
            icon.setColor(Color.argb(235, 42, 42, 48));
            Paint label = new Paint(Paint.ANTI_ALIAS_FLAG);
            label.setColor(Color.argb(200, 60, 60, 66));
            label.setTextSize(40f);
            label.setTextAlign(Paint.Align.CENTER);
            float cy = DockH * 0.40f;
            float s = DockH * 0.34f;
            for (int i = 0; i < n; i++) {
                float cx = cellW * i + cellW / 2f;
                drawGlyph(c, icon, i, cx, cy, s);
                c.drawText(DOCK_ITEMS[i], cx, DockH - 26f, label);
                Paint sep = new Paint(Paint.ANTI_ALIAS_FLAG);
                sep.setColor(Color.argb(70, 40, 40, 46));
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
            case 0:
                float g = s * 0.42f, o = s * 0.16f;
                c.drawRect(cx - g - o, cy - g - o, cx - o, cy - o, p);
                c.drawRect(cx + o, cy - g - o, cx + g + o, cy - o, p);
                c.drawRect(cx - g - o, cy + o, cx - o, cy + g + o, p);
                c.drawRect(cx + o, cy + o, cx + g + o, cy + g + o, p);
                break;
            case 1:
                c.drawCircle(cx, cy, s * 0.8f, p);
                Paint hole = new Paint(Paint.ANTI_ALIAS_FLAG);
                hole.setColor(Color.argb(255, 20, 20, 24));
                c.drawCircle(cx, cy, s * 0.34f, hole);
                c.drawRect(cx - s * 0.12f, cy - s, cx + s * 0.12f, cy - s * 0.62f, p);
                c.drawRect(cx - s * 0.12f, cy + s * 0.62f, cx + s * 0.12f, cy + s, p);
                break;
            case 2:
                c.drawRect(cx - s * 0.85f, cy - s * 0.62f, cx + s * 0.85f, cy + s * 0.55f, p);
                Paint arc = new Paint(Paint.ANTI_ALIAS_FLAG);
                arc.setStyle(Paint.Style.STROKE);
                arc.setStrokeWidth(s * 0.14f);
                arc.setColor(Color.argb(255, 20, 20, 24));
                c.drawLine(cx - s * 0.5f, cy + s * 0.85f, cx + s * 0.5f, cy + s * 0.85f, arc);
                break;
            case 3: {
                Path t = new Path();
                t.moveTo(cx - s * 0.45f, cy - s * 0.75f);
                t.lineTo(cx + s * 0.75f, cy);
                t.lineTo(cx - s * 0.45f, cy + s * 0.75f);
                t.close();
                c.drawPath(t, p);
                break;
            }
            default: {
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
}
