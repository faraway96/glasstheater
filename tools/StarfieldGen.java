import java.awt.image.BufferedImage;
import java.io.File;
import java.util.Random;
import javax.imageio.ImageIO;

/**
 * 星空环境球贴图生成器 —— **独立离线工具，不参与 App 运行时**。
 *
 * <p>一次性生成等距柱状(2:1)深空全景图，写入 assets_vr/env/starmap.png。
 * App 侧只负责用 AssetManager 加载这张图，不再在手机上跑任何程序化生成。
 *
 * <p>用法(在仓库根目录)：
 * <pre>
 *   java tools/StarfieldGen.java assets_vr/env/starmap.png 4096 2048
 * </pre>
 *
 * <h3>为什么离线生成</h3>
 * 4K 逐像素做四层合成 + fBm 噪声，手机端要跑 2~5 秒，且每次冷启动都要重算；
 * 而这张图**永远不变**。生成一次提交进仓，运行时零成本。
 *
 * <h3>两层结构（刻意极简）</h3>
 * <ol>
 *   <li>底色：天顶→地平→天底三段渐变（与旧程序化版逐像素同式）</li>
 *   <li>星点：稀疏、确定性的星等幂律分级</li>
 * </ol>
 *
 * <p>★ 2026-10-19 回退「星云 + 银河带 + 9000 星」那版：真机实测**太花**，
 * 背景抢 2D 内容的注意力。原设计者（本人）当时按"真实星空应该长这样"堆了四层，
 * 但这是**背景**不是壁纸——它存在的唯一理由是给 3D 空间一个"有深度但不是黑的"底，
 * 任何能被注意到的细节都是缺陷。
 *
 * <p>密度按旧程序化版对齐：旧版 280 星 / 1024×512，47.5° 视野内约 10 颗；
 * 本工具 300 星 / 4096×2048 在同一视野内约 10.4 颗 —— 观感一致。
 * 分辨率仍取 4K，只解决"星点被放大成光斑"的问题，不改变疏密。
 */
public final class StarfieldGen {

    /* ==================== 可调参数 ==================== */

    /**
     * 星点总数。与旧程序化版**观感对齐**：旧版 280 星 / 1024×512 → 47.5° 视野内约 10 颗；
     * 本值 300 星 / 4096×2048 → 同一视野内约 10.4 颗。改这个数就是改"花"的程度，
     * 它与分辨率无关（等面积采样，密度只看 count/(w·h)）。
     */
    private static final int STAR_COUNT = 300;

    /* 底色三段(与 App 原 skyColor 一致的深空档) */
    private static final int COL_ZENITH  = 0xFF06070C;
    private static final int COL_HORIZON = 0xFF14161F;
    private static final int COL_NADIR   = 0xFF000000;

