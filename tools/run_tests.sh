#!/data/data/com.dsharnessmobile.shell/files/usr/bin/bash
# GlassTheater 纯 JVM 单元测试管线(VER-01 先行落地 DEV-T2 六件套可测子集)
# 风格对齐 app/build.sh; 零三方库(无 JUnit), 断言器见 app/tests/.../T.java
# 覆盖: AttitudeSolver / GlassService$OneEuro / PhoneGazeSource.deltaQuat / Ray+Panel.rayHit
#       DEV-T2: + Ffb4FrameParser(手柄帧解析) / ImuReader.plausible / DeskScene.rowOf
#       DEV-CMDPAD: + GyroProject(指针投影) / GyroIntegration(陀螺积分+外推) / CmdPadSource(命令手柄)
#       DEV-AXIS: + GyroAxisRot(屏幕旋转四态换轴) / GazeShaper(阿西西整形链)
#       DEV-XRSHELL: + XrEnumGateTest(C1 冷启动 XR 语义对称; 补回归缺口)
#       DEV-ASSET-CLEAN: + AssetCleanTest(逆向素材泄漏通路过滤 / 程序化深空环境生成)
#       DES-09A: + XrEnvParseTest(XR 运行环境只读自检判据: appops 两形态 / bucket 不降级 / 不适用不计分母)
#       REV-CLEAN: + MediaFiltersTest(逆向产物路径过滤单一判据源: 目录段 vs 裸子串 / SQL↔Java 等价)
#       DEV-CV10D: + Cv10DistortionTest(原厂 libvrsdk getUV/getDispresiveScale 复刻: 常数/网格/面板映射)
set -e
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
WORK="$HOME/build/glasstheater-tests"
SDK="$HOME/android_jar/android-33.jar"
LIBS="$ROOT/app/libs/api-13.1.5.jar:$ROOT/app/libs/provider-13.1.5.jar:$ROOT/app/libs/runtime-3.1.1.jar"

rm -rf "$WORK"; mkdir -p "$WORK/classes" "$WORK/gen"

echo "[1/3] aapt 生成 R.java(与 build.sh 步骤 1 同参)"
aapt package -f -m -M "$ROOT/app/AndroidManifest.xml" -S "$ROOT/app/res" \
    -I "$SDK" -J "$WORK/gen" --min-sdk-version 33 --target-sdk-version 33

echo "[2/3] ecj 编译 产品源+测试源(纯 JVM 可执行子集)"
java -jar "$HOME/ecj/ecj.jar" -source 1.8 -target 1.8 -encoding UTF-8 \
    -bootclasspath "$SDK" -classpath "$LIBS" -nowarn -proc:none \
    -d "$WORK/classes" \
    $(find "$ROOT/app/src" "$ROOT/app/tests" "$WORK/gen" -name '*.java')

echo "[3/3] 运行测试套件"
FAIL=0
for T in com.vrglass.glasstheater.AttitudeSolverTest \
         com.vrglass.glasstheater.OneEuroTest \
         com.vrglass.glasstheater.GyroGripFrameTest \
         com.vrglass.glasstheater.GyroAxisRotTest \
         com.vrglass.glasstheater.GyroSensorOrderTest \
         com.vrglass.glasstheater.ConvergenceTest \
         com.vrglass.glasstheater.GazeShaperTest \
         com.vrglass.glasstheater.Ffb4FrameParserTest \
         com.vrglass.glasstheater.ImuReaderPlausibleTest \
         com.vrglass.glasstheater.VirtualPadSourceTest \
         com.vrglass.glasstheater.desk.RayPanelTest \
         com.vrglass.glasstheater.desk.DeskRowOfTest \
         com.vrglass.glasstheater.desk.DeskDesk3dTest \
         com.vrglass.glasstheater.GyroProjectTest \
         com.vrglass.glasstheater.GyroIntegrationTest \
         com.vrglass.glasstheater.CmdPadSourceTest \
         com.vrglass.glasstheater.XrEnumGateTest \
         com.vrglass.glasstheater.desk.AssetCleanTest \
         com.vrglass.glasstheater.XrEnvParseTest \
         com.vrglass.glasstheater.MediaFiltersTest \
         com.vrglass.glasstheater.distort.Cv10DistortionTest \
         com.vrglass.glasstheater.distort.Cv10GridUvTest \
         com.vrglass.glasstheater.distort.Cv10PipelineTest; do
    if java -cp "$WORK/classes:$SDK" "$T"; then :; else FAIL=1; fi
done

if [ "$FAIL" -eq 0 ]; then echo "✔ 单元测试全部通过"; else echo "✘ 存在失败用例"; fi
exit "$FAIL"
