package com.vrglass.glasstheater;

import android.Manifest;
import android.app.Activity;
import android.app.PendingIntent;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.hardware.display.DisplayManager;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.os.Bundle;
import android.provider.MediaStore;
import android.text.Editable;
import android.view.Display;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;
import android.widget.ViewFlipper;

import java.util.ArrayList;

/**
 * DEV-V1UX(P0-1): 单 Activity + ViewFlipper 4 tab 改版(DES-02 §2)。
 * 影院/眼镜/手柄/设置;现有按钮 id 全部保留,回调逻辑零改动,仅两处设计定稿调整:
 * 「3D desk on glasses」→ 引导卡 VR 按钮(仍调 enable3dDesk),「🖥️ 巨幕桌面」→ 设置 tab 开发者折叠区。
 * P0-7: 媒体权限从「启动即弹」改为「切进影院 tab 时申请」+ 常驻权限条(DES-01 §3.2)。
 * P1-12: POST_NOTIFICATIONS 一次性申请(manifest 已声明,失败不阻塞)。
 * P1-9/10: 媒体库本地过滤 + 继续观看置顶。
 * 注: 修复既有缺陷 —— 原 ArrayAdapter 未传数据也未重写 getCount(),列表恒为 0 项;
 * 现经过滤索引表 mShown 驱动 getCount/getView(搜索/历史依赖可显示的列表)。
 */
public class MainActivity extends Activity {
    private static final int REQ_MEDIA = 1;
    private static final int REQ_BLE = 2;
    private static final int REQ_NOTIF = 3;

    private DisplayManager mDm;
    private ViewFlipper mFlipper;
    private final Button[] mNavs = new Button[4];
    private TextView mStatus;
    private TextView mGlassCard;
    private EditText mUrl;
    private EditText mSearch;
    private ListView mList;
    private LinearLayout mPermBar;
    private LinearLayout mHistBox;
    private Button mModeStd, mModeVr;
    private CheckBox mRemember;
    private LinearLayout mUsbRow;
    private View mTechStatus;      // 技术明细折叠容器(status TextView)
    private View mDevBox;

    private final ArrayList<String> mPaths = new ArrayList<>();
    private final ArrayList<String> mNames = new ArrayList<>();
    private final ArrayList<Integer> mDurs = new ArrayList<>();
    /** 过滤后显示的 master 下标(P1-9) */
    private final ArrayList<Integer> mShown = new ArrayList<>();

    private boolean mMediaPermAsked;   // P0-7: 本次进程内只自动申请一次

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        mDm = (DisplayManager) getSystemService(DISPLAY_SERVICE);
        GlassService.start(this);
        mFlipper = (ViewFlipper) findViewById(R.id.flipper);
        mStatus = (TextView) findViewById(R.id.status);
        mGlassCard = (TextView) findViewById(R.id.glass_card);
        mUrl = (EditText) findViewById(R.id.url);
        mSearch = (EditText) findViewById(R.id.search);
        mList = (ListView) findViewById(R.id.list);
        mPermBar = (LinearLayout) findViewById(R.id.perm_bar);
        mHistBox = (LinearLayout) findViewById(R.id.hist_box);
        mModeStd = (Button) findViewById(R.id.mode_std);
        mModeVr = (Button) findViewById(R.id.mode_vr);
        mRemember = (CheckBox) findViewById(R.id.mode_remember);
        mUsbRow = (LinearLayout) findViewById(R.id.usb_row);
        mDevBox = findViewById(R.id.dev_box);

        ArrayAdapter<String> ad = new ArrayAdapter<String>(
                this, android.R.layout.simple_list_item_2, android.R.id.text1) {
            @Override
            public int getCount() { return mShown.size(); }
            @Override
            public String getItem(int pos) {   // 基类实现取内部空表会越界,必须一并重写
                if (pos < 0 || pos >= mShown.size()) return "";
                int idx = mShown.get(pos);
                return idx >= 0 && idx < mNames.size() ? mNames.get(idx) : "";
            }
            @Override
            public View getView(int pos, View cv, ViewGroup parent) {
                View v = super.getView(pos, cv, parent);
                if (pos < 0 || pos >= mShown.size()) return v;
                int idx = mShown.get(pos);
                if (idx < 0 || idx >= mPaths.size()) return v;
                TextView t1 = (TextView) v.findViewById(android.R.id.text1);
                TextView t2 = (TextView) v.findViewById(android.R.id.text2);
                t1.setText(mNames.get(idx));
                int d = mDurs.get(idx);
                t2.setText(d > 0
                        ? String.format("%d:%02d  ·  %s", d / 60000, (d / 1000) % 60, mPaths.get(idx))
                        : mPaths.get(idx));
                return v;
            }
        };
        mList.setAdapter(ad);
        mList.setOnItemClickListener(new android.widget.AdapterView.OnItemClickListener() {
            @Override
            public void onItemClick(android.widget.AdapterView<?> p, View v, int pos, long id) {
                playRange(mShown.get(pos), mShown.get(pos));
            }
        });

