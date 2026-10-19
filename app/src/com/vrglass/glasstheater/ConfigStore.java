package com.vrglass.glasstheater;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * 配置统一层(docs/00 §7.6, ARCH-1③; VER-02 §2.5/B5): 全 App 唯一 SharedPreferences 门面,
 * 键前缀分域(pad_=手柄硬件 / ctrl_=控制源选择器(DES-05 §7.1 预留) / oe_=指针平滑 /
 * torso_=躯干跟随参数组 / ui_=界面)。
 *
 * 行为保持定案(ARCH-1 红线1, 详见报告§3):
 *  - 校准系数(pad_): 旧 vrctrl/gyro_dps_per_lsb 一次性搬迁读取+双写(回滚旧版不丢),
 *    用户已校准值无缝延续;
 *  - POINTER_SRC(ctrl_) / OneEuro 档位(oe_): 只写不回读——「重启归零」是现行可观察语义,
 *    回读=可感知行为变化;落盘仅为 V3/DES-05 选择器留痕,回读开关留其定夺;
 *  - TORSO 参数组 / CONTENT_SCALE: 现行无写方(算法常量),warmup 读回缺省=逐位一致;
 *    V3 写方接入后即自动获得持久化。
 * 调试旋钮(LOG_RAW/CAL_LOG/AXIS_PRESET/MAG_INV)按 VER-02 §2.5 定案保持内存态,不经此处。
 * JVM 测试安全: 类加载/静态区零 android 执行(字段仅常量),warmup 只在设备路径调用。
 * 禁 lambda 无三方库。
 */
public final class ConfigStore {
    public static final String FILE = "gtcfg";

    /* ---- 键(前缀分域) ---- */
    public static final String K_GYRO_SCALE = "pad_gyro_dps_per_lsb";   // 手柄量程校准系数
    public static final String K_POINTER_SRC = "ctrl_pointer_src";      // 控制源(DES-05 ctrl_ 域)
    /* DES-05 §7.1: ctrlprefs 域按 ConfigStore 命名预留落地(ctrl_ 前缀, gtcfg 单文件) */
    public static final String K_CTRL_TYPE = "ctrl_type";               // 手柄类型 t1/t3/t4(T2 不可选不落盘)
    public static final String K_GAZE_SENS = "ctrl_gaze_sens";          // T4 灵敏度档 0..2(§4.4)
    public static final String K_PAD_HAPTIC = "ctrl_pad_haptic";        // 确认轻震开关(拍板④ 默认开)

    /** 手柄类型常量(选择器/UI/服务共用;不可变, 红线内) */
    public static final String CTRL_T1 = "t1";   // 真柄·3DoF(指向0/触摸板1 子模式)
    public static final String CTRL_T2 = "t2";   // 真柄·6DoF(占位, 不可选不落盘)
    public static final String CTRL_T3 = "t3";   // 模拟·触摸(SRC=1 管线复用)
    public static final String CTRL_T4 = "t4";   // 模拟·指针(SRC=2)

    /** T4 灵敏度档(DEV-AXIS: 阿西西速度预设 5 档窄区间 {0.85..1.25} 替代旧 3 档 {0.6,1.0,1.6}
     *  ——跨度大易过冲, EXP-07 §3-2;缺省档 2=1.0 保持旧中档数值, 升级行为不变;不可变) */
    public static final float[] GAZE_SENS_FACTORS = {0.85f, 0.93f, 1.0f, 1.12f, 1.25f};
    public static final String K_OE_MINCUTOFF = "oe_mincutoff";
    public static final String K_OE_BETA = "oe_beta";
    public static final String K_OE_DCUTOFF = "oe_dcutoff";
    public static final String K_TORSO_FOLLOW = "torso_follow";
    public static final String K_TORSO_DEADZONE_DPS = "torso_deadzone_dps";
    public static final String K_TORSO_STILL_TAU = "torso_still_tau";
    public static final String K_TORSO_DIV = "torso_div";
    public static final String K_TORSO_WMAX = "torso_wmax";
    public static final String K_TORSO_MOVE_RATE = "torso_move_rate";
    public static final String K_TORSO_FAST_DPS = "torso_fast_dps";
    public static final String K_CONTENT_SCALE = "ui_content_scale";    // 待机页内容缩放
    public static final String K_SCENE_Z = "ui_scene_z";            // 场景距离(米, 2.0~6.0, 默认 3.0)
    public static final String K_IPD = "ui_ipd";                    // 瞳距(米, 默认 0.063 开)

    /* 旧存储(VrController 直用 SP 的唯一历史键;保留双写供回滚兼容) */
    private static final String LEGACY_VRCTRL = "vrctrl";
    private static final String LEGACY_GYRO = "gyro_dps_per_lsb";

