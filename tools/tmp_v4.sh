#!/system/bin/sh
PKG=com.vrglass.hv32
echo "=== app 文件输出里的钩子/注入日志 ==="
grep -aE "nativeInstall|已挂钩|HelmetOffsetInfo|helmet" /data/media/0/Android/data/com.vrglass.hv32/files/hv32_out.txt 2>/dev/null | tail -8
echo
echo "=== app 输出文件的修改时间 ==="
ls -la /data/media/0/Android/data/com.vrglass.hv32/files/hv32_out.txt 2>/dev/null
echo
echo "=== 当前 logcat(全)里 GLHK ==="
logcat -d 2>/dev/null | grep -E "GLHK" | tail -5
