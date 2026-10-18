package com.vrglass.glasstheater.desk;

import com.vrglass.glasstheater.T;

/**
 * DEV-ASSET-CLEAN 单元测试(2026-10-13, 纯 JVM 零 android 初始化):
 *   ① 逆向素材泄漏通路: DeskMedia 路径过滤(apk_work 等分析产物不上媒体墙);
 *   ② 程序化深空环境: 确定性、尺寸、渐变方向、星点存在、alpha 饱和(EnvSphere 绘制关 BLEND,
 *      半透明会被预乘变暗, 故必须 255)。
 * 逐像素断言保证「程序化生成」非空转 —— 生成器若退化为纯色/常量被改坏, 本类报红。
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

        // ---- ② 程序化深空环境(替代被清除的华为 env 图) ----
        T.ok("E1 贴图尺寸(等距柱状 2:1)", EnvSphere.TEX_W == 1024 && EnvSphere.TEX_H == 512);
        T.ok("E2 UFLIP 已复位(华为校准值不再适用)", EnvSphere.UFLIP == 0);

        int w = EnvSphere.TEX_W, h = EnvSphere.TEX_H;
        int[] p1 = new int[w * h];
        int[] p2 = new int[w * h];
        EnvSphere.buildDeepSpacePixels(p1, w, h);
        EnvSphere.buildDeepSpacePixels(p2, w, h);
        boolean same = true;
        for (int i = 0; i < p1.length && same; i++) same = p1[i] == p2[i];
        T.ok("E3 确定性(两次生成逐像素一致 → 可回归)", same);

        // 渐变:天顶带亮度 ≤ 地平带, 地平带 > 天底带(天底=纯黑, 保留空间层次)
        int zen = lum(p1, w, h, 0);
        int hor = lum(p1, w, h, h / 2);
        int nad = lum(p1, w, h, h - 1);
        T.ok("E4 天顶<=地平亮度(三段渐变方向正确)", zen <= hor);
        T.ok("E5 地平>天底(下方压黑)", hor > nad);
        T.ok("E6 天底=纯黑", nad == 0);

        // 星点:与「纯渐变参考图」逐像素比对 —— 必须真的写进了 280 颗星(否则生成器退化成纯色渐变)。
        // 每颗星=1 核心像素 + 最多 4 晕像素 → 差异像素数应落在 [STAR_N, 5·STAR_N]。
        int[] grad = new int[w * h];
        for (int y = 0; y < h; y++) {
            int c = EnvSphere.skyColor(y / (float) (h - 1));
            for (int x = 0; x < w; x++) grad[y * w + x] = c;
        }
        int diff = 0, diffTop = 0;
        for (int i = 0; i < p1.length; i++) {
            if (p1[i] != grad[i]) {
                diff++;
                if (i < w * (h / 4)) diffTop++;          // 天顶 1/4 区
            }
        }
        T.ok("E7 星点已写入(差异像素 ∈ [N, 5N], 实测 " + diff + ")",
                diff >= EnvSphere.STAR_N && diff <= 5 * EnvSphere.STAR_N);
        T.ok("E7b 天顶 1/4 区有星点(亮度权重朝上)", diffTop > 0);
        int alphaBad = 0;
        for (int i = 0; i < p1.length; i++) if ((p1[i] >>> 24) != 0xFF) alphaBad++;
        T.ok("E8 全部像素 alpha=255(绘制关 BLEND, 不能半透明)", alphaBad == 0);

        // 混色/钳位纯函数
        T.ok("E9 mix 端点", EnvSphere.mix(0xFF102030, 0xFFA0B0C0, 0f) == 0xFF102030
                && EnvSphere.mix(0xFF102030, 0xFFA0B0C0, 1f) == 0xFFA0B0C0);
        T.ok("E10 mix 中点", EnvSphere.mix(0xFF000000, 0xFFFFFFFF, 0.5f) == 0xFF7F7F7F);
        T.ok("E11 clamp01", EnvSphere.clamp01(-1f) == 0f
                && EnvSphere.clamp01(2f) == 1f && EnvSphere.clamp01(0.25f) == 0.25f);
        T.ok("E12 skyColor 端色",
                EnvSphere.skyColor(0f) == EnvSphere.COL_ZENITH
                        && EnvSphere.skyColor(1f) == EnvSphere.COL_NADIR
                        && EnvSphere.skyColor(0.5f) == EnvSphere.COL_HORIZON);

        System.exit(T.summary("AssetCleanTest"));
    }

    /** 某行水平带平均亮度(0-255, 取 G 通道即可)。 */
    private static int lum(int[] px, int w, int h, int row) {
        long s = 0;
        for (int x = 0; x < w; x++) s += (px[row * w + x] >> 8) & 0xFF;
        return (int) (s / w);
    }
}
