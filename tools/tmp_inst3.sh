#!/system/bin/sh
PKG=com.vrglass.hv32
SRC=/storage/emulated/0/Aicode/Vrglass/hvapp32/build/GlassTheaterHV32.apk
APK=/data/local/tmp/hv32.apk
am force-stop $PKG
sleep 3
cp "$SRC" "$APK"
chmod 644 "$APK"
echo "=== 安装 ($(stat -c%s $APK) B) ==="
pm install -r -d "$APK" 2>&1 | tail -4
echo "=== 结果 ==="
dumpsys package $PKG 2>/dev/null | grep -E "lastUpdateTime|versionName" | head -3
