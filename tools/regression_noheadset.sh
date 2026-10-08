#!/data/data/com.dsharnessmobile.shell/files/usr/bin/bash
# GlassTheater VER-01 无眼镜回归基线脚本(可重复; 每轮 diff 用)
# 风格对齐 app/build.sh: set -e + 步骤 echo + ✔ 收尾
#
# 流程(DES-03 §8 无眼镜可验项 + VER-01 基线固化):
#   force-stop → am start 主界面 → 逐 tab(影院/设备/设置)截图 → 诊断中心 6 行逐行截图
#   → 全程 logcat FATAL 扫描 → 末尾再次 force-stop(docs/06 §9.7 纪律, 设备交还)
#
# displayId 纪律(V1UX 教训):
#   - input  用 DisplayManager displayId(显式 -d <dmId>)
#   - screencap 用 SurfaceFlinger displayId(显式 -d <sfId>)——两套 id 空间不同!
#     脚本按「顶栏 Activity 所在 DM display → 该屏 address{port=N} → SF 同 port」自动换算。
# 用法: bash tools/regression_noheadset.sh   (无眼镜状态一键跑完)
set -e

ROOT="$(cd "$(dirname "$0")/.." && pwd)"          # 项目根
OUT="$ROOT/docs/pm/reports/ver01_baseline"
TMP="$ROOT/.ver01_tmp"
ADB_BIN="${ADB_BIN:-adb}"
SER="${ADB_SERIAL:-127.0.0.1:5555}"
PKG="com.vrglass.glasstheater"
SF_MAIN_FALLBACK="4630946592180194435"            # 主屏 SF id(检测失败时兜底)
TS="$(date +%Y%m%d_%H%M%S)"
LOG="$OUT/logs/run_$TS.log"

A() { $ADB_BIN -s "$SER" "$@"; }                  # adb 封装
mkdir -p "$OUT/logs" "$TMP"
: > "$LOG"

say()  { echo "$@"; echo "$@" >> "$LOG"; }
pass() { say "PASS  $*"; }
fail() { say "FAIL  $*"; FAILS=$((FAILS+1)); }
FAILS=0

