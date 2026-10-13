package com.vrglass.glasstheater.desk;

import android.content.res.AssetManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;

/**
 * assets 位图读取工具(P0)。**DEV-ASSET-CLEAN(2026-10-13): 第三方逆向素材已全量清除**,
 * 本类不再持有任何资产路径常量——原 5 个华为常量(ENV_SPHERE/PANEL_BG/GAZE/SET_CURSOR/
 * RECENTER)全部删除, 3D 桌面改为**全程序化自绘**:
 *   环境球 = {@link EnvSphere#loadProgrammatic()}  (深空渐变+程序化星点, 零素材)
 *   凝视环 = {@link DeskScene#loadGaze()}           (白圆环 Canvas 自绘)
 *   面板底 = {@link DeskScene#panelBase()}          (已自绘, DEV-DESK3D)
 *   开机动画 = 已整体退役(用户指令「开机动画也换掉」)
 * 本类保留为**通用降级缝**: 将来要接自有位图素材时仍从这里进(缺图一律返回 null, 调用方降级)。
 * 打包: build.sh aapt -A $PROJ/assets_vr(assets_vr/ 已清空 → 解压产物零资产条目)。
 * ⚠️历史实测(2026-10-08): aapt -A 把 assets_vr 的**内容**落到 APK assets/ 根,
 * AssetManager 实际路径不含 "assets_vr/" 前缀(即 "ui/xxx.png")。
 */
public final class DeskAssets {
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
}
