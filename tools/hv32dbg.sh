#!/system/bin/sh
# hv32 调试 helper（文件通道版 —— shell 的 SELinux 连不上 app 的 socket，走文件）
# 用法:
#   sh hv32dbg.sh install           安装并启动
#   sh hv32dbg.sh cmd "<命令>"       发命令（400ms 内生效，不重编译）
#   sh hv32dbg.sh tail              看结果
#   sh hv32dbg.sh clear             清空结果文件
APK=/storage/emulated/0/Aicode/Vrglass/hvapp32/build/GlassTheaterHV32.apk
PKG=com.vrglass.hv32
CMD=/sdcard/hv32_cmd.txt
OUT=/sdcard/hv32_out.txt

case "$1" in
  install)
    cp "$APK" /data/local/tmp/hv32.apk
    pm install -r /data/local/tmp/hv32.apk
    pm grant $PKG android.permission.READ_MEDIA_VIDEO 2>/dev/null
    pm grant $PKG android.permission.READ_EXTERNAL_STORAGE 2>/dev/null
    am force-stop $PKG
    sleep 1
    am start -n $PKG/.MainActivity --ez autoprobe true
    ;;
  cmd)
    shift
    printf '%s\n' "$*" > "$CMD"
    sleep 1
    tail -20 "$OUT"
    ;;
  tail)
    tail -40 "$OUT"
    ;;
  clear)
    : > "$OUT"
    : > "$CMD"
    echo cleared
    ;;
  *)
    echo "用法: $0 {install|cmd <命令>|tail|clear}"
    ;;
esac
