package com.vrglass.glasstheater;

import android.app.Activity;
import android.app.Presentation;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Display;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.Toast;

import com.vrglass.glasstheater.desk.DeskMedia;
import com.vrglass.glasstheater.desk.DeskScene;
import com.vrglass.glasstheater.desk.DeskScene;

/**
 * 无眼镜桌面预览(自测 harness, 不在产品路径):
 * 手机屏 SurfaceView 直渲 3D 桌面(单眼平铺/双目 SBS-B 可切), 手机陀螺仪三模式可切(顶栏按钮循环),
 * 音量键/点屏=确认, 双指=回正, 滑动=翻页 —— docs/06 §6 验收项全部可在无眼镜下过。
 * 经 adb 5555: am start + screencap 即可视觉闭环。
 *
 * DEV-PREVIEW 三模式(PhoneGazeSource 本体零改动, 只是 Sink 回调的消费者分派):
 *   射线(现状)=qDelta→DeskScene.onHandlePose 仅指针, 场景固定;
 *   视角(新)  =qDelta 同喂 VrGlRenderer.setPose(眼镜 IMU 同一条位姿槽) → 场景随头动,
 *              射线=头向(光标居中), KNOB/DISTORT 等渲染侧能力同管线生效;
 *   关        =两槽都不喂(切入时回正一次), 静止场景。
 */
public class DeskPreviewActivity extends Activity {
    private static final String TAG = "DeskPreview";

    /* ---- DEV-PREVIEW: 陀螺仪三模式 ---- */
    private static final int GAZE_RAY = 0, GAZE_VIEW = 1, GAZE_OFF = 2;
    private static final String[] GAZE_NAMES = {"射线", "视角", "关"};
    private static final float[] IDENTITY_Q = {0, 0, 0, 1};   // 只读常量(消费方拷贝)
    private int mGazeMode = GAZE_RAY;
    private Button mGazeBtn;

