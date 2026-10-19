#!/system/bin/sh
# hv32 文件通道控制台（root 执行）
# 用法: sh hv32cmd.sh "<命令1>" ["<命令2>" ...]
# 原理：app 每 400ms 轮询 hv32_cmd.txt，执行后追加结果到 hv32_out.txt
D=/data/media/0/Android/data/com.vrglass.hv32/files
PKG=com.vrglass.hv32
UID_APP=$(dumpsys package $PKG 2>/dev/null | grep -m1 "userId=" | sed 's/.*userId=\([0-9]*\).*/\1/')
[ -z "$UID_APP" ] && UID_APP=10339

# 记录当前 out 文件大小，只读新增部分
BEFORE=$(wc -c < "$D/hv32_out.txt" 2>/dev/null || echo 0)

printf '%s\n' "$@" > "$D/hv32_cmd.txt"
chown $UID_APP:$UID_APP "$D/hv32_cmd.txt"
chmod 660 "$D/hv32_cmd.txt"

# 等结果（每条命令最多等 ~4s）
i=0
while [ $i -lt 20 ]; do
    sleep 0.5
    NOW=$(wc -c < "$D/hv32_out.txt" 2>/dev/null || echo 0)
    if [ "$NOW" -gt "$BEFORE" ]; then
        # 再等一拍确保写完
        sleep 0.6
        break
    fi
    i=$((i+1))
done
tail -c +$((BEFORE+1)) "$D/hv32_out.txt" 2>/dev/null
