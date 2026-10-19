package com.vrglass.glasstheater;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.text.TextPaint;
import android.text.TextUtils;
import android.view.View;

/**
 * 眼镜 2D 桌面(V4,DEV-DESK2D,DES-04 v2「夜航提纯」):SBS-B 几何与 V3 一致——内容画在
 * 1600x1600 逻辑坐标,左右半区 ±90° 旋转,CONTENT_SCALE 不动,TestPadView 共用 drawCross。
 * 四层 IA(DES-04 §1.1):氛围层(字标/日期/260px 时钟+静态光晕) → 媒体区(继续观看卡+4 卡轨+页控)
 * → 手机桥(ghost 两格:投眼镜/应用) → Dock 四格 → 状态/引导一行。
 * 浮层:亮度托盘(§4.1 #12)/应用网格全屏覆盖层(§4.2)。
 * 功耗红线(DES-04 §7.1):零常驻动画——重绘仅 1Hz 时钟 tick + 指针交互 + 事件驱动单帧。
 * 命中区域表(§5):绘制与命中共用同一份 bounds 常量,杜绝两处坐标漂移;
 * hitTest/hitMode 保留为 hit() 委托(StandbyPreviewActivity 兼容)。
 */
public class StandbyView extends View {
    public static final int S = 1600;

    /* ---- DES-04 §3.1 色值 token 表(Canvas 端以常量落位,注释标 token 名;RES 收敛共享常量类时再迁移) ---- */
    static final int GT_BG = 0xFF000000;        // gt_bg_base(屏幕直画路径 / 按钮底色)
    /**
     * 离屏渲染时的底色 —— **全透明**（2026-10-19）。
     *
     * <p>2D 待机位图现在会被贴到 3D 空间的巨幕上，四周要透出背后的环境球星空。
     * 若沿用不透明 {@link #GT_BG}，黑底会整块遮住背景，居中留边就失去意义。
     * {@code SRC} 模式先清成全透明，后续 drawContent 只画真实内容。
     */
    static final int GT_BG_CLEAR = 0x00000000;
    static final int GT_CARD = 0xFF1C1C1E;      // gt_bg_card
    static final int GT_CARD_ALT = 0xFF2C2C2E;  // gt_bg_card_alt
    static final int GT_DIV = 0xFF38383A;       // gt_divider
    static final int GT_TXT = 0xFFFFFFFF;       // gt_text_primary
    static final int GT_TXT2 = 0xFFAEAEB2;      // gt_text_secondary
    static final int GT_TXT3 = 0xFF8E8E93;      // gt_text_tertiary
    static final int GT_ACC = 0xFFFF9D3F;       // gt_accent
    static final int GT_ACC_SOFT = 0x29FF9D3F;  // gt_accent_soft
    static final int GT_WARN = 0xFFFFD60A;      // gt_warning

    /* ---- 命中区域 id(DES-04 §2 数据结构) ---- */
    public static final int R_NONE = 0, R_MODE = 1, R_OFF = 2, R_BRI = 3, R_TEST = 4,
            R_BRI0 = 5, R_BRI1 = 6, R_BRI2 = 7, R_BRI3 = 8,
            R_HIST = 9, R_MED0 = 10, R_MED1 = 11, R_MED2 = 12, R_MED3 = 13,
            R_PGL = 14, R_PGR = 15,
            R_MIRROR = 16, R_APPS = 17,                    // 手机桥两格
            R_APP0 = 20, R_APP7 = 27;                      // 应用网格覆盖层(浮层态才命中)

    /* ---- 状态行语义槽(DES-04 F8:引导优先于状态,一次只说一件事) ---- */
    public static final int STATUS_STATE = 0;   // 三级灰状态摘要
    public static final int STATUS_GUIDE = 1;   // 琥珀引导(DES-01 ④)
    public static final int STATUS_WARN = 2;    // 警示黄(USB 待授权类待办)

    /* ---- bounds 常量(绘制与命中共用;DES-04 §4.1/§5) ---- */
    private static final RectF RG_MODE = new RectF(140, 1290, 440, 1405);
    private static final RectF RG_OFF = new RectF(480, 1290, 780, 1405);   // §5 表写 740,与 §4.1 #14 四格 x=480 w=300 矛盾,取绘制定义 780(报告已记)
    private static final RectF RG_BRI = new RectF(820, 1290, 1120, 1405);
    private static final RectF RG_TEST = new RectF(1160, 1290, 1460, 1405);
    private static final RectF RG_MIRROR = new RectF(140, 1155, 780, 1255);
    private static final RectF RG_APPS = new RectF(820, 1155, 1460, 1255);
    private static final RectF RG_HIST = new RectF(180, 620, 1420, 790);
    private static final RectF RG_TRAY = new RectF(260, 960, 1340, 1095);
    private static final RectF RG_PGL = new RectF(1220, 540, 1290, 610);
    private static final RectF RG_PGR = new RectF(1300, 540, 1370, 610);
    private static final RectF RG_PGL_OV = new RectF(1220, 85, 1290, 155);
    private static final RectF RG_PGR_OV = new RectF(1300, 85, 1370, 155);
    private static final RectF[] RG_BRI_PILL = {
            new RectF(260, 992, 500, 1062), new RectF(540, 992, 780, 1062),
            new RectF(820, 992, 1060, 1062), new RectF(1100, 992, 1340, 1062)};
    private static final String[] BRI_LABELS = {"15%", "40%", "70%", "100%"};

