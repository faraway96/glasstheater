package com.vrglass.glasstheater.desk;

import com.vrglass.glasstheater.T;

/**
 * DEV-ASSET-CLEAN 单元测试(2026-10-13, 纯 JVM 零 android 初始化):
 *   ① 逆向素材泄漏通路: DeskMedia 路径过滤(apk_work 等分析产物不上媒体墙);
 *   ② 环境球贴图契约: 资产路径、UFLIP 默认、球面几何(细分/半径)。
 * 2026-10-19: 星空的程序化生成已移出 App 运行时 → tools/StarfieldGen.java(离线跑一次),
 * App 只负责加载 assets/env/starmap.png。故原"逐像素确定性/星点分布"断言的对象已不存在,
 * 改为钉**契约**(路径/常量), 防止误改导致运行时读不到图。
 * 注: 与本类的被测成员(EnvSphere/DeskMedia 的 static)同包, 才能访问包内可见成员。
 */
public class AssetCleanTest {
    public static void main(String[] a) {
        // ---- ① 泄漏通路过滤(DES-06 未覆盖的 C 组;实测 MediaStore Row 4-11 即 apk_work 8 个 mp4) ----
        T.ok("F1 apk_extract mp4 排除",
                DeskMedia.isExcludedPath(
                        "/storage/emulated/0/Aicode/Vrglass/apk_work/rev/apk_extract/res/09.mp4"));
        /* ★ 2026-10-18 修：本条断言名是"apk_work 任意深度排除"，但路径曾被改成
         *   .../Vrglass_re/monado_study/x.ts —— 那个路径**不含 apk_work 段**，
         *   测的根本不是本条要说的事，所以恒为 false（历史红灯）。
         *   （Vrglass_re 是另一个参考目录，早期出过 .ts 被 MediaScanner 收进
         *     视频表的问题，那是 MIME 层面的另一件事，与目录名过滤无关。）
         *   换成真正在深层出现 apk_work 的路径，断言才名副其实。 */
        T.ok("F2 apk_work 任意深度排除",
                DeskMedia.isExcludedPath(
                        "/storage/emulated/0/Aicode/Vrglass/apk_work/monado_study/x.ts"));
        T.ok("F3 assets_vr 排除",
                DeskMedia.isExcludedPath("/storage/emulated/0/foo/assets_vr/env/a.png"));
        T.ok("F4 search_tmp 排除",
                DeskMedia.isExcludedPath("/storage/emulated/0/x/.search_tmp/a.mp4"));
        T.ok("F5 dev_distort_shots 排除",
                DeskMedia.isExcludedPath("/storage/emulated/0/x/dev_distort_shots/a.mp4"));
        // 用户合法媒体必须**不受影响**(红线: 不得把用户视频也过滤掉)
        T.ok("F6 DCIM 录屏保留",
                !DeskMedia.isExcludedPath(
                        "/storage/emulated/0/DCIM/Screen recordings/Screen_Recording_x.mp4"));
        T.ok("F7 Download 保留",
                !DeskMedia.isExcludedPath("/storage/emulated/0/Download/GlassTest.mp4"));
        T.ok("F8 Movies 保留", !DeskMedia.isExcludedPath("/storage/emulated/0/Movies/a.mp4"));
        T.ok("F9 Pictures 保留",
                !DeskMedia.isExcludedPath("/storage/emulated/0/Pictures/WeiXin/a.mp4"));
        T.ok("F10 名字含 apk_work 但非该目录 → 不误杀",
                !DeskMedia.isExcludedPath("/storage/emulated/0/Download/my_apk_workshop.mp4"));
        T.ok("F11 null 安全", !DeskMedia.isExcludedPath(null));
        T.ok("F12 空串安全", !DeskMedia.isExcludedPath(""));
        // selection 与参数表必须一一对应(否则参数错位, 防御失效)
        int q = 0;
        for (int i = 0; i < DeskMedia.EXCLUDE_SELECTION.length(); i++) {
            if (DeskMedia.EXCLUDE_SELECTION.charAt(i) == '?') q++;
        }
        T.ok("F13 selection 占位符数=参数数",
                q == DeskMedia.EXCLUDE_ARGS.length && q == 4);

        // ---- ② 环境球贴图(2026-10-19: 改为离线工具生成, 运行时只加载) ----
        /* 生成器已移出 App 运行时(tools/StarfieldGen.java, 离线跑一次)。
         * 本类不再测"程序化生成"的确定性/星点分布 —— 那些断言的对象已经不在 App 里。
         * 现在能测的是**契约**(不依赖 android.graphics, 纯 JVM 可跑):
         *   ① 资产路径固定(改了路径 App 就读不到图);
         *   ② UFLIP 默认 0(离线图在 UV 空间直接绘制, 无需镜像);
         *   ③ 球面几何参数未被误改。
         * 生成器本身的正确性由 tools/StarfieldGen.java 的产物人工验收 + 视觉检查覆盖。 */
        T.ok("E1 资产路径固定(build.sh 把 assets_vr/ 落到 assets/ 根)",
                "env/starmap.png".equals(EnvSphere.TEX_ASSET));
        T.ok("E2 UFLIP 默认 0(离线图无需镜像补偿)", EnvSphere.UFLIP == 0);
        /* 球面几何:48×24 段、半径 60(far=200 内近似无穷远)。
         * 这些是 EnvSphere 的私有常量, 改用反射读 —— 防止有人"顺手调大分辨率"把顶点数爆掉。 */
        T.ok("E3 球面细分 48×24 未被改动", envInt("SEG_U") == 48 && envInt("SEG_V") == 24);
        T.ok("E4 球半径 60(far=200 内)", Math.abs(envFloat("RADIUS") - 60f) < 1e-3f);

        // 混色/钳位纯函数 —— 这些已随生成器一起移出 App, 不再存在。
        // (原 E9~E12 断言 EnvSphere.mix / clamp01 / skyColor, 现全部删除)

        /* ---- ③ 生成器观感契约(2026-10-19 回退"太花"那版) ----
         * 四层(星云+银河+9000星)版真机实测太花, 已回退为"渐变+稀疏星点"两层。
         * 生成器在 tools/ 下、不在 App 运行时内, 无法链接调用, 只能读源码钉契约。
         * 目的: 防止下次有人"顺手把星空做丰富点"又把背景变成壁纸。 */
        String gen = readRepo("tools/StarfieldGen.java");
        if (gen == null) {
            T.ok("E5 读不到 tools/StarfieldGen.java", false);
        } else {
            T.ok("E5 星点数保持稀疏(300, 视野内约 10 颗)",
                    gen.contains("private static final int STAR_COUNT = 300;"));
            T.ok("E6 星云层已删(禁止回归成壁纸)",
                    !gen.contains("addNebula") && !gen.contains("buildNoiseField"));
            T.ok("E7 银河带已删", !gen.contains("galacticDensity") && !gen.contains("addGalactic"));
            T.ok("E8 仅保留底色+星点两层",
                    gen.contains("层1: 逐像素底色") && gen.contains("层2: 星点"));
        }

        System.exit(T.summary("AssetCleanTest"));
    }

    /** 反射读 EnvSphere 的私有 static int 常量。 */
    private static int envInt(String name) {
        try {
            java.lang.reflect.Field f = EnvSphere.class.getDeclaredField(name);
            f.setAccessible(true);
            return f.getInt(null);
        } catch (Throwable t) { return -1; }
    }

    /** 反射读 EnvSphere 的私有 static float 常量。 */
    private static float envFloat(String name) {
        try {
            java.lang.reflect.Field f = EnvSphere.class.getDeclaredField(name);
            f.setAccessible(true);
            return f.getFloat(null);
        } catch (Throwable t) { return -1f; }
    }

    /** 从工程根起读仓内文本文件(测试运行目录可能是 app/ 或仓库根, 逐级上溯)。 */
    private static String readRepo(String rel) {
        java.io.File dir = new java.io.File(".").getAbsoluteFile();
        for (int i = 0; i < 6 && dir != null; i++) {
            java.io.File f = new java.io.File(dir, rel);
            if (f.isFile()) {
                try {
                    return new String(java.nio.file.Files.readAllBytes(f.toPath()), "UTF-8");
                } catch (Throwable ignored) { }
            }
            dir = dir.getParentFile();
        }
        return null;
    }

}
