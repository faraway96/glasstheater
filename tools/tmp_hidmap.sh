#!/system/bin/sh
echo "=== USB: 眼镜接口 ==="
for d in /sys/bus/usb/devices/*/; do
  v=$(cat $d/idVendor 2>/dev/null); p=$(cat $d/idProduct 2>/dev/null)
  [ -n "$v" ] && echo "$(basename $d)  $v:$p  $(cat $d/product 2>/dev/null)"
done
echo
echo "=== hidraw -> USB 映射 ==="
for h in /sys/class/hidraw/hidraw*; do
  n=$(basename $h)
  dev=$(readlink -f $h/device 2>/dev/null)
  echo "$n"
  echo "    syspath: $dev"
  # 往上找 USB 接口
  d=$dev
  for i in 1 2 3 4 5 6; do
    d=$(dirname $d)
    [ -f $d/idVendor ] && echo "    usb: $(cat $d/idVendor):$(cat $d/idProduct) $(cat $d/product 2>/dev/null)" && break
  done
  echo "    uevent: $(cat $h/device/uevent 2>/dev/null | tr '\n' ' ')"
done
