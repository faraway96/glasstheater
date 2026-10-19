#!/system/bin/sh
PKG=com.vrglass.hv32
am force-stop $PKG
sleep 2
logcat -c
am start -n $PKG/.MainActivity --ei size 512
