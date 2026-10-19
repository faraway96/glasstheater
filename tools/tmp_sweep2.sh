#!/system/bin/sh
PKG=com.vrglass.hv32
GL=4621527156978103557
run_case() {
  tag=$1; scale=$2
  am force-stop $PKG 2>/dev/null; sleep 2
  if [ "$scale" = "0" ]; then
    am start -n $PKG/.MainActivity >/dev/null 2>&1
  else
    am start -n $PKG/.MainActivity --ei helmet 1 --ef helmetS $scale >/dev/null 2>&1
  fi
  sleep 16
  logcat -d -t 60 2>/dev/null | grep "HelmetOffsetInfo 注入 ->" | tail -1
  screencap -d $GL /data/local/tmp/s_$tag.raw 2>/dev/null
  cp /data/local/tmp/s_$tag.raw /storage/emulated/0/Aicode/Vrglass/.shots/s_$tag.raw
  chmod 644 /storage/emulated/0/Aicode/Vrglass/.shots/s_$tag.raw
}
run_case base 0
run_case x1 1.0
run_case x10 10.0
run_case x50 50.0
run_case x200 200.0
