#!/system/bin/sh
PKG=com.vrglass.hv32
GL=4621527156978103557
run_case() {
  tag=$1; helm=$2
  am force-stop $PKG 2>/dev/null; sleep 2
  if [ "$helm" = "1" ]; then
    am start -n $PKG/.MainActivity --ei helmet 1 >/dev/null 2>&1
  else
    am start -n $PKG/.MainActivity >/dev/null 2>&1
  fi
  sleep 16
  sh /storage/emulated/0/Aicode/Vrglass/tools/hv32cmd.sh fboshot >/dev/null 2>&1
  sleep 3
  sh /storage/emulated/0/Aicode/Vrglass/tools/hv32cmd.sh fboshotres 2>&1 | tail -1
  logcat -d -t 200 2>/dev/null | grep "回读" | tail -1
  screencap -d $GL /data/local/tmp/gl_$tag.raw 2>/dev/null
  cp /data/local/tmp/gl_$tag.raw /storage/emulated/0/Aicode/Vrglass/.shots/gl_$tag.raw
  chmod 644 /storage/emulated/0/Aicode/Vrglass/.shots/gl_$tag.raw
  SRC=$(ls -t /storage/emulated/0/Android/data/com.vrglass.hv32/files/shots/fbo_eye0_*.png 2>/dev/null | head -1)
  cp "$SRC" /storage/emulated/0/Aicode/Vrglass/.shots/fbo_$tag.png 2>/dev/null
  chmod 644 /storage/emulated/0/Aicode/Vrglass/.shots/fbo_$tag.png 2>/dev/null
  echo "--- $tag 完成 (helm=$helm) ---"
}
run_case c0 0
run_case c1 1
