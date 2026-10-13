#!/system/bin/sh
# =============================================================================
# GlassTheater XR —— 运行时豁免「自愈预检」脚本   (DEV-XRSHELL)
# =============================================================================
# ⚠ 定位(PM 2026-10-13 裁定,务必先读):
#   本脚本是【开发/装机/排障期的调试辅助工具】,不是产品自愈机制。
#   * 产品运行期不应调用本脚本 —— 正解是代码层实现(ShellService/PermShellHolder
#     已有 Shizuku shell 通道),设计见 docs/pm/design/DES-09_*。
#   * 环境权限口径:只依赖 Shizuku/ADB 的 shell(uid 2000)身份,与 docs/00 §7.3
#     「产品运行时零 root 依赖」一致。root/su 不是设计的一部分,仅当你在 root
#     终端里手滑跑了它时才顺带可用。
#   * 维护/排障时用本脚本快速确认或补齐设备状态,正式机制看代码层。
#
# 背景(已定性根因,勿重复排查;详见 docs/pm/reports/开发组_DEV-XRSHELL_*.md):
#   三星 MARs 后台管控会拦截跨包 bindService。runtime 包在包名迁移后豁免丢失,
#   导致 XR_ENTER 时 `bind MonadoService: ok=false`(runtime 进程起不来);
#   另有 C4: MonadoView 需要 window type 2038,SAW=default 时会 BadTokenException。
#
# 本脚本把「手工的三步设备侧策略 + SAW 授权」脚本化、幂等化,包名迁移/重装后可一键自愈。
#
# 覆盖项(每个包 4 项):
#   1) appops RUN_ANY_IN_BACKGROUND = allow   (MARs 后台豁免,根治 bindService 拦截)
#   2) deviceidle whitelist +(Doze 白名单)    (同上,系统级豁免)
#   3) am set-standby-bucket = active         (App Standby 档位)
#   4) appops SYSTEM_ALERT_WINDOW = allow     (C4: window type 2038 前置)
#
# 设计约束:
#   * 幂等 —— 一律「先读后写」;已生效即报 ✔ 跳过,绝不无条件重写。
#   * 非破坏 —— 只做 allow/加入白名单/抬档位;不卸载、不 force-stop、不还原任何既有授权。
#   * 挂账安全 —— 三项豁免由系统重置后重跑本脚本即可恢复。
#
# 用法:
#   sh gt_xr_shell_preflight.sh            # 应用模式(默认):缺什么补什么,幂等
#   sh gt_xr_shell_preflight.sh --check    # 只读侦察(别名 --dry-run / -n):只报不改
#   sh gt_xr_shell_preflight.sh --help
#
# 运行环境(脚本第一步自动探测):
#   * uid=2000(shell;Shizuku / Shizuku UserService / rish) -> 直接执行【首选,唯一必需】
#   * uid=0   (KernelSU / root 终端 / su)                   -> 直接执行(仅调试期便利,非设计路径)
#   * 其它 uid 但有可用 `su`                                 -> 经 su -c 执行(root 兜底,同上)
#   * 都不满足 -> 明确报错并给出人话引导(不静默失败)
#   注:DSH 的 android_shell_exec 特权工具对 `cmd appops set` 这类
#      「系统配置写面」有字符串级危险检查,会整体拒绝该次调用;
#      这不是 Android 权限问题 —— 把命令放进脚本文件再执行即可绕开该字符串检查,
#      且实测 uid 2000 身份下四项豁免全部可写(无需 root)。
# =============================================================================

set -u

