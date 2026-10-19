#!/system/bin/sh
APK=/storage/emulated/0/Aicode/Vrglass/hvapp32/build/GlassTheaterHV32.apk
PKG=com.vrglass.hv32
cp "$APK" /data/local/tmp/hv32.apk
pm install -r /data/local/tmp/hv32.apk
pm grant $PKG android.permission.READ_MEDIA_VIDEO 2>/dev/null
pm grant $PKG android.permission.READ_EXTERNAL_STORAGE 2>/dev/null
am force-stop $PKG
sleep 1
# ★ 关键：不带任何 extra，模拟「从桌面点图标打开」
monkey -p $PKG -c android.intent.category.LAUNCHER 1
