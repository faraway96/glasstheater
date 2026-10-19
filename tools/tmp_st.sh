#!/system/bin/sh
PKG=com.vrglass.hv32
echo "=== 进程状态 ==="
ps -A 2>/dev/null | grep hv32
echo "=== 前台 ==="
dumpsys activity activities 2>/dev/null | grep -m3 -E "mResumedActivity|topResumedActivity"
echo "=== 最近崩溃 ==="
logcat -d -t 3000 2>/dev/null | grep -iE "hv32.*(FATAL|died|crash|ANR)|do_freezer_trap" | tail -8
echo "=== app log 尾 ==="
logcat -d -t 1500 -s HV32 2>/dev/null | tail -15
