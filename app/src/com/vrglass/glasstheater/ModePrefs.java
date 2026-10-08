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
}