    /** 固定种子 → 生成结果逐像素确定(可回归、可复现)。 */
    private static final long SEED = 0x5EEDL;

    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            System.err.println("用法: java tools/StarfieldGen.java <out.png> [width] [height]");
            System.exit(2);
        }
        String out = args[0];
        int w = args.length > 1 ? Integer.parseInt(args[1]) : 4096;
        int h = args.length > 2 ? Integer.parseInt(args[2]) : 2048;
        if (w <= 0 || h <= 0 || w != h * 2) {
            System.err.println("等距柱状图必须 2:1，收到 " + w + "x" + h);
            System.exit(2);
        }

        long t0 = System.currentTimeMillis();
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);

        /* ---- 层1: 逐像素底色(纯渐变, 无星云/银河) ---- */
        for (int y = 0; y < h; y++) {
            int c = skyColor(y / (float) (h - 1));
            for (int x = 0; x < w; x++) img.setRGB(x, y, c);
        }

        /* ---- 层2: 星点(按星等分级) ---- */
        Random rnd = new Random(SEED);
        for (int i = 0; i < STAR_COUNT; i++) {
            /* 等面积采样: 球面上 y 按 cos 分布，避免两极堆积 */
            int sx = rnd.nextInt(w);
            double u = rnd.nextDouble();
            double phi = Math.acos(1 - 2 * u);
            int sy = (int) Math.round(phi / Math.PI * (h - 1));
            if (sy < 0) sy = 0;
            if (sy >= h) sy = h - 1;

            /* 星等幂律: 绝大多数暗、极少数亮 */
            double m = Math.pow(rnd.nextDouble(), 3.2);
            float bright = (float) (0.12 + 0.88 * m);

            int radius = bright > 0.88 ? 3 : (bright > 0.62 ? 2 : 1);
            int tint = rnd.nextInt(10);
            int tr = 255, tg = 255, tb = 255;
            if (tint < 2) { tr = 190; tg = 214; tb = 255; }        /* 蓝白(热星) */
            else if (tint < 3) { tr = 255; tg = 226; tb = 186; }   /* 橙黄(冷星) */
            drawStar(img, sx, sy, radius, bright, tr, tg, tb, w, h);
        }

        File f = new File(out);
        File parent = f.getParentFile();
        if (parent != null) parent.mkdirs();
        ImageIO.write(img, "png", f);

        long dt = System.currentTimeMillis() - t0;
        System.out.println("生成完成: " + out + "  " + w + "x" + h
                + "  " + STAR_COUNT + " 星  " + dt + "ms  "
                + (f.length() / 1024 / 1024) + "MB");
    }

    /* ==================== 底色 ==================== */

    static int skyColor(float v) {
        v = clamp01(v);
        if (v < 0.5f) return mix(COL_ZENITH, COL_HORIZON, v / 0.5f);
        return mix(COL_HORIZON, COL_NADIR, (v - 0.5f) / 0.5f);
    }

    /* ==================== 星点 ==================== */

    /** 画一颗星: 实心核 + 按亮度衰减的光晕。经度方向环回保持无缝。 */
    static void drawStar(BufferedImage img, int cx, int cy, int radius,
                         float bright, int tr, int tg, int tb, int w, int h) {
        int halo = radius + 2;
        for (int dy = -halo; dy <= halo; dy++) {
            int y = cy + dy;
            if (y < 0 || y >= h) continue;
            for (int dx = -halo; dx <= halo; dx++) {
                int x = ((cx + dx) % w + w) % w;
                double dist = Math.sqrt(dx * dx + dy * dy);
                float fall;
                if (dist <= radius) {
                    /* 核心: 中心最亮 */
                    fall = 1f - (float) (dist / (radius + 1.0)) * 0.35f;
                } else {
                    /* 光晕: 平方衰减 */
                    double k = (dist - radius) / (halo - radius + 0.001);
                    fall = (float) ((1.0 - k) * (1.0 - k) * 0.42);
                }
                float a = bright * fall;
                if (a <= 0.004f) continue;
                int base = img.getRGB(x, y);
                int star = 0xFF000000 | (tr << 16) | (tg << 8) | tb;
                img.setRGB(x, y, mix(base, star, clamp01(a)));
            }
        }
    }

    /* ==================== 工具 ==================== */

    static int mix(int a, int b, float t) {
        t = clamp01(t);
        int aa = (a >>> 24) & 0xFF, ar = (a >> 16) & 0xFF, ag = (a >> 8) & 0xFF, ab = a & 0xFF;
        int ba = (b >>> 24) & 0xFF, br = (b >> 16) & 0xFF, bg = (b >> 8) & 0xFF, bb = b & 0xFF;
        int ra = (int) (aa + (ba - aa) * t);
        int rr = (int) (ar + (br - ar) * t);
        int rg = (int) (ag + (bg - ag) * t);
        int rb = (int) (ab + (bb - ab) * t);
        return (ra << 24) | (rr << 16) | (rg << 8) | rb;
    }

    static float clamp01(float v) { return v < 0f ? 0f : (v > 1f ? 1f : v); }

    private StarfieldGen() { }
}