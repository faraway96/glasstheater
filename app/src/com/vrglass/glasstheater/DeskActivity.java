package com.vrglass.glasstheater;

import android.app.Activity;
import android.content.Intent;
import android.hardware.display.DisplayManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Display;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.TextView;
import android.widget.Toast;

/**
 * 横屏巨幕桌面(V2.5):眼镜当"无线横屏显示器"。
 * VirtualDisplay(1280x720,与 GL 输入面 1:1)→ 既有 SBS 渲染管道 → 双目巨幕。
 * VD 生命周期 = 静态存活(不随页面退出释放);owner 自举 Activity 上屏验证渲染;
 * 手机屏 = 触摸板,手势经 su input -d 转发。
 */
public class DeskActivity extends Activity {
    private static final int DESK_W = 1280, DESK_H = 720, DESK_DPI = 240;
    private static final String TAG = "Desk";

    /** VD 跨页面存活:static 持有 */
    private static android.hardware.display.VirtualDisplay sDesk;
    private static int sDeskId = -1;
    private static boolean sShellDesk;
    /** 手动换档:0=全量(受信) 1=PUBLIC+TOUCH 2=PRESENTATION 私有屏 */
    private static int sVariant = 1;
    private static final String[] VARIANT_NAMES =
            {"全量(受信)", "PUBLIC+TOUCH", "PRESENTATION 私有屏"};

    private TextView mInfo;
    private View mTrackpad;
    private GlassPresentation mPres;
    private DisplayManager mDm;
    private int mGlassDisplayId = -1;
    private boolean mWaitingSurface;

    private int mDownX, mDownY, mLastX, mLastY;
    private long mDownT;
    private boolean mMoved;

    private final Handler mUi = new Handler(Looper.getMainLooper());

    /* ---- V3: 手柄指针(3DoF 指向虚拟屏 + 触摸板确认) ---- */
    private static final float PTR_PER_DEG = 18f;   // 每°像素(±35.5°→全宽/±20°→全高)
    private boolean mPtrOn;
    private float mPtrX, mPtrY;                     // 指针位置(桌面 1280x720 坐标)
    private long mLastPtrMs;
    private PointerPres mPtrPres;

