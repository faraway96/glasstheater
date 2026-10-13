package com.vrglass.glasstheater;

/**
 * DES-09 批次 A: XR 运行环境自检的**纯函数层**(无任何 Android API → 纯 JVM 可测)。
 *
 * 职责: 把 Shizuku 通道读回的命令原文, 解析为「已达 / 未达 / 不适用 / 读不到」四态, 并汇总 L1/L2/L3。
 * 判据口径与 tools/gt_xr_shell_preflight.sh **同源**, 单边漂移防线见下方各常量注释:
 *   · :245  deviceidle 白名单用 `,<pkg>,` 子串匹配
 *   · :277-290 bucket 只接受**纯数字单行**(错误栈里也含数字, 必须排除), 判据 `<= 10` 且**不降级**
 *   · :230-234 「命令返回成功但值未变」= 静默无效 → 故本层**绝不看 rc**, 只认回读值
 * 本文件**零写入**: 不含任何 set/+/whitelist- 路径, 批次 A 全程只读。
 *
 * 硬约束: 禁 lambda(ecj); 无 public static 可变字段(VER-02 刹车令)。
 */
public final class XrEnvParse {

    // ================= 常量与判据(与 gt_xr_shell_preflight.sh 同源) =================

    /** 活跃度档位达标上限(AOSP: EXEMPTED=5 / ACTIVE=10)。**数值 <= 10 即达标, 不要求恒等于 10**。 */
    public static final int BUCKET_MAX = 10;
    /** AOSP AppStandbyBucket 常量, 仅用于 L3 人话注解。 */
    public static final int BUCKET_EXEMPTED = 5;
    public static final int BUCKET_ACTIVE = 10;

    /** 四态。 */
    public static final int ST_OK = 0;        // 已达
    public static final int ST_MISSING = 1;   // 未达(需补)
    public static final int ST_NA = 2;        // 不适用(不计入分母, 不报失败)
    public static final int ST_UNREAD = 3;    // 读不到(通道/命令异常)

    /** 四项固定顺序(与设计稿 §3.2 [2] 同序: 后台运行 → 省电白名单 → 活跃度档位 → 悬浮窗)。 */
    public static final int ITEM_RUN_ANY_IN_BACKGROUND = 0;
    public static final int ITEM_DEVICEIDLE_WHITELIST = 1;
    public static final int ITEM_STANDBY_BUCKET = 2;
    public static final int ITEM_SYSTEM_ALERT_WINDOW = 3;

    /** L2 计数用的四项人话译名(零术语, 不含 appops/bucket/deviceidle)。 */
    public static final String[] ITEM_LABELS = {
            "后台运行", "省电白名单", "活跃度档位", "悬浮窗"
    };
    /** L3 技术明细用的命令级名(排障区可给术语, 设计稿 §2.3 豁免)。 */
    public static final String[] ITEM_TECH = {
            "RUN_ANY_IN_BACKGROUND", "deviceidle whitelist", "standby bucket", "SYSTEM_ALERT_WINDOW"
    };

    /**
     * 包是否**架构上声明过** SYSTEM_ALERT_WINDOW。
     * 壳包未声明 → appops 对该 op 是**静默 no-op**(实测: 写 rc=0 且 stdout 空, 回读仍 default),
     * 故不对壳包发问、显示「不适用」, 既不计入分母也不报失败(设计稿 §2.1 / §5 红线 6)。
     * 常量表而非读 Manifest —— 与 GlassService.XR_RUNTIME_PKG 定案同为硬编码, 避免额外 PackageManager 依赖。
     * 单源注记: runtime=true / 壳=false, 与 dumpsys package 实测一致(见报告 §4)。
     */
    public static boolean pkgDeclaresSaw(boolean isRuntime) {
        return isRuntime;
    }

    // ================= 单项解析(纯函数; 入参=命令原文, 出参=四态) =================

