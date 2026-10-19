#!/system/bin/sh
# 大文件操作：先落盘到 /data/local/tmp，再检索
logcat -d > /data/local/tmp/lc_full.txt 2>/dev/null
echo "落盘行数: $(wc -l < /data/local/tmp/lc_full.txt)"
echo "=== HelmetOffset 相关 ==="
grep -E "HelmetOffsetInfo 设定|HelmetOffsetInfo 注入|helmet" /data/local/tmp/lc_full.txt | tail -8
echo
echo "=== HV32 启动段（前25行）==="
grep " HV32    : " /data/local/tmp/lc_full.txt | head -25
