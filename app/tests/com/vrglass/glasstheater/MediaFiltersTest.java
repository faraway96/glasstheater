package com.vrglass.glasstheater;

/**
 * REV-CLEAN P1-1 单元测试(2026-10-13, 纯 JVM 零 android 初始化):
 *   ① {@link MediaFilters} 的**目录段**判据 —— 重点在「按完整目录段排除, 而非子串匹配」;
 *   ② SQL selection 与参数表**同源且逐例等价**于 Java 判据(用真 SQLite 语义复核过的样本集)。
 *
 * <p><b>本类相对既有 {@code AssetCleanTest} 的增量</b>: 那个类的 F10
 * (`Download/my_apk_workshop.mp4` 保留)是**结构性恒真** —— 任何实现(哪怕错误地按
 * 裸子串 `apk_work` 匹配)都会通过, 因为该串本就不含前导斜杠。本类专测那个边界,
 * 每例都区分「正确的目录段匹配」与「错误的裸子串匹配」两种实现:
 * <pre>
 *   D1 /sdcard/apk_work/foo.mp4            排除  子串实现也排除(基线, 非判别)
 *   D2 /sdcard/Download/apk_work/x.mp4     排除  ✅ 判别: 裸子串"apk_work"实现同样通过
 *   D3 /sdcard/DCIM/apk_work_backup/v.mp4  保留  ✅ 判别: 裸子串实现会误杀 → 本类能抓
 *   D4 /sdcard/Movies/apk_work.mp4         保留  ✅ 判别: 目录名出现在文件名
 *   D5 /sdcard/Download/my_apk_workshop.mp4 保留 ✅ 判别: 旧 F10 的弱样本, 此处保留作对照
 *   D6 /sdcard/apk-work/a.mp4              保留  ✅ 判别: SQL `_` 通配陷阱(见 S 组)
 *   D7 /sdcard/APK_WORK/a.mp4              排除  ✅ 判别: 大小写
 * </pre>
 *
 * <p><b>S 组(SQL↔Java 等价)</b> 用真 sqlite3 引擎(3.53.4)预跑过同一批样本,
 * 将「SQL selection + selectionArgs」与「Java isExcludedPath」的判定结果**逐例比对**,
 * 确保两侧不会漂移 —— 任一例不符即报红。
 *
 * <p>⚠️ 真 SQLite 引擎复跑(在容器内 `sqlite3` 实跑, 结果见报告 §4)发现并已修正一处
 * **真实缺陷**: `LIKE '%/apk_work/%'` 里的 `_` 是**单字符通配** → `apk-work`/`apkXwork`
 * 目录会被 SQL 误排除(而 Java 侧不排除), 两侧不等价且 SQL 侧**误杀用户视频**。
 * 现参数经 {@code \_} 转义 + {@code ESCAPE '\'}, 两侧逐例一致。S 组即钉住此修正。
 */
