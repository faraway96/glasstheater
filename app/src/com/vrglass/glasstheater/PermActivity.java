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
 * 授权管理页(DEV-V1UX P0-5 白话化,DES-01 §3.3 定稿表):集中展示本 App 全部依赖授权的状态。
 * 主文案白话,用户不见 Shizuku/shell 等技术词;技术行(原名收纳)收进「开发者通道(高级)」折叠区。
 * 行 = [名称/用途 | 状态 | 申请按钮];onResume 刷新;授权逻辑零改动(request()/refresh() 原样)。
 */
public class PermActivity extends Activity {
    private static final int REQ_MEDIA = 11;
    private static final int REQ_USB = 12;
    private static final int REQ_APIV23 = 13;
    private static final String ACT_USB_PERM = "com.vrglass.glasstheater.USB_PERM";

    private LinearLayout mList;
    private LinearLayout mDevFold;   // 技术行折叠容器(Shizuku 三行 + su)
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

        // 白话引导头(DES-01 §3.3:用户不需要知道 Shizuku)
        TextView head = new TextView(this);
        head.setText("日常使用无需手动操作:插上眼镜会自动尝试免弹窗授权,通常无感完成。下面是各项授权的状态。");
        head.setTextSize(13);
        head.setAlpha(0.7f);
        head.setPadding(0, 0, 0, 8);
        mList.addView(head);

        row(mList, "media", "视频列表读取", "影院页扫描本地影片;不授权仍可输入链接播放");
        row(mList, "usb", "眼镜授权", "VR 模式头动追踪需要;插上眼镜点「一键授权」即可");
        TextView usbHint = new TextView(this);
        usbHint.setText("提示:眼镜每次重新插入会自动尝试免弹窗授权,通常无感完成");
        usbHint.setTextSize(11);
        usbHint.setAlpha(0.55f);
        usbHint.setPadding(0, 0, 0, 8);
        mList.addView(usbHint);

        // 开发者折叠区(白话为主、原名收纳;DES-01 §3.3 高级页折叠项)
        Button fold = new Button(this);
        fold.setText("开发者通道(高级) ▸");
        fold.setTextSize(13);
        mList.addView(fold);
        mDevFold = new LinearLayout(this);
        mDevFold.setOrientation(LinearLayout.VERTICAL);
        mDevFold.setVisibility(View.GONE);
        mList.addView(mDevFold);
        fold.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                boolean show = mDevFold.getVisibility() != View.VISIBLE;
                mDevFold.setVisibility(show ? View.VISIBLE : View.GONE);
                ((Button) v).setText(show ? "开发者通道(高级) ▴" : "开发者通道(高级) ▸");
            }
        });
        row(mDevFold, "shizuku_run", "Shizuku 服务运行", "shell 身份基础,先确保 Shizuku App 显示「运行中」");
        row(mDevFold, "shizuku_perm", "Shizuku 授权", "自举/第三方 App 投虚拟屏/触控注入");
        row(mDevFold, "shizuku_svc", "Shizuku 命令服务", "命令执行通道(自举按钮依赖)");
        row(mDevFold, "su", "Root su(可选)", "Shizuku 不可用时的兜底通道");

        mBtn.get("usb").setText("一键授权");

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

    private void row(LinearLayout parent, final String key, String title, String desc) {
        // DEV-POLISH(任务3b, DES-03 §4.7 P1): 行卡化——inflate item_perm_row.xml
        // (标题 GT.Body + 描述 GT.Caption + 状态 GT.Footnote 语义色 + ghost「申请」,
        //  行高≥56dp),替换原代码拼行(15sp/12sp alpha0.6/凸起钮)。
        View row = getLayoutInflater().inflate(R.layout.item_perm_row, parent, false);
        ((TextView) row.findViewById(R.id.perm_row_title)).setText(title);
        ((TextView) row.findViewById(R.id.perm_row_desc)).setText(desc);

        TextView st = (TextView) row.findViewById(R.id.perm_row_status);
        st.setText("检查中…");
        mStatus.put(key, st);

        Button btn = (Button) row.findViewById(R.id.perm_row_go);
        btn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { request(key); }
        });
        mBtn.put(key, btn);

        parent.addView(row);
    }

    private void set(String key, String s, boolean ok, boolean canRequest) {
        TextView st = mStatus.get(key);
        if (st != null) {
            st.setText(s);   // DEV-UIR(§4.7): 去 ✅/❌ 前缀,颜色即语义
            st.setTextColor(ok ? 0xFF30D158 : 0xFFFF453A);   // gt_success / gt_danger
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

    /** ARCH-1④: USB 授权宿主(流程在 GlassUsbGranter 单一入口;本页差异=免弹窗白话提示与刷新节奏) */
    private final GlassUsbGranter.Host mUsbGrantHost = new GlassUsbGranter.Host() {
        @Override public void onSilentGranted() {
            toast("已免弹窗授权");   // P0-5: 白话化,不出现技术词
        }
        @Override public boolean onDialogNeeded(UsbManager um, UsbDevice d, PendingIntent pi) {
            um.requestPermission(d, pi);   // 原实现此处无 try/catch,保持同型(异常由 ensure 兜)
            return true;
        }
        @Override public void onDialogSendFailed(Throwable t) { }
    };

    private void request(String key) {
        switch (key) {
            case "media":
                requestPermissions(new String[]{android.Manifest.permission.READ_MEDIA_VIDEO},
                        REQ_MEDIA);
                break;
            case "usb": {
                // ARCH-1④: 授权流程收编 GlassUsbGranter.ensure 单一入口(静默优先→弹窗兜底),
                // 本页 toast/refresh 节奏经 Host 原样保留
                UsbDevice d = findGlassUsb();
                if (d == null) { toast("眼镜未插入"); break; }
                PendingIntent pi = PendingIntent.getBroadcast(this, REQ_USB,
                        new Intent(ACT_USB_PERM).setPackage(getPackageName()),
                        PendingIntent.FLAG_MUTABLE);
                if (mUsb.hasPermission(d)) {
                    mUsbGrantHost.onDialogNeeded(mUsb, d, pi);   // 原实现已授权也走一次幂等 request,行为保持
                    break;
                }
                int r = GlassUsbGranter.ensure(this, pi, mUsbGrantHost);
                if (r == GlassUsbGranter.SILENT_GRANTED) refresh();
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
