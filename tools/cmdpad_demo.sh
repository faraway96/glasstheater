#!/data/data/com.dsharnessmobile.shell/files/usr/bin/bash
# DEV-CMDPAD(C): 命令手柄无硬件 E2E 演示——adb broadcast 序列驱动「指针画正方形 →
# 点 Dock 亮度格(托盘浮层开) → 返回键收浮层 → 陀螺命令扫视角 → padoff 还原」。
#
# 用法:  bash tools/cmdpad_demo.sh [adb路径]
#   环境变量 ADB 可指定 adb(缺省依次试 tools/adb_new / tools/adb_real / adb)。
# 前置: 眼镜已插(2D 待机在屏)、GlassTheater 已装且服务运行(手机端开一次 App 即可)、
#   无需真手柄。全程命令注入, 不碰 BLE/USB。
# 断言: 每步以 logcat(GlassService tag) 判到达性;托盘开合为画面效果, 镜下目视确认。
set -u
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
PKG="com.vrglass.glasstheater"
RCV="$PKG/.CmdPadReceiver"
ACT="am broadcast -a $PKG.CMDPAD"
PASS=0; FAIL=0

ADB="${1:-${ADB:-}}"
if [ -z "$ADB" ]; then
    for c in "$ROOT/tools/adb_new" "$ROOT/tools/adb_real" adb; do
        if command -v "$c" >/dev/null 2>&1; then ADB="$c"; break; fi
    done
fi
# 多设备环境: ADB_SERIAL=127.0.0.1:5555 bash tools/cmdpad_demo.sh
S="${ADB_SERIAL:+-s $ADB_SERIAL}"
AD() { "$ADB" $S "$@"; }
echo "== adb = $ADB $S =="
AD get-state >/dev/null 2>&1 || { echo "✘ 无设备连接"; exit 1; }

bc() {  # broadcast 封装: bc ON | bc OFF | bc MOVE x y | bc TAP x y | bc BTN bit down|up | bc GYRO yaw pitch | bc UP
    case "$1" in
        ON)   AD shell am broadcast -a "$PKG.CMDPAD_ON"  -n "$RCV" >/dev/null ;;
        OFF)  AD shell am broadcast -a "$PKG.CMDPAD_OFF" -n "$RCV" >/dev/null ;;
        UP)   AD shell am broadcast -a "$PKG.CMDPAD_UP"  -n "$RCV" >/dev/null ;;
        MOVE) AD shell am broadcast -a "$PKG.CMDPAD_MOVE" --ei x "$2" --ei y "$3" -n "$RCV" >/dev/null ;;
        TAP)  AD shell am broadcast -a "$PKG.CMDPAD_TAP" --ei x "$2" --ei y "$3" -n "$RCV" >/dev/null ;;
        BTN)  AD shell am broadcast -a "$PKG.CMDPAD_BTN" --ei bit "$2" --ei down "$3" -n "$RCV" >/dev/null ;;
        GYRO) AD shell am broadcast -a "$PKG.CMDPAD_GYRO" --ef yaw "$2" --ef pitch "$3" -n "$RCV" >/dev/null ;;
    esac
}

ok()  { echo "  ✔ $1"; PASS=$((PASS+1)); }
bad() { echo "  ✘ $1"; FAIL=$((FAIL+1)); }
expect() {  # expect <说明> <logcat grep 模式>
    sleep 1
    if AD shell logcat -d -s GlassService 2>/dev/null | grep -q "$2"; then ok "$1"; else bad "$1(未找到: $2)"; fi
}

echo "[0/6] 预清理 + 记基线"
AD shell logcat -c >/dev/null 2>&1

echo "[1/6] padon 开启命令手柄"
bc ON
expect "服务确认开启(cmdpad on)" "cmdpad on"

echo "[2/6] 指针画正方形(padmove 绝对触点 0..255 → 1600 内容坐标)"
bc MOVE 140 120; sleep 0.4   # 左上(内容 ≈878,753)
bc MOVE 240 120; sleep 0.4   # 右上
bc MOVE 240 220; sleep 0.4   # 右下
bc MOVE 140 220; sleep 0.4   # 左下
bc MOVE 140 120; sleep 0.4   # 闭合
bc UP
expect "5 笔 padmove 到达管线" "cmdpad padmove 240 220"
expect "抬手收笔(padup)" "cmdpad padup"

echo "[3/6] 点 Dock「亮度」格(中心内容 970,1347 → 触点 155,215)→ 托盘浮层开"
bc TAP 155 215
expect "轻点确认沿命中(handlePrimaryDown)" "触摸按压点击"
expect "cmdpad padtap 回显" "cmdpad padtap 155 215"

echo "[4/6] 返回键(bit5)收浮层 → 陀螺命令扫视角(padgyro)"
bc BTN 5 1; sleep 0.3; bc BTN 5 0
expect "返回键到达(padbtn 5 down)" "cmdpad padbtn 5 down"
bc GYRO 30 0; sleep 0.4         # 右转 30° → 指针右移 769px(DEV-POINT 切线 f·tan30; 旧线性 660)
bc GYRO 30 20; sleep 0.4        # 抬头 20° → 上移 484px(切线 f·tan20; 旧线性 440)
bc GYRO 0 0
expect "陀螺命令投影(padgyro 30 0)" "cmdpad padgyro 30 0"

echo "[5/6] 状态快照 + padoff 还原指针源"
bc OFF
expect "服务确认关闭(cmdpad off)" "cmdpad off"

echo "[6/6] 断言汇总: PASS=$PASS FAIL=$FAIL"
if [ "$FAIL" -eq 0 ]; then
    echo "✔ cmdpad_demo 全程跑通(无硬件命令手柄 E2E)"
    echo "  镜下目视项(脚本无法断言): 正方形轨迹/托盘开合/指针随 padgyro 移动"
    exit 0
else
    echo "✘ 存在未达步骤, 检查: 服务是否运行(手机端开 App)/眼镜是否在屏"
    exit 1
fi
