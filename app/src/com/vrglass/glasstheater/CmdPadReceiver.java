package com.vrglass.glasstheater;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * DEV-CMDPAD(C): 命令手柄 adb 出口(exported;动作白名单,数值 extras 严格钳位)。
 * 动机: 本机 ROM 禁 shell 直启 service,broadcast 是 adb 唯一通道(VdDiagReceiver 同款
 * 结论);命令手柄要「adb 一行即可驱动」就必须有 broadcast 入口。
 * 语义单源: 全部转成 cmd 总线串(GlassService.cmdPad → sendCmd → onStartCommand 分支),
 * 与 in-app 命令同一条解析路径,无第二套实现。攻击面=仅数值参数(0..255 触点/0..5 位/
 * ±180°±90° 角度,越界取边界),与 VdDiag DIST_K/C 先例同纪律。默认关:仅 padon 后
 * 命令才注入管线(padoff 即还原)。
 *
 * 用法(一行驱动指针):
 *   adb shell am broadcast -a com.vrglass.glasstheater.CMDPAD_ON  -n com.vrglass.glasstheater/.CmdPadReceiver
 *   adb shell am broadcast -a com.vrglass.glasstheater.CMDPAD_MOVE --ei x 200 --ei y 150 -n com.vrglass.glasstheater/.CmdPadReceiver
 *   adb shell am broadcast -a com.vrglass.glasstheater.CMDPAD_TAP --ei x 155 --ei y 215 -n com.vrglass.glasstheater/.CmdPadReceiver
 *   adb shell am broadcast -a com.vrglass.glasstheater.CMDPAD_GYRO --ef yaw 30 --ef pitch 0 -n com.vrglass.glasstheater/.CmdPadReceiver
 *   adb shell am broadcast -a com.vrglass.glasstheater.CMDPAD_PROJTAN -n com.vrglass.glasstheater/.CmdPadReceiver   (DEV-POINT A/B 新)
 *   adb shell am broadcast -a com.vrglass.glasstheater.CMDPAD_PROJLIN -n com.vrglass.glasstheater/.CmdPadReceiver   (DEV-POINT A/B 旧)
 *   adb shell am broadcast -a com.vrglass.glasstheater.CMDPAD_OFF -n com.vrglass.glasstheater/.CmdPadReceiver
 */
public class CmdPadReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context c, Intent i) {
        String a = i != null ? i.getAction() : null;
        if ("com.vrglass.glasstheater.CMDPAD_ON".equals(a)) {
            GlassService.cmdPad(c, "padon");
        } else if ("com.vrglass.glasstheater.CMDPAD_OFF".equals(a)) {
            GlassService.cmdPad(c, "padoff");
        } else if ("com.vrglass.glasstheater.CMDPAD_MOVE".equals(a)) {
            GlassService.cmdPad(c, "padmove " + clamp255(i.getIntExtra("x", 127))
                    + " " + clamp255(i.getIntExtra("y", 127)));
        } else if ("com.vrglass.glasstheater.CMDPAD_UP".equals(a)) {
            GlassService.cmdPad(c, "padup");
        } else if ("com.vrglass.glasstheater.CMDPAD_TAP".equals(a)) {
            GlassService.cmdPad(c, "padtap " + clamp255(i.getIntExtra("x", 127))
                    + " " + clamp255(i.getIntExtra("y", 127)));
        } else if ("com.vrglass.glasstheater.CMDPAD_BTN".equals(a)) {
            int bit = clamp(i.getIntExtra("bit", 0), 0, 5);
            boolean down = i.getIntExtra("down", 1) != 0;
            GlassService.cmdPad(c, "padbtn " + bit + (down ? " down" : " up"));
        } else if ("com.vrglass.glasstheater.CMDPAD_GYRO".equals(a)) {
            GlassService.cmdPad(c, "padgyro " + clampF(i.getFloatExtra("yaw", 0f), -180f, 180f)
                    + " " + clampF(i.getFloatExtra("pitch", 0f), -90f, 90f));
        } else if ("com.vrglass.glasstheater.CMDPAD_PROJTAN".equals(a)) {
            GlassService.cmdPad(c, "projtan");   // DEV-POINT: A/B 新切线透视(默认)
        } else if ("com.vrglass.glasstheater.CMDPAD_PROJLIN".equals(a)) {
            GlassService.cmdPad(c, "projlin");   // DEV-POINT: A/B 旧线性角度
        } else if ("com.vrglass.glasstheater.CMDPAD_STATE".equals(a)) {
            GlassService.cmdPad(c, "padstate");  // DEV-POINT: 位置取证(logcat ptr=/proj=)
        } else if ("com.vrglass.glasstheater.CMDPAD_GAZESENS".equals(a)) {
            int gi = clamp(i.getIntExtra("idx", 2), 0, 4);   // DEV-AXIS: 5 档(缺省 idx2=1.0)
            GlassService.cmdPad(c, "gazesens " + gi);   // DEV-POINT: 灵敏度设档(取证归一用)
        }
        /* 白名单外动作静默忽略(与 VdDiagReceiver 同纪律) */
    }

    private static int clamp255(int v) { return v < 0 ? 0 : (v > 255 ? 255 : v); }

    private static int clamp(int v, int lo, int hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    /** float extras 钳位(VdDiagReceiver.clamp 同规则;坏值回落 default 已由 getIntExtra 保证) */
    private static float clampF(float f, float lo, float hi) {
        if (Float.isNaN(f) || Float.isInfinite(f)) return lo;
        return f < lo ? lo : (f > hi ? hi : f);
    }
}
