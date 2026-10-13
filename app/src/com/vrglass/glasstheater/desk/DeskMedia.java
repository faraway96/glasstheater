package com.vrglass.glasstheater.desk;

import android.content.Context;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.media.MediaMetadataRetriever;
import android.media.MediaPlayer;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.util.Log;
import android.view.Surface;

import com.vrglass.glasstheater.MediaFilters;

/**
 * 桌面视频墙媒体源(docs/06 §1 第 3 层, 走 VrGlRenderer 现有 OES 管线)。
 * DES-06 N1 海报轮播(P0):墙面默认=海报卡(封面帧+下缘片名条烘焙进同一张位图),
 * 8s 定时交叉淡入切换;点海报墙=播该片;PlayHistory 首条置顶+断点角标。
 *
 * 关键架构(红线合规):视频墙 quad 与 OES 纹理都在 VrGlRenderer(本批零触碰)——海报不走
 * desk 场景新 quad(会被渲染器最后绘制的 OES 墙盖住), 而是把海报画进渲染器现成的输入
 * Surface(Surface.lockCanvas CPU 生产线 → 同一 SurfaceTexture → 既有 OES 墙):
 * draw call 零增量、纹理绑定零增量, 纹理上传只发生在海报切换瞬间(秒级)。
 * 点播/静播时 MediaPlayer 换回同一 Surface 的 GPU 生产线(一条 buffer queue 单生产者)。
 *
 * 线程纪律(实测 -22 修复):attach 来自 GL 线程且可多次 → 扫库/开播放器/lockCanvas 全部收敛主线程;
 * 封面帧合成走后台线程(desk-poster), 结果回主线程上画。
 */
public class DeskMedia {
    public interface Host {
        void onVideoSize(int w, int h);
        /** 扫库完成(最新在前, ≤MAX_ITEMS;含时长与 PlayHistory 断点行) */
        void onLibrary(String[] titles, long[] durMs, int resumeIdx, long resumeMs);
    }

    private static final String TAG = "DeskMedia";
    private static final int MAX_ITEMS = 20;
    /** 海报位图规格(DES-06 §4.2):640×360, 下缘 64px 片名条烘焙进同纹理 */
    static final int POSTER_W = 640, POSTER_H = 360, POSTER_STRIP = 64;
    /** 海报停留时长与交叉淡入步进(DES-06 §6 N1) */
    static final long POSTER_DWELL_MS = 8000;
    private static final long FADE_STEP_MS = 90;
    private static final int FORCE_W = 1280, FORCE_H = 720;   // 海报期强制 16:9(压回上次视频的异形 buffer)
    /** 封面 LRU 上限(DES-06 §7.2: ≤9MB RGB_565) */
    private static final int POSTER_CACHE_BYTES = 9 * 1024 * 1024;

    private final Context mCtx;
    private final Host mHost;
    private final String[] mPaths = new String[MAX_ITEMS];
    private final long[] mDurs = new long[MAX_ITEMS];
    private int mCount, mIndex;
    private MediaPlayer mPlayer;
    private volatile Surface mSurface;              // DEV-T1(N4/C3): GL 线程写(attach)/主线程读写(detach/attachInner/open)
    private volatile boolean mWantPlay;             // DEV-T1(N4/C3): 同上, 保主线程读到最新意图防误跳起播
    private boolean mScanned;
    private int mFailRun;                           // 连续失败计数(全库失败防打环)
    private final Handler mMain = new Handler(Looper.getMainLooper());

    /* ---- DES-06 N1 海报轮播状态(全部主线程触碰) ---- */
    private boolean mPosterMode = true;             // true=墙面为海报(未在播视频)
    private int mPosterIdx;                         // 当前海报=候选索引
    private int mResumeIdx = -1;                    // PlayHistory 首条在候选内的下标(-1=无)
    private long mResumeMs;
    private boolean mPosterTickScheduled;
    private final Runnable mPosterTick = new Runnable() { @Override public void run() { stepPoster(1); } };
    /** 封面/海报 LRU(key=候选索引;RGB_565 640×360≈450KB/张) */
    private final android.util.LruCache<Integer, Bitmap> mPosters =
            new android.util.LruCache<Integer, Bitmap>(POSTER_CACHE_BYTES) {
                @Override protected int sizeOf(Integer k, Bitmap v) {
                    return v.getRowBytes() * v.getHeight();
                }
            };
    private int mComposeSeq;                        // 合成请求序号(防过期回填)

