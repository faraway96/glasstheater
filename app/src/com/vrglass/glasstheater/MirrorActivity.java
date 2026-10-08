package com.vrglass.glasstheater;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Display;
import android.view.Surface;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.TextView;
import android.widget.Toast;

/** 手机画面(MediaProjection) → GL SBS 矫正 → 眼镜 */
public class MirrorActivity extends Activity {
    private static final int REQ_PROJECTION = 1001;

    private MediaProjectionManager mPm;
    private MediaProjection mProjection;
    private VirtualDisplay mVd;
    private GlassPresentation mPres;
    private DisplayManager mDm;
    private int mGlassId = -1;
    private int mVw = 1080, mVh = 2640;
    private TextView mStatus;
    private Button mModeBtn, mFillBtn, mViewBtn, mScaleBtn;
    private int mViewMode = 0;
    private static final float[] SCALES = {1.0f, 0.8f, 0.65f, 0.5f};
    private int mScaleIdx = 3;   /* 默认 50%, 远距巨幕观感 */
    private final Handler mHandler = new Handler(Looper.getMainLooper());

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_mirror);
        GlassService.sPlaying = true;
        GlassService.start(this);
        mDm = (DisplayManager) getSystemService(DISPLAY_SERVICE);
        mPm = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        mStatus = (TextView) findViewById(R.id.mir_status);
        mModeBtn = (Button) findViewById(R.id.mir_mode);
        mFillBtn = (Button) findViewById(R.id.mir_fill);
        mViewBtn = (Button) findViewById(R.id.mir_view);
        mScaleBtn = (Button) findViewById(R.id.mir_scale);

        findViewById(R.id.mir_start).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                startActivityForResult(mPm.createScreenCaptureIntent(), REQ_PROJECTION);
            }
        });
        findViewById(R.id.mir_exit).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { finish(); }
        });
        mModeBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (mPres != null) {
                    int m = (mPres.getSbsMode() + 1) % 3;
                    mPres.setSbsMode(m);
                    mModeBtn.setText(new String[]{"平铺", "SBS · A", "SBS · B"}[m]);   // DEV-UIR(§2.7)
                }
            }
        });
        mViewBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                mViewMode = (mViewMode + 1) % 3;
                if (mPres != null) mPres.setMirrorMode(mViewMode);
                mViewBtn.setText("画面:" + new String[]{"原始", "居中方大", "旋转铺满"}[mViewMode]);
            }
        });
        mScaleBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                mScaleIdx = (mScaleIdx + 1) % SCALES.length;
                float f = SCALES[mScaleIdx];
                if (mPres != null) mPres.setScale(f);
                mScaleBtn.setText("缩放 · " + Math.round(f * 100) + "%");   // DEV-UIR(§2.7)
            }
        });
        mFillBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (mPres != null) {
                    boolean f = !mPres.isStretch();
                    mPres.setStretch(f);
                    mFillBtn.setText(f ? "充满" : "适应");
                }
            }
        });

        Display glass = findGlass();
        if (glass == null) {
            mStatus.setText("未检测到眼镜屏");   // DEV-UIR(§5.1 去符号)
            return;
        }
        mGlassId = glass.getDisplayId();
        Display def = getWindowManager().getDefaultDisplay();
        android.util.DisplayMetrics dm = new android.util.DisplayMetrics();
        def.getRealMetrics(dm);
        mVw = Math.max(1, dm.widthPixels);
        mVh = Math.max(1, dm.heightPixels);

        mPres = new GlassPresentation(this, glass, new GlassPresentation.SurfaceCb() {
            @Override public void onGlassSurface(Surface s) {
                if (s != null && mProjection != null && mVd == null) attachVd(s);
            }
        });
        mPres.setSbsMode(2);
        mPres.setVideoSize(mVw, mVh);
        try {
            mPres.show();
            mStatus.setText("眼镜 [" + mGlassId + "] 已就绪\n点「开始镜像」并允许系统授权");
        } catch (Throwable e) {
            android.util.Log.e("Mirror", "Presentation 失败", e);
            mStatus.setText("Presentation 失败: " + e);
        }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req != REQ_PROJECTION || res != RESULT_OK || data == null) {
            mStatus.setText("授权被取消");
            return;
        }
        try {
            MirrorService.start(this);
            try { MirrorService.READY.await(2, java.util.concurrent.TimeUnit.SECONDS); }
            catch (InterruptedException ignored) { }
            mProjection = mPm.getMediaProjection(res, data);
            mProjection.registerCallback(new MediaProjection.Callback() {
                @Override public void onStop() {
                    mHandler.post(new Runnable() { @Override public void run() { finish(); } });
                }
            }, mHandler);
            Surface s = mPres != null ? mPres.getSurface() : null;
            if (s != null) attachVd(s);
            else mStatus.setText("等待眼镜画面就绪...");
        } catch (Throwable e) {
            android.util.Log.e("Mirror", "getMediaProjection 失败", e);
            mStatus.setText("投影失败: " + e + "\n(Android 14+ 可能需要前台服务类型, 见文档)");
        }
    }

    private void attachVd(Surface s) {
        try {
            mVd = mProjection.createVirtualDisplay("GlassMirror",
                    mVw, mVh, 160,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    s, null, mHandler);
            mStatus.setText("手机画面已矫正投到眼镜 [" + mGlassId + "]\n"   // DEV-UIR 去符号
                    + mVw + "x" + mVh + " · " + mModeBtn.getText());
        } catch (Throwable e) {
            android.util.Log.e("Mirror", "createVirtualDisplay 失败", e);
            mStatus.setText("VirtualDisplay 失败: " + e);
        }
    }

    private Display findGlass() {
        for (Display d : mDm.getDisplays()) {
            if (d.getDisplayId() == Display.DEFAULT_DISPLAY) continue;
            String nm = d.getName();
            if (nm == null) continue;
            String u = nm.toUpperCase();
            if (u.contains("HUAWEI") || u.contains("AV03") || u.contains("CV10")) return d;
        }
        return null;
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        GlassService.sPlaying = false;
        if (mVd != null) { try { mVd.release(); } catch (Exception ignored) { } mVd = null; }
        if (mProjection != null) { try { mProjection.stop(); } catch (Exception ignored) { } mProjection = null; }
        if (mPres != null) { try { mPres.dismiss(); } catch (Exception ignored) { } mPres = null; }
    }
}
