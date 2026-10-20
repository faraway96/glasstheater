package com.vrglass.glasstheater;

import android.content.Context;
import android.content.Intent;

/**
 * C8(VER-02 §2.2/§3): 启动器应用清单装载——GlassService.loadAppsInto 与
 * DeskPreviewActivity.loadApps 的公共抽取(原两处近重复 28 行)。
 * 语义: 扫启动器应用, 按名排序(忽略大小写), 跳过自己, 前 24 个(3 页 × 2×4 网格)。
 * 无 lambda 纪律: 匿名 Comparator。
 */
final class LauncherApps {
    static final int MAX_APPS = 24;   // 3 页 × 2×4(P4 触摸板翻页)

    /*!
     * 侧载 VR 应用的入口 category(2026-10-20)。
     *
     * WHY: 面向 Quest 发布的 XR 应用普遍**不声明** CATEGORY_LAUNCHER, 只声明
     * com.oculus.intent.category.VR —— 它们指望 Quest 系统的 VR 库面板出现,
     * 而不是常规 android 启动器。实测本机:
     *   cmd package query-activities -a MAIN -c com.oculus.intent.category.VR
     *     -> com.igalia.wolvic/.VRBrowserActivity     (Wolvic 浏览器)
     *     -> org.godotengine.open_saber/com.godot.game.GodotApp (Open Saber)
     * 这两个恰恰是我们最需要上镜的第三方 XR 应用, 但原来只查 LAUNCHER,
     * 于是应用网格里永远看不到它们(用户实测: "wolvic 为什么没有图标")。
     *
     * 不用 CATEGORY_INFO 补: 本机实测它有 16 个 activity, 全是三星系统组件
     * (智能管理器/彩蛋/traceur), 会把网格塞满无关项。
     */
    private static final String CATEGORY_OCULUS_VR = "com.oculus.intent.category.VR";

    private LauncherApps() { }

    /** @return [0]=显示名数组 [1]=包名数组(两数组等长) */
    static String[][] load(Context c) {
        android.content.pm.PackageManager pm = c.getPackageManager();

        /* 两路查询合并: 常规启动器应用 + 侧载 VR 应用。
         * 按包名去重(见下方 seen), 因为理论上可能有应用同时声明两个 category
         * (虽本机实测无); 去重同时保证 VR 应用优先出现在原排序位置上。 */
        java.util.List<android.content.pm.ResolveInfo> all =
                new java.util.ArrayList<android.content.pm.ResolveInfo>();

        Intent li = new Intent(Intent.ACTION_MAIN);
        li.addCategory(Intent.CATEGORY_LAUNCHER);
        try {
            all.addAll(pm.queryIntentActivities(li, 0));
        } catch (Throwable ignored) { }

        Intent vr = new Intent(Intent.ACTION_MAIN);
        vr.addCategory(CATEGORY_OCULUS_VR);
        try {
            all.addAll(pm.queryIntentActivities(vr, 0));
        } catch (Throwable ignored) { }

        java.util.Collections.sort(all, new java.util.Comparator<android.content.pm.ResolveInfo>() {
            @Override public int compare(android.content.pm.ResolveInfo a,
                    android.content.pm.ResolveInfo b) {
                String an = a.loadLabel(pm) != null ? a.loadLabel(pm).toString() : "";
                String bn = b.loadLabel(pm) != null ? b.loadLabel(pm).toString() : "";
                return an.compareToIgnoreCase(bn);
            }
        });
        java.util.ArrayList<String> names = new java.util.ArrayList<String>();
        java.util.ArrayList<String> pkgs = new java.util.ArrayList<String>();
        java.util.HashSet<String> seen = new java.util.HashSet<String>();
        for (android.content.pm.ResolveInfo r : all) {
            String pkg = r.activityInfo != null ? r.activityInfo.packageName : null;
            if (pkg == null || c.getPackageName().equals(pkg)) continue;
            if (!seen.add(pkg)) continue;   // 两路查询去重
            CharSequence lb = r.loadLabel(pm);
            names.add(lb != null ? lb.toString() : pkg);
            pkgs.add(pkg);
            if (pkgs.size() >= MAX_APPS) break;
        }
        return new String[][]{names.toArray(new String[0]), pkgs.toArray(new String[0])};
    }

