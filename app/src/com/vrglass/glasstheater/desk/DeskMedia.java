package com.vrglass.glasstheater.desk;

import android.content.Context;
import android.database.Cursor;
import android.media.MediaPlayer;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.util.Log;
import android.view.Surface;

/**
 * 桌面视频墙媒体源(docs/06 §1 第 3 层, 走 VrGlRenderer 现有 OES 管线):
 * MediaStore 最新视频倒序循环播放;无媒体权限/无视频 → 静默空墙, 面板照常渲染。
 * P2 起由桌面「媒体库」交互选片;P1 自动轮播兜底演示。
 * 线程纪律(实测 -22 修复):attach 来自 GL 线程且可多次 → 扫库/开播放器全部收敛主线程。
 */
public class DeskMedia {
    public interface Host {
        void onVideoSize(int w, int h);
        void onLibrary(String[] titles);   // 扫库完成(最新在前, ≤MAX_ITEMS)
    }

    private static final String TAG = "DeskMedia";
    private static final int MAX_ITEMS = 20;

    private final Context mCtx;
    private final Host mHost;
    private final String[] mPaths = new String[MAX_ITEMS];
    private int mCount, mIndex;
    private MediaPlayer mPlayer;
    private volatile Surface mSurface;              // DEV-T1(N4/C3): GL 线程写(attach)/主线程读写(detach/attachInner/open)
    private volatile boolean mWantPlay;             // DEV-T1(N4/C3): 同上, 保主线程读到最新意图防误跳起播
    private boolean mScanned;
    private int mFailRun;                           // 连续失败计数(全库失败防打环)
    private final Handler mMain = new Handler(Looper.getMainLooper());

    public DeskMedia(Context ctx, Host host) {
        mCtx = ctx;
        mHost = host;
    }

    /** 桌面上屏(GL 输入面就绪):扫库 + 起播。可多次调用(surface 重建);收敛主线程。 */
    public void attach(Surface s) {
        mSurface = s;
        mWantPlay = true;
        mMain.post(new Runnable() { @Override public void run() { attachInner(); } });
    }

    private void attachInner() {
        if (!mWantPlay || mSurface == null) return;
        if (!mScanned) {
            mScanned = true;
            scanAndOpen();
        } else if (mCount > 0) {
            open(mIndex);                           // surface 换新/重建 → 当前条目重开
        }
    }

    /** 桌面下屏:停播释放(插回后 attach 重新起播) */
    public void detach() {
        mWantPlay = false;
        releasePlayer();
        mSurface = null;
    }

    public void release() {
        detach();
        mCount = 0;
    }

    private void scanAndOpen() {
        mCount = 0;
        mIndex = 0;
        Cursor c = null;
        try {
            c = mCtx.getContentResolver().query(
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                    new String[]{MediaStore.Video.Media.DATA},
                    null, null,
                    MediaStore.Video.Media.DATE_ADDED + " DESC");
            if (c != null) {
                while (c.moveToNext() && mCount < MAX_ITEMS) {
                    String p = c.getString(0);
                    if (p != null && p.length() > 0) mPaths[mCount++] = p;
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "scan fail(无 READ_MEDIA_VIDEO?): " + t);
        } finally {
            if (c != null) c.close();
        }
        Log.i(TAG, "视频墙候选 " + mCount + " 条");
        if (mHost != null) {
            String[] titles = new String[mCount];
            for (int i = 0; i < mCount; i++) {
                String p = mPaths[i];
                int k = p.lastIndexOf('/');
                titles[i] = k >= 0 ? p.substring(k + 1) : p;
            }
            mHost.onLibrary(titles);
        }
        if (mCount > 0) open(mIndex);
    }

    /** 仅主线程调用(attach/playPath/onPrepared/onError 全在主线程) */
    private void open(final int idx) {
        releasePlayer();
        if (idx >= mCount || mSurface == null || !mWantPlay) return;
        if (mFailRun >= mCount) {                   // 全候选连续失败 → 停止尝试
            Log.w(TAG, "全候选失败, 视频墙置空");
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
                    if (mPlayer == p && mCount > 0) {
                        mIndex = (mIndex + 1) % mCount;
                        open(mIndex);
                    }
                }
            });
            mp.setOnErrorListener(new MediaPlayer.OnErrorListener() {
                @Override public boolean onError(MediaPlayer p, int what, int extra) {
                    Log.w(TAG, "播放错误 " + what + "/" + extra + ", 跳下一条");
                    if (mPlayer == p && mCount > 0) {
                        mFailRun++;
                        mIndex = (mIndex + 1) % mCount;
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
        }
    }

    /** 第 i 条候选路径(越界返回 null;媒体库行点击→playPath 用) */
    public String pathAt(int i) {
        return i >= 0 && i < mCount ? mPaths[i] : null;
    }

    /** 指定路径播放(P2 媒体库选片入口;不在候选集则插到队首)。主线程调用。 */
    public void playPath(String path) {
        if (path == null) return;
        mFailRun = 0;
        for (int i = 0; i < mCount; i++) {
            if (path.equals(mPaths[i])) { mIndex = i; open(i); return; }
        }
        if (mCount < MAX_ITEMS) {
            System.arraycopy(mPaths, 0, mPaths, 1, mCount);
            mPaths[0] = path;
            mCount++;
        } else {
            mPaths[0] = path;
        }
        mIndex = 0;
        open(0);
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
