package com.vrglass.glasstheater;

import android.app.Activity;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.Toast;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 无眼镜待机页预览 harness(DEV-V1UX P1-13,DES-02 §5;自测用,不在产品路径):
 * 手机屏直接挂 StandbyView 喂假数据 —— 版式/引导文案/命中区域无需眼镜即可验证,
 * 验证组自动化经 adb am start + screencap 闭环。
 * 交互模拟:单指在画面上拖动=假指针(左半区=左眼坐标系);按下=确认 → 命中「🧪 测试」
 * 或模式按钮时 Toast 提示(GlassService.handlePrimaryDown 的两个 hitTest 分支等价验证)。
 * 零 GL 零动画帧循环:每秒一次 setClock(与线上待机页同频,复用 invalidate)。
 */
public class StandbyPreviewActivity extends Activity {
    private StandbyView mView;
    private final Handler mUi = new Handler(Looper.getMainLooper());
    private final SimpleDateFormat mFmt = new SimpleDateFormat("HH:mm:ss", Locale.CHINA);

    private final Runnable mTick = new Runnable() {
        @Override public void run() {
            if (mView != null) mView.setClock(mFmt.format(new Date()));
            mUi.postDelayed(this, 1000);
        }
    };

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        FrameLayout root = new FrameLayout(this);
        mView = new StandbyView(this);
        root.addView(mView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        // 顶部控制条(参照 DeskPreviewActivity 形态)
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
        root.addView(bar, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT));
        setContentView(root);

        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);

        feedFakeData();
        mUi.post(mTick);
    }

    /** 假数据(DES-01 §2.3 四段样例;与 GlassService.updateStandbyInfo 文案同构) */
    private void feedFakeData() {
        mView.setClock(mFmt.format(new Date()));
        mView.setInfo(new String[]{
                "眼镜：已连接 · 标准模式",
                "🎮 手柄: 已连接 · 🔋85%",
                "当前：2D 巨幕待机 · 手机可选 VR 模式"});
        mView.setTip("手机上可选 VR 模式体验 3D 桌面");
        mView.setModeLabel("▶ 进入 VR 桌面");
    }

    /** 单指拖动=假指针:屏幕坐标 → StandbyView 内容坐标(左/右半区逆变换) */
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
                    if (mView.hitTest(ct[0], ct[1])) {
                        mView.flashButton();
                        toast("命中:🧪 测试按钮(线上=进测试页)");
                    } else if (mView.hitMode(ct[0], ct[1])) {
                        mView.flashMode();
                        toast("命中:模式按钮(线上=切换 VR/2D)");
                    }
                }
            }
        } else if (act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_CANCEL) {
            mView.setPtrPressed(false);
        }
        return super.dispatchTouchEvent(e);
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    /** 逆变换:half 中心 ±90° 旋转 + CONTENT_SCALE 缩放 → 1600 内容坐标 */
    private float[] toContent(float sx, float sy) {
        int w = mView.getWidth(), h = mView.getHeight();
        if (w <= 0 || h <= 0) return null;
        boolean left = sx < w / 2f;
        float cx = left ? w / 4f : w * 3f / 4f;
        float cy = h / 2f;
        float rot = left ? -90f : 90f;                     // drawHalf 的旋转角
        float sz = Math.min(w / 2f, h) * StandbyView.CONTENT_SCALE;
        float k = sz / (float) StandbyView.S;
        double rad = Math.toRadians(-rot);                 // 逆旋转
        float dx = sx - cx, dy = sy - cy;
        float rx = (float) (dx * Math.cos(rad) - dy * Math.sin(rad));
        float ry = (float) (dx * Math.sin(rad) + dy * Math.cos(rad));
        return new float[]{rx / k + StandbyView.S / 2f, ry / k + StandbyView.S / 2f};
    }

    @Override
    protected void onDestroy() {
        mUi.removeCallbacks(mTick);
        super.onDestroy();
    }
}
