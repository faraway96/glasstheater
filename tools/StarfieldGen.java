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
 * <h3>四层结构</h3>
 * <ol>
 *   <li>底色：天顶→地平→天底三段渐变（保留原 skyColor 观感）</li>
 *   <li>星云：低频 fBm 噪声，蓝紫/青绿双色相，极低对比度</li>
 *   <li>银河带：银道面附近的高斯密度带 + 高频细节</li>
 *   <li>星点：按星等幂律分级，亮星带光晕</li>
 * </ol>
 */
public final class StarfieldGen {

    /* ==================== 可调参数 ==================== */

    /** 星点总数。4K 图下 9000 颗 ≈ 每平方度 0.22 颗，47.5° 视野内约 100~140 颗。 */
    private static final int STAR_COUNT = 9000;

    /** 银河带高斯半宽(度)。真实银河带视宽度约 ±15~20°。 */
    private static final float GALACTIC_WIDTH_DEG = 17f;

    /** 银河带整体强度(0~1)。太高会抢 2D 内容的注意力。 */
    private static final float GALACTIC_STRENGTH = 0.55f;

    /** 星云强度(0~1)。保持克制，只做暗部层次。 */
    private static final float NEBULA_STRENGTH = 0.22f;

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

        /* ---- 层1+2+3: 逐像素底色 / 星云 / 银河 ---- */
        float[] noise = new float[w * h];
        buildNoiseField(noise, w, h);
        for (int y = 0; y < h; y++) {
            float v = y / (float) (h - 1);
            int base = skyColor(v);
            for (int x = 0; x < w; x++) {
                int idx = y * w + x;
                int c = base;

                /* 星云: 低频噪声给暗部加层次(蓝紫/青绿) */
                float n = noise[idx];
                c = addNebula(c, n);

                /* 银河: 计算该像素到银道面的角距 */
                float gal = galacticDensity(x, y, w, h);
                if (gal > 0f) c = addGalactic(c, gal, n);

                img.setRGB(x, y, c);
            }
        }

        /* ---- 层4: 星点(按星等分级) ---- */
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
            float galBoost = 1f + 1.8f * galacticDensity(sx, sy, w, h);
            bright = Math.min(1f, bright * galBoost);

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

    /* ==================== 星云 ==================== */

    /** 低频 fBm 噪声场(4 octaves)，范围约 [0,1]。 */
    static void buildNoiseField(float[] out, int w, int h) {
        Random rnd = new Random(SEED ^ 0xA11CEL);
        /* 每层一个随机的低分辨率格点场，双线性插值放大 */
        final int OCT = 4;
        float[] acc = new float[w * h];
        float amp = 1f, norm = 0f;
        int baseCells = 8;
        for (int o = 0; o < OCT; o++) {
            int cw = baseCells << o;
            int ch = Math.max(2, cw / 2);
            float[] grid = new float[(cw + 1) * (ch + 1)];
            for (int i = 0; i < grid.length; i++) grid[i] = rnd.nextFloat();
            for (int y = 0; y < h; y++) {
                float gy = y / (float) (h - 1) * ch;
                int y0 = (int) gy; if (y0 >= ch) y0 = ch - 1;
                float fy = gy - y0;
                for (int x = 0; x < w; x++) {
                    /* 经度方向环回 → 全景接缝无缝 */
                    float gx = x / (float) w * cw;
                    int x0 = (int) gx; if (x0 >= cw) x0 = cw - 1;
                    float fx = gx - x0;
                    int x1 = (x0 + 1) % cw;
                    float a = grid[y0 * (cw + 1) + x0];
                    float b = grid[y0 * (cw + 1) + x1];
                    float c = grid[(y0 + 1) * (cw + 1) + x0];
                    float d = grid[(y0 + 1) * (cw + 1) + x1];
                    float top = a + (b - a) * fx;
                    float bot = c + (d - c) * fx;
                    acc[y * w + x] += amp * (top + (bot - top) * fy);
                }
            }
            norm += amp;
            amp *= 0.5f;
        }
        for (int i = 0; i < out.length; i++) out[i] = acc[i] / norm;
    }

    /** 星云着色: 把噪声映射成极低对比度的蓝紫/青绿，只提亮暗部。 */
    static int addNebula(int c, float n) {
        if (n <= 0.52f) return c;                       /* 一半区域不加，保持干净 */
        float t = (n - 0.52f) / 0.48f;                  /* 0..1 */
        t = t * t * NEBULA_STRENGTH;                    /* 平方 → 边缘柔和 */
        /* 双色相: 蓝紫 ↔ 青绿，按噪声自身再分一次 */
        float hue = (n * 7.3f) % 1f;
        int tint = hue < 0.6f ? 0xFF2A1E4A : 0xFF14343A;
        return mix(c, tint, t);
    }

    /* ==================== 银河带 ==================== */

    /**
     * 该像素的银河密度(0=远离银道面, 1=正对银道面中心)。
     *
     * <p>银道面在等距柱状图里是一条倾斜的大圆。用标准银道变换:
     * 赤道坐标 → 银道坐标，取银纬 lat，密度 = exp(-(lat/width)²)。
     */
    static float galacticDensity(float x, float y, int w, int h) {
        /* 像素 → 单位球方向(与 EnvSphere.build 的顶点映射同源: 经度0 → -Z) */
        float u = x / w;
        float v = y / (float) (h - 1);
        double phi = v * Math.PI;
        double lon = u * 2.0 * Math.PI;
        double sx = Math.sin(phi) * Math.sin(lon);
        double sy = Math.cos(phi);
        double sz = -Math.sin(phi) * Math.cos(lon);

        /* 银道极点方向(赤道坐标, 近似): 银河北极 RA=192.859°, Dec=+27.128° */
        double raP = Math.toRadians(192.859);
        double decP = Math.toRadians(27.128);
        double px = Math.cos(decP) * Math.cos(raP);
        double py = Math.sin(decP);
        double pz = Math.cos(decP) * Math.sin(raP);

        /* 银纬 = 90° - 与银极的夹角 */
        double dot = sx * px + sy * py + sz * pz;
        if (dot > 1) dot = 1;
        if (dot < -1) dot = -1;
        double latDeg = 90.0 - Math.toDegrees(Math.acos(dot));
        double latAbs = Math.abs(latDeg);

        double widthRad = GALACTIC_WIDTH_DEG;
        double d = latAbs / widthRad;
        double density = Math.exp(-d * d);
        return (float) (density * GALACTIC_STRENGTH);
    }

    /** 银河带着色: 在底色上叠一层暗蓝白，带轻微尘埃纹理。 */
    static int addGalactic(int c, float gal, float noise) {
        /* 尘埃: 用噪声做明暗不均，避免整条带子太"平" */
        float dust = 0.72f + 0.56f * (noise - 0.5f);
        float t = gal * dust;
        if (t <= 0f) return c;
        return mix(c, 0xFF3A4460, Math.min(0.85f, t));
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