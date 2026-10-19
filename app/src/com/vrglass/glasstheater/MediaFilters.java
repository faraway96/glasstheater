package com.vrglass.glasstheater;

import java.util.Locale;

/**
 * 逆向/分析产物路径过滤 —— 全仓**单一判据源**(REV-CLEAN P1-1, 2026-10-13)。
 *
 * <p>背景: {@code MediaStore.Video} 表被**三处**消费, 此前只有 {@code DeskMedia} 一处带路径过滤,
 * {@code MainActivity}(App 主界面 / LAUNCHER 入口)与 {@code GlassService}(2D 待机页媒体卡)
 * 仅有扩展名白名单 —— 而扩展名白名单挡不住 `.mp4` 形态的逆向素材
 * ({@code apk_work/rev/apk_extract/res/*.mp4}, 华为 {@code com.huawei.vrhandle} 解包产物,
 * 位于 /sdcard 会被 MediaStore 索引, 2026-10-13 实测确在库内)。三处现统一走本类,
 * 避免「同名逻辑多处副本各自漂移」(本项目反复栽过的坑)。
 *
 * <p>判据 = **路径中的完整目录段**匹配(不是子串、不是文件名):
 * <pre>
 *   排除: /sdcard/apk_work/x.mp4           /sdcard/a/apk_work/b/c.mp4
 *   保留: /sdcard/Download/my_apk_workshop.mp4   (段名不同)
 *         /sdcard/DCIM/apk_work_backup/v.mp4     (前缀非完整段)
 *         /sdcard/Movies/apk_work.mp4            (目录名出现在文件名)
 *         /sdcard/Download/apk-work/x.mp4        (不是 apk_work)
 * </pre>
 *
 * <p><b>SQL 与 Java 同源</b>: {@link #SELECTION} / {@link #selectionArgs()} 由
 * {@link #EXCLUDE_DIRS} 唯一推出 —— 占位符数、参数数、通配转义均由同一张表决定,
 * 结构上不可能漂移。
 *
 * <p>⚠️ <b>`_` 不是字面量</b>: SQLite 的 {@code LIKE} 里 {@code _} 是**单字符通配**。
 * 若直接写 {@code LIKE '%/apk_work/%'}, 则 {@code apk-work} / {@code apkXwork} 目录
 * 也会被误杀 —— 那是「误杀用户合法视频」红线。故 {@link #selectionArgs()} 显式做
 * {@code \_} 转义并配 {@code ESCAPE '\'}, 使 SQL 与 Java 的 {@code contains("/apk_work/")}
 * **逐例等价**(本类单测 + 真 sqlite3 引擎交叉验证双重钉住)。
 *
 * <p>⚠️ <b>大小写</b>: SQLite {@code LIKE} 对 ASCII 大小写不敏感, 而本机 /sdcard 存储
 * **实测大小写不敏感**({@code /AICODE} 与 {@code /Aicode} 命中同一目录)——故 Java 侧
 * 同样 {@code toLowerCase(Locale.US)}, 两侧一致排除 {@code /sdcard/APK_WORK/}。
 */
public final class MediaFilters {

    /**
     * 被排除的目录名(小写、不含分隔符)。**新增/删除只需改这一处** ——
     * SQL selection、参数表、Java 判定三者随之同步。
     */
    public static final String[] EXCLUDE_DIRS = {
            "apk_work",           // 逆向解包/分析产物(vrhandle 8 个 mp4 即在此)
            "assets_vr",          // 项目资产目录(不应出现在 /sdcard 媒体库)
            ".search_tmp",        // 检索/抓取临时产物
            "dev_distort_shots",  // 畸变标定截图
    };

    /** SQLite 通配转义符(与 {@link #ARG_ESCAPE} 配套)。 */
    private static final char ARG_ESCAPE = '\\';

    /** 与 {@link #EXCLUDE_DIRS} 同源生成, 供三处 query 的 selection 形参直接使用。 */
    public static final String SELECTION;