# ---- 显示 id 自动换算 -------------------------------------------------------
dm_of_top() {   # 顶栏 Activity 所在 DM displayId(grep "Display #N")
    A shell "dumpsys activity activities" 2>/dev/null \
        | grep -m1 -o 'Display #[0-9]*' | grep -o '[0-9]*'
}
port_of_dm() {  # DM displayId → 该屏 address{port=N}
    A shell "dumpsys display" 2>/dev/null \
        | awk -v id="mDisplayId=$1" '
            $0 ~ id {inblk=1}
            inblk && /address \{port=/ {
                match($0, /port=[0-9]+/); print substr($0, RSTART+5, RLENGTH-5); exit
            }'
}
sf_of_port() {  # port → SurfaceFlinger displayId
    A shell "dumpsys SurfaceFlinger --display-id" 2>/dev/null \
        | awk -v p="port=$1 " '$0 ~ p {print $2; exit}'
}
DM="$(dm_of_top)"; DM="${DM:-0}"
PORT="$(port_of_dm "$DM")"
SF="$(sf_of_port "$PORT")"; SF="${SF:-$SF_MAIN_FALLBACK}"
say "[disp] 顶栏 Activity 在 DM display $DM(port=${PORT:-?}) → SF id $SF"

shot() {        # shot <文件名>: SF id 显式截图到基线目录
    A shell "screencap -d $SF -p /sdcard/ver01_shot.png"
    A pull /sdcard/ver01_shot.png "$OUT/$1" >/dev/null
    local sz; sz=$(wc -c < "$OUT/$1")
    if [ "$sz" -gt 10240 ]; then pass "截图 $1 (${sz}B)"; else fail "截图 $1 过小(${sz}B)"; fi
}
tap_at() {      # tap_at <x> <y>: DM id 显式点击
    A shell "input -d $DM tap $1 $2"
}
ui_dump() {     # 当前屏控件树 → $TMP/ui.xml(先删旧文件: uiautomator 对已存在目标会静默失败吃陈旧 dump)
    A shell "rm -f /sdcard/ver01_ui.xml"
    local i
    for i in 1 2 3; do
        A shell uiautomator dump /sdcard/ver01_ui.xml >/dev/null 2>&1 && break
        sleep 1
    done
    A pull /sdcard/ver01_ui.xml "$TMP/ui.xml" >/dev/null
}
bounds() {      # bounds <id后缀> → "cx cy"(未找到输出空; grep -o 逐节点提取,防贪婪跨节点错配)
    ui_dump
    grep -o "resource-id=\"com\.vrglass\.glasstheater:id/$1\"[^>]*bounds=\"\[[0-9]*,[0-9]*\]\[[0-9]*,[0-9]*\]\"" \
        "$TMP/ui.xml" | head -1 \
        | grep -o '\[[0-9]*,[0-9]*\]\[[0-9]*,[0-9]*\]' | head -1 \
        | tr -d '[]' | tr ',' ' ' \
        | awk '{print int(($1+$3)/2), int(($2+$4)/2)}'
}
tap_id() {      # tap_id <id后缀>: 语义点击(以 dump 定位,不猜像素)
    local c; c=$(bounds "$1")
    if [ -z "$c" ]; then fail "定位 id/$1 失败"; return 1; fi
    tap_at $c
}

# ---- 用例主体 ---------------------------------------------------------------
say "=== VER-01 无眼镜回归基线  $TS  serial=$SER ==="
trap 'A shell am force-stop "$PKG" 2>/dev/null || true' EXIT   # 任何退出路径都恢复 force-stop(§9.7 纪律)

say "[1/7] 测试纪律: force-stop(docs/06 §9.7)"
A shell am force-stop "$PKG"; sleep 1

say "[2/7] 启动主界面"
A shell am start -n "$PKG/.MainActivity" >/dev/null; sleep 4
A shell "ps -A | grep -q \"$PKG\$\"" && pass "主进程存活" || fail "主进程未启动"

say "[3/7] tab 影院(默认落点)+环境条 dot_off 离线态"
shot "base_01_tab_cinema.png"
ui_dump
grep -q '眼镜未连接' "$TMP/ui.xml" && pass "环境条: 眼镜未连接(dot_off 文案)" \
    || fail "环境条眼镜文案缺失"
grep -q '手柄未连接' "$TMP/ui.xml" && pass "环境条: 手柄未连接(dot_off 文案)" \
    || fail "环境条手柄文案缺失"

say "[4/7] tab 设备: 状态卡四行 + 引导卡 + usb_row 离线隐藏"
tap_id nav_glass; sleep 2
shot "base_02_tab_device.png"
ui_dump
grep -q '眼镜屏 · 未检测到' "$TMP/ui.xml" && pass "状态卡: 眼镜屏 · 未检测到" \
    || fail "状态卡眼镜行缺失"
grep -q '当前模式 · 标准' "$TMP/ui.xml" && pass "状态卡: 当前模式 · 标准" \
    || fail "状态卡模式行缺失"
grep -q 'id/mode_std' "$TMP/ui.xml" && pass "引导卡: 标准模式按钮在位" \
    || fail "引导卡标准按钮缺失"
grep -q 'id/mode_remember' "$TMP/ui.xml" && pass "引导卡: 记住偏好在位" \
    || fail "记住偏好缺失"
grep -q 'id/usb_row' "$TMP/ui.xml" && fail "usb_row 离线不应可见" \
    || pass "usb_row 离线隐藏(无 IMU 设备)"

say "[5/7] tab 设置: 授权管理/诊断与工具/版本行"
tap_id nav_set; sleep 2
shot "base_03_tab_settings.png"
ui_dump
grep -q 'id/perm' "$TMP/ui.xml"   && pass "设置: 授权管理入口" || fail "授权管理缺失"
grep -q 'id/diag' "$TMP/ui.xml"   && pass "设置: 诊断与工具入口" || fail "诊断入口缺失"

say "[6/7] 诊断中心 6 行逐一进入+返回(跳转可达性)"
tap_id diag; sleep 2
shot "base_04_diagnostics.png"
row() {  # row <diag_id> <截图名>: 进子页→截图→返回诊断
    tap_id "$1" || return 1; sleep 3
    shot "$2"
    A shell "input -d $DM keyevent 4"; sleep 2
}
row diag_testcard "base_05_diag_testcard.png"
row diag_imu      "base_06_diag_imu.png"
row diag_standby  "base_07_diag_standby_preview.png"
row diag_deskprev "base_08_diag_desk_preview.png"
row diag_ctltest  "base_09_diag_controller_test.png"
row diag_ble      "base_10_diag_ble_scan.png"
pass "诊断 6 行跳转走完(截图见上)"

say "[7/7] 崩溃扫描 + 收尾 force-stop(设备交还)"
CRASH="$(A shell 'logcat -d -b crash 2>/dev/null' | grep -c "com.vrglass.glasstheater" || true)"
if [ "$CRASH" -eq 0 ]; then pass "crash 缓冲区零本包记录"; else fail "crash 缓冲区有 $CRASH 条本包记录"; fi
A shell am force-stop "$PKG"
pass "末尾 force-stop 完成(§9.7 纪律)"

say "=== 完成: $FAILS 项失败; 基线截图在 docs/pm/reports/ver01_baseline/ ==="
[ "$FAILS" -eq 0 ] && echo "✔ 回归基线全部通过" || echo "✘ 存在失败项, 详见 $LOG"
exit "$FAILS"
