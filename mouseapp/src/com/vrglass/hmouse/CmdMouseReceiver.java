package com.vrglass.hmouse;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/**
 * APP-MOUSE1: 调试广播通道(exported;动作白名单,数值 extras 严格钳位)——
 * 仿 GlassTheater CmdPadReceiver 纪律: 本机 ROM 禁 shell 直启 service, broadcast 是
 * adb 唯一通道;调试通道=免手柄驱动全套注入自测, 也是自动化测试基建。
 *
 * 攻击面=仅数值参数(位移 ±4000px/坐标 0..10000/滚动 ±600px, 越界取边界),
 * 与 VdDiagReceiver/CmdPadReceiver 同纪律。白名单外动作静默忽略。
 * 前置: 无障碍服务已开启(光标+手势注入的宿主);未开启时命令丢弃并记日志。
 *
 * 用法(一行驱动光标):
 *   adb shell am broadcast -a com.vrglass.hmouse.HMOUSE_MOVE  --ei dx 200 --ei dy -100 -n com.vrglass.hmouse/.CmdMouseReceiver
 *   adb shell am broadcast -a com.vrglass.hmouse.HMOUSE_CLICK --ei x 540 --ei y 1200 -n com.vrglass.hmouse/.CmdMouseReceiver   (x/y 省略=点当前光标)
 *   adb shell am broadcast -a com.vrglass.hmouse.HMOUSE_SCROLL --ei amount 300 -n com.vrglass.hmouse/.CmdMouseReceiver          (正=前进/下翻)
 *   adb shell am broadcast -a com.vrglass.hmouse.HMOUSE_STATE -n com.vrglass.hmouse/.CmdMouseReceiver                            (状态取证→logcat HMouse)
 */
public class CmdMouseReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context c, Intent i) {
        String a = i != null ? i.getAction() : null;
        if (a == null) return;
        MouseAccessibilityService s = Hub.a11y();
        if (s == null) {
            Log.i("HMouse", "CMD " + a + " 丢弃: 无障碍服务未连接");
            return;
        }
        if ("com.vrglass.hmouse.HMOUSE_MOVE".equals(a)) {
            s.debugMoveBy(clamp(i.getIntExtra("dx", 0), -4000, 4000),
                    clamp(i.getIntExtra("dy", 0), -4000, 4000));
        } else if ("com.vrglass.hmouse.HMOUSE_CLICK".equals(a)) {
            s.debugClickAt(clampCoord(i.getIntExtra("x", -1)),
                    clampCoord(i.getIntExtra("y", -1)));
        } else if ("com.vrglass.hmouse.HMOUSE_SCROLL".equals(a)) {
            s.debugScroll(clamp(i.getIntExtra("amount", 0), -600, 600));
        } else if ("com.vrglass.hmouse.HMOUSE_STATE".equals(a)) {
            s.debugDumpState();
        }
        /* 白名单外动作静默忽略(CmdPadReceiver 同纪律) */
    }

    private static int clamp(int v, int lo, int hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    /** 坐标钳位: -1=语义保留(点当前光标), 其余 0..10000(越界取边界, 交给服务端二次夹屏) */
    private static int clampCoord(int v) {
        if (v < 0) return -1;
        return v > 10000 ? 10000 : v;
    }
}
