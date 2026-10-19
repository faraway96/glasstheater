#!/system/bin/sh
PKG=com.vrglass.hv32
CMD=/storage/emulated/0/Aicode/Vrglass/tools/hv32cmd.sh
OUT=/storage/emulated/0/Aicode/Vrglass/.shots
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
  sleep 3
  sh $CMD "shot g$tag" >/dev/null 2>&1
  sleep 1
  SRC=$(ls -t /storage/emulated/0/Android/data/com.vrglass.hv32/files/shots/g${tag}_*.png 2>/dev/null | head -1)
  cp "$SRC" $OUT/g$tag.png 2>/dev/null; chmod 644 $OUT/g$tag.png 2>/dev/null
}
run_case s0 0
run_case s100 100.0
run_case s200 200.0
run_case s400 400.0
run_case s800 800.0
