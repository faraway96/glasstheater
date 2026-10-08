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
import com.vrglass.glasstheater.desk.SettingsUi;
import com.vrglass.glasstheater.desk.ViewPanel;

/**
 * 无眼镜桌面预览(自测 harness, 不在产品路径):
 * 手机屏 SurfaceView 直渲 3D 桌面(单眼平铺/双目 SBS-B 可切), 手机陀螺仪=射线,
 * 音量键/点屏=确认, 双指=回正, 滑动=翻页 —— docs/06 §6 验收项全部可在无眼镜下过。
 * 经 adb 5555: am start + screencap 即可视觉闭环。
 */
public class DeskPreviewActivity extends Activity {
    private static final String TAG = "DeskPreview";

    private VrGlRenderer mGl;
    private DeskScene mScene;
    private DeskMedia mMedia;
    private PhoneGazeSource mGaze;
    private Presentation mVpPres;                  // 设置 ViewPanel 的 Presentation
    private SurfaceView mSv;
    private FrameLayout mRoot;
    /* true=单眼平铺(易读) false=双目SBS-B(眼镜同款);am start --es mono 0 → 双目 */
    private boolean mMono = true;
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
                if (mGl != null) mGl.setSingleEye(mMono);
                toast(mMono ? "预览: 单眼平铺" : "预览: 双目 SBS-B(横屏看)");
            }
        });
        bar.addView(mono, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.START));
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
            @Override public void onLibrary(String[] titles) {
                if (mScene != null) mScene.setLibrary(titles);
            }
        });
        mGaze = new PhoneGazeSource();
        mGaze.start(this, new PhoneGazeSource.Sink() {
            @Override public void onGaze(float[] qDelta, float yawDeg, float pitchDeg) {
                if (mScene != null) mScene.onHandlePose(qDelta);   // 预览: 射线恒手机驱动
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
        mGl.setSingleEye(mMono);
        mGl.setFovY(95f);          // 预览视口横纵比与眼镜不同, 拉宽看全场景
        mScene = new DeskScene(this, mHost);
        mScene.setBatteryHud("预览 📱 " + phoneBattery() + "%");
        loadApps();
        mGl.setScene(mScene);
        toast("预览: 手机陀螺仪=射线, 音量键/点屏=确认, 双指=回正");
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
        @Override public void onPointerSrcCycle() {
            SettingsUi.toast(DeskPreviewActivity.this,
                    "控制源已在设置面板列出(预览射线恒用手机陀螺仪)");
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
        @Override public void onViewPanelReady(final ViewPanel vp, Display d, int w, int h) {
            mUi.post(new Runnable() { @Override public void run() {
                mVpPres = SettingsUi.showOnDisplay(DeskPreviewActivity.this, vp, d, mVpPres,
                        new SettingsUi.Hooks() {
                            @Override public Window brightnessWindow() {
                                return DeskPreviewActivity.this.getWindow();   // 预览: 手机屏亮度
                            }
                            @Override public void onPointerSrc(int idx) {
                                if (mScene != null) mScene.invalidateSettings();
                            }
                            @Override public void onRecenterAll() {
                                if (mGaze != null) mGaze.recenter();
                            }
                            @Override public void onRefreshHud() { }
                            @Override public void toast(String s) {
                                SettingsUi.toast(DeskPreviewActivity.this, s);
                            }
                        });
            }});
        }
    };

    /* ---- 应用清单(与 GlassService.loadAppsInto 同逻辑的预览版) ---- */
    private void loadApps() {
        try {
            android.content.pm.PackageManager pm = getPackageManager();
            android.content.Intent li = new android.content.Intent(android.content.Intent.ACTION_MAIN);
            li.addCategory(android.content.Intent.CATEGORY_LAUNCHER);
            java.util.List<android.content.pm.ResolveInfo> rl =
                    pm.queryIntentActivities(li, 0);
            java.util.Collections.sort(rl, new java.util.Comparator<android.content.pm.ResolveInfo>() {
                @Override public int compare(android.content.pm.ResolveInfo a,
                        android.content.pm.ResolveInfo b) {
                    String an = String.valueOf(a.loadLabel(pm));
                    String bn = String.valueOf(b.loadLabel(pm));
                    return an.compareToIgnoreCase(bn);
                }
            });
            java.util.ArrayList<String> names = new java.util.ArrayList<String>();
            java.util.ArrayList<String> pkgs = new java.util.ArrayList<String>();
            for (android.content.pm.ResolveInfo r : rl) {
                String pkg = r.activityInfo != null ? r.activityInfo.packageName : null;
                if (pkg == null || getPackageName().equals(pkg)) continue;
                names.add(r.loadLabel(pm) != null ? r.loadLabel(pm).toString() : pkg);
                pkgs.add(pkg);
                if (pkgs.size() >= 24) break;
            }
            mScene.setApps(names.toArray(new String[0]), pkgs.toArray(new String[0]));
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
        if (mVpPres != null) { try { mVpPres.dismiss(); } catch (Throwable ignored) { } mVpPres = null; }
        stopGl();
        super.onDestroy();
    }
}
