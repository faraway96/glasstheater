#!/system/bin/sh
PKG=com.vrglass.hv32
GL=4621527156978103557
CMD=/storage/emulated/0/Aicode/Vrglass/tools/hv32cmd.sh
run_case() {
  tag=$1; scale=$2
  am force-stop $PKG 2>/dev/null; sleep 2
  if [ "$scale" = "0" ]; then
    am start -n $PKG/.MainActivity --ez bars true --ei barsN 8 >/dev/null 2>&1
  else
    am start -n $PKG/.MainActivity --ez bars true --ei barsN 8 --ei helmet 1 --ef helmetS $scale >/dev/null 2>&1
  fi
  sleep 12
  sh $CMD "set vpScale 1.0,1.0" >/dev/null 2>&1
  sh $CMD "set vpOff 0.0,0.0" >/dev/null 2>&1
  sleep 4
  screencap -d $GL /data/local/tmp/b_$tag.raw 2>/dev/null
  cp /data/local/tmp/b_$tag.raw /storage/emulated/0/Aicode/Vrglass/.shots/b_$tag.raw
  chmod 644 /storage/emulated/0/Aicode/Vrglass/.shots/b_$tag.raw
}
run_case x100 100.0
run_case x300 300.0
run_case x500 500.0
