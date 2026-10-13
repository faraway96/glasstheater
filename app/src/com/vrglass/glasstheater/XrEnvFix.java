package com.vrglass.glasstheater;

import android.content.Context;

/**
 * DES-09 批次 A: XR 运行环境自检入口(XrEnv Fix —— 本批**只读**可见性)。
 *
 * 本批**绝对零写入**: 本文件只发 `cmd appops get` / `cmd deviceidle whitelist` /
 * `am get-standby-bucket` / `dumpsys package` 四类**纯读**命令; 不含任何
 * `appops set` / `deviceidle whitelist +` / `am set-standby-bucket` 路径。
 * 写入路径(补齐)属批次 B, 未获批准, 本文件不提供任何 apply 方法。
 *
 * 执行通道: 复用既有 {@link PermShellHolder#exec} —— Shizuku 通道
 * (**只依赖 Shizuku, 不依赖 root**; 不调 su, 不要求设备 root)。
 *
 * 三态 fail-closed(设计稿 §3.1 / §4): 未运行 / 未授权 → **直接不执行任何命令**, 返回
 * {@link Result#channelState} = 0 或 1 + 白话引导; 只有「就绪」才发只读命令。
 *
 * 硬约束: 禁 lambda(ecj, 全匿名内部类); 无 public static 可变字段(VER-02 刹车令)。
 */
public final class XrEnvFix {

    private static final String TAG = "GtXrEnv";

    /** 通道态(与 GlassService.shizukuState() 同义, 白话说人话先例复用) */
    public static final int CH_NOT_RUNNING = 0;   // 服务未运行
    public static final int CH_NOT_GRANTED = 1;   // 运行但未授权
    public static final int CH_READY = 2;         // 就绪

    /** 只读自检结果。 */
    public static final class Result {
        /** 三态: CH_* */
        public int channelState = CH_NOT_RUNNING;
        /** 白话引导(通道未就绪时; 就绪时为空串) */
        public String guide = "";
        /** 汇总(通道未就绪时为 null —— 没检查成, 不编造) */
        public XrEnvParse.Summary summary;
        /** 原始回读值(供 L3 展示与排障留痕) */
        public String[] runtimeValues = new String[4];
        public String[] shellValues = new String[4];
        public int bucketRuntime = -1;
        public int bucketShell = -1;
        /** 自检耗时(ms) */
        public long costMs;
    }

    // ================= 三态判定(与 GlassService.java:243-251 / PermActivity 同款三读取) =================

    /** 三态判定。**只读**, 无副作用。 */
    public static int channelState(Context ctx) {
        if (ctx == null) return CH_NOT_RUNNING;
        try {
            if (!PermShellHolder.pullBinder(ctx)) return CH_NOT_RUNNING;
            if (rikka.shizuku.Shizuku.checkSelfPermission()
                    != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                return CH_NOT_GRANTED;
            }
            return PermShellHolder.ready(ctx) ? CH_READY : CH_NOT_RUNNING;
        } catch (Throwable t) {
            return CH_NOT_RUNNING;   // 任何异常一律 fail-closed
        }
    }

    /**
     * 白话引导(复用 GlassService.shizukuGuideTip() 既有措辞, 不新造词;
     * 保留「一次授权永久有效」—— DEV-VD3 已定稿的白话, 用户已建立认知)。
     * 产品可见文案零术语: 不出现 Shizuku/shell/uid/appops/bucket/deviceidle/Doze。
     */
    public static String guideText(int state) {
        if (state == CH_NOT_RUNNING) {
            return "补齐运行环境需要先开启免操作通道：请打开免操作通道应用启动服务"
                    + "（一次启动，长期有效）";
        }
        if (state == CH_NOT_GRANTED) {
            return "请在「授权管理」页允许 GlassTheater（一次授权永久有效）";
        }
        return "";
    }

    // ================= 只读自检(唯一入口) =================

