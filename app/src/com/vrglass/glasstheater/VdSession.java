package com.vrglass.glasstheater;

import android.app.ActivityOptions;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.RectF;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Surface;

/**
 * DEV-VD(DES-04 §8): 可信虚拟屏「应用上镜」会话——一次一个应用,随会话建毁。
 *
 * 五步管线(§8.1,规格唯一来源):
 *  ① 建 VD   ImageReader.newInstance(1600,900,RGBA_8888,3) → 其 Surface →
 *            IShellService.createTrustedDisplay(surface,1600,900,320)(shell uid,scrcpy 式伪造 owner)
 *  ② 收帧    onImageAvailable → acquireLatestImage → RGBA → Bitmap(行距自适应/黑帧采样)
 *  ③ 启动    主通道 shell exec "am start --display <id> -n <comp>";兜底 app 内
 *            startActivity + ActivityOptions.setLaunchDisplayId(TRUSTED+PUBLIC 多数 ROM 接受)
 *  ④ 合成    Bitmap → Canvas 画入眼镜 GL 输入面(VrGlRenderer OES 管线,镜像管线同构;
 *            本类不改 VrGlRenderer,只做其输入面的生产者) + 指针十字叠加(§8.3 光标照常显示)
 *  ⑤ 注入    指针→VD 坐标(Y−350,clamp 0..900)→ exec "input -d <id> ..."(§8.3 映射表,150ms 节流)
 *
 * 生命周期(§8.4): Home 短按=用户退出;看门狗——启动 3s 无首帧=启动失败(自学习黑名单+
 *            手机启动兜底),运行中持续全黑≥2s=应用退出(占位卡 2s 后自动毁屏回桌面);
 *            Shizuku binder 死亡即回收。内存 <25MB 随毁全量归还。
 * 线程: 帧回调/exec/注入 全在 mFrameThread;生命周期/看门狗在主线程;跨界字段 volatile。
 * 红线: 无 lambda/无三方库/不改 VrGlRenderer 与 desk 包;GlassService 只增分支与私有方法。
 */
final class VdSession {

    /** 服务侧回调(全部主线程;实现由 GlassService 以匿名类持有,不加新 public static) */
    interface Host {
        void onVdFirstFrame();             // 首帧到达=上镜成功信号
        void onVdGone(String reason);      // 会话结束: create_fail/launch_fail/app_gone/shizuku_lost/user_exit/detach
        void onAppCheckResult(boolean ok, String reason);   // DEV-VD3: 真实应用画面检查结论
    }

    static final int VD_W = 1600;          // §8.1 分辨率定案: 1600×900 横屏 @320dpi
    static final int VD_H = 900;
    static final int VD_DPI = 320;
    static final int APP_TOP = 350;        // §8.3 合成区 appRect=(0,350)-(1600,1250),Y 平移量
    private static final long LAUNCH_TIMEOUT_MS = 3000;   // §8.4 启动 3s 无首帧=失败
    private static final long BLACK_GONE_MS = 2000;       // §8.4 持续全黑≥2s=应用退出
    private static final long DRAG_THROTTLE_MS = 150;     // §8.3 拖动注入节流(exec fork 30-80ms 防打环)
    private static final long CURSOR_MIN_MS = 33;         // 光标跟随重绘节流(~30fps)
    /** §8.4① 硬编码黑名单前缀(输入法/桌面/壁纸/系统 UI 类不上镜) */
    private static final String[] HARD_BL = {
            "com.android.inputmethod", "com.google.android.inputmethod",
            "com.android.systemui", "com.android.launcher",
            "com.baidu.input", "com.iflytek.inputmethod", "com.sohu.inputmethod",
            "com.cootek.smartinput", "com.tencent.qqspeech",
    };

