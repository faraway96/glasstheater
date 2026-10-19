#!/system/bin/sh
PKG=com.vrglass.hv32
echo "=== 基线 vp（f 帧日志）==="
logcat -d -t 6000 2>/dev/null | grep -E "f[0-9]+ eye=" | tail -3
echo
echo "### 注入 helmet 1.0,-5.0,-1.0,6.0 并重启"
am force-stop $PKG; sleep 3
am start -n $PKG/.MainActivity --ei helmet 1 2>&1 | tail -1
sleep 16
echo "=== 注入后 vp ==="
logcat -d -t 6000 2>/dev/null | grep -E "f[0-9]+ eye=|HelmetOffsetInfo" | tail -5
