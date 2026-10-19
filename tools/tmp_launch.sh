#!/system/bin/sh
PKG=com.vrglass.hv32
am force-stop $PKG
sleep 1
am start -n $PKG/.MainActivity --ez simdisplay true
