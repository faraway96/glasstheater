package com.vrglass.glasstheater;

import android.app.Activity;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.Toast;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 无眼镜 2D 桌面预览 harness（自测用，不在产品路径）。
 *
 * <p>★★ 2026-10-18 阶段一收敛：本页此前把 {@link StandbyView} 直接挂进窗口，
 * 由系统合成器原样上屏 —— 那是**第三种画法**：既不是眼镜的 GL 管线，也不是
 * 3D 桌面预览的 VrGlRenderer，看到的是"没有畸变、没有面板补偿"的画面。
 * 用这种画面调参数，等于拿一个不存在的输出形态当参照。
 *
 * <p>现在与 3D 桌面预览（{@link DeskPreviewActivity}）**完全同构**：
 * <pre>
 *   StandbyView ──离屏渲染──→ Bitmap ──→ VrGlRenderer ──→ Cv10 畸变 ──→ SurfaceView
 * </pre>
 * 也就是说：这里看到什么，眼镜上就是什么（差别仅在 mPanelRoll：
 * 手机没有那块物理反装的面板，所以不做 ±90 补偿）。
 *
 * <p>保留的自测能力：假数据、指针拖动、命中区域分发（与
 * {@code GlassService.dispatchStandbyRegions} 同表）。
 */
public class StandbyPreviewActivity extends Activity {
    private StandbyView mView;
    private VrGlRenderer mGl;
    private SurfaceView mSv;
    private final Handler mUi = new Handler(Looper.getMainLooper());
    private final SimpleDateFormat mFmt = new SimpleDateFormat("HH:mm:ss", Locale.CHINA);
    private final SimpleDateFormat mDateFmt = new SimpleDateFormat("M月d日 EEE", Locale.CHINA);
    private int mBriPct = 100;
    private Button mDistBtn;
    private Button mFollowBtn;
    /** 手机陀螺仪位姿源：与眼镜 ImuReader 同一渲染入口 setPose。 */
    private PhoneGazeSource mGaze;

    /** 推送节流（~60Hz）：指针拖动时避免每事件都重画 1600² 位图。 */
    private long mLastPushMs;
    /** 待机页离屏推送互斥（主线程 tick + 触摸回调可能交错）。 */
    private final Object mPushLock = new Object();

    private final Runnable mTick = new Runnable() {
        @Override public void run() {
            if (mView != null) {
                mView.setClock(mFmt.format(new Date()), mDateFmt.format(new Date()));
                pushToGl();
            }
            mUi.postDelayed(this, 1000);
        }
    };

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        setRequestedOrientation(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        FrameLayout root = new FrameLayout(this);
        mSv = new SurfaceView(this);
        root.addView(mSv, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        mSv.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override public void surfaceCreated(SurfaceHolder h) { }
            @Override public void surfaceChanged(SurfaceHolder h, int f, int w, int ht) {
                startGl(h.getSurface());
            }
            @Override public void surfaceDestroyed(SurfaceHolder h) { stopGl(); }
        });

