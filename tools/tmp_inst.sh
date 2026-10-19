#!/system/bin/sh
PKG=com.vrglass.hv32
APK=/storage/emulated/0/Aicode/Vrglass/hvapp32/build/GlassTheaterHV32.apk
echo "=== force-stop ==="
am force-stop $PKG; sleep 3
echo "=== 安装 ==="
pm install -r -d "$APK" 2>&1 | tail -6
echo "=== 结果 ==="
dumpsys package $PKG 2>/dev/null | grep -E "lastUpdateTime|versionName" | head -3
