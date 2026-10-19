#!/system/bin/sh
# 临时：卸载壳 app（用户要求，防干扰 hvapp 验证）
# 已备份: /data/local/tmp/shell-backup.apk + app/build/GlassTheater.apk
pm uninstall com.vrglass.glasstheater
echo "rc=$?"
pm list packages | grep glasstheater