    /**
     * DES-06 N3: 逐应用「可上镜」判定(上镜开关开 && 非黑名单;VdSession 同源守卫,
     * 与 GlassService.tryLaunchVd 一致)。与 load 同为宿主公共抽取(GlassService/预览共用)。
     * @return 与 pkgs 等长的 boolean 数组;查询异常=全 false(角标仅手机, 路由仍有守卫兜底)
     */
    static boolean[] vdUsable(Context c, String[] pkgs) {
        boolean[] out = new boolean[pkgs != null ? pkgs.length : 0];
        try {
            boolean on = VdSession.enabled(c);
            for (int i = 0; i < out.length; i++) {
                out[i] = on && !VdSession.blacklisted(c, pkgs[i]);
            }
        } catch (Throwable t) {
            java.util.Arrays.fill(out, false);
        }
        return out;
    }

    /*!
     * 取「能真正拉起该包」的启动 Intent, 侧载 VR 应用兜底。
     *
     * WHY NEEDED: PackageManager.getLaunchIntentForPackage() 内部等价于查
     * ACTION_MAIN + CATEGORY_LAUNCHER, 对 Wolvic / Open Saber 这类只声明
     * com.oculus.intent.category.VR 的应用返回 **null**。所以光把它们列进
     * 网格还不够 —— 点下去会走「该应用不可启动」。
     *
     * 顺序: 先走系统标准入口(覆盖绝大多数应用, 行为零变化), 失败再按
     * ACTION_MAIN + VR category 查第一个 activity 显式构造。
     *
     * @return null 表示确实无法启动
     */
    static Intent launchIntent(Context c, String pkg) {
        if (pkg == null) return null;
        android.content.pm.PackageManager pm = c.getPackageManager();
        try {
            Intent i = pm.getLaunchIntentForPackage(pkg);
            if (i != null) return i;
        } catch (Throwable ignored) { }

        /* 侧载 VR 应用兜底: 直接扫该包的全部 activity, 不依赖 category 匹配。
         *
         * WHY NOT queryIntentActivities(+VR category): 实测本机对
         * com.igalia.wolvic 返回空 —— queryIntentActivities 默认按
         * MATCH_DEFAULT_ONLY 过滤, 而 VRBrowserActivity 的 filter 没有
         * CATEGORY_DEFAULT(它声明的是 INFO + oculus VR), 于是被滤掉。
         * 改用 getPackageInfo(GET_ACTIVITIES) 拿全部 activity 再自行筛选,
         * 绕开 category 语义。
         *
         * 两轮: 先挑名字像主入口的(vrbrowser/godotapp/main), 再退化为
         * 第一个导出的 activity。都不要求 exported 标志为真以外的东西 ——
         * 该标志在部分 ROM 上对 alias 不准, 故仅作优先而非硬门槛。 */
        try {
            android.content.pm.PackageInfo pi = pm.getPackageInfo(
                    pkg, android.content.pm.PackageManager.GET_ACTIVITIES);
            if (pi != null && pi.activities != null) {
                for (android.content.pm.ActivityInfo ai : pi.activities) {
                    if (ai == null || ai.name == null) continue;
                    String n = ai.name.toLowerCase(java.util.Locale.ROOT);
                    boolean looksVr = n.contains("vrbrowser") || n.contains("vr")
                            || n.contains("main") || n.contains("godotapp");
                    if (!looksVr) continue;
                    Intent i = new Intent(Intent.ACTION_MAIN);
                    i.setClassName(ai.packageName, ai.name);
                    return i;
                }
                for (android.content.pm.ActivityInfo ai : pi.activities) {
                    if (ai == null || ai.name == null) continue;
                    if (!ai.exported) continue;
                    Intent i = new Intent(Intent.ACTION_MAIN);
                    i.setClassName(ai.packageName, ai.name);
                    return i;
                }
            }
        } catch (Throwable ignored) { }
        return null;
    }
}