    /** 透明覆盖层:画在虚拟屏上的指针(不动 GL 渲染路径) */
    private class PointerPres extends android.app.Presentation {
        final TextView mDot;
        PointerPres(Display d) {
            super(DeskActivity.this, d);
            android.widget.FrameLayout root = new android.widget.FrameLayout(getContext());
            mDot = new TextView(getContext());
            mDot.setText("🎯");
            mDot.setTextSize(28f);
            root.addView(mDot, new android.widget.FrameLayout.LayoutParams(
                    android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
                    android.widget.FrameLayout.LayoutParams.WRAP_CONTENT));
            setContentView(root);
            Window w = getWindow();
            w.setLayout(WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT);
            w.setBackgroundDrawable(
                    new android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT));
            w.setFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                            | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                            | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE);
        }
        void move(float x, float y) {
            mDot.setX(x - 20f);
            mDot.setY(y - 20f);
        }
    }

    private static float clampf(float v, float lo, float hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    /** 手柄回调(VrController 保证主线程):姿态→桌面坐标,触摸板=确认,返回=关指针 */
    private final VrController.Listener mPtrListener = new VrController.Listener() {
        @Override public void onButton(int bit, boolean down) {
            if (!down || !mPtrOn) return;
            if (bit == 0 && sDeskId > 0) {          // 触摸板按下=确认
                shellExecQuiet("input -d " + sDeskId + " tap "
                        + (int) mPtrX + " " + (int) mPtrY);
            } else if (bit == 5) {                  // 返回=关指针
                togglePointer();
            }
        }
        @Override public void onPose(float[] q) {
            float x = q[0], y = q[1], z = q[2], w = q[3];
            // 前向向量(与 AttitudeSolver.getEulerDeg 同约定)→ yaw/pitch
            float fwx = -2f * (x * z + w * y);
            float fwy = -2f * (y * z - w * x);
            float fwz = -(1f - 2f * (x * x + y * y));
            float yawDeg = (float) Math.toDegrees(Math.atan2(fwx, -fwz));
            float pitchDeg = (float) Math.toDegrees(Math.asin(
                    Math.max(-1f, Math.min(1f, fwy))));
            mPtrX = clampf(DESK_W / 2f + yawDeg * PTR_PER_DEG, 0, DESK_W - 1);
            mPtrY = clampf(DESK_H / 2f - pitchDeg * PTR_PER_DEG, 0, DESK_H - 1);
            long now = android.os.SystemClock.uptimeMillis();
            if (now - mLastPtrMs < 16) return;      // ~60Hz 节流
            mLastPtrMs = now;
            if (mPtrPres != null) mPtrPres.move(mPtrX, mPtrY);
        }
        @Override public void onTouch(int x, int y, boolean contact) { }   // 桌面指针暂用 3DoF 指向
        @Override public void onState(String s) {
            say("🕹 指针 | " + s);
            maybeShowPointer();     // 手柄真正连上后才挂指针层
        }
    };

    /** 指针层挂载门槛:指针模式开 + 桌面存在 + 手柄已连接 + 尚未挂载 */
    private void maybeShowPointer() {
        if (!mPtrOn || mPtrPres != null || sDeskId < 0) return;
        if (!VrController.isConnected()) return;
        if (sShellDesk) return;     // 受信屏不能挂窗口(理论上不会走到)
        showPointerPres();
    }

    private void togglePointer() {
        if (sDeskId < 0) { say("🕹 手柄指针:先创建虚拟屏"); return; }
        mPtrOn = !mPtrOn;
        ((Button) findViewById(R.id.btn_ptr)).setText(mPtrOn ? "🕹 指针:开" : "🕹 手柄指针(3DoF 指向+触摸板确认)");
        if (mPtrOn) {
            VrController.start(this, mPtrListener);
            if (sShellDesk) {
                // 受信屏(shell uid 建)不允许本 App 加窗口(实测 InvalidDisplayException)
                // → 迁移为应用自建屏(PUBLIC+TOUCH,自举组合已验证),再挂指针层
                Surface s = mPres != null ? mPres.glInputSurface() : null;
                if (s == null) {
                    say("🕹 眼镜未接管,无法迁移,指针未开");
                    mPtrOn = false;
                    VrController.stop();
                    ((Button) findViewById(R.id.btn_ptr)).setText("🕹 手柄指针(3DoF 指向+触摸板确认)");
                    return;
                }
                say("🕹 受信屏不支持指针层,迁移为应用屏…");
                releaseDeskQuiet();
                sVariant = 1;               // 跳过受信档,直接应用屏档
                createDesk(s);
                mUi.postDelayed(new Runnable() { @Override public void run() {
                    maybeShowPointer();     // 连接门槛在 maybeShowPointer 内
                }}, 1800);
            } else {
                maybeShowPointer();         // 已连接则立即挂;未连则等 onState 再挂
            }
        } else {
            hidePointerPres();
            VrController.stop();
            say("🕹 手柄指针已关");
        }
    }

    private void showPointerPres() {
        hidePointerPres();
        Display d = mDm.getDisplay(sDeskId);
        if (d == null) { say("🕹 虚拟屏 " + sDeskId + " 不可见"); return; }
        mPtrPres = new PointerPres(d);
        try {
            mPtrPres.show();
            Log.i(TAG, "PointerPres shown on display " + sDeskId);
        } catch (Exception e) {
            say("🕹 指针层启动失败: " + e);
            Log.w(TAG, "PointerPres show fail", e);
            mPtrPres = null;
        }
    }

    private void hidePointerPres() {
        if (mPtrPres != null) {
            try { mPtrPres.dismiss(); } catch (Exception ignored) { }
            mPtrPres = null;
        }
    }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(R.layout.activity_desk);
        mDm = (DisplayManager) getSystemService(DISPLAY_SERVICE);
        mDm.registerDisplayListener(mDispListener, null);
        mInfo = (TextView) findViewById(R.id.info);
        mTrackpad = findViewById(R.id.trackpad);
        mTrackpad.setOnTouchListener(new View.OnTouchListener() {
            @Override public boolean onTouch(View v, MotionEvent e) { return trackpad(e); }
        });

        ((Button) findViewById(R.id.btn_start)).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { startDesk(); }
        });
        ((Button) findViewById(R.id.btn_selfboot)).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { selfboot(); }
        });
        ((Button) findViewById(R.id.btn_ptr)).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { togglePointer(); }
        });
        ((Button) findViewById(R.id.btn_browser)).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (sDeskId < 0) { say("先创建虚拟屏"); return; }
                launchOnDesk(new Intent(Intent.ACTION_VIEW,
                        android.net.Uri.parse("https://www.bilibili.com"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), "浏览器");
            }
        });
        findViewById(R.id.btn_scrcpy).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { testScrcpy(); }
        });
        findViewById(R.id.btn_close).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                releaseDesk("手动关闭");
                say("桌面已关闭");
            }
        });
        mUi.post(new Runnable() { @Override public void run() { updateStatus(); } });
    }

    private String statusText() {
        return (((sDesk != null || sShellDesk) && sDeskId > 0)
                ? "✅ 虚拟屏 id=" + sDeskId + "(" + VARIANT_NAMES[sVariant] + ")"
                : "虚拟屏未创建")
                + (mPres != null ? " | 眼镜屏[" + mGlassDisplayId + "]已接管" : " | 眼镜未接管");
    }

    private void updateStatus() { say(statusText()); }

    @Override
    protected void onResume() {
        if ((sDesk != null || sShellDesk) && sDeskId > 0 && mDm.getDisplay(sDeskId) == null) {
            sShellDesk = false;
            releaseDeskQuiet(); sVariant = 1;
            Log.w(TAG, "VD 已随 framework 重启失效,静态已重置");
        }
        super.onResume();
        if (mPres == null && findGlassDisplay() != null) attachPresentation();
        mUi.post(new Runnable() { @Override public void run() { updateStatus(); } });
    }

    /** 页面退出不释放 VD(静态存活);真正销毁(任务移除)才收 */
    @Override
    protected void onDestroy() {
        hidePointerPres();
        if (mPtrOn) { mPtrOn = false; VrController.stop(); }
        if (isFinishing()) releaseDesk("页面销毁");
        if (mPres != null) { try { mPres.dismiss(); } catch (Exception ignored) { } mPres = null; }
        super.onDestroy();
    }

    private void say(String s) {
        mInfo.setText(s);
        Log.i(TAG, s);
    }

    private Display findGlassDisplay() {
        for (Display d : mDm.getDisplays()) {
            String n = d.getName() == null ? "" : d.getName();
            if (n.contains("HUAWEI") || n.contains("AV03") || n.contains("CV10")) return d;
        }
        return null;
    }

    private final DisplayManager.DisplayListener mDispListener =
            new DisplayManager.DisplayListener() {
        @Override public void onDisplayAdded(int id) {
            if (sDesk != null && mGlassDisplayId < 0 && !isFinishing()
                    && findGlassDisplay() != null) {
                // 仅桌面模式激活时才自动重挂;延迟 2s 避开系统热插拔风暴
                mUi.postDelayed(new Runnable() { @Override public void run() {
                    if (sDesk != null && mGlassDisplayId < 0 && !isFinishing()
                            && findGlassDisplay() != null) {
                        attachPresentation(); say("眼镜已接入,重挂完成");
                    }
                }}, 2000);
            }
        }
        @Override public void onDisplayRemoved(int id) {
            if (id == mGlassDisplayId) {
                mUi.post(new Runnable() { @Override public void run() {
                    hidePointerPres();
                    releaseDesk("眼镜移除");
                    if (mPres != null) { try { mPres.dismiss(); } catch (Exception ignored) { } }
                    mPres = null; mGlassDisplayId = -1;
                    say("眼镜已移除,虚拟屏已清理(防系统崩溃)");
                }});
            }
        }
        @Override public void onDisplayChanged(int id) { }
    };

    private void attachPresentation() {
        Display glass = findGlassDisplay();
        if (glass == null) { say("未找到眼镜屏"); return; }
        mGlassDisplayId = glass.getDisplayId();
        if (mPres != null) { try { mPres.dismiss(); } catch (Exception ignored) { } }
        mPres = new GlassPresentation(this, glass, new GlassPresentation.SurfaceCb() {
            @Override public void onGlassSurface(Surface s) {
                Log.i(TAG, "onGlassSurface " + s);
                if (s != null && mWaitingSurface) { mWaitingSurface = false; createDesk(s); }
            }
        });
        try {
            mPres.show();
        } catch (Exception e) {
            say("Presentation 启动失败: " + e);
        }
    }

    private static android.media.ImageReader sHeadlessReader;

    private void createDeskViaShell(final Surface s) {
        // 受信屏优先(UserService,官方示例模式);失败回退应用内普通屏
        boolean ok = PermShellHolder.bindUserService(this, new Runnable() {
            @Override public void run() {
                mUi.post(new Runnable() { @Override public void run() {
                    IShellService u = PermShellHolder.user();
                    if (u == null) {
                        say("❌ 用户服务未连接,已停止。请重试");
                        return;
                    }
                    try {
                        int id = u.createTrustedDisplay(s, DESK_W, DESK_H, DESK_DPI);
                        if (id > 0) {
                            sShellDesk = true; sDeskId = id; sVariant = 1;
                            Log.i(TAG, "trusted VD id=" + id + " (shell)");
                            say("✅ " + statusText() + " [受信屏]");
                            mUi.postDelayed(new Runnable() { @Override public void run() {
                                selfboot();
                            }}, 900);
                            return;
                        }
                        say("❌ 受信屏创建失败(返回 id=" + id + "),已停止。请重试");
                    } catch (Throwable t) {
                        Log.w(TAG, "trusted create: " + t);
                        say("❌ 受信屏异常: " + t.getMessage() + ",已停止。请重试");
                    }
                }});
            }
        });
        if (!ok) {
            say("❌ Shizuku 通道未就绪,已停止。请确认 Shizuku 运行中后重试");
        }
    }

    private void startDesk() {
        if ((sDesk != null || sShellDesk) && sDeskId > 0) {
            say(statusText() + " | 已存在,可直接自举"); return; }
        if (sDesk != null || sShellDesk) {
            Log.w(TAG, "状态错乱(无 id),强制重置");
            sDesk = null; sShellDesk = false; sDeskId = -1;
        }
        if (findGlassDisplay() == null) {
            // 无眼镜自检:ImageReader 当 VD 输出面,单独验证"App 窗口→VD 内容"链
            try {
                sHeadlessReader = android.media.ImageReader.newInstance(
                        DESK_W, DESK_H, android.graphics.PixelFormat.RGBA_8888, 3);
                final android.os.HandlerThread ht = new android.os.HandlerThread("desktest");
                ht.start();
                sHeadlessReader.setOnImageAvailableListener(
                        new android.media.ImageReader.OnImageAvailableListener() {
                    @Override public void onImageAvailable(android.media.ImageReader r) {
                        try {
                            android.media.Image im = r.acquireLatestImage();
                            if (im != null) {
                                Log.i(TAG, "自检帧 ts=" + im.getTimestamp() / 1000000 + "ms");
                                im.close();
                            }
                        } catch (Exception ignored) { }
                    }
                }, new android.os.Handler(ht.getLooper()));
                say("无眼镜自检:创建受信 VD(ImageReader 面)…");
                createDeskViaShell(sHeadlessReader.getSurface());
            } catch (Exception e) {
                say("自检失败: " + e);
            }
            return;
        }
        if (mPres == null) attachPresentation();
        if (mPres == null) return;
        Surface s = mPres.glInputSurface();
        if (s == null) { mWaitingSurface = true; say("等 GL 输入面…(再点一次)"); return; }
        createDeskViaShell(s);
    }

    private void createDesk(Surface glSurface) {
        releaseDeskQuiet();
        /* 标志阶梯(从 sVariant 档开始向下):OWN_FOCUS/DECOR 是"受信屏"标志 → 需要
         * ADD_TRUSTED_DISPLAY(系统权限)。TRUSTED 不可得时,owner 自举 Activity 走
         * PRESENTATION 私有屏路线。 */
        int pub = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC
                | DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
                | hiddenFlag("VIRTUAL_DISPLAY_FLAG_SUPPORTS_TOUCH", 1 << 6);
        int[][] ladders = {
                {pub | hiddenFlag("VIRTUAL_DISPLAY_FLAG_OWN_FOCUS", 1 << 12)
                        | hiddenFlag("VIRTUAL_DISPLAY_FLAG_SHOULD_SHOW_SYSTEM_DECORATIONS", 1 << 10), 0},
                {pub, 1},
                {DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION
                        | DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY, 2}};
        Exception last = null;
        for (int[] step : ladders) {
            if (step[1] < sVariant) continue;      // 手动换档:从指定档开始
            try {
                sDesk = mDm.createVirtualDisplay("GlassDesk", DESK_W, DESK_H, DESK_DPI,
                        glSurface, step[0]);
                if (sDesk != null) {
                    startService(new Intent(this, DeskKeepService.class));
                    sDeskId = sDesk.getDisplay().getDisplayId();
                    sVariant = step[1];
                    Log.i(TAG, "VD created id=" + sDeskId + " variant=" + VARIANT_NAMES[sVariant]);
                    say("✅ " + statusText());
                    mUi.postDelayed(new Runnable() { @Override public void run() { selfboot(); } }, 900);
                    return;
                }
            } catch (Exception e) {
                last = e;
                Log.w(TAG, "variant " + VARIANT_NAMES[step[1]] + " 失败: " + e);
            }
        }
        say("createVirtualDisplay 失败(" + VARIANT_NAMES[sVariant] + "起): " + last);
    }

    private void selfboot() {
        if (sDeskId < 0) { say("虚拟屏不存在,先创建"); return; }
        launchOnDesk(new Intent(this, DeskHomeActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), "自举");
    }

    private void releaseDesk(String why) {
        hidePointerPres();
        if (mPtrOn) { mPtrOn = false; VrController.stop(); }
        ((Button) findViewById(R.id.btn_ptr)).setText("🕹 手柄指针(3DoF 指向+触摸板确认)");
        releaseDeskQuiet();
        stopService(new Intent(this, DeskKeepService.class));
        Log.i(TAG, "VD released: " + why);
    }

    private static void releaseDeskQuiet() {
        if (sDesk != null) {
            try { sDesk.release(); } catch (Exception ignored) { }
            sDesk = null;
        }
        if (sShellDesk) {
            IShellService sh = PermShellHolder.user();
            if (sh != null) { try { sh.destroyDisplay(); } catch (Exception ignored) { } }
            sShellDesk = false;
        }
        sDeskId = -1;
    }

    /** 启动 App 到虚拟屏:自家 Activity 走 setLaunchDisplayId,其余走 Shizuku shell */
    private void launchOnDesk(Intent i, String what) {
        String act = i.getComponent() != null ? i.getComponent().flattenToString() : "";
        if (i.getComponent() != null
                && getPackageName().equals(i.getComponent().getPackageName())
                && sDeskId > 0) {
            // 已验证可行组合:应用自建 VD + 自家 Activity setLaunchDisplayId
            // + 先清旧任务(DeskHome 落点不对会自杀,给重试腾位)
            final Intent fi = i;
            final int target = sDeskId;
            new Thread(new Runnable() { @Override public void run() {
                for (int attempt = 1; attempt <= 3; attempt++) {
                    DeskHomeActivity.sOnTarget = false;
                    try {
                        Intent j = new Intent(fi);
                        j.putExtra("ed", target);
                        j.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK
                                | android.content.Intent.FLAG_ACTIVITY_MULTIPLE_TASK);
                        android.app.ActivityOptions o = android.app.ActivityOptions.makeBasic();
                        o.setLaunchDisplayId(target);
                        startActivity(j, o.toBundle());
                        Log.i(TAG, "launch(own/displayId=" + target + ") attempt=" + attempt);
                    } catch (Throwable t) {
                        Log.w(TAG, "own display launch fail: " + t);
                        return;
                    }
                    try { Thread.sleep(2000); } catch (InterruptedException ignored) { }
                    if (DeskHomeActivity.sOnTarget) {
                        Log.i(TAG, "DeskHome 已落目标屏 ✓");
                        return;
                    }
                }
                Log.w(TAG, "3 次重试仍未能落目标屏");
            }}, "desk-launch").start();
            return;
        }
        final String cmd;
        if (!act.isEmpty()) cmd = "am start --display " + sDeskId + " -n " + act;
        else if (i.getData() != null)
            cmd = "am start --display " + sDeskId + " -a android.intent.action.VIEW -d "
                    + i.getData().toString();
        else cmd = "am start --display " + sDeskId + " -p "
                + (i.getPackage() != null ? i.getPackage() : "android");
        new Thread(new Runnable() { @Override public void run() {
            String out = PermShellHolder.exec(DeskActivity.this, cmd);
            Log.i(TAG, "launch: " + out);
            mUi.post(new Runnable() { @Override public void run() {
                say("am: " + (out == null ? "(无输出)" : out.trim()));
            }});
        }}, "desk-am").start();
    }

    /* ---- Shizuku shell(优先)/ su(兜底) ---- */

    private static boolean sShellBinding;

    private static boolean shizukuGranted() {
        try {
            return rikka.shizuku.Shizuku.pingBinder()
                    && rikka.shizuku.Shizuku.checkSelfPermission()
                            == android.content.pm.PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 确保 Shizuku 用户服务可用,然后跑 whenReady(失败给出状态行提示) */
    private void ensureShell(final Runnable whenReady) {
        // newProcess 直连后无需预连接,直接执行
        whenReady.run();
    }

    private void shellFallback(Runnable whenReady) {
        suOut("true");   // 试探 su 是否可用
        whenReady.run();
    }

    /** shell 命令:Shizuku 用户服务优先,su 兜底 */
    private String shellExec(String cmd) {
        return PermShellHolder.exec(this, cmd);
    }

    private void shellExecQuiet(String cmd) {
        PermShellHolder.exec(this, cmd);
    }

    private String suOut(String cmd) {
        try {
            Process p = Runtime.getRuntime().exec(new String[]{"su", "-c", cmd});
            byte[] out = readAll(p.getInputStream());
            readAll(p.getErrorStream());
            p.waitFor();
            return out.length == 0 ? null : new String(out, "UTF-8");
        } catch (Exception e) {
            return null;
        }
    }

    private static byte[] readAll(java.io.InputStream in) throws Exception {
        java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
        in.close();
        return bo.toByteArray();
    }

    /* ---- 手机屏 = 虚拟屏触摸板 ---- */

    private boolean trackpad(MotionEvent e) {
        if (sDeskId < 0) return true;
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                mDownX = mLastX = (int) e.getX();
                mDownY = mLastY = (int) e.getY();
                mDownT = android.os.SystemClock.uptimeMillis();
                mMoved = false;
                break;
            case MotionEvent.ACTION_MOVE: {
                int x = (int) e.getX(), y = (int) e.getY();
                if (Math.abs(x - mDownX) + Math.abs(y - mDownY) > 18) mMoved = true;
                mLastX = x; mLastY = y;
                break;
            }
            case MotionEvent.ACTION_UP: {
                int x = (int) e.getX(), y = (int) e.getY();
                int dw = mTrackpad.getWidth() == 0 ? 1 : mTrackpad.getWidth();
                int dh = mTrackpad.getHeight() == 0 ? 1 : mTrackpad.getHeight();
                int dx1 = mDownX * DESK_W / dw, dy1 = mDownY * DESK_H / dh;
                if (!mMoved && android.os.SystemClock.uptimeMillis() - mDownT < 250) {
                    shellExecQuiet("input -d " + sDeskId + " tap " + dx1 + " " + dy1);
                } else {
                    int dx2 = x * DESK_W / dw, dy2 = y * DESK_H / dh;
                    long dur = Math.max(120, Math.min(
                            android.os.SystemClock.uptimeMillis() - mDownT, 800));
                    shellExecQuiet("input -d " + sDeskId + " swipe " + dx1 + " " + dy1 + " "
                            + dx2 + " " + dy2 + " " + dur);
                }
                break;
            }
        }
        return true;
    }

    private static void suQuiet(String cmd) {
        try {
            Process p = Runtime.getRuntime().exec(new String[]{"su", "-c", cmd});
            p.waitFor();
        } catch (Exception ignored) { }
    }

    private static int hiddenFlag(String name, int def) {
        try {
            return DisplayManager.class.getDeclaredField(name).getInt(null);
        } catch (Throwable t) {
            return def;
        }
    }

    private void enableTrackpad(boolean on) {
        mTrackpad.setVisibility(on ? View.VISIBLE : View.GONE);
        if (on) Toast.makeText(this, "触控板开启(绿色层=触摸区)", Toast.LENGTH_SHORT).show();
    }

    /** SCRCPY 对齐测试:shell uid 建受信屏 + shell uid 启动 Settings 到该屏 */
    private void testScrcpy() {
        say("SCRCPY测试:建屏中…");
        new Thread(new Runnable() { @Override public void run() {
            PermShellHolder.exec(DeskActivity.this,
                    "CLASSPATH=/data/local/tmp/vdtool.jar app_process /system/bin "
                    + "--nice-name=vdtool com.vrglass.vdtool.VdTool create 1280 720 "
                    + "> /data/local/tmp/vd.log 2>&1 &");
            try { Thread.sleep(2500); } catch (InterruptedException ignored) { }
            String log = PermShellHolder.exec(DeskActivity.this, "cat /data/local/tmp/vd.log");
            String vid = null;
            if (log != null) {
                java.util.regex.Matcher mm = java.util.regex.Pattern
                        .compile("VD_ID=(-?[0-9]+)").matcher(log);
                if (mm.find()) vid = mm.group(1);
            }
            if (vid == null || vid.equals("-1")) {
                mUi.post(new Runnable() { @Override public void run() {
                    say("❌ 建屏失败(vd.log 无 VD_ID)");
                }});
                return;
            }
            final String fvid = vid;
            String out = PermShellHolder.exec(DeskActivity.this,
                    "CLASSPATH=/data/local/tmp/vdtool.jar app_process /system/bin "
                    + "com.vrglass.vdtool.VdTool start " + fvid + " com.android.settings");
            final String msg = "VD=" + fvid + " start: "
                    + (out == null ? "(无输出)" : out.trim());
            try { Thread.sleep(2500); } catch (InterruptedException ignored) { }
            String stacks = PermShellHolder.exec(DeskActivity.this, "am stack list");
            String where = "(未知)";
            if (stacks != null) {
                java.util.regex.Matcher sm = java.util.regex.Pattern
                        .compile("displayId=([0-9]+)").matcher(stacks);
                int lastSettings = -1, lastPos = -1;
                while (sm.find()) {
                    if (stacks.substring(sm.end()).contains("settings")
                            || stacks.substring(Math.max(0, sm.start() - 400), sm.end())
                               .contains("settings.Settings")) {
                        lastPos = sm.start();
                        where = "displayId=" + sm.group(1);
                        break;
                    }
                }
            }
            final String fwhere = where;
            mUi.post(new Runnable() { @Override public void run() {
                say("🧪 " + msg + " | Settings落点: " + fwhere);
            }});
            Log.i(TAG, "SCRCPY " + msg + " | " + fwhere);
        }}, "scrcpy-test").start();
    }
}