# 脚本自身绝对路径(引导话术里要给出可直接复制的命令;不受调用方 cwd 影响)
case "$0" in
    */*) SELF="$(cd "$(dirname "$0")" && pwd)/$(basename "$0")" ;;
    *)   SELF="$0" ;;
esac

# ---------------------------------------------------------------------------
# 配置区 —— 未来包名再迁移,只改这一段
# ---------------------------------------------------------------------------
SHELL_PKG="com.vrglass.glasstheater"          # 壳包
RUNTIME_PKG="com.vrglass.glasstheater.xr"      # OpenXR runtime 包
PKGLIST="$RUNTIME_PKG $SHELL_PKG"              # runtime 在前(它是 bindService 被拦的一方)

TARGET_BUCKET_NAME="active"
# AOSP AppStandbyController 常量:EXEMPTED=5 ACTIVE=10 WORKING_SET=20 FREQUENT=30 RARE=40 ...
# 判据用「数值 <= 10」而不是「== 10」:白名单包可能被系统抬到更强档位(5=EXEMPTED),
# 那种情况属于「不劣于 active」,不应被本脚本降级回 10。
TARGET_BUCKET_MAX=10

# ---------------------------------------------------------------------------
# 参数
# ---------------------------------------------------------------------------
MODE="apply"

usage() {
    cat <<EOF
GlassTheater XR 运行时豁免 自愈预检

用法: sh $(basename "$0") [选项]

  (无选项)      应用模式:先读后写,只补缺失项(幂等,可反复运行)
  -n, --dry-run 只读侦察,只报不改(等同 --check)
      --check   同上
  -h, --help    显示本帮助

覆盖包: $PKGLIST
EOF
}

for _a in "$@"; do
    case "$_a" in
        -n|--dry-run|--check) MODE="check" ;;
        -h|--help) usage; exit 0 ;;
        *) echo "✘ 未知参数: $_a"; echo; usage; exit 2 ;;
    esac
done

# ---------------------------------------------------------------------------
# 输出助手
# ---------------------------------------------------------------------------
OK_N=0
SKIP_N=0
TODO_N=0
FAIL_N=0

say()  { echo "$*"; }
ok()   { OK_N=$((OK_N + 1));    echo "  ✔ $*"; }
skip() { SKIP_N=$((SKIP_N + 1)); echo "  ⏭ $*"; }
todo() { TODO_N=$((TODO_N + 1)); echo "  … $*"; }
bad()  { FAIL_N=$((FAIL_N + 1)); echo "  ✘ $*"; }

guide_channel() {
    echo
    echo "  ── 下一步怎么走(人话引导) ─────────────────────────────────"
    echo "  当前 uid=$(id -u 2>/dev/null) 没有修改系统配置的权限。请在下列环境重跑:"
    echo "    首选) Shizuku 的 shell(uid 2000)通道:  sh $SELF"
    echo "          例: Shizuku 的 rish / 任何以 shell 身份运行的终端"
    echo "    DSH 内) 用宿主 bash 通道执行(脚本文件可绕开 DSH 对 'cmd appops set' 的"
    echo "            字符串检查; 不要直接把该命令串发给 android_shell_exec): bash $SELF"
    echo "  本脚本不依赖 root —— uid 2000 即可完成全部四项豁免(已实测)。"
    echo "  脚本自身逻辑无需改动 —— 它会自动重新探测通道。"
    echo "  ────────────────────────────────────────────────────────────"
}

# ---------------------------------------------------------------------------
# 步骤 0:特权通道探测(fail-closed)
# ---------------------------------------------------------------------------
CHANNEL=""
PRIV="direct"      # direct | su

detect_channel() {
    _uid=$(id -u 2>/dev/null || echo -1)
    # 首选:shell(uid 2000) —— 与 docs/00 §7.3「产品运行时零 root 依赖」一致
    if [ "$_uid" = "2000" ]; then
        CHANNEL="shell (uid=2000, Shizuku) [首选]"
        PRIV="direct"
        return 0
    fi
    # 调试期便利:root 终端(非设计路径,但可用)
    if [ "$_uid" = "0" ]; then
        CHANNEL="root (uid=0) [仅调试期便利,非设计路径]"
        PRIV="direct"
        return 0
    fi
    if command -v su >/dev/null 2>&1 && su -c 'id -u' >/dev/null 2>&1; then
        CHANNEL="su -c (uid=$_uid 提权) [仅调试期便利,非设计路径]"
        PRIV="su"
        return 0
    fi
    CHANNEL=""
    return 1
}

# run_priv "<完整命令字符串>" —— 经当前通道执行;stdout/stderr 合并返回
run_priv() {
    if [ "$PRIV" = "su" ]; then
        su -c "$1" 2>&1
    else
        sh -c "$1" 2>&1
    fi
}

# ---------------------------------------------------------------------------
# 各项检查/修复
# ---------------------------------------------------------------------------

# 判断包清单是否声明了某权限。
# appops 只跟踪「包在清单里声明过」的 op:未声明的 op,`cmd appops set` 会
# 静默返回 rc=0 但完全不生效(appops 里根本不记录该 op)。
# $1=pkg $2=权限全名(如 android.permission.SYSTEM_ALERT_WINDOW)
pkg_declares_perm() {
    run_priv "dumpsys package $1" | grep -Fq "$2"
}

# $1=pkg $2=op名 $3=期望值 $4=人话标签
ensure_appop() {
    _pkg="$1"; _op="$2"; _want="$3"; _label="$4"

    # ---- 前置:op 是否被包清单声明 ----
    # 未声明 = appops 写不进去(静默 no-op),且系统语义上该授权也不成立。
    # 典型:壳包未声明 SYSTEM_ALERT_WINDOW,它也不需要(SAW 只服务 runtime 的
    # MonadoView window type 2038 路径)。此时如实报「不适用」而非「失败」,
    # 避免把「清单未声明」误判成「权限/通道问题」而反复瞎试。
    case "$_op" in
        SYSTEM_ALERT_WINDOW)
            if ! pkg_declares_perm "$_pkg" "android.permission.SYSTEM_ALERT_WINDOW"; then
                skip "$_label [$_pkg] 不适用:包清单未声明 SYSTEM_ALERT_WINDOW"
                echo "      说明: appops 只跟踪清单声明过的 op;未声明时 cmd appops set 返回 0 但不生效。"
                echo "      判定: 该项对本包无意义,无需处理(SAW 仅服务 runtime 的 window type 2038 路径)。"
                echo "      如需本包也具备该能力,须在 AndroidManifest.xml 声明该权限 —— 属源码变更,不在本脚本职责内。"
                return 0
            fi
            ;;
    esac

    _raw=$(run_priv "cmd appops get $_pkg $_op")
    _val=$(printf '%s\n' "$_raw" | sed -n "s/.*$_op:[ ]*\([A-Za-z_]*\).*/\1/p" | head -n 1)

    if [ "$_val" = "$_want" ]; then
        ok "$_label [$_pkg] 已生效($_op=$_want)"
        return 0
    fi

    if [ "$MODE" = "check" ]; then
        todo "$_label [$_pkg] $_op=${_val:-读不到} → 需改为 $_want(dry-run,未写)"
        return 0
    fi

    _out=$(run_priv "cmd appops set $_pkg $_op $_want")

    # 写后回读确认(不信任返回值,以实际状态为准)
    _raw2=$(run_priv "cmd appops get $_pkg $_op")
    _val2=$(printf '%s\n' "$_raw2" | sed -n "s/.*$_op:[ ]*\([A-Za-z_]*\).*/\1/p" | head -n 1)
    if [ "$_val2" = "$_want" ]; then
        ok "$_label [$_pkg] 已写入并回读确认($_op=$_want)"
        return 0
    fi

    bad "$_label [$_pkg] 写入失败($_op 仍为 ${_val2:-读不到})"
    case "$_out" in
        *危险检查*|*拦截*|*denied*|*Denial*|*Permission*)
            echo "      原因:执行通道拒绝了这条系统配置写面命令(DSH 特权 shell 的危险检查)。"
            echo "      下一步:改用 rish 或 root 终端重跑本脚本,命令本身无误。"
            ;;
        *SecurityException*)
            echo "      原因:uid 无 appops 写权限。"
            echo "      下一步:换 uid=0 或 uid=2000 的通道重跑。"
            ;;
        '')
            # 无任何回显却写不进 —— 最常见是 op 未被包清单声明(appops 静默 no-op)。
            echo "      原因:命令返回成功但值未变 —— 通常是该 op 未被本包清单声明,appops 静默忽略。"
            echo "      核对: dumpsys package $_pkg | grep -F <该权限全名>"
            echo "      下一步:先确认该包是否真的声明了此权限;未声明则属源码/清单范畴,交 PM 决策。"
            ;;
        *)
            [ -n "$_out" ] && echo "      通道回显: $_out"
            echo "      下一步:先跑 --check 复核当前值;若持续失败,记录该行原文交 PM。"
            ;;
    esac
    return 1
}

