#!/system/bin/sh
# 干净的剂量-响应序列：每个点都先确保 probe 模式
C=/storage/emulated/0/Aicode/Vrglass/tools/hv32cmd.sh
D=/data/media/0/Android/data/com.vrglass.hv32/files/shots
S=/storage/emulated/0/Aicode/Vrglass/.shots

sh $C "glov 0 0 1" "set vpcomp false" "set mode 5" "set probeN 64" >/dev/null
sleep 6
sh $C "shot d_base" >/dev/null
sleep 2

for s in 1.0 2.0 4.0; do
  sh $C "glov 4 -2 $s" >/dev/null
  sleep 5
  sh $C "state" >/dev/null
  sh $C "shot d_$s" >/dev/null
  sleep 2
done
cp $D/d_*.png $S/ 2>/dev/null
echo done
