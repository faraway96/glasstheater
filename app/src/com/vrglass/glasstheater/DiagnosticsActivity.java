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
        // ---- DEV-DISTORT: 畸变预校正(与 cmd 总线/broadcast 同源 LensWarp 静态宿主) ----
        mStDistort = (android.widget.TextView) findViewById(R.id.distort_state);
        findViewById(R.id.distort_toggle).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                LensWarp.setEnabled(!LensWarp.enabled());
                refreshDistortCaption();
                toast("畸变预校正 " + (LensWarp.enabled() ? "开" : "关") + " " + LensWarp.state());
            }
        });
        findViewById(R.id.distort_grid).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                LensWarp.setGrid(!LensWarp.grid());
                refreshDistortCaption();
                toast("畸变网格 " + (LensWarp.grid() ? "开(上=原始 下=校正)" : "关"));
            }
        });
        findViewById(R.id.distort_reset).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                LensWarp.resetFactory();
                refreshDistortCaption();
                toast("畸变参数: 出厂值 " + LensWarp.state());
            }
        });
        refreshDistortCaption();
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

    private android.widget.TextView mStPred, mStSink, mStDistort;

    /** DEV-DISTORT: 畸变状态行回显(进页/每次点按刷新)。 */
    private void refreshDistortCaption() {
        if (mStDistort != null) mStDistort.setText(LensWarp.state() + " · 点按切换开/关");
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
        findViewById(R.id.tune_reset).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                VrGlRenderer.setFovYOverride(-1f);
                VrGlRenderer.setWallZ(4.5f);
                GlassService.applyWallZ(DiagnosticsActivity.this);
                StandbyView.CONTENT_SCALE = 0.72f;
                ConfigStore.journalContentScale(0.72f);
                fov.setProgress(23);
                wall.setProgress(5);
                cs.setProgress(11);
                fovSt.setText(fovLabel());
                wallSt.setText(wallLabel());
                csSt.setText(csLabel());
                toast("已恢复默认: FOV 78° · 4.5m · 内容 0.72");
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