    /* ---- 生命周期(主线程) ---- */
    private final Context mCtx;
    private volatile Host mHost;
    private final String mPkg;
    /** DEV-VD3: 会话模式——0=正常上镜 1=测试卡自检(vdtest) 2=真实应用画面检查(vdappcheck) */
    static final int MODE_APP = 0;
    static final int MODE_CARD = 1;
    static final int MODE_APPCHECK = 2;
    private final int mMode;
    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private final HandlerThread mFrameThread;
    private final Handler mFrameHandler;
    private volatile boolean mGone;
    private volatile boolean mSilent;                // 服务主动静默销毁(拔线/destroy)不再回回调
    private long mBeginMs;
    /* ---- VD 与收帧 ---- */
    private volatile IShellService mShell;
    private volatile int mDisplayId = -1;
    private ImageReader mReader;                     // 建=主线程 begin / 毁=主线程 destroyInner, 与帧线程互斥且 happen-before 帧线程任务(REV-01a P0-2 注释订正: 原注释把「串行」误当「同线程」)
    private volatile Bitmap mFrame;                  // 最近一帧缓存(光标重绘复用)。REV-01a P0-2: 写读均在帧线程, 但 destroyInner(主线程)也置 null——须 volatile; 回收(recycle)已收编进帧线程(destroyInner 内 mFrameHandler.post), 见同方法注释
    private int[] mRowPix;                           // 行距非紧排时的逐行拷贝缓冲
    private volatile long mBlackSince = -1;          // 连续全黑起点(>0=当前黑帧中)
    private volatile long mLastTs = -1;              // 上一帧时间戳(同帧重复回调去重,§8.2)
    private volatile int mFrameN;                    // 去重后帧数(=不同 timestamp 数)
    private volatile int mNonBlackN;                 // 非全黑帧数(应用画面检查判定用,DEV-VD3)
    private boolean mFirstReported;
    private volatile String mPlaceholder;            // 非空=合成占位卡(§8.5 应用已退出)
    /* ---- GL 输入面(④ 合成目标) ---- */
    private volatile Surface mGlass;
    private final Paint mPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Paint mCardP = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mTextP = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mCursorP = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mCursorDot = new Paint(Paint.ANTI_ALIAS_FLAG);
    /* ---- 注入状态(帧线程) ---- */
    private float mDragX, mDragY;                    // 上次注入点(VD 坐标)
    private long mDragMs;
    /* ---- 光标(帧线程合成用,主线程写 latest) ---- */
    private volatile float mCurX, mCurY;
    private volatile boolean mCurOn;
    private long mLastCurMs;

    /** mode: MODE_APP 正常上镜 / MODE_CARD 测试卡自检 / MODE_APPCHECK 真实应用画面检查 */
    VdSession(Context ctx, Host host, String pkg, int mode) {
        mCtx = ctx.getApplicationContext();
        mHost = host;
        mPkg = pkg;
        mMode = mode;
        mFrameThread = new HandlerThread("vd-frame");
        mFrameThread.start();
        mFrameHandler = new Handler(mFrameThread.getLooper());
        mCardP.setColor(0xCC1A1F26);
        mTextP.setColor(0xFFE8E2D0);
        mTextP.setTextSize(56f);
        mTextP.setTextAlign(Paint.Align.CENTER);
        mCursorP.setColor(0xFF40FF70);               // §10 #10 指针绿
        mCursorP.setStrokeWidth(10f);
        mCursorDot.setColor(0xFFFFFFFF);
    }

    /* ==================== 生命周期 ==================== */

    /** ①建 VD(+③启动/测试帧)。须主线程;false=建屏即败(调用方走手机兜底)。 */
    boolean begin(IShellService shell) {
        if (mGone || mDisplayId >= 0) return false;
        mShell = shell;
        mBeginMs = SystemClock.uptimeMillis();
        try {
            mReader = ImageReader.newInstance(VD_W, VD_H, PixelFormat.RGBA_8888, 3);
        } catch (Throwable t) {
            android.util.Log.w("VdSession", "ImageReader 建 " + t);
            fail("create_fail");
            return false;
        }
        mReader.setOnImageAvailableListener(mFrameCb, mFrameHandler);
        int id = -1;
        try {
            id = shell.createTrustedDisplay(mReader.getSurface(), VD_W, VD_H, VD_DPI);
        } catch (Throwable t) {
            android.util.Log.w("VdSession", "createTrustedDisplay 通信失败 " + t);
        }
        if (id < 0) {
            android.util.Log.w("VdSession", "建屏失败(displayId=-1)");
            fail("create_fail");
            return false;
        }
        mDisplayId = id;
        android.util.Log.i("VdSession", "① VD created id=" + id
                + " 1600x900@" + VD_DPI + " pkg=" + mPkg
                + (mMode == MODE_CARD ? " [测试卡]" : (mMode == MODE_APPCHECK ? " [应用检查]" : "")));
        mHandler.post(mWatch);
        if (mMode == MODE_CARD) {
            mFrameHandler.post(mPatternTick);        // 自检: 注入测试帧代替应用画面
            return true;
        }
        if (mMode == MODE_APPCHECK) {
            mHandler.post(mAppCheckTick);            // DEV-VD3: 真实应用画面检查(5s 判定)
        }
        mFrameHandler.post(new Runnable() { @Override public void run() { launchFrame(); } });
        return true;
    }

