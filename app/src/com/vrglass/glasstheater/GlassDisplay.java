package com.vrglass.glasstheater;

import android.content.Context;
import android.hardware.display.DisplayManager;
import android.os.Handler;
import android.os.Looper;
import android.view.Display;

import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 眼镜屏识别单点封装(ARCH-1①, VER-02 §2.1 L1/B2 收敛)。
 * 原先散在五处的 findGlass 同规则副本(GlassService/GlassPlayActivity/MainActivity/
 * TestCardActivity/MirrorActivity;V2.5 DeskActivity 已删)收敛于此,各处改为一行委托。
 *
 * 识别规则本批零改动(ARCH-1 红线1):
 *   主规则 = 非默认屏 && 名字(大小写不敏感)含 HUAWEI/AV03/CV10;
 *   兜底   = 名字表失配时首个 ON 态非「内置」外接屏(原 GlassService.findGlassVd,
 *            DEV-VD2 实测 RTK 转接下枚举名会变「HDMI 屏幕」等,07:15 症状同源)。
 * 另持有 DisplayListener 转发器与 displayId 缓存——V3/monado「平台让出眼镜屏」的
 * DisplaySession 单点将建在其上(VER-02 §2.8;DES-05 §7.1 同批接口边界)。
 * 无状态纯查询(缓存只作只读出口,不参与判定);禁 lambda,全部匿名内部类。
 */
public final class GlassDisplay {
    /** 兜底日志沿用原 GlassService tag(logcat 口径零变化) */
    private static final String TAG = "GlassService";

    private GlassDisplay() { }

    /* ---- 识别(原五份副本的唯一权威实现) ---- */

    /** 名字表识别: 非默认屏 && 名字含 HUAWEI/AV03/CV10(大小写不敏感);无则 null */
    public static Display find(DisplayManager dm) {
        if (dm == null) return null;
        for (Display d : dm.getDisplays()) {
            if (d.getDisplayId() == Display.DEFAULT_DISPLAY) continue;
            String nm = d.getName();
            if (nm == null) continue;
            String u = nm.toUpperCase();
            if (u.contains("HUAWEI") || u.contains("AV03") || u.contains("CV10")) {
                sLastId = d.getDisplayId();   // displayId 缓存(只增知识,不参与判定)
                return d;
            }
        }
        return null;
    }

    /** 便捷重载(经 Context 取 DisplayManager) */
    public static Display find(Context c) {
        return c == null ? null : find((DisplayManager)
                c.getSystemService(Context.DISPLAY_SERVICE));
    }

    /** 名字表失配兜底(原 GlassService.findGlassVd, DEV-VD2): 首个 ON 态非「内置」外接屏 */
    public static Display findOrFallback(DisplayManager dm) {
        Display d = find(dm);
        if (d != null) return d;
        try {
            Display[] ds = dm.getDisplays();
            for (int i = 0; i < ds.length; i++) {
                Display x = ds[i];
                if (x.getDisplayId() == Display.DEFAULT_DISPLAY) continue;
                if (x.getState() != Display.STATE_ON) continue;
                String nm = x.getName();
                if (nm != null && nm.contains("内置")) continue;   // 折叠内/外屏(内置)
                android.util.Log.w(TAG, "findGlassVd: 名字表失配,外接屏兜底 disp="
                        + x.getDisplayId() + " name=" + nm);
                sLastId = x.getDisplayId();
                return x;
            }
        } catch (Throwable ignored) { }
        return null;
    }

    /** 便捷重载(经 Context 取 DisplayManager) */
    public static Display findOrFallback(Context c) {
        return c == null ? null : findOrFallback((DisplayManager)
                c.getSystemService(Context.DISPLAY_SERVICE));
    }

    /* ---- displayId 缓存(私有 static + 只读出口; 红线: 不新增 public static 可变字段) ---- */

    private static volatile int sLastId = -1;

    /** 最近一次识别到的眼镜 displayId(-1=从未识别到; V3 DisplaySession 只读挂点) */
    public static int lastKnownId() { return sLastId; }

    /* ---- DisplayListener 单点注册(转发器持有 app context, 零 Activity 泄漏) ----
     * 各会话监听逻辑原样留在调用方(语义零变化),只是注册/注销统一走这里:
     * 原各 Activity 直接 registerDisplayListener(handler=null=主线程),此处显式主线程
     * Handler,投递线程与遍历顺序(注册序)一致。 */

    private static final CopyOnWriteArrayList<DisplayManager.DisplayListener> sListeners =
            new CopyOnWriteArrayList<DisplayManager.DisplayListener>();
    private static volatile DisplayManager.DisplayListener sForwarder;
    private static volatile Context sApp;

    /** 注册会话显示监听(onCreate 用;与原 mDm.registerDisplayListener(l, null) 等效) */
    public static void addListener(Context c, DisplayManager.DisplayListener l) {
        if (l == null) return;
        ensureForwarder(c);
        sListeners.addIfAbsent(l);
    }

    /** 注销会话显示监听(onDestroy 用;全局转发器常驻,无泄漏) */
    public static void removeListener(DisplayManager.DisplayListener l) {
        if (l != null) sListeners.remove(l);
    }

    private static void ensureForwarder(Context c) {
        if (sForwarder != null) return;
        synchronized (GlassDisplay.class) {
            if (sForwarder != null) return;
            final Context app = c.getApplicationContext();
            DisplayManager.DisplayListener f = new DisplayManager.DisplayListener() {
                @Override public void onDisplayAdded(int id) {
                    refreshCache(app);
                    dispatch(0, id);
                }
                @Override public void onDisplayRemoved(int id) {
                    if (id == sLastId) sLastId = -1;
                    dispatch(1, id);
                }
                @Override public void onDisplayChanged(int id) {
                    refreshCache(app);
                    dispatch(2, id);
                }
            };
            try {
                DisplayManager dm = (DisplayManager)
                        app.getSystemService(Context.DISPLAY_SERVICE);
                dm.registerDisplayListener(f, new Handler(Looper.getMainLooper()));
                sForwarder = f;
                sApp = app;
            } catch (Throwable t) {
                android.util.Log.w(TAG, "GlassDisplay: 转发器注册失败 " + t);
            }
        }
    }

    /** kind: 0=added 1=removed 2=changed(顺序=注册序;单监听异常不互相影响) */
    private static void dispatch(int kind, int id) {
        for (DisplayManager.DisplayListener l : sListeners) {
            try {
                if (kind == 0) l.onDisplayAdded(id);
                else if (kind == 1) l.onDisplayRemoved(id);
                else l.onDisplayChanged(id);
            } catch (Throwable ignored) { }
        }
    }

    private static void refreshCache(Context app) {
        try {
            Display d = find(app);
            if (d == null) sLastId = -1;
        } catch (Throwable ignored) { }
    }
}
