#!/data/data/com.dsharnessmobile.shell/files/usr/bin/bash
# GlassTheater HV —— 华为库移植验证 app 构建链
# (独立于产品主线 app/；参考 mouseapp/build.sh 模式)
#
# 与主线构建的关键差异：
#   · 需把 libs/arm64-v8a/*.so 打进 APK 的 lib/arm64-v8a/
#   · 需 extractNativeLibs=true（Manifest 已设）
#   · targetSdk 定 33（与主线一致；华为库为 Android10 产物，若加载失败可下调）
#
# 用法: bash hvapp/build.sh
set -e
ROOT="$(cd "$(dirname "$0")" && pwd)"
WORK="$HOME/build/hvapp"
SDK="$HOME/android_jar/android-33.jar"
KEYSTORE="$ROOT/keystore/hv.keystore"
OUT_APK="$ROOT/build/GlassTheaterHV.apk"
MIN_SDK=26
TGT_SDK=33

rm -rf "$WORK"
mkdir -p "$WORK/gen" "$WORK/classes" "$WORK/lib/arm64-v8a" "$ROOT/build"

echo "[1/7] aapt 生成 R.java + 资源表"
aapt package -f -m -M "$ROOT/AndroidManifest.xml" -S "$ROOT/res" \
    -I "$SDK" -J "$WORK/gen" -A "$ROOT/assets" \
    --min-sdk-version $MIN_SDK --target-sdk-version $TGT_SDK

echo "[2/7] ecj 编译 Java(禁 lambda: -source/-target 1.8)"
java -jar "$HOME/ecj/ecj.jar" -source 1.8 -target 1.8 -encoding UTF-8 \
    -bootclasspath "$SDK" -nowarn -proc:none \
    -d "$WORK/classes" \
    $(find "$ROOT/src" "$WORK/gen" -name '*.java')

echo "[3/7] d8 转 dex"
d8 --release --lib "$SDK" --min-api $MIN_SDK \
    --output "$WORK" $(find "$WORK/classes" -name '*.class')
test -f "$WORK/classes.dex"

echo "[4/7] 打包资源 + 灌 dex + 放 .so"
aapt package -f -M "$ROOT/AndroidManifest.xml" -S "$ROOT/res" \
    -I "$SDK" -F "$WORK/unsigned.apk" -A "$ROOT/assets" \
    --min-sdk-version $MIN_SDK --target-sdk-version $TGT_SDK
(cd "$WORK" && aapt add unsigned.apk classes.dex) >/dev/null

# 把 .so 以 lib/<abi>/ 结构放进 APK（顺序可用 zip 追加；aapt add 亦可）
SO_SRC="$ROOT/libs/arm64-v8a"
if [ ! -d "$SO_SRC" ] || [ -z "$(ls -A "$SO_SRC" 2>/dev/null)" ]; then
    echo "✗ libs/arm64-v8a/ 为空 —— 请先放入 4 个库"; exit 1
fi
for so in "$SO_SRC"/*.so; do
    name="$(basename "$so")"
    cp "$so" "$WORK/lib/arm64-v8a/$name"
    (cd "$WORK" && aapt add unsigned.apk "lib/arm64-v8a/$name") >/dev/null
    echo "      + lib/arm64-v8a/$name"
done

echo "[5/7] zipalign"
zipalign -f 4 "$WORK/unsigned.apk" "$WORK/aligned.apk"

echo "[6/7] 校验 native 库已入包"
unzip -l "$WORK/aligned.apk" | grep -c "lib/arm64-v8a/.*\.so" \
    | xargs -I{} echo "      APK 内 .so 数量: {}"

echo "[7/7] 签名(keystore 首次自动生成)"
if [ ! -f "$KEYSTORE" ]; then
    mkdir -p "$(dirname "$KEYSTORE")"
    keytool -genkeypair -keystore "$KEYSTORE" -alias hv \
        -storepass hvpass -keypass hvpass \
        -keyalg RSA -keysize 2048 -validity 10950 \
        -dname "CN=GlassTheaterHV,O=Vrglass,C=CN"
fi
apksigner sign --ks "$KEYSTORE" --ks-pass pass:hvpass \
    --key-pass pass:hvpass \
    --out "$OUT_APK" "$WORK/aligned.apk"
apksigner verify "$OUT_APK" && echo "✔ 构建完成: $OUT_APK"