        // 顶部控制条（与 DeskPreviewActivity 同形）
        FrameLayout bar = new FrameLayout(this);
        Button exit = new Button(this);
        exit.setText("退出");
        exit.setAlpha(0.55f);
        exit.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { finish(); }
        });
        bar.addView(exit, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.END));
        mDistBtn = new Button(this);
        mDistBtn.setAlpha(0.55f);
        mDistBtn.setText("原厂畸变:" + (VrGlRenderer.cv10Distort() != 0 ? "开" : "关"));
        mDistBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                int on = VrGlRenderer.cv10Distort() == 0 ? 1 : 0;
                VrGlRenderer.setCv10Distort(on);
                ((Button) v).setText("原厂畸变:" + (on != 0 ? "开" : "关"));
                toast(on != 0 ? "畸变: 开 (Cv10 原厂参数)" : "畸变: 关 (原始)");
            }
        });
        bar.addView(mDistBtn, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.START));
        /* 「转头」开关：手动控制相机是否跟随手机姿态。
         *   开 = 跟随（连续渲染，转头画面实时更新）
         *   关 = 冻结在当前姿态（按脏帧节流，省电；画面不随头动）
         * 与眼镜端同一入口 setPoseFollow，所以这里验证的就是线上行为。 */
        mFollowBtn = new Button(this);
        mFollowBtn.setAlpha(0.55f);
        mFollowBtn.setText("转头:关");
        mFollowBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                boolean on = mGl != null && !mGl.poseFollow();
                if (mGl != null) mGl.setPoseFollow(on);
                ((Button) v).setText("转头:" + (on ? "开" : "关"));
                toast(on ? "转头: 开(相机跟随, 连续渲染)"
                         : "转头: 关(视角冻结, 省电)");
            }
        });
        bar.addView(mFollowBtn, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER_HORIZONTAL));
        root.addView(bar, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT));
        setContentView(root);

        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);

        mView = new StandbyView(this);
        feedFakeData();
        mUi.post(mTick);

        /* ★ 手机陀螺仪接入：与 DeskPreviewActivity 同源(PhoneGazeSource)，
         *   喂进的是**同一个入口** VrGlRenderer.setPose —— 眼镜端由 ImuReader
         *   投喂, 渲染侧全链(snapshotView/snapshotQ/setHeadPose)完全复用, 零改动。
         *   ★ 常开: 姿态数据一直在更新, 是否**跟随**由「转头」按钮(setPoseFollow)决定。
         *   这样 hasPose 恒 true ⇒ 走方案 A(内容居中 + 星空背景), 与眼镜端一致。 */
        mGaze = new PhoneGazeSource();
        mGaze.start(this, new PhoneGazeSource.Sink() {
            @Override public void onGaze(float[] qDelta, float yawDeg, float pitchDeg) {
                if (mGl != null) {
                    mGl.setPose(qDelta[0], qDelta[1], qDelta[2], qDelta[3]);
                }
            }
        });
    }

    /* ---------------- GL 管线（与 DeskPreviewActivity / GlassService 同一条） ---------------- */

    private void startGl(Surface out) {
        stopGl();
        mGl = new VrGlRenderer();
        mGl.setContext(this);              // 环境球背景
        mGl.start(out, new VrGlRenderer.Host() {
            @Override public void onInputSurface(Surface s) { }
        });
        /* ★ 2026-10-19（用户定案）：2D 待机**也要接入姿态**，且由手动开关控制。
         *   原先这里只有 set3dof(false) 且**从不启动陀螺仪** —— 于是 hasPose 恒 false，
         *   预览永远走方案 B（内容放大铺满、无星空），而眼镜端 showGlStandby 是启动
         *   IMU 的方案 A（内容居中 + 星空）。**预览看到的不是产品形态。**
         *   现在与眼镜端同构：陀螺仪常开、姿态常喂，是否跟随由「转头」按钮决定。 */
        mGl.set3dof(false);        // 节奏默认节流；开启「转头」时由 setPoseFollow 联动置 true
        mGl.setSbs3d(false);       // 待机页素材不是 SBS，两组纹理各占半屏
        /* 2026-10-19: 原 setSingleEye(false)/setStereoRender(true) 两行已删 ——
         * 前者早已恒 false（单眼分支是坏组合，已整体删除），后者从不改变行为。
         * 双目各画一遍是现在的**唯一**行为，不再需要标志位。 */
        /* ★ 手机预览没有眼镜那块物理反装面板 —— 不做 ±90 补偿。
         * 真实眼镜路径（GlassService → GlassPresentation）保持默认 true。 */
        mGl.setPanelRoll(false);
        // (原 setFovY(95f) 是空操作，已删；见 VrGlRenderer fovY() 注释)
        pushToGl();
    }

    private void stopGl() {
        if (mGl != null) {
            mGl.stop();
            mGl = null;
        }
    }

    /** 把待机页离屏渲一遍并交给渲染器（与 GlassService.pushStandbyToGl 同构）。 */
    private void pushToGl() {
        StandbyView sv = mView;
        if (sv == null || mGl == null) return;
        long now = android.os.SystemClock.uptimeMillis();
        if (now - mLastPushMs < 16) return;   // ~60Hz
        mLastPushMs = now;
        synchronized (mPushLock) {
            try {
                if (!sv.renderToOffscreen()) return;
                mGl.setStandbyBitmaps(sv.offscreenL(), sv.offscreenR());
            } catch (Throwable t) {
                android.util.Log.w("StandbyPreview", "推 GL 失败: " + t);
            }
        }
    }

    /* ---------------- 假数据（DES-04 §4.2 O 样例 + §5 增补） ---------------- */

    private void feedFakeData() {
        mView.setClock(mFmt.format(new Date()), mDateFmt.format(new Date()));
        mView.setModeLabel("进 VR 桌面");
        mView.setStatusLine("眼镜已连接 · 手柄 85% · 标准模式", StandbyView.STATUS_STATE);
        String[] titles = {"流浪地球2.mp4", "沙丘2.mp4", "奥本海默.mkv", "封神第一部.mp4",
                "银河护卫队3.mp4", "碟中谍7.mp4", "芭比.mp4", "蜘蛛侠纵横宇宙.mp4"};
        long[] durs = {7301000L, 9662000L, 10805000L, 8884000L,
                9023000L, 9836000L, 4790000L, 8412000L};
        mView.setMediaList(titles, durs);
        mView.setHistory("/sdcard/Movies/流浪地球2.mp4", "流浪地球2.mp4",
                754000L, 7301000L);
        mView.setApps(
                new String[]{"华为视频", "浏览器", "设置", "相册", "音乐", "日历", "邮件", "计算器"},
                new String[]{"com.huawei.video", "com.android.browser",
                        "com.android.settings", "com.huawei.photos",
                        "com.android.music", "com.android.calendar",
                        "com.android.email", "com.android.calculator2"});
        mView.setBrightnessPct(mBriPct);
    }

    /* ---------------- 交互（与 GlassService.dispatchStandbyRegions 同表） ---------------- */

    @Override
    public boolean dispatchTouchEvent(MotionEvent e) {
        if (mView == null) return super.dispatchTouchEvent(e);
        int act = e.getActionMasked();
        if (act == MotionEvent.ACTION_DOWN || act == MotionEvent.ACTION_MOVE) {
            float[] ct = toContent(e.getX(), e.getY());
            if (ct != null) {
                mView.setPointer(ct[0], ct[1], true);
                if (act == MotionEvent.ACTION_DOWN) {
                    mView.setPtrPressed(true);
                    simulatePrimary(ct[0], ct[1]);
                }
                pushToGl();
            }
        } else if (act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_CANCEL) {
            mView.setPtrPressed(false);
            pushToGl();
        }
        return super.dispatchTouchEvent(e);
    }

    /**
     * 屏幕坐标 → 待机页内容坐标（1600² 逻辑系）。
     *
     * <p>★ 收敛后这条变换**不再含 ±90 旋转**：待机页位图存的是正向内容，
     * 面板补偿在 GL 侧做（本预览 mPanelRoll=false 故为 0）。所以这里只剩
     * "半屏归属 + 等比缩放 + 居中偏移"三件事。
     */
    private float[] toContent(float sx, float sy) {
        SurfaceView sv = mSv;
        if (sv == null) return null;
        int w = sv.getWidth(), h = sv.getHeight();
        if (w <= 0 || h <= 0) return null;
        boolean left = sx < w / 2f;
        float cx = left ? w / 4f : w * 3f / 4f;
        float cy = h / 2f;
        float sz = Math.min(w / 2f, h) * StandbyView.CONTENT_SCALE;
        float k = sz / (float) StandbyView.S;
        float dx = (sx - cx) / k;
        float dy = (sy - cy) / k;
        return new float[]{dx + StandbyView.S / 2f, dy + StandbyView.S / 2f};
    }

    private void simulatePrimary(float x, float y) {
        int r = mView.hit(x, y);
        if (r >= StandbyView.R_APP0 && r <= StandbyView.R_APP7) {
            mView.flashRegion(r);
            toast("命中:应用格「" + appName(r - StandbyView.R_APP0) + "」(线上=启动到手机)");
            return;
        }
        switch (r) {
            case StandbyView.R_TEST:
                mView.flashRegion(r);
                toast("命中:手柄格(线上=拉起手机端手柄页)");
                break;
            case StandbyView.R_MODE:
                mView.flashRegion(r);
                toast("命中:模式格(线上=toggleStandbyMode)");
                break;
            case StandbyView.R_OFF:
                mView.flashRegion(r);
                toast("命中:关闭画面格(线上=softCloseScreen)");
                break;
            case StandbyView.R_BRI:
                mView.toggleTray();
                toast("亮度托盘已切换");
                break;
            case StandbyView.R_BRI0:
            case StandbyView.R_BRI1:
            case StandbyView.R_BRI2:
            case StandbyView.R_BRI3:
                mView.flashRegion(r);
                mBriPct = new int[]{15, 40, 70, 100}[r - StandbyView.R_BRI0];
                mView.setBrightnessPct(mBriPct);
                toast("命中:亮度 " + mBriPct + "%");
                break;
            case StandbyView.R_HIST:
                mView.flashRegion(r);
                toast("命中:继续观看卡");
                break;
            case StandbyView.R_MED0:
            case StandbyView.R_MED1:
            case StandbyView.R_MED2:
            case StandbyView.R_MED3:
                mView.flashRegion(r);
                toast("命中:媒体卡 " + (r - StandbyView.R_MED0));
                break;
            case StandbyView.R_PGL:
                mView.pageStep(-1);
                break;
            case StandbyView.R_PGR:
                mView.pageStep(1);
                break;
            case StandbyView.R_MIRROR:
                mView.flashRegion(r);
                mView.setStatusLine("投屏请求已发:解锁手机点「开始投屏」",
                        StandbyView.STATUS_GUIDE);
                toast("命中:手机投眼镜");
                break;
            case StandbyView.R_APPS:
                mView.toggleAppOverlay();
                toast(mView.isAppOverlayOpen() ? "覆盖层已开(返回键关闭)" : "覆盖层已关");
                break;
            default:
                break;
        }
    }

    @Override
    public void onBackPressed() {
        if (mView != null && mView.dismissTop()) { pushToGl(); return; }
        super.onBackPressed();
    }

    private String appName(int cardIdx) {
        String[] names = {"华为视频", "浏览器", "设置", "相册", "音乐", "日历", "邮件", "计算器"};
        return cardIdx >= 0 && cardIdx < names.length ? names[cardIdx] : "?";
    }

    private void toast(String s) {
        if (s == null || s.length() == 0) return;
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    @Override
    protected void onDestroy() {
        mUi.removeCallbacks(mTick);
        if (mGaze != null) { mGaze.stop(); mGaze = null; }   // 传感器必须解注册，否则后台持续耗电
        stopGl();
        super.onDestroy();
    }
}
