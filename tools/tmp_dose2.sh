#!/system/bin/sh
C=/storage/emulated/0/Aicode/Vrglass/tools/hv32cmd.sh
D=/data/media/0/Android/data/com.vrglass.hv32/files/shots
S=/storage/emulated/0/Aicode/Vrglass/.shots
for s in 8.0 20.0; do
  sh $C "glov 4 -2 $s" >/dev/null
  sleep 5
  sh $C "shot e_$s" >/dev/null
  sleep 2
done
cp $D/e_*.png $S/ 2>/dev/null
echo done
