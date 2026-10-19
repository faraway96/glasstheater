#!/system/bin/sh
PKG=com.vrglass.hv32
GL=4621527156978103557
CMD=/storage/emulated/0/Aicode/Vrglass/tools/hv32cmd.sh
OUT=/storage/emulated/0/Aicode/Vrglass/.shots
am force-stop $PKG 2>/dev/null; sleep 2
am start -n $PKG/.MainActivity --ez bars true --ei barsN 8 --ei gds 1 >/dev/null 2>&1
sleep 14
sh $CMD "set vpScale 1.0,1.0" >/dev/null 2>&1
sh $CMD "set vpOff 0.0,0.0" >/dev/null 2>&1
sleep 2
sh $CMD "glov 5 -1 1.0" | tail -1
sleep 4
screencap -d $GL /data/local/tmp/pair8.raw 2>/dev/null
cp /data/local/tmp/pair8.raw $OUT/pair8.raw; chmod 644 $OUT/pair8.raw