    /** ④ GL 输入面就绪(GlassPresentation SurfaceCb 回喂;任意线程) */
    void setGlassSurface(Surface s) {
        mGlass = s;
        if (s != null) postCompose();
    }

    /** 用户主动退出(Home 短按)——语义=user_exit,不带黑名单/手机兜底 */
    void exit() {
        mSilent = false;
        teardown("user_exit");
    }

    /** 服务侧静默销毁(拔线/destroy/hideIdle): 不再回回调,避免重复状态行 */
    void silence() { mSilent = true; }

    /** 资源回收(幂等;无回调) */
    void destroy() {
        mSilent = true;
        teardown("detach");
    }

    /** 会话结束统一出口(主线程;幂等) */
    private void teardown(String reason) {
        if (mGone) return;
        mGone = true;
        android.util.Log.i("VdSession", "teardown reason=" + reason
                + " frames=" + mFrameN + " vd=" + mDisplayId);
        mHandler.removeCallbacks(mWatch);
        destroyInner();
        Host h = mSilent ? null : mHost;
        if (h != null) h.onVdGone(reason);
    }

    /** 建屏/启动阶段失败(带黑名单自学习的 teardown,§8.4②) */
    private void fail(String reason) {
        if (mGone) return;
        if ("launch_fail".equals(reason) && mMode == MODE_APP) {
            blacklist(mCtx, mPkg);                   // §8.4② 运行时自学习
            android.util.Log.i("VdSession", "黑名单自学习: " + mPkg);
        }
        teardown(reason);
    }

    private void destroyInner() {
        try {
            if (mShell != null && mDisplayId >= 0) {
                try { mShell.destroyDisplay(); } catch (Throwable ignored) { }   // binder 死=VD 随宿主进程自灭
            }
        } catch (Throwable ignored) { }
        mDisplayId = -1;
        if (mReader != null) {
            try { mReader.close(); } catch (Throwable ignored) { }
            mReader = null;
        }
        // REV-01a P0-2: mFrame 的 recycle 从主线程收编进帧线程。旧实现在此直接
        // recycle()——与帧线程在途的 copyPixelsFromBuffer/drawBitmap 并发, 撞出
        // "Canvas: trying to use a recycled bitmap" ISE 或 native abort(:559 的 catch
        // 只兜 compose 的 lockCanvas 段, 兜不住本行; :220 自身无 try)。现在经
        // mFrameHandler.post 入队, 与已入队的 mComposeTick/takeFrame 残余任务在帧线程
        // **串行**: 见本方法尾部"先 post 后 quit"的顺序论证。
        mFrameHandler.post(new Runnable() { @Override public void run() {
            Bitmap f = mFrame;
            if (f != null) { f.recycle(); mFrame = null; }
        }});
        mGlass = null;
        mPlaceholder = null;
        // REV-01a P0-2 执行顺序论证(为何 post 的 runnable 不会被 quit 丢弃):
        // quitSafely 也 post 在同一 mFrameHandler 的队列**尾部**——MessageQueue 处理按
        // 时间戳+入队序 FIFO, 因此"帧缓存回收"先于"quitSafely"出队执行, 不可能丢失
        // (HandlerThread 的 MessageQueue 在 quit() 后丢弃的是**之后**再入队的消息, 不动
        // 已入队的; quitSafely 更只拦异步/延迟消息, 同步消息照常跑完)。即便极端情况下
        // 两步之间有观察者读到 mFrame 仍未 null, recycle 本身在帧线程串行段内, 与任何
        // 一帧的使用仍互斥——竞态窗口归零。
        mFrameHandler.post(new Runnable() { @Override public void run() { mFrameThread.quitSafely(); } });
    }

