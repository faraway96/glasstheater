package com.vrglass.glasstheater;

/**
 * DES-09 批次 A 单测: XR 运行环境自检的**纯函数层**(XrEnvParse)规格钉。
 *
 * 覆盖设计稿 §7 的判据面:
 *   · appops 两种回显形态(`OP:` 与 `Uid mode: OP:`) + `;` 后缀剥离 → §3.4
 *   · deviceidle `,<pkg>,` 锚定匹配(防 `...xr` 被 `...glasstheater` 误命中)
 *   · bucket **只接受纯数字单行**, 错误栈必须排除(实测 rc=255 + 含数字异常栈) → §3.4
 *   · bucket 判据 `<=10` 且 **5 不降到 10**(不降级) → §2.1 / §3.3-2
 *   · 「不适用」不计入分母: 壳包 SAW / 包未安装 → 分母 M 实时算出(**绝非写死 7**)
 *   · **绝不以 rc/命令成功判成功**: 空回显一律「读不到」而非「已达」(静默无效防线) → §3.4
 *
 * 用**本轮设备实读原文**做夹具(见报告 §4): 值逐字取自 `cmd appops get` 等真实回显。
 */
public class XrEnvParseTest {

    private static final String PKG_SHELL = "com.vrglass.glasstheater";
    private static final String PKG_RUNTIME = "com.vrglass.glasstheater.xr";

    /** 设备实测原文: runtime SAW allow(带 time/rejectTime/duration 后缀) */
    static final String SAW_ALLOW_RT =
            "SYSTEM_ALERT_WINDOW: allow; time=+1h32m17s168ms ago;"
            + " rejectTime=+8h53m40s831ms ago; duration=+12m28s714ms";
    /** 设备实测原文: 壳包 SAW default(重装后回落态) */
    static final String SAW_DEFAULT =
            "SYSTEM_ALERT_WINDOW: default; rejectTime=+1h19m48s44ms ago";
    /** 设备实测原文: uid 级 op 形态(本轮 COARSE_LOCATION 即此形态, 解析须覆盖) */
    static final String UID_MODE_IGNORE =
            "Uid mode: COARSE_LOCATION: ignore\nFINE_LOCATION: ignore";
    static final String RUN_ANY_ALLOW = "RUN_ANY_IN_BACKGROUND: allow";
    static final String RUN_ANY_IGNORE = "RUN_ANY_IN_BACKGROUND: ignore";
    /** 设备实测原文: 白名单全量输出(两条, 注意 xr 必须不被壳包行误命中) */
    static final String WHITELIST =
            "system,com.android.shell,2000\n"
            + "user," + PKG_SHELL + ",10339\n"
            + "user," + PKG_RUNTIME + ",10349";
    /** 设备实测原文: 不存在包的 bucket = 含数字的异常栈(必须排除) */
    static final String BUCKET_ERR =
            "\nException occurred while executing 'get-standby-bucket':\n"
            + "java.lang.IllegalArgumentException: Cannot get standby bucket for non existent"
            + " package (com.example.nope)\n"
            + "\tat com.android.server.usage.UsageStatsService$BinderService"
            + ".getAppStandbyBucket(qb/110796634 29de941d4b7724c4)\n"
            + "\tat com.android.server.am.ActivityManagerShellCommand.runGetStandbyBucket"
            + "(qb/110796634 29de941d4b7724c4)";

