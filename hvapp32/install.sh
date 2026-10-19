#!/system/bin/sh
# 覆盖安装 hvapp32（保留数据）
# APK 必须落在 system_server 可读的 /data/local/tmp（sdcard 是 FUSE，SELinux 读不到）
SRC=/storage/emulated/0/Aicode/Vrglass/hvapp32/build/GlassTheaterHV32.apk
DST=/data/local/tmp/GlassTheaterHV32.apk
cp "$SRC" "$DST" 2>&1
chmod 644 "$DST" 2>&1
echo "--- pm install ---"
pm install -r "$DST" 2>&1 | tail -20
