package com.vrglass.hmouse;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

/**
 * APP-MOUSE1: 设置页(单页)。入口即起前台服务(连接手柄);退出不自动让位
 * (服务常驻才持续驱动光标), 「让位」按钮=显式还手柄给 GlassTheater。
 * 全程序化 UI(无 layout XML, 与工具链最小依赖);禁 lambda;无静态可变字段。
 */
public class SettingsActivity extends Activity {
    private static final int REQ_PERMS = 1;

    private SharedPreferences mPrefs;
    private TextView mStatus;
    private TextView mAxisState;
    private RadioGroup mModeGroup;
    private RadioGroup mSpeedGroup;

    private final VrController.Listener mUiListener = new VrController.Listener() {
        @Override public void onButton(int bit, boolean down) { }
        @Override public void onTouch(int x, int y, boolean contact) { }
        @Override public void onTilt(float pitch, float roll, float yaw) { }
        @Override public void onBattery(int pct) { refreshStatus(); }
        @Override public void onState(String s) { refreshStatus(); }
    };

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        mPrefs = getSharedPreferences(MouseAccessibilityService.PREFS, MODE_PRIVATE);
        setContentView(buildUi());
        requestNeededPerms();
        HMouseService.start(this);   // 入口即接管手柄(与 GlassTheater 互斥由用户手动协调)
    }

    @Override protected void onResume() {
        super.onResume();
        VrController.addListener(mUiListener);
        refreshStatus();
        refreshA11y();
    }

    @Override protected void onPause() {
        VrController.removeListener(mUiListener);
        super.onPause();
    }

    /* ---------------- UI 构建 ---------------- */

    private View buildUi() {
        float d = getResources().getDisplayMetrics().density;
        int pad = (int) (20 * d);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText("手柄鼠标");
        title.setTextSize(24);
        root.addView(title);

        mStatus = new TextView(this);
        mStatus.setTextSize(15);
        mStatus.setPadding(0, (int) (8 * d), 0, 0);
        root.addView(mStatus);

        mAxisState = new TextView(this);
        mAxisState.setTextSize(15);
        mAxisState.setPadding(0, (int) (4 * d), 0, (int) (8 * d));
        root.addView(mAxisState);

        mModeGroup = new RadioGroup(this);
        addRadio(mModeGroup, 0, "触摸板模式(拖动=光标·轻点=左键·按住触发滑动=滚动)");
        addRadio(mModeGroup, 1, "气鼠模式(姿态增量=光标·长按触发1s=回正)");
        mModeGroup.setOnCheckedChangeListener(new RadioGroup.OnCheckedChangeListener() {
            @Override public void onCheckedChanged(RadioGroup g, int id) {
                mPrefs.edit().putInt(MouseAccessibilityService.KEY_MODE, id).apply();
                applyToService();
            }
        });
        mModeGroup.check(mPrefs.getInt(MouseAccessibilityService.KEY_MODE, 0));
        root.addView(sectionLabel("模式", d));
        root.addView(mModeGroup);

        mSpeedGroup = new RadioGroup(this);
        String[] names = {"慢速 0.85×", "较慢 0.93×", "标准 1.0×", "较快 1.12×", "快速 1.25×"};
        for (int i = 0; i < MouseAccessibilityService.SPEEDS.length; i++) {
            addRadio(mSpeedGroup, i, names[i]);
        }
        mSpeedGroup.setOnCheckedChangeListener(new RadioGroup.OnCheckedChangeListener() {
            @Override public void onCheckedChanged(RadioGroup g, int id) {
                mPrefs.edit().putInt(MouseAccessibilityService.KEY_SPEED_IDX, id).apply();
                applyToService();
            }
        });
        mSpeedGroup.check(mPrefs.getInt(MouseAccessibilityService.KEY_SPEED_IDX, 2));
        root.addView(sectionLabel("气鼠速度", d));
        root.addView(mSpeedGroup);

        LinearLayout btns = new LinearLayout(this);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        Button recenter = new Button(this);
        recenter.setText("回正(气鼠)");
        recenter.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                MouseAccessibilityService s = Hub.a11y();
                if (s != null) {
                    s.doRecenter("设置页按钮");
                } else {
                    toast("无障碍服务未开启, 无法回正");
                }
            }
        });
        Button yield = new Button(this);
        yield.setText("让位(还手柄给 GlassTheater)");
        yield.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                HMouseService.yieldToGlassTheater(SettingsActivity.this);
                refreshStatus();
                toast("已让位: 手柄连接已断开, 可供 GlassTheater 使用");
            }
        });
        btns.addView(recenter, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        btns.addView(yield, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 2f));
        root.addView(sectionLabel("操作", d));
        root.addView(btns);

        Button goA11y = new Button(this);
        goA11y.setText("去系统设置开启无障碍");
        goA11y.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                try {
                    startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
                } catch (Exception e) {
                    toast("无法跳转: " + e);
                }
            }
        });
        root.addView(sectionLabel("无障碍授权(注入光标/手势的必需授权)", d));
        root.addView(goA11y);

        TextView hint = new TextView(this);
        hint.setTextSize(13);
        hint.setText("说明:\n"
                + "· 触摸板=笔记本式相对拖动(满板≈1.6 屏宽, 快滑有轻加速)。\n"
                + "· 打开本页即连接手柄;两 APP 手柄连接互斥, 借给 GlassTheater 前请点「让位」。\n"
                + "· 气鼠=俯仰/横滚双轴(加计绝对角, 零漂移); 手柄帧内无陀螺, 转腕如旋钮即横移。\n"
                + "· 光标由无障碍覆盖层绘制(NOT_TOUCHABLE), 不挡真实触控;点按/滚动经系统手势注入。\n"
                + "· 调试(免手柄自测): adb shell am broadcast -a com.vrglass.hmouse.HMOUSE_MOVE …");
        hint.setPadding(0, (int) (12 * d), 0, 0);
        root.addView(hint);

        ScrollView sc = new ScrollView(this);
        sc.addView(root);
        return sc;
    }

    private TextView sectionLabel(String s, float d) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(16);
        t.setPadding(0, (int) (16 * d), 0, (int) (4 * d));
        return t;
    }

    private void addRadio(RadioGroup g, int id, String text) {
        RadioButton r = new RadioButton(this);
        r.setId(id);
        r.setText(text);
        g.addView(r);
    }

    /* ---------------- 状态刷新/授权 ---------------- */

    private void refreshStatus() {
        int bat = VrController.getBattery();
        String s = VrController.isConnected()
                ? ("手柄已连接 ✓" + (bat >= 0 ? " · 电量 " + bat + "%" : ""))
                : "手柄未连接(" + lastBleHint() + ")";
        mStatus.setText("连接: " + s);
    }

    private static String lastBleHint() {
        // 无历史状态机(单页极简): 给固定提示, 精确状态看通知栏
        return "连接进度见通知栏;未配对流程, 靠近并唤醒手柄即可";
    }

    private void refreshA11y() {
        String v = Settings.Secure.getString(getContentResolver(),
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        // 兼容两种登记形式: 全类名 与 ".SimpleName" 缩写(settings put 常用缩写)
        boolean on = v != null && (v.contains(getPackageName() + "/"
                + MouseAccessibilityService.class.getName())
                || v.contains(getPackageName() + "/."
                        + MouseAccessibilityService.class.getSimpleName()));
        mAxisState.setText(on ? "无障碍服务: 已开启 ✓" : "无障碍服务: 未开启 ✗ (光标不可用)");
    }

    private void requestNeededPerms() {
        if (Build.VERSION.SDK_INT >= 31) {
            requestPermissions(new String[]{
                    Manifest.permission.BLUETOOTH_SCAN,
                    Manifest.permission.BLUETOOTH_CONNECT,
                    Manifest.permission.POST_NOTIFICATIONS}, REQ_PERMS);
        } else if (Build.VERSION.SDK_INT >= 29) {
            requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION}, REQ_PERMS);
        }
    }

    private void applyToService() {
        MouseAccessibilityService s = Hub.a11y();
        if (s != null) s.reloadPrefs();
    }

    private void toast(String s) {
        try {
            Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
        } catch (Exception ignored) { }
    }
}
