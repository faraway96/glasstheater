package com.vrglass.glasstheater.xr;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

import com.vrglass.glasstheater.GlassService;

/**
 * DES-07 §2.3/§5.3: runtime→壳 反向事件接收器(XR_READY/XR_HEARTBEAT/XR_EXITED)。
 * [deprecated P3.1 案A] 本机 ROM 对该广播面持续丢包(显式组件亦零队列痕迹)——主路径
 * 改 binder(XrServiceBinder 方案B); 本类保留不删(问题解耦, 未来再战), 事件到达仍照常收敛。
 *
 * Manifest 侧 exported=true 且 android:permission=
 * com.vrglass.glasstheater.permission.XR_BRIDGE(protectionLevel=signature)——只有与壳
 * 同签的 runtime(APK 经壳 keystore 重签)能投递;第三方广播被系统拒。
 *
 * 动作白名单+无参幂等;全部转 GlassService cmd 总线同一条解析路径(CmdPadReceiver 纪律)。
 * runtime 侧包名定案 com.vrglass.glasstheater.xr(DES-07 评审意见①)。
 */
public class XrEventReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context c, Intent i) {
        String a = i != null ? i.getAction() : null;
        if ("com.vrglass.glasstheater.xr.XR_READY".equals(a)) {
            android.util.Log.i("XrSession", "runtime: XR_READY(桥 arm 点, §3.1 ⑤)");
            GlassService.xrEvent(c, "xrready");
        } else if ("com.vrglass.glasstheater.xr.XR_HEARTBEAT".equals(a)) {
            GlassService.xrEvent(c, "xrheartbeat");
        } else if ("com.vrglass.glasstheater.xr.XR_EXITED".equals(a)) {
            int reason = 0;
            try { reason = i.getIntExtra("reason", 0); } catch (Throwable ignored) { }
            android.util.Log.i("XrSession", "runtime: XR_EXITED reason=" + reason);
            GlassService.xrEvent(c, "xrexited");
        }
    }
}
