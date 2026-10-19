#!/system/bin/sh
echo "=== getHelmetOffsetInfo 相关 ==="
logcat -d -t 8000 2>/dev/null | grep -iE "getHelmetOffsetInfo|offsetInfo is nullptr|HelmetOffset|VrVBO|setDistortion|GetGlassParams|distortion" | tail -60
echo "=== 我们的 app 日志尾部 ==="
tail -60 /data/media/0/Android/data/com.vrglass.hv32/files/hv32_out.txt 2>/dev/null
