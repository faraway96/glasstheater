package com.vrglass.glasstheater.desk;

import android.content.res.AssetManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * assets_vr 资产通路(P0)。文件名带华为版本后缀, 以 assets_vr/ 实际清单为准,
 * 常量在此固化一处;缺图一律降级(返回 null, 调用方落纯色纹理), 不抛异常。
 * 打包: build.sh aapt 已加 -A $PROJ/assets_vr。
 * ⚠️实测(2026-10-08): aapt -A 把 assets_vr 的**内容**落到 APK assets/ 根,
 * AssetManager 实际路径不含 "assets_vr/" 前缀(即 "ui/background_1.png"), 本类已按实际固化。
 */
public final class DeskAssets {
    // 实测清单固化的关键资产(docs/06 §8 的文件名与实际略有出入, 此处为准)
    public static final String ENV_SPHERE = "env/cam20_R_144.png";
    public static final String PANEL_BG   = "ui/background_1.png";
    public static final String GAZE       = "ui/Gaze_1.png";
    public static final String SET_CURSOR = "ui/HVRSetCursor_1.png";
    public static final String RECENTER   = "ui/res_new_recenter_1.png";

    private DeskAssets() { }

    /** 读 Bitmap;失败返回 null(调用方降级)。 */
    public static Bitmap readBitmap(AssetManager am, String path) {
        if (am == null || path == null) return null;
        try {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inPreferredConfig = Bitmap.Config.ARGB_8888;
            return BitmapFactory.decodeStream(am.open(path), null, o);
        } catch (Throwable t) {
            android.util.Log.w("DeskAssets", "readBitmap fail: " + path + " " + t);
            return null;
        }
    }

    /** 读 Bitmap(ARGB_4444, 序列帧省内存;docs/06 §7)。失败返回 null。 */
    public static Bitmap readBitmap4444(AssetManager am, String path) {
        if (am == null || path == null) return null;
        try {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inPreferredConfig = Bitmap.Config.ARGB_4444;
            Bitmap b = BitmapFactory.decodeStream(am.open(path), null, o);
            if (b != null && b.getConfig() != Bitmap.Config.ARGB_4444) {
                Bitmap r = b.copy(Bitmap.Config.ARGB_4444, false);
                b.recycle();
                return r;
            }
            return b;
        } catch (Throwable t) {
            android.util.Log.w("DeskAssets", "readBitmap4444 fail: " + path + " " + t);
            return null;
        }
    }

    /** 读 Bitmap 并缩到 maxDim 内(P4 序列帧/大图省内存用);失败返回 null。 */
    public static Bitmap readBitmapScaled(AssetManager am, String path, int maxDim) {
        Bitmap b = readBitmap(am, path);
        if (b == null) return null;
        int w = b.getWidth(), h = b.getHeight();
        int m = w > h ? w : h;
        if (m <= maxDim) return b;
        float s = maxDim / (float) m;
        Bitmap r = Bitmap.createScaledBitmap(b, Math.max(1, (int) (w * s)),
                Math.max(1, (int) (h * s)), true);
        if (r != b) b.recycle();
        return r;
    }

    public static boolean exists(AssetManager am, String path) {
        if (am == null) return false;
        try {
            am.open(path).close();
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * boot_anim 帧序列:目录内文件名形如 VRbootinganimation_000_370.png,
     * 中段数字非顺序索引 → 列目录后按 3 位序号自然排序, 返回完整路径数组。
     */
    public static String[] listBootAnim(AssetManager am) {
        final String dir = "boot_anim";
        List<String> out = new ArrayList<String>();
        try {
            String[] names = am.list(dir);
            if (names != null) {
                for (String n : names) if (n.endsWith(".png")) out.add(n);
            }
        } catch (Throwable t) {
            android.util.Log.w("DeskAssets", "listBootAnim fail " + t);
        }
        Collections.sort(out, new Comparator<String>() {
            @Override public int compare(String a, String b) {
                return seqOf(a) - seqOf(b);
            }
            private int seqOf(String n) {
                // VRbootinganimation_%03d_%d.png → 取下划线分段的第一段数字
                int i = n.indexOf('_'), j = n.indexOf('_', i + 1);
                if (i < 0 || j < 0) return 0;
                try {
                    return Integer.parseInt(n.substring(i + 1, j));
                } catch (Throwable t) { return 0; }
            }
        });
        String[] r = new String[out.size()];
        for (int i = 0; i < out.size(); i++) r[i] = dir + "/" + out.get(i);
        return r;
    }
}
