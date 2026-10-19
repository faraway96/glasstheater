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
    private Button mViewBtn;
    private int mViewMode = 0;
    /* 2026-10-19: 缩放档(SCALES/mScaleIdx)与「缩放」按钮已删除 —— 投屏统一贴到
     * 3D 巨幕后，画面大小由 SCENE_Z(视距)统一决定，不再有独立的铺屏比例。 */
    private final Handler mHandler = new Handler(Looper.getMainLooper());

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_mirror);
        GlassService.notifyTheater(this, true);   // ARCH-1②: 接管置位走 cmd(不再 import 静态字段)
        mDm = (DisplayManager) getSystemService(DISPLAY_SERVICE);
        mPm = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        mStatus = (TextView) findViewById(R.id.mir_status);
        mViewBtn = (Button) findViewById(R.id.mir_view);

        findViewById(R.id.mir_start).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                startActivityForResult(mPm.createScreenCaptureIntent(), REQ_PROJECTION);
            }
        });
        findViewById(R.id.mir_exit).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { finish(); }
        });
        /* ★ 2026-10-19 收敛：本页「平铺/SBS·A/SBS·B」(mir_mode) 与「适应/充满」(mir_fill)
         *   两个按钮已删除，理由与播放页同款：
         *   · 显示朝向只有 SBS-B 实测正确，现已固定(GlassPresentation 常量)；
         *   · fill 只对 2D 直出缩放有意义，3D 巨幕路径不读。
         *   2026-10-19 追加：「缩放」(mir_scale) 也已删除 —— 投屏统一贴到 3D 巨幕，
         *   画面大小由 SCENE_Z(视距)统一决定，不再有独立铺屏比例。
         *   保留「画面」(mir_view，原始/居中方大/旋转铺满)：那是**投屏内容**的
         *   裁切/旋转处理，与眼镜显示朝向无关。 */
        mViewBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                mViewMode = (mViewMode + 1) % 3;
                if (mPres != null) mPres.setMirrorMode(mViewMode);
                mViewBtn.setText("画面:" + new String[]{"原始", "居中方大", "旋转铺满"}[mViewMode]);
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
                    + mVw + "x" + mVh);
        } catch (Throwable e) {
            android.util.Log.e("Mirror", "createVirtualDisplay 失败", e);
            mStatus.setText("VirtualDisplay 失败: " + e);
        }
    }

    /** ARCH-1①: 识别规则唯一权威实现收进 GlassDisplay(本文件原副本已删) */
    private Display findGlass() {
        return GlassDisplay.find(mDm);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        GlassService.notifyTheater(this, false);   // ARCH-1②: 接管解除走 cmd
        if (mVd != null) { try { mVd.release(); } catch (Exception ignored) { } mVd = null; }
        if (mProjection != null) { try { mProjection.stop(); } catch (Exception ignored) { } mProjection = null; }
        if (mPres != null) { try { mPres.dismiss(); } catch (Exception ignored) { } mPres = null; }
    }
}
