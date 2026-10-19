#!/system/bin/sh
APK=/storage/emulated/0/Aicode/Vrglass/hvapp32/build/GlassTheaterHV32.apk
PKG=com.vrglass.hv32
cp "$APK" /data/local/tmp/hv32.apk
pm install -r /data/local/tmp/hv32.apk
pm grant $PKG android.permission.READ_MEDIA_VIDEO 2>/dev/null
pm grant $PKG android.permission.READ_EXTERNAL_STORAGE 2>/dev/null
echo "--- permissions ---"
dumpsys package $PKG | grep -A2 "runtime permissions" | head -12
