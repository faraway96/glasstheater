#!/data/data/com.dsharnessmobile.shell/files/usr/bin/bash
# GlassTheater HV32 —— 华为高层渲染封装(libxr_renderer.so)验证 app 构建链
#
# 与 hvapp/ 的关键差异：
#   · ABI = armeabi-v7a（libxr_renderer.so 只有 32 位实现）
#   · 纯 Java 驱动，无自写 native 代码（EGL 由库内部 EglManager 管理）
#   · 需 extractNativeLibs=true（NativeLib.loadSo 用绝对路径 System.load）
#
# 用法: bash hvapp32/build.sh
set -e
ROOT="$(cd "$(dirname "$0")" && pwd)"
WORK="$HOME/build/hvapp32"
SDK="$HOME/android_jar/android-33.jar"
KEYSTORE="$ROOT/keystore/hv32.keystore"
OUT_APK="$ROOT/build/GlassTheaterHV32.apk"
ABI=armeabi-v7a
MIN_SDK=26
TGT_SDK=33

rm -rf "$WORK"
mkdir -p "$WORK/gen" "$WORK/classes" "$WORK/lib/$ABI" "$ROOT/build"

echo "[1/6] aapt 生成 R.java"
aapt package -f -m -M "$ROOT/AndroidManifest.xml" -S "$ROOT/res" \
    -I "$SDK" -J "$WORK/gen" \
    --min-sdk-version $MIN_SDK --target-sdk-version $TGT_SDK

echo "[2/6] ecj 编译 Java"
java -jar "$HOME/ecj/ecj.jar" -source 1.8 -target 1.8 -encoding UTF-8 \
    -bootclasspath "$SDK" -nowarn -proc:none \
    -d "$WORK/classes" \
    $(find "$ROOT/src" "$WORK/gen" -name '*.java')

echo "[3/6] d8 转 dex"
d8 --release --lib "$SDK" --min-api $MIN_SDK \
    --output "$WORK" $(find "$WORK/classes" -name '*.class')
test -f "$WORK/classes.dex"

echo "[3.5/6] 编译 native 垫片 (armv7a) —— vsync 心跳 + fdsan 降级 + 头盔偏移注入"
SHIM_DIR="$WORK/shim"
STUB_DIR="$WORK/stub32"
mkdir -p "$SHIM_DIR" "$STUB_DIR"
# 先用桩库造出 32 位的 libdl.so / liblog.so / libc.so（仅为链接期产生 DT_NEEDED，
# 因为 -nostdlib 产物若没有任何 DT_NEEDED，加载器解析 dlopen 时会报
# "cannot locate symbol dlopen"）。桩文件不进 APK。
TARGET32="-target armv7a-linux-androideabi24 -fPIC -shared -nostdlib -O2"
clang $TARGET32 -o "$STUB_DIR/libdl.so"  "$ROOT/jni/stub/libdl.c"
clang $TARGET32 -o "$STUB_DIR/liblog.so" "$ROOT/jni/stub/liblog.c"
clang $TARGET32 -o "$STUB_DIR/libc.so"   "$ROOT/jni/stub/libc.c"
clang $TARGET32 -o "$SHIM_DIR/libhvsync.so" "$ROOT/jni/hvsync.c" \
    -L"$STUB_DIR" -ldl -llog
# 眼镜光学偏移注入：替换 VRRenderImplCommon::getHelmetOffsetInfo 的 GOT 槽
# （真值只能在华为机上从眼镜 HID 读到；厂商路径在无 hwvr 的机器上恒为零）
clang $TARGET32 -o "$SHIM_DIR/libhvhelmet.so" "$ROOT/jni/hvhelmet.c" \
    -L"$STUB_DIR" -ldl -llog -lc
