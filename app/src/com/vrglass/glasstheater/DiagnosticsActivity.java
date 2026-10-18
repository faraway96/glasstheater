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
        bind(R.id.diag_testcard, TestCardActivity.class);
        bind(R.id.diag_imu,      ImuTestActivity.class);
        bind(R.id.diag_standby,  StandbyPreviewActivity.class);
        bind(R.id.diag_deskprev, DeskPreviewActivity.class);
        bind(R.id.diag_ctltest,  ControllerTestActivity.class);
        bind(R.id.diag_ble,      BleScanActivity.class);
        // FIX-01④: 指针链路诊断(非页面,点按即向 GlassService 发 deskdiag dump 到 logcat)
        findViewById(R.id.diag_deskdiag).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                GlassService.deskDiag(DiagnosticsActivity.this);
                android.widget.Toast.makeText(DiagnosticsActivity.this,
                        "已发 deskdiag,logcat 过滤 deskdiag 查看", android.widget.Toast.LENGTH_LONG).show();
            }
        });
        // DEV-VD: 应用上镜自检 A 段(测试卡链路;眼镜+Shizuku 在线时 ①建屏→②收帧→④合成全链自证)
        findViewById(R.id.diag_vdtest).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                GlassService.vdTest(DiagnosticsActivity.this);
                android.widget.Toast.makeText(DiagnosticsActivity.this,
                        "自检发起: 眼镜应显示测试卡,Home 短按退出;logcat 过滤 VdSession",
                        android.widget.Toast.LENGTH_LONG).show();
            }
        });
        // DEV-VD3: 真实应用画面检查 B 段(系统设置上镜,5s 帧判定,结果 toast+状态行)
        findViewById(R.id.diag_vdappcheck).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                GlassService.vdAppCheck(DiagnosticsActivity.this);
                android.widget.Toast.makeText(DiagnosticsActivity.this,
                        "应用画面检查发起: 系统设置上镜,5s 内自动判定",
                        android.widget.Toast.LENGTH_LONG).show();
            }
        });
        // ---- DEV-KNOB: 调参 A/B 旋钮(ImuReader 静态旋钮全局生效,含眼镜端桌面/播放链) ----
        mStPred = (android.widget.TextView) findViewById(R.id.knob_predict_state);
        mStSink = (android.widget.TextView) findViewById(R.id.knob_sink_state);
        refreshKnobCaptions();
        bindTuneCard();
        findViewById(R.id.knob_predict).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                // 开↔关切换: 关→恢复最近一次非 0 设定;开→归零(与旧版逐位一致)
                ImuReader.setPredictMs(ImuReader.predictMs() > 0 ? 0 : ImuReader.predictLast());
                refreshKnobCaptions();
                toast("头动外推 " + (ImuReader.predictMs() > 0 ? "开 " : "关 ")
                        + ImuReader.knobState());
            }
        });
        findViewById(R.id.knob_sink).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                ImuReader.setSinkIntervalMs(ImuReader.sinkIntervalMs() <= 5 ? 10 : 5);
                refreshKnobCaptions();
                toast("姿态推送 " + ImuReader.knobState());
            }
        });
        findViewById(R.id.knob_framesnap).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                android.util.Log.i("GlassService", "framesnap(诊断页) " + VrGlRenderer.statFrameSplit());
                toast("帧计时已 dump: logcat 过滤 framesnap");
            }
        });
        /* ★ 2026-10-18 阶段一收敛：本页原「畸变预校正 / 镜上对照网格 / 色散」三行
         *   属于 LensWarp 那一代，已随 LensWarp 一并删除，**不重绑到 Cv10**。
         *   Cv10 是已验证的原厂算法，保持干净的固定参数；调试它请用 adb：
         *     CV10D_ON / CV10D_OFF / CV10D_GRID --ei mode 0|1|2
         *     CV10D_STRENGTH --ef s / CV10D_OVERSCAN --ef k
         *   本页只留 ATW（它不是光学参数，是时序补偿，仍属实验性开关）。 */
        // ATW 异步时间扭曲开关: FBO 两段式重投影(实验性, 默认关)
        mStAtw = (android.widget.TextView) findViewById(R.id.distort_atw_state);
        findViewById(R.id.distort_atw).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                VrGlRenderer.setAtw(VrGlRenderer.atw() == 0 ? 1 : 0);
                refreshAtwCaption();
                toast("ATW 异步时间扭曲 " + (VrGlRenderer.atw() == 1 ? "开" : "关")
                        + " (需重启眼镜画面生效)");
            }
        });
        refreshAtwCaption();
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

    private android.widget.TextView mStPred, mStSink, mStAtw;   // mStDistort/mStDispersion 随 LensWarp 删除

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


    private void refreshAtwCaption() {
        if (mStAtw != null) mStAtw.setText(
                "FBO 两段式重投影 · 当前 " + (VrGlRenderer.atw() == 1 ? "开" : "关(默认)"));
    }

    /** 旋钮行副标题回显当前值(进页/每次点按刷新) */
    private void refreshKnobCaptions() {
        if (mStPred != null) mStPred.setText("当前: "
                + (ImuReader.predictMs() > 0 ? "开 " + ImuReader.predictMs() + "ms" : "关")
                + " · 点按切换开/关");
        if (mStSink != null) mStSink.setText("当前: "
                + (1000 / ImuReader.sinkIntervalMs()) + "Hz("
                + ImuReader.sinkIntervalMs() + "ms) · 点按切换");
    }

    /* ---- DES-VR01(P3 迭代五/五追加): 眼镜画面调优滑块——FOV 55-78 拖动即时生效(静态旋钮逐帧读),
     *  巨幕距离 2.0-6.0(0.5 步进)松手下发(applywallz→在屏 Presentation+命中代理);
     *  2D 内容大小 0.50-1.00(0.02 步进)拖动即时生效+松手落盘(ConfigStore 留痕);
     *  恢复默认=FOV 78 + 距离 4.5 + 内容 0.72。FOV/距离/内容三钮相互解耦。 ---- */
    private void bindTuneCard() {
        final android.widget.SeekBar fov = (android.widget.SeekBar) findViewById(R.id.tune_fov);
        final android.widget.SeekBar wall = (android.widget.SeekBar) findViewById(R.id.tune_wall);
        final android.widget.SeekBar cs = (android.widget.SeekBar) findViewById(R.id.tune_cs);
        final android.widget.TextView fovSt = (android.widget.TextView) findViewById(R.id.tune_fov_state);
        final android.widget.TextView wallSt = (android.widget.TextView) findViewById(R.id.tune_wall_state);
        final android.widget.TextView csSt = (android.widget.TextView) findViewById(R.id.tune_cs_state);
        fov.setProgress((int) (fovCur() - 55f));
        wall.setProgress((int) ((VrGlRenderer.wallZ() - 2f) * 2f));
        cs.setProgress((int) ((StandbyView.CONTENT_SCALE - 0.5f) / 0.02f + 0.5f));
        fovSt.setText(fovLabel());
        wallSt.setText(wallLabel());
        csSt.setText(csLabel());
        fov.setOnSeekBarChangeListener(new android.widget.SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(android.widget.SeekBar sb, int p, boolean fromUser) {
                VrGlRenderer.setFovYOverride(55f + p);
                fovSt.setText(fovLabel());
            }
            @Override public void onStartTrackingTouch(android.widget.SeekBar sb) { }
            @Override public void onStopTrackingTouch(android.widget.SeekBar sb) { }
        });
        wall.setOnSeekBarChangeListener(new android.widget.SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(android.widget.SeekBar sb, int p, boolean fromUser) {
                wallSt.setText(wallLabel());
            }
            @Override public void onStartTrackingTouch(android.widget.SeekBar sb) { }
            @Override public void onStopTrackingTouch(android.widget.SeekBar sb) {
                VrGlRenderer.setWallZ(2f + sb.getProgress() * 0.5f);
                GlassService.applyWallZ(DiagnosticsActivity.this);   // 下发在屏 Presentation+命中代理
                wallSt.setText(wallLabel());
            }
        });
        cs.setOnSeekBarChangeListener(new android.widget.SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(android.widget.SeekBar sb, int p, boolean fromUser) {
                StandbyView.CONTENT_SCALE = 0.5f + p * 0.02f;   // 拖动即时生效(静态旋钮, 2D 帧重绘读)
                csSt.setText(csLabel());
            }
            @Override public void onStartTrackingTouch(android.widget.SeekBar sb) { }
            @Override public void onStopTrackingTouch(android.widget.SeekBar sb) {
                ConfigStore.journalContentScale(StandbyView.CONTENT_SCALE);   // 松手落盘留痕
            }
        });
        // 瞳距 IPD: 硬件定死 63mm, 开=固定 0.063(不可调值), 关=零视差(眼镜硬件既定事实 §一.3)
        final android.widget.TextView ipdSt = (android.widget.TextView) findViewById(R.id.tune_ipd_state);
        ipdSt.setText(ipdLabel());
        findViewById(R.id.tune_ipd).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                VrGlRenderer.setIpd(VrGlRenderer.ipd() > 0f ? 0f : 0.063f);
                ipdSt.setText(ipdLabel());
                toast(VrGlRenderer.ipd() > 0f ? "瞳距立体视差: 开(63mm)" : "瞳距立体视差: 关");
            }
        });
        findViewById(R.id.tune_reset).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                VrGlRenderer.setFovYOverride(-1f);
                VrGlRenderer.setWallZ(4.5f);
                VrGlRenderer.setIpd(0f);
                GlassService.applyWallZ(DiagnosticsActivity.this);
                StandbyView.CONTENT_SCALE = 0.72f;
                ConfigStore.journalContentScale(0.72f);
                fov.setProgress(23);
                wall.setProgress(5);
                cs.setProgress(11);
                fovSt.setText(fovLabel());
                wallSt.setText(wallLabel());
                csSt.setText(csLabel());
                ipdSt.setText(ipdLabel());
                toast("已恢复默认: FOV 78° · 4.5m · 内容 0.72 · IPD 关");
            }
        });
    }

    private float fovCur() {
        float o = VrGlRenderer.fovYOverride();
        return o > 0f ? o : 78f;
    }

    private String fovLabel() {
        float o = VrGlRenderer.fovYOverride();
        return "视场角 FOV: " + fovCur() + "°" + (o > 0f ? "" : "(默认)");
    }

    private String csLabel() {
        return "2D 桌面内容大小: " + String.valueOf(StandbyView.CONTENT_SCALE)
                + (Math.abs(StandbyView.CONTENT_SCALE - 0.72f) < 0.001f ? "(默认)" : "");
    }

    private String wallLabel() {
        float z = VrGlRenderer.wallZ();
        return "巨幕距离: " + z + "m" + (Math.abs(z - 4.5f) < 0.01f ? "(默认)" : "");
    }

    private String ipdLabel() {
        float i = VrGlRenderer.ipd();
        return i > 0f ? "开 · 固定 63mm 瞳距 · 点按切换"
                : "关(默认) · 固定 63mm 瞳距 · 点按切换";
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
