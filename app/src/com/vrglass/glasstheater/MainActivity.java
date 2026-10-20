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
 * DEV-UIR(DES-03 §8): IA 重构 3 tab(影院/设备/设置) + 全局环境条 + 空态三则。
 * - nav 4→3(手柄 tab 撤销,vrctrl 迁入设备 tab 手柄区;nav_glass id 保留仅 label 改「设备」);
 * - 环境条 bindAmbient() 只读状态机(findGlassDisplay/currentMode/isUsbGranted/hasImuDevice/
 *   VrController.isConnected/getBattery),由 bindGlassCard() 末尾驱动,零新增事件源;
 * - 空态:权限卡 / list_empty 空库卡 / 无历史整节隐藏;
 * - 红线:GlassService 协议面(sPlaying/sDeskMode/reconcile)只读不写;DES-01 进场链路语义零改动
 *   (引导卡仍走 pickMode → enable3dDesk/disable3dDesk,4s 稳定窗提示语义不变);
 * - 原 6 个工具入口删除,收纳诊断与工具中心(其中 ble_scan 随 V3 前哨退役整类删除)。
 * 既有回调逻辑零改动,仅按 DES-03 §5.1 替换文案字面量与 §4.3 选中态样式。
 */
public class MainActivity extends Activity {
    private static final int REQ_MEDIA = 1;
    private static final int REQ_BLE = 2;
    private static final int REQ_NOTIF = 3;

    private DisplayManager mDm;
    private ViewFlipper mFlipper;
    private final TextView[] mNavs = new TextView[3];
    private final android.widget.ImageView[] mNavIcons = new android.widget.ImageView[3];
    private TextView mStatus;
    /** DEV-POLISH(任务3a): 状态卡容器(四行结构化后为 LinearLayout,保留 glass_card id) */
    private View mGlassCard;
    // 状态卡四行值 TextView(DES-03 §4.3 P1: label/value 双列,值侧语义色)
    private TextView mGlassValGlass, mGlassValSub, mGlassValUsb, mGlassValMode, mGlassValPad;
    private EditText mUrl;
    private EditText mSearch;
    private ListView mList;
    /* P-VRLAUNCH: 应用页(Tab3)控件 */
    private android.widget.GridLayout mAppsGrid;
    private TextView mAppsEmpty;
    private android.widget.ProgressBar mAppsLoading;
    private LinearLayout mPermBar;
    private LinearLayout mHistBox;
    private Button mModeStd, mModeVr;
    private CheckBox mRemember;
    private LinearLayout mUsbRow;
    private View mTechStatus;      // 技术明细折叠容器(status TextView)
    private Button mScreenToggle;  // FIX-01③: 关闭/重新点亮眼镜画面(软关闭)
    private Button mPoseFollow;    // 姿态跟随开关(转头画面随头动 / 冻结视角)
    // DEV-UIR: 全局环境条(DES-03 第二部分)
    private View mDotGlass, mDotPad;
    private TextView mAmbientGlass, mAmbientPad;

    /* ---- V3-PAD(DES-05 §2): 设备 tab 手柄选择器(四类型单选卡) ----
     * 类型状态在 ConfigStore(ctrl_ 域)+服务端 cmd 绑定;本页零新增静态可变字段。 ---- */
    private static final String[] CTRL_KEYS = {
            ConfigStore.CTRL_T1, ConfigStore.CTRL_T2, ConfigStore.CTRL_T3, ConfigStore.CTRL_T4};
    private static final String[] CTRL_NAMES = {"3DoF 手柄", "6DoF 手柄", "模拟 · 触摸", "模拟 · 指针"};
    private final View[] mCtrlRows = new View[4];
    private final TextView[] mCtrlTitles = new TextView[4];
    private final TextView[] mCtrlSubs = new TextView[4];
    private Button mVrCtrlBtn;

    private final ArrayList<String> mPaths = new ArrayList<>();
    private final ArrayList<String> mNames = new ArrayList<>();
    private final ArrayList<Integer> mDurs = new ArrayList<>();
    /** 过滤后显示的 master 下标(P1-9) */
    private final ArrayList<Integer> mShown = new ArrayList<>();

    private boolean mMediaPermAsked;   // P0-7: 本次进程内只自动申请一次

