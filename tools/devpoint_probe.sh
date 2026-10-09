#!/data/data/com.dsharnessmobile.shell/files/usr/bin/bash
# DEV-POINT: 指针投影 A/B 位置取证——同一 padgyro 序列在 新(切线)/旧(线性) 模型下各跑一遍,
# 经 padstate(logcat, 含 ptr=(x,y) proj= sens=)取指针位置, 与黄金值逐点对照。
#
# 用法: ADB_SERIAL=127.0.0.1:5555 bash tools/devpoint_probe.sh
# 前置: GlassTheater 已装且服务运行(手机端开一次 App);无需眼镜/真手柄(位置=服务内 mPtrX/mPtrY
#   实测值, 与镜下渲染同源;无屏时 pushPose 不渲染但值照写)。
# 黄金值(S=1600, f=1331.43, K=22, sens=1.0 中档, 未钳位):
#   tan: yaw10→1034.8  yaw20→1284.4  yaw30→1568.7→钳1480  yaw31→恰1600→钳1480  pitch10→565.2
#   lin: yaw10→1020    yaw20→1240    yaw30→1460           yaw31→1482→钳1480     pitch10→580
set -u
PKG="com.vrglass.glasstheater"
RCV="$PKG/.CmdPadReceiver"
S="${ADB_SERIAL:+-s $ADB_SERIAL}"
PASS=0; FAIL=0

ab() { adb $S shell am broadcast -a "$PKG.CMDPAD_$1" -n "$RCV" >/dev/null; }
gy() { adb $S shell am broadcast -a "$PKG.CMDPAD_GYRO" --ef yaw "$1" --ef pitch "$2" -n "$RCV" >/dev/null; }
gs() { adb $S shell am broadcast -a "$PKG.CMDPAD_GAZESENS" --ei idx "$1" -n "$RCV" >/dev/null; }

ptr() {  # padstate 后从 logcat 抓最新一行 cmdpad state(含 ptr=(x,y) proj=... sens=...)
    sleep 0.6
    ab STATE
    sleep 0.4
    adb $S shell logcat -d -s GlassService 2>/dev/null | grep "cmdpad state" | tail -1 \
        | sed 's/^.*cmdpad state/./'
}
ok()  { echo "  ✔ $1"; PASS=$((PASS+1)); }
bad() { echo "  ✘ $1"; FAIL=$((FAIL+1)); }
expect_ptr() {  # expect_ptr <说明> <期望x> <期望y> <容差px>
    local line ix iy
    line=$(ptr)
    ix=$(echo "$line" | sed 's/.*ptr=(\(-\?[0-9]*\),\(-\?[0-9]*\)).*/\1/')
    iy=$(echo "$line" | sed 's/.*ptr=(\(-\?[0-9]*\),\(-\?[0-9]*\)).*/\2/')
    if ! [ "$ix" -eq "$ix" ] 2>/dev/null; then bad "$1: 无 ptr 记录 [$line]"; return; fi
    if [ $(( ix >= ($2-$4) && ix <= ($2+$4) )) = 1 ] && [ $(( iy >= ($3-$4) && iy <= ($3+$4) )) = 1 ]; then
        ok "$1: 实测($ix,$iy) ≈ 期望($2,$3)±$4"
    else
        bad "$1: 实测($ix,$iy) 期望($2,$3)±$4"
    fi
}

echo "== DEV-POINT 投影 A/B 位置取证 =="
adb $S get-state >/dev/null 2>&1 || { echo "✘ 无设备"; exit 1; }
adb $S logcat -c 2>/dev/null

echo "[0] 灵敏度归一到中档(黄金值口径 sens=1.0;DEV-AXIS 5 档: idx2=1.0), 末尾还原原档"
gs 2; sleep 0.8

echo "[1] padon + 确认新模型(默认 tan)"
ab ON;      sleep 0.8
ab PROJTAN; sleep 0.6
gy 0 0;     sleep 0.4
expect_ptr "中心 padgyro(0,0)" 800 800 1

echo "[2] 新模型(切线)扫描"
gy 10 0;  expect_ptr "tan yaw=10 → x=1034.8" 1034 800 3
gy 20 0;  expect_ptr "tan yaw=20 → x=1284.4" 1284 800 3
gy 30 0;  expect_ptr "tan yaw=30 → 1568.7 钳 1480" 1480 800 1
gy 31 0;  expect_ptr "tan yaw=31 → 62° 视野边界自洽钳 1480" 1480 800 1
gy 0 10;  expect_ptr "tan pitch=10 → y=565.2(抬头→上移)" 800 565 3
gy -10 0; expect_ptr "AXIS tan yaw=-10 → x=565.2(左)" 565 800 3
gy 0 -10; expect_ptr "AXIS tan pitch=-10 → y=1034.8(下)" 800 1035 3
gs 0; sleep 0.6; gy 10 0
expect_ptr "AXIS 档0 sens=0.85: yaw10 → x=999.6" 1000 800 3
gs 4; sleep 0.6; gy 10 0
expect_ptr "AXIS 档4 sens=1.25: yaw10 → x=1093.5" 1094 800 3
gs 2; sleep 0.6   # 回中档(DEV-AXIS 5 档黄金口径 sens=1.0, [3] 线性段同口径)
gy 0 0;   expect_ptr "回中心" 800 800 1

echo "[3] 旧模型(线性)对照序列"
ab PROJLIN; sleep 0.6
gy 0 0;   expect_ptr "lin 中心" 800 800 1
gy 10 0;  expect_ptr "lin yaw=10 → x=1020" 1020 800 2
gy 20 0;  expect_ptr "lin yaw=20 → x=1240" 1240 800 2
gy 30 0;  expect_ptr "lin yaw=30 → x=1460" 1460 800 2
gy 0 10;  expect_ptr "lin pitch=10 → y=580" 800 580 2

echo "[4] 还原新模型 + 灵敏度还原中档缺省(DEV-AXIS: idx2=1.0) + padoff"
ab PROJTAN; sleep 0.4
gs 2;       sleep 0.4
ab OFF;     sleep 0.6
echo "== 断言汇总: PASS=$PASS FAIL=$FAIL =="
[ "$FAIL" -eq 0 ] && echo "✔ 投影 A/B 位置全部与黄金值一致" || echo "✘ 存在偏差, 见上"
exit $([ "$FAIL" -eq 0 ] && echo 0 || echo 1)
