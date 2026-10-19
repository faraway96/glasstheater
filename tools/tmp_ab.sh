#!/system/bin/sh
C=/storage/emulated/0/Aicode/Vrglass/tools/hv32cmd.sh
D=/data/media/0/Android/data/com.vrglass.hv32/files/shots
S=/storage/emulated/0/Aicode/Vrglass/.shots
mkdir -p $S

echo "### 基线（helmet 关闭）：probe 模式、关补偿"
sh $C "glov 0 0 1" "set vpcomp false" "set mode 5" "set probeN 64" >/dev/null 2>&1
sleep 6
sh $C "shot ab_base" >/dev/null 2>&1
sleep 2
echo "done base"
