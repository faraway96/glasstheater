package com.vrglass.glasstheater;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.os.Bundle;
import android.os.IBinder;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 权限管理页:集中展示本 App 全部依赖授权的状态 + 一键申请。
 * 行 = [名称/用途 | 状态 | 申请按钮];onResume 刷新。
 */
public class PermActivity extends Activity {
    private static final int REQ_MEDIA = 11;
    private static final int REQ_USB = 12;
    private static final int REQ_APIV23 = 13;
    private static final String ACT_USB_PERM = "com.vrglass.glasstheater.USB_PERM";

    private LinearLayout mList;
    private final Map<String, TextView> mStatus = new LinkedHashMap<>();
    private final Map<String, Button> mBtn = new LinkedHashMap<>();

    private UsbManager mUsb;
    private boolean mAutoBinding;
    private long mLastAutoBind;

    private final BroadcastReceiver mUsbPermRx = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            refresh();
        }
    };

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        setContentView(R.layout.activity_perm);
        mUsb = (UsbManager) getSystemService(USB_SERVICE);
        mList = (LinearLayout) findViewById(R.id.perm_list);

        row("media",  "媒体库读取", "视频列表扫描(播放页片源)");
        row("usb",    "眼镜 USB 权限", "IMU 头动追踪(插眼镜后申请)");
        row("shizuku_run", "Shizuku 服务运行", "shell 身份基础,先确保 Shizuku App 显示「运行中」");
        row("shizuku_perm", "Shizuku 授权", "自举/第三方 App 投虚拟屏/触控注入");
        row("shizuku_svc", "Shizuku 命令服务", "命令执行通道(自举按钮依赖)");
        row("su",     "Root su(可选)", "Shizuku 不可用时的兜底通道");

        registerReceiver(mUsbPermRx, new IntentFilter(ACT_USB_PERM));

        rikka.shizuku.Shizuku.addRequestPermissionResultListener(
                new rikka.shizuku.Shizuku.OnRequestPermissionResultListener() {
                    @Override public void onRequestPermissionResult(
                            int requestCode, int grantResult) {
                        runOnUiThread(new Runnable() { @Override public void run() { refresh(); } });
                    }
                });
    }

    @Override
    protected void onDestroy() {
        try { unregisterReceiver(mUsbPermRx); } catch (Exception ignored) { }
        super.onDestroy();
    }

    private void row(String key, String title, String desc) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(0, 14, 0, 14);

        TextView t = new TextView(this);
        t.setText(title);
        t.setTextSize(15);
        row.addView(t);

        TextView d = new TextView(this);
        d.setText(desc);
        d.setTextSize(12);
        d.setAlpha(0.6f);
        row.addView(d);

        LinearLayout line = new LinearLayout(this);
        line.setOrientation(LinearLayout.HORIZONTAL);

        TextView st = new TextView(this);
        st.setText("检查中…");
        st.setTextSize(14);
        st.setGravity(Gravity.CENTER_VERTICAL);
        st.setPadding(0, 6, 12, 6);
        line.addView(st, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        mStatus.put(key, st);

        Button btn = new Button(this);
        btn.setText("申请");
        btn.setTextSize(13);
        btn.setPadding(20, 0, 20, 0);
        btn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { request(key); }
        });
        line.addView(btn);
        mBtn.put(key, btn);

        row.addView(line);
        mList.addView(row);
    }

    private void set(String key, String s, boolean ok, boolean canRequest) {
        TextView st = mStatus.get(key);
        if (st != null) {
            st.setText((ok ? "✅ " : "❌ ") + s);
            st.setTextColor(ok ? 0xFF1B8A3A : 0xFFB3261E);
        }
        Button b = mBtn.get(key);
        if (b != null) b.setVisibility(canRequest ? View.VISIBLE : View.GONE);
    }

    private void refresh() {
        // 媒体库
        boolean media = checkSelfPermission(android.Manifest.permission.READ_MEDIA_VIDEO)
                == PackageManager.PERMISSION_GRANTED;
        set("media", media ? "已授权" : "未授权", media, !media);

        // 眼镜 USB
        UsbDevice glass = findGlassUsb();
        if (glass == null) set("usb", "眼镜未插入", false, false);
        else {
            boolean ok = mUsb.hasPermission(glass);
            set("usb", ok ? "已授权" : "已插入未授权", ok, !ok);
        }

        // Shizuku 运行(先主动补拉 binder:attachInfo 一次性拉取常失败)
        boolean run = PermShellHolder.pullBinder(this);
        boolean granted = false;
        if (run) {
            try {
                granted = rikka.shizuku.Shizuku.checkSelfPermission()
                        == PackageManager.PERMISSION_GRANTED;
            } catch (Throwable ignored) { }
        }
        set("shizuku_run", run ? "运行中" : "未运行(先启动 Shizuku/无线调试)", run, !run);
        set("shizuku_perm", granted ? "已授权" : "未授权", granted, run && !granted);
        boolean svcReady = run && granted && PermShellHolder.ready(this);
        set("shizuku_svc", svcReady ? "通道就绪(newProcess 直连)"
                : (run && granted ? "连接中…" : "待授权"),
                svcReady, false);

        // su 兜底
        testSu();
    }

    private void testSu() {
        new Thread(new Runnable() { @Override public void run() {
            boolean ok = false;
            try {
                Process p = Runtime.getRuntime().exec(new String[]{"su", "-c", "id -u"});
                byte[] out = new byte[64];
                int n = p.getInputStream().read(out);
                p.waitFor();
                ok = n > 0 && new String(out, 0, n).trim().equals("0");
            } catch (Throwable ignored) { }
            final boolean fOk = ok;
            runOnUiThread(new Runnable() { @Override public void run() {
                set("su", fOk ? "可用" : "不可用(可忽略)", fOk, false);
            }});
        }}, "su-test").start();
    }

    private void request(String key) {
        switch (key) {
            case "media":
                requestPermissions(new String[]{android.Manifest.permission.READ_MEDIA_VIDEO},
                        REQ_MEDIA);
                break;
            case "usb": {
                UsbDevice d = findGlassUsb();
                if (d == null) { toast("眼镜未插入"); break; }
                if (!mUsb.hasPermission(d)) {
                    IShellService sh = PermShellHolder.user();
                    if (sh == null) PermShellHolder.bindUserService(this, null);
                    if (sh != null) {
                        try {
                            sh.grantGlassUsb(d, android.os.Process.myUid());
                            toast("已静默授权(Shizuku)");
                            refresh();
                            break;
                        } catch (Throwable t) {
                            android.util.Log.w("PermActivity", "silent grant: " + t);
                        }
                    }
                }
                PendingIntent pi = PendingIntent.getBroadcast(this, REQ_USB,
                        new Intent(ACT_USB_PERM).setPackage(getPackageName()),
                        PendingIntent.FLAG_MUTABLE);
                mUsb.requestPermission(d, pi);
                break;
            }
            case "shizuku_run":
                if (checkSelfPermission("moe.shizuku.manager.permission.API_V23")
                        != PackageManager.PERMISSION_GRANTED) {
                    requestPermissions(new String[]{
                            "moe.shizuku.manager.permission.API_V23"}, REQ_APIV23);
                    break;
                }
                openShizukuApp();
                break;
            case "shizuku_perm":
                try {
                    boolean ping = PermShellHolder.pullBinder(this);
                    android.util.Log.i("Perm", "pullBinder=" + ping);
                    if (!ping) { toast("binder 未获取:确认 Shizuku App 显示「运行中」"); break; }
                    int perm = rikka.shizuku.Shizuku.checkSelfPermission();
                    android.util.Log.i("Perm", "checkSelfPermission=" + perm);
                    if (perm == PackageManager.PERMISSION_GRANTED) { toast("已授权"); refresh(); break; }
                    rikka.shizuku.Shizuku.requestPermission(3);
                    android.util.Log.i("Perm", "requestPermission(3) 已发送");
                    toast("授权请求已发送:留意弹窗(可能盖在本页上)");
                } catch (Throwable t) {
                    android.util.Log.w("Perm", "request fail", t);
                    toast("请求失败: " + t);
                }
                break;
        }
    }


    private UsbDevice findGlassUsb() {
        for (UsbDevice d : mUsb.getDeviceList().values()) {
            if (d.getVendorId() == 0x12d1 && d.getProductId() == 0x107E) return d;
        }
        return null;
    }

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); }

    private final Runnable mTick = new Runnable() { @Override public void run() {
        refresh();
        mStatus.get("shizuku_svc").postDelayed(this, 3000);
    }};

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
        mStatus.get("shizuku_svc").postDelayed(mTick, 3000);
    }

    protected void onPause() {
        mStatus.get("shizuku_svc").removeCallbacks(mTick);
        super.onPause();
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] p, int[] g) {
        if (req == REQ_MEDIA) refresh();
        if (req == REQ_APIV23) {
            if (g != null && g.length > 0 && g[0] == PackageManager.PERMISSION_GRANTED) {
                PermShellHolder.pullBinder(this);
                openShizukuApp();
            }
            refresh();
        }
    }

    private void openShizukuApp() {
        Intent li = getPackageManager()
                .getLaunchIntentForPackage("moe.shizuku.privileged.api");
        if (li != null) startActivity(li);
        else toast("跳转失败,请手动打开 Shizuku App 一次");
    }
}
