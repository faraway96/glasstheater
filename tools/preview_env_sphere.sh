#!/data/data/com.dsharnessmobile.shell/files/usr/bin/bash
# DEV-ASSET-CLEAN 开发预览: 把程序化深空环境球贴图导出为 PNG(肉眼确认真空观感)。
# 复用产品类 EnvSphere 的纯函数, 不重写算法 → 预览图与线上逐像素一致。
# 产出不入 APK、不入仓(build/ 已 gitignore)。用法: bash tools/preview_env_sphere.sh [输出png]
set -e
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
SDK="$HOME/android_jar/android-33.jar"
WORK="$HOME/build/glasstheater-tests"          # 复用 run_tests.sh 已编译的产品类
# 默认输出到 app/build/(已 gitignore 的构建产物目录)——避免在项目根制造未跟踪目录。
OUT="${1:-$ROOT/app/build/env_deepspace_preview.png}"

if [ ! -d "$WORK/classes" ]; then
    echo "先跑一次 bash tools/run_tests.sh(需要其编译产物)" >&2
    exit 1
fi

# 注意: 本预览是**开发工具**, 编译面与产品面不同 —— 产品用 ecj + -bootclasspath android-33.jar;
# 这里要用 JDK 自带的 javax.imageio 写 PNG, 故**不能**用 android.jar 覆盖 bootclasspath,
# 改为直接用宿主 javac/java(JDK 21)编译运行, 仅以 android.jar 作为 classpath 的一部分。
java -jar "$HOME/ecj/ecj.jar" -source 1.8 -target 1.8 -encoding UTF-8 \
    -classpath "$WORK/classes:$SDK" -nowarn -proc:none \
    -d "$WORK/preview" "$ROOT/tools/envsphere_preview/com/vrglass/glasstheater/desk/EnvPreview.java"

java -cp "$WORK/preview:$WORK/classes:$SDK" \
    com.vrglass.glasstheater.desk.EnvPreview "$OUT"
