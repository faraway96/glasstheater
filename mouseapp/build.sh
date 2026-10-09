#!/data/data/com.dsharnessmobile.shell/files/usr/bin/bash
# HMouse(手柄鼠标) 无 Gradle 六步构建链: aapt → ecj → d8 → 打包 → zipalign → apksigner
# (APP-MOUSE1; 参考 app/build.sh 只读不执行; 包名 com.vrglass.hmouse, debug 签名)
set -e
ROOT="$(cd "$(dirname "$0")" && pwd)"
WORK="$HOME/build/hmouse"
SDK="$HOME/android_jar/android-33.jar"
KEYSTORE="$ROOT/keystore/hmouse.keystore"
OUT_APK="$ROOT/build/HMouse.apk"
MIN_SDK=26
TGT_SDK=33

rm -rf "$WORK"
mkdir -p "$WORK/gen" "$WORK/classes" "$ROOT/build"

echo "[1/6] aapt 生成 R.java + 资源表"
aapt package -f -m -M "$ROOT/AndroidManifest.xml" -S "$ROOT/res" \
    -I "$SDK" -J "$WORK/gen" \
    --min-sdk-version $MIN_SDK --target-sdk-version $TGT_SDK

echo "[2/6] ecj 编译 Java(禁 lambda: -source/-target 1.8, 无三方库, 纯 android.jar)"
java -jar "$HOME/ecj/ecj.jar" -source 1.8 -target 1.8 -encoding UTF-8 \
    -bootclasspath "$SDK" -nowarn -proc:none \
    -d "$WORK/classes" \
    $(find "$ROOT/src" "$WORK/gen" -name '*.java')

echo "[3/6] d8 转 dex"
d8 --release --lib "$SDK" --min-api $MIN_SDK \
    --output "$WORK" $(find "$WORK/classes" -name '*.class')
test -f "$WORK/classes.dex"

echo "[4/6] 打包资源 + 灌 dex"
aapt package -f -M "$ROOT/AndroidManifest.xml" -S "$ROOT/res" \
    -I "$SDK" -F "$WORK/unsigned.apk" \
    --min-sdk-version $MIN_SDK --target-sdk-version $TGT_SDK
(cd "$WORK" && aapt add unsigned.apk classes.dex) >/dev/null

echo "[5/6] zipalign"
zipalign -f 4 "$WORK/unsigned.apk" "$WORK/aligned.apk"

echo "[6/6] 签名(debug keystore 首次自动生成)"
if [ ! -f "$KEYSTORE" ]; then
    mkdir -p "$(dirname "$KEYSTORE")"
    keytool -genkeypair -keystore "$KEYSTORE" -alias hmouse \
        -storepass hmouse -keypass hmouse \
        -keyalg RSA -keysize 2048 -validity 10950 \
        -dname "CN=HMouse,O=Vrglass,C=CN"
fi
apksigner sign --ks "$KEYSTORE" --ks-pass pass:hmouse \
    --key-pass pass:hmouse \
    --out "$OUT_APK" "$WORK/aligned.apk"
apksigner verify "$OUT_APK" && echo "✔ 构建完成: $OUT_APK"
