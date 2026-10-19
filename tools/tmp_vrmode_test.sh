#!/data/data/com.dsharnessmobile.shell/files/usr/bin/bash
# 验证 ro.vr.mode=true 是否修好了 VrPhoneParams 分支 → updateConstParams 的 s18
# 用法: su -c 'sh tools/tmp_vrmode_test.sh'
PKG=com.vrglass.hv32
ACT=$PKG/.MainActivity
OUT=/storage/emulated/0/Aicode/Vrglass/.shots/vrmode_log.txt

echo "=== 关键属性 ==="
echo "  ro.vr.mode   = $(getprop ro.vr.mode)"
echo "  ro.vr.surport= $(getprop ro.vr.surport)"
echo "  ro.product.name=$(getprop ro.product.name)"

for i in 1 2 3 4 5; do
  echo "--- 第 $i 次尝试（厂商链初始化是概率性的）---"
  am force-stop $PKG
  sleep 2
  logcat -c 2>/dev/null
  am start -n $ACT --ez bars true --ei barsN 8 >/dev/null 2>&1
  sleep 22
  logcat -d > /data/local/tmp/hv32_run.txt 2>/dev/null
  # 判据：updateConstParams 被调用 且 s4 非 0
  if grep -q "updateConstParams" /data/local/tmp/hv32_run.txt; then
    echo "  ✔ updateConstParams 已触发"
    break
  fi
  echo "  未触发（vendor 链没起来），重试…"
done

cp -f /data/local/tmp/hv32_run.txt $OUT 2>/dev/null
echo
echo "=== updateConstParams 关键行 ==="
grep -E "updateConstParams" /data/local/tmp/hv32_run.txt | tail -12
echo
echo "=== setDistortion / GetGlassParams ==="
grep -E "setDistortion|GetGlassParams" /data/local/tmp/hv32_run.txt | tail -8
echo
echo "完整日志: $OUT"
