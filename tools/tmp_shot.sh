#!/system/bin/sh
PKG=com.vrglass.hv32
D=/data/media/0/Android/data/com.vrglass.hv32/files/shots
echo "=== shots 目录 ==="
ls -la $D 2>&1 | tail -10
echo "=== app 输出尾部 ==="
tail -30 /data/media/0/Android/data/com.vrglass.hv32/files/hv32_out.txt 2>/dev/null
echo "=== app 日志 ==="
logcat -d -t 2000 -s HV32 2>/dev/null | tail -20