    /** C2(VER-02 §2.6): DisplayListener 提为字段供 onDestroy 注销(此前匿名注册,Activity 每次重建泄漏一个) */
    private final DisplayManager.DisplayListener mDispListener =
            new DisplayManager.DisplayListener() {
                @Override public void onDisplayAdded(int id) { updateStatus(); bindGlassCard(); }
                @Override public void onDisplayRemoved(int id) { updateStatus(); bindGlassCard(); }
                @Override public void onDisplayChanged(int id) { updateStatus(); bindGlassCard(); }
            };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        mDm = (DisplayManager) getSystemService(DISPLAY_SERVICE);
        GlassService.start(this);
        mFlipper = (ViewFlipper) findViewById(R.id.flipper);
        mStatus = (TextView) findViewById(R.id.status);
        mGlassCard = findViewById(R.id.glass_card);
        // DEV-POLISH(任务3a): 绑定状态卡四行值 TextView(容器 id 不变)
        mGlassValGlass = (TextView) findViewById(R.id.glass_val_glass);
        mGlassValSub = (TextView) findViewById(R.id.glass_val_sub);
        mGlassValUsb = (TextView) findViewById(R.id.glass_val_usb);
        mGlassValMode = (TextView) findViewById(R.id.glass_val_mode);
        mGlassValPad = (TextView) findViewById(R.id.glass_val_pad);
        mUrl = (EditText) findViewById(R.id.url);
        mSearch = (EditText) findViewById(R.id.search);
        mList = (ListView) findViewById(R.id.list);
        mPermBar = (LinearLayout) findViewById(R.id.perm_bar);
        mHistBox = (LinearLayout) findViewById(R.id.hist_box);
        mModeStd = (Button) findViewById(R.id.mode_std);
        mModeVr = (Button) findViewById(R.id.mode_vr);
        mRemember = (CheckBox) findViewById(R.id.mode_remember);
        mUsbRow = (LinearLayout) findViewById(R.id.usb_row);
        mDotGlass = findViewById(R.id.dot_glass);
        mDotPad = findViewById(R.id.dot_pad);
        mAmbientGlass = (TextView) findViewById(R.id.ambient_glass);
        mAmbientPad = (TextView) findViewById(R.id.ambient_pad);
        // DEV-UIR: 空库卡(DES-03 空态总表;FrameLayout 内叠放,setEmptyView 两行)
        mList.setEmptyView(findViewById(R.id.list_empty));

