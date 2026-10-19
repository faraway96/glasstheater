#!/system/bin/sh
for h in 0 1 2 3; do
  echo "=== hidraw$h ==="
  cat /sys/class/hidraw/hidraw$h/device/uevent 2>/dev/null | grep -E "HID_NAME|HID_ID"
  for f in report_descriptor country; do
    p=/sys/class/hidraw/hidraw$h/device/$f
    [ -r "$p" ] && echo "  -- $f ($(stat -c%s $p) B)" && od -An -tx1 "$p" | head -20
  done
done
echo "=== USB 接口全览 (12d1) ==="
for d in /sys/bus/usb/devices/*/; do
  v=$(cat $d/idVendor 2>/dev/null)
  [ "$v" = "12d1" ] || continue
  echo "--- $(basename $d) $(cat $d/product 2>/dev/null)"
  for i in $d*:*/; do
    [ -d "$i" ] || continue
    echo "    $(basename $i)  driver=$(basename $(readlink -f $i/driver 2>/dev/null) 2>/dev/null)  bInterfaceClass=$(cat $i/bInterfaceClass 2>/dev/null) sub=$(cat $i/bInterfaceSubClass 2>/dev/null) proto=$(cat $i/bInterfaceProtocol 2>/dev/null)"
  done
done
