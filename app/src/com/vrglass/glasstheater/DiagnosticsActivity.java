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
