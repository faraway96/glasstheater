#!/system/bin/sh
# 畸变系数扫描：验证「采样窗口宽度 ∝ 1/key0」这个可证伪预测。
#
# 背景：VrVBO::getUV 里 out = nx*sc / [this+40]，而 [+40] = getDispresiveScale(1.0)
#       在 c1..c5=0 时 = c0 = key0。故窗口宽度应正比于 1/key0。
#   已知基准：key0=1.0 → U 跨度 7.06%（实测）
#   预测    ：key0=0.5 → 14.1%   key0=0.2 → 35.3%   key0=0.0705 → 100%
#
# 用法: sh hv32_sweep.sh <key0> <tag>
set -e
K0="$1"
TAG="$2"
ROOT=/storage/emulated/0/Aicode/Vrglass
D=/data/media/0/Android/data/com.vrglass.hv32/files/shots

R() {
  if command -v resetprop >/dev/null 2>&1; then resetprop "$1" "$2"; else setprop "$1" "$2"; fi
}

# 只让 key0 非零，其余全 0 —— 这样 getDispresiveScale(1.0) = c0 = key0，关系最干净
R hvr.distortion.key0  "$K0"
R hvr.distortion.key1  0
R hvr.distortion.key2  0
R hvr.distortion.key3  0
R hvr.distortion.key4  0
R hvr.distortion.key5  0
R hvr.distortionR.key0 "$K0"
R hvr.distortionR.key1 0
R hvr.distortionR.key2 0
R hvr.distortionR.key3 0
R hvr.distortionB.key0 "$K0"
R hvr.distortionB.key1 0
R hvr.distortionB.key2 0
R hvr.distortionB.key3 0

echo "=== key0=$K0 tag=$TAG ==="
echo "getprop 复核: $(getprop hvr.distortion.key0)"

am force-stop com.vrglass.hv32
sleep 2
am start -n com.vrglass.hv32/.MainActivity >/dev/null
sleep 30

# 关键：vpcomp=false —— 测【原始未补偿窗口】，否则测到的是我们自己的补偿值
sh $ROOT/tools/hv32cmd.sh "set vpcomp false" "set mode 5" "set probeN 64" >/dev/null
sleep 6
sh $ROOT/tools/hv32cmd.sh "state" "shot $TAG" 2>&1 | grep -E "OK mode|tag="
cp $D/${TAG}*.png $ROOT/.shots/ 2>/dev/null || true
echo "已存: $ROOT/.shots/${TAG}_854x369.png"