    /* ---- 数据(服务侧/预览 harness 喂给) ---- */
    private String mClock = "--:--", mClockSec = "";
    private String mDate = "";
    private String mStatus = "";
    private int mStatusKind = STATUS_STATE;
    private String mModeLabel = "进 VR 桌面";                       // Dock 模式格二态
    private int mBriPct = 100;                                     // 当前亮度(托盘激活态+Dock 标签)
    private String[] mMedTitles = new String[0];                   // 媒体轨(最新在前)
    private long[] mMedDurs = new long[0];
    private int mMedPage;
    private String mHistTitle, mHistPath;                          // 继续观看(预览 harness 只喂 title)
    private long mHistPos, mHistDur;
    private String[] mAppNames = new String[0];                    // 应用网格(与 LauncherApps 同构)
    private String[] mAppPkgs = new String[0];
    private int mAppPage;
    private boolean mTrayOpen, mAppOverlay;

    private float mPtrX = S / 2f, mPtrY = S / 2f;
    private boolean mPtrOn, mPtrPressed;
    private int mFlashId;                                          // flashButton/flashMode 泛化为 flashRegion(id)
    private long mFlashUntil;
    private int mHover = R_NONE;                                   // 本帧悬停区域(draw 帧首算一次,避免逐元素重复命中)

    /* ---- Paint(按角色一次性分配) ---- */
    private final Paint mWord = new Paint(Paint.ANTI_ALIAS_FLAG);      // 字标 28px
    private final Paint mDateP = new Paint(Paint.ANTI_ALIAS_FLAG);     // 日期 42px
    private final Paint mClockP = new Paint(Paint.ANTI_ALIAS_FLAG);    // 时钟 260px sans-serif-light
    private final Paint mSecP = new Paint(Paint.ANTI_ALIAS_FLAG);      // 秒 90px
    private final Paint mSecTitle = new Paint(Paint.ANTI_ALIAS_FLAG);  // 节标题 36px
    private final Paint mCount = new Paint(Paint.ANTI_ALIAS_FLAG);     // 页计数 30px
    private final Paint mHistLbl = new Paint(Paint.ANTI_ALIAS_FLAG);   // 继续观看标签 30px
    private final TextPaint mHistTt = new TextPaint(Paint.ANTI_ALIAS_FLAG);    // 〃 片名 44px(ellipsize 需 TextPaint)
    private final Paint mHistTm = new Paint(Paint.ANTI_ALIAS_FLAG);    // 〃 时间 32px
    private final TextPaint mCardTt = new TextPaint(Paint.ANTI_ALIAS_FLAG);    // 媒体卡片名 36px(ellipsize 需 TextPaint)
    private final Paint mCardSub = new Paint(Paint.ANTI_ALIAS_FLAG);   // 〃 副行 30px
    private final TextPaint mAppName = new TextPaint(Paint.ANTI_ALIAS_FLAG);   // 覆盖层应用名 34px(§4.2 O4b)
    private final Paint mMono = new Paint(Paint.ANTI_ALIAS_FLAG);      // 封面 monogram 100px
    private final Paint mAppMono = new Paint(Paint.ANTI_ALIAS_FLAG);   // 应用标识 88px
    private final Paint mPill = new Paint(Paint.ANTI_ALIAS_FLAG);      // 托盘档位 34px
    private final Paint mDockP = new Paint(Paint.ANTI_ALIAS_FLAG);     // Dock 标签 38px
    private final Paint mBriT = new Paint(Paint.ANTI_ALIAS_FLAG);      // 手机桥主标 36px
    private final Paint mBriS = new Paint(Paint.ANTI_ALIAS_FLAG);      // 〃 副行 26px
    private final Paint mStatusP = new Paint(Paint.ANTI_ALIAS_FLAG);   // 状态行 34px
    private final Paint mHint = new Paint(Paint.ANTI_ALIAS_FLAG);      // 覆盖层底部提示 30px
    private final Paint mOvTitle = new Paint(Paint.ANTI_ALIAS_FLAG);   // 覆盖层标题 44px
    private final Paint mBox = new Paint(Paint.ANTI_ALIAS_FLAG);       // 盒子填充/描边共用
    private final Paint mArrow = new Paint(Paint.ANTI_ALIAS_FLAG);     // 翻页箭头折线 stroke 8
    private final Paint mHalo = new Paint(Paint.ANTI_ALIAS_FLAG);      // 静态光晕(§3.1 特批)
    private final Paint mPtr = new Paint(Paint.ANTI_ALIAS_FLAG);       // 指针(现样,绿)
    private final Paint mPtrDot = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF mProgTrack = new RectF(230, 752, 1370, 758);   // 继续观看进度轨
    private final RectF mProgFill = new RectF();                       // 〃 填充(按 pos/dur)