    /**
     * 解析 `cmd appops get <pkg> RUN_ANY_IN_BACKGROUND` / `... SYSTEM_ALERT_WINDOW` 回显。
     *
     * 两种回显形态**都要覆盖**(设计稿 §3.4, 本轮设备实测两种均出现):
     *   ① `<OP>: allow`            —— 普通包级 op
     *   ② `Uid mode: <OP>: allow`  —— uid 级 op(本轮实测 COARSE_LOCATION 即此形态)
     * 达标 = mode 为 `allow`(或 `foreground`)。
     *
     * **绝不以 rc/命令成功判成功** —— 静默无效只能靠回读抓(设计稿 §3.4)。
     * 注意先剥 `;` 之后的内容: 实测值形如 `allow; duration=+12m28s714ms`, 不能整串比较。
     */
    public static int parseAppOp(String raw, String op) {
        if (raw == null || op == null) return ST_UNREAD;
        String line = null;
        String[] lines = raw.split("\n");
        for (int i = 0; i < lines.length; i++) {
            String t = lines[i].trim();
            // 精确匹配 `OP:` 或 `Uid mode: OP:`, 避免 SAW 误命中 RUN_ANY_IN_BACKGROUND 之类子串
            if (t.startsWith(op + ":") || t.startsWith("Uid mode: " + op + ":")) { line = t; break; }
        }
        if (line == null) return ST_UNREAD;
        // 只取 `OP:` 之后、`;` 之前的首个 token
        int v = line.indexOf(op + ":") + op.length() + 1;
        String rest = line.substring(v).trim();
        int semi = rest.indexOf(';');
        if (semi >= 0) rest = rest.substring(0, semi);
        rest = rest.trim();
        if (rest.startsWith("allow") || rest.startsWith("foreground")) return ST_OK;
        // default / ignore / deny / 空 —— 一律「未达」
        return ST_MISSING;
    }

    /**
     * 解析 `cmd deviceidle whitelist` 全量输出。
     * 匹配 `,<pkg>,` 子串(与脚本 :245 同款 —— 用前后逗号锚定, 防 `...glasstheater.xr` 误命中 `...glasstheater`)。
     */
    public static int parseDozeWhitelist(String raw, String pkg) {
        if (raw == null || pkg == null) return ST_UNREAD;
        if (raw.indexOf("," + pkg + ",") >= 0) return ST_OK;
        // 输出正常读到(非空)但没命中 → 未达; 空输出 → 读不到
        return raw.trim().isEmpty() ? ST_UNREAD : ST_MISSING;
    }

