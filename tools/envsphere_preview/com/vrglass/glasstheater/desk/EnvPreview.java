package com.vrglass.glasstheater.desk;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.File;

/**
 * DEV-ASSET-CLEAN 开发预览(**非产品代码, 不入 APK**)。
 * 直接调产品类原函数 {@link EnvSphere#buildDeepSpacePixels} 把程序化深空环境球贴图导成 PNG,
 * 供无眼镜环境下肉眼确认观感(贴图是等距柱状全景:上=天顶, 下=天底, 左右=经度环绕)。
 * 复用产品代码而非重写算法 —— 预览与线上逐像素一致(同 EnvSphere、同固定种子)。
 * 在 desk 包内:Products 的深空生成器为包内可见(与 AssetCleanTest 同理)。
 *
 * 用法: bash tools/preview_env_sphere.sh [输出png]
 */
public final class EnvPreview {
    public static void main(String[] a) throws Exception {
        String out = a.length > 0 ? a[0] : "build/env_deepspace_preview.png";
        int w = EnvSphere.TEX_W, h = EnvSphere.TEX_H;
        int[] px = new int[w * h];
        EnvSphere.buildDeepSpacePixels(px, w, h);
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
        img.setRGB(0, 0, w, h, px, 0, w);
        File f = new File(out);
        if (f.getParentFile() != null) f.getParentFile().mkdirs();
        ImageIO.write(img, "png", f);
        // 统计:与同纬度纯渐变比, 亮出 >12 计为星点像素(生成器非空转的证据)
        int stars = 0;
        for (int i = 0; i < px.length; i++) {
            int base = EnvSphere.skyColor((i / w) / (float) (h - 1));
            int d = ((px[i] >> 16) & 0xFF) - ((base >> 16) & 0xFF);
            if (d > 12) stars++;
        }
        System.out.println("✔ 已导出 " + f.getAbsolutePath());
        System.out.println("  尺寸=" + w + "×" + h + " (" + (w * h * 4 / 1024 / 1024)
                + "MB ARGB_8888)  星点像素=" + stars + "  UFLIP=" + EnvSphere.UFLIP);
    }
}