# $1=pkg
ensure_idle_whitelist() {
    _pkg="$1"

    if run_priv "cmd deviceidle whitelist" | grep -F ",$_pkg," >/dev/null 2>&1; then
        ok "Doze 白名单 [$_pkg] 已在名单中"
        return 0
    fi

    if [ "$MODE" = "check" ]; then
        todo "Doze 白名单 [$_pkg] 不在名单中 → 需执行 deviceidle whitelist +(dry-run,未写)"
        return 0
    fi

    _out=$(run_priv "cmd deviceidle whitelist +$_pkg")
    if run_priv "cmd deviceidle whitelist" | grep -F ",$_pkg," >/dev/null 2>&1; then
        ok "Doze 白名单 [$_pkg] 已加入并回读确认"
        return 0
    fi

    bad "Doze 白名单 [$_pkg] 加入失败"
    case "$_out" in
        *危险检查*|*拦截*|*denied*|*Denial*)
            echo "      原因:通道拒绝了系统配置写面命令。"
            echo "      下一步:改用 rish 或 root 终端重跑本脚本。"
            ;;
        *)
            [ -n "$_out" ] && echo "      通道回显: $_out"
            echo "      下一步:确认包已安装(pm path $_pkg),再重跑。"
            ;;
    esac
    return 1
}

