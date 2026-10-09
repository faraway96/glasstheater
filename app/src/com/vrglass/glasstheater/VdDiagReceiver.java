package com.vrglass.glasstheater;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * DEV-VD2: 应用上镜诊断触发器(exported;仅白名单动作、无参、幂等)。
 * 动机: 本服务 exported=false,ROM 禁 shell 直启;折叠屏机上 UI 自动化会与用户
 * 外屏操作互相干扰(实测),补一个受控出口——adb broadcast 一条即可触发自检/回收,
 * 免 UI 完成开发自测与问题复现。安全面(VER-02 §2.7): 动作白名单+无参数+只建
 * 探针屏(无应用启动/无注入),风险可控;生产可按构建裁剪。
 */
public class VdDiagReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context c, Intent i) {
        String a = i != null ? i.getAction() : null;
        if ("com.vrglass.glasstheater.VD_TEST".equals(a)) {
            android.util.Log.i("VdDiag", "broadcast: vdtest 自检触发");
            GlassService.vdTest(c);
        } else if ("com.vrglass.glasstheater.VD_APPCHECK".equals(a)) {
            android.util.Log.i("VdDiag", "broadcast: 应用画面检查触发");
            GlassService.vdAppCheck(c);
        } else if ("com.vrglass.glasstheater.VD_STOP".equals(a)) {
            android.util.Log.i("VdDiag", "broadcast: 强制回收触发");
            GlassService.vdStop(c);
        }
        /* ---- DEV-KNOB: A/B 旋钮 shell 出口(同款白名单+无参数+幂等;ROM 禁 shell 直启
         *   service,broadcast 是唯一 adb 通道。全部只写 ImuReader 静态旋钮,零副作用) ---- */
        else if ("com.vrglass.glasstheater.KNOB_PRED_OFF".equals(a)) {
            ImuReader.setPredictMs(0);
            android.util.Log.i("VdDiag", "broadcast: 头动外推关 " + ImuReader.knobState());
        } else if ("com.vrglass.glasstheater.KNOB_PRED_8".equals(a)) {
            ImuReader.setPredictMs(8);
            android.util.Log.i("VdDiag", "broadcast: 头动外推 8ms " + ImuReader.knobState());
        } else if ("com.vrglass.glasstheater.KNOB_PRED_16".equals(a)) {
            ImuReader.setPredictMs(16);
            android.util.Log.i("VdDiag", "broadcast: 头动外推 16ms " + ImuReader.knobState());
        } else if ("com.vrglass.glasstheater.KNOB_SINK_200".equals(a)) {
            ImuReader.setSinkIntervalMs(5);
            android.util.Log.i("VdDiag", "broadcast: 姿态推送 200Hz " + ImuReader.knobState());
        } else if ("com.vrglass.glasstheater.KNOB_SINK_100".equals(a)) {
            ImuReader.setSinkIntervalMs(10);
            android.util.Log.i("VdDiag", "broadcast: 姿态推送 100Hz " + ImuReader.knobState());
        } else if ("com.vrglass.glasstheater.KNOB_FRAMESNAP".equals(a)) {
            android.util.Log.i("VdDiag", "broadcast framesnap " + VrGlRenderer.statFrameSplit()
                    + " " + ImuReader.knobState());
        }
        /* ---- DEV-DISTORT: 畸变预校正 shell 出口(本机 ROM 禁 shell 直启 service,
         *   broadcast 是 adb 唯一通道)。四个开关态=无参白名单+幂等;两个标定口带 float extras,
         *   严格钳位(k∈[-4,4] c∈[-0.5,0.5])+日志——KNOB「无参」纪律的记录在案例外,
         *   动机=镜下自标定须逐轮改 k(报告§5),攻击面=仅数值参数,风险可控。 ---- */
        else if ("com.vrglass.glasstheater.DIST_ON".equals(a)) {
            LensWarp.setEnabled(true);
            android.util.Log.i("VdDiag", "broadcast: 畸变预校正开 " + LensWarp.state());
        } else if ("com.vrglass.glasstheater.DIST_OFF".equals(a)) {
            LensWarp.setEnabled(false);
            android.util.Log.i("VdDiag", "broadcast: 畸变预校正关 " + LensWarp.state());
        } else if ("com.vrglass.glasstheater.DIST_GRID".equals(a)) {
            LensWarp.setGrid(!LensWarp.grid());
            android.util.Log.i("VdDiag", "broadcast: 畸变网格"
                    + (LensWarp.grid() ? "开" : "关") + " " + LensWarp.state());
        } else if ("com.vrglass.glasstheater.DIST_RESET".equals(a)) {
            LensWarp.resetFactory();
            android.util.Log.i("VdDiag", "broadcast: 畸变参数出厂值 " + LensWarp.state());
        } else if ("com.vrglass.glasstheater.DIST_K".equals(a)) {
            try {
                LensWarp.setK(clamp(i.getFloatExtra("k0", 0.9857f), -4f, 4f),
                        clamp(i.getFloatExtra("k1", 0.3807f), -4f, 4f),
                        clamp(i.getFloatExtra("k2", -0.5079f), -4f, 4f),
                        clamp(i.getFloatExtra("k3", 0.5304f), -4f, 4f));
                android.util.Log.i("VdDiag", "broadcast: 畸变 k 已设 " + LensWarp.state());
            } catch (Exception e) {
                android.util.Log.w("VdDiag", "DIST_K extras 非法, 忽略");
            }
        } else if ("com.vrglass.glasstheater.DIST_C".equals(a)) {
            try {
                LensWarp.setCenter(clamp(i.getFloatExtra("cx", 0f), -0.5f, 0.5f),
                        clamp(i.getFloatExtra("cy", 0f), -0.5f, 0.5f));
                android.util.Log.i("VdDiag", "broadcast: 畸变中心已设 " + LensWarp.state());
            } catch (Exception e) {
                android.util.Log.w("VdDiag", "DIST_C extras 非法, 忽略");
            }
        }
    }

    /** DEV-DISTORT: broadcast extras 钳位(与 GlassService.clampF 同规则)。 */
    private static float clamp(float f, float lo, float hi) {
        return f < lo ? lo : (f > hi ? hi : f);
    }
}
