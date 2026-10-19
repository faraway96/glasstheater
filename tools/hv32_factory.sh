#!/system/bin/sh
# 恢复 hvr.distortion* 为 Hmd.dll 工厂值（10.x / 11.0.0.105 交叉核对）
# distortion   : 0.9857 0.3807 -0.5079 0.5304
# dispresive   : -0.003 -0.0079 0.0056 0.0078
R() {
  if command -v resetprop >/dev/null 2>&1; then resetprop "$1" "$2"; else setprop "$1" "$2"; fi
}
R hvr.distortion.key0  0.9857
R hvr.distortion.key1  0.3807
R hvr.distortion.key2  -0.5079
R hvr.distortion.key3  0.5304
R hvr.distortion.key4  0
R hvr.distortion.key5  0
R hvr.distortionR.key0 0.9857
R hvr.distortionR.key1 0.3807
R hvr.distortionR.key2 -0.5079
R hvr.distortionR.key3 0.5304
R hvr.distortionR.key4 0
R hvr.distortionR.key5 0
R hvr.distortionB.key0 0.9857
R hvr.distortionB.key1 0.3807
R hvr.distortionB.key2 -0.5079
R hvr.distortionB.key3 0.5304
R hvr.distortionB.key4 0
R hvr.distortionB.key5 0
R hvr.dispresive.key0 -0.003
R hvr.dispresive.key1 -0.0079
R hvr.dispresive.key2 0.0056
R hvr.dispresive.key3 0.0078
R hvr.radius  1.0
R hvr.radiusR 1.0
R hvr.radiusB 1.0
echo "=== 工厂值 ==="
for k in hvr.distortion.key0 hvr.distortion.key1 hvr.distortion.key2 hvr.distortion.key3 \
         hvr.dispresive.key0 hvr.radius; do
  printf "%-24s = %s\n" "$k" "$(getprop $k)"
done