    public DeskMedia(Context ctx, Host host) {
        mCtx = ctx;
        mHost = host;
    }

    /** 桌面上屏(GL 输入面就绪):扫库 + 起海报轮播。可多次调用(surface 重建);收敛主线程。 */
    public void attach(Surface s) {
        mSurface = s;
        mWantPlay = true;
        mMain.post(new Runnable() { @Override public void run() { attachInner(); } });
    }

    private void attachInner() {
        if (!mWantPlay || mSurface == null) return;
        if (!mScanned) {
            mScanned = true;
            enterPosters("扫库中…");                 // 首帧即有内容(黑墙→海报, <100ms)
            scanAndOpen();
        } else if (mCount > 0) {
            enterPosters(null);                     // surface 换新/重建 → 回到海报轮播
        } else {
            enterPosters("媒体库为空 · 可在手机 App 添加");
        }
    }

    /** 桌面下屏:停播释放(插回后 attach 重新起播) */
    public void detach() {
        mWantPlay = false;
        stopPosterTick();
        releasePlayer();
        mSurface = null;
    }

    public void release() {
        detach();
        mCount = 0;
        mPosters.evictAll();
    }

    /* ================= 海报轮播(DES-06 N1, 主线程) ================= */

    /** 进入海报模式:停播放器 → 压回 16:9 buffer → 立即上当前海报 → 8s 定时。 */
    private void enterPosters(String placeholderText) {
        mPosterMode = true;
        stopPosterTick();
        releasePlayer();
        if (mHost != null) mHost.onVideoSize(FORCE_W, FORCE_H);   // 上次视频异形 buffer → 16:9
        if (mCount == 0) {                                        // 空库/未扫完: 静态占位海报
            mPosterIdx = 0;
            drawPosterLocked(placeholderText != null ? placeholderText : "媒体库为空 · 可在手机 App 添加", null, 1f);
            return;
        }
        if (mPosterIdx >= mCount) mPosterIdx = 0;
        ensurePoster(mPosterIdx);
        drawPosterLocked(null, null, 1f);
        schedulePosterTick();
    }

    private void schedulePosterTick() {
        stopPosterTick();
        if (mCount > 0) {
            mPosterTickScheduled = true;
            mMain.postDelayed(mPosterTick, POSTER_DWELL_MS);
        }
    }

    private void stopPosterTick() {
        if (mPosterTickScheduled) {
            mPosterTickScheduled = false;
            mMain.removeCallbacks(mPosterTick);
        }
    }

    /** 海报切换(桌面 swipe/8s tick;dir=+1 下一张 / -1 上一张)。主线程调用。 */
    public void stepPoster(int dir) {
        if (!mPosterMode || mCount <= 0 || mSurface == null || !mWantPlay) return;
        int prev = mPosterIdx;
        mPosterIdx = posterStep(mPosterIdx, dir, mCount);
        if (mPosterIdx == prev) return;
        ensurePoster(mPosterIdx);
        Log.i(TAG, "海报切换 → " + mPosterIdx + " " + titleOf(mPosterIdx));
        Bitmap from = mPosters.get(prev);                     // 交叉淡入:旧帧打底, 新帧 alpha 三步爬升
        Bitmap to = mPosters.get(mPosterIdx);
        if (from == null || to == null) {                     // 未合成完: 直切(合成回来自动重画)
            drawPosterLocked(null, null, null, 1f);
        } else {
            drawPosterLocked(null, null, to, 1f);             // 先落新帧(旧帧不再覆盖)
            for (int k = 1; k <= 3; k++) {
                final float a = k / 3f;
                final Bitmap f = from, t = to;
                mMain.postDelayed(new Runnable() { @Override public void run() {
                    if (mPosterMode && mSurface != null) drawPosterLocked(null, f, t, a);
                }}, k * FADE_STEP_MS);
            }
        }
        schedulePosterTick();
    }