        // DEV-POLISH(任务3b, DES-03 §4.2 P1): 片库行改自定义 item_media_row
        // (主行 GT.Body/副行 GT.Caption 单行 ellipsize,行高 height_list_row)
        ArrayAdapter<String> ad = new ArrayAdapter<String>(
                this, R.layout.item_media_row, R.id.media_title) {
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
                TextView t1 = (TextView) v.findViewById(R.id.media_title);
                TextView t2 = (TextView) v.findViewById(R.id.media_sub);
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
        // DEV-UIR(DES-03 §9): 6 个散落工具入口删除,收纳诊断与工具中心;设置页新增唯一入口。
        findViewById(R.id.diag).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                startActivity(new Intent(MainActivity.this, DiagnosticsActivity.class));
            }
        });
        findViewById(R.id.vrctrl).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                // V3-PAD §2.2: T1=连接/断开(原语义);T3/T4=打开手柄面板(Secondary 层级)
                if (isVirtualCtrl()) openCtrlPad(); else toggleVrCtrl();
            }
        });
        bindCtrlSelector();   // V3-PAD §2: 四类型单选卡绑定(持久化+cmd 下发+文案切换)
        findViewById(R.id.pad_test_entry).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                // DES-05 §5: 手柄测试入口(参数化三分区,默认落当前类型分区)
                startActivity(new Intent(MainActivity.this, ControllerTestActivity.class));
            }
        });
        findViewById(R.id.mirror).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                startActivity(new Intent(MainActivity.this, MirrorActivity.class));
            }
        });
        findViewById(R.id.perm).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                startActivity(new Intent(MainActivity.this, PermActivity.class));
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
        // FIX-01③: 眼镜画面软开关(引导卡下方独立一行,cmd 总线;DP Alt Mode 无公开断开 API)
        mScreenToggle = (Button) findViewById(R.id.btn_screen_toggle);
        mScreenToggle.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { toggleScreen(); }
        });

        /* 姿态跟随开关：开=转头画面随头动(连续渲染)；关=视角冻结在当前姿态(省电)。
         * 关掉**不是回正** —— 相机停在原地，继续转头画面纹丝不动，这才是"不能转头"。
         * 状态持久化在 ModePrefs，Presentation 因插拔/模式切换重建后仍生效。 */
        mPoseFollow = (Button) findViewById(R.id.btn_pose_follow);
        mPoseFollow.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                boolean on = !ModePrefs.poseFollow(MainActivity.this);
                GlassService.setPoseFollow(MainActivity.this, on);
                refreshPoseFollow();
                Toast.makeText(MainActivity.this,
                        on ? "姿态跟随: 开（转头时画面随头动）"
                           : "姿态跟随: 关（视角冻结，继续转头画面不动）",
                        Toast.LENGTH_SHORT).show();
            }
        });

        // 折叠区: 技术明细(DES-03 §4.4:页内折叠区保留设备 tab;箭头字符删除,展开/收起即状态反馈)
        findViewById(R.id.tech_toggle).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                boolean show = mStatus.getVisibility() != View.VISIBLE;
                mStatus.setVisibility(show ? View.VISIBLE : View.GONE);
                if (show) updateStatus();
                ((Button) v).setText("技术明细");
            }
        });

        // DEV-UIR: 底部导航 3 格(§4.1;图标 + 文字,tintNav 统一染色)
        // mNavs 绑 label TextView(染色对象),监听挂在整个 cell 容器上(§4.1「label/icon 持新 id」)
        mNavs[0] = (TextView) findViewById(R.id.nav_label_cinema);
        mNavs[1] = (TextView) findViewById(R.id.nav_label_glass);
        mNavs[2] = (TextView) findViewById(R.id.nav_label_set);
        mNavIcons[0] = (android.widget.ImageView) findViewById(R.id.nav_icon_cinema);
        mNavIcons[1] = (android.widget.ImageView) findViewById(R.id.nav_icon_glass);
        mNavIcons[2] = (android.widget.ImageView) findViewById(R.id.nav_icon_set);
        View navCinema = findViewById(R.id.nav_cinema);
        navCinema.setOnClickListener(new View.OnClickListener() {
            /* P-VRLAUNCH: 第一格图标/文字已改为「应用」, 指向新增的 Tab3。
             * 影院页仍是 flipper 的 child 0(代码与布局全保留), 只是不再从导航进入;
             * 需临时回到影院时: switchTab(0), 或调试入口 --es open cinema 自行加。 */
            @Override public void onClick(View v) { switchTab(3); }
        });
        View navGlass = findViewById(R.id.nav_glass);
        navGlass.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { switchTab(1); }
        });
        View navSet = findViewById(R.id.nav_set);
        navSet.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { switchTab(2); }
        });
        // DEV-UIR: 环境条点按 → 设备 tab(DES-03 第二部分)
        findViewById(R.id.ambient_bar).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { switchTab(1); }
        });
        initTabs();   // 启动落影院 tab:不弹权限窗,只显示权限条(DES-01 §3.2 定稿流)

        // P0-7: 启动不再立即申请媒体权限(原 :128-131 移除);切进影院 tab 时申请
        GlassDisplay.addListener(this, mDispListener);   // C2: 字段注册,onDestroy 注销(ARCH-1① 单点注册)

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

    /* ---- P0-1: tab 切换(DEV-UIR: 3 tab + tintNav 图标/文字统一染色,§4.1) ---- */

    private static final int NAV_ACTIVE = 0xFFFF9D3F;     // gt_accent
    private static final int NAV_INACTIVE = 0xFF8E8E93;   // gt_text_tertiary

    private void tintNav(int active) {
        for (int k = 0; k < mNavs.length; k++) {
            mNavs[k].setTextColor(k == active ? NAV_ACTIVE : NAV_INACTIVE);
            mNavIcons[k].setImageTintList(
                    android.content.res.ColorStateList.valueOf(
                            k == active ? NAV_ACTIVE : NAV_INACTIVE));
        }
    }

    private void initTabs() {
        /* P-VRLAUNCH: 启动落到应用页(Tab3), 但导航高亮仍用第 0 格
         * (第 0 格现在就是「应用」入口)。影院页保留为 child 0, 不再是首屏。 */
        mFlipper.setDisplayedChild(3);
        tintNav(0);
        refreshApps();
    }

    /*!
     * P-VRLAUNCH: Tab 索引与导航格索引不再一一对应。
     *
     * flipper 的 child: 0=影院(保留, 不再从导航进入) 1=设备 2=设置 3=应用
     * 导航格(3 格):    0=应用 1=设备 2=设置
     *
     * 故此处把 flipper 下标映射到导航格下标, tintNav 只接受 0..2,
     * 否则 mNavs[3] 会数组越界。
     */
    private void switchTab(int i) {
        mFlipper.setDisplayedChild(i);
        tintNav(navIndexForPage(i));
        if (i == 0 && !mMediaPermAsked) ensureMediaPerm();   // P0-7: 首次主动进影院 tab
        if (i == 1) bindGlassCard();
        if (i == 3) refreshApps();                           // 每次进应用页重扫
    }

    /** flipper 页下标 → 导航格下标(见 switchTab 注释) */
    private static int navIndexForPage(int page) {
        if (page == 1) return 1;   // 设备
        if (page == 2) return 2;   // 设置
        return 0;                  // 应用(Tab3) 与 影院(Tab0) 都归第 0 格
    }

    /* ═══════════════ P-VRLAUNCH: 应用页(Tab3) ═══════════════ */

    /** 应用页的一行数据。vr=true 表示只声明了 oculus VR category 的侧载 XR 应用。 */
    private static final class AppRow {
        String label;
        String pkg;
        boolean vr;
        android.graphics.drawable.Drawable icon;
    }

    /** 全量扫描结果;搜索过滤基于它做子集,避免每次输入都重新查 PackageManager。 */
    private final java.util.List<AppRow> mAllApps = new java.util.ArrayList<AppRow>();
    private String mAppsQuery = "";

    /**
     * 扫描并填充应用列表。
     *
     * 两路来源, 各自覆盖一类应用:
     *  - CATEGORY_LAUNCHER  : 常规应用(桌面也看得到的那些)
     *  - com.oculus.intent.category.VR : 侧载 XR 应用(Wolvic / Open Saber)。
     *    这类**没有** CATEGORY_LAUNCHER, 所以系统桌面不生成图标, 只能在这里进。
     *
     * 能不能看见取决于 manifest <queries> 的两个 <intent> 声明(Android 11+
     * package visibility); 少一个会静默少一半条目, 不会报错。
     */
    private void refreshApps() {
        if (mAppsGrid == null) {
            mAppsGrid = (android.widget.GridLayout) findViewById(R.id.apps_grid);
            mAppsEmpty = (TextView) findViewById(R.id.apps_empty);
            mAppsLoading = (android.widget.ProgressBar) findViewById(R.id.apps_loading);
            if (mAppsGrid == null) return;   // 布局未含应用页(旧壳兼容)

            EditText se = (EditText) findViewById(R.id.apps_search);
            if (se != null) {
                se.addTextChangedListener(new android.text.TextWatcher() {
                    @Override public void beforeTextChanged(CharSequence c, int a, int b, int d) { }
                    @Override public void onTextChanged(CharSequence c, int a, int b, int d) { }
                    @Override public void afterTextChanged(android.text.Editable e) {
                        mAppsQuery = e == null ? "" : e.toString().trim().toLowerCase();
                        renderApps();
                    }
                });
            }
            /* 注意: 布局里 apps_refresh 是 TextView(不再是 Button), 见 activity_main.xml
             * 内注释 —— 收成细条以给列表让出高度。这里用 View 接, 不关心具体类型。 */
            View rf = findViewById(R.id.apps_refresh);
            if (rf != null) {
                rf.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) { scanApps(); }
                });
            }
        }
        scanApps();
    }

    /** 真正去 PackageManager 扫一遍, 结果存 mAllApps 后交给 renderApps 过滤渲染。 */
    private void scanApps() {
        if (mAppsLoading != null) mAppsLoading.setVisibility(View.VISIBLE);
        mAllApps.clear();

        final android.content.pm.PackageManager pm = getPackageManager();

        // 先收集 VR 包名, 便于给普通路的结果打 VR 标
        java.util.HashSet<String> vrPkgs = new java.util.HashSet<String>();
        try {
            Intent q = new Intent(Intent.ACTION_MAIN);
            q.addCategory("com.oculus.intent.category.VR");
            java.util.List<android.content.pm.ResolveInfo> rl = pm.queryIntentActivities(q, 0);
            if (rl != null) for (android.content.pm.ResolveInfo r : rl) {
                if (r != null && r.activityInfo != null && r.activityInfo.packageName != null)
                    vrPkgs.add(r.activityInfo.packageName);
            }
        } catch (Throwable ignored) { }

        java.util.HashSet<String> seen = new java.util.HashSet<String>();
        try {
            Intent q = new Intent(Intent.ACTION_MAIN);
            q.addCategory(Intent.CATEGORY_LAUNCHER);
            java.util.List<android.content.pm.ResolveInfo> rl = pm.queryIntentActivities(q, 0);
            if (rl != null) for (android.content.pm.ResolveInfo r : rl) {
                if (r == null || r.activityInfo == null) continue;
                String pkg = r.activityInfo.packageName;
                if (pkg == null || getPackageName().equals(pkg)) continue;
                if (!seen.add(pkg)) continue;
                AppRow row = new AppRow();
                row.pkg = pkg;
                row.vr = vrPkgs.contains(pkg);
                try {
                    CharSequence lb = r.loadLabel(pm);
                    row.label = lb != null ? lb.toString() : pkg;
                } catch (Throwable t) { row.label = pkg; }
                try { row.icon = r.loadIcon(pm); } catch (Throwable ignored) { }
                mAllApps.add(row);
            }
        } catch (Throwable ignored) { }

        // 补上只在 VR category 出现的应用
        for (String pkg : vrPkgs) {
            if (getPackageName().equals(pkg)) continue;
            if (!seen.add(pkg)) continue;
            AppRow row = new AppRow();
            row.pkg = pkg;
            row.vr = true;
            row.label = pkg;
            try {
                android.content.pm.ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
                row.label = pm.getApplicationLabel(ai).toString();
                row.icon = pm.getApplicationIcon(ai);
            } catch (Throwable ignored) { }
            mAllApps.add(row);
        }

        java.util.Collections.sort(mAllApps, new java.util.Comparator<AppRow>() {
            @Override public int compare(AppRow a, AppRow b) {
                if (a.vr != b.vr) return a.vr ? -1 : 1;   // VR 应用排前面
                return a.label.compareToIgnoreCase(b.label);
            }
        });

        android.util.Log.i("MainActivity", "应用页: 共 " + mAllApps.size()
                + " 项(VR " + vrPkgs.size() + ")");
        if (mAppsLoading != null) mAppsLoading.setVisibility(View.GONE);
        renderApps();
    }

    /** 按 mAppsQuery 过滤 mAllApps 并刷新 adapter。 */
    private void renderApps() {
        if (mAppsGrid == null) return;
        final java.util.List<AppRow> shown = new java.util.ArrayList<AppRow>();
        for (AppRow r : mAllApps) {
            if (mAppsQuery.length() == 0
                    || r.label.toLowerCase().contains(mAppsQuery)
                    || r.pkg.toLowerCase().contains(mAppsQuery)) {
                shown.add(r);
            }
        }
        if (mAppsEmpty != null) {
            mAppsEmpty.setText(mAppsQuery.length() == 0
                    ? "未发现可启动的应用" : "没有匹配「" + mAppsQuery + "」的应用");
        }
        TextView cnt = (TextView) findViewById(R.id.apps_count);
        if (cnt != null) {
            int vrN = 0;
            for (AppRow r : shown) if (r.vr) vrN++;
            cnt.setText(shown.size() == mAllApps.size()
                    ? ("共 " + shown.size() + " 项 · VR " + vrN)
                    : ("筛出 " + shown.size() + " / " + mAllApps.size() + " 项"));
        }

        /* 手工填 GridLayout: 2 列, 每格 item_app_cell(图标在上/名称在下)。
         * 不用 ListView/Adapter —— 网格不需要回收(一屏几十项, 一次建完开销可忽略),
         * 且能精确控制 columnWeight 与单元格间距。 */
        mAppsGrid.removeAllViews();
        int gapPx = Math.round(4 * getResources().getDisplayMetrics().density);
        int gridW = mAppsGrid.getWidth();
        if (gridW <= 0) {   // 首帧尚未布局: 退化为屏幕宽 - 页面左右 padding
            gridW = getResources().getDisplayMetrics().widthPixels
                    - Math.round(32 * getResources().getDisplayMetrics().density);
        }
        for (AppRow r : shown) {
            View cell = getLayoutInflater().inflate(R.layout.item_app_cell, mAppsGrid, false);
            TextView name = (TextView) cell.findViewById(R.id.apps_row_name);
            TextView badge = (TextView) cell.findViewById(R.id.apps_row_badge);
            android.widget.ImageView icon = (android.widget.ImageView) cell.findViewById(R.id.apps_row_icon);
            if (name != null) name.setText(r.label);
            if (badge != null) badge.setVisibility(r.vr ? View.VISIBLE : View.GONE);
            if (icon != null) icon.setImageDrawable(r.icon);
            final AppRow fr = r;
            cell.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { launchApp(fr.pkg, fr.label); }
            });
            /* 固定像素宽度, 不用 columnWeight:
             * weight 在 ScrollView 内会让 GridLayout 反复重测(宽度依赖不可知),
             * 实测表现为行高逐行累加 —— 第 1 行 144px, 到最后一行涨到 4000+px,
             * 整页被撑爆。改为按容器宽算固定 cellW, 2 列 + 4dp 间距。 */
            int cellW = (gridW - gapPx * 3) / 2;
            android.widget.GridLayout.LayoutParams lp =
                    new android.widget.GridLayout.LayoutParams();
            lp.width = cellW;
            lp.height = android.view.ViewGroup.LayoutParams.WRAP_CONTENT;
            lp.setMargins(gapPx, gapPx, gapPx, gapPx);
            mAppsGrid.addView(cell, lp);
        }
        if (mAppsEmpty != null) {
            mAppsEmpty.setVisibility(shown.isEmpty() ? View.VISIBLE : View.GONE);
        }
    }

    /** 启动一个应用; 走 LauncherApps.launchIntent 以覆盖只声明 VR category 的侧载应用。 */
    private void launchApp(String pkg, String label) {
        Intent go = LauncherApps.launchIntent(this, pkg);
        if (go == null) {
            android.util.Log.w("MainActivity", "无可启动入口: " + pkg);
            android.widget.Toast.makeText(this, "无法启动 " + label,
                    android.widget.Toast.LENGTH_SHORT).show();
            return;
        }
        go.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            startActivity(go);
            android.util.Log.i("MainActivity", "启动 " + pkg + " -> " + go);
        } catch (Throwable t) {
            android.util.Log.w("MainActivity", "启动失败 " + pkg + " " + t);
            android.widget.Toast.makeText(this, "启动失败: " + t,
                    android.widget.Toast.LENGTH_SHORT).show();
        }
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

    /** FIX-01③: 眼镜画面软开关——关闭=撤我方 Presentation(屏回系统态自然休眠);
     *  点亮=按 ModePrefs 记住的模式恢复(2D 待机/3D 桌面)。状态持久化在 ModePrefs,
     *  服务经 cmd 总线执行,MainActivity 不写 GlassService 协议面(兼容性红线 2)。 */
    private void toggleScreen() {
        boolean on = ModePrefs.screenOff(this);   // 当前已关 → 本次点亮
        // UI 侧先落盘: cmd 经主线程串行,服务 onStartCommand 晚于本方法返回,
        // 按钮文案/环境条须立即反映新态(服务端幂等重写同值,防御其他入口)
        ModePrefs.setScreenOff(this, !on);
        GlassService.setScreenOn(this, on);
        Toast.makeText(this, on ? "正在重新点亮眼镜画面…"
                                : "已关闭眼镜画面(设备页可重新点亮)",
                Toast.LENGTH_SHORT).show();
        refreshScreenToggle();
        bindAmbient();
    }

    /** FIX-01③: 按钮二态文案(关闭后按钮变「重新点亮眼镜画面」) */
    private void refreshScreenToggle() {
        if (mScreenToggle == null) return;
        mScreenToggle.setText(ModePrefs.screenOff(this)
                ? "重新点亮眼镜画面" : "关闭眼镜画面");
    }

    /** 姿态跟随按钮二态文案（与 ModePrefs 单一数据源，不另存内存态） */
    private void refreshPoseFollow() {
        if (mPoseFollow == null) return;
        mPoseFollow.setText(ModePrefs.poseFollow(this)
                ? "姿态跟随 · 开" : "姿态跟随 · 关");
    }

    private void refreshGuideCard() {
        // DEV-UIR(§5.1): 去符号前缀;(§4.3 P1)选中态 = 琥珀 16% 底 + 描边,未选中 = Secondary
        int saved = ModePrefs.mode(this);
        mModeStd.setText("标准模式 · 2D 巨幕（推荐）");
        mModeVr.setText("VR 模式 · 3D 桌面");
        mModeStd.setBackgroundResource(saved == 0
                ? R.drawable.btn_mode_active : R.drawable.btn_secondary);
        mModeStd.setTextColor(saved == 0 ? NAV_ACTIVE : 0xFFFFFFFF);
        mModeVr.setBackgroundResource(saved == 1
                ? R.drawable.btn_mode_active : R.drawable.btn_secondary);
        mModeVr.setTextColor(saved == 1 ? NAV_ACTIVE : 0xFFFFFFFF);
        mRemember.setChecked(ModePrefs.remembered(this));
        boolean needUsb = GlassService.hasImuDevice(this) && !GlassService.isUsbGranted(this);
        mUsbRow.setVisibility(saved == 1 && needUsb ? View.VISIBLE : View.GONE);
        refreshScreenToggle();   // FIX-01③: 按钮二态随同一只读数据源刷新
        refreshPoseFollow();     // 姿态跟随二态同源刷新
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

    /* ---- P0-2: 眼镜状态卡(四行;DEV-UIR §5.1 灰阶文案,彩色只留语义) ---- */

    /** DEV-POLISH(任务3a): 值侧语义色快捷(gt_* token 取色) */
    private void setVal(TextView v, String s, int colorRes) {
        v.setText(s);
        v.setTextColor(getColor(colorRes));
    }

    private void bindGlassCard() {
        if (mGlassCard == null) return;
        // DEV-POLISH(任务3a, DES-03 §4.3 P1): 四行结构化——label/value 双列,值侧按语义染色
        // (连接=primary/授权=success|danger/未接=tertiary);副行=型号 分辨率 刷新率 GT.Caption。
        Display g = findGlassDisplay();
        if (g != null) {
            android.util.DisplayMetrics dm = new android.util.DisplayMetrics();
            g.getRealMetrics(dm);
            setVal(mGlassValGlass, "已连接", R.color.gt_text_primary);
            mGlassValSub.setText(g.getName() + " " + dm.widthPixels + "x" + dm.heightPixels
                    + " @" + String.format("%.0f", g.getRefreshRate()) + "Hz");
            mGlassValSub.setVisibility(View.VISIBLE);
        } else {
            setVal(mGlassValGlass, "未检测到眼镜", R.color.gt_text_tertiary);
            mGlassValSub.setVisibility(View.GONE);
        }
        if (!GlassService.hasImuDevice(this)) {
            setVal(mGlassValUsb, "—", R.color.gt_text_tertiary);
        } else if (GlassService.isUsbGranted(this)) {
            setVal(mGlassValUsb, "已授权", R.color.gt_success);
        } else {
            setVal(mGlassValUsb, "未授权", R.color.gt_danger);
        }
        setVal(mGlassValMode, GlassService.currentMode(), R.color.gt_text_primary);
        if (VrController.isConnected()) {
            int b = VrController.getBattery();
            setVal(mGlassValPad, b >= 0 ? "已连接 " + b + "%" : "已连接", R.color.gt_success);
        } else {
            setVal(mGlassValPad, "未连接", R.color.gt_text_tertiary);
        }
        refreshGuideCard();
        bindAmbient();      // DEV-UIR: 环境条随同一只读数据源刷新,零新增事件源
        refreshPadState();  // DEV-UIR(§4.4 P1): 手柄状态行
    }

    /**
     * DEV-UIR(第二部分·环境条): 三态圆点状态机——数据源全部只读(兼容性红线 2)。
     * dot_off 未连接 / dot_on 已连接(非 VR ∥ USB 已授权) / dot_warn 已连接+VR+待授权。
     */
    private void bindAmbient() {
        if (mDotGlass == null) return;
        Display g = findGlassDisplay();
        boolean vr = GlassService.currentMode().startsWith("VR");
        if (g == null) {
            mDotGlass.setBackgroundResource(R.drawable.dot_off);
            mAmbientGlass.setText("眼镜未连接");
        } else if (ModePrefs.screenOff(this)) {   // FIX-01③: 软关闭=dot_off(眼镜画面已关闭)
            mDotGlass.setBackgroundResource(R.drawable.dot_off);
            mAmbientGlass.setText("眼镜画面已关闭");
        } else if (vr && GlassService.hasImuDevice(this) && !GlassService.isUsbGranted(this)) {
            mDotGlass.setBackgroundResource(R.drawable.dot_warn);
            mAmbientGlass.setText("眼镜 USB 待授权");
        } else {
            mDotGlass.setBackgroundResource(R.drawable.dot_on);
            mAmbientGlass.setText("眼镜已连接 · " + (vr ? "VR 模式" : "标准模式"));
        }
        if (VrController.isConnected()) {
            int b = VrController.getBattery();
            mDotPad.setBackgroundResource(R.drawable.dot_on);
            mAmbientPad.setText(b >= 0 ? "手柄 " + b + "%" : "手柄已连接");
        } else {
            mDotPad.setBackgroundResource(R.drawable.dot_off);
            mAmbientPad.setText("手柄未连接");
        }
    }

    /** DEV-UIR(§4.4 P1): 手柄状态行(pad_state)——V3-PAD 起随类型分文案并带动选择器刷新 */
    private void refreshPadState() {
        TextView pad = (TextView) findViewById(R.id.pad_state);
        if (pad != null) {
            String cur = ConfigStore.getCtrlType(this);
            boolean ble = VrController.isConnected();
            if (!ConfigStore.CTRL_T1.equals(cur)) {
                // §2.2: 切模拟不断 BLE——真柄在线但未使用时可见提示(GT.Caption 灰,不打扰)
                pad.setText(ble ? "真柄在线但未使用 · 模拟手柄生效中" : "模拟手柄 · 无需连接");
            } else if (VrController.isConnected()) {
                int b = VrController.getBattery();
                pad.setText(b >= 0 ? "已连接 · 电量 " + b + "%" : "已连接");
            } else {
                pad.setText("未连接 · 唤醒后自动重连");
            }
        }
        refreshPadSelector();   // V3-PAD §2: 选中态/副行/动作钮同源刷新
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
        if (mVrOn) {
            VrController.start(this, new VrController.Listener() {
                @Override public void onButton(int bit, boolean down) { }
                @Override public void onPose(float[] quat) { }
                @Override public void onState(String s) {
                    Toast.makeText(MainActivity.this, "手柄: " + s, Toast.LENGTH_SHORT).show();
                }
                @Override public void onTouch(int x, int y, boolean c) { }
            });
        } else {
            VrController.stop();
        }
        refreshPadState();   // V3-PAD: 按钮文案/状态行统一由选择器刷新(单一来源)
    }

    /* ---- V3-PAD(DES-05 §2): 手柄选择器(四类型单选卡+类型化动作钮) ---- */

    /** 当前是否模拟手柄类型(T3/T4) */
    private boolean isVirtualCtrl() {
        return !ConfigStore.CTRL_T1.equals(ConfigStore.getCtrlType(this));
    }

    /** 绑定四类型单选行(点击即生效:落盘+cmd 下发+UI 刷新;6DoF 灰显不可点) */
    private void bindCtrlSelector() {
        int[] rows = {R.id.ctrl_row_t1, R.id.ctrl_row_t2, R.id.ctrl_row_t3, R.id.ctrl_row_t4};
        int[] titles = {R.id.ctrl_title_t1, R.id.ctrl_title_t2, R.id.ctrl_title_t3, R.id.ctrl_title_t4};
        int[] subs = {R.id.ctrl_sub_t1, R.id.ctrl_sub_t2, R.id.ctrl_sub_t3, R.id.ctrl_sub_t4};
        for (int i = 0; i < 4; i++) {
            mCtrlRows[i] = findViewById(rows[i]);
            mCtrlTitles[i] = (TextView) findViewById(titles[i]);
            mCtrlSubs[i] = (TextView) findViewById(subs[i]);
        }
        mVrCtrlBtn = (Button) findViewById(R.id.vrctrl);
        mCtrlRows[0].setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { selectCtrlType(ConfigStore.CTRL_T1); }
        });
        // T2 6DoF: 占位不可选(DES-05 §1.1,不落盘不绑定)
        mCtrlRows[2].setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { selectCtrlType(ConfigStore.CTRL_T3); }
        });
        mCtrlRows[3].setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { selectCtrlType(ConfigStore.CTRL_T4); }
        });
    }

    /** 单选即生效:持久化(重启记忆)+cmd ctrltype 服务绑定+状态即时刷新(§2.2) */
    private void selectCtrlType(String t) {
        ConfigStore.putCtrlType(this, t);
        GlassService.notifyCtrlType(this);
        Toast.makeText(this, "手柄 → " + ConfigStore.ctrlTypeName(t), Toast.LENGTH_SHORT).show();
        refreshPadState();
    }

    /** 打开手柄面板(双模式,T3/T4 同页;manifest 横屏锁定) */
    private void openCtrlPad() {
        Intent it = new Intent(this, CtrlPadActivity.class);
        it.putExtra("mode", ConfigStore.getCtrlType(this));
        startActivity(it);
    }

    /** 选择器选中态/副行/动作钮刷新(DES-03 §4.3 token;数据源全部只读) */
    private void refreshPadSelector() {
        if (mCtrlRows[0] == null) return;
        String cur = ConfigStore.getCtrlType(this);
        boolean ble = VrController.isConnected();
        for (int i = 0; i < 4; i++) {
            boolean sel = CTRL_KEYS[i].equals(cur);
            mCtrlRows[i].setBackgroundResource(
                    sel ? R.drawable.btn_mode_active : android.R.color.transparent);
            mCtrlTitles[i].setTextColor(getColor(sel ? R.color.gt_accent
                    : (i == 1 ? R.color.gt_text_tertiary : R.color.gt_text_primary)));
            mCtrlSubs[i].setTextColor(getColor(R.color.gt_text_tertiary));
        }
        // 副行动态段
        int b = VrController.getBattery();
        mCtrlSubs[0].setText((ble ? "已连接" + (b >= 0 ? " · 电量 " + b + "%" : "")
                + " · " + (VrController.getPointerSrc() == 1 ? "触摸板" : "指向")
                : "未连接 · 唤醒即自动重连"));
        mCtrlSubs[1].setText("即将支持");
        String liveT3 = ConfigStore.CTRL_T3.equals(cur) ? " · 生效中" : "";
        String liveT4 = ConfigStore.CTRL_T4.equals(cur) ? " · 生效中" : "";
        mCtrlSubs[2].setText("手机屏当触摸板 · 无需连接" + liveT3);
        mCtrlSubs[3].setText("手机陀螺仪当指向柄 · 无需连接" + liveT4);
        // 动作钮:层级随类型(T1 Primary 琥珀;T3/T4 Secondary)
        if (ConfigStore.CTRL_T1.equals(cur)) {
            mVrCtrlBtn.setBackgroundResource(R.drawable.btn_primary);
            mVrCtrlBtn.setTextColor(getColor(R.color.gt_on_accent));
            mVrCtrlBtn.setText(mVrOn ? "断开手柄" : "连接手柄");
        } else {
            mVrCtrlBtn.setBackgroundResource(R.drawable.btn_secondary);
            mVrCtrlBtn.setTextColor(getColor(R.color.gt_text_primary));
            mVrCtrlBtn.setText("打开手柄面板");
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        // DEV-DESK2D(F9 辅通道): 眼镜端「手机投眼镜」请求,前台发现即直达镜像页(DES-04 §6.2;
        // 读清标志,后台场景由 heads-up 通知兜底)
        if (GlassService.consumeMirrorRequest()) {
            startActivity(new Intent(this, MirrorActivity.class));
        }
        loadVideos();
        updateStatus();
        bindGlassCard();
        refreshHistory();
        refreshPermBar();
    }

    /* 扩展名白名单已收进 MediaFilters(全仓单一判据源), 本类不再持有副本。 */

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
                    MediaFilters.SELECTION, MediaFilters.selectionArgs(),
                    MediaStore.Video.Media.DATE_ADDED + " DESC");
            while (c != null && c.moveToNext()) {
                String p = c.getString(2);
                if (!MediaFilters.isVideoPath(p)) continue;   // 扩展名白名单(判据源: MediaFilters)
                // REV-CLEAN P1-1: 逆向/分析产物路径硬过滤(Java 侧双保险, 与 SQL 同判据源)。
                // 扩展名白名单挡不住 apk_work/rev/*.mp4(它们就是 .mp4) → 必须有这一道。
                if (MediaFilters.isExcludedPath(p)) continue;
                mNames.add(c.getString(1));
                mPaths.add(p);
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
            // DEV-UIR(空态三则): 无播放记录整节隐藏(连标题),留白即空态
            findViewById(R.id.hist_title).setVisibility(View.GONE);
            return;
        }
        findViewById(R.id.hist_title).setVisibility(View.VISIBLE);
        for (int i = 0; i < h.length; i++) {
            final String path = h[i][0];
            final String title = h[i][1];
            long pos = 0, dur = 0;
            try { pos = Long.parseLong(h[i][2]); } catch (Throwable ignored) { }
            try { dur = Long.parseLong(h[i][3]); } catch (Throwable ignored) { }
            String stateTxt = (dur > 0 && pos >= dur - 3000) ? "已看完"
                    : "看到 " + fmtMs(pos);
            // DEV-POLISH(任务3b, DES-03 §4.2 P1): 历史行自定义两行结构(item_history_row:
            // 标题 GT.Body/副行 GT.Caption,底 bg_card),替换原 Button "标题\n状态" 快捷
            View row = getLayoutInflater().inflate(R.layout.item_history_row, mHistBox, false);
            ((TextView) row.findViewById(R.id.hist_row_title)).setText(title);
            ((TextView) row.findViewById(R.id.hist_row_sub)).setText(
                    stateTxt + (dur > 0 ? " / " + fmtMs(dur) : ""));
            row.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { playPath(path, title); }
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            if (i > 0) lp.topMargin = 8;
            mHistBox.addView(row, lp);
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
        if (VrController.getPointerSrc() == 2 && e.getAction() == android.view.KeyEvent.ACTION_DOWN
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
                && VrController.getPointerSrc() == 2) {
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

    /** ARCH-1①: 识别规则唯一权威实现收进 GlassDisplay(本文件原第二份副本已删) */
    private Display findGlassDisplay() {
        return GlassDisplay.find(mDm);
    }

    /** 技术状态明细(收纳在眼镜 tab 折叠区;DES-02 §2) */
    private void updateStatus() {
        StringBuilder sb = new StringBuilder();
        Display g = findGlassDisplay();
        sb.append(g != null ? "已连接：眼镜屏" : "未检测到眼镜屏");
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

    @Override
    protected void onDestroy() {
        GlassDisplay.removeListener(mDispListener);   // C2(VER-02 §2.6 C5): 修复重建泄漏(ARCH-1① 单点注销)
        super.onDestroy();
    }
}
