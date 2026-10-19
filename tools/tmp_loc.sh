#!/system/bin/sh
PKG=com.vrglass.hv32
GL=4621527156978103557
CMD=/storage/emulated/0/Aicode/Vrglass/tools/hv32cmd.sh
OUT=/storage/emulated/0/Aicode/Vrglass/.shots
am force-stop $PKG 2>/dev/null; sleep 2
logcat -c 2>/dev/null
am start -n $PKG/.MainActivity --ez bars true --ei barsN 8 --ei gds 1 >/dev/null 2>&1
sleep 14
sh $CMD "set vpScale 1.0,1.0" >/dev/null 2>&1
sh $CMD "set vpOff 0.0,0.0" >/dev/null 2>&1
sleep 3
echo "=== 启动后矩阵上传(loc 与矩阵) ==="
logcat -d > /data/local/tmp/lc_loc.txt 2>/dev/null
grep -a "矩阵" /data/local/tmp/lc_loc.txt | head -8
echo "=== 逐 loc 精确覆盖 ==="
for loc in 1 2 3; do
  sh $CMD "glov 5 $loc 1.0" >/dev/null 2>&1
  sleep 3
  screencap -d $GL /data/local/tmp/loc_$loc.raw 2>/dev/null
  cp /data/local/tmp/loc_$loc.raw $OUT/loc_$loc.raw
  chmod 644 $OUT/loc_$loc.raw
  echo "  loc=$loc 已覆盖并抓图"
done
sh $CMD "glov 0" >/dev/null 2>&1
