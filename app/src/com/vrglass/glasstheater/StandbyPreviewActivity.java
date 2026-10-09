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
 * 无眼镜 2D 桌面预览 harness(DEV-V1UX P1-13 建,DEV-DESK2D 升级;自测用,不在产品路径):
 * 手机屏直接挂 StandbyView 喂假数据——四层 IA 版式/媒体卡/覆盖层翻页/亮度托盘/命中区域
 * 无需眼镜即可验证,验证组自动化经 adb am start + screencap 闭环。
 * 交互模拟(DEV-DESK2D):单指拖动=假指针(左半区=左眼坐标系);按下=确认 → 按 GlassService
 * dispatchStandbyRegions 同表分发:View 侧动作(托盘/覆盖层/翻页/闪烁)真执行,服务侧动作
 * (起播/投屏/启动应用/关屏)以 Toast 等价提示。
 * 零 GL 零动画帧循环:每秒一次 setClock(与线上待机页同频,复用 invalidate)。
 */
public class StandbyPreviewActivity extends Activity {
    private StandbyView mView;
    private final Handler mUi = new Handler(Looper.getMainLooper());
    private final SimpleDateFormat mFmt = new SimpleDateFormat("HH:mm:ss", Locale.CHINA);
    private final SimpleDateFormat mDateFmt = new SimpleDateFormat("M月d日 EEE", Locale.CHINA);
    private int mBriPct = 100;   // 预览侧亮度回喂(线上由 GlassService.applyBrightness 回喂)

    private final Runnable mTick = new Runnable() {
        @Override public void run() {
            if (mView != null) {
                mView.setClock(mFmt.format(new Date()), mDateFmt.format(new Date()));
            }
            mUi.postDelayed(this, 1000);
        }
    };

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        // DEV-DESK2D: 锁横屏——SBS 双目左右排布与本机横屏面板一致
        setRequestedOrientation(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        final FrameLayout root = new FrameLayout(this);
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

    /** 假数据(DES-04 §4.2 O 样例 + §5「预览 harness 假数据增补」):媒体 8 条=2 页轨、
     *  历史一条、应用 8 个=1 页覆盖层;与 GlassService 扫库/PlayHistory 数据形态同构 */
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

    /** 单指拖动=假指针;按下=确认 → 命中区域表分发(与 GlassService.dispatchStandbyRegions 同表) */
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
            }
        } else if (act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_CANCEL) {
            mView.setPtrPressed(false);
        }
        return super.dispatchTouchEvent(e);
    }

    /** 命中区域表分发模拟:View 侧动作真执行,服务侧动作 Toast 等价(GlassService 同一 hit 入口) */
    private void simulatePrimary(float x, float y) {
        int r = mView.hit(x, y);
        if (r >= StandbyView.R_APP0 && r <= StandbyView.R_APP7) {
            mView.flashRegion(r);
            String name = appName(r - StandbyView.R_APP0);
            toast("命中:应用格「" + name + "」(线上=启动到手机)");
            return;
        }
        switch (r) {
            case StandbyView.R_TEST:
                mView.flashRegion(r);
                toast("命中:手柄格(线上=拉起手机端手柄页;眼镜端测试页仅诊断 cmd 可入)");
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
                mView.setBrightnessPct(mBriPct);   // 线上=applyBrightness 回喂同款
                toast("命中:亮度 " + mBriPct + "%(线上=screenBrightness)");
                break;
            case StandbyView.R_HIST:
                mView.flashRegion(r);
                toast("命中:继续观看卡(线上=续播流浪地球2)");
                break;
            case StandbyView.R_MED0:
            case StandbyView.R_MED1:
            case StandbyView.R_MED2:
            case StandbyView.R_MED3:
                mView.flashRegion(r);
                toast("命中:媒体卡 " + (r - StandbyView.R_MED0)
                        + "(线上=从该卡起播)");
                break;
            case StandbyView.R_PGL:
                mView.pageStep(-1);
                break;
            case StandbyView.R_PGR:
                mView.pageStep(1);
                break;
            case StandbyView.R_MIRROR:
                mView.flashRegion(r);
                mView.setStatusLine("投屏请求已发:解锁手机点「开始投屏」", StandbyView.STATUS_GUIDE);
                toast("命中:手机投眼镜(线上=置标志+heads-up)");
                break;
            case StandbyView.R_APPS:
                mView.toggleAppOverlay();
                toast(mView.isAppOverlayOpen() ? "覆盖层已开(返回键关闭)" : "覆盖层已关");
                break;
            default:
                break;   // R_NONE
        }
    }

    /** 返回键=关最上层浮层(DES-04 §2,与线上 GlassService bit5 分支同语义);无浮层才退出 */
    @Override
    public void onBackPressed() {
        if (mView != null && mView.dismissTop()) return;
        super.onBackPressed();
    }

    private String appName(int cardIdx) {
        // 预览侧名字回查(线上 GlassService 直接持有 LauncherApps 清单)
        String[] names = {"华为视频", "浏览器", "设置", "相册", "音乐", "日历", "邮件", "计算器"};
        return cardIdx >= 0 && cardIdx < names.length ? names[cardIdx] : "?";
    }

    private void toast(String s) {
        if (s == null || s.length() == 0) return;
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    /** 逆变换(view 相对坐标):half 中心 ±90° 旋转 + CONTENT_SCALE 缩放 → 1600 内容坐标 */
    private float[] toContent(float sx, float sy) {
        int w = mView.getWidth(), h = mView.getHeight();
        if (w <= 0 || h <= 0) return null;
        float vx = sx - mView.getLeft(), vy = sy - mView.getTop();   // 窗口坐标 → view 相对
        boolean left = vx < w / 2f;
        float cx = left ? w / 4f : w * 3f / 4f;
        float cy = h / 2f;
        float rot = left ? -90f : 90f;                     // drawHalf 的旋转角
        float sz = Math.min(w / 2f, h) * StandbyView.CONTENT_SCALE;
        float k = sz / (float) StandbyView.S;
        double rad = Math.toRadians(-rot);                 // 逆旋转
        float dx = vx - cx, dy = vy - cy;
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