    /* ==================== ② 收帧(帧线程) ==================== */

    private final ImageReader.OnImageAvailableListener mFrameCb =
            new ImageReader.OnImageAvailableListener() {
                @Override public void onImageAvailable(ImageReader r) {
                    if (mGone) return;
                    Image im = null;
                    try { im = r.acquireLatestImage(); } catch (Throwable ignored) { }
                    if (im == null) return;
                    try { takeFrame(im); } catch (Throwable t) {
                        android.util.Log.w("VdSession", "takeFrame " + t);
                    } finally {
                        try { im.close(); } catch (Throwable ignored) { }
                    }
                }
            };

    /** 取一帧: RGBA→Bitmap(行距自适应)+黑帧采样(§8.4 全黑=应用退出启发式)。
     *  时间戳去重: ImageReader 对已 close 的同帧会重复回调(实测),静态页反复拷贝 5.8MB
     *  属功耗浪费(§8.2),同 timestamp=同内容直接跳过(im 由调用方统一 close)。 */
    private void takeFrame(Image im) {
        long ts = im.getTimestamp();
        if (ts == mLastTs && mFrame != null) return;
        mLastTs = ts;
        Image.Plane pl = im.getPlanes()[0];
        java.nio.ByteBuffer b = pl.getBuffer();
        int rowStride = pl.getRowStride();
        if (mFrame == null) mFrame = Bitmap.createBitmap(VD_W, VD_H, Bitmap.Config.ARGB_8888);
        if (mRowPix == null) mRowPix = new int[VD_W];
        boolean black;
        if (rowStride == VD_W * 4) {                 // 紧排: 整块拷贝 + 稀疏采样
            b.rewind();
            java.nio.IntBuffer ib = b.order(java.nio.ByteOrder.LITTLE_ENDIAN).asIntBuffer();
            black = sampleDark(ib);
            b.rewind();
            mFrame.copyPixelsFromBuffer(b);
        } else {                                     // 行距非紧排: 逐行拷贝
            java.nio.IntBuffer ib = b.order(java.nio.ByteOrder.LITTLE_ENDIAN).asIntBuffer();
            int stride = rowStride / 4;
            int dark = 0, samples = 0;
            int maxRow = Math.min(VD_H, ib.capacity() / Math.max(1, stride));
            for (int y = 0; y < maxRow; y++) {
                ib.position(y * stride);
                ib.get(mRowPix);
                mFrame.setPixels(mRowPix, 0, VD_W, 0, y, VD_W, 1);
                if ((y & 15) == 0) {                 // 每 16 行采一次
                    for (int x = 0; x < VD_W; x += 32) {
                        if (isDark(mRowPix[x])) dark++;
                        samples++;
                    }
                }
            }
            black = samples > 0 && dark == samples;
        }
        mFrameN++;
        if (!black) mNonBlackN++;
        mBlackSince = black ? (mBlackSince > 0 ? mBlackSince : SystemClock.elapsedRealtime())
                : -1;
        if (!mFirstReported && !black) {
            mFirstReported = true;
            postHostFirstFrame();
        }
        if (mPlaceholder == null) postCompose();     // 占位态不覆盖占位卡
    }

    /** 紧排路径的稀疏黑帧采样(全图均匀取 ~2.9k 点) */
    private static boolean sampleDark(java.nio.IntBuffer ib) {
        int dark = 0, samples = 0;
        int cap = ib.capacity();
        int step = Math.max(1, cap / 2900);
        for (int i = 0; i < cap; i += step) {
            if (isDark(ib.get(i))) dark++;
            samples++;
        }
        return samples > 0 && dark == samples;
    }

    /** 亮度粗判: RGB 分量和 <24(≈近黑;alpha 不计) */
    private static boolean isDark(int v) {
        return (v & 0xff) + ((v >> 8) & 0xff) + ((v >> 16) & 0xff) < 24;
    }

    private void postHostFirstFrame() {
        mHandler.post(new Runnable() { @Override public void run() {
            Host h = mSilent ? null : mHost;
            if (h != null) h.onVdFirstFrame();
        }});
    }

    /* ==================== ③ 启动应用(帧线程) ==================== */