    public StandbyView(Context c) {
        super(c);
        mWord.setTextAlign(Paint.Align.CENTER);
        mWord.setColor(GT_TXT3);
        mWord.setTextSize(28);
        mWord.setLetterSpacing(0.35f);              // 全桌唯一「品牌装饰」(§3.2)
        mDateP.setTextAlign(Paint.Align.CENTER);
        mDateP.setColor(GT_TXT2);
        mDateP.setTextSize(42);
        mClockP.setColor(GT_TXT);
        mClockP.setTextSize(260);
        mClockP.setTypeface(Typeface.create("sans-serif-light", Typeface.NORMAL));   // 去 fakeBold(§3.2)
        mSecP.setColor(GT_TXT2);
        mSecP.setTextSize(90);
        mSecP.setTypeface(Typeface.create("sans-serif-light", Typeface.NORMAL));
        mSecTitle.setColor(GT_TXT2);
        mSecTitle.setTextSize(36);
        mCount.setTextAlign(Paint.Align.RIGHT);
        mCount.setColor(GT_TXT3);
        mCount.setTextSize(30);
        mHistLbl.setColor(GT_TXT3);
        mHistLbl.setTextSize(30);
        mHistTt.setColor(GT_TXT);
        mHistTt.setTextSize(44);
        mHistTm.setTextAlign(Paint.Align.RIGHT);
        mHistTm.setColor(GT_TXT3);
        mHistTm.setTextSize(32);
        mCardTt.setTextAlign(Paint.Align.CENTER);
        mCardTt.setColor(GT_TXT);
        mCardTt.setTextSize(36);
        mCardSub.setTextAlign(Paint.Align.CENTER);
        mCardSub.setColor(GT_TXT3);
        mCardSub.setTextSize(30);
        mAppName.setTextAlign(Paint.Align.CENTER);
        mAppName.setColor(GT_TXT);
        mAppName.setTextSize(34);
        mMono.setTextAlign(Paint.Align.CENTER);
        mMono.setColor(GT_DIV);
        mMono.setTextSize(100);
        mAppMono.setTextAlign(Paint.Align.CENTER);
        mAppMono.setColor(GT_DIV);
        mAppMono.setTextSize(88);
        mPill.setTextAlign(Paint.Align.CENTER);
        mPill.setTextSize(34);
        mDockP.setTextAlign(Paint.Align.CENTER);
        mDockP.setColor(GT_TXT);
        mDockP.setTextSize(38);
        mBriT.setColor(GT_TXT);
        mBriT.setTextSize(36);
        mBriS.setColor(GT_TXT3);
        mBriS.setTextSize(26);
        mStatusP.setTextAlign(Paint.Align.CENTER);
        mStatusP.setTextSize(34);
        mHint.setTextAlign(Paint.Align.CENTER);
        mHint.setColor(GT_TXT3);
        mHint.setTextSize(30);
        mOvTitle.setColor(GT_TXT);
        mOvTitle.setTextSize(44);
        mArrow.setStrokeWidth(8f);
        mArrow.setStyle(Paint.Style.STROKE);
        mArrow.setStrokeCap(Paint.Cap.ROUND);
        mHalo.setShader(new RadialGradient(800, 400, 520,
                0x0DFFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP));   // 白 5%→0,一次 drawRect(§4.1 #2)
        mPtr.setColor(0xFF40FF70);                  // 指针绿色为控制语义非装饰,本轮不动(§4.1 #16)
        mPtr.setStrokeWidth(16f);
        mPtr.setStyle(Paint.Style.STROKE);
        mPtrDot.setColor(0xFF40FF70);
        mPtrDot.setStyle(Paint.Style.FILL);
    }

    /* ================= 数据 setter(服务侧/预览喂给;事件驱动单帧) ================= */

    /** 时钟 tick(1Hz,现成 reconcile 驱动):hhmmss=「HH:mm:ss」,date=「10月9日 周五」 */
    public void setClock(String hhmmss, String date) {
        if (hhmmss != null && hhmmss.length() >= 5) {
            mClock = hhmmss.substring(0, 5);
            mClockSec = hhmmss.length() >= 8 ? hhmmss.substring(5) : "";
        } else {
            mClock = hhmmss == null ? "--:--" : hhmmss;
            mClockSec = "";
        }
        mDate = date == null ? "" : date;
        invalidate();
    }

    /** 状态/引导一行(DES-04 F8:setInfo/setTip 合并为单槽,kind=STATUS_*) */
    public void setStatusLine(String s, int kind) {
        mStatus = s == null ? "" : s;
        mStatusKind = kind;
        invalidate();
    }

    /** Dock 模式格二态标签(「进 VR 桌面」/「回 2D 桌面」) */
    public void setModeLabel(String s) { mModeLabel = s; invalidate(); }

    /* V3-PAD(DES-05 §6-3): Dock 第 4 格「测试」→「手柄」——标签随类型/在线态
     * (GlassService.padCellLabel 喂给);命中区 RG_TEST/坐标零改动,Dock 保持 4 格。 */
    private String mPadCell = "手柄";

    /** Dock「手柄」格标签喂给(「手柄·模拟触摸」/「手柄·未连接」等;空值回退「手柄」) */
    public void setPadCell(String s) {
        mPadCell = s == null || s.length() == 0 ? "手柄" : s;
        invalidate();
    }

    /** 亮度回喂(托盘激活态 + Dock「亮度·100%」标签) */
    public void setBrightnessPct(int pct) { mBriPct = pct; invalidate(); }

    /** 媒体轨喂给(最新在前;titles/durs 等长) */
    public void setMediaList(String[] titles, long[] durs) {
        mMedTitles = titles == null ? new String[0] : titles;
        mMedDurs = durs == null ? new long[0] : durs;
        mMedPage = clampPage(mMedPage, mediaPages());
        invalidate();
    }

    /** 继续观看卡喂给(title=null=无历史不画卡);path 仅 GlassService 起播用 */
    public void setHistory(String path, String title, long posMs, long durMs) {
        mHistPath = path;
        mHistTitle = (title == null || title.length() == 0) ? null : title;
        mHistPos = posMs;
        mHistDur = durMs;
        invalidate();
    }

