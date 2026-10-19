#!/system/bin/sh
echo "=== 设定日志 ==="
logcat -d 2>/dev/null | grep -E "HelmetOffsetInfo 设定|HelmetOffsetInfo 注入|helmet" | tail -6
echo
echo "=== app 启动日志（HV32 tag, 前40行）==="
logcat -d 2>/dev/null | grep -E " HV32    :" | head -30
