#!/system/bin/sh
PKG=com.vrglass.hv32
run() {
  echo "=== $1 ==="
  am force-stop $PKG; sleep 3
  logcat -c 2>/dev/null
  if [ "$2" = "on" ]; then
    am start -n $PKG/.MainActivity --ei helmet 1
  else
    am start -n $PKG/.MainActivity
  fi
  sleep 14
}
run "A 基线(不注入)" off
echo "--- 基线钩子日志 ---"
logcat -d -s HV32-GLHK 2>/dev/null | grep -E "挂钩|HelmetOffsetInfo|helmet" | tail -8
logcat -d -s HV32 2>/dev/null | grep -iE "helmet|init\(" | tail -6
