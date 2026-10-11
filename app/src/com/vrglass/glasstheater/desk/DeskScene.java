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
    /**
     * Dock 五格(DES-06 §2.2 重排定案: 媒体库/应用/巨幕/投屏/设置;「返回」格删除——
     * bit5 返回键现成回 HOME, 格位浪费)。索引即点击路由序(dockCellAction)。
     */
    public static final String[] DOCK_ITEMS = {"媒体库", "应用", "巨幕", "投屏", "设置"};

    /** 面板组 */
    public static final int G_HOME = 0, G_LIBRARY = 1, G_SETTINGS = 2, G_CAST = 3;

    /* ---- DES-06 §3.1 token(DES-03 的 3D 转译;位图烘焙用) ---- */
    /** gt_bg_card #1C1C1E @ 88% alpha(浮岛底, 半透明透出环境保留空间感;字面量=纯 JVM 可测, android.jar stub 会炸 clinit) */
    static final int TOK_BG_CARD = 0xE01C1C1E;   // a=224
    /** gt_divider #38383A(常态描边;烘焙时 alpha=255 构成 uHover 琥珀掩码带) */
    static final int TOK_DIVIDER = 0xFF38383A;
    /** gt_text_primary/secondary/tertiary 三级灰(烘焙 alpha≤240, 避开 0.98 掩码阈值) */
    static final int TOK_TXT_P = 0xF0FFFFFF;   // a=240(≤240 避开 0.98 hover 掩码阈)
    static final int TOK_TXT_S = 0xE4AEAEB2;   // a=228
    static final int TOK_TXT_T = 0xCD8E8E93;   // a=205
    /** gt_accent #FF9D3F(选中/激活/hover)与 16% soft(选中行底) */
    static final int TOK_ACCENT = 0xFFFF9D3F;
    static final int TOK_ACCENT_SOFT = 0x29FF9D3F;
    /** gt_warning #FFD60A(HUD 电量 <20%) */
    static final int TOK_WARN = 0xFFFFD60A;

    /** 上层回调(GlassService 实现;service 主线程调用) */
    public interface Host {
        void onLaunchTheater();              // Dock「巨幕」
        void onPlayMedia(int libIndex);      // 媒体库行点击
        void onPointerSrcCycle();            // 设置「控制源」行点击
        void onPhoneRecenter();              // C2: 「回正」行点击(手机源记参考)
        void onLaunchApp(String pkg);        // P3: 应用网格点击
        void onViewPanelReady(ViewPanel vp, android.view.Display d, int w, int h);  // P3: 设置 VD 就绪
        /* ---- DES-06 N1 §5-1/§5-2: 海报墙点击=播当前片 / 左右轻扫=切海报 ---- */
        void onWallTap();                    // 海报墙命中确认
        void onWallSwipe(int dir);           // +1 下一张 / -1 上一张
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
    /**
     * DES-06 N1 §5-1: 视频墙命中代理(纹理=0 → Panel.draw 早退, 零 draw)。
     * 几何=渲染器 drawEye3d 巨幕 quad 同式(mDist=3.0/mScreenDeg=62°, 16:9):
     * halfW=3·tan31°=1.803 → 3.606×2.028m @ z=-3。海报像素本体=DeskMedia 把海报位图
     * 画进渲染器现成输入 Surface(lockCanvas→SurfaceTexture→OES 同一纹理), 本代理只承担
     * 射线命中/光标贴面/点击路由(点击=播当前片, 轻扫=切海报)。
     */
    private Panel mWall;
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
    private volatile long[] mLibDurs;                  // DES-06 §4.3: 行卡时长副行(与 titles 同序同写纪律)
    private volatile int mResumeIdx = -1;              // N1: PlayHistory 断点行(置顶行)
    private volatile long mResumeMs;
    /* ---- P3: 应用网格 + 电量 HUD ---- */
    private volatile String[] mAppNames, mAppPkgs;     // DEV-T1(A1 同类): 主线程写(setApps)/GL 读(drawAppsGrid/maxAppPage)
    private volatile android.graphics.Bitmap[] mAppIcons;   // DEV-T1(N3): 图标线程写/GL 读, 仅 mAppsPending volatile 不保数组引用可见
    private volatile boolean[] mAppVd;                 // DES-06 N3: VD 可上镜角标(主线程 setApps 算好/GL 只读)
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
    /* ---- DES-06 §5-3: 设置 ViewPanel 显隐 + Dock 激活格重绘(事件频度, 非每帧) ---- */
    private volatile boolean mVpShown = true;          // 显隐意图(GL 淡出完成后才真正跳过绘制)
    private volatile float mVpAlpha = 1f;              // 面板渐变乘子(GL 读写)
    private volatile int mVpAnim;                      // 0 无 1 淡出 2 淡入(GL 读写)
    private volatile boolean mDockPending;             // Dock 位图重绘请求(激活格变化)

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
        if (bit == 5) {                              // 返回 → 收设置面板(DES-06 §5-3), 否则回 HOME 组
            if (mVpShown) toggleViewPanel();
            else if (mGroup != G_HOME) switchGroup(G_HOME);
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
            switch (dockCellAction(idx)) {
                case ACT_LIBRARY: switchGroup(G_LIBRARY); break;
                case ACT_HOME: switchGroup(G_HOME); break;
                case ACT_CAST: switchGroup(G_CAST); break;
                case ACT_THEATER:
                    if (mHost != null) mHost.onLaunchTheater();
                    break;
                default: toggleViewPanel(); break;   // DES-06 §5-3: 「设置」=ViewPanel 显隐
            }
        } else if (p == mViewPanel) {
            // P3: 设置 ViewPanel 射线确认 → MotionEvent 注入(滑条拖动沿途 MOVE)
            if (mViewPanel != null) {
                mVpPressed = true;
                mViewPanel.dispatchTouch(u, v, android.view.MotionEvent.ACTION_DOWN);
            }
        } else if (p == mWall) {
            // DES-06 §5-1: 海报墙点击=播当前海报片(命中区=整墙, 无需 UV 细分)
            if (mHost != null) mHost.onWallTap();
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

    /* ---- DES-06 §5-3: Dock「设置」=ViewPanel 显隐(alpha 渐变复用 150/200ms 节奏)
     *  动作常量包私有(单测 DeskDesk3dTest 断言路由映射;static final 不可变) ---- */
    static final int ACT_LIBRARY = 0, ACT_HOME = 1, ACT_THEATER = 2, ACT_CAST = 3, ACT_PANEL = 4;

    /** Dock 格→动作映射(纯函数, 单测钉住重排后的路由序) */
    static int dockCellAction(int cell) {
        switch (cell) {
            case 0: return ACT_LIBRARY;   // 媒体库
            case 1: return ACT_HOME;      // 应用(主页网格)
            case 2: return ACT_THEATER;   // 巨幕
            case 3: return ACT_CAST;      // 投屏
            default: return ACT_PANEL;    // 设置=面板显隐
        }
    }

    /** 当前 Dock 激活格(琥珀描边+图标;-1=无)。组切换/面板显隐后重绘 Dock 位图。 */
    private int dockActiveCell() {
        if (mGroup == G_LIBRARY) return 0;
        if (mGroup == G_HOME) return 1;
        if (mGroup == G_CAST) return 3;
        if (mVpShown) return 4;
        return -1;
    }

    private void toggleViewPanel() {
        mVpShown = !mVpShown;
        mVpAnim = mVpShown ? 2 : 1;   // 2=淡入(先显后渐) 1=淡出(渐完再隐)
        if (mVpShown) mVpAlpha = 0f;
        mDockPending = true;          // Dock 激活格随显隐重绘
    }

    /** P4: 触摸板滑动 → 应用网格翻页 / 海报墙轻扫切海报(dx<0 左滑=下一张;docs/07 §4.4 管线) */
    public void onTouch(int x, int y, boolean contact) {
        if (!contact) { mLastTouchX = -1; return; }
        if (mLastTouchX >= 0 && mAnimPhase == 0) {
            int dx = x - mLastTouchX;
            long now = android.os.SystemClock.uptimeMillis();
            if (Math.abs(dx) > 45 && now - mLastFlipMs > 400) {
                Panel last;
                synchronized (mInputLock) { last = mLastPanel; }
                if (last == mWall) {                     // DES-06 §5-2: 作用域=海报墙命中 → 切海报
                    if (mHost != null) mHost.onWallSwipe(dx < 0 ? 1 : -1);
                } else if (mGroup == G_HOME) {           // 现状: 主页组 → 应用网格翻页
                    int max = maxAppPage();
                    int np = mAppPage + (dx < 0 ? 1 : -1);
                    if (np >= 0 && np <= max && np != mAppPage) {
                        mAppPage = np;
                        mAppsPending = true;           // GL 帧头重建当前页
                        mGroupAlpha = 0.2f;            // 轻渐变
                        mAnimPhase = 2;
                    }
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
        setLibrary(titles, null, -1, 0);
    }

    /** DES-06 §4.3/N1: 含时长副行与断点行(PlayHistory 首条已由 DeskMedia 置顶到 0 行)。 */
    public void setLibrary(String[] titles, long[] durMs, int resumeIdx, long resumeMs) {
        mLibTitles = titles;
        mLibDurs = durMs;
        mResumeIdx = resumeIdx;
        mResumeMs = resumeMs;
        mRelibPending = true;
    }

    /** P3: 应用清单(名字+包名对齐;图标后台线程加载, 完成后重建 HOME 左) */
    public void setApps(String[] names, String[] pkgs) {
        setApps(names, pkgs, null);
    }

    /** DES-06 N3: 含 VD 可上镜角标(宿主经 LauncherApps.vdUsable 预计算, 与 tryLaunchVd
     *  守卫同源;desk 包不依赖 VdSession——宿主同包可见性收口)。 */
    public void setApps(String[] names, String[] pkgs, boolean[] vdUsable) {
        mAppNames = names;
        mAppPkgs = pkgs;
        mAppVd = vdUsable;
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

    /** DES-VR01 K2(P3 迭代四): 巨幕世界尺寸不变语义——幕布恒 3.606×2.028m(半宽 1.803m,
     *  DES-06 N1 定案), 距离 z 对应水平张角 2·atan(1.803/z);z=3.0 回落 62f 逐位同旧
     *  (renderer mDist 单独改距离是「角锁定」: 张角不变→画面零变化, 插镜实证)。
     *  GlassService.applywallz 与 DeskPreviewActivity 预览同源调用本方法。 */
    public static float wallScreenDeg(float z) {
        if (Math.abs(z - 3.0f) <= 0.01f) return 62f;
        return (float) Math.toDegrees(2.0 * Math.atan2(1.803f, z));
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
        // DES-06 N1 §5-1: 视频墙命中代理(无纹理, 不产生 draw call)
        // DES-VR01 K2(P3 B2): 巨幕虚拟距离单源读 VrGlRenderer.WALL_Z(命中代理 z=-WALL_Z,
        // 渲染器投影 mDist=+WALL_Z 同源, 禁两处硬编码;默认 3.0=逐位同旧)
        mWall = new Panel(0f, 0f, -com.vrglass.glasstheater.VrGlRenderer.wallZ(), 3.606f, 2.028f, 0f, 0f);
        Bitmap d = drawDockBitmap();
        if (d != null) mDock.setTexture(texOf(d), DockW, DockH);
        rebuildGroupTex();
        mPanels.add(mDock);
        mPanels.add(mLeft);
        mPanels.add(mViewPanel);
        mPanels.add(mHud);
        mPanels.add(mWall);
    }

    /** P3: 电量 HUD 位图(DES-06 §4.2: 深色浮岛同底样式;任一电量 <20% → gt_warning) */
    private static final int HudW = 512, HudH = 76;
    private Bitmap drawHudBitmap() {
        Bitmap b = Bitmap.createBitmap(HudW, HudH, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(TOK_BG_CARD);
        float rad = 24f;
        RectF rr = new RectF(4, 4, HudW - 4, HudH - 4);
        c.drawRoundRect(rr, rad, rad, p);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(2f);
        p.setColor(TOK_DIVIDER);
        c.drawRoundRect(rr, rad, rad, p);
        Paint t = new Paint(Paint.ANTI_ALIAS_FLAG);
        t.setColor(lowBatt(mHudText) ? TOK_WARN : TOK_TXT_P);   // DES-06 §3.1: 低电量语义色
        t.setTextSize(40f);
        t.setTextAlign(Paint.Align.CENTER);
        c.drawText(mHudText, HudW / 2f, HudH * 0.68f, t);
        return b;
    }

    /** HUD 文本内任一「NN%」≤20 → true(纯函数, 单测钉住)。 */
    static boolean lowBatt(String hud) {
        if (hud == null) return false;
        for (int i = 0; i < hud.length(); i++) {
            if (hud.charAt(i) != '%') continue;
            int j = i - 1, v = 0, mul = 1;
            while (j >= 0 && hud.charAt(j) >= '0' && hud.charAt(j) <= '9') {
                v += (hud.charAt(j) - '0') * mul;
                mul *= 10;
                j--;
            }
            if (mul > 1 && v <= 20) return true;
        }
        return false;
    }

    private void applyGroupTex() {
        int g = mGroup;
        if (mLeft != null && mTexL[g] != 0) {
            mLeft.setTexture(mTexL[g], SideW, SideH);
        }
        mDockPending = true;   // DES-06 §4.2: 激活格随当前组切换(琥珀描边+图标两态)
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
            t.setColor(TOK_TXT_S);
            t.setTextSize(36f);
            c.drawText("应用", 56f, 110f, t);
            Paint pg = new Paint(Paint.ANTI_ALIAS_FLAG);
            pg.setColor(TOK_TXT_T);
            pg.setTextSize(28f);
            pg.setTextAlign(Paint.Align.RIGHT);
            int max = maxAppPage();
            c.drawText((mAppPage + 1) + "/" + (max + 1) + (max > 0 ? "  ←滑" : ""),
                    SideW - 48f, 110f, pg);
            Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
            line.setColor(TOK_DIVIDER);
            line.setStrokeWidth(2f);
            c.drawLine(48f, 148f, SideW - 48f, 148f, line);
            Paint lb = new Paint(Paint.ANTI_ALIAS_FLAG);
            lb.setColor(TOK_TXT_P);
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
                    ph.setColor(has ? TOK_TXT_T : TOK_DIVIDER);
                    ph.setAlpha(has ? 70 : 40);
                    c.drawCircle(cx, cy, 52f, ph);
                }
                String nm = has ? mAppNames[idx] : "";
                boolean vd = mAppVd != null && idx < mAppVd.length && mAppVd[idx];
                if (nm.length() > 9) nm = nm.substring(0, 9);
                if (has && !vd) {   // DES-06 N3: 仅手机应用=灰点+「·手机」副行缀(三级灰名)
                    lb.setColor(TOK_TXT_T);
                    if (nm.length() > 7) nm = nm.substring(0, 7);
                    nm = nm + "·手机";
                } else {
                    lb.setColor(TOK_TXT_P);
                }
                c.drawText(nm, cx, top + rh * (i / 2) + rh - 26f, lb);
                if (has) {   // N3 角标: 右上 8dp 琥珀点(VD 可上镜)/灰点(仅手机)
                    Paint dot = new Paint(Paint.ANTI_ALIAS_FLAG);
                    dot.setColor(vd ? TOK_ACCENT : TOK_TXT_T);
                    c.drawCircle(cx + 46f, cy - 46f, 9f, dot);
                }
            }
            return b;
        } catch (Throwable e) {
            return null;
        }
    }

    private Bitmap sideBitmapFor(int group) {
        switch (group) {
            case G_HOME: return drawAppsGrid();
            case G_LIBRARY:
                return drawLibraryBitmap();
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
        stepVpAnim();
        if (mRelibPending) { mRelibPending = false; rebuildGroupTex(); }
        if (mResetPending) { mResetPending = false; rebuildGroupTex(); }
        if (mAppsPending) { mAppsPending = false; rebuildGroupTex(); }
        if (mDockPending) {
            mDockPending = false;
            if (mDock != null) {                        // DES-06 §4.2: Dock 激活格两态(烘焙位图切换)
                int old = mDock.getTexture();
                mDock.setTexture(texOf(drawDockBitmap()), DockW, DockH);
                if (old != 0) DeskGL.deleteTextureLater(old);
            }
        }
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
        if (mViewPanel != null && mVpAlpha > 0.02f) {
            maybeVpMove();                                     // 按压中沿途 MOVE(~30Hz)
            mViewPanel.setAlphaMul(mVpAlpha);                  // DES-06 §5-3: 显隐渐变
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

    /** DES-06 §5-3: ViewPanel 显隐渐变步进(与组渐变同节奏:150ms 出 / 200ms 入)。
     *  帧间隔由 stepGroupAnim 统一测得写入 mFrameDt(其先更新 mLastFrameNs, 本方法须后跑)。 */
    private void stepVpAnim() {
        if (mVpAnim == 1) {
            mVpAlpha -= mFrameDt / 150f;
            if (mVpAlpha <= 0f) { mVpAlpha = 0f; mVpAnim = 0; }
        } else if (mVpAnim == 2) {
            mVpAlpha += mFrameDt / 200f;
            if (mVpAlpha >= 1f) { mVpAlpha = 1f; mVpAnim = 0; }
        }
    }

    private float mFrameDt = 16f;

    /** P4: 组渐变步进(帧间隔驱动;150ms 出 / 200ms 入) */
    private void stepGroupAnim() {
        long now = android.os.SystemClock.uptimeMillis();
        long dt = mLastFrameNs == 0 ? 16 : Math.min(100, now - mLastFrameNs);
        mLastFrameNs = now;
        mFrameDt = dt;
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
        // DES-VR01 K2(P3 B2): WALL_Z 广播改距离后, 命中代理在 GL 线程本帧原位重建
        // (Panel z final;仅替换代理 Panel 自身, 渲染投影侧 mDist 逐帧同源读, 零时序触碰)
        float wantZ = -com.vrglass.glasstheater.VrGlRenderer.wallZ();
        if (mWall != null && Math.abs(wantZ - mWall.z) > 0.01f) {
            mPanels.remove(mWall);
            mWall = new Panel(0f, 0f, wantZ, 3.606f, 2.028f, 0f, 0f);
            mPanels.add(mWall);
        }
        synchronized (mInputLock) {
            Ray.qRotInto(mHeadQ, Ray.ANCHOR, mRayO);
            Ray.qRotInto(mHandleQ, Ray.FORWARD, mRayD);
        }
        mHasHit = false;
        mHit.panel = null;
        for (int i = 0; i < mPanels.size(); i++) {
            Panel p = mPanels.get(i);
            if (p == mViewPanel && mVpAlpha <= 0.05f) continue;   // DES-06 §5-3: 面板隐藏期不参与命中(数学零改动)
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
        GLES20.glUniform4f(DeskGL.uniformHover(), 0f, 0f, 0f, 0f);   // 射线/光标不进 hover 掩码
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
            // DES-06 §3.1: 光标环 gt_accent 着色(Gaze_1 白环 × 琥珀 tint, uniform 零重烘焙)
            GLES20.glUniform4f(DeskGL.uniformTint(), 1f, Panel.HOVER_G, Panel.HOVER_B, 1f);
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

    /* ================= 面板位图(DES-06 深色提纯浮岛, 全自绘) ================= */

    private static final int DockW = 1024, DockH = 288;
    private static final int SideW = 640, SideH = 896;

    /**
     * 浮岛底样式(DES-06 §3.1/§4.2):底 gt_bg_card #1C1C1E@88% 半透明透出环境 + gt_divider
     * 描边(线宽按画布宽归一:640 画布 2px / 1024 画布 3px, 镜内 ≈1 物理像素的发丝线)。
     * 描边 alpha=255、面 alpha=224 —— 255 带即 hover 琥珀 uniform 的着色器掩码(DeskGL), 零重烘焙。
     * 原华为 background_1.png(白面板)退役:DES-06 §3.2「继续自绘深化」路线, 常量保留仅作接口。
     */
    private Bitmap panelBase(int w, int h) {
        Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        float rad = h / 12f;
        p.setColor(TOK_BG_CARD);
        c.drawRoundRect(new RectF(4, 4, w - 4, h - 4), rad, rad, p);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(Math.max(2f, w / 320f));
        p.setColor(TOK_DIVIDER);
        c.drawRoundRect(new RectF(4, 4, w - 4, h - 4), rad, rad, p);
        return b;
    }

    /** 侧板通用位图(标题=二级灰 36px, 行=一级白 44px;行几何与 rowOf 精确对齐, DEV-T2 钉住) */
    private Bitmap drawSideBitmap(String title, String[] rows) {
        try {
            Bitmap b = panelBase(SideW, SideH);
            Canvas c = new Canvas(b);
            Paint t = new Paint(Paint.ANTI_ALIAS_FLAG);
            t.setColor(TOK_TXT_S);
            t.setTextSize(36f);
            c.drawText(title, 56f, 110f, t);
            Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
            line.setColor(TOK_DIVIDER);
            line.setStrokeWidth(2f);
            c.drawLine(48f, 148f, SideW - 48f, 148f, line);
            t.setTextSize(44f);
            t.setColor(TOK_TXT_P);
            float rowH = (SideH - 210f) / rows.length;
            for (int i = 0; i < rows.length; i++) {
                c.drawText(rows[i], 64f, 210f + rowH * i + rowH * 0.62f, t);
            }
            return b;
        } catch (Throwable e) {
            return null;
        }
    }

    /**
     * 媒体库行卡(DES-06 §4.3 信息层级):片名 44px 一级白 + 序号 28px 三级灰;
     * 行高沿用 rowOf 几何(4 行;8 行版与 DEV-T2 行判定/网格命中区冲突, P1 单独议)。
     * N1 批接 DeskMedia 后追加时长副行与断点琥珀行。
     */
    private Bitmap drawLibraryBitmap() {
        try {
            String[] t = mLibTitles;
            Bitmap b = panelBase(SideW, SideH);
            Canvas c = new Canvas(b);
            Paint title = new Paint(Paint.ANTI_ALIAS_FLAG);
            title.setColor(TOK_TXT_S);
            title.setTextSize(36f);
            c.drawText("媒体库", 56f, 110f, title);
            Paint pg = new Paint(Paint.ANTI_ALIAS_FLAG);
            pg.setColor(TOK_TXT_T);
            pg.setTextSize(28f);
            pg.setTextAlign(Paint.Align.RIGHT);
            if (t == null) {
                c.drawText("扫描中…", SideW - 48f, 110f, pg);
                return b;
            }
            if (t.length == 0) {   // DES-06 §4.3 空态
                Paint empty = new Paint(Paint.ANTI_ALIAS_FLAG);
                empty.setColor(TOK_TXT_T);
                empty.setTextSize(32f);
                empty.setTextAlign(Paint.Align.CENTER);
                c.drawText("媒体库为空 · 可在手机 App 添加", SideW / 2f, SideH / 2f, empty);
                return b;
            }
            pg.setTextAlign(Paint.Align.LEFT);
            Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
            line.setColor(TOK_DIVIDER);
            line.setStrokeWidth(2f);
            c.drawLine(48f, 148f, SideW - 48f, 148f, line);
            Paint num = new Paint(Paint.ANTI_ALIAS_FLAG);
            num.setColor(TOK_TXT_T);
            num.setTextSize(28f);
            Paint name = new Paint(Paint.ANTI_ALIAS_FLAG);
            name.setColor(TOK_TXT_P);
            name.setTextSize(44f);
            Paint sub = new Paint(Paint.ANTI_ALIAS_FLAG);
            sub.setTextSize(28f);
            float rowH = (SideH - 210f) / 4f;
            for (int i = 0; i < 4; i++) {
                String s = i < t.length ? t[i] : "——";
                if (s.length() > 11) s = s.substring(0, 11) + "…";
                float rowTop = 210f + rowH * i;
                c.drawText(String.valueOf(i + 1), 56f, rowTop + rowH * 0.58f, num);
                c.drawText(s, 118f, rowTop + rowH * 0.50f, name);
                if (i < t.length) {   // DES-06 §4.3: 副行=时长(三级灰);断点行=「▶ 看到 mm:ss」琥珀
                    boolean resume = i == mResumeIdx;
                    sub.setColor(resume ? TOK_ACCENT : TOK_TXT_T);
                    if (resume) {
                        sub.setTextAlign(Paint.Align.LEFT);
                        c.drawText("▶ 看到 " + DeskMedia.mmss(mResumeMs), 118f,
                                rowTop + rowH * 0.84f, sub);
                    } else {
                        long dur = mLibDurs != null && i < mLibDurs.length ? mLibDurs[i] : 0;
                        sub.setTextAlign(Paint.Align.RIGHT);
                        if (dur > 0) c.drawText(DeskMedia.mmss(dur), SideW - 48f,
                                rowTop + rowH * 0.84f, sub);
                    }
                }
                if (i < 3) c.drawLine(48f, 210f + rowH * (i + 1), SideW - 48f,
                        210f + rowH * (i + 1), line);
            }
            return b;
        } catch (Throwable e) {
            return null;
        }
    }

    /**
     * Dock 位图(DES-06 §4.2 重排定案):五格 媒体库/应用/巨幕/投屏/设置。
     * 激活格=琥珀描边圆角框+图标 gt_accent(dockActiveCell, 烘焙两态位图切换——事件频度重绘,
     * 组切换/面板显隐时走 mDockPending);非激活图标/文字=三级灰。深色底由 panelBase 出。
     */
    private Bitmap drawDockBitmap() {
        try {
            Bitmap b = panelBase(DockW, DockH);
            Canvas c = new Canvas(b);
            int n = DOCK_ITEMS.length;
            float cellW = DockW / (float) n;
            int active = dockActiveCell();
            Paint icon = new Paint(Paint.ANTI_ALIAS_FLAG);
            icon.setColor(TOK_TXT_T);
            Paint iconActive = new Paint(Paint.ANTI_ALIAS_FLAG);
            iconActive.setColor(TOK_ACCENT);
            iconActive.setAlpha(240);
            Paint label = new Paint(Paint.ANTI_ALIAS_FLAG);
            label.setColor(TOK_TXT_S);
            label.setTextSize(40f);
            label.setTextAlign(Paint.Align.CENTER);
            Paint labelActive = new Paint(label);
            labelActive.setColor(TOK_ACCENT);
            float cy = DockH * 0.40f;
            float s = DockH * 0.34f;
            for (int i = 0; i < n; i++) {
                float cx = cellW * i + cellW / 2f;
                boolean on = i == active;
                if (on) {   // 激活格: 琥珀描边圆角框(烘焙态)
                    Paint hl = new Paint(Paint.ANTI_ALIAS_FLAG);
                    hl.setStyle(Paint.Style.STROKE);
                    hl.setStrokeWidth(4f);
                    hl.setColor(TOK_ACCENT);
                    c.drawRoundRect(new RectF(cellW * i + 22f, 22f, cellW * (i + 1) - 22f,
                            DockH - 22f), 36f, 36f, hl);
                }
                drawGlyph(c, on ? iconActive : icon, i, cx, cy, s);
                c.drawText(DOCK_ITEMS[i], cx, DockH - 26f, on ? labelActive : label);
                Paint sep = new Paint(Paint.ANTI_ALIAS_FLAG);
                sep.setColor(TOK_DIVIDER);
                sep.setAlpha(160);
                sep.setStrokeWidth(2f);
                if (i > 0) c.drawLine(cellW * i, DockH * 0.12f, cellW * i, DockH * 0.82f, sep);
            }
            return b;
        } catch (Throwable e) {
            return null;
        }
    }

    /**
     * 极简线条图标(desk-alpha1 自绘延续;DES-06 重排后语义序:0 媒体库(胶片条)
     * 1 应用(四宫格) 2 巨幕(播放) 3 投屏(屏+底座) 4 设置(齿轮))。
     */
    private void drawGlyph(Canvas c, Paint p, int which, float cx, float cy, float s) {
        switch (which) {
            case 0: {   // 媒体库: 胶片条(圆角矩形+两侧齿孔+中缝)
                Paint st = new Paint(p);
                st.setStyle(Paint.Style.STROKE);
                st.setStrokeWidth(s * 0.14f);
                st.setStrokeJoin(Paint.Join.ROUND);
                c.drawRoundRect(new RectF(cx - s * 0.8f, cy - s * 0.55f,
                        cx + s * 0.8f, cy + s * 0.55f), s * 0.16f, s * 0.16f, st);
                c.drawLine(cx - s * 0.42f, cy - s * 0.55f, cx - s * 0.42f, cy + s * 0.55f, st);
                c.drawLine(cx + s * 0.42f, cy - s * 0.55f, cx + s * 0.42f, cy + s * 0.55f, st);
                break;
            }
            case 1:
                float g = s * 0.42f, o = s * 0.16f;
                c.drawRoundRect(new RectF(cx - g - o, cy - g - o, cx - o, cy - o), 6f, 6f, p);
                c.drawRoundRect(new RectF(cx + o, cy - g - o, cx + g + o, cy - o), 6f, 6f, p);
                c.drawRoundRect(new RectF(cx - g - o, cy + o, cx - o, cy + g + o), 6f, 6f, p);
                c.drawRoundRect(new RectF(cx + o, cy + o, cx + g + o, cy + g + o), 6f, 6f, p);
                break;
            case 2: {   // 巨幕: 圆角屏+播放三角
                Paint st = new Paint(p);
                st.setStyle(Paint.Style.STROKE);
                st.setStrokeWidth(s * 0.14f);
                st.setStrokeJoin(Paint.Join.ROUND);
                c.drawRoundRect(new RectF(cx - s * 0.85f, cy - s * 0.62f,
                        cx + s * 0.85f, cy + s * 0.62f), s * 0.14f, s * 0.14f, st);
                Path t = new Path();
                t.moveTo(cx - s * 0.18f, cy - s * 0.26f);
                t.lineTo(cx + s * 0.30f, cy);
                t.lineTo(cx - s * 0.18f, cy + s * 0.26f);
                t.close();
                c.drawPath(t, p);
                break;
            }
            case 3: {   // 投屏: 屏+发射弧
                Paint st = new Paint(p);
                st.setStyle(Paint.Style.STROKE);
                st.setStrokeWidth(s * 0.14f);
                st.setStrokeJoin(Paint.Join.ROUND);
                c.drawRoundRect(new RectF(cx - s * 0.8f, cy - s * 0.75f,
                        cx + s * 0.8f, cy + s * 0.30f), s * 0.14f, s * 0.14f, st);
                c.drawLine(cx - s * 0.5f, cy + s * 0.7f, cx + s * 0.5f, cy + s * 0.7f, st);
                c.drawCircle(cx, cy - s * 0.22f, s * 0.13f, p);
                break;
            }
            default: {  // 设置: 齿轮(描边环+齿;全 alpha≤240 不进 hover 掩码带)
                Paint st = new Paint(p);
                st.setStyle(Paint.Style.STROKE);
                st.setStrokeWidth(s * 0.16f);
                c.drawCircle(cx, cy, s * 0.42f, st);
                for (int k = 0; k < 8; k++) {
                    double a = k * Math.PI / 4f;
                    float x1 = cx + (float) Math.cos(a) * s * 0.58f;
                    float y1 = cy + (float) Math.sin(a) * s * 0.58f;
                    float x2 = cx + (float) Math.cos(a) * s * 0.78f;
                    float y2 = cy + (float) Math.sin(a) * s * 0.78f;
                    c.drawLine(x1, y1, x2, y2, st);
                }
                break;
            }
        }
    }
}
