#!/system/bin/sh
echo "=== 全 logcat 里 HV32 相关（不限 tag）==="
logcat -d -t 5000 2>/dev/null | grep -E "HV32|vrglass" | tail -25
echo
echo "=== logcat 缓冲区大小/是否被清 ==="
logcat -g 2>/dev/null | head -3