    /** 应用上下文(warmup 捕获;供无 Context 的静态旋钮 journal 落盘;app 级无泄漏) */
    private static volatile Context sApp;

    private ConfigStore() { }

    private static SharedPreferences sp(Context c) {
        return c.getApplicationContext().getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    /* ---- 通用读写(异常吞掉返回缺省,配置层永不抛) ---- */

    public static float getFloat(Context c, String k, float def) {
        try { return sp(c).getFloat(k, def); } catch (Throwable t) { return def; }
    }

    public static void putFloat(Context c, String k, float v) {
        try { sp(c).edit().putFloat(k, v).apply(); } catch (Throwable ignored) { }
    }

    public static int getInt(Context c, String k, int def) {
        try { return sp(c).getInt(k, def); } catch (Throwable t) { return def; }
    }

    public static void putInt(Context c, String k, int v) {
        try { sp(c).edit().putInt(k, v).apply(); } catch (Throwable ignored) { }
    }

    public static boolean getBoolean(Context c, String k, boolean def) {
        try { return sp(c).getBoolean(k, def); } catch (Throwable t) { return def; }
    }

    public static void putBoolean(Context c, String k, boolean v) {
        try { sp(c).edit().putBoolean(k, v).apply(); } catch (Throwable ignored) { }
    }

    public static String getString(Context c, String k, String def) {
        try { return sp(c).getString(k, def); } catch (Throwable t) { return def; }
    }

    public static void putString(Context c, String k, String v) {
        try { sp(c).edit().putString(k, v).apply(); } catch (Throwable ignored) { }
    }

    /* ---- DES-05: 手柄类型 / T4 灵敏度 / 确认轻震(选择器持久化域) ---- */

    /** 手柄类型读(缺省 t1=真柄·3DoF;非法值回退 t1) */
    public static String getCtrlType(Context c) {
        String t = getString(c, K_CTRL_TYPE, CTRL_T1);
        return CTRL_T3.equals(t) || CTRL_T4.equals(t) ? t : CTRL_T1;
    }

    /** 手柄类型写(选择器切换落盘;重启记忆/服务被杀恢复共用) */
    public static void putCtrlType(Context c, String t) {
        putString(c, K_CTRL_TYPE, getCtrlTypeSanitized(t));
    }

    private static String getCtrlTypeSanitized(String t) {
        return CTRL_T3.equals(t) || CTRL_T4.equals(t) ? t : CTRL_T1;
    }

    /** T4 灵敏度档读(DEV-AXIS: 0..4, 缺省 2=中 1.0;旧 0..2 存值映射到新窄区间系数) */
    public static int getGazeSensIdx(Context c) {
        int i = getInt(c, K_GAZE_SENS, 2);
        return i < 0 || i > 4 ? 2 : i;
    }

    /** T4 灵敏度档写(0..4) */
    public static void putGazeSensIdx(Context c, int idx) {
        putInt(c, K_GAZE_SENS, idx < 0 ? 0 : (idx > 4 ? 4 : idx));
    }

    /** DEV-AXIS: 档位中文名(0..4 窄区间;GlassService toast 与测试页按钮共用单源) */
    public static String gazeSensName(int idx) {
        return idx <= 0 ? "低" : (idx == 1 ? "中低" : (idx == 2 ? "中" : (idx == 3 ? "中高" : "高")));
    }

    /** 确认轻震开关读(拍板④: 默认开) */
    public static boolean isPadHaptic(Context c) {
        return getBoolean(c, K_PAD_HAPTIC, true);
    }

    /** 确认轻震开关写 */
    public static void setPadHaptic(Context c, boolean on) {
        putBoolean(c, K_PAD_HAPTIC, on);
    }

    /** 类型中文名(UI/眼镜端只读行/Dock 格共用;未知类型回退「真柄·3DoF」) */
    public static String ctrlTypeName(String t) {
        if (CTRL_T3.equals(t)) return "模拟·触摸";
        if (CTRL_T4.equals(t)) return "模拟·指针";
        if (CTRL_T2.equals(t)) return "真柄·6DoF";
        return "真柄·3DoF";
    }

    /** 便捷: 类型中文名(Context 版, 供 SettingsUi 等无类型态调用方) */
    public static String ctrlTypeName(Context c) {
        return ctrlTypeName(getCtrlType(c));
    }

    /* ---- 校准系数(唯一既有持久化项,迁移+双写) ---- */

    /** 手柄量程校准系数: 新键优先;缺省回退旧 vrctrl 键(历史校准值一次性搬迁)。无记录=-1 */
    public static float getGyroScale(Context c) {
        float v = getFloat(c, K_GYRO_SCALE, -1f);
        if (v > 0.001f && v < 1f) return v;
        try {
            SharedPreferences old = c.getApplicationContext()
                    .getSharedPreferences(LEGACY_VRCTRL, Context.MODE_PRIVATE);
            float lv = old.getFloat(LEGACY_GYRO, -1f);
            if (lv > 0.001f && lv < 1f) {
                putFloat(c, K_GYRO_SCALE, lv);   // 一次性搬迁
                return lv;
            }
        } catch (Throwable ignored) { }
        return -1f;
    }

    /** 校准系数写(新域+旧键双写: 回滚旧版 APK 亦不丢校准) */
    public static void putGyroScale(Context c, float v) {
        putFloat(c, K_GYRO_SCALE, v);
        try {
            c.getApplicationContext().getSharedPreferences(LEGACY_VRCTRL, Context.MODE_PRIVATE)
                    .edit().putFloat(LEGACY_GYRO, v).apply();
        } catch (Throwable ignored) { }
    }

    /* ---- 平台暖启动 + 常量旋钮读回 ---- */

    /** 平台暖启动(VrController 构造时调用): 捕获应用上下文 + 读回常量旋钮组。
     *  TORSO 参数组/CONTENT_SCALE 现行无写方,读回缺省=代码默认(逐位一致)。 */
    public static void warmup(Context app) {
        Context a = app.getApplicationContext();
        sApp = a;
        VrController.TORSO_FOLLOW = getBoolean(a, K_TORSO_FOLLOW, VrController.TORSO_FOLLOW);
        VrController.TORSO_DEADZONE_DPS = getFloat(a, K_TORSO_DEADZONE_DPS, VrController.TORSO_DEADZONE_DPS);
        VrController.TORSO_STILL_TAU = getFloat(a, K_TORSO_STILL_TAU, VrController.TORSO_STILL_TAU);
        VrController.TORSO_DIV = getFloat(a, K_TORSO_DIV, VrController.TORSO_DIV);
        VrController.TORSO_WMAX = getFloat(a, K_TORSO_WMAX, VrController.TORSO_WMAX);
        VrController.TORSO_MOVE_RATE = getFloat(a, K_TORSO_MOVE_RATE, VrController.TORSO_MOVE_RATE);
        VrController.TORSO_FAST_DPS = getFloat(a, K_TORSO_FAST_DPS, VrController.TORSO_FAST_DPS);
        StandbyView.CONTENT_SCALE = getFloat(a, K_CONTENT_SCALE, StandbyView.CONTENT_SCALE);
        VrGlRenderer.setSceneZ(getFloat(a, K_SCENE_Z, VrGlRenderer.sceneZ()));
        VrGlRenderer.setIpd(getFloat(a, K_IPD, VrGlRenderer.ipd()));
    }

    /* ---- 落盘留痕(只写不回读;调用方=静态旋钮 setter,经 warmup 捕获的上下文) ---- */

    private static boolean journalReady() { return sApp != null; }

    /** 控制源留痕(VrController.setPointerSrc 调;未 warmup 时静默跳过) */
    public static void journalPointerSrc(int src) {
        if (journalReady()) putInt(sApp, K_POINTER_SRC, src);
    }

    /** 待机页内容缩放留痕(P3.1 调优滑块/VdDiag GT_CONTENT_SCALE 调;读回链 warmup 现成) */
    public static void journalContentScale(float v) {
        if (journalReady()) putFloat(sApp, K_CONTENT_SCALE, v);
    }

    /** 场景距离留痕(诊断页视距滑块/SCENE_Z 广播调;读回链 warmup 现成) */
    public static void journalSceneZ(float v) {
        if (journalReady()) putFloat(sApp, K_SCENE_Z, v);
    }

    /** 瞳距留痕(诊断页立体视差开关调;读回链 warmup 现成) */
    public static void journalIpd(float v) {
        if (journalReady()) putFloat(sApp, K_IPD, v);
    }

    /** OneEuro 档位留痕(GlassService.setEuroParams 调;未 warmup 时静默跳过) */
    public static void journalEuro(float minCutoff, float beta, float dCutoff) {
        if (!journalReady()) return;
        putFloat(sApp, K_OE_MINCUTOFF, minCutoff);
        putFloat(sApp, K_OE_BETA, beta);
        putFloat(sApp, K_OE_DCUTOFF, dCutoff);
    }

    /** 已留痕的控制源读出(DES-05/V3 选择器回读语义定夺前的只读检查口;-1=无记录) */
    public static int peekPointerSrcJournal() {
        Context c = sApp;
        return c == null ? -1 : getInt(c, K_POINTER_SRC, -1);
    }
}