    /** 点海报墙=播当前海报片(DeskScene 墙命中 → Host.onWallTap → 这里;主线程)。 */
    /** P3 迭代五: 墙面点击可发声诊断(媒体库空时宿主给提示而非静默) */
    public boolean hasMedia() { return mCount > 0; }

    public void playCurrent() {
        if (mCount <= 0) return;
        playCandidate(mPosterIdx);
    }

    /** 海报索引步进(纯函数, 单测钉住;环回)。 */
    static int posterStep(int idx, int dir, int n) {
        if (n <= 0) return 0;
        int r = (idx + dir) % n;
        return r < 0 ? r + n : r;
    }

    /** ms → h:mm:ss / mm:ss(纯函数, 单测钉住)。 */
    static String mmss(long ms) {
        if (ms < 0) ms = 0;
        long s = ms / 1000;
        long h = s / 3600;
        long m = (s % 3600) / 60;
        long ss = s % 60;
        return h > 0
                ? String.format("%d:%02d:%02d", h, m, ss)
                : String.format("%02d:%02d", m, ss);
    }

    /** 后台合成缺失的海报(单飞;完成后主线程上画)。 */
    private void ensurePoster(final int idx) {
        if (mPosters.get(idx) != null) return;
        mComposeSeq++;
        final int seq = mComposeSeq;
        final String path = mPaths[idx];
        final String title = titleOf(idx);
        final long dur = mDurs[idx];
        final boolean resume = idx == mResumeIdx;
        final long pos = resume ? mResumeMs : 0;
        new Thread(new Runnable() { @Override public void run() {
            Bitmap cover = null;
            try {
                MediaMetadataRetriever r = new MediaMetadataRetriever();
                r.setDataSource(path);
                cover = r.getFrameAtTime(10_000_000L,
                        MediaMetadataRetriever.OPTION_CLOSEST_SYNC);   // DES-06: @10s 封面帧
                r.release();
            } catch (Throwable t) {
                Log.w(TAG, "封面帧失败(纯色+片名兜底): " + title);
            }
            Bitmap poster = composePoster(title, dur, resume, pos, cover);
            if (poster == null) return;
            synchronized (mPosters) { mPosters.put(idx, poster); }
            mMain.post(new Runnable() { @Override public void run() {
                if (mPosterMode && mPosterIdx == idx && mComposeSeq == seq
                        && mSurface != null && mWantPlay) {
                    drawPosterLocked(null, null, 1f);
                }
            }});
        }}, "desk-poster").start();
    }

    /**
     * 海报位图合成(640×360 RGB_565):封面帧 center-crop 填充上部, 下缘 64px 片名条
     * (片名 44px 白 + 时长 28px 三级灰;断点行 → 「▶ 看到 mm:ss」琥珀)——同纹理烘焙, 不另加 draw。
     * cover=null → 纯色 #2C2C2E+片名(DES-06 认可的兜底)。
     */
    static Bitmap composePoster(String title, long durMs, boolean resume, long posMs, Bitmap cover) {
        try {
            Bitmap b = Bitmap.createBitmap(POSTER_W, POSTER_H, Bitmap.Config.RGB_565);
            Canvas c = new Canvas(b);
            c.drawColor(0xFF2C2C2E);   // DES-03 gt_bg_card_alt 兜底底色
            int coverH = POSTER_H - POSTER_STRIP;
            if (cover != null) {
                int cw = cover.getWidth(), ch = cover.getHeight();
                if (cw > 0 && ch > 0) {
                    float scale = Math.max(POSTER_W / (float) cw, coverH / (float) ch);
                    int dw = (int) (cw * scale), dh = (int) (ch * scale);
                    Bitmap scaled = Bitmap.createScaledBitmap(cover, Math.max(1, dw),
                            Math.max(1, dh), true);
                    if (scaled != cover) cover.recycle();
                    int sx = Math.max(0, (scaled.getWidth() - POSTER_W) / 2);
                    int sy = Math.max(0, (scaled.getHeight() - coverH) / 2);
                    c.drawBitmap(scaled, sx, sy, new Paint(Paint.FILTER_BITMAP_FLAG));
                }
            }
            Paint strip = new Paint(Paint.ANTI_ALIAS_FLAG);
            strip.setColor(0xE11C1C1E);   // gt_bg_card @88% 片名条
            c.drawRect(0, coverH, POSTER_W, POSTER_H, strip);
            Paint name = new Paint(Paint.ANTI_ALIAS_FLAG);
            name.setColor(0xFFFFFFFF);
            name.setTextSize(44f);
            String t = title != null ? title : "";
            while (t.length() > 2 && name.measureText(t) > POSTER_W - 220f) {
                t = t.substring(0, t.length() - 2) + "…";
            }
            c.drawText(t, 20f, coverH + 44f, name);
            Paint right = new Paint(Paint.ANTI_ALIAS_FLAG);
            right.setTextSize(28f);
            right.setTextAlign(Paint.Align.RIGHT);
            if (resume) {
                right.setColor(0xFFFF9D3F);   // gt_accent 断点行
                c.drawText("▶ 看到 " + mmss(posMs), POSTER_W - 20f, coverH + 40f, right);
            } else if (durMs > 0) {
                right.setColor(0xFF8E8E93);   // gt_text_tertiary 时长
                c.drawText(mmss(durMs), POSTER_W - 20f, coverH + 40f, right);
            }
            return b;
        } catch (Throwable t) {
            return null;
        }
    }