    private VrGlRenderer mGl;
    private DeskScene mScene;
    private DeskMedia mMedia;
    private PhoneGazeSource mGaze;
    private SurfaceView mSv;
    private FrameLayout mRoot;
    /* true=单眼平铺(易读) false=双目SBS-B(眼镜同款);am start --es mono 0 → 双目 */
    private boolean mMono = true;
    private Button mDistBtn;
    private boolean mTapDown, mTapMoved;
    private float mTapX, mTapY;
    private final Handler mUi = new Handler(Looper.getMainLooper());

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        mMono = !"0".equals(getIntent().getStringExtra("mono"));   // --es mono 0 → 双目
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        mRoot = new FrameLayout(this);
        mSv = new SurfaceView(this);
        mRoot.addView(mSv, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        mSv.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override public void surfaceCreated(SurfaceHolder h) { }
            @Override public void surfaceChanged(SurfaceHolder h, int f, int w, int ht) {
                startGl(h.getSurface());
            }
            @Override public void surfaceDestroyed(SurfaceHolder h) { stopGl(); }
        });
        // 顶部半透明控制条
        FrameLayout bar = new FrameLayout(this);
        Button mono = new Button(this);
        mono.setText("单眼/双目");
        mono.setAlpha(0.55f);
        mono.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                mMono = !mMono;
                if (mGl != null) {
                    mGl.setSingleEye(mMono);
                    mGl.setStereoRender(!mMono);   // 与启动时同一条规则，切换必须同步
                    mGl.setSbs3d(false);
                }
                toast(mMono ? "预览: 单眼平铺" : "预览: 双目 SBS-B(横屏看)");
            }
        });
        bar.addView(mono, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.START));
        /* ★ 原厂畸变开关：开 = 走 Cv10Pipeline(实抓的 getUV + 多项式)，关 = 原始画面。
         * 与眼镜输出走同一段代码(VrGlRenderer.drawCv10Distort)，所以这里看到的就是镜内形态。 */
        Button dist = new Button(this);
        dist.setText("原厂畸变:关");
        dist.setAlpha(0.55f);
        dist.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                int on = VrGlRenderer.cv10Distort() == 0 ? 1 : 0;
                VrGlRenderer.setCv10Distort(on);
                ((Button) v).setText("原厂畸变:" + (on != 0 ? "开" : "关"));
                toast(on != 0 ? "畸变: 开 (Cv10Pipeline 实抓参数)" : "畸变: 关 (原始)");
            }
        });
        FrameLayout.LayoutParams dlp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.START);
        /* 挪到第二行，避免与中间"陀螺仪"按钮重叠 */
        dlp.topMargin = (int) (getResources().getDisplayMetrics().density * 48);
        mDistBtn = dist;
        dist.setText("原厂畸变:" + (VrGlRenderer.cv10Distort() != 0 ? "开" : "关"));
        bar.addView(dist, dlp);
        // DEV-PREVIEW: 陀螺仪模式循环(射线→视角→关)
        mGazeBtn = new Button(this);
        mGazeBtn.setText("陀螺仪:射线");
        mGazeBtn.setAlpha(0.55f);
        mGazeBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { cycleGazeMode(); }
        });
        bar.addView(mGazeBtn, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER_HORIZONTAL));
        Button exit = new Button(this);
        exit.setText("退出");
        exit.setAlpha(0.55f);
        exit.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { finish(); }
        });
        bar.addView(exit, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.END));
        mRoot.addView(bar, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT));
        setContentView(mRoot);
        immersive();

        // 手机陀螺仪射线 + 视频墙媒体源
        mMedia = new DeskMedia(this, new DeskMedia.Host() {
            @Override public void onVideoSize(int w, int h) {
                if (mGl != null) mGl.setVideoSize(w, h);
            }
            @Override public void onLibrary(String[] titles, long[] durMs,
                    int resumeIdx, long resumeMs) {
                if (mScene != null) mScene.setLibrary(titles, durMs, resumeIdx, resumeMs);
            }
        });
        mGaze = new PhoneGazeSource();
        mGaze.start(this, new PhoneGazeSource.Sink() {
            @Override public void onGaze(float[] qDelta, float yawDeg, float pitchDeg) {
                if (mScene == null) return;
                if (mGazeMode == GAZE_OFF) return;   // 全关: 两槽都不喂, 场景静止
                mScene.onHandlePose(qDelta);         // 射线(现状); 视角模式下=头向射线(光标居中)
                if (mGazeMode == GAZE_VIEW && mGl != null) {
                    // DEV-PREVIEW 核心接线: qDelta → 位姿槽, 与眼镜 IMU(ImuReader→setPose)同一入口,
                    // 渲染侧 snapshotView/snapshotQ/mScene.setHeadPose 全链复用, 渲染器零改动。
                    mGl.setPose(qDelta[0], qDelta[1], qDelta[2], qDelta[3]);
                }
            }
        });
    }

    private void immersive() {
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
    }

    private void startGl(Surface s) {
        stopGl();
        mGl = new VrGlRenderer();
        mGl.start(s, new VrGlRenderer.Host() {
            @Override public void onInputSurface(Surface in) {
                if (mMedia != null) mMedia.attach(in);
            }
        });
        mGl.setMode(2);            // SBS-B 同眼镜
        mGl.set3dof(true);
        /* ★ 2026-10-18 修：以前从未调 setSbs3d()，mSbs3d 恒为 false，
         *   双目模式下两只眼都按"整幅"取景 → 看起来只有一张画面、没有立体。
         *
         *   注意区分两个概念（这也是之前踩坑的地方）：
         *     setSbs3d        = "素材本身是左右半幅"（视频源语义），会让人误以为要减半
         *     setStereoRender = "要渲两只眼"（立体渲染语义）
         *   3D 桌面的素材不是 SBS，所以双目只开 setStereoRender，不能开 setSbs3d
         *   —— 否则巨幕按半宽取景，画面会被压成窄条。 */
        mGl.setStereoRender(!mMono);
        mGl.setSbs3d(false);
        /* ★ 手机预览没有眼镜那块物理面板，不能做 ±90 面板补偿。
         *   真实眼镜（GlassPresentation 路径）保持默认 true。 */
        mGl.setPanelRoll(false);
        /* ★ 2026-10-18：畸变开时每眼是**正方形**眼缓冲，FOV 必须是原厂那个
         *   47.5°（projM[0]==projM[5]==2.272673 反解），宽高一起算。
         *   以前这里写死 95° 是为了"在长条预览视口里看全"，但正方视口下
         *   95° 会把场景放得过大、巨幕撑满上下 —— 就是预览里"画面过大/偏扁"的来源。
         *   非畸变路径仍按原逻辑用 95°。 */
        mGl.setFovY(95f);          // 非畸变默认
        mGl.setDistFovY(47.5f);    // 畸变（正方眼缓冲）专用
        // P3 迭代四: K2 WALL_Z 预览佐证——renderer mDist/mScreenDeg 是构造期快照,
        // 按世界尺寸不变语义(DeskScene.wallScreenDeg)下发, 与巨幕路径同源
        mGl.setScreenParams(com.vrglass.glasstheater.VrGlRenderer.wallZ(),
                com.vrglass.glasstheater.desk.DeskScene.wallScreenDeg(
                        com.vrglass.glasstheater.VrGlRenderer.wallZ()));
        mScene = new DeskScene(this, mHost);
        mScene.setBatteryHud("预览 📱 " + phoneBattery() + "% · " + GAZE_NAMES[mGazeMode]);
        loadApps();
        mGl.setScene(mScene);
        // DEV-DESK3D: 预算自测钩子(渲染器帧计数只读快照, 15s 一条进 logcat;仅预览 harness)。
        // 只报总帧数与 >11ms 慢帧数——原先的「渲染段/swap 段拆分」是 KNOB 调参期的东西，已删。
        mUi.postDelayed(new Runnable() { @Override public void run() {
            if (mGl == null) return;
            long total = VrGlRenderer.statFrames(), slow = VrGlRenderer.statSlowFrames();
            android.util.Log.i(TAG, "DEV-DESK3D 畸变=" + (VrGlRenderer.cv10Distort() != 0 ? "开" : "关")
                    + " 帧=总" + total + " 慢" + slow
                    + "(" + (total > 0 ? (slow * 100 / total) : 0) + "%)");
            mUi.postDelayed(this, 15000);
        }}, 15000);
        if (mGaze != null && mGazeMode != GAZE_OFF) mGaze.recenter();   // 重建 GL 后从恒等起(确定性)
        toast("预览: 顶栏「陀螺仪」按钮切 射线/视角/关, 点屏/音量键=确认, 双指=回正");
    }

    /* ---- DEV-PREVIEW: 陀螺仪三模式切换(顶栏按钮循环) ---- */
    private void cycleGazeMode() {
        mGazeMode = (mGazeMode + 1) % 3;
        applyGazeMode();
    }

    /** 模式落地: 按钮/状态行(HUD)提示 + 基准回正(任一切换都回恒等防残留头角度; 射线/视角再重记参考) */
    private void applyGazeMode() {
        if (mGazeBtn != null) mGazeBtn.setText("陀螺仪:" + GAZE_NAMES[mGazeMode]);
        if (mScene != null) {
            mScene.setBatteryHud("预览 📱 " + phoneBattery() + "% · " + GAZE_NAMES[mGazeMode]);
        }
        if (mGl != null) mGl.setPose(0, 0, 0, 1);                  // 视点回恒等(射线模式=现状: 场景固定中性)
        if (mScene != null) mScene.onHandlePose(IDENTITY_Q);       // 射线回正
        if (mGaze != null && mGazeMode != GAZE_OFF) mGaze.recenter();   // 重记参考: 下一帧 qDelta 从恒等渐入, 无跳变
        toast(mGazeMode == GAZE_RAY ? "预览: 陀螺仪=射线(指针, 场景固定)"
                : mGazeMode == GAZE_VIEW ? "预览: 陀螺仪=视角(转头看场景, 位姿走眼镜同管线)"
                : "预览: 陀螺仪=关(静止场景)");
    }

    private String phoneBattery() {
        try {
            android.os.BatteryManager bm = (android.os.BatteryManager)
                    getSystemService(BATTERY_SERVICE);
            int v = bm.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY);
            return v > 0 ? v + "%" : "--";
        } catch (Throwable t) { return "--"; }
    }

    private void stopGl() {
        if (mGl != null) {
            mGl.stop();
            mGl = null;
        }
        if (mScene != null) {
            try { mScene.releaseGl(); } catch (Throwable ignored) { }
            mScene = null;
        }
    }

    /* ---- DeskScene.Host:预览版(巨幕提示;其余全真) ---- */
    private final DeskScene.Host mHost = new DeskScene.Host() {
        @Override public void onLaunchTheater() {
            toast("预览模式: 「巨幕」需眼镜上屏, 真实桌面内有效");
        }
        @Override public void onPlayMedia(int libIndex) {
            String p = mMedia != null ? mMedia.pathAt(libIndex) : null;
            if (p != null && mMedia != null) mMedia.playPath(p);
        }
        @Override public void onWallTap() {   // DES-06 N1 §5-1: 海报墙点击=播当前片(预览同链路)
            // P3 迭代五: 媒体库空不再静默
            if (mMedia == null || !mMedia.hasMedia()) {
                DeskScene.toast(DeskPreviewActivity.this, "海报墙: 媒体库为空-先在手机端添加媒体");
            } else {
                mMedia.playCurrent();
            }
        }
        @Override public void onWallSwipe(int dir) {   // N1 §5-2: 轻扫切海报
            if (mMedia != null) mMedia.stepPoster(dir);
        }
        @Override public void onPointerSrcCycle() {
            DeskScene.toast(DeskPreviewActivity.this,
                    "控制源: 预览射线恒用手机陀螺仪(设置迁移手机 App, DES-08)");
            if (mScene != null) mScene.invalidateSettings();
        }
        @Override public void onPhoneRecenter() {
            if (mGaze != null) mGaze.recenter();
        }
        @Override public void onLaunchApp(String pkg) {
            try {
                android.content.Intent i = getPackageManager()
                        .getLaunchIntentForPackage(pkg);
                if (i != null) {
                    i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(i);
                }
            } catch (Throwable t) { toast("启动失败 " + pkg); }
        }
    };

    /* ---- 应用清单(C8/VER-02: 与 GlassService.loadAppsInto 共用 LauncherApps.load) ---- */
    private void loadApps() {
        try {
            String[][] np = LauncherApps.load(this);
            mScene.setApps(np[0], np[1], LauncherApps.vdUsable(this, np[1]));   // DES-06 N3
        } catch (Throwable t) {
            android.util.Log.w(TAG, "应用扫描失败 " + t);
        }
    }

    /* ---- 输入:音量键/点屏=确认, 双指=回正(与产品语义一致) ---- */

    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        if (mScene != null && e.getAction() == KeyEvent.ACTION_DOWN
                && (e.getKeyCode() == KeyEvent.KEYCODE_VOLUME_DOWN
                || e.getKeyCode() == KeyEvent.KEYCODE_VOLUME_UP)) {
            mScene.onButton(0, true);
            mScene.onButton(0, false);
            return true;
        }
        if (e.getKeyCode() == KeyEvent.KEYCODE_BACK && e.getAction() == KeyEvent.ACTION_DOWN) {
            finish();
            return true;
        }
        return super.dispatchKeyEvent(e);
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent e) {
        if (e.getPointerCount() >= 2
                && e.getActionMasked() == MotionEvent.ACTION_POINTER_DOWN) {
            if (mGaze != null) mGaze.recenter();
            toast("手机源: 已回正记参考");
            return true;
        }
        // 点屏(无明显移动的快速抬起) = 确认
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                mTapDown = true;
                mTapMoved = false;
                mTapX = e.getX();
                mTapY = e.getY();
                break;
            case MotionEvent.ACTION_MOVE:
                if (Math.abs(e.getX() - mTapX) + Math.abs(e.getY() - mTapY) > 40) {
                    mTapMoved = true;
                }
                break;
            case MotionEvent.ACTION_UP:
                if (mTapDown && !mTapMoved && mScene != null
                        && mTapY > 140f * getResources().getDisplayMetrics().density) {
                    mScene.onButton(0, true);
                    mScene.onButton(0, false);
                }
                mTapDown = false;
                break;
        }
        return super.dispatchTouchEvent(e);
    }

    private void toast(String s) {
        try { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); } catch (Throwable ignored) { }
    }

    @Override
    protected void onDestroy() {
        if (mGaze != null) { mGaze.stop(); mGaze = null; }
        if (mMedia != null) { mMedia.release(); mMedia = null; }
        stopGl();
        super.onDestroy();
    }
}
