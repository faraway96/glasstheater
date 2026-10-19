#!/data/data/com.dsharnessmobile.shell/files/usr/bin/bash
# GlassTheater 无 Gradle 构建管线: aapt → ecj → d8 → zipalign → apksigner
set -e
ROOT="$(cd "$(dirname "$0")" && pwd)"
PROJ="$(cd "$ROOT/.." && pwd)"          # 项目根: assets_vr/ 在这里(docs/06 §8)
WORK="$HOME/build/glasstheater"
SDK="$HOME/android_jar/android-33.jar"
KEYSTORE="$ROOT/keystore/glasstheater.keystore"
OUT_APK="$ROOT/build/GlassTheater.apk"
PKG="com.vrglass.glasstheater"

rm -rf "$WORK"
mkdir -p "$WORK/gen" "$WORK/classes" "$ROOT/build"

echo "[1/7] aapt 生成 R.java + 资源表"
aapt package -f -m -M "$ROOT/AndroidManifest.xml" -S "$ROOT/res" \
    -I "$SDK" -J "$WORK/gen" --min-sdk-version 33 --target-sdk-version 33

echo "[2/7] ecj 编译 Java"
LIBS="$ROOT/libs/api-13.1.5.jar:$ROOT/libs/provider-13.1.5.jar:$ROOT/libs/runtime-3.1.1.jar"
java -jar "$HOME/ecj/ecj.jar" -source 1.8 -target 1.8 -encoding UTF-8 \
    -bootclasspath "$SDK" -classpath "$LIBS" -nowarn -proc:none \
    -d "$WORK/classes" \
    $(find "$ROOT/src" "$WORK/gen" -name '*.java')

echo "[3/7] d8 转 dex"
d8 --release --lib "$SDK" --min-api 33 \
    --output "$WORK" $(find "$WORK/classes" -name '*.class') \
    "$ROOT/libs/api-13.1.5.jar" "$ROOT/libs/provider-13.1.5.jar" "$ROOT/libs/runtime-3.1.1.jar"
test -f "$WORK/classes.dex"

echo "[4/7] 打包资源"
# DEV-ASSET-CLEAN(2026-10-13): assets_vr/ 逆向素材已全量清除(224 文件 → 0)。
# 2026-10-19: 现承载**自有**背景贴图 env/starmap.png(离线生成, 见 tools/StarfieldGen.java)。
# 实测 aapt v2 行为(本批亲测, 三种输入):
#   ① -A 指向**不存在**的目录 → "ERROR: asset directory ... does not exist", **exit=1**
#      (set -e 下会直接中断构建) ← 故下面的存在性判断是**必需**的, 不是防御性冗余;
#   ② -A 指向**存在但空**的目录 → exit=0, 产物正常, 0 条 assets 条目;
#   ③ 完全不传 -A           → exit=0, 产物正常。
# 保留 assets_vr/ 目录本体(现含背景图), 走 ② 路径;同时保留存在性判断以兼容
# 「目录被整体删除」的情形(走 ③)。
AOPT=()
if [ -d "$PROJ/assets_vr" ]; then
    AOPT=(-A "$PROJ/assets_vr")
    echo "      assets_vr/ 存在, 条目数=$(find "$PROJ/assets_vr" -type f | wc -l) (1=env/starmap.png)"
else
    echo "      assets_vr/ 不存在 → 跳过 -A(aapt 对不存在目录会 exit=1)"
fi
aapt package -f -M "$ROOT/AndroidManifest.xml" -S "$ROOT/res" \
    "${AOPT[@]}" \
    -I "$SDK" -F "$WORK/unsigned.apk" \
    --min-sdk-version 33 --target-sdk-version 33
(cd "$WORK" && aapt add unsigned.apk classes.dex) >/dev/null

echo "[5/7] zipalign"
zipalign -f 4 "$WORK/unsigned.apk" "$WORK/aligned.apk"

echo "[6/7] 签名"
if [ ! -f "$KEYSTORE" ]; then
    mkdir -p "$(dirname "$KEYSTORE")"
    keytool -genkeypair -keystore "$KEYSTORE" -alias glasstheater \
        -storepass glasstheater -keypass glasstheater \
        -keyalg RSA -keysize 2048 -validity 10950 \
        -dname "CN=GlassTheater,O=Vrglass,C=CN"
fi
apksigner sign --ks "$KEYSTORE" --ks-pass pass:glasstheater \
    --key-pass pass:glasstheater \
    --out "$OUT_APK" "$WORK/aligned.apk"
apksigner verify "$OUT_APK" && echo "✔ 构建完成: $OUT_APK"

echo "[7/7] JVM 单元测试(tools/run_tests.sh)"
# DEV-T2: 测试失败不阻塞 APK 产出(构建主线 set -e, 由 if 捕获子进程退出码), 但必须醒目报红。
if bash "$ROOT/../tools/run_tests.sh"; then
    echo "  ✔ [7/7] 单元测试全部通过"
else
    {
        echo ""
        echo "╔══════════════════════════════════════════════════════════╗"
        echo "║  ✘✘✘ [7/7] JVM 单元测试失败 —— APK 已产出, 但用例有红! ║"
        echo "║      带病 APK 禁止发布: 修复后重跑 bash app/build.sh    ║"
        echo "╚══════════════════════════════════════════════════════════╝"
    } >&2
fi