    /**
     * 完整只读自检(阻塞; 调用方必须在后台线程执行 —— 约 8-10 次进程 spawn)。
     * **零写入**: 未就绪时连一条命令都不发。
     */
    public static Result check(Context ctx) {
        long t0 = System.currentTimeMillis();
        Result r = new Result();
        r.channelState = channelState(ctx);
        if (r.channelState != CH_READY) {
            r.guide = guideText(r.channelState);
            r.costMs = System.currentTimeMillis() - t0;
            log("check: 通道未就绪 state=" + r.channelState + " → fail-closed, 零命令");
            return r;
        }

        String runtimePkg = GlassService.XR_RUNTIME_PKG;
        String shellPkg = ctx.getPackageName();
        boolean runtimeInstalled = GlassService.xrRuntimeInstalled(ctx);
        // 壳包 SAW 未声明 → 架构上不需要 → **不发问**(省一次 exec, 且避免制造「读不到」噪音)
        boolean runtimeSawApplicable = XrEnvParse.pkgDeclaresSaw(true);
        boolean shellSawApplicable = XrEnvParse.pkgDeclaresSaw(false);

        // ---- 逐包只读(顺序固定: runtime 优先, 同 §3.2 理由; 本批全部只读) ----
        // 本方法只做「发命令 + 捞原文」; 全部判据在 XrEnvParse.evaluate(纯函数) 内。
        String rtRunAny = null, rtDoze = null, rtBucketRaw = null, rtSaw = null;
        if (runtimeInstalled) {
            rtRunAny = exec(ctx, "cmd appops get " + runtimePkg + " RUN_ANY_IN_BACKGROUND");
            rtDoze = exec(ctx, "cmd deviceidle whitelist");
            rtBucketRaw = exec(ctx, "am get-standby-bucket " + runtimePkg);
            if (runtimeSawApplicable) {
                rtSaw = exec(ctx, "cmd appops get " + runtimePkg + " SYSTEM_ALERT_WINDOW");
            }
        }
        String shRunAny = exec(ctx, "cmd appops get " + shellPkg + " RUN_ANY_IN_BACKGROUND");
        // 白名单是全局表(非按包命令), runtime 那次的全量输出两包复用; 若 runtime 未安装则补发一次
        String shDoze = (rtDoze != null) ? rtDoze : exec(ctx, "cmd deviceidle whitelist");
        String shBucketRaw = exec(ctx, "am get-standby-bucket " + shellPkg);
        String shSaw = null;
        if (shellSawApplicable) {
            shSaw = exec(ctx, "cmd appops get " + shellPkg + " SYSTEM_ALERT_WINDOW");
        }

        // ---- 纯函数管线: 原文 → 四态 → 原始值 → L1/L2/L3 ----
        // 全部判据与原值构造都在 XrEnvParse.evaluate 内(**单一实现**, 防两处漂移);
        // 本方法只负责「把命令发出去、把原文捞回来」。
        r.summary = XrEnvParse.evaluate(runtimePkg, runtimeInstalled, shellPkg,
                rtRunAny, rtDoze, rtBucketRaw, rtSaw,
                shRunAny, shDoze, shBucketRaw, shSaw);
        r.runtimeValues = r.summary.runtimeValues;
        r.shellValues = r.summary.shellValues;
        r.bucketRuntime = r.summary.bucketRuntime;
        r.bucketShell = r.summary.bucketShell;
        r.costMs = System.currentTimeMillis() - t0;
        log("check: cost=" + r.costMs + "ms L1=" + r.summary.l1 + " | L2=" + r.summary.l2);
        log("L3:\n" + r.summary.l3);
        return r;
    }

    /** 只读命令唯一出口(方便 grep 复核「本文件零写入」)。 */
    private static String exec(Context ctx, String cmd) {
        String out = PermShellHolder.exec(ctx, cmd);
        log("exec(只读): " + cmd + " → " + (out == null ? "(null)" : firstLine(out)));
        return out;
    }

    private static String firstLine(String s) {
        int i = s.indexOf('\n');
        return i < 0 ? s : s.substring(0, i) + " …";
    }

    /** logcat 留痕(排障: `logcat -s GtXrEnv`); 也供批次 C 免 UI 出口复用 */
    public static void log(String msg) {
        try { android.util.Log.i(TAG, msg); } catch (Throwable ignored) { }
    }

    private XrEnvFix() { }
}