        // P1-9: 文件名包含过滤(纯本地)
        mSearch.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c2) { }
            @Override public void onTextChanged(CharSequence s, int a, int b, int c2) { }
            @Override public void afterTextChanged(Editable s) { applyFilter(); }
        });

        findViewById(R.id.refresh).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { loadVideos(); }
        });
        findViewById(R.id.perm_bar_go).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { ensureMediaPerm(); }
        });
        findViewById(R.id.ble_scan).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                startActivity(new Intent(MainActivity.this, BleScanActivity.class));
            }
        });
        findViewById(R.id.vrctrl).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { toggleVrCtrl(); }
        });
        findViewById(R.id.ctltest).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                startActivity(new Intent(MainActivity.this, ControllerTestActivity.class));
            }
        });
        findViewById(R.id.mirror).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                startActivity(new Intent(MainActivity.this, MirrorActivity.class));
            }
        });
        findViewById(R.id.testcard).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                startActivity(new Intent(MainActivity.this, TestCardActivity.class));
            }
        });
        findViewById(R.id.imutest).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                startActivity(new Intent(MainActivity.this, ImuTestActivity.class));
            }
        });
        findViewById(R.id.desk).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                startActivity(new Intent(MainActivity.this, DeskActivity.class));
            }
        });
        findViewById(R.id.perm).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                startActivity(new Intent(MainActivity.this, PermActivity.class));
            }
        });
        findViewById(R.id.standby_preview).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                startActivity(new Intent(MainActivity.this, StandbyPreviewActivity.class));
            }
        });
        findViewById(R.id.play_url).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                String u = mUrl.getText().toString().trim();
                if (u.length() == 0) {
                    Toast.makeText(MainActivity.this, "先输入 URL 或路径", Toast.LENGTH_SHORT).show();
                    return;
                }
                mPaths.clear(); mNames.clear(); mDurs.clear();
                mPaths.add(u); mNames.add(u); mDurs.add(0);
                launch(new int[]{0});
            }
        });

        // P0-3: 插入引导卡(标准/VR 二选一 + 记住偏好;VR 走 enable3dDesk 已验证链路)
        mModeStd.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { pickMode(0); }
        });
        mModeVr.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { pickMode(1); }
        });
        mRemember.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {   // 勾选即落盘当前选择
                ModePrefs.set(MainActivity.this, ModePrefs.mode(MainActivity.this),
                        mRemember.isChecked());
            }
        });
        findViewById(R.id.usb_row_go).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { requestGlassUsb(); }
        });

        // 折叠区: 技术明细 / 开发者(DES-02 §2)
        findViewById(R.id.tech_toggle).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                boolean show = mStatus.getVisibility() != View.VISIBLE;
                mStatus.setVisibility(show ? View.VISIBLE : View.GONE);
                if (show) updateStatus();
                ((Button) v).setText(show ? "技术状态明细 ▴" : "技术状态明细 ▸");
            }
        });
        findViewById(R.id.dev_toggle).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                boolean show = mDevBox.getVisibility() != View.VISIBLE;
                mDevBox.setVisibility(show ? View.VISIBLE : View.GONE);
                ((Button) v).setText(show ? "开发者 ▴" : "开发者 ▸");
            }
        });

        // P0-1: 底部导航
        mNavs[0] = (Button) findViewById(R.id.nav_cinema);
        mNavs[1] = (Button) findViewById(R.id.nav_glass);
        mNavs[2] = (Button) findViewById(R.id.nav_pad);
        mNavs[3] = (Button) findViewById(R.id.nav_set);
        mNavs[0].setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { switchTab(0); }
        });
        mNavs[1].setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { switchTab(1); }
        });
        mNavs[2].setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { switchTab(2); }
        });
        mNavs[3].setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { switchTab(3); }
        });
        initTabs();   // 启动落影院 tab:不弹权限窗,只显示权限条(DES-01 §3.2 定稿流)

        // P0-7: 启动不再立即申请媒体权限(原 :128-131 移除);切进影院 tab 时申请
        mDm.registerDisplayListener(new DisplayManager.DisplayListener() {
            @Override public void onDisplayAdded(int id) { updateStatus(); bindGlassCard(); }
            @Override public void onDisplayRemoved(int id) { updateStatus(); bindGlassCard(); }
            @Override public void onDisplayChanged(int id) { updateStatus(); bindGlassCard(); }
        }, null);

        ensureNotifPermOnce();   // P1-12: POST_NOTIFICATIONS 一次性申请,失败不阻塞

        // DEV-V1UX(P1-13): 无眼镜自测钩子 —— 本 ROM(Android 16 三星)禁止 shell uid 直启
        // exported=false 的 Activity(DeskPreviewActivity 同限),验证组无 root 时经此拉起 harness:
        //   adb shell am start -n com.vrglass.glasstheater/.MainActivity --es open standby
        //   adb shell am start -n com.vrglass.glasstheater/.MainActivity --es open deskpreview
        String open = getIntent() != null ? getIntent().getStringExtra("open") : null;
        if ("standby".equals(open)) {
            startActivity(new Intent(this, StandbyPreviewActivity.class));
        } else if ("deskpreview".equals(open)) {
            startActivity(new Intent(this, DeskPreviewActivity.class));
        }
    }

    /* ---- P0-1: tab 切换 ---- */

    private void initTabs() {
        mFlipper.setDisplayedChild(0);
        for (int k = 0; k < mNavs.length; k++) {
            mNavs[k].setTextColor(k == 0 ? 0xFFFF9D3F : 0xFFCCCCCC);
        }
    }

    private void switchTab(int i) {
        mFlipper.setDisplayedChild(i);
        for (int k = 0; k < mNavs.length; k++) {
            mNavs[k].setTextColor(k == i ? 0xFFFF9D3F : 0xFFCCCCCC);
        }
        if (i == 0 && !mMediaPermAsked) ensureMediaPerm();   // P0-7: 首次主动进影院 tab
        if (i == 1) bindGlassCard();
    }

    /* ---- P0-7: 媒体权限后置 ---- */

    private void ensureMediaPerm() {
        if (checkSelfPermission(Manifest.permission.READ_MEDIA_VIDEO)
                != PackageManager.PERMISSION_GRANTED) {
            mMediaPermAsked = true;
            requestPermissions(new String[]{Manifest.permission.READ_MEDIA_VIDEO}, REQ_MEDIA);
        }
        refreshPermBar();
    }

    private void refreshPermBar() {
        boolean granted = checkSelfPermission(Manifest.permission.READ_MEDIA_VIDEO)
                == PackageManager.PERMISSION_GRANTED;
        mPermBar.setVisibility(granted ? View.GONE : View.VISIBLE);
    }

    /* ---- P1-12: POST_NOTIFICATIONS 一次性申请(Android 13+;manifest 已声明) ---- */

    private void ensureNotifPermOnce() {
        try {
            android.content.SharedPreferences sp = getSharedPreferences("ui", MODE_PRIVATE);
            if (sp.getBoolean("notif_asked", false)) return;
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                    == PackageManager.PERMISSION_GRANTED) return;
            sp.edit().putBoolean("notif_asked", true).commit();
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIF);
        } catch (Throwable ignored) {   // 失败不阻塞(DES-01 §3.1 #6)
        }
    }

    /* ---- P0-3: 插入引导卡 ---- */

    private void pickMode(int m) {
        ModePrefs.set(this, m, mRemember.isChecked());
        if (m == 1) {
            GlassService.enable3dDesk(this);
            Toast.makeText(this, "VR 模式:插入眼镜后 4s 稳定窗上 3D 桌面", Toast.LENGTH_SHORT).show();
        } else {
            GlassService.disable3dDesk(this);
            Toast.makeText(this, "标准模式:插入眼镜显示 2D 巨幕待机", Toast.LENGTH_SHORT).show();
        }
        refreshGuideCard();
        bindGlassCard();
    }

    private void refreshGuideCard() {
        int saved = ModePrefs.mode(this);
        mModeStd.setText((saved == 0 ? "✔ " : "") + "标准模式 —— 2D 巨幕 · 省电稳定(推荐)");
        mModeVr.setText((saved == 1 ? "✔ " : "") + "VR 模式 —— 3D 桌面 · 头动追踪");
        mRemember.setChecked(ModePrefs.remembered(this));
        boolean needUsb = GlassService.hasImuDevice(this) && !GlassService.isUsbGranted(this);
        mUsbRow.setVisibility(saved == 1 && needUsb ? View.VISIBLE : View.GONE);
    }

    /** 眼镜 USB 授权(静默优先,失败落系统弹窗;与 PermActivity 同链路) */
    private void requestGlassUsb() {
        UsbManager um = (UsbManager) getSystemService(USB_SERVICE);
        UsbDevice d = null;
        for (UsbDevice dev : um.getDeviceList().values()) {
            if (dev.getVendorId() == 0x12d1 && dev.getProductId() == 0x107E) { d = dev; break; }
        }
        if (d == null) { Toast.makeText(this, "眼镜未插入", Toast.LENGTH_SHORT).show(); return; }
        if (um.hasPermission(d)) { bindGlassCard(); return; }
        try {   // 静默授权优先(DES-01 §3.3)
            IShellService sh = PermShellHolder.user();
            if (sh == null) PermShellHolder.bindUserService(this, null);
            sh = PermShellHolder.user();
            if (sh != null) {
                sh.grantGlassUsb(d, android.os.Process.myUid());
                if (um.hasPermission(d)) {
                    Toast.makeText(this, "已免弹窗授权", Toast.LENGTH_SHORT).show();
                    bindGlassCard();
                    return;
                }
            }
        } catch (Throwable t) {
            android.util.Log.w("MainActivity", "silent grant: " + t);
        }
        try {
            PendingIntent pi = PendingIntent.getBroadcast(this, REQ_USB_FALLBACK,
                    new Intent("com.vrglass.glasstheater.USB_PERM").setPackage(getPackageName()),
                    PendingIntent.FLAG_MUTABLE);
            um.requestPermission(d, pi);
            Toast.makeText(this, "留意系统弹窗,勾选「默认使用」以后不再问", Toast.LENGTH_LONG).show();
        } catch (Throwable t) {
            Toast.makeText(this, "授权请求失败: " + t, Toast.LENGTH_SHORT).show();
        }
    }
    private static final int REQ_USB_FALLBACK = 12;

    /* ---- P0-2: 眼镜状态卡(四行) ---- */

    private void bindGlassCard() {
        if (mGlassCard == null) return;
        StringBuilder sb = new StringBuilder();
        Display g = findGlassDisplay();
        if (g != null) {
            android.util.DisplayMetrics dm = new android.util.DisplayMetrics();
            g.getRealMetrics(dm);
            sb.append("眼镜屏  ✔ 已连接\n  ").append(g.getName()).append(" ")
              .append(dm.widthPixels).append("x").append(dm.heightPixels)
              .append(" @").append(String.format("%.0f", g.getRefreshRate())).append("Hz");
        } else {
            sb.append("眼镜屏  ✘ 未检测到眼镜(插入 VR Glass)");
        }
        sb.append("\nUSB 授权  ");
        if (!GlassService.hasImuDevice(this)) sb.append("—(眼镜未插入)");
        else sb.append(GlassService.isUsbGranted(this) ? "✔ 已授权" : "✘ 未授权(VR 头动需要)");
        sb.append("\n当前模式  ").append(GlassService.currentMode());
        if (VrController.isConnected()) {
            int b = VrController.getBattery();
            sb.append("\n手柄  ✔ 已连接").append(b >= 0 ? " 🔋" + b + "%" : "");
        } else {
            sb.append("\n手柄  ✘ 未连接(唤醒手柄自动重连)");
        }
        mGlassCard.setText(sb.toString());
        refreshGuideCard();
    }

    /** V3: 手柄连接开关(扫描+自动连接,状态走 toast) */
    private boolean mVrOn;
    private void toggleVrCtrl() {
        if (checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN)
                != PackageManager.PERMISSION_GRANTED
                || checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.BLUETOOTH_SCAN,
                    Manifest.permission.BLUETOOTH_CONNECT}, REQ_BLE);
        }
        mVrOn = !mVrOn;
        Button b = (Button) findViewById(R.id.vrctrl);
        if (mVrOn) {
            VrController.start(this, new VrController.Listener() {
                @Override public void onButton(int bit, boolean down) { }
                @Override public void onPose(float[] quat) { }
                @Override public void onState(String s) {
                    Toast.makeText(MainActivity.this, "手柄: " + s, Toast.LENGTH_SHORT).show();
                }
                @Override public void onTouch(int x, int y, boolean c) { }
            });
            b.setText("🎮 手柄断开");
        } else {
            VrController.stop();
            b.setText("🎮 手柄连接(3DoF 按键+姿态)");
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        loadVideos();
        updateStatus();
        bindGlassCard();
        refreshHistory();
        refreshPermBar();
    }

    private void loadVideos() {
        if (checkSelfPermission(Manifest.permission.READ_MEDIA_VIDEO)
                != PackageManager.PERMISSION_GRANTED) { applyFilter(); return; }
        mPaths.clear(); mNames.clear(); mDurs.clear();
        Cursor c = null;
        try {
            c = getContentResolver().query(
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                    new String[]{
                            MediaStore.Video.Media._ID,
                            MediaStore.Video.Media.DISPLAY_NAME,
                            MediaStore.Video.Media.DATA,
                            MediaStore.Video.Media.DURATION},
                    null, null,
                    MediaStore.Video.Media.DATE_ADDED + " DESC");
            while (c != null && c.moveToNext()) {
                mNames.add(c.getString(1));
                mPaths.add(c.getString(2));
                mDurs.add((int) c.getLong(3));
            }
        } catch (Exception e) {
            Toast.makeText(this, "媒体库读取失败: " + e, Toast.LENGTH_LONG).show();
        } finally {
            if (c != null) c.close();
        }
        applyFilter();
    }

    /** P1-9: 文件名包含过滤 → mShown */
    private void applyFilter() {
        String q = mSearch.getText() != null ? mSearch.getText().toString().trim() : "";
        q = q.toLowerCase();
        mShown.clear();
        for (int i = 0; i < mPaths.size(); i++) {
            if (q.length() == 0 || mNames.get(i).toLowerCase().contains(q)) mShown.add(i);
        }
        if (mList.getAdapter() != null) ((ArrayAdapter) mList.getAdapter()).notifyDataSetChanged();
    }

    /* ---- P1-10: 继续观看(最近 5 条置顶) ---- */

    private void refreshHistory() {
        mHistBox.removeAllViews();
        String[][] h = PlayHistory.latest(this, 5);
        if (h.length == 0) {
            TextView t = new TextView(this);
            t.setText("暂无播放记录(播放后自动记录断点)");
            t.setTextSize(12);
            t.setAlpha(0.5f);
            t.setPadding(0, 6, 0, 6);
            mHistBox.addView(t);
            return;
        }
        for (int i = 0; i < h.length; i++) {
            final String path = h[i][0];
            final String title = h[i][1];
            long pos = 0, dur = 0;
            try { pos = Long.parseLong(h[i][2]); } catch (Throwable ignored) { }
            try { dur = Long.parseLong(h[i][3]); } catch (Throwable ignored) { }
            String stateTxt = (dur > 0 && pos >= dur - 3000) ? "已看完"
                    : "看到 " + fmtMs(pos);
            Button b = new Button(this);
            b.setText("▶ " + title + "\n" + stateTxt + (dur > 0 ? " / " + fmtMs(dur) : ""));
            b.setTextSize(13);
            b.setAllCaps(false);
            b.setPadding(8, 4, 8, 4);
            b.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { playPath(path, title); }
            });
            mHistBox.addView(b);
        }
    }

    private static String fmtMs(long ms) {
        return String.format("%d:%02d", ms / 60000, (ms / 1000) % 60);
    }

    /** 直接播放单条(历史/搜索共用;同样写 sLastPaths 供桌面「巨幕」Dock 复用) */
    private void playPath(String p, String t) {
        sLastPaths = new String[]{p};
        sLastTitles = new String[]{t};
        Intent it = new Intent(this, GlassPlayActivity.class);
        it.putExtra("paths", sLastPaths);
        it.putExtra("titles", sLastTitles);
        startActivity(it);
    }

    /** 播放区间 [from..to](长按后续接) */
    private void playRange(int from, int to) {
        launch(new int[]{from});
    }

    /** 桌面「巨幕」Dock 复用:最近一次手机端选中的播放清单(P2 接入点) */
    public static volatile String[] sLastPaths, sLastTitles;

    /* ---- C2: 手机源输入件(docs/00 §2: 音量键=确认, 触屏双指=回正记参考) ---- */

    @Override
    public boolean dispatchKeyEvent(android.view.KeyEvent e) {
        // POINTER_SRC=2 时音量键作为「确认」消费(前台拦截;后台手机在口袋时此路不通,
        // 触屏轻点是兜底确认 —— docs/00 §2 双确认通道)
        if (VrController.POINTER_SRC == 2 && e.getAction() == android.view.KeyEvent.ACTION_DOWN
                && (e.getKeyCode() == android.view.KeyEvent.KEYCODE_VOLUME_DOWN
                || e.getKeyCode() == android.view.KeyEvent.KEYCODE_VOLUME_UP)) {
            GlassService.notifyPhoneConfirm(this);
            return true;   // 消费, 不动音量
        }
        return super.dispatchKeyEvent(e);
    }

    @Override
    public boolean dispatchTouchEvent(android.view.MotionEvent e) {
        // 双指同时按下 = 手机源回正记参考
        if (e.getActionMasked() == android.view.MotionEvent.ACTION_POINTER_DOWN
                && e.getPointerCount() >= 2
                && VrController.POINTER_SRC == 2) {
            GlassService.notifyPhoneRecenter(this);
        }
        return super.dispatchTouchEvent(e);
    }

    private void launch(int[] idx) {
        ArrayList<String> p = new ArrayList<>(), n = new ArrayList<>();
        ArrayList<Integer> d = new ArrayList<>();
        for (int i : idx) {
            if (i >= 0 && i < mPaths.size()) { p.add(mPaths.get(i)); n.add(mNames.get(i)); d.add(mDurs.get(i)); }
        }
        if (p.isEmpty()) return;
        sLastPaths = p.toArray(new String[0]);
        sLastTitles = n.toArray(new String[0]);
        Intent it = new Intent(this, GlassPlayActivity.class);
        it.putExtra("paths", sLastPaths);
        it.putExtra("titles", sLastTitles);
        startActivity(it);
    }

    private Display findGlassDisplay() {
        for (Display dp : mDm.getDisplays()) {
            if (dp.getDisplayId() == Display.DEFAULT_DISPLAY) continue;
            String nm = dp.getName();
            if (nm == null) continue;
            String u = nm.toUpperCase();
            if (u.contains("HUAWEI") || u.contains("AV03") || u.contains("CV10")) return dp;
        }
        return null;
    }

    /** 技术状态明细(收纳在眼镜 tab 折叠区;DES-02 §2) */
    private void updateStatus() {
        StringBuilder sb = new StringBuilder();
        Display g = findGlassDisplay();
        sb.append(g != null ? "✔ 眼镜屏已连接" : "✘ 未检测到眼镜(插入 VR Glass)");
        sb.append("\n");
        for (Display dp : mDm.getDisplays()) {
            android.util.DisplayMetrics dm = new android.util.DisplayMetrics();
            dp.getRealMetrics(dm);
            sb.append(String.format("  [%d] %s  %dx%d @%.0fHz rot=%d%s\n",
                    dp.getDisplayId(), dp.getName(), dm.widthPixels, dm.heightPixels,
                    dp.getRefreshRate(), dp.getRotation(),
                    dp.getDisplayId() == Display.DEFAULT_DISPLAY ? " (手机)" : ""));
        }
        mStatus.setText(sb.toString());
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] p, int[] g) {
        super.onRequestPermissionsResult(req, p, g);
        if (req == REQ_MEDIA) {
            refreshPermBar();
            boolean granted = g != null && g.length > 0
                    && g[0] == PackageManager.PERMISSION_GRANTED;
            if (granted) loadVideos();
            else Toast.makeText(this, "未授权媒体库:影院列表不可用,链接播放不受影响",
                    Toast.LENGTH_LONG).show();
        }
        // REQ_BLE / REQ_NOTIF: 结果不阻塞,由对应页面自查
    }
}