# 眼镜 IMU → 厂商运行时：libWalleDev 设备链路的 open/ioctl/poll/read/close GOT 钩子
# （探测态透传；注入态把 openDev 的 fd 换成我们喂 60B HID 帧的管道）
clang $TARGET32 -o "$SHIM_DIR/libhvpose.so" "$ROOT/jni/hvpose.c" \
    -L"$STUB_DIR" -ldl -llog -lc
# 3DoF 手柄链路注入：走厂商接收端（rsm 的 InitModule/StartModule(7) + PushCtrlInfo(0x7A 帧)）
# 依据全部来自 libruntime_service_module.so 反汇编（见 jni/hvinject3dof.c 头注释）
clang $TARGET32 -o "$SHIM_DIR/libhvinject3dof.so" "$ROOT/jni/hvinject3dof.c" \
    -L"$STUB_DIR" -ldl -llog -lc
# 原厂渲染链路全参数抓取器：hook libvrsdk 的关键函数 + 全部 GL uniform 上传，
# 原样导出为二进制定长记录（tools/hvgrab_decode.py 解析）。只读取证、不改行为。
clang $TARGET32 -o "$SHIM_DIR/libhvgrab.so" "$ROOT/jni/hvgrab.c" \
    -L"$STUB_DIR" -ldl -llog -lc
for so in libhvsync.so libhvhelmet.so libhvpose.so libhvinject3dof.so libhvgrab.so; do
    echo "      --- $so ---"
    readelf -h "$SHIM_DIR/$so" | grep -E "Class:|Machine:" | sed 's/^/      /'
    readelf -d "$SHIM_DIR/$so" | grep NEEDED | awk '{print "        DT_NEEDED "$5}'
    readelf --dyn-syms -W "$SHIM_DIR/$so" \
        | grep -E "Java_com_vrglass_hv32" | awk '{print "        "$8}'
done

echo "[4/6] 打包 + 灌 dex + 放 32 位 .so"
aapt package -f -M "$ROOT/AndroidManifest.xml" -S "$ROOT/res" \
    -A "$ROOT/assets" \
    -I "$SDK" -F "$WORK/unsigned.apk" \
    --min-sdk-version $MIN_SDK --target-sdk-version $TGT_SDK
(cd "$WORK" && aapt add unsigned.apk classes.dex) >/dev/null

SO_SRC="$ROOT/libs/$ABI"
if [ ! -d "$SO_SRC" ] || [ -z "$(ls -A "$SO_SRC" 2>/dev/null)" ]; then
    echo "✗ libs/$ABI/ 为空 —— 请先执行 fetch_libs.sh 放入 32 位库"; exit 1
fi
n=0
for so in "$SO_SRC"/*.so "$SHIM_DIR"/*.so; do
    name="$(basename "$so")"
    cp "$so" "$WORK/lib/$ABI/$name"
    (cd "$WORK" && aapt add unsigned.apk "lib/$ABI/$name") >/dev/null
    n=$((n+1))
done
echo "      + $n 个 .so"

echo "[5/6] zipalign"
zipalign -f 4 "$WORK/unsigned.apk" "$WORK/aligned.apk"

echo "[6/6] 签名 + 校验"
if [ ! -f "$KEYSTORE" ]; then
    mkdir -p "$(dirname "$KEYSTORE")"
    keytool -genkeypair -keystore "$KEYSTORE" -alias hv32 \
        -storepass hvpass -keypass hvpass \
        -keyalg RSA -keysize 2048 -validity 10950 \
        -dname "CN=GlassTheaterHV32,O=Vrglass,C=CN"
fi
apksigner sign --ks "$KEYSTORE" --ks-pass pass:hvpass \
    --key-pass pass:hvpass \
    --out "$OUT_APK" "$WORK/aligned.apk"
apksigner verify "$OUT_APK"
unzip -l "$OUT_APK" | grep -c "lib/$ABI/.*\.so" | xargs -I{} echo "      APK 内 $ABI .so 数量: {}"
echo "✔ 构建完成: $OUT_APK"
