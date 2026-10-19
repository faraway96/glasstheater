#!/system/bin/sh
echo "=== 进程 ==="
ps -A 2>/dev/null | grep hv32
echo "=== 安装版本 ==="
dumpsys package com.vrglass.hv32 2>/dev/null | grep -E "versionName|lastUpdateTime|codePath" | head -5
echo "=== HV32-GLHK 钩子日志 ==="
logcat -d -t 3000 -s HV32-GLHK 2>/dev/null | tail -25