    /**
     * 解析 `am get-standby-bucket <pkg>`。
     * **只接受「纯数字单行」**: 实测不存在包返回 rc=255 + 含数字的异常栈
     * (`Cannot get standby bucket for non existent package`), 必须排除(脚本 :279-284 同款)。
     * 达标 = 数值 `<= BUCKET_MAX(10)`; 返回的 int[]{状态, 数值}(数值 -1 表示无)。
     */
    public static int[] parseStandbyBucket(String raw) {
        int[] out = new int[] { ST_UNREAD, -1 };
        if (raw == null) return out;
        String s = raw.trim();
        if (s.isEmpty()) return out;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch < '0' || ch > '9') return out;   // 含任何非数字 → 不是纯数字单行 → 读不到
        }
        int n;
        try { n = Integer.parseInt(s); } catch (Throwable t) { return out; }
        out[1] = n;
        out[0] = (n <= BUCKET_MAX) ? ST_OK : ST_MISSING;   // <=10 达标; 5 强于 10 → 保持不动, 绝不降级
        return out;
    }

    /**
     * 解析包清单是否声明某权限(`dumpsys package <pkg>` 输出)。
     * 实测: 声明时输出形如 `      android.permission.SYSTEM_ALERT_WINDOW`(带前导空格);
     * 未声明时 grep 无命中(rc=1)。此处按「整行 trim 后等于权限全名」判定, 比子串更严。
     * 注意: 不使用 `grep -c` 的计数输出形态(避免依赖外部管道)。
     */
    public static boolean packageDeclaresPermission(String dumpsysOut, String permFullName) {
        if (dumpsysOut == null || permFullName == null) return false;
        String[] lines = dumpsysOut.split("\n");
        for (int i = 0; i < lines.length; i++) {
            if (lines[i].trim().equals(permFullName)) return true;
        }
        return false;
    }

    // ================= 单项「适用性 + 达标」统一裁决 =================

    /**
     * 单项判定输入(全部来自只读回读原文; 不含任何写面)。
     * raw 为 null 表示该命令没跑或没有回显。
     */
    public static final class Probe {
        /** 包名(doze 白名单需按 `,<pkg>,` 锚定匹配) */
        public String pkg;
        public String runAnyInBackground;
        public String dozeWhitelist;
        public String standbyBucket;
        public String systemAlertWindow;
        /** 该包是否已安装(false → 四项全「不适用」, 先例 GlassService.xrRuntimeInstalled) */
        public boolean installed = true;
        /** 该包是否 runtime 包(runtime 声明了 SAW; 壳包未声明 → SAW「不适用」) */
        public boolean runtime = false;
    }

    /**
     * 裁决单个包的四项 → int[4] (ST_*), 以及达标的**适用项**数。
     *
     * 适用性规则(设计稿 §2.1, **只统计适用项**):
     *   ① 包未安装 → 该包 4 项全 ST_NA(不计入分母, 不报失败)
     *   ② 壳包 SAW → ST_NA(清单未声明, appops 是静默 no-op)
     * 其余按回读值判 ST_OK / ST_MISSING / ST_UNREAD。
     */
    public static int[] judgePackage(Probe p) {
        int[] st = new int[4];
        if (p == null || !p.installed) {
            for (int i = 0; i < 4; i++) st[i] = ST_NA;   // ①
            return st;
        }
        st[ITEM_RUN_ANY_IN_BACKGROUND] =
                parseAppOp(p.runAnyInBackground, ITEM_TECH[ITEM_RUN_ANY_IN_BACKGROUND]);
        st[ITEM_DEVICEIDLE_WHITELIST] = parseDozeWhitelist(p.dozeWhitelist, p.pkg);
        int[] b = parseStandbyBucket(p.standbyBucket);
        st[ITEM_STANDBY_BUCKET] = b[0];
        // ② 壳包 SAW: 架构上不需要 → 不适用(不发问、不写入)
        st[ITEM_SYSTEM_ALERT_WINDOW] = pkgDeclaresSaw(p.runtime)
                ? parseAppOp(p.systemAlertWindow, ITEM_TECH[ITEM_SYSTEM_ALERT_WINDOW])
                : ST_NA;
        return st;
    }

    /** 该包四项里「读不到」的项数(用于区分「通道整体不通」与「单项异常」) */
    public static int unreadCount(int[] states) {
        if (states == null) return 0;
        int n = 0;
        for (int i = 0; i < states.length; i++) if (states[i] == ST_UNREAD) n++;
        return n;
    }

    // ================= 端到端纯管线: 命令原文 → L1/L2/L3 =================

    /**
     * **整条只读自检管线**(纯函数, 无 Android): 命令回读原文 → 裁决 → 汇总 → 三层文案。
     * XrEnvFix 只负责「把命令发出去、把原文捞回来」, 全部判据在本方法内 —— 于是
     * 「喂真实回显原文 → 断言 L1/L2/L3」可在纯 JVM 下端到端测到(见 XrEnvParseTest E1 组)。
     *
     * 入参 raw 为 null 表示该命令没跑/无回显(绝不因此判达标)。
     */
    public static Summary evaluate(String runtimePkg, boolean runtimeInstalled,
                                   String shellPkg,
                                   String rtRunAny, String rtDoze, String rtBucket, String rtSaw,
                                   String shRunAny, String shDoze, String shBucket, String shSaw) {
        Probe rp = new Probe();
        rp.pkg = runtimePkg; rp.runtime = true; rp.installed = runtimeInstalled;
        rp.runAnyInBackground = rtRunAny;
        rp.dozeWhitelist = rtDoze;
        rp.standbyBucket = rtBucket;
        rp.systemAlertWindow = rtSaw;

        Probe sp = new Probe();
        sp.pkg = shellPkg; sp.runtime = false; sp.installed = true;
        sp.runAnyInBackground = shRunAny;
        sp.dozeWhitelist = shDoze;
        sp.standbyBucket = shBucket;
        sp.systemAlertWindow = shSaw;

        int[] rs = judgePackage(rp);
        int[] ss = judgePackage(sp);
        int br = parseStandbyBucket(rtBucket)[1];
        int bs = parseStandbyBucket(shBucket)[1];

        String[] rv = new String[4];
        rv[ITEM_RUN_ANY_IN_BACKGROUND] = modeToken(rtRunAny, ITEM_TECH[ITEM_RUN_ANY_IN_BACKGROUND]);
        rv[ITEM_DEVICEIDLE_WHITELIST] = whitelistToken(rtDoze, runtimePkg);
        rv[ITEM_STANDBY_BUCKET] = br >= 0 ? String.valueOf(br) : "?";
        rv[ITEM_SYSTEM_ALERT_WINDOW] =
                modeToken(rtSaw, ITEM_TECH[ITEM_SYSTEM_ALERT_WINDOW]);

        String[] sv = new String[4];
        sv[ITEM_RUN_ANY_IN_BACKGROUND] = modeToken(shRunAny, ITEM_TECH[ITEM_RUN_ANY_IN_BACKGROUND]);
        sv[ITEM_DEVICEIDLE_WHITELIST] = whitelistToken(shDoze, shellPkg);
        sv[ITEM_STANDBY_BUCKET] = bs >= 0 ? String.valueOf(bs) : "?";
        sv[ITEM_SYSTEM_ALERT_WINDOW] = "—";

        Summary s = summarize(rs, ss, rv, sv, br, bs, runtimePkg, shellPkg);
        // 原始值/数值一并挂在 Summary 上, 供 UI 展示与批次 B 写后回读复用
        s.runtimeValues = rv;
        s.shellValues = sv;
        s.bucketRuntime = br;
        s.bucketShell = bs;
        return s;
    }

    /** 从 appops 回显里取 mode token(仅用于 L3 展示; 裁决走 parseAppOp) */
    public static String modeToken(String raw, String op) {
        if (raw == null || op == null) return "?";
        String[] lines = raw.split("\n");
        for (int i = 0; i < lines.length; i++) {
            String t = lines[i].trim();
            if (t.startsWith(op + ":") || t.startsWith("Uid mode: " + op + ":")) {
                int v = t.indexOf(op + ":") + op.length() + 1;
                String rest = t.substring(v).trim();
                int semi = rest.indexOf(';');
                if (semi >= 0) rest = rest.substring(0, semi);
                return rest.trim();
            }
        }
        return "?";
    }

    /** L3 白名单列的人话 token */
    public static String whitelistToken(String raw, String pkg) {
        if (raw == null || pkg == null) return "?";
        return raw.indexOf("," + pkg + ",") >= 0 ? "在名单" : "不在名单";
    }

    // ================= L1/L2/L3 汇总 =================

    /** 汇总结果: L1 结论 + L2 计数 + L3 明细(与设计稿 §2 三层一一对应)。 */
    public static final class Summary {
        /** 全部适用项达标 */
        public boolean allOk;
        /** 通道未就绪, 根本没检查成 */
        public boolean notChecked;
        /** 适用且达标的项数(N) */
        public int okCount;
        /** 适用项总数(M, **实时算出, 不写死 7**) */
        public int applicable;
        /** 四项各自的适用/达标计数 [ok, total], 用于 L2「后台运行 2/2 · …」 */
        public int[] okByItem = new int[4];
        public int[] totalByItem = new int[4];
        /** 逐包四态: [pkgIndex][item] */
        public int[][] states;
        /** 展示用包名(由调用方注入 —— 保持本类零 Android 依赖) */
        public String runtimePkg = "";
        public String shellPkg = "";
        /** 原始回读值(供 L3 展示与批次 B 写后回读复用); 由 evaluate 填充 */
        public String[] runtimeValues = new String[4];
        public String[] shellValues = new String[4];
        /** 两包 bucket 数值(-1=读不到) */
        public int bucketRuntime = -1;
        public int bucketShell = -1;
        /** L1 文案(零术语) */
        public String l1;
        /** L2 文案(仅计数, 零术语) */
        public String l2;
        /** L3 技术明细(GT.Mono, 可给术语与原始值) */
        public String l3;
    }

    /**
     * 汇总两个包。
     * @param runtimeStates judgePackage(runtimeProbe)
     * @param shellStates   judgePackage(shellProbe)
     * @param runtimeValues 原始回读值(供 L3 展示), 4 项, 可为 null
     * @param shellValues   同上
     * @param bucketRuntime / bucketShell parseStandbyBucket 的数值(-1=无)
     */
    public static Summary summarize(int[] runtimeStates, int[] shellStates,
                                    String[] runtimeValues, String[] shellValues,
                                    int bucketRuntime, int bucketShell) {
        return summarize(runtimeStates, shellStates, runtimeValues, shellValues,
                bucketRuntime, bucketShell, "", "");
    }

    public static Summary summarize(int[] runtimeStates, int[] shellStates,
                                    String[] runtimeValues, String[] shellValues,
                                    int bucketRuntime, int bucketShell,
                                    String runtimePkg, String shellPkg) {
        Summary s = new Summary();
        s.runtimePkg = runtimePkg == null ? "" : runtimePkg;
        s.shellPkg = shellPkg == null ? "" : shellPkg;
        s.states = new int[][] { runtimeStates, shellStates };
        int ok = 0, total = 0;
        for (int item = 0; item < 4; item++) {
            int io = 0, it = 0;
            for (int pi = 0; pi < 2; pi++) {
                int st = s.states[pi][item];
                if (st == ST_NA) continue;          // 不适用: 不进分母
                it++;
                if (st == ST_OK) io++;
            }
            s.okByItem[item] = io;
            s.totalByItem[item] = it;
            ok += io;
            total += it;
        }
        s.okCount = ok;
        s.applicable = total;
        s.allOk = total > 0 && ok == total;
        s.l1 = l1Text(s.allOk, ok, total);
        s.l2 = l2Text(s.okByItem, s.totalByItem);
        s.l3 = l3Text(s.states, runtimeValues, shellValues, bucketRuntime, bucketShell,
                s.runtimePkg, s.shellPkg);
        return s;
    }

    /** L1: 零术语人话结论。M 用实时算出的 applicable。 */
    public static String l1Text(boolean allOk, int ok, int total) {
        if (total <= 0) return "无法检查";
        return allOk ? "运行环境正常(" + ok + "/" + total + ")"
                     : "运行环境待补齐(" + ok + "/" + total + ")";
    }

    /** L2: `后台运行 2/2 · 省电白名单 2/2 · 活跃度档位 2/2 · 悬浮窗 1/1` —— 只有计数, 零术语。 */
    public static String l2Text(int[] okByItem, int[] totalByItem) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 4; i++) {
            if (i > 0) sb.append(" · ");
            sb.append(ITEM_LABELS[i]).append(' ').append(okByItem[i]).append('/').append(totalByItem[i]);
        }
        return sb.toString();
    }

    /**
     * L3 技术明细(排障区可给术语; 设计稿 §2.3 形态)。
     * 形如:
     *   Runtime 包 com.vrglass.glasstheater.xr
     *     后台运行      RUN_ANY_IN_BACKGROUND   allow      已达
     *   壳包 com.vrglass.glasstheater
     *     悬浮窗        SYSTEM_ALERT_WINDOW     —          不适用(清单未声明，本包不需要)
     */
    public static String l3Text(int[][] states, String[] runtimeValues, String[] shellValues,
                               int bucketRuntime, int bucketShell) {
        return l3Text(states, runtimeValues, shellValues, bucketRuntime, bucketShell, "", "");
    }

    public static String l3Text(int[][] states, String[] runtimeValues, String[] shellValues,
                               int bucketRuntime, int bucketShell,
                               String runtimePkg, String shellPkg) {
        StringBuilder sb = new StringBuilder();
        appendPkg(sb, "Runtime 包", runtimePkg == null ? "" : runtimePkg, true,
                states[0], runtimeValues, bucketRuntime);
        sb.append('\n');
        appendPkg(sb, "壳包", shellPkg == null ? "" : shellPkg, false,
                states[1], shellValues, bucketShell);
        return sb.toString();
    }

    private static void appendPkg(StringBuilder sb, String title, String pkg, boolean runtime,
                                  int[] st, String[] vals, int bucket) {
        sb.append(title).append(' ').append(pkg);
        for (int item = 0; item < 4; item++) {
            sb.append('\n').append("  ").append(pad(ITEM_LABELS[item], 10))
              .append(pad(ITEM_TECH[item], 22));
            String v = valueOf(item, st[item], vals, bucket);
            sb.append(pad(v, 10));
            sb.append(stateNote(item, st[item], runtime, bucket));
        }
    }

    private static String valueOf(int item, int stat, String[] vals, int bucket) {
        if (stat == ST_NA) return "—";
        if (item == ITEM_STANDBY_BUCKET) return bucket >= 0 ? String.valueOf(bucket) : "?";
        if (vals == null || item >= vals.length || vals[item] == null) return "?";
        return vals[item];
    }

    private static String stateNote(int item, int stat, boolean runtime, int bucket) {
        if (stat == ST_NA) {
            return runtime ? "不适用" : "不适用(清单未声明，本包不需要)";
        }
        if (stat == ST_OK) {
            if (item == ITEM_STANDBY_BUCKET && bucket >= 0 && bucket < BUCKET_ACTIVE) {
                return "已达(强于 active=" + BUCKET_ACTIVE + ")";
            }
            return "已达";
        }
        if (stat == ST_UNREAD) return "读不到(命令无有效回显)";
        return "未达";
    }

    /** 简易定宽(monospace 对齐; 中文按 2 列宽计, 保证 L3 不错位)。 */
    static String pad(String s, int width) {
        if (s == null) s = "";
        int w = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            w += (c > 0x2E80) ? 2 : 1;   // CJK 区段近似按双宽
        }
        StringBuilder sb = new StringBuilder(s);
        while (w < width) { sb.append(' '); w++; }
        sb.append(' ');
        return sb.toString();
    }

    private XrEnvParse() { }
}
