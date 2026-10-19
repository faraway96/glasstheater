#!/system/bin/sh
APK=/storage/emulated/0/Aicode/Vrglass/hvapp32/build/GlassTheaterHV32.apk
echo "=== 完整 install 输出 ==="
pm install -r -d "$APK" 2>&1 | head -20
echo
echo "=== APK 信息 ==="
ls -la "$APK"
