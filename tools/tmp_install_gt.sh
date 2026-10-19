#!/system/bin/sh
cp /storage/emulated/0/Aicode/Vrglass/app/build/GlassTheater.apk /data/local/tmp/gt2.apk
chmod 644 /data/local/tmp/gt2.apk
ls -l /data/local/tmp/gt2.apk
pm install -r /data/local/tmp/gt2.apk
echo "install_rc=$?"