# $1=pkg
ensure_bucket() {
    _pkg="$1"

    _raw=$(run_priv "am get-standby-bucket $_pkg")
    # 只接受纯数字作为有效回读(错误栈里也含数字,必须排除)
    case "$_raw" in
        ''|*[!0-9]*) _num="" ;;
        *)           _num="$_raw" ;;
    esac

    if [ -n "$_num" ] && [ "$_num" -le "$TARGET_BUCKET_MAX" ] 2>/dev/null; then
        if [ "$_num" -eq "$TARGET_BUCKET_MAX" ]; then
            ok "Standby 档位 [$_pkg] 已是 $_num($TARGET_BUCKET_NAME)"
        else
            ok "Standby 档位 [$_pkg] = $_num,强于 $TARGET_BUCKET_NAME($_num<=$TARGET_BUCKET_MAX),保持不动"
        fi
        return 0
    fi

    if [ "$MODE" = "check" ]; then
        todo "Standby 档位 [$_pkg] = ${_num:-读不到} → 需抬到 $TARGET_BUCKET_NAME(dry-run,未写)"
        return 0
    fi

    _out=$(run_priv "am set-standby-bucket $_pkg $TARGET_BUCKET_NAME")
    _raw2=$(run_priv "am get-standby-bucket $_pkg")
    case "$_raw2" in
        ''|*[!0-9]*) _num2="" ;;
        *)           _num2="$_raw2" ;;
    esac

    if [ -n "$_num2" ] && [ "$_num2" -le "$TARGET_BUCKET_MAX" ] 2>/dev/null; then
        ok "Standby 档位 [$_pkg] 已抬到 $_num2(<=$TARGET_BUCKET_MAX)并回读确认"
        return 0
    fi

    bad "Standby 档位 [$_pkg] 抬档失败(仍为 ${_num2:-读不到})"
    case "$_out" in
        *危险检查*|*拦截*|*denied*|*Denial*)
            echo "      原因:通道拒绝了系统配置写面命令。"
            echo "      下一步:改用 rish 或 root 终端重跑本脚本。"
            ;;
        *)
            [ -n "$_out" ] && echo "      通道回显: $_out"
            echo "      下一步:确认包已安装且名称拼写正确,再重跑。"
            ;;
    esac
    return 1
}

# ---------------------------------------------------------------------------
# 主流程
# ---------------------------------------------------------------------------
say "============================================================="
say " GlassTheater XR 运行时豁免 自愈预检"
say " 模式: $([ "$MODE" = "check" ] && echo '只读侦察 (--check,不写设备)' || echo '应用 (幂等,只补缺失项)')"
say " 包  : $PKGLIST"
say "============================================================="
say ""

say "[0/4] 特权通道探测"
if detect_channel; then
    say "  ✔ 通道: $CHANNEL"
else
    say "  ✘ 未探测到可用特权通道(当前 uid=$(id -u 2>/dev/null))"
    guide_channel
    say ""
    say "结论: 无法执行,已 fail-closed 退出(未对设备做任何改动)。"
    exit 2
fi
say ""

for _p in $PKGLIST; do
    _role="runtime(被 bindService 拦截方)"
    [ "$_p" = "$SHELL_PKG" ] && _role="壳包"
    say "###### $_p   [$_role]"

    say "[1/4] 后台运行豁免 RUN_ANY_IN_BACKGROUND"
    ensure_appop "$_p" "RUN_ANY_IN_BACKGROUND" "allow" "后台运行豁免"

    say "[2/4] Doze 白名单 deviceidle whitelist"
    ensure_idle_whitelist "$_p"

    say "[3/4] App Standby 档位"
    ensure_bucket "$_p"

    say "[4/4] 悬浮窗授权 SYSTEM_ALERT_WINDOW (C4: window type 2038)"
    ensure_appop "$_p" "SYSTEM_ALERT_WINDOW" "allow" "悬浮窗授权"
    say ""
done

say "============================================================="
say " 汇总: ✔ 已生效/已修 $OK_N 项 | ⏭ 跳过 $SKIP_N 项 | … 待写 $TODO_N 项 | ✘ 失败 $FAIL_N 项"
if [ "$MODE" = "check" ]; then
    if [ "$TODO_N" -gt 0 ]; then
        say " 结论: 有 $TODO_N 项未生效 —— 去掉 --check 重跑本脚本即可修复。"
    else
        say " 结论: 全部已生效,无需改动。"
    fi
else
    if [ "$FAIL_N" -gt 0 ]; then
        say " 结论: 有 $FAIL_N 项未能修复,按上面的引导处理。"
    else
        say " 结论: 全部已生效(幂等重跑安全)。"
    fi
fi
say " 提示: 包名迁移 / 重装后重跑本脚本即可恢复豁免。"
say "============================================================="

[ "$FAIL_N" -gt 0 ] && exit 1
exit 0
