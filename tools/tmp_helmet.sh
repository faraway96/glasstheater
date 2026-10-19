#!/system/bin/sh
# 基线实验：先装、启动（不注入 helmet），确认基线窗口
PKG=com.vrglass.hv32
APK=/storage/emulated/0/Aicode/Vrglass/hvapp32/build/GlassTheaterHV32.apk
am force-stop $PKG
sleep 2
pm install -r -d "$APK" 2>&1 | tail -2
sleep 2
logcat -c
am start -n $PKG/.MainActivity
