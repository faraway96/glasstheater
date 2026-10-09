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

    private LauncherApps() { }

    /** @return [0]=显示名数组 [1]=包名数组(两数组等长) */
    static String[][] load(Context c) {
        android.content.pm.PackageManager pm = c.getPackageManager();
        Intent li = new Intent(Intent.ACTION_MAIN);
        li.addCategory(Intent.CATEGORY_LAUNCHER);
        java.util.List<android.content.pm.ResolveInfo> rl =
                pm.queryIntentActivities(li, 0);
        java.util.Collections.sort(rl, new java.util.Comparator<android.content.pm.ResolveInfo>() {
            @Override public int compare(android.content.pm.ResolveInfo a,
                    android.content.pm.ResolveInfo b) {
                String an = a.loadLabel(pm) != null ? a.loadLabel(pm).toString() : "";
                String bn = b.loadLabel(pm) != null ? b.loadLabel(pm).toString() : "";
                return an.compareToIgnoreCase(bn);
            }
        });
        java.util.ArrayList<String> names = new java.util.ArrayList<String>();
        java.util.ArrayList<String> pkgs = new java.util.ArrayList<String>();
        for (android.content.pm.ResolveInfo r : rl) {
            String pkg = r.activityInfo != null ? r.activityInfo.packageName : null;
            if (pkg == null || c.getPackageName().equals(pkg)) continue;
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
}