    /** 应用清单喂给(与 LauncherApps.load 同构 {names,pkgs}) */
    public void setApps(String[] names, String[] pkgs) {
        mAppNames = names == null ? new String[0] : names;
        mAppPkgs = pkgs == null ? new String[0] : pkgs;
        mAppPage = clampPage(mAppPage, appPages());
        invalidate();
    }

    /* ================= 指针/命中 ================= */

    /** 诊断用:指针当前是否可见 */
    public boolean isPointerOn() { return mPtrOn; }

    /** 指针更新(内容坐标;悬停高亮由 draw 按 hit() 现算,与浮层态零漂移) */
    public void setPointer(float x, float y, boolean on) {
        mPtrX = x; mPtrY = y; mPtrOn = on;
        invalidate();
    }

    /** 按下态(触摸接触/扳机按下): 光标三态缩放之 press */
    public void setPtrPressed(boolean p) {
        if (mPtrPressed != p) { mPtrPressed = p; invalidate(); }
    }

    /** 命中区域表查询(GlassService 分发入口;分层:覆盖层＞托盘＞主页,同层逆序) */
    public int hit(float x, float y) {
        if (mAppOverlay) {
            for (int i = 0; i < 8; i++) {
                if (appCell(i).contains(x, y) && mAppPage * 8 + i < mAppNames.length) {
                    return R_APP0 + i;
                }
            }
            if (RG_PGL_OV.contains(x, y)) return R_PGL;
            if (RG_PGR_OV.contains(x, y)) return R_PGR;
            return R_NONE;
        }
        if (mTrayOpen) {
            for (int i = 0; i < 4; i++) {
                if (RG_BRI_PILL[i].contains(x, y)) return R_BRI0 + i;
            }
            if (RG_TRAY.contains(x, y)) return R_NONE;   // 托盘容器吞掉点按,防误触底下媒体卡
        }
        if (RG_MODE.contains(x, y)) return R_MODE;
        if (RG_OFF.contains(x, y)) return R_OFF;
        if (RG_BRI.contains(x, y)) return R_BRI;
        if (RG_TEST.contains(x, y)) return R_TEST;
        if (RG_MIRROR.contains(x, y)) return R_MIRROR;
        if (RG_APPS.contains(x, y)) return R_APPS;
        int railTop = mHistTitle != null ? 850 : 730;
        for (int i = 0; i < 4; i++) {
            if (mMedPage * 4 + i < mMedTitles.length
                    && mediaCard(i, railTop).contains(x, y)) return R_MED0 + i;
        }
        if (mHistTitle != null && RG_HIST.contains(x, y)) return R_HIST;
        if (mediaPages() > 1) {
            if (RG_PGL.contains(x, y)) return R_PGL;
            if (RG_PGR.contains(x, y)) return R_PGR;
        }
        return R_NONE;
    }

    /** 兼容委托(DES-04 §5:StandbyPreviewActivity 零改动继续可用) */
    public boolean hitTest(float x, float y) { return hit(x, y) == R_TEST; }

    /** 兼容委托(DEV-V1UX P0-4 模式按钮 → Dock 模式格) */
    public boolean hitMode(float x, float y) { return hit(x, y) == R_MODE; }

    /** 点击成功闪烁(现 flashButton/flashMode 泛化,含 postInvalidateDelayed 收尾,零常驻帧循环) */
    public void flashRegion(int id) {
        mFlashId = id;
        mFlashUntil = android.os.SystemClock.uptimeMillis() + 350;
        invalidate();
        postInvalidateDelayed(400);
    }

    /** 兼容委托 */
    public void flashButton() { flashRegion(R_TEST); }

    /** 兼容委托 */
    public void flashMode() { flashRegion(R_MODE); }

    /* ================= 浮层态机(View 内,DES-04 §5) ================= */

    /** 亮度托盘开/合 */
    public void toggleTray() { mTrayOpen = !mTrayOpen; invalidate(); }

    /** 应用网格覆盖层开/合(全屏不透明) */
    public void toggleAppOverlay() {
        mAppOverlay = !mAppOverlay;
        if (mAppOverlay) mAppPage = clampPage(mAppPage, appPages());
        invalidate();
    }

    public boolean isAppOverlayOpen() { return mAppOverlay; }

    /** 返回键=关最上层浮层:覆盖层→托盘→无操作(§2);true=有浮层被关 */
    public boolean dismissTop() {
        if (mAppOverlay) { mAppOverlay = false; invalidate(); return true; }
        if (mTrayOpen) { mTrayOpen = false; invalidate(); return true; }
        return false;
    }

    /** 翻页脉冲:按浮层态分发(媒体轨/应用网格,P1 滑动同落点) */
    public void pageStep(int dir) {
        if (mAppOverlay) {
            int np = mAppPage + dir;
            if (np >= 0 && np < appPages()) mAppPage = np;
        } else {
            int np = mMedPage + dir;
            if (np >= 0 && np < mediaPages()) mMedPage = np;
        }
        invalidate();
    }

    /** 当前媒体页起始全局序号(GlassService 起播换算用) */
    public int pageBase() { return mMedPage * 4; }

    /** 覆盖层当前页第 cardIdx 格的应用包名(越界/空返回 null=不动作) */
    public String appPkg(int cardIdx) {
        int i = mAppPage * 8 + cardIdx;
        return i >= 0 && i < mAppPkgs.length ? mAppPkgs[i] : null;
    }

    /* ================= 几何(绘制与命中共用) ================= */

