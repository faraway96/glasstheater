package com.vrglass.glasstheater;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * DEV-V1UX(P1-10): 播放历史/继续观看(DES-02 §1.2 P1,§4 #12)。
 * SharedPreferences 存最近 5 条 {path,title,position,duration},同 path 去重置顶。
 * 写入点:GlassPlayActivity.onStop;读取点:影院 tab「继续观看」区。失败全部静默(不阻塞播放)。
 */
public final class PlayHistory {
    private static final String FILE = "playhist";
    private static final String KEY = "items";
    private static final int MAX = 5;

    private PlayHistory() { }

    /** 记录一条(pos/dur 单位 ms;dur<=0 时存 0) */
    public static void record(Context c, String path, String title, long pos, long dur) {
        if (path == null || path.length() == 0) return;
        try {
            JSONArray arr = new JSONArray(read(c));
            JSONArray out = new JSONArray();
            JSONObject it = new JSONObject();
            it.put("p", path);
            it.put("t", title == null ? path : title);
            it.put("pos", Math.max(0, pos));
            it.put("dur", Math.max(0, dur));
            out.put(it);
            for (int i = 0; i < arr.length() && out.length() < MAX; i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                if (path.equals(o.optString("p"))) continue;   // 去重(旧的丢弃,新条目置顶)
                out.put(o);
            }
            c.getApplicationContext().getSharedPreferences(FILE, Context.MODE_PRIVATE)
                    .edit().putString(KEY, out.toString()).commit();
        } catch (Throwable ignored) { }
    }

    /** 最近 n 条:[[path,title,positionMs,durationMs], ...] 置顶在前;异常返回空数组 */
    public static String[][] latest(Context c, int n) {
        try {
            JSONArray arr = new JSONArray(read(c));
            int k = Math.min(n, arr.length());
            String[][] out = new String[k][];
            for (int i = 0; i < k; i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) { out[i] = new String[]{"", "", "0", "0"}; continue; }
                out[i] = new String[]{
                        o.optString("p"), o.optString("t"),
                        String.valueOf(o.optLong("pos")), String.valueOf(o.optLong("dur"))};
            }
            return out;
        } catch (Throwable t) {
            return new String[0][];
        }
    }

    private static String read(Context c) {
        try {
            return c.getApplicationContext()
                    .getSharedPreferences(FILE, Context.MODE_PRIVATE).getString(KEY, "[]");
        } catch (Throwable t) { return "[]"; }
    }
}
