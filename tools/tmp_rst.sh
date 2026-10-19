#!/system/bin/sh
PKG=com.vrglass.hv32
echo "=== 清 freezer 冻结 ==="
am force-stop $PKG 2>/dev/null
sleep 2
# 解除可能的 freezer 陷阱
dumpsys deviceidle whitelist +$PKG >/dev/null 2>&1
cmd activity unfreeze $PKG >/dev/null 2>&1
echo "=== 启动（基线，不注入）==="
am start -n $PKG/.MainActivity 2>&1 | tail -2
sleep 16
echo "=== 进程 ==="
ps -A 2>/dev/null | grep hv32
echo "=== 关键日志 ==="
logcat -d -t 4000 -s HV32 HV32-GLHK 2>/dev/null | grep -E "nativeInstall|已挂钩|HelmetOffsetInfo|init\(ctx|首帧|帧数|helmet|✗" | tail -15
