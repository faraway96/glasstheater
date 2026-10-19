package com.vrglass.glasstheater;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.view.View;

/** DES-03a: 诊断与工具中心——6 个工具页统一入口(§9)。纯静态行,零业务逻辑。 */
public class DiagnosticsActivity extends Activity {
    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        setContentView(R.layout.activity_diagnostics);
        bindXrEnv();   // DES-09 批次 A: XR 运行环境只读自检(进页即查)
        bind(R.id.diag_imu,      ImuTestActivity.class);
        bind(R.id.diag_standby,  StandbyPreviewActivity.class);
        bind(R.id.diag_deskprev, DeskPreviewActivity.class);
        bind(R.id.diag_ctltest,  ControllerTestActivity.class);
        /* ★ 2026-10-19 收敛：本页删四行入口
         *   · diag_ble      → BleScanActivity（"V3 前哨"，手柄协议已实现，扫描器过期）
         *   · diag_deskdiag → deskdiag dump（三项已被「手柄测试」页覆盖，第四项是常量）
         *   · diag_vdtest   → VD 测试卡自证（链路取证用，非产品功能）
         *   · diag_vdappcheck → VD 应用画面检查（同上）
         *   全部连同其广播口一起删，不保留别名。底层能力（VdSession/VrController/
         *   ImuReader）都在，需要取证时走 perfdump 或直接看 logcat。 */
        bindTuneCard();
        /* ★ 2026-10-18 阶段一收敛：本页原「畸变预校正 / 镜上对照网格 / 色散」三行
         *   属于 LensWarp 那一代，已随 LensWarp 一并删除，**不重绑到 Cv10**。
         *   Cv10 是已验证的原厂算法，保持干净的固定参数；调试它请用 adb：
         *     CV10D_ON / CV10D_OFF / CV10D_GRID --ei mode 0|1|2
         *     CV10D_STRENGTH --ef s / CV10D_OVERSCAN --ef k
         *   2026-10-18 追加：ATW 开关也已删除（理由见 VrGlRenderer 里的说明）。
         *   2026-10-18 追加：整张「调参 A/B」卡片（头动外推 / 姿态推送频率 / 帧计时快照）
         *   已删除 —— 三项的结论都已定档（外推 8ms、推送 200Hz），留着只是让人以为
         *   这些是可以调的参数。现在它们是常量。 */
        // ---- DES-07 §7.2/§7.3(P2): XR 状态卡 1 行(点按=xrstate 取证 dump 到 logcat) ----
        final android.widget.TextView stXr =
                (android.widget.TextView) findViewById(R.id.diag_xrstate_text);
        if (stXr != null) stXr.setText(GlassService.xrStateLine(this) + " · 点按取证");
        findViewById(R.id.diag_xrstate).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                GlassService.xrEvent(DiagnosticsActivity.this, "xrstate");
                toast("XR 状态已 dump: logcat 过滤 XrSession");
            }
        });
    }

    /* ==================== DES-09 批次 A: XR 运行环境只读自检 ====================
     * 本批**零写入**(写面属批次 B, 未获批准): 只发 `cmd appops get` 等纯读命令。
     * 刷新时机(设计稿 §2.4): 进页 onCreate 一次 + 点状态行手动重查 + 离开超 30s 返回补查;
     * **不**照抄 PermActivity 的 3s 轮询(本检查要 spawn shell 进程, 轮询是浪费)。
     * 全链 try/catch(Throwable) 兜底, 失败只改文案, 不影响本页其它卡片。
     * ========================================================================= */
    private static final long XRENV_RECHECK_AFTER_MS = 30000L;

    private android.widget.TextView mXrsL1, mXrsL2, mXrsDetail, mXrsGuide, mXrsFixCap;
    private android.view.View mXrsConfirm, mXrsGuideBtns, mXrsNote;
    private boolean mXrsBusy;            // 幂等: 防并发重入
    private boolean mXrsExpanded;        // 展开区状态
    private long mXrsLeftAt;             // 上次离开时刻(0=未离开)

    private void bindXrEnv() {
        mXrsL1 = (android.widget.TextView) findViewById(R.id.diag_xrenv_l1);
        mXrsL2 = (android.widget.TextView) findViewById(R.id.diag_xrenv_l2);
        mXrsDetail = (android.widget.TextView) findViewById(R.id.diag_xrenv_detail);
        mXrsGuide = (android.widget.TextView) findViewById(R.id.diag_xrenv_guide);
        mXrsFixCap = (android.widget.TextView) findViewById(R.id.diag_xrenv_fix_cap);
        mXrsConfirm = findViewById(R.id.diag_xrenv_confirm);
        mXrsGuideBtns = findViewById(R.id.diag_xrenv_guide_btns);
        mXrsNote = findViewById(R.id.diag_xrenv_note);
        // 批次 A 诚实标注: 本批不执行写入(批次 B 开放后此两行删除即可)
        if (mXrsFixCap != null) mXrsFixCap.setText("只读自检 · 本批不执行改动 · 点按看技术明细");
        if (mXrsNote != null) {
            ((android.widget.TextView) mXrsNote).setText(
                    "补齐执行将在后续批次开放；本页当前只读取状态，不改动任何设置。");
        }

        // 状态行: 点按 = 手动重新自检
        findViewById(R.id.diag_xrenv_state).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { xrEnvCheck(false); }
        });
        // 补齐行: 批次 A 只展开/收起技术明细(不发任何写命令)
        findViewById(R.id.diag_xrenv_fix).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                mXrsExpanded = !mXrsExpanded;
                if (mXrsConfirm != null) {
                    mXrsConfirm.setVisibility(mXrsExpanded ? View.VISIBLE : View.GONE);
                }
            }
        });
        // 白话引导动作(仅页面跳转, 零写入)
        findViewById(R.id.diag_xrenv_goto_shizuku).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { xrEnvOpenShizuku(); }
        });
        findViewById(R.id.diag_xrenv_goto_perm).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                try { startActivity(new Intent(DiagnosticsActivity.this, PermActivity.class)); }
                catch (Throwable t) { toast("打开授权管理页失败"); }
            }
        });
        xrEnvCheck(false);
    }

    /**
     * 后台线程跑只读自检 → 回主线程刷 L1/L2/L3。
     * @param silent true=静默刷新(不显示「检查中…」, 用于 >30s 返回补查)
     */
    private void xrEnvCheck(final boolean silent) {
        if (mXrsBusy) return;                     // 幂等: 已在检查中
        mXrsBusy = true;
        if (!silent && mXrsL1 != null) xrEnvPaintL1("检查中…", R.color.gt_text_secondary);
        new Thread(new Runnable() { @Override public void run() {
            final XrEnvFix.Result r;
            try {
                r = XrEnvFix.check(DiagnosticsActivity.this);
            } catch (Throwable t) {
                // 任意异常: 不崩溃、不阻塞, 只回一个失败态
                XrEnvFix.log("check 异常: " + t);
                runOnUiThread(new Runnable() { @Override public void run() {
                    mXrsBusy = false;
                    xrEnvPaintL1("无法检查", R.color.gt_text_tertiary);
                }});
                return;
            }
            runOnUiThread(new Runnable() { @Override public void run() {
                mXrsBusy = false;
                if (isFinishing()) return;
                xrEnvPaint(r);
            }});
        }}, "xrenv-check").start();
    }

    private void xrEnvPaint(XrEnvFix.Result r) {
        try {
            boolean ready = r.channelState == XrEnvFix.CH_READY;
            if (!ready) {
                // 通道未就绪: fail-closed, L1=无法检查 + 白话引导(零术语)
                xrEnvPaintL1("无法检查", R.color.gt_text_tertiary);
                if (mXrsL2 != null) mXrsL2.setText(r.channelState == XrEnvFix.CH_NOT_RUNNING
                        ? "需要先开启免操作通道" : "请在授权页允许 GlassTheater");
                if (mXrsGuide != null) {
                    mXrsGuide.setText(r.guide);
                    mXrsGuide.setVisibility(View.VISIBLE);
                }
                if (mXrsGuideBtns != null) {
                    mXrsGuideBtns.setVisibility(View.VISIBLE);
                    // 只露与该态匹配的那一个动作钮
                    findViewById(R.id.diag_xrenv_goto_shizuku).setVisibility(
                            r.channelState == XrEnvFix.CH_NOT_RUNNING ? View.VISIBLE : View.GONE);
                    findViewById(R.id.diag_xrenv_goto_perm).setVisibility(
                            r.channelState == XrEnvFix.CH_NOT_GRANTED ? View.VISIBLE : View.GONE);
                }
                if (mXrsDetail != null) mXrsDetail.setText("（通道未就绪，未读取运行环境）");
                return;
            }
            XrEnvParse.Summary s = r.summary;
            if (s == null) {
                xrEnvPaintL1("无法检查", R.color.gt_text_tertiary);
                return;
            }
            xrEnvPaintL1(s.l1, s.allOk ? R.color.gt_success : R.color.gt_warning);
            if (mXrsL2 != null) mXrsL2.setText(s.l2);
            if (mXrsGuide != null) mXrsGuide.setVisibility(View.GONE);
            if (mXrsGuideBtns != null) mXrsGuideBtns.setVisibility(View.GONE);
            if (mXrsDetail != null) mXrsDetail.setText(s.l3);
        } catch (Throwable t) {
            XrEnvFix.log("paint 异常: " + t);
            xrEnvPaintL1("无法检查", R.color.gt_text_tertiary);
        }
    }

    private void xrEnvPaintL1(String text, int colorRes) {
        if (mXrsL1 == null) return;
        try {
            mXrsL1.setText(text);
            mXrsL1.setTextColor(getResources().getColor(colorRes));
        } catch (Throwable t) {
            mXrsL1.setText(text);
        }
    }

    /** 跳 Shizuku 应用(PermActivity.openShizukuApp 同款形态); 仅跳转, 零写入 */
    private void xrEnvOpenShizuku() {
        try {
            Intent li = getPackageManager()
                    .getLaunchIntentForPackage("moe.shizuku.privileged.api");
            if (li != null) startActivity(li);
            else toast("跳转失败,请手动打开免操作通道应用一次");
        } catch (Throwable t) {
            toast("跳转失败,请手动打开免操作通道应用一次");
        }
    }

    @Override protected void onResume() {
        super.onResume();
        // 设计稿 §2.4: 不自动重查; 仅当曾离开超过 30s 时补查一次
        if (mXrsLeftAt > 0
                && System.currentTimeMillis() - mXrsLeftAt > XRENV_RECHECK_AFTER_MS) {
            mXrsLeftAt = 0;
            xrEnvCheck(true);
        }
    }

    @Override protected void onPause() {
        mXrsLeftAt = System.currentTimeMillis();
        super.onPause();
    }


    /* ---- DES-VR01: 眼镜画面调优滑块（视距统一旋钮）。
     *   2026-10-19: FOV 滑块已删（fovY 是常量 47.5°，从未被读）；
     *   现只有一个滑块同时映射 SCENE_Z(米) 与 CONTENT_SCALE(2D 内容占比)。
     *   恢复默认 = 距离 3.0m + 内容 0.60。 ---- */
    private void bindTuneCard() {
        /* ★ 场景距离(视距)统一旋钮：一个滑块同时映射 3D 场景距离(SCENE_Z 米)与
         *   2D 待机内容占比(CONTENT_SCALE 比例)。两套数学不能硬合并(透视 vs 正交满幅)，
         *   但感知上合并成一个「视距」：值越大 = 内容越近越大。
         *   映射(滑块 p 0..25, t=p/25)：
         *     SCENE_Z        = 6.0 - 4.0*t   (t=0 远 6.0m, t=1 近 2.0m)
         *     CONTENT_SCALE  = 0.2 + 0.5333*t  (t=0 远 0.20, t=1 近 1.00)
         *   默认档以 SCENE_Z=3.0 为唯一锚 → t=0.75 → CONTENT_SCALE=0.6。
         *   ★ 2026-10-19（用户定案）：2D 内容现在居中贴在 3D 巨幕上、四周露出星空背景，
         *     默认 **0.6**（能看完整 + 留出环境）。下限由 0.5 降到 0.2——内容贴到巨幕后
         *     四周是背景而不是黑边，不再需要"最小 0.5"来防止黑边过大。 */
        final android.widget.SeekBar cs = (android.widget.SeekBar) findViewById(R.id.tune_cs);
        final android.widget.TextView csSt = (android.widget.TextView) findViewById(R.id.tune_cs_state);
        cs.setProgress((int) Math.round(sceneZToT(VrGlRenderer.sceneZ()) * 25f));
        csSt.setText(csLabel());
        cs.setOnSeekBarChangeListener(new android.widget.SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(android.widget.SeekBar sb, int p, boolean fromUser) {
                float t = p / 25f;
                VrGlRenderer.setSceneZ(6.0f - 4.0f * t);              // 静态旋钮, 渲染 loop 每帧读
                StandbyView.CONTENT_SCALE = 0.2f + (0.8f * 2f / 3f) * t;   // t=0.75 → 0.6
                csSt.setText(csLabel());
            }
            @Override public void onStartTrackingTouch(android.widget.SeekBar sb) { }
            @Override public void onStopTrackingTouch(android.widget.SeekBar sb) {
                ConfigStore.journalSceneZ(VrGlRenderer.sceneZ());
                ConfigStore.journalContentScale(StandbyView.CONTENT_SCALE);
            }
        });
        findViewById(R.id.tune_reset).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                VrGlRenderer.setSceneZ(3.0f);
                StandbyView.CONTENT_SCALE = 0.6f;     // 2026-10-19 默认（居中+留背景）
                ConfigStore.journalSceneZ(3.0f);
                ConfigStore.journalContentScale(0.6f);
                cs.setProgress((int) Math.round(sceneZToT(3.0f) * 25f));
                csSt.setText(csLabel());
                toast("已恢复默认: 场景距离 3.0m");
            }
        });
        bindDistortSwitch();
        bindIpdSwitch();
    }

    /* ---- 立体视差(IPD 瞳距)开关 ----
     * 默认**开**（0.063m = 63mm 硬件实测值）。
     *
     * 为什么这不是"又一个可有可无的开关"：IPD=0 时左右眼相机位置相同，
     * 渲染出的两张图**逐像素完全一致**，大脑拿不到任何水平视差，只能把巨幕
     * 解释成一块贴在两三米外的平面板——那是「2D 画面贴在 3D 空间里」，不是 3D。
     * 开启后墙在 3.0m 处左右眼相差约 40.5px，这才是深度感的来源。
     *
     * 关掉保留为**对照手段**：真机上 A/B 核对有无重影/斜视感（视差方向反了）、
     * 以及边缘畸变配准是否仍一致。与畸变开关同一性质——回退/对照，不是正常形态。 */
    private void bindIpdSwitch() {
        final android.widget.TextView st = (android.widget.TextView) findViewById(R.id.tune_ipd_state);
        if (st != null) st.setText(ipdLabel());
        findViewById(R.id.tune_ipd).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                float m = VrGlRenderer.ipd() > 0f ? 0f : 0.063f;
                VrGlRenderer.setIpd(m);
                ConfigStore.journalIpd(m);
                if (st != null) st.setText(ipdLabel());
                toast(m > 0f ? "立体视差: 开(63mm, 双眼有深度)"
                             : "立体视差: 关(两眼同图, 等于平面板)");
            }
        });
    }

    private String ipdLabel() {
        return VrGlRenderer.ipd() > 0f
                ? "开(默认) · 瞳距 63mm · 点按切换"
                : "关 · 两眼画面相同(无深度) · 点按切换";
    }

    /** SCENE_Z(米) → 滑块 t(0..1), 与 setSceneZ 的映射互为反函数。 */
    private static float sceneZToT(float z) {
        return (6.0f - z) / 4.0f;
    }

    /* ---- 原厂畸变预校正开关（Cv10Pipeline）----
     * 默认开。关掉是**回退/对照**手段，不是另一种正常形态：
     *   开 = 每眼正方 FBO → 32×32 畸变网格 → 越界画黑（原厂圆形视野）
     *   关 = 左右半屏直画，无预校正（透过镜片看会外鼓）
     * 与 VdDiagReceiver 的 CV10D_ON/OFF 广播同源，都是写同一个静态量。 */
    private void bindDistortSwitch() {
        final android.widget.TextView st = (android.widget.TextView) findViewById(R.id.dist_cv10_state);
        if (st != null) st.setText(cv10Label());
        findViewById(R.id.dist_cv10).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                int on = VrGlRenderer.cv10Distort() == 0 ? 1 : 0;
                VrGlRenderer.setCv10Distort(on);
                if (st != null) st.setText(cv10Label());
                toast(on != 0 ? "原厂畸变: 开(圆形视野+桶形预校正)" : "原厂畸变: 关(直出, 无预校正)");
            }
        });
    }

    private String cv10Label() {
        return VrGlRenderer.cv10Distort() != 0
                ? "开(默认) · 圆形视野+桶形预校正 · 点按切换"
                : "关 · 直出画面无预校正 · 点按切换";
    }

    /* fovCur/fovLabel/wallLabel/ipdLabel 已随对应控件删除（2026-10-18 收敛）。
     * 它们的消费者只有那三个滑块，滑块没了就是死代码。 */

    /** 视距：值越大 = 场景越近。SCENE_Z 2.0(近)–6.0(远)，默认 3.0m。 */
    private String csLabel() {
        float z = VrGlRenderer.sceneZ();
        return "视距: " + String.format("%.2f", z) + "m(默认 3.0)"
                + (Math.abs(z - 3.0f) < 0.001f ? "" : " · 已改");
    }

    private void toast(String s) {
        android.widget.Toast.makeText(this, s, android.widget.Toast.LENGTH_SHORT).show();
    }
    private void bind(int id, final Class<?> target) {
        findViewById(id).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                startActivity(new Intent(DiagnosticsActivity.this, target));
            }
        });
    }
}
