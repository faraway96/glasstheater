package com.vrglass.glasstheater;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * DEV-V1UX(P0-3): 插入模式偏好持久化(DES-01 §4,DES-02 §4 #3)。
 * 轻量 SharedPreferences;将来收敛进 ConfigStore(docs/00 §7.6 / EXP-01 R7),本版不引依赖。
 * mode: 0=标准(2D 巨幕待机,默认) 1=VR(3D 桌面,触发走 enable3dDesk 已验证链路)。
 * 写入为低频主线程单次 commit(DES-01 §6.1 同步写要求)。
 */
public final class ModePrefs {
    private static final String FILE = "modeprefs";

    private ModePrefs() { }

    private static SharedPreferences p(Context c) {
        return c.getApplicationContext().getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    /** 0=标准 1=VR(未记住时仅作引导卡默认高亮,不改变 sDeskMode 默认) */
    public static int mode(Context c) {
        try { return p(c).getInt("mode", 0); } catch (Throwable t) { return 0; }
    }

    /** 用户是否勾了「记住我的选择」 */
    public static boolean remembered(Context c) {
        try { return p(c).getBoolean("remember", false); } catch (Throwable t) { return false; }
    }

    public static void set(Context c, int mode, boolean remember) {
        try {
            p(c).edit().putInt("mode", mode).putBoolean("remember", remember).commit();
        } catch (Throwable ignored) { }
    }

    /* ---- FIX-01③: 「关闭眼镜画面」软关闭持久化 ----
     * DP Alt Mode 无公开断开 API → 语义=撤/恢复我方 Presentation。持久化(而非内存位)的
     * 理由: 手机端环境条/按钮需跨 Activity 重建读取同一状态,且服务随拔线重建时不新增
     * static 可变字段(红线);副作用=软关闭跨重插拔保持,重新点亮按钮即恢复,符合「断开」直觉。 */

    /** 眼镜画面是否处于软关闭(true=我方不上屏;环境条 dot_off) */
    public static boolean screenOff(Context c) {
        try { return p(c).getBoolean("screenoff", false); } catch (Throwable t) { return false; }
    }

    /** 写入软关闭标志(低频主线程单次 commit,同上) */
    public static void setScreenOff(Context c, boolean off) {
        try {
            p(c).edit().putBoolean("screenoff", off).commit();
        } catch (Throwable ignored) { }
    }

    /* ---- 姿态跟随开关持久化 ----
     * 为什么必须持久化而不是只存内存位: Presentation 会因插拔/模式切换/reconcile
     * 反复重建，内存位一旦丢失，用户关掉的跟随会在重建后悄悄变回"开"，
     * 表现为"关掉之后过一会儿自己又开始转头了"。默认 **开**（产品主形态）。 */

    /** 姿态跟随是否开启（默认 true=转头画面随头动） */
    public static boolean poseFollow(Context c) {
        try { return p(c).getBoolean("posefollow", true); } catch (Throwable t) { return true; }
    }

    public static void setPoseFollow(Context c, boolean on) {
        try { p(c).edit().putBoolean("posefollow", on).commit(); } catch (Throwable ignored) { }
    }
}
