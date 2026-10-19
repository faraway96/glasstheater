#!/system/bin/sh
PKG=com.vrglass.hv32
run_case() {
  tag=$1; helm=$2; scale=$3
  am force-stop $PKG 2>/dev/null
  sleep 1
  logcat -c 2>/dev/null
  if [ "$helm" = "1" ]; then
    am start -n $PKG/.MainActivity --ei helmet 1 --ef helmetS $scale >/dev/null 2>&1
  else
    am start -n $PKG/.MainActivity >/dev/null 2>&1
  fi
  sleep 10
  logcat -d > /data/local/tmp/lc_$tag.txt 2>/dev/null
  echo "===== $tag (helmet=$helm scale=$scale) ====="
  grep "HelmetOffsetInfo 注入 ->" /data/local/tmp/lc_$tag.txt | head -1
  grep -oE "f0 eye=0 .*vp=[0-9,]+" /data/local/tmp/lc_$tag.txt | head -1
  echo
}
run_case S001 1 0.01
run_case S01  1 0.1
run_case S1   1 1.0
run_case S0   0 0
