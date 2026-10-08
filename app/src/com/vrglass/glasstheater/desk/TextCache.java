package com.vrglass.glasstheater.desk;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.util.LruCache;

/**
 * 文字 → GL 纹理缓存(docs/06 §2 TextCache)。
 * Canvas 画到 Bitmap → 上传纹理;LruCache(str|size) 复用,桌面标签/ dock 文字专用。
 * 纹理坐标约定: v 向下(Bitmap 原点左上), Panel 绘制时已按此展开。
 */
public final class TextCache {
    private static final int CACHE_SIZE = 24;   // 条目数(桌面标签总量很小)

    /** 一条缓存:纹理 id + 宽高(米制外由调用方定,这里给像素) */
    public static class Entry {
        public final int tex;
        public final int w, h;
        Entry(int tex, int w, int h) { this.tex = tex; this.w = w; this.h = h; }
    }

    private static final LruCache<String, Entry> sCache =
            new LruCache<String, Entry>(CACHE_SIZE) {
                @Override protected void entryRemoved(boolean evicted, String key,
                        Entry oldV, Entry newV) {
                    if (evicted && oldV != null) deleteTex(oldV.tex);
                }
            };

    private TextCache() { }

    /** 取文字纹理(无则现画)。失败返回 null(调用方跳过该文字)。 */
    public static Entry get(String str, float sizePx, int color) {
        String key = str + "|" + (int) sizePx + "|" + color;
        synchronized (sCache) {
            Entry e = sCache.get(key);
            if (e != null) return e;
            e = render(str, sizePx, color);
            if (e != null) sCache.put(key, e);
            return e;
        }
    }

    private static Entry render(String str, float sizePx, int color) {
        if (str == null || str.length() == 0) return null;
        try {
            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            p.setTextSize(sizePx);
            p.setColor(color);
            p.setTypeface(Typeface.DEFAULT_BOLD);
            float m = 8f;                                    // 四边留白防裁剪
            float w = p.measureText(str) + m * 2;
            Paint.FontMetricsInt fm = p.getFontMetricsInt();
            float h = (fm.descent - fm.ascent) + m * 2;
            int bw = Math.max(2, (int) Math.ceil(w));
            int bh = Math.max(2, (int) Math.ceil(h));
            Bitmap b = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(b);
            c.drawText(str, m, m - fm.ascent, p);
            int tex = DeskGL.bitmapToTexture(b);
            b.recycle();
            if (tex == 0) return null;
            return new Entry(tex, bw, bh);
        } catch (Throwable t) {
            return null;
        }
    }

    private static void deleteTex(int tex) {
        // LruCache 回收发生在任意线程;GL 删除必须 GL 线程 → 丢给 DeskGL 帧前删除队列
        DeskGL.deleteTextureLater(tex);
    }
}
