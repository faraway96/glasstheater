package com.vrglass.glasstheater.xr;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

import com.vrglass.glasstheater.GlassService;

/**
 * DES-07 §7.2: XR 诊断 broadcast 出口(adb 免 UI 通道;VdDiagReceiver 同款纪律:
 * 动作白名单+幂等, 全部转 cmd 总线同一条解析路径)。
 *
 *   am broadcast -a com.vrglass.glasstheater.XR_ENTER -n \
 *       com.vrglass.glasstheater/.xr.XrDiagReceiver     # 同 xrenter
 *   XR_EXIT / XR_STOP / XR_STATE 同理。
 *
 * 本 receiver 供 adb 取证/收敛(不 signature 保护——纯本地无参开关, 与 VD_TEST 同风险面);
 * runtime→壳 事件面在 XrEventReceiver(signature 权限保护), 两者分开。
 */
public class XrDiagReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context c, Intent i) {
        String a = i != null ? i.getAction() : null;
        if ("com.vrglass.glasstheater.XR_ENTER".equals(a)) {
            android.util.Log.i("XrDiag", "broadcast: xrenter 触发");
            GlassService.start(c);
            GlassService.xrEvent(c, "xrenter");
        } else if ("com.vrglass.glasstheater.XR_EXIT".equals(a)) {
            android.util.Log.i("XrDiag", "broadcast: xrexit 触发");
            GlassService.start(c);
            GlassService.xrEvent(c, "xrexit");
        } else if ("com.vrglass.glasstheater.XR_STOP".equals(a)) {
            android.util.Log.i("XrDiag", "broadcast: xrstop 强制回收触发");
            GlassService.start(c);
            GlassService.xrEvent(c, "xrstop");
        } else if ("com.vrglass.glasstheater.XR_STATE".equals(a)) {
            android.util.Log.i("XrDiag", "broadcast: xrstate 取证触发");
            GlassService.start(c);
            GlassService.xrEvent(c, "xrstate");
        } else if ("com.vrglass.glasstheater.XR_ON".equals(a)) {
            /* XR-P2FIX4: 桥总开关(xrprefs/xr_enabled, 默认 false)。
             * 缺口实证(2026-10-19): 该开关此前只有 cmd 总线 xron/xroff 两个分支,
             * 而 xrSetEnabled() 全仓无调用者、receiver 也未暴露 —— 结果 xr_enabled
             * 恒 false, 桥永不放行头帧, 表现为「XR 画面能显示但头动无响应」。
             * 此处补齐外部入口, 与 xrstate 同纪律(无参幂等)。 */
            android.util.Log.i("XrDiag", "broadcast: xron 触发(桥总开关开)");
            GlassService.start(c);
            GlassService.xrEvent(c, "xron");
        } else if ("com.vrglass.glasstheater.XR_OFF".equals(a)) {
            android.util.Log.i("XrDiag", "broadcast: xroff 触发(桥总开关关)");
            GlassService.start(c);
            GlassService.xrEvent(c, "xroff");
        }
    }
}
