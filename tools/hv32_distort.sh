#!/system/bin/sh
# 注入华为镜片畸变系数（出厂值，来自 Hmd.dll 11.0.0.105 反解）
# 背景：hvr.distortion.key0..5 全空 → VrVBO::setDistortion 烘出的 UV 缩放恒 0
#       → 畸变网格顶点 UV 塌缩到 (0,0) → 合成器把纹理 (0,0) 一个像素拉满全屏。
# 用法: su -c "sh /data/local/tmp/hv32_distort.sh <k0> <k1> <k2> <k3>"
K0=${1:-0.9857}
K1=${2:-0.3807}
K2=${3:--0.5079}
K3=${4:-0.5304}

resetprop_if() {
  if command -v resetprop >/dev/null 2>&1; then
    resetprop "$1" "$2"
  else
    setprop "$1" "$2"
  fi
}

# G 通道主畸变
resetprop_if hvr.distortion.key0 "$K0"
resetprop_if hvr.distortion.key1 "$K1"
resetprop_if hvr.distortion.key2 "$K2"
resetprop_if hvr.distortion.key3 "$K3"
resetprop_if hvr.distortion.key4 0
resetprop_if hvr.distortion.key5 0
# R/B 通道色差（先跟主通道一致，能出画面后再单独标定）
resetprop_if hvr.distortionR.key0 "$K0"
resetprop_if hvr.distortionR.key1 "$K1"
resetprop_if hvr.distortionR.key2 "$K2"
resetprop_if hvr.distortionR.key3 "$K3"
resetprop_if hvr.distortionB.key0 "$K0"
resetprop_if hvr.distortionB.key1 "$K1"
resetprop_if hvr.distortionB.key2 "$K2"
resetprop_if hvr.distortionB.key3 "$K3"
# 半径
resetprop_if hvr.radius 1.0

echo "=== 注入后 ==="
for k in hvr.distortion.key0 hvr.distortion.key1 hvr.distortion.key2 hvr.distortion.key3 hvr.radius; do
  printf "%-26s = %s\n" "$k" "$(getprop $k)"
done
