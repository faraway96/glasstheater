#!/system/bin/sh
echo "=== 已加载的 VR/HID 相关模块 ==="
lsmod 2>/dev/null | grep -iE "vr|hid" | head -20
echo
echo "=== USB 驱动目录 ==="
ls /sys/bus/usb/drivers/ 2>/dev/null | head -30
echo
echo "=== 12d1 设备各接口归属 ==="
for d in /sys/bus/usb/devices/2-1.1:1.* /sys/bus/usb/devices/2-1.2:1.*; do
  [ -e "$d" ] || continue
  drv=$(basename "$(readlink -f $d/driver 2>/dev/null)" 2>/dev/null)
  echo "$(basename $d)  class=$(cat $d/bInterfaceClass) sub=$(cat $d/bInterfaceSubClass) proto=$(cat $d/bInterfaceProtocol)  driver=$drv"
done
echo
echo "=== /dev 下 hwvr / hid 相关 ==="
ls -la /dev/ 2>/dev/null | grep -iE "hwvr|hidraw|vr"
echo
echo "=== 是否有 huawei 相关驱动 bind ==="
for d in /sys/bus/usb/devices/2-1.1:1.* /sys/bus/usb/devices/2-1.2:1.*; do
  [ -e "$d/driver" ] && echo "$(basename $d) -> $(readlink -f $d/driver)"
done
