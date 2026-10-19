#!/data/data/com.dsharnessmobile.shell/files/usr/bin/bash
# hw.sh —— 通过常驻 adbpy 会话在华为手机（NOH-AN01）上执行 shell 命令
# 用法: bash tools/hw.sh '命令'      （只授权一次，之后复用同一条连接）
BASE=/storage/emulated/0/Aicode/Vrglass
REQ=$BASE/tools/.adb_req
OUT=$BASE/tools/.adb_out
DONE=$BASE/tools/.adb_done

rm -f "$DONE" "$OUT"
printf '%s\n' "$1" > "$REQ"
for i in $(seq 1 6000); do
  [ -f "$DONE" ] && break
  sleep 0.2
done
if [ -f "$DONE" ]; then
  cat "$OUT"
  rm -f "$DONE"
else
  echo "[hw.sh] 超时：常驻 adb 会话无响应（检查后台任务是否还活着）"
fi