    /** 当前海报上画(lockCanvas CPU 生产线;主线程)。text!=null → 占位文本帧。 */
    private void drawPosterLocked(String text, Bitmap bmp, float alpha) {
        drawPosterLocked(text, null, bmp, alpha);
    }

    private void drawPosterLocked(String text, Bitmap under, Bitmap over, float alpha) {
        Surface s = mSurface;
        if (s == null || !mWantPlay) return;
        Canvas c = null;
        try {
            c = s.lockCanvas(null);
            if (c == null) return;
            int cw = c.getWidth(), ch = c.getHeight();
            Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
            paint.setAlpha((int) (255 * Math.max(0f, Math.min(1f, alpha))));
            c.drawColor(0xFF000000);
            if (text != null) {   // 占位海报(空库/扫库中)
                c.drawColor(0xFF1C1C1E);
                Paint t = new Paint(Paint.ANTI_ALIAS_FLAG);
                t.setColor(0xFF8E8E93);
                t.setTextSize(44f);
                t.setTextAlign(Paint.Align.CENTER);
                c.drawText(text, cw / 2f, ch / 2f, t);
                return;
            }
            Bitmap cur = mPosters.get(mPosterIdx);
            if (cur == null) {    // 合成在途: 画已就绪的另一张打底(切海报路径), 否则黑底
                if (under != null) c.drawBitmap(under, null, new RectF(0, 0, cw, ch), paint);
                return;
            }
            if (under != null && alpha < 1f) {
                Paint base = new Paint(Paint.FILTER_BITMAP_FLAG);
                c.drawBitmap(under, null, new RectF(0, 0, cw, ch), base);
            }
            c.drawBitmap(cur, null, new RectF(0, 0, cw, ch), paint);
            if (over != null && over != cur) {
                c.drawBitmap(over, null, new RectF(0, 0, cw, ch), paint);
            }
        } catch (Throwable t) {
            Log.w(TAG, "海报上画失败: " + t);
        } finally {
            if (c != null) {
                try { s.unlockCanvasAndPost(c); } catch (Throwable ignored) { }
            }
        }
    }

    private String titleOf(int idx) {
        String p = mPaths[idx];
        int k = p != null ? p.lastIndexOf('/') : -1;
        String name = k >= 0 ? p.substring(k + 1) : (p != null ? p : "");
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;   // 片名=去扩展名文件名
    }

    /* ================= 扫库与播放(原管线, 语义微调见注释) ================= */

