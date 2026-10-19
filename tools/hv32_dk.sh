#!/system/bin/sh
# 在线扫畸变系数（不重编译 app）：su -c "sh hv32_dk.sh k0 k1 k2 k3 [radius]"
K0=${1:-0.9857}; K1=${2:-0.3807}; K2=${3:--0.5079}; K3=${4:-0.5304}; RAD=${5:-1.0}
p() { if command -v resetprop >/dev/null 2>&1; then resetprop "$1" "$2"; else setprop "$1" "$2"; fi; }
for ch in "" R B; do
  p "hvr.distortion${ch}.key0" "$K0"
  p "hvr.distortion${ch}.key1" "$K1"
  p "hvr.distortion${ch}.key2" "$K2"
  p "hvr.distortion${ch}.key3" "$K3"
done
p hvr.radius "$RAD"
echo "已设 k=$K0,$K1,$K2,$K3 radius=$RAD  → 需重启 app 生效"
