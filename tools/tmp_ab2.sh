#!/system/bin/sh
PKG=com.vrglass.hv32
run_case() {
  tag=$1; helm=$2
  am force-stop $PKG 2>/dev/null
  sleep 1
  logcat -c 2>/dev/null
  if [ "$helm" = "1" ]; then
    am start -n $PKG/.MainActivity --ei helmet 1 >/dev/null 2>&1
  else
    am start -n $PKG/.MainActivity >/dev/null 2>&1
  fi
  sleep 12
  logcat -d > /data/local/tmp/lc_$tag.txt 2>/dev/null
  echo "===== 案例 $tag (helmet=$helm) ====="
  grep -E "HelmetOffsetInfo 设定|HelmetOffsetInfo 注入|已挂钩" /data/local/tmp/lc_$tag.txt | head -6
  echo "--- 最早的帧 vp ---"
  grep -oE "f[0-9]+ eye=0 .*vp=[0-9,]+" /data/local/tmp/lc_$tag.txt | head -2
  echo
}
run_case A 1
run_case B 0