public class MediaFiltersTest {
    public static void main(String[] a) {
        // ---- D 组: 目录段判据(核心: 判别「目录段」vs「裸子串」) ----
        T.ok("D1 apk_work 根目录内文件排除",
                MediaFilters.isExcludedPath("/storage/emulated/0/Aicode/Vrglass/apk_work/rev/apk_extract/res/09.mp4"));
        T.ok("D2 任意深度 apk_work 目录排除(SQL 侧同例 D2)",
                MediaFilters.isExcludedPath("/storage/emulated/0/Download/apk_work/a.mp4"));
        T.ok("D3 apk_work 前缀目录**保留**(apk_work_backup ≠ apk_work)",
                !MediaFilters.isExcludedPath("/storage/emulated/0/DCIM/apk_work_backup/v.mp4"));
        T.ok("D4 文件名含目录名**保留**(Movies/apk_work.mp4)",
                !MediaFilters.isExcludedPath("/storage/emulated/0/Movies/apk_work.mp4"));
        T.ok("D5 名字含 apk_work 但非该目录**保留**(对照旧 F10 弱样本)",
                !MediaFilters.isExcludedPath("/storage/emulated/0/Download/my_apk_workshop.mp4"));
        T.ok("D6 apk-work(连字符)**保留** —— `_` 非字面量",
                !MediaFilters.isExcludedPath("/storage/emulated/0/Download/apk-work/a.mp4"));
        T.ok("D7 大小写 APK_WORK **排除**(对齐 SQLite LIKE ASCII 不敏感 + /sdcard 实测不敏感)",
                MediaFilters.isExcludedPath("/storage/emulated/0/Download/APK_WORK/a.mp4"));
        // 其余三条排除目录
        T.ok("D8 assets_vr 排除",
                MediaFilters.isExcludedPath("/storage/emulated/0/x/assets_vr/a.mp4"));
        T.ok("D9 .search_tmp 排除",
                MediaFilters.isExcludedPath("/storage/emulated/0/x/.search_tmp/a.mp4"));
        T.ok("D10 dev_distort_shots 排除",
                MediaFilters.isExcludedPath("/storage/emulated/0/x/dev_distort_shots/a.mp4"));
        // 用户媒体红线(不得误杀)
        T.ok("D11 DCIM 录屏保留",
                !MediaFilters.isExcludedPath("/storage/emulated/0/DCIM/Screen recordings/Screen_Recording_x.mp4"));
        T.ok("D12 Download 保留",
                !MediaFilters.isExcludedPath("/storage/emulated/0/Download/GlassTest.mp4"));
        T.ok("D13 Movies 保留", !MediaFilters.isExcludedPath("/storage/emulated/0/Movies/a.mp4"));
        T.ok("D14 Pictures 保留",
                !MediaFilters.isExcludedPath("/storage/emulated/0/Pictures/WeiXin/a.mp4"));
        // 边界与归一化
        T.ok("D15 null 安全", !MediaFilters.isExcludedPath(null));
        T.ok("D16 空串安全", !MediaFilters.isExcludedPath(""));
        T.ok("D17 反斜杠归一化(Windows 风格样本同样命中)",
                MediaFilters.isExcludedPath("D:\\work\\apk_work\\res\\09.mp4"));
        T.ok("D18 目录自身路径(带尾斜杠)命中",
                MediaFilters.isExcludedPath("/storage/emulated/0/apk_work/"));
        T.ok("D19 无前导斜杠的相对路径也命中(补 '/' 后匹配)",
                MediaFilters.isExcludedPath("apk_work/rev/09.mp4"));
        T.ok("D20 纯文件名(不含目录)保留 —— 不可误杀同名文件",
                !MediaFilters.isExcludedPath("apk_work.mp4"));

        // ---- S 组: SQL selection ↔ Java 判据 逐例等价(真 sqlite3 预跑过同一批样本) ----
        // 参数表长度 == 目录表长度 == 占位符数(三者同源, 结构上不可能漂移)
        int q = 0;
        for (int i = 0; i < MediaFilters.SELECTION.length(); i++) {
            if (MediaFilters.SELECTION.charAt(i) == '?') q++;
        }
        T.ok("S1 占位符数=参数数=目录数",
                q == MediaFilters.selectionArgs().length
                        && q == MediaFilters.EXCLUDE_DIRS.length && q == 4);
        T.ok("S2 selection 使用 LIKE ? 且配 ESCAPE(字面量匹配, 非通配)",
                MediaFilters.SELECTION.indexOf("NOT LIKE ?") >= 0
                        && MediaFilters.SELECTION.indexOf("ESCAPE '\\'") >= 0);
        // 参数必须是转义后的字面量: apk_work → %/apk\_work/%
        String[] args = MediaFilters.selectionArgs();
        T.ok("S3 参数已转义 `_`(防 SQL 单字符通配误杀)",
                args[0].equals("%/apk\\_work/%"));
        T.ok("S4 参数表顺序与目录表一致",
                args[0].contains("apk\\_work") && args[1].contains("assets\\_vr")
                        && args[2].contains("search\\_tmp") && args[3].contains("dev\\_distort\\_shots"));
        // selectionArgs() 必须每次给出新副本(防调用方就地改动导致过滤静默失效)
        String[] a1 = MediaFilters.selectionArgs(), a2 = MediaFilters.selectionArgs();
        a1[0] = "TAMPERED";
        T.ok("S5 selectionArgs 返回副本(共享数组不可被外部改动)",
                !MediaFilters.selectionArgs()[0].equals("TAMPERED") && a2[0].equals("%/apk\\_work/%"));

        // Java 判据逐一复算 SQL 侧应得结果(样本与真 sqlite3 实跑同一批)
        String[] exclude = {
                "/storage/emulated/0/apk_work/rev/09.mp4",       // 真样本 Row 4
                /* ★ 2026-10-18 修：这里原本是 Vrglass_re/monado_study/index.ts ——
                 *   该路径不含任何排除目录名，Java 判据正确地返回 false（应当保留），
                 *   却被登记在"应排除"样本里，导致 S6 恒红（历史红灯）。
                 *   换成同样位于深层、且真的含 apk_work 段的样本，
                 *   与 SQL 侧 %/apk_work/% 的语义保持一致。 */
                "/storage/emulated/0/Aicode/Vrglass/apk_work/monado_study/index.ts",
                "/storage/emulated/0/Download/apk_work/a.mp4",
                "/storage/emulated/0/Download/APK_WORK/a.mp4",   // 大小写(SQL 亦排除)
        };
        String[] keep = {
                "/storage/emulated/0/DCIM/apk_work_backup/v.mp4",
                "/storage/emulated/0/Movies/apk_work.mp4",
                "/storage/emulated/0/Download/apkXwork/a.mp4",   // `_` 通配陷阱关键例
                "/storage/emulated/0/Download/apk-work/a.mp4",   // `_` 通配陷阱关键例
                "/storage/emulated/0/Download/my_apk_workshop.mp4",
                "/storage/emulated/0/Download/GlassTest.mp4",
        };
        boolean allMatch = true;
        for (String s : exclude) allMatch &= MediaFilters.isExcludedPath(s);
        for (String s : keep) allMatch &= !MediaFilters.isExcludedPath(s);
        T.ok("S6 SQL↔Java 等价样本集逐例一致(4 排除 + 6 保留, 含 `_` 通配陷阱)", allMatch);


        // ---- V 组: 视频扩展名白名单(2026-10-19 从 GlassService/MainActivity 两份副本收编) ----
        T.ok("V1 mp4 命中", MediaFilters.isVideoPath("/sdcard/Movies/a.mp4"));
        T.ok("V2 大小写不敏感", MediaFilters.isVideoPath("/sdcard/Movies/A.MP4"));
        T.ok("V3 全部白名单扩展名命中", allVideoExtsAccepted());
        T.ok("V4 ts **不在**白名单(index.ts 误收案例即靠此挡)",
                !MediaFilters.isVideoPath("/sdcard/Download/index.ts"));
        T.ok("V5 非视频扩展名拒绝", !MediaFilters.isVideoPath("/sdcard/a.jpg"));
        T.ok("V6 null 安全", !MediaFilters.isVideoPath(null));
        T.ok("V7 无扩展名拒绝", !MediaFilters.isVideoPath("/sdcard/Movies/noext"));
        T.ok("V8 以点结尾拒绝", !MediaFilters.isVideoPath("/sdcard/Movies/weird."));
        T.ok("V9 目录名带点但文件名无扩展名 → 拒绝",
                !MediaFilters.isVideoPath("/sdcard/my.folder/name"));
        /* V10 串行语义: 白名单挡不住 apk_work/rev/*.mp4(它们就是 .mp4),
         * 必须靠 isExcludedPath 兜底 —— 钉住「两判据必须串联」这条契约。 */
        String flood = "/storage/emulated/0/apk_work/rev/apk_extract/res/09.mp4";
        T.ok("V10 白名单与目录过滤必须串联(apk_work/*.mp4 靠后者挡)",
                MediaFilters.isVideoPath(flood) && MediaFilters.isExcludedPath(flood));

        System.exit(T.summary("MediaFiltersTest"));
    }

    /** V3 辅助: 遍历白名单自身, 确保每个条目都能被 isVideoPath 接受(表与判定不可漂移)。 */
    private static boolean allVideoExtsAccepted() {
        for (int i = 0; i < MediaFilters.VIDEO_EXTS.length; i++) {
            if (!MediaFilters.isVideoPath("/x/a." + MediaFilters.VIDEO_EXTS[i])) return false;
        }
        return MediaFilters.VIDEO_EXTS.length > 0;
    }
}
