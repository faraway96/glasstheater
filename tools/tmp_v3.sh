#!/system/bin/sh
PKG=com.vrglass.hv32
echo "=== 注入运行是否真的开了 ==="
logcat -d -t 8000 2>/dev/null | grep -E "HV32-GLHK|helmet|HelmetOffsetInfo" | tail -8
echo
echo "=== intent extra 是否带上 ==="
dumpsys activity activities 2>/dev/null | grep -m2 -A2 "vrglass" | head -8
