#!/system/bin/sh
PKG=com.vrglass.hv32
GL=4621527156978103557
CMD=/storage/emulated/0/Aicode/Vrglass/tools/hv32cmd.sh
OUT=/storage/emulated/0/Aicode/Vrglass/.shots
run_case() {
  tag=$1; mode=$2
  am force-stop $PKG 2>/dev/null; sleep 2
  am start -n $PKG/.MainActivity --ez bars true --ei barsN 8 --ei gds $mode >/dev/null 2>&1
  sleep 14
  sh $CMD "set vpScale 1.0,1.0" >/dev/null 2>&1
  sh $CMD "set vpOff 0.0,0.0" >/dev/null 2>&1
  sleep 4
  sh $CMD state | tail -1
  screencap -d $GL /data/local/tmp/gds_$tag.raw 2>/dev/null
  cp /data/local/tmp/gds_$tag.raw $OUT/gds_$tag.raw
  chmod 644 $OUT/gds_$tag.raw
  logcat -d -t 60 2>/dev/null | grep -E "getDispresiveScale 覆盖|已挂钩 VrDistortion" | tail -2
}
run_case off 0
run_case on 1