    /** 主通道 shell am start --display;兜底 app 内 setLaunchDisplayId(§8.1③) */
    private void launchFrame() {
        if (mGone || mDisplayId < 0) return;
        String comp = null;
        try {
            Intent li = mCtx.getPackageManager().getLaunchIntentForPackage(mPkg);
            if (li != null && li.getComponent() != null) {
                comp = li.getComponent().flattenToString();
            }
        } catch (Throwable ignored) { }
        boolean ok = false;
        if (comp != null) {
            String out = execNow("am start --display " + mDisplayId + " -n " + comp);
            android.util.Log.i("VdSession", "③ am start --display " + mDisplayId
                    + " -n " + comp + " → " + out);
            ok = !(out == null || out.contains("ERR")
                    || out.toLowerCase().contains("error")
                    || out.toLowerCase().contains("exception"));
        }
        if (!ok) {                                   // 兜底: app 内发起(TRUSTED+PRIVATE/PUBLIC 屏)
            ok = launchInApp();
            android.util.Log.i("VdSession", "③ in-app setLaunchDisplayId 兜底 → " + ok);
        }
        if (!ok) {
            if (mMode == MODE_APPCHECK) {            // DEV-VD3: 检查语义=报告结论,不进黑名单
                checkConclude(false, "启动被拒(系统未接受该应用落虚拟屏)");
            } else {
                fail("launch_fail");                 // 自学习黑名单 + 手机启动兜底(服务侧)
            }
            return;
        }
        captureLaunchTrace();                        // DEV-VD2: H2/H3 取证(display 决策日志)
    }

    /** DEV-VD2(H2/H3 取证): 启动后抓系统 display 决策日志——应用被 ROM 移回主屏
     *  ("Moving activity"/重定向 displayId=0)在此可见,真机报告取证一键完成。 */
    private void captureLaunchTrace() {
        try {
            Thread.sleep(800);                       // 等 ActivityTaskManager 决策落日志
        } catch (InterruptedException ignored) { }
        if (mGone) return;
        String trace = execNow("logcat -d -t 400 | grep -E "
                + "'ActivityTaskManager.*(Starting activity|Moving activity|moving|display)' "
                + "| tail -12");
        android.util.Log.i("VdSession", "③[取证] display 决策日志(vd=" + mDisplayId + "):\n"
                + (trace == null ? "(空)" : trace));
        String resumed = execNow("dumpsys activity activities | grep -E "
                + "'ResumedActivity|topDisplayId' | head -6");
        android.util.Log.i("VdSession", "③[取证] resumed/display:\n"
                + (resumed == null ? "(空)" : resumed));
    }

    private boolean launchInApp() {
        try {
            Intent it = mCtx.getPackageManager().getLaunchIntentForPackage(mPkg);
            if (it == null) return false;
            it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ActivityOptions o = ActivityOptions.makeBasic();
            o.setLaunchDisplayId(mDisplayId);
            mCtx.startActivity(it, o.toBundle());
            return true;
        } catch (Throwable t) {
            android.util.Log.w("VdSession", "in-app 启动失败 " + t);
            return false;
        }
    }

    /* ==================== ⑤ 注入(§8.3 映射表;帧线程) ==================== */

    /** VD 坐标: X=ptrX;Y=ptrY−350(clamp 0..900);appRect 外不注入 */
    private static int mapX(float px) { return clamp(Math.round(px), 0, VD_W); }
    private static int mapY(float py) { return clamp(Math.round(py - APP_TOP), 0, VD_H); }
    private static boolean inAppRect(float py) { return py >= APP_TOP && py <= APP_TOP + VD_H; }
    private static int clamp(int v, int lo, int hi) { return v < lo ? lo : (v > hi ? hi : v); }

    /** 轻点确认(触摸板 bit1 位移<40 / 扳机 bit0): input -d D tap X Y */
    void injectTapAt(final float px, final float py) {
        if (!inAppRect(py)) return;
        mFrameHandler.post(new Runnable() { @Override public void run() {
            inject("tap " + mapX(px) + " " + mapY(py));
        }});
    }

    /** 返回 bit5: input -d D keyevent 4 */
    void injectBack() {
        mFrameHandler.post(new Runnable() { @Override public void run() {
            inject("keyevent 4");
        }});
    }

