#!/system/bin/sh
APK=/storage/emulated/0/Aicode/Vrglass/hvapp32/build/GlassTheaterHV32.apk
PKG=com.vrglass.hv32
cp "$APK" /data/local/tmp/hv32.apk
pm install -r /data/local/tmp/hv32.apk >/dev/null 2>&1
pm grant $PKG android.permission.READ_MEDIA_VIDEO 2>/dev/null
pm grant $PKG android.permission.READ_EXTERNAL_STORAGE 2>/dev/null
am force-stop $PKG
sleep 1
# 用 4096 的纹理边长再测同一探针
am start -n $PKG/.MainActivity --ei size 4096