    /** 与 {@link #SELECTION} 严格一一对应的参数表(私有, 对外给副本)。 */
    private static final String[] ARGS;

    static {
        StringBuilder sb = new StringBuilder();
        ARGS = new String[EXCLUDE_DIRS.length];
        for (int i = 0; i < EXCLUDE_DIRS.length; i++) {
            if (i > 0) sb.append(" AND ");
            sb.append(android.provider.MediaStore.Video.Media.DATA)
                    .append(" NOT LIKE ?")
                    .append(" ESCAPE '").append(ARG_ESCAPE).append('\'');
            ARGS[i] = "%/" + escapeLike(EXCLUDE_DIRS[i]) + "/%";
        }
        SELECTION = sb.toString();
    }

    private MediaFilters() { }

    /**
     * {@link #SELECTION} 的参数副本。每次查询取新副本, 防调用方改动共享数组
     * (参数若被就地改动 → 过滤静默失效, 这类事故最难查)。
     */
    public static String[] selectionArgs() { return ARGS.clone(); }

    /**
     * 路径是否落在排除目录内(true = 应排除)。null / 空串视为**不排除**。
     *
     * <p>归一化: 反斜杠→斜杠(兼容 Windows 风格样本) + 小写(对齐 SQLite LIKE 的
     * ASCII 大小写不敏感); 再前置补 {@code '/'} 后按 {@code "/"+dir+"/"} 做
     * **完整目录段**匹配(故 `my_apk_workshop` / `apk_work_backup` / `apk-work`
     * 都不会命中)。
     */
    public static boolean isExcludedPath(String path) {
        if (path == null || path.length() == 0) return false;
        String p = "/" + path.replace('\\', '/').toLowerCase(Locale.US);
        for (int i = 0; i < EXCLUDE_DIRS.length; i++) {
            if (p.contains("/" + EXCLUDE_DIRS[i] + "/")) return true;
        }
        return false;
    }

    /**
     * SQLite LIKE 通配转义: 转义符自身与 {@code _}/{@code %} 均需加前缀
     * (配合 {@code ESCAPE '\'}), 使该参数按**字面量**匹配而非通配匹配。
     */
    /* ==================== 视频扩展名白名单(全仓单一判据源) ==================== */

    /**
     * MediaStore video 表还会被 MediaScanner **误收**非视频文件
     * (实测: index.ts 以 video/mp2ts 入库) —— 对这类样本, MIME 约束无效,
     * 只能按**扩展名白名单**二次过滤。
     *
     * <p>白名单**不含 ts**: 含 ts 则上述 index.ts 案例原样保留、用户投诉不解决;
     * 代价 = 真 MPEG-TS 视频不入库(相机/下载源主流为 mp4/mkv, 接受此残差)。
     */
    public static final String[] VIDEO_EXTS = {
            "mp4", "m4v", "mkv", "webm", "avi", "mov", "mpg", "mpeg", "3gp", "3gpp", "wmv", "flv"};

    /**
     * 路径是否命中视频扩展名白名单。null / 无扩展名 / 以点结尾 → false。
     *
     * <p>与 {@link #isExcludedPath} **串联使用**: 白名单挡不住 apk_work/rev/*.mp4
     * (它们本身就是 .mp4), 必须有后者的目录段过滤兜底。
     */
    public static boolean isVideoPath(String p) {
        if (p == null) return false;
        int dot = p.lastIndexOf('.');
        if (dot < 0 || dot == p.length() - 1) return false;
        String ext = p.substring(dot + 1).toLowerCase(Locale.US);
        for (int i = 0; i < VIDEO_EXTS.length; i++) {
            if (VIDEO_EXTS[i].equals(ext)) return true;
        }
        return false;
    }
    private static String escapeLike(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 4);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == ARG_ESCAPE || c == '_' || c == '%') sb.append(ARG_ESCAPE);
            sb.append(c);
        }
        return sb.toString();
    }
}
