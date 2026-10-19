#!/system/bin/sh
C=/storage/emulated/0/Aicode/Vrglass/tools/hv32cmd.sh
echo "### 基线：vp（不注入 helmet）"
sh $C "state" 2>&1 | tail -2
logcat -d -t 3000 2>/dev/null | grep -E "vp=" | tail -2
