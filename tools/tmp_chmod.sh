#!/system/bin/sh
echo "=== 当前权限/SELinux ==="
ls -laZ /dev/hidraw1 2>/dev/null || ls -la /dev/hidraw1
echo
echo "=== chmod 666 后 ==="
chmod 666 /dev/hidraw1 /dev/hidraw2 /dev/hidraw0 2>/dev/null
ls -laZ /dev/hidraw1 2>/dev/null || ls -la /dev/hidraw1
echo
echo "=== restorecon 尝试 ==="
restorecon -v /dev/hidraw1 2>&1 | head -3