    private static int clampPage(int p, int pages) {
        int max = Math.max(1, pages);
        return p < 0 ? 0 : (p >= max ? max - 1 : p);
    }

    private int mediaPages() { return (mMedTitles.length + 3) / 4; }

    private int appPages() { return Math.max(1, (mAppNames.length + 7) / 8); }

    /** 媒体卡 i 的封面 bounds(railTop 由是否有历史决定) */
    private static RectF mediaCard(int i, int railTop) {
        int x = 180 + i * 317;   // 180/497/814/1131,w=290(§4.1 #11)
        return new RectF(x, railTop, x + 290, railTop + 170);
    }

    /** 覆盖层应用格 i(4 列 ×2 行,§4.2 O4) */
    private static RectF appCell(int i) {
        int col = i % 4, row = i / 4;
        int x = 170 + col * 323;                       // 170/493/816/1139,w=290
        int y = row == 0 ? 220 : 560;                  // 行高 280,行距 60
        return new RectF(x, y, x + 290, y + 280);
    }

    /* ================= 绘制(SBS 双目同源) ================= */

    /** 内容占半屏比例:越小画面显得越远(原 0.96 太近看不全,用户可调) */
    /* ★ 2026-10-19（用户定案）：默认 0.6 —— 2D 内容现在居中贴在 3D 空间巨幕上，
     *   四周要露出星空背景，所以内容取 60% 让"看完整"且留出环境。
     *   取值在离屏位图内生效（内容缩到 S·scale 居中、四周透明），
     *   VrGlRenderer 的 quad 恒为巨幕满幅，**不重复缩放**。
     *   可调：诊断页「视距」滑块 / GT_CONTENT_SCALE 广播 / ConfigStore 持久化。 */
    public static volatile float CONTENT_SCALE = 0.6f;