    /**
     * 逆向素材**主动防御**(DEV-ASSET-CLEAN 2026-10-13)。
     * 背景: 3D 桌面媒体墙走 MediaStore 全盘扫(无过滤), 而逆向分析产物
     * `apk_work/rev/apk_extract/res/*.mp4`(来自 com.huawei.vrhandle 解包)本身位于
     * /sdcard 下可被索引 —— 2026-10-13 实测这 8 个文件确实在 MediaStore 里
     * (`content query content://media/external/video/media` Row 4-11),
     * 即**会作为海报/墙候选出现在产品界面上**。
     * 处置两道: ①`apk_work/.nomedia` 阻断 MediaStore 索引(治本); ②路径过滤(防御同类:
     * 即使别的逆向/开发产物目录被扫进库也不上墙)。两道互不依赖, 取「或」语义。
     * 只排除**分析/构建/逆向产物目录**, 不碰用户媒体目录(DCIM/Download/Movies/Pictures 等)。
     *
     * REV-CLEAN P1-1(2026-10-13): 判据已收敛到**单一实现** {@link MediaFilters}
     * ——同一张 MediaStore 表另有两处消费点(`MainActivity` App 主界面、
     * `GlassService` 2D 待机页媒体卡)此前无路径过滤, 三处现共用同一判据源。
     * 下方两个常量保留为**派生视图**(委托 MediaFilters 推导), 仅供既有单测读取,
     * 不再是独立判据(避免三处各自漂移)。
     */
    static final String EXCLUDE_SELECTION = MediaFilters.SELECTION;

    /** 与 {@link #EXCLUDE_SELECTION} 一一对应的通配(顺序一致)。 */
    static final String[] EXCLUDE_ARGS = MediaFilters.selectionArgs();

    /**
     * 与 {@link #EXCLUDE_SELECTION} 等价的纯 Java 判定(供单测与硬过滤双保险;
     * 路径为 null 视为不排除)。实现已迁至 {@link MediaFilters}(单一判据源)。
     */
    static boolean isExcludedPath(String path) {
        return MediaFilters.isExcludedPath(path);
    }

    private void scanAndOpen() {
        mCount = 0;
        mIndex = 0;
        Cursor c = null;
        try {
            c = mCtx.getContentResolver().query(
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                    new String[]{MediaStore.Video.Media.DATA, MediaStore.Video.Media.DURATION},
                    EXCLUDE_SELECTION, EXCLUDE_ARGS,
                    MediaStore.Video.Media.DATE_ADDED + " DESC");
            if (c != null) {
                while (c.moveToNext() && mCount < MAX_ITEMS) {
                    String p = c.getString(0);
                    if (p != null && p.length() > 0 && !isExcludedPath(p)) {
                        mPaths[mCount] = p;
                        mDurs[mCount] = c.isNull(1) ? 0 : c.getLong(1);
                        mCount++;
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "scan fail(无 READ_MEDIA_VIDEO?): " + t);
        } finally {
            if (c != null) c.close();
        }
        applyResumeFirst();   // DES-06 §4.3/N1: PlayHistory 首条置顶(候选/时长同步换位)
        Log.i(TAG, "视频墙候选 " + mCount + " 条" + (mResumeIdx >= 0 ? " 断点=" + mPaths[mResumeIdx] : ""));
        if (mHost != null) {
            String[] titles = new String[mCount];
            long[] durs = new long[mCount];
            for (int i = 0; i < mCount; i++) {
                titles[i] = titleOf(i);
                durs[i] = mDurs[i];
            }
            mHost.onLibrary(titles, durs, mResumeIdx, mResumeMs);
        }
        if (mCount > 0) enterPosters(null);   // N1: 不再自动开播, 墙面=海报轮播
        else enterPosters("媒体库为空 · 可在手机 App 添加");
    }

    /** PlayHistory 首条若在候选内 → 置顶(paths/durs 同步换位, 记断点)。 */
    private void applyResumeFirst() {
        try {
            String[][] hist = com.vrglass.glasstheater.PlayHistory.latest(mCtx, 5);
            for (String[] h : hist) {
                if (h == null || h.length < 4) continue;
                String p = h[0];
                for (int i = 0; i < mCount; i++) {
                    if (p != null && p.equals(mPaths[i])) {
                        if (i != 0) {   // 换位到队首(其余保序)
                            String tp = mPaths[i];
                            long td = mDurs[i];
                            System.arraycopy(mPaths, 0, mPaths, 1, i);
                            System.arraycopy(mDurs, 0, mDurs, 1, i);
                            mPaths[0] = tp;
                            mDurs[0] = td;
                        }
                        mResumeIdx = 0;
                        mResumeMs = Long.parseLong(h[2]);
                        mPosterIdx = 0;
                        return;
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "PlayHistory 读取失败: " + t);
        }
        mResumeIdx = -1;
        mResumeMs = 0;
    }

    /** 仅主线程调用(attach/playPath/onPrepared/onError 全在主线程) */
    private void open(final int idx) {
        releasePlayer();
        if (idx >= mCount || mSurface == null || !mWantPlay) return;
        if (mFailRun >= mCount) {                   // 全候选连续失败 → 停止尝试
            Log.w(TAG, "全候选失败, 视频墙置空");
            enterPosters(null);
            return;
        }
        try {
            MediaPlayer mp = new MediaPlayer();
            mp.setAudioStreamType(android.media.AudioManager.STREAM_MUSIC);
            mp.setDataSource(mPaths[idx]);
            mp.setSurface(mSurface);
            mp.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
                @Override public void onPrepared(MediaPlayer p) {
                    if (mPlayer != p || !mWantPlay) return;
                    mFailRun = 0;
                    if (mHost != null) {
                        mHost.onVideoSize(p.getVideoWidth(), p.getVideoHeight());
                    }
                    p.setLooping(false);
                    p.start();
                    Log.i(TAG, "视频墙播放: " + mPaths[idx]);
                }
            });
            mp.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
                @Override public void onCompletion(MediaPlayer p) {
                    if (mPlayer == p) {
                        // N1: 播完回海报轮播(墙面=陈列态;不再自动连播下一条)
                        if (mWantPlay) enterPosters(null);
                    }
                }
            });
            mp.setOnErrorListener(new MediaPlayer.OnErrorListener() {
                @Override public boolean onError(MediaPlayer p, int what, int extra) {
                    Log.w(TAG, "播放错误 " + what + "/" + extra + ", 跳下一条");
                    if (mPlayer == p && mCount > 0) {
                        mFailRun++;
                        mIndex = posterStep(mIndex, 1, mCount);
                        open(mIndex);
                    }
                    return true;
                }
            });
            mPlayer = mp;
            mp.prepareAsync();
        } catch (Throwable t) {
            Log.w(TAG, "open fail: " + mPaths[idx] + " " + t);
            mFailRun++;
            if (idx + 1 < mCount) open(idx + 1);
            else if (mWantPlay) enterPosters(null);
        }
    }