    /** 接触开始: 记拖动注入起点(指针此时=触点,POINTER_SRC=1) */
    void onPadContact() {
        mDragX = mCurX;
        mDragY = mCurY;
        mDragMs = SystemClock.uptimeMillis();
    }

    /** 接触拖动: 150ms 节流步进 swipe(§8.3;exec 每次 fork 30-80ms 防打环) */
    void onPadMove() {
        if (VrController.getPointerSrc() != 1 || !mCurOn) return;   // 触点不动指针的源不拖
        long now = SystemClock.uptimeMillis();
        if (now - mDragMs < DRAG_THROTTLE_MS) return;
        mDragMs = now;
        final int x1 = clamp(Math.round(mDragX), 0, VD_W);
        final int y1 = clamp(Math.round(mDragY), 0, VD_H);
        final int x2 = clamp(Math.round(mCurX), 0, VD_W);
        final int y2 = clamp(Math.round(mCurY), 0, VD_H);
        mDragX = mCurX;
        mDragY = mCurY;
        mFrameHandler.post(new Runnable() { @Override public void run() {
            inject("swipe " + x1 + " " + y1 + " " + x2 + " " + y2 + " 120");
        }});
    }

    /** 抬手快滑: 接触位移>300px → swipe X Y X±600 Y 200(App 内滚动/翻页) */
    void onPadLift(float dispPx, float dxPx) {
        if (VrController.getPointerSrc() != 1 || !mCurOn || dispPx <= 300f) return;
        final int x1 = clamp(Math.round(mCurX), 0, VD_W);
        final int y1 = clamp(Math.round(mCurY), 0, VD_H);
        final int x2 = clamp(x1 + (dxPx < 0 ? -600 : 600), 0, VD_W);
        mFrameHandler.post(new Runnable() { @Override public void run() {
            inject("swipe " + x1 + " " + y1 + " " + x2 + " " + y1 + " 200");
        }});
    }

    /** exec "input -d <id> ...";旧 ROM 不识别短参时 --display 长参重试一次 */
    private void inject(String args) {
        if (mGone || mDisplayId < 0) return;
        String cmd = "input -d " + mDisplayId + " " + args;
        String out = execNow(cmd);
        if (out != null && (out.contains("rror") || out.contains("Usage"))) {
            String alt = "input --display " + mDisplayId + " " + args;
            android.util.Log.w("VdSession", "input -d 被拒,--display 重试: " + out);
            execNow(alt);
        }
    }

    private String execNow(String cmd) {
        try {
            IShellService sh = mShell;
            if (sh == null) return "ERR shell null";
            String out = sh.exec(cmd);
            return out == null ? "" : out;
        } catch (Throwable t) {
            return "ERR " + t;
        }
    }

    /* ==================== 真实应用画面检查(DEV-VD3;主线程 5s 判定) ==================== */

    /** 应用画面检查: ≤5s 内非黑帧≥1 且不同帧≥2(启动动画/画面有更新)→通过并保持上镜;
     *  否则按帧证据归因(无帧=启动被拒或被系统移回主屏/全黑=不兼容私有屏/无更新=静态被冻结) */
    private final Runnable mAppCheckTick = new Runnable() { @Override public void run() {
        if (mGone || mMode != MODE_APPCHECK) return;
        if (mFrameN >= 2 && mNonBlackN >= 1) {
            checkConclude(true, "应用画面上屏 通过");
            return;                                  // 保持上镜(转常规会话,Home 短按退出)
        }
        if (SystemClock.uptimeMillis() - mBeginMs < 5000) {
            mHandler.postDelayed(this, 500);
            return;
        }
        String reason;
        if (mFrameN == 0) reason = "5s 无帧: 应用未在虚拟屏渲染(可能被系统移回主屏)";
        else if (mNonBlackN == 0) reason = "帧全黑: 应用不兼容私有屏";
        else reason = "画面无更新(帧间无差异)";
        checkConclude(false, reason);
    }};

    /** 检查结论: 占位卡+回调;失败 2s 后自动回收,通过保持上镜 */
    private void checkConclude(boolean ok, String reason) {
        if (mGone) return;
        android.util.Log.i("VdSession", "应用画面检查: " + (ok ? "通过" : "失败")
                + " (" + reason + ") frames=" + mFrameN + " nonBlack=" + mNonBlackN);
        if (!ok) {
            mPlaceholder = "检查失败: " + reason;
            postCompose();
            mHandler.postDelayed(new Runnable() { @Override public void run() {
                teardown("app_gone");
            }}, 2000);
        }
        postHostAppCheck(ok, reason);
    }