    public static void main(String[] a) {
        // ================= 件1: appops 回显解析 =================
        T.ok("P1 `OP: allow` 判已达",
                XrEnvParse.parseAppOp(RUN_ANY_ALLOW, "RUN_ANY_IN_BACKGROUND") == XrEnvParse.ST_OK);
        T.ok("P2 `OP: ignore` 判未达",
                XrEnvParse.parseAppOp(RUN_ANY_IGNORE, "RUN_ANY_IN_BACKGROUND") == XrEnvParse.ST_MISSING);
        T.ok("P3 SAW allow 带 `;` 后缀 → 剥离后仍判已达(实读原文)",
                XrEnvParse.parseAppOp(SAW_ALLOW_RT, "SYSTEM_ALERT_WINDOW") == XrEnvParse.ST_OK);
        T.ok("P4 SAW default → 未达(重装后回落态)",
                XrEnvParse.parseAppOp(SAW_DEFAULT, "SYSTEM_ALERT_WINDOW") == XrEnvParse.ST_MISSING);
        T.ok("P5 `Uid mode: OP:` 前缀形态被覆盖(忽略值判未达)",
                XrEnvParse.parseAppOp(UID_MODE_IGNORE, "COARSE_LOCATION") == XrEnvParse.ST_MISSING);
        T.ok("P6 空回显 → 读不到(**绝不因命令成功判已达**)",
                XrEnvParse.parseAppOp("", "RUN_ANY_IN_BACKGROUND") == XrEnvParse.ST_UNREAD);
        T.ok("P7 null 回显 → 读不到(不炸)",
                XrEnvParse.parseAppOp(null, "RUN_ANY_IN_BACKGROUND") == XrEnvParse.ST_UNREAD);
        T.ok("P8 无该 op 行 → 读不到(不误判)",
                XrEnvParse.parseAppOp(SAW_ALLOW_RT, "RUN_ANY_IN_BACKGROUND") == XrEnvParse.ST_UNREAD);
        T.ok("P9 子串不误命中(SAW 行不会被 RUN_ANY 类 op 抓走)",
                XrEnvParse.parseAppOp(SAW_DEFAULT, "RUN_ANY_IN_BACKGROUND") == XrEnvParse.ST_UNREAD);
        T.ok("P10 allow 前缀变体 `allow` 无后缀亦判已达",
                XrEnvParse.parseAppOp("SYSTEM_ALERT_WINDOW: allow", "SYSTEM_ALERT_WINDOW")
                        == XrEnvParse.ST_OK);

        // ================= 件2: deviceidle 白名单锚定 =================
        T.ok("W1 壳包命中 `,<pkg>,`", XrEnvParse.parseDozeWhitelist(WHITELIST, PKG_SHELL)
                == XrEnvParse.ST_OK);
        T.ok("W2 runtime 命中(且未被壳包行误带)",
                XrEnvParse.parseDozeWhitelist(WHITELIST, PKG_RUNTIME) == XrEnvParse.ST_OK);
        T.ok("W3 不在名单 → 未达",
                XrEnvParse.parseDozeWhitelist("user,com.other,10001", PKG_RUNTIME)
                        == XrEnvParse.ST_MISSING);
        T.ok("W4 前缀包名不误命中(锚定前后逗号)",
                XrEnvParse.parseDozeWhitelist("user," + PKG_SHELL + ",10339", PKG_RUNTIME)
                        == XrEnvParse.ST_MISSING);
        T.ok("W5 空输出 → 读不到", XrEnvParse.parseDozeWhitelist("   ", PKG_RUNTIME)
                == XrEnvParse.ST_UNREAD);
        T.ok("W6 null → 读不到", XrEnvParse.parseDozeWhitelist(null, PKG_RUNTIME)
                == XrEnvParse.ST_UNREAD);

        // ================= 件3: standby bucket(纯数字 + 不降级) =================
        int[] b5 = XrEnvParse.parseStandbyBucket("5");
        T.ok("B1 实读 `5` → 已达", b5[0] == XrEnvParse.ST_OK && b5[1] == 5);
        int[] b10 = XrEnvParse.parseStandbyBucket("10");
        T.ok("B2 边界 `10` → 已达(<=10)", b10[0] == XrEnvParse.ST_OK);
        int[] b11 = XrEnvParse.parseStandbyBucket("11");
        T.ok("B3 `11` → 未达", b11[0] == XrEnvParse.ST_MISSING);
        int[] bRare = XrEnvParse.parseStandbyBucket("50");
        T.ok("B4 `50`(rare) → 未达", bRare[0] == XrEnvParse.ST_MISSING);
        int[] bErr = XrEnvParse.parseStandbyBucket(BUCKET_ERR);
        T.ok("B5 错误栈含数字但不被当数值(实读原文)",
                bErr[0] == XrEnvParse.ST_UNREAD && bErr[1] == -1);
        int[] bMulti = XrEnvParse.parseStandbyBucket("5\n6");
        T.ok("B6 多行 → 读不到(只接受纯数字单行)", bMulti[0] == XrEnvParse.ST_UNREAD);
        int[] bEmpty = XrEnvParse.parseStandbyBucket("");
        T.ok("B7 空 → 读不到", bEmpty[0] == XrEnvParse.ST_UNREAD);
        // 不降级语义钉: EXEMPTED(5) 强于 ACTIVE(10), 判据是 <= 而非 ==
        T.ok("B8 不降级语义钉: 5 达标且不需要等于 10",
                XrEnvParse.parseStandbyBucket("5")[0] == XrEnvParse.ST_OK
                && XrEnvParse.BUCKET_EXEMPTED < XrEnvParse.BUCKET_ACTIVE
                && XrEnvParse.BUCKET_MAX == XrEnvParse.BUCKET_ACTIVE);

        // ================= 件4: 权限声明判定 =================
        T.ok("D1 声明在场(实读形态: 缩进行)",
                XrEnvParse.packageDeclaresPermission(
                        "  declared permissions:\n      android.permission.SYSTEM_ALERT_WINDOW\n",
                        "android.permission.SYSTEM_ALERT_WINDOW"));
        T.ok("D2 未声明(false)",
                !XrEnvParse.packageDeclaresPermission("  declared permissions:\n",
                        "android.permission.SYSTEM_ALERT_WINDOW"));
        T.ok("D3 null 安全", !XrEnvParse.packageDeclaresPermission(null, "x"));

        // ================= 件5: 适用性(不适用不计入分母) =================
        T.ok("S1 runtime 声明 SAW / 壳包不声明(口径单源)",
                XrEnvParse.pkgDeclaresSaw(true) && !XrEnvParse.pkgDeclaresSaw(false));

        XrEnvParse.Probe rp = new XrEnvParse.Probe();
        rp.pkg = PKG_RUNTIME; rp.runtime = true; rp.installed = true;
        rp.runAnyInBackground = RUN_ANY_ALLOW;
        rp.dozeWhitelist = WHITELIST;
        rp.standbyBucket = "5";
        rp.systemAlertWindow = SAW_ALLOW_RT;
        XrEnvParse.Probe sp = new XrEnvParse.Probe();
        sp.pkg = PKG_SHELL; sp.runtime = false; sp.installed = true;
        sp.runAnyInBackground = RUN_ANY_ALLOW;
        sp.dozeWhitelist = WHITELIST;
        sp.standbyBucket = "5";

        int[] rs = XrEnvParse.judgePackage(rp);
        int[] ss = XrEnvParse.judgePackage(sp);
        T.ok("S2 runtime 四项全已达",
                rs[0] == XrEnvParse.ST_OK && rs[1] == XrEnvParse.ST_OK
                && rs[2] == XrEnvParse.ST_OK && rs[3] == XrEnvParse.ST_OK);
        T.ok("S3 壳包 SAW = 不适用(清单未声明, 不发问不报失败)",
                ss[3] == XrEnvParse.ST_NA);

        // ---- 全达标态: 分母必须是 7(不是 8), L1 文案逐字 ----
        XrEnvParse.Summary full = XrEnvParse.summarize(rs, ss,
                new String[] {"allow", "在名单", "5", "allow"},
                new String[] {"allow", "在名单", "5", "—"},
                5, 5, PKG_RUNTIME, PKG_SHELL);
        T.ok("S4 两包都在 → 分母 M=7(**实时算出, 非写死**)",
                full.applicable == 7 && full.okCount == 7 && full.allOk);
        T.ok("S5 L1 逐字 = `运行环境正常(7/7)`", "运行环境正常(7/7)".equals(full.l1));
        T.ok("S6 L2 逐字(零术语计数)",
                "后台运行 2/2 · 省电白名单 2/2 · 活跃度档位 2/2 · 悬浮窗 1/1".equals(full.l2));
        T.ok("S7 L3 含两包标题与「不适用」注记",
                full.l3.indexOf("Runtime 包 " + PKG_RUNTIME) >= 0
                && full.l3.indexOf("壳包 " + PKG_SHELL) >= 0
                && full.l3.indexOf("不适用(清单未声明，本包不需要)") >= 0);
        T.ok("S8 L3 标注「强于 active=10」(bucket=5)",
                full.l3.indexOf("已达(强于 active=10)") >= 0);
        T.ok("S9 L2 不出现 appops/bucket/deviceidle 术语",
                full.l2.indexOf("appops") < 0 && full.l2.indexOf("bucket") < 0
                && full.l2.indexOf("deviceidle") < 0 && full.l2.indexOf("doze") < 0);

        // ---- 只装了壳包: 分母实时降到 3 ----
        XrEnvParse.Probe absent = new XrEnvParse.Probe();
        absent.pkg = PKG_RUNTIME; absent.runtime = true; absent.installed = false;
        int[] absentSt = XrEnvParse.judgePackage(absent);
        T.ok("S10 包未安装 → 该包四项全「不适用」",
                absentSt[0] == XrEnvParse.ST_NA && absentSt[1] == XrEnvParse.ST_NA
                && absentSt[2] == XrEnvParse.ST_NA && absentSt[3] == XrEnvParse.ST_NA);
        XrEnvParse.Summary onlyShell = XrEnvParse.summarize(absentSt, ss,
                null, new String[] {"allow", "在名单", "5", "—"},
                -1, 5, PKG_RUNTIME, PKG_SHELL);
        T.ok("S11 仅壳包在 → 分母 M=3(**未写死 7**)",
                onlyShell.applicable == 3 && onlyShell.okCount == 3);
        T.ok("S12 仅壳包在 → L1 = `运行环境正常(3/3)`",
                "运行环境正常(3/3)".equals(onlyShell.l1));

        // ---- 待补态: 人为「破坏」两项 → 5/7 且 L2 计数同步下降 ----
        XrEnvParse.Probe broke = new XrEnvParse.Probe();
        broke.pkg = PKG_RUNTIME; broke.runtime = true; broke.installed = true;
        broke.runAnyInBackground = RUN_ANY_IGNORE;                  // 破坏①
        broke.dozeWhitelist = "user," + PKG_SHELL + ",10339";       // 破坏②(runtime 不在名单)
        broke.standbyBucket = "5";
        broke.systemAlertWindow = SAW_ALLOW_RT;
        int[] bs = XrEnvParse.judgePackage(broke);
        T.ok("S13 破坏后 runtime 后台运行未达", bs[0] == XrEnvParse.ST_MISSING);
        T.ok("S14 破坏后 runtime 白名单未达", bs[1] == XrEnvParse.ST_MISSING);
        XrEnvParse.Summary bad = XrEnvParse.summarize(bs, ss,
                new String[] {"ignore", "不在名单", "5", "allow"},
                new String[] {"allow", "在名单", "5", "—"},
                5, 5, PKG_RUNTIME, PKG_SHELL);
        T.ok("S15 破坏两项 → 5/7 且 L1 = `运行环境待补齐(5/7)`",
                bad.applicable == 7 && bad.okCount == 5
                && "运行环境待补齐(5/7)".equals(bad.l1) && !bad.allOk);
        T.ok("S16 破坏两项 → L2 分项计数同步下降",
                "后台运行 1/2 · 省电白名单 1/2 · 活跃度档位 2/2 · 悬浮窗 1/1".equals(bad.l2));

        // ---- 读不到态: 三项都没回显 → 绝不误报达标 ----
        XrEnvParse.Probe dead = new XrEnvParse.Probe();
        dead.pkg = PKG_SHELL; dead.runtime = false; dead.installed = true;
        dead.runAnyInBackground = null;
        dead.dozeWhitelist = null;
        dead.standbyBucket = null;
        int[] ds = XrEnvParse.judgePackage(dead);
        T.ok("S17 全部读不到 → 三项 UNREAD + SAW 仍 NA(不冒充已达)",
                ds[0] == XrEnvParse.ST_UNREAD && ds[1] == XrEnvParse.ST_UNREAD
                && ds[2] == XrEnvParse.ST_UNREAD && ds[3] == XrEnvParse.ST_NA);
        T.ok("S18 unreadCount 计数正确", XrEnvParse.unreadCount(ds) == 3);
        XrEnvParse.Summary deadSum = XrEnvParse.summarize(new int[] {
                XrEnvParse.ST_UNREAD, XrEnvParse.ST_UNREAD, XrEnvParse.ST_UNREAD,
                XrEnvParse.ST_UNREAD }, ds, null, null, -1, -1);
        T.ok("S19 全读不到 → 全不达标(0/6), 不出现假绿",
                deadSum.okCount == 0 && !deadSum.allOk);

        // ---- 分母为 0 的退化态 → 「无法检查」而非「正常(0/0)」 ----
        XrEnvParse.Summary none = XrEnvParse.summarize(absentSt, absentSt, null, null, -1, -1);
        T.ok("S20 全部不适用 → L1 = `无法检查`(不出 `正常(0/0)`)",
                none.applicable == 0 && "无法检查".equals(none.l1));

        // ---- L1 文案函数直测 ----
        T.ok("X1 l1Text 正常态", "运行环境正常(7/7)".equals(XrEnvParse.l1Text(true, 7, 7)));
        T.ok("X2 l1Text 待补态", "运行环境待补齐(5/7)".equals(XrEnvParse.l1Text(false, 5, 7)));
        T.ok("X3 l1Text 分母 0 → 无法检查", "无法检查".equals(XrEnvParse.l1Text(false, 0, 0)));

        // ---- pad 定宽(monospace 对齐; 中文按双宽计) ----
        // 「后台运行」= 4 字符 / 8 显示列 → 补到 10 列需 2 空格, 再加 1 个分隔空格 = 共 3 空格
        T.ok("Y1 pad 中文按双宽(4 字符补到 10 列 + 分隔空格)",
                XrEnvParse.pad("后台运行", 10).equals("后台运行   "));
        // "abc" = 3 列 → 补到 5 列需 2 空格, 再加 1 个分隔空格 = 共 3 空格
        T.ok("Y2 pad 纯 ASCII 补齐", XrEnvParse.pad("abc", 5).equals("abc   "));
        T.ok("Y3 pad 已超宽不改写原串(只追加分隔空格)",
                XrEnvParse.pad("abcdefgh", 5).equals("abcdefgh "));
        T.ok("Y4 pad null 安全", XrEnvParse.pad(null, 2).equals("   "));

        // ================= 件6: 端到端纯管线(真实回显原文 → L1/L2/L3) =================
        // 夹具 = 本轮设备实读原文(报告 §4), 逐字拷贝; 这是「设备侧自证」的 JVM 复现形态。
        XrEnvParse.Summary live = XrEnvParse.evaluate(PKG_RUNTIME, true, PKG_SHELL,
                RUN_ANY_ALLOW, WHITELIST, "5", SAW_ALLOW_RT,
                RUN_ANY_ALLOW, WHITELIST, "5", null);
        T.ok("E1 实机态 → L1 `运行环境正常(7/7)`", "运行环境正常(7/7)".equals(live.l1));
        T.ok("E2 实机态 → L2 逐字(四类计数)",
                "后台运行 2/2 · 省电白名单 2/2 · 活跃度档位 2/2 · 悬浮窗 1/1".equals(live.l2));
        T.ok("E3 实机态 → 分母 7 / 分子 7(壳包 SAW 未入分母)", live.applicable == 7
                && live.okCount == 7 && live.allOk);
        T.ok("E4 实机态 → L3 壳包 SAW 行标「不适用(清单未声明，本包不需要)」",
                live.l3.indexOf("不适用(清单未声明，本包不需要)") >= 0);
        T.ok("E5 实机态 → L3 两包 bucket 行标「已达(强于 active=10)」",
                countOf(live.l3, "已达(强于 active=10)") == 2);
        T.ok("E6 实机态 → L3 runtime SAW 显示实读 mode `allow`(后缀已剥离)",
                live.l3.indexOf("SYSTEM_ALERT_WINDOW") >= 0
                && live.l3.indexOf("duration=") < 0);
        T.ok("E7 实机态 → L3 白名单显示 `在名单`", countOf(live.l3, "在名单") == 2);
        // 逐项与外部命令一致(设计稿 B1: L3 明细须与外部命令输出逐项一致)
        T.ok("E8 runtime 四态 = 全 OK", allOf(live.states[0], XrEnvParse.ST_OK));
        T.ok("E9 壳包前三项 OK + SAW NA",
                live.states[1][0] == XrEnvParse.ST_OK
                && live.states[1][1] == XrEnvParse.ST_OK
                && live.states[1][2] == XrEnvParse.ST_OK
                && live.states[1][3] == XrEnvParse.ST_NA);

        // ---- 复现设计稿 §7.4 D1「人为破坏」态: 后台运行 ignore + runtime 移出白名单 ----
        String whitelistBroken = "user," + PKG_SHELL + ",10339";     // runtime 已被移出
        XrEnvParse.Summary d1 = XrEnvParse.evaluate(PKG_RUNTIME, true, PKG_SHELL,
                RUN_ANY_IGNORE, whitelistBroken, "5", SAW_ALLOW_RT,
                RUN_ANY_ALLOW, whitelistBroken, "5", null);
        T.ok("E10 D1 破坏态 → L1 `运行环境待补齐(5/7)`", "运行环境待补齐(5/7)".equals(d1.l1));
        T.ok("E11 D1 破坏态 → L2 前两项降为 1/2",
                d1.l2.startsWith("后台运行 1/2 · 省电白名单 1/2"));
        T.ok("E12 D1 破坏态 → runtime 两项未达", d1.states[0][0] == XrEnvParse.ST_MISSING
                && d1.states[0][1] == XrEnvParse.ST_MISSING);

        // ---- 复现 B4「异常路径」: 两包 bucket 都读成错误栈 → 判读不到而非误判达标 ----
        XrEnvParse.Summary err = XrEnvParse.evaluate(PKG_RUNTIME, true, PKG_SHELL,
                RUN_ANY_ALLOW, WHITELIST, BUCKET_ERR, SAW_ALLOW_RT,
                RUN_ANY_ALLOW, WHITELIST, BUCKET_ERR, null);
        T.ok("E13 bucket 错误栈 → 两项 UNREAD(runtime+壳), 不误报达标",
                err.states[0][2] == XrEnvParse.ST_UNREAD
                && err.states[1][2] == XrEnvParse.ST_UNREAD);
        T.ok("E14 错误栈态 → L1 为待补齐(5/7), 绝不假绿",
                "运行环境待补齐(5/7)".equals(err.l1) && !err.allOk);

        // ---- runtime 未安装 → 分母实时降到 3(设计稿 §2.1「M 不得写死」) ----
        XrEnvParse.Summary noRt = XrEnvParse.evaluate(PKG_RUNTIME, false, PKG_SHELL,
                null, null, null, null,
                RUN_ANY_ALLOW, WHITELIST, "5", null);
        T.ok("E15 runtime 未安装 → 分母 M=3, L1 = `运行环境正常(3/3)`",
                noRt.applicable == 3 && "运行环境正常(3/3)".equals(noRt.l1));

        System.exit(T.summary("XrEnvParseTest"));
    }

    /** states 是否全为 want */
    static boolean allOf(int[] st, int want) {
        for (int i = 0; i < st.length; i++) if (st[i] != want) return false;
        return true;
    }

    /** 子串出现次数 */
    static int countOf(String hay, String needle) {
        if (hay == null || needle == null || needle.isEmpty()) return 0;
        int n = 0, i = 0;
        while ((i = hay.indexOf(needle, i)) >= 0) { n++; i += needle.length(); }
        return n;
    }
}