    /** 第 i 条候选路径(越界返回 null;媒体库行点击→playPath 用) */
    public String pathAt(int i) {
        return i >= 0 && i < mCount ? mPaths[i] : null;
    }

    /** 指定路径播放(P2 媒体库选片入口;不在候选集则插到队首)。主线程调用。
     *  N1: 播放离开海报模式;播完 onCompletion 回海报(定位到本片海报)。 */
    public void playPath(String path) {
        if (path == null) return;
        mFailRun = 0;
        stopPosterTick();
        mPosterMode = false;
        for (int i = 0; i < mCount; i++) {
            if (path.equals(mPaths[i])) { mIndex = i; mPosterIdx = i; open(i); return; }
        }
        if (mCount < MAX_ITEMS) {
            System.arraycopy(mPaths, 0, mPaths, 1, mCount);
            System.arraycopy(mDurs, 0, mDurs, 1, mCount);
            mPaths[0] = path;
            mDurs[0] = 0;
            mCount++;
        } else {
            mPaths[0] = path;
            mDurs[0] = 0;
        }
        mIndex = 0;
        mPosterIdx = 0;
        open(0);
    }

    /** 播候选第 i 条(海报点击/媒体库行共用入口语义;主线程)。 */
    private void playCandidate(int i) {
        if (i < 0 || i >= mCount) return;
        mFailRun = 0;
        stopPosterTick();
        mPosterMode = false;
        mIndex = i;
        mPosterIdx = i;
        open(i);
    }

    private void releasePlayer() {
        if (mPlayer != null) {
            try { mPlayer.setSurface(null); } catch (Throwable ignored) { }
            try { mPlayer.stop(); } catch (Throwable ignored) { }
            try { mPlayer.release(); } catch (Throwable ignored) { }
            mPlayer = null;
        }
    }
}