    private void postHostAppCheck(final boolean ok, final String reason) {
        mHandler.post(new Runnable() { @Override public void run() {
            Host h = mSilent ? null : mHost;
            if (h != null) h.onAppCheckResult(ok, reason);
        }});
    }

    /* ==================== ④ 合成(帧线程) ==================== */

    /** 光标跟随(主线程 pushPose 回喂;content 1600 坐标;节流重绘) */
    void onPointer(float px, float py) {
        mCurOn = inAppRect(py);
        mCurX = mapX(px);
        mCurY = mapY(py);
        long now = SystemClock.uptimeMillis();
        if (now - mLastCurMs >= CURSOR_MIN_MS) {
            mLastCurMs = now;
            postCompose();
        }
    }

    private void postCompose() {
        if (!mGone) mFrameHandler.post(mComposeTick);
    }

    private final Runnable mComposeTick = new Runnable() { @Override public void run() {
        compose();
    }};

    /** 帧缓存/占位卡/光标 → GL 输入面(Canvas 生产者;缓冲尺寸=VrGlRenderer setVideoSize 1600×900) */
    private void compose() {
        if (mGone) return;
        Surface s = mGlass;
        if (s == null) return;
        Canvas c = null;
        try { c = s.lockCanvas(null); } catch (Throwable t1) {
            try { c = s.lockHardwareCanvas(); } catch (Throwable ignored) { }
        }
        if (c == null) return;
        try {
            try {
                int cw = c.getWidth(), ch = c.getHeight();
                float k = cw / (float) VD_W;             // 缓冲未及 setVideoSize 时仍等比正确
                String ph = mPlaceholder;
                if (ph != null) {
                    c.drawColor(0xFF101418);
                    drawCard(c, ph, cw, ch);
                } else if (mFrame != null) {
                    RectF dst = new RectF(0, 0, cw, ch);
                    c.drawBitmap(mFrame, null, dst, mPaint);
                } else {
                    c.drawColor(0xFF101418);
                    drawCard(c, "正在启动 " + mPkg + " ...", cw, ch);
                }
                if (mCurOn && mCurY >= 0 && mCurY <= VD_H) {   // §8.3 光标照常显示
                    float scale = (cw / 1600f) * 1.0f;           // 与桌面指针同尺寸(臂 140px)
                    StandbyView.drawCross(c, mCurX * k, mCurY * k, mCursorP, mCursorDot, scale * 0.55f);
                }
            } catch (Throwable ignored) { }              // 毁屏竞态(mFrame recycle)不炸帧线程
        } finally {
            try { s.unlockCanvasAndPost(c); } catch (Throwable ignored) { }
        }
    }

    /** 居中提示卡(启动中/应用已退出占位,§8.5) */
    private void drawCard(Canvas c, String text, int cw, int ch) {
        float w = Math.min(cw * 0.72f, mTextP.measureText(text) + 120);
        float h = 150f;
        RectF r = new RectF((cw - w) / 2f, (ch - h) / 2f, (cw + w) / 2f, (ch + h) / 2f);
        c.drawRoundRect(r, 24, 24, mCardP);
        c.drawText(text, cw / 2f, ch / 2f + 18f, mTextP);
    }

    /* ==================== 看门狗(主线程 500ms;§8.4②) ==================== */

    private final Runnable mWatch = new Runnable() { @Override public void run() {
        if (mGone) return;
        long now = SystemClock.uptimeMillis();
        try {
            IShellService sh = mShell;
            if (sh == null || !sh.asBinder().isBinderAlive()) {
                teardown("shizuku_lost");            // §8.4②④ binder 死亡回收
                return;
            }
        } catch (Throwable t) {
            teardown("shizuku_lost");
            return;
        }
        if (!mFirstReported && mMode == MODE_APP && now - mBeginMs > LAUNCH_TIMEOUT_MS) {
            fail("launch_fail");                     // §8.4 启动 3s 无有效帧(全黑启动也算失败)
            return;
        }
        if (mPlaceholder == null && mFirstReported && mMode != MODE_APPCHECK && mBlackSince > 0
                && SystemClock.elapsedRealtime() - mBlackSince >= BLACK_GONE_MS) {
            mPlaceholder = "应用已退出 - 按 Home 返回";   // §8.5 占位卡
            postCompose();
            mHandler.postDelayed(new Runnable() { @Override public void run() {
                teardown("app_gone");                // 2s 后自动毁 VD 回桌面
            }}, 2000);
        }
        mHandler.postDelayed(this, 500);
    }};