    @Override
    protected void onDraw(Canvas canvas) {
        canvas.drawColor(GT_BG);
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

    /* ================= 阶段一②：离屏渲染入口(GLES 管线共用) =================
     *
     * 背景：本类原先是「Presentation 窗口里直接 onDraw 上屏」，绕过了整个 GL 管线
     *   —— 它没有畸变、没有姿态、没有 FOV 模型，和 3D 桌面/播放页是两套光学假设。
     *   收敛目标：把本类的内容画进一块 Bitmap，交给 VrGlRenderer 当纹理源，
     *   于是待机页与 3D 桌面走**同一条** Cv10 畸变路径。
     *
     * 设计取舍（为什么是 Bitmap 而不是 GL FBO）：
     *   · 本类的绘制全部是 android.graphics.Canvas(文字/圆角/渐变/图片)，无法直接
     *     在 GL 里重画；用 Canvas→Bitmap→glTexImage2D 是唯一的零改绘方案。
     *   · 每眼一块 S×S(1600²) 位图，共 2 块。按 CONTENT_SCALE 缩放后内容占比不变，
     *     与原先「Presentation 里画 ±90° 旋转半屏」的观感等价。
     *   · 复用周期由调用方决定：时钟每秒变 → 每秒重画一次(与原来 1Hz 重绘同级成本)。
     */

    /** 离屏渲染目标尺寸(单眼)。1600² 与原 Presentation 内容区一致。 */
    public static final int OFF_S = S;

    private Bitmap mOffL, mOffR;
    private Canvas mOffCL, mOffCR;

    /** 懒建两块离屏位图(ARGB8888；失败返回 false，调用方回落原路径)。 */
    private boolean ensureOffscreen() {
        if (mOffL != null && mOffR != null) return true;
        try {
            mOffL = Bitmap.createBitmap(OFF_S, OFF_S, Bitmap.Config.ARGB_8888);
            mOffR = Bitmap.createBitmap(OFF_S, OFF_S, Bitmap.Config.ARGB_8888);
            mOffCL = new Canvas(mOffL);
            mOffCR = new Canvas(mOffR);
            return true;
        } catch (Throwable t) {
            android.util.Log.w("StandbyView", "离屏位图创建失败, 回落窗口直画: " + t);
            mOffL = mOffR = null;
            mOffCL = mOffCR = null;
            return false;
        }
    }

    /**
     * 把当前内容画进两块离屏位图（左/右眼各一块，均为 S×S 正向内容）。
     *
     * <p>★ 这里**不做 ±90° 旋转**：原 onDraw 的 ±90 是给"SBS-B 面板物理装反"做的窗口级
     * 补偿；在 GL 管线里那件事由 VrGlRenderer.mPanelRoll+rL/rR 统一负责。
     * 若这里也转一次，会变成双重旋转（实测过的「巨幕缩成竖条」就是这个）。
     *
     * @return true=两块钱位图已更新，调用方可上传纹理
     */
    public boolean renderToOffscreen() {
        if (!ensureOffscreen()) return false;
        long t0 = android.os.SystemClock.uptimeMillis();
        try {
            drawOneEye(mOffCL);
            drawOneEye(mOffCR);
        } catch (Throwable t) {
            android.util.Log.w("StandbyView", "离屏绘制异常: " + t);
            return false;
        }
        mOffDrawMs = android.os.SystemClock.uptimeMillis() - t0;
        return true;
    }

    /** 单眼内容(整块 S×S 铺满，不含任何旋转/半区偏移)。
     *  CONTENT_SCALE(视距)在此生效: 内容居中缩放到 S·scale, 四周留 GT_BG 黑边。
     *  缩放后内容占视野比例变小 = 看起来更远(与 onDraw 路径语义一致)。 */
    private void drawOneEye(Canvas c) {
        c.save();
        c.drawColor(GT_BG_CLEAR, PorterDuff.Mode.SRC);   // 透明底 → 露出背景环境球
        float scale = CONTENT_SCALE;                       // 0.5(远)~1.0(近), 默认 0.72
        float content = S * scale;
        float off = (S - content) / 2f;
        c.translate(off, off);
        c.scale(scale, scale);
        drawContent(c);
        c.restore();
    }

    /** 最近一次离屏绘制耗时 ms(诊断只读;1Hz 重建时确认没有可察觉的抖动)。 */
    private volatile long mOffDrawMs;
    public long offscreenDrawMs() { return mOffDrawMs; }

    /** 左/右眼离屏位图(未创建返回 null)。调用方**不得**回收，本类持有。 */
    public Bitmap offscreenL() { return mOffL; }
    public Bitmap offscreenR() { return mOffR; }


    /** 绘制顺序即 DES-04 §4.3:覆盖层态整屏重画(两态互斥,无双份成本叠加) */
    private void drawContent(Canvas c) {
        mHover = mPtrOn ? hit(mPtrX, mPtrY) : R_NONE;   // 帧首算一次,绘制全程复用
        if (mAppOverlay) {
            drawOverlay(c);
        } else {
            drawMain(c);
        }
        if (mPtrOn) {
            boolean onRegion = mHover != R_NONE;
            float ps = mPtrPressed ? 0.67f : (onRegion ? 1.6f : 1f);   // 按下0.10/常态0.15/悬停0.24 比例
            drawCross(c, mPtrX, mPtrY, mPtr, mPtrDot, ps);
        }
    }

    /** 主页(§4.1 逐元素,序号即绘制顺序) */
    private void drawMain(Canvas c) {
        long now = android.os.SystemClock.uptimeMillis();
        boolean flash = now < mFlashUntil;
        // 1 背景:仅 onDraw 画一次全幅底色——drawColor 不受 canvas 变换影响,此处再画会把
        // 先画的左眼整幅擦掉(自测实测:双目只剩右眼);光晕矩形即本眼背景面(§4.3 序 1-2)
        c.drawRect(280, -120, 1320, 920, mHalo);                     // 2 光晕(圆心 800,400 r520 包围盒)
        c.drawText("GLASSTHEATER", 800, 155, mWord);                 // 3 字标
        c.drawText(mDate, 800, 220, mDateP);                         // 4 日期
        float w1 = mClockP.measureText(mClock), w2 = mSecP.measureText(mClockSec);
        float x0 = 800 - (w1 + 26 + w2) / 2f;                        // HH:mm+:ss 整组居中
        c.drawText(mClock, x0, 500, mClockP);                        // 5 时钟(绝对主角)
        c.drawText(mClockSec, x0 + w1 + 26, 500, mSecP);             // 6 秒
        boolean emptyLib = mMedTitles.length == 0;                   // 7 节标题(空库态)
        mSecTitle.setColor(emptyLib ? GT_TXT3 : GT_TXT2);
        c.drawText(emptyLib ? "最近视频 · 媒体库为空" : "最近视频", 180, 585, mSecTitle);
        int pages = mediaPages();                                    // 8/9 页控
        if (pages > 1) {
            c.drawText((mMedPage + 1) + "/" + pages, 1420, 585, mCount);
            drawArrow(c, 1255, 573, true, mMedPage > 0, mHover == R_PGL);
            drawArrow(c, 1335, 573, false, mMedPage < pages - 1, mHover == R_PGR);
        }
        int railTop = 730;
        if (mHistTitle != null) {                                    // 10 继续观看卡(条件:历史非空)
            railTop = 850;
            drawHistory(c, flash);
        }
        for (int i = 0; i < 4; i++) {                                // 11 媒体卡 ×4
            int gi = mMedPage * 4 + i;
            if (gi >= mMedTitles.length) break;
            drawMediaCard(c, i, railTop, gi, flash);
        }
        if (mTrayOpen) drawTray(c);                                  // 12 亮度托盘(条件)
        drawBridge(c);                                               // 13 手机桥
        drawDock(c, flash);                                          // 14 Dock
        int kind = mStatusKind;                                      // 15 状态/引导一行
        mStatusP.setColor(kind == STATUS_WARN ? GT_WARN
                : (kind == STATUS_GUIDE ? GT_ACC : GT_TXT3));
        c.drawText(mStatus, 800, 1448, mStatusP);
    }

    /** 继续观看卡(§4.1 #10) */
    private void drawHistory(Canvas c, boolean flash) {
        boolean hot = mHover == R_HIST;
        mBox.setStyle(Paint.Style.FILL);
        mBox.setColor(flash && mFlashId == R_HIST ? GT_ACC_SOFT : GT_CARD);
        c.drawRoundRect(RG_HIST, 36, 36, mBox);
        if (hot || (flash && mFlashId == R_HIST)) {
            mBox.setStyle(Paint.Style.STROKE);
            mBox.setStrokeWidth(6f);
            mBox.setColor(GT_ACC);
            c.drawRoundRect(RG_HIST, 36, 36, mBox);
        }
        c.drawText("继续观看", 230, 678, mHistLbl);
        c.drawText(ellip(mHistTt, mHistTitle, 860), 230, 736, mHistTt);
        c.drawText("看到 " + fmtMs(mHistPos) + " / " + fmtMs(mHistDur), 1370, 678, mHistTm);
        mBox.setStyle(Paint.Style.FILL);                             // 10d 进度条
        mBox.setColor(GT_DIV);
        c.drawRoundRect(mProgTrack, 3, 3, mBox);
        if (mHistDur > 0) {
            float f = (float) ((double) mHistPos / (double) mHistDur);
            f = f < 0 ? 0 : (f > 1 ? 1 : f);
            if (f > 0.005f) {
                mProgFill.set(mProgTrack.left, mProgTrack.top,
                        mProgTrack.left + (mProgTrack.width() * f), mProgTrack.bottom);
                mBox.setColor(GT_ACC);
                c.drawRoundRect(mProgFill, 3, 3, mBox);
            }
        }
    }

    /** 媒体卡(§4.1 #11:封面+monogram+片名+副行;悬停描边+播放符) */
    private void drawMediaCard(Canvas c, int i, int railTop, int gi, boolean flash) {
        RectF r = mediaCard(i, railTop);
        int rid = R_MED0 + i;
        boolean hot = mHover == rid;
        boolean fl = flash && mFlashId == rid;
        mBox.setStyle(Paint.Style.FILL);
        mBox.setColor(hot ? GT_ACC_SOFT : GT_CARD);
        c.drawRoundRect(r, 24, 24, mBox);
        if (hot || fl) {
            mBox.setStyle(Paint.Style.STROKE);
            mBox.setStrokeWidth(6f);
            mBox.setColor(GT_ACC);
            c.drawRoundRect(r, 24, 24, mBox);
        }
        String title = mMedTitles[gi];
        c.drawText(title.length() > 0 ? title.substring(0, 1) : "·",
                r.centerX(), r.centerY() + 35, mMono);              // 11a monogram(水印级)
        if (hot) {                                                   // 11b 悬停播放符 ▶(w≈56)
            mBox.setStyle(Paint.Style.FILL);
            mBox.setColor(GT_TXT);
            float cx = r.centerX(), cy = r.centerY();
            android.graphics.Path tri = new android.graphics.Path();
            tri.moveTo(cx - 24, cy - 30);
            tri.lineTo(cx - 24, cy + 30);
            tri.lineTo(cx + 30, cy);
            tri.close();
            c.drawPath(tri, mBox);
        }
        long dur = gi < mMedDurs.length ? mMedDurs[gi] : 0;          // 11c/11d
        String sub = dur > 0 ? fmtMs(dur) : "本地视频";
        c.drawText(ellip(mCardTt, title, 270), r.centerX(), railTop + 228, mCardTt);
        c.drawText(sub, r.centerX(), railTop + 274, mCardSub);
    }

    /** 亮度托盘(§4.1 #12:容器+四档胶囊) */
    private void drawTray(Canvas c) {
        mBox.setStyle(Paint.Style.FILL);
        mBox.setColor(GT_CARD);
        c.drawRoundRect(RG_TRAY, 28, 28, mBox);
        mBox.setStyle(Paint.Style.STROKE);
        mBox.setStrokeWidth(2f);
        mBox.setColor(GT_DIV);
        c.drawRoundRect(RG_TRAY, 28, 28, mBox);
        for (int i = 0; i < 4; i++) {
            RectF p = RG_BRI_PILL[i];
            boolean active = mBriPct == presetOf(i);
            boolean hot = mHover == R_BRI0 + i;
            mBox.setStyle(Paint.Style.FILL);
            mBox.setColor(active || hot ? GT_ACC_SOFT : GT_BG);
            c.drawRoundRect(p, 35, 35, mBox);
            mBox.setStyle(Paint.Style.STROKE);
            mBox.setStrokeWidth(active ? 4f : 2f);
            mBox.setColor(active || hot ? GT_ACC : GT_DIV);
            c.drawRoundRect(p, 35, 35, mBox);
            mPill.setColor(active || hot ? GT_TXT : GT_TXT2);
            c.drawText(BRI_LABELS[i], p.centerX(), 1040, mPill);
        }
    }

    /** 档位 i 的预设百分比(与服务侧 applyBrightness 预设一致) */
    private static int presetOf(int i) { return new int[]{15, 40, 70, 100}[i]; }

    /** 手机桥 ghost 两格(§4.1 #13:无填充 GT_DIV 描边,悬停增亮) */
    private void drawBridge(Canvas c) {
        drawBridgeCell(c, RG_MIRROR, "手机投眼镜", "需在手机点一次确认", R_MIRROR);
        String sub = mAppNames.length > 0
                ? "在眼镜上打开 · " + mAppNames.length + " 个"                    // §8.5 DEV-VD 副行升级
                : "扫描失败 · 可在手机端查看";                        // §4.4 空态
        drawBridgeCell(c, RG_APPS, "手机应用", sub, R_APPS);
    }

    private void drawBridgeCell(Canvas c, RectF r, String title, String sub, int rid) {
        boolean hot = mHover == rid;
        boolean fl = mFlashId == rid && android.os.SystemClock.uptimeMillis() < mFlashUntil;
        if (hot || fl) {
            mBox.setStyle(Paint.Style.FILL);
            mBox.setColor(GT_ACC_SOFT);
            c.drawRoundRect(r, 28, 28, mBox);
        }
        mBox.setStyle(Paint.Style.STROKE);
        mBox.setStrokeWidth(2f);
        mBox.setColor(hot || fl ? GT_ACC : GT_DIV);                  // ghost 描边增亮
        c.drawRoundRect(r, 28, 28, mBox);
        c.drawText(title, r.left + 44, r.top + 46, mBriT);
        c.drawText(sub, r.left + 44, r.top + 86, mBriS);
    }

    /** Dock 四格(§4.1 #14;不加格) */
    private void drawDock(Canvas c, boolean flash) {
        drawDockCell(c, RG_MODE, mModeLabel, R_MODE, flash);
        drawDockCell(c, RG_OFF, "关闭画面", R_OFF, flash);
        drawDockCell(c, RG_BRI, "亮度·" + mBriPct + "%", R_BRI, flash);
        drawDockCell(c, RG_TEST, mPadCell, R_TEST, flash);   // V3-PAD §6-3: 「测试」→「手柄」格
    }

    private void drawDockCell(Canvas c, RectF r, String label, int rid, boolean flash) {
        boolean hot = mHover == rid;
        boolean fl = flash && mFlashId == rid;
        mBox.setStyle(Paint.Style.FILL);
        mBox.setColor(fl ? GT_ACC_SOFT : (hot ? GT_CARD_ALT : GT_CARD));
        c.drawRoundRect(r, 28, 28, mBox);
        if (hot || fl) {
            mBox.setStyle(Paint.Style.STROKE);
            mBox.setStrokeWidth(fl ? 4f : 6f);
            mBox.setColor(GT_ACC);
            c.drawRoundRect(r, 28, 28, mBox);
        }
        c.drawText(label, r.centerX(), 1362, mDockP);
    }

    /** 应用网格覆盖层(§4.2:整屏接管,返回键退出) */
    private void drawOverlay(Canvas c) {
        // O1 背景(不透明):底色由 onDraw 统一画(见 drawMain 注记——眼内 drawColor 会擦掉另一眼)
        c.drawText("手机应用", 170, 130, mOvTitle);                   // O2 标题
        int pages = appPages();
        c.drawText((mAppPage + 1) + "/" + pages, 1430, 130, mCount); // O3 页计数
        drawArrow(c, 1255, 118, true, mAppPage > 0, mHover == R_PGL);   // O5 翻页(浮层态命中区)
        drawArrow(c, 1335, 118, false, mAppPage < pages - 1, mHover == R_PGR);
        for (int i = 0; i < 8; i++) {                                // O4 应用格 ×8
            int gi = mAppPage * 8 + i;
            if (gi >= mAppNames.length) break;
            RectF r = appCell(i);
            boolean hot = mHover == R_APP0 + i;
            boolean fl = mFlashId == R_APP0 + i
                    && android.os.SystemClock.uptimeMillis() < mFlashUntil;
            mBox.setStyle(Paint.Style.FILL);
            mBox.setColor(hot || fl ? GT_ACC_SOFT : GT_CARD);
            c.drawRoundRect(r, 28, 28, mBox);
            if (hot || fl) {
                mBox.setStyle(Paint.Style.STROKE);
                mBox.setStrokeWidth(6f);
                mBox.setColor(GT_ACC);
                c.drawRoundRect(r, 28, 28, mBox);
            }
            String name = mAppNames[gi];                             // O4a 首字符 monogram
            c.drawText(name.length() > 0 ? name.substring(0, 1) : "·",
                    r.centerX(), r.top + 165, mAppMono);
            c.drawText(ellip(mAppName, name, 250), r.centerX(), r.bottom - 36, mAppName);   // O4b 应用名
        }
        c.drawText("点按在眼镜上打开 · 返回键关闭", 800, 1400, mHint);   // O6 底部提示(§8.5 同步)
    }

    /** 翻页箭头(§4.1 #9:2 段折线 stroke 8px;禁用=降透明,悬停=琥珀) */
    private void drawArrow(Canvas c, float cx, float cy, boolean left, boolean enabled, boolean hot) {
        mArrow.setColor(hot ? GT_ACC : (enabled ? GT_TXT3 : 0x558E8E93));
        float d = left ? -9f : 9f;
        c.drawLine(cx - d, cy - 16, cx + d, cy, mArrow);
        c.drawLine(cx + d, cy, cx - d, cy + 16, mArrow);
    }

    /** 单行截断(绘制前 ellipsize;TextPaint 为 ellipsize 的形参要求) */
    private static String ellip(TextPaint p, String s, float maxW) {
        if (s == null) return "";
        if (p.measureText(s) <= maxW) return s;
        return TextUtils.ellipsize(s, p, maxW, TextUtils.TruncateAt.END).toString();
    }

    /** m:ss(超 1h 进 h:mm:ss;≤0 返回 0:00) */
    static String fmtMs(long ms) {
        if (ms <= 0) return "0:00";
        long s = ms / 1000;
        if (s >= 3600) {
            return String.format(java.util.Locale.CHINA, "%d:%02d:%02d",
                    s / 3600, (s % 3600) / 60, s % 60);
        }
        return String.format(java.util.Locale.CHINA, "%d:%02d", s / 60, s % 60);
    }

    /** 指针十字(臂140/线宽16/环r36+实心圆心; s=三态缩放: 悬停1.6 按下0.67;TestPadView 共用) */
    static void drawCross(Canvas c, float x, float y, Paint p, Paint dot, float s) {
        c.drawLine(x - 140 * s, y, x + 140 * s, y, p);
        c.drawLine(x, y - 140 * s, x, y + 140 * s, p);
        c.drawCircle(x, y, 36 * s, p);
        c.drawCircle(x, y, 12 * s, dot);
    }
}
