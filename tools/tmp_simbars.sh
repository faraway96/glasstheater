#!/system/bin/sh
PKG=com.vrglass.hv32
CMD=/storage/emulated/0/Aicode/Vrglass/tools/hv32cmd.sh
OUT=/storage/emulated/0/Aicode/Vrglass/.shots
run_case() {
  tag=$1; vp=$2
  am force-stop $PKG 2>/dev/null; sleep 2
  am start -n $PKG/.MainActivity --ez bars true --ei barsN 8 >/dev/null 2>&1
  sleep 12
  if [ "$vp" = "full" ]; then
    sh $CMD "set vpScale 1.0,1.0" >/dev/null 2>&1
    sh $CMD "set vpOff 0.0,0.0" >/dev/null 2>&1
    sleep 3
  fi
  sh $CMD "shot $tag" | tail -1
  sleep 1
  SRC=$(ls -t /storage/emulated/0/Android/data/com.vrglass.hv32/files/shots/${tag}_*.png 2>/dev/null | head -1)
  cp "$SRC" $OUT/$tag.png 2>/dev/null
  chmod 644 $OUT/$tag.png 2>/dev/null
  echo "$tag: $SRC"
}
run_case simd 0
run_case simf full
