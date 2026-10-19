#!/data/data/com.dsharnessmobile.shell/files/usr/bin/bash
# 收集 32 位(armeabi-v7a)库到 hvapp32/libs/armeabi-v7a/
#   来源① apk_work/_hvrsdk/lib/armeabi-v7a/  —— 华为 VR SDK 全量 32 位库(29)
#   来源② apk_work/vscreen/lib/armeabi-v7a/  —— 投屏 app 的高层封装(libxr_renderer + 配套 loader)
set -e
ROOT="$(cd "$(dirname "$0")" && pwd)"
BASE="$(cd "$ROOT/.." && pwd)"
DST="$ROOT/libs/armeabi-v7a"
SRC1="$BASE/apk_work/_hvrsdk/lib/armeabi-v7a"
SRC2="$BASE/apk_work/vscreen/lib/armeabi-v7a"
rm -rf "$DST"; mkdir -p "$DST"
cp "$SRC1"/*.so "$DST"/
# loader 用投屏 app 配套的那份(与 libxr_renderer 同批构建, 内嵌默认 runtime manifest)
cp "$SRC2/libxr_loader.so" "$DST/libxr_loader.so"
cp "$SRC2/libxr_renderer.so" "$DST/libxr_renderer.so"
echo "共 $(ls "$DST"/*.so | wc -l) 个 .so, $(du -sh "$DST" | cut -f1)"
ls -l "$DST/libxr_renderer.so" "$DST/libxr_loader.so" "$DST/libvrsdk.so"
