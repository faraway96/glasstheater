package com.vrglass.glasstheater;

import android.app.Activity;
import android.app.Presentation;
import android.content.Context;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Display;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.TextView;
import android.widget.Toast;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** 眼镜测试卡: SBS 预扭曲模式可切换, 确认面板几何; 同时验证文字居中 */
public class TestCardActivity extends Activity {
    private static final String[] MODE_NAMES = {
            "小方块居中(旧模式0)",
            "全幅平铺诊断(A/B)",
            "SBS-A 左半区逆90° / 右半区顺90°",
            "SBS-B 左半区顺90° / 右半区逆90°"
    };

    private DisplayManager mDm;
    private Presentation mPres;
    private SbsTestView mSbs;
    private TextView mStatus;
    private Button mModeBtn;
    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private final SimpleDateFormat mFmt = new SimpleDateFormat("HH:mm:ss", Locale.CHINA);
    private int mGlassId = -1;

    private final Runnable mClock = new Runnable() {
        @Override public void run() {
            if (mSbs != null && mGlassId >= 0) {
                Display d = mDm.getDisplay(mGlassId);
                if (d != null) {
                    android.util.DisplayMetrics dm = new android.util.DisplayMetrics();
                    d.getRealMetrics(dm);
                    mSbs.setLines(new String[]{
                            String.format("display %d · %dx%d @%.0fHz",
                                    mGlassId, dm.widthPixels, dm.heightPixels, d.getRefreshRate()),
                            "rotation " + d.getRotation(),
                            mFmt.format(new Date()),
                            "mode " + mSbs.getMode()
                    });
                }
                mHandler.postDelayed(this, 1000);
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_test_card);
        mDm = (DisplayManager) getSystemService(DISPLAY_SERVICE);
        mStatus = (TextView) findViewById(R.id.tc_status);
        mModeBtn = (Button) findViewById(R.id.tc_mode);
        findViewById(R.id.tc_close).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { finish(); }
        });

        Display glass = findGlassDisplay();
        if (glass == null) {
            Toast.makeText(this, "未检测到眼镜屏 — 请插上 VR Glass", Toast.LENGTH_LONG).show();
            mStatus.setText("✘ 未检测到眼镜屏 (HUAWEIAV03)");
            return;
        }
        mGlassId = glass.getDisplayId();
        Presentation p = new Presentation(this, glass);
        p.setContentView(R.layout.glass_test_card);
        p.getWindow().setLayout(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT);
        p.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (Build.VERSION.SDK_INT >= 28) {
            try {
                p.getWindow().getAttributes().layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            } catch (Throwable ignored) { }
        }
        p.getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
        mSbs = (SbsTestView) p.findViewById(R.id.sbs);
        updateModeUi();
        mModeBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (mSbs != null) {
                    mSbs.setMode(mSbs.getMode() + 1);
                    updateModeUi();
                }
            }
        });
        try {
            p.show();
            mPres = p;
            mStatus.setText("✔ 测试卡显示在眼镜 [" + mGlassId + "]\n"
                    + "点「切换显示模式」直到眼镜里文字正立居中");
            mClock.run();
        } catch (Exception e) {
            mStatus.setText("Presentation 失败: " + e);
        }
    }

    private void updateModeUi() {
        int m = mSbs.getMode();
        mModeBtn.setText("模式" + m + ": " + MODE_NAMES[m]);
        if (mStatus != null && mGlassId >= 0) {
            mStatus.setText("✔ 测试卡显示中 [" + mGlassId + "]  当前: " + MODE_NAMES[m]
                    + "\n切到文字正立居中的模式后告诉我模式号");
        }
    }

    private Display findGlassDisplay() {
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
        mHandler.removeCallbacks(mClock);
        if (mPres != null) {
            try { mPres.dismiss(); } catch (Exception ignored) { }
            mPres = null;
        }
    }
}
