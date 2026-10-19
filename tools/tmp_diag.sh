#!/system/bin/sh
PKG=com.vrglass.hv32
echo "=== state ==="
sh /storage/emulated/0/Aicode/Vrglass/tools/hv32cmd.sh "state" 2>&1 | tail -3
echo
echo "=== displays ==="
dumpsys display 2>/dev/null | grep -E "^  Display|mDisplayId|DisplayDeviceInfo|FLAG_SECURE" | head -12
echo
echo "=== SurfaceView / 窗口 ==="
dumpsys window 2>/dev/null | grep -iE "vrglass|SurfaceView" | head -8
