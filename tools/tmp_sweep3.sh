#!/system/bin/sh
PKG=com.vrglass.hv32
GL=4621527156978103557
CMD=/storage/emulated/0/Aicode/Vrglass/tools/hv32cmd.sh
run_case() {
  tag=$1; scale=$2
  am force-stop $PKG 2>/dev/null; sleep 2
  am start -n $PKG/.MainActivity --ei helmet 1 --ef helmetS $scale >/dev/null 2>&1
  sleep 14
  sh $CMD "set vpScale 1.0,1.0" >/dev/null 2>&1
  sh $CMD "set vpOff 0.0,0.0" >/dev/null 2>&1
  sleep 4
  screencap -d $GL /data/local/tmp/v_$tag.raw 2>/dev/null
  cp /data/local/tmp/v_$tag.raw /storage/emulated/0/Aicode/Vrglass/.shots/v_$tag.raw
  chmod 644 /storage/emulated/0/Aicode/Vrglass/.shots/v_$tag.raw
}
run_case s50 50.0
run_case s200 200.0
run_case s1000 1000.0
run_case s5000 5000.0