    /* ==================== 自检测试帧(vdtest;帧线程 400ms 节拍) ==================== */

    private final Runnable mPatternTick = new Runnable() { @Override public void run() {
        if (mGone || mMode != MODE_CARD) return;
        drawPatternIntoReader();
        mHandler.postDelayed(this, 400);
    }};

    /** 向 ImageReader 面画测试卡(彩条+移动条+文字)——无应用自证 ①→②→④ 全链 */
    private void drawPatternIntoReader() {
        try {
            Surface s = mReader != null ? mReader.getSurface() : null;
            if (s == null) return;
            Canvas c = null;
            try { c = s.lockCanvas(null); } catch (Throwable t1) {
                try { c = s.lockHardwareCanvas(); } catch (Throwable ignored) { }
            }
            if (c == null) return;
            try {
                int w = c.getWidth(), h = c.getHeight();
                int[] cols = {0xFFE74C3C, 0xFFE67E22, 0xFFF1C40F, 0xFF2ECC71,
                        0xFF3498DB, 0xFF9B59B6, 0xFFECF0F1, 0xFF2C3E50};
                for (int i = 0; i < 8; i++) {
                    mCardP.setColor(cols[i]);
                    c.drawRect(w * i / 8f, 0, w * (i + 1) / 8f, h * 0.62f, mCardP);
                }
                mCardP.setColor(0xFF101418);
                c.drawRect(0, h * 0.62f, w, h, mCardP);
                long sec = SystemClock.elapsedRealtime() / 1000;
                float off = (sec % 4) * (w / 4f);
                mCursorP.setColor(0xFF40FF70);
                c.drawLine(off, h * 0.72f, off + w / 8f, h * 0.72f, mCursorP);
                mTextP.setColor(0xFFE8E2D0);
                mTextP.setTextSize(h * 0.14f);
                c.drawText("GlassTheater VD 自检 #" + sec + "  id=" + mDisplayId,
                        w / 2f, h * 0.86f, mTextP);
            } finally {
                try { s.unlockCanvasAndPost(c); } catch (Throwable ignored) { }
            }
        } catch (Throwable t) {
            android.util.Log.w("VdSession", "pattern " + t);
        }
    }

    /* ==================== 开关与黑名单(§8.4/§8.5;静态只读助手) ==================== */

    private static SharedPreferences p(Context c) {
        return c.getApplicationContext().getSharedPreferences("vdprefs", Context.MODE_PRIVATE);
    }

    /** 「应用上镜」总开关(§8.5 默认开;关=永远走手机链路) */
    public static boolean enabled(Context c) {
        try { return p(c).getBoolean("vd_enabled", true); } catch (Throwable t) { return true; }
    }

    /** 黑名单判定: 硬前缀/规则 + 运行时自学习集(§8.4①②) */
    public static boolean blacklisted(Context c, String pkg) {
        if (pkg == null || pkg.length() == 0) return true;
        for (int i = 0; i < HARD_BL.length; i++) {
            if (pkg.startsWith(HARD_BL[i])) return true;
        }
        if (pkg.contains("inputmethod") || pkg.contains(".launcher")
                || pkg.contains("wallpaper")) return true;
        try {
            java.util.Set<String> bl = p(c).getStringSet("bl", null);
            return bl != null && bl.contains(pkg);
        } catch (Throwable t) {
            return false;
        }
    }

    /** 运行时自学习记入(下次直接手机启动) */
    private static void blacklist(Context c, String pkg) {
        try {
            SharedPreferences sp = p(c);
            java.util.Set<String> bl = new java.util.HashSet<String>(
                    sp.getStringSet("bl", new java.util.HashSet<String>()));
            bl.add(pkg);
            sp.edit().putStringSet("bl", bl).commit();
        } catch (Throwable ignored) { }
    }
}
