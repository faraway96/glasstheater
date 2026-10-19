# ARCH-01 分层重构设计（设备层 / 内核层 / 应用层 + OpenXR 运行时）

> 状态：**设计方案 v0.1（待拍板）** · 2026-10-19
> 基线：`refactor/v2-layering@8426095`（HEAD 只有设计稿，无代码改动）
> 定位：本文是重构**唯一设计主稿**。老文档**不搬、不改、不引用为规格**，仅作证据索引。
> 与 `DES-20` 的关系：DES-20 是本设计的**前稿**。本文保留其分层骨架，但**修正 3 处会直接导致重构失败的判断**（见 §8）。

---

## 0. 一句话

不是把 20472 行搬进新目录，而是**先立三道编译期就成立的墙**，再**重写墙内的东西**。
老代码是**规格说明书与回归基准**，不是素材库。

---

## 1. 现状盘点（实测，非估计）

| 项 | 实测值 | 证据 |
|---|---|---|
| 规模 | `app/src` **20472 行 / 60 文件**，单包 `com.vrglass.glasstheater` | `find` + `wc` |
| 上帝类 | `GlassService.java` **2732 行 / 117 个方法** | 同上 |
| 单文件混层 | `VrGlRenderer.java` **1608 行**，69 个方法里同时有：投影数学、面板 ±90° 补偿、IPD、畸变 pass、EGL 生命周期、帧循环、统计字段 | §2.3 |
| 可变 static 字段 | **55 个**（`VrController` 13 / `GlassService` 11 / `VrGlRenderer` 9 / `PermShellHolder` 7 / `DeskGL` 3 …） | 全量清单见 §10.2 |
| 消费方自己判源 | `getPointerSrc()` 比较分支 **30 处 / 8 文件** | `grep -rn` |
| 屏幕所有权 | `new GlassPresentation(...)` **5 处**（`GlassService` 3 + `GlassPlayActivity` + `MirrorActivity`），谁先抢到归谁 | `grep -n "new GlassPresentation("` |
| 渲染器被外部写静态 | 外部对 `VrGlRenderer` 静态读写 **42 处 / 8 文件**（诊断、预览页、命令手柄都在改同一个全局渲染器） | `grep` |
| 设备层泄漏到应用层 | `DeskScene`(应用层) `import VrController`(设备层)；`XrBridgeSender` 同 | `grep -rn "import com.vrglass.glasstheater.VrController"` |
| 构建期分层 | **不存在**：`build.sh` 一把梭 `find src -name '*.java'` | `app/build.sh:22` |

**病根一句话**：这个系统里有两个稀缺资源**没有单点**——**屏幕**（谁都能 `new Presentation`）和**姿态真相**（8 个文件各自判源）。
**硬件事实**则有三份不一致副本：`VrGlRenderer` 常量区、`docs/眼镜硬件既定事实…md`、`MonadoView.getDisplayRefreshRate()`（问的是**手机屏**）。

### 1.1 ⚠️ 必须先划清的边界：**壳侧渲染畸变是正常的**

这一条决定重构的**范围**，写错会导致「把对的改坏」：

| 路径 | 畸变实现 | 结论 |
|---|---|---|
| **自渲染路（产品主线）** | `Cv10GridUv`（闭式解）+ `DistortionPass`（整面板 32×32 网格 + R/G/B 三通道色散） | ✅ **实测正常，本次重构绝不动其数学** |
| **XR 路（Monado 合成器）** | `cv10_hmd.c` 用 **cardboard V1** 畸变（`u_compute_distortion_cardboard`），与壳侧不是同一套 | ⚠️ 独立问题，属 §9 范围 |

**证据**：`DistortionPass` 全链路只从 `Cv10Distortion` 取 **2 个常量**（`GRID_COLS` 与一行日志用的 `defaultGridConst()`），
真正算采样 UV 的是 `Cv10GridUv.uv()`，已用 `.shots/grid2.bin` 的 **2178 个实抓顶点**（左右眼各 1089）
对拍到 **左 1.61e-06 / 右 1.27e-06**，**零自由拟合参数**；色散三通道（`sTmpR/sTmpG/sTmpB` + 分通道 `aTexCoord*`）已落地。

**所以本方案的提法是**：
- 壳侧畸变**不是要修的对象**，是要被 `DistortionModel` 接口**和盘托出地包起来**的对象——
  新架构里它一行数学都不用改，只需要有一个确定的名字和一条唯一的调用路径；
- 「两套数字不一致」是 **XR 路 vs 自渲染路** 的问题（§8.3 / §9），**不是壳侧自身有病**；
- 由此推出一条纪律：**重构期任何改动都不得改变 `Cv10GridUv` 的数值行为**，
  阶段 5 的对拍判据就是「同一组 `(col,row,eye)` 入参，输出逐位相同」。

---

## 2. 分层：三层 + 一层契约 + 一条正交轴

用户给的是三层，落地时补两层**结构性**的东西，理由在 §2.1：

```
┌───────────────────────────────────────────────────────────────────────────┐
│ L3 应用层  app/          「用户要做什么」                                  │
│   Standby(2D) · Desk(3D) · Cinema(视频巨幕) · Mirror/Vd(上镜)              │
│   · Host(XR 宿主) · Settings/Diag                                          │
│   · 只会说：我要上屏 / 我要 HEAD_AIM / 我要 HAND_RAY                        │
│   · 不知道：displayId、IMU 怎么读、畸变系数、面板转几度、用哪个源           │
├───────────────────────────────────────────────────────────────────────────┤
│ L2 内核层  kernel/       「怎么把意图变成光」                              │
│   Display(屏幕唯一所有者) · Pose(姿态唯一合成) · Render(几何/畸变/帧循环)    │
│   · Runtime(OpenXR 后端)                                                   │
│   · **唯一**允许出现 android.opengl / EGL / Vulkan / OpenXR 头文件的层      │
│   · **唯一**允许做硬件补偿的层（±90°、桶形预畸变、overscan、IPD）           │
│   · 状态一律挂实例，由 Kernel 统一持有生命周期（无 static 可变字段）        │
├───────────────────────────────────────────────────────────────────────────┤
│ L1 设备层  device/       「硬件既定事实 + 原始读数」                       │
│   GlassProfile(硬件事实唯一副本) · Source 实现 · 传输(USB/BLE/Display)      │
│   · 只吐「观测 + 能力 + 健康」，绝不吐「这块屏该转到几度」                  │
│   · 无 GL、无 OpenXR、无 UI                                                │
├───────────────────────────────────────────────────────────────────────────┤
│ L0 契约层  contracts/    「跨层的唯一语言」                                │
│   HardwareFacts · Observation · Capability · PoseEstimate · Provenance     │
│   Frame · LeaseId · SessionId · Health · DiagEvent                         │
│   · 零 android.*、零 GL、零 OpenXR —— 纯 Java，可 100% 纯 JVM 单测         │
└───────────────────────────────────────────────────────────────────────────┘
        ↑ 正交轴：L2.Runtime 在**独立进程**（Monado APK），跨进程只用 L0 契约的序列化形式
```

### 2.1 为什么必须单列 L0（这不是洁癖，是让墙成真的唯一办法）

如果三层之间直接 `import` 具体类，墙是纸的——今天 `DeskScene → VrController` 就是这么发生的。
L0 是**零平台依赖模块**，于是：

1. 纯 JVM 可测（现有 `app/tests/T.java` 断言器直接可用，无需 JUnit）；
2. **跨进程契约**天然只有这一份：壳进程与 Monado 进程交换的就是 L0 的结构体，不是「壳的某个类」；
3. 编译期可判：L1 只 `-classpath contracts`，想 `import kernel.*` 直接编译失败（§3 已实测）。

### 2.2 每层的**不可做清单**（比职责更重要）

| 层 | 绝对不做 |
|---|---|
| L0 | 不出现 `android.*` / `androidx.*` / `android.opengl.*` / `openxr*`；不做 I/O；不做线程 |
| L1 | 不出现 `android.app.*` / `android.view.*` / `android.opengl.*`；不做融合、不做指针整形、不做点击判定；**不把「某状态下该显示什么」写进代码** |
| L2 | 不启动 Activity、不弹 Toast、不读 SharedPreferences 存 UI 偏好；不 `new` 任何 L3 类型 |
| L3 | 不 `import android.opengl.*`；不 `new GlassPresentation`；不出现 displayId；不出现畸变系数 |

### 2.3 `VrGlRenderer` 的 69 个方法按层重切（这是全案工作量的大头，先算清楚）

| 现在混在一起的东西 | 行数（约） | 新归属 |
|---|---|---|
| EGL 初始化 / context / surface 创建与销毁、帧循环 `loop()` | 484–893 | **L2 Render · `FrameLoop`** |
| 眼 FBO、双通道、`eyeSquareSide`、`setupEyeTexture` | 1147–1215 | **L2 Render · `EyeBuffers`** |
| 投影 `buildProj` / `squareViewport` / `renderFovY` / overscan | 87–200 | **L2 Render · `Optics`**（数值全部来自 `GlassProfile`） |
| 相机 `buildEyeView`（IPD + roll + 视距） | 236 | **L2 Render · `EyeCamera`** |
| 面板安装角补偿 `rL = 90 + rotX` / `rR = -90 + rotX` | 735–736 | **L2 Render · `PanelCompensation`** |
| `DistortionPass` 调用与网格 | 1444–1520 | **L2 Render · `DistortionModel`（接口）+ `Cv10Grid`（实现）** |
| 位姿槽 `setPose` / `mQ` / `mPoseMs` / `set3dof` / `setPoseFollow` | 332–439 | **L2 Pose · `HeadPose`（不再是渲染器的字段）** |
| 统计字段 `sFramesRendered` / `statDrawAvgMs` … | 185–200 | **L2 Render · `RenderStats` 实例**（不再是 static） |
| 视频纹理 / OES / `drawEye3d` / 桌面场景绘制 / 环境球 / 待机纹理 | 217–1310 | **L3 的 Producer 实现**（内容） + L2 的「贴图到眼缓冲」（机制） |

**结论**：`VrGlRenderer` 不是「重构」，是**按这张表重写**。1608 行里真正属于内核的约 700 行，其余是内容。

---

## 3. 依赖方向：靠编译器，不靠自觉（已在本机实测）

`build.sh` 从「一把梭 javac」改为**四段编译 + 三个门禁**：

```bash
# 每段只允许看到更低层产物 → 反向依赖是编译错误, 不是 code review 意见
ecj -d out/contracts  $(find contracts -name '*.java')
ecj -cp out/contracts                    -d out/device  $(find device -name '*.java')
ecj -cp out/contracts:out/device         -d out/kernel  $(find kernel -name '*.java')
ecj -cp out/contracts:out/device:out/kernel -d out/app  $(find app -name '*.java')
d8  --output out/dex $(find out -name '*.class')   # 最后一次性 dex
```

**本机实测（本设计撰写时跑过）**：

| 验证 | 结果 |
|---|---|
| 四段分层编译（含跨层正常引用） | ✅ 通过，产物可运行 |
| **L0 偷偷 `import` L1** | ✅ **编译失败**（`error: The import lp.d cannot be resolved`，exit=255） |
| `d8` 对分层产物一次性打包 | ✅ 正常 |
| 现有全部源码用 `javac -cp android.jar` 编译 | ✅ 通过（315 个 class） |

> ⚠️ **编译器只能挡「模块方向」，挡不住「平台面」**——L1 里 `import android.view.View` 编译照样通过。
> 那部分必须靠 grep 门禁，见 §3.1。

### 3.1 三个 grep 门禁（写进 `build.sh`，失败即中断）

```bash
# 门禁①: L0 纯度 —— 必须为 0
grep -rnE 'android\.|androidx\.|opengl|openxr' contracts/ && exit 1

# 门禁②: L1 平台面 —— 只许硬件/上下文命名空间
grep -rnE 'import android\.(app|view|widget|opengl)\.' device/ && exit 1

# 门禁③: L3 红线 —— 不许碰 GL / 不许自己抢屏 / 不许出现畸形系数与屏 id
grep -rnE 'android\.opengl|new GlassPresentation|displayId|CV10_' app/ && exit 1
```

### 3.2 目录与包名

```
app/
  src/com/vrglass/xr/contract/   L0
  src/com/vrglass/xr/device/     L1（含 device/source, device/transport, device/profile）
  src/com/vrglass/xr/kernel/     L2（display, pose, render, runtime）
  src/com/vrglass/xr/app/        L3（standby, desk, cinema, mirror, host, settings）
  tests/                          纯 JVM（T.java 断言器不变）
  build.sh                        上面四段 + 三门禁
```

- **APK 包名保持 `com.vrglass.glasstheater`**（安装身份、签名、signature 权限、CI 重签流程全部不变）。
- Java 包名升到 `com.vrglass.xr.*`：包名是安装身份，Java 包是代码组织，两者不冲突。
  **不升级的代价**：分层在代码里看不出来，三个月后必然退回三个包名的 v1。→ 见 §14 待决 **D1**。

### 3.3 附带修掉一个真实隐患

`moe.shizuku.server.*` 四个 AIDL 桩（约 1900 行）现在直接躺在 `src` 根下污染分层。
v2 重写为 `device/privilege/ShellPort`，**只暴露两个方法**：`exec(String)` 与 `state()`（三态）。
钉死的 AIDL 版本号进入 `device/privilege/` 的常量文件，不再散落。

---

## 4. L0 契约：写什么、不写什么

设计原则：**契约只描述「事实」与「问题」，不描述「实现」与「策略」**。

```java
// ============ L0: contracts ============

/** 硬件既定事实：全仓唯一副本，final 字段，构造后不可变。 */
public final class HardwareFacts {
    public final int    panelW, panelH;      // 3200 x 1600
    public final int    eyeW, eyeH;          // 1600 x 1600 / 眼
    public final float  refreshHz;           // 90
    public final float  panelRollLDeg, panelRollRDeg;   // +90 / -90（安装角，硬件事实）
    public final float  ipdM;                // 0.063
    public final float  tanHalfFov;          // 0.44  → 47.5° 正方视场
    public final float  near, far;           // 0.1 / 200
    public final float  eyeBufferOverscan;   // 1.28（眼缓冲余量）
    public final float[] distortionK;        // 0.9857, 0.3807, -0.5079, 0.5304
    public final float[] dispersiveK;        // -0.003002, -0.007897, 0.005604, 0.007792
    public final float[] opticalOffset;      // (1,-5,-1,6) · 2.4e-5
    public final int    imuReportBytes;      // 60, report id 1
    public final float  imuGyroDegPerSec;    // 原始单位 °/s
    public final float  bleTickUs;           // 10.04
}
```

```java
/** 不可变观测：时间戳随数据走，消费方结构上读不到生产者的可变字段。 */
public final class Observation<T> {
    public final T     payload;
    public final long  timestampNs;   // 采样时刻（源自己的单调时钟）
    public final long  seq;
    public final Health health;
}

/** 源能提供什么、精度如何、已知缺陷是什么。缺陷不是 bug，是必须声明的事实。 */
public final class Capability {
    public final EnumSet<Axis>        provides;   // ORIENTATION / POSITION / ANGULAR_VELOCITY / TOUCH / BUTTONS / BATTERY
    public final EnumSet<Limitation>  limits;     // NO_ANGULAR_VELOCITY / NO_POSITION / MAG_UNRELIABLE / ...
    public final int  maxRateHz;
    public final long nominalLatencyNs;
}

/** 姿态唯一输出：必须带 Provenance，否则消费方分不清「测得/推算/不可用」。 */
public final class PoseEstimate {
    public final float[]    orientation;   // xyzw, 单位四元数
    public final float[]    position;      // xyz; 无位置源时为空数组
    public final long       timestampNs;   // 这份估计**对应**的时刻，不是产出时刻
    public final Provenance provenance;    // MEASURED / FUSED / EXTRAPOLATED / DEGRADED / UNAVAILABLE
}
```

**两处刻意设计**（它们直接消灭 v1 的病）：

1. `Pose.estimate(Axis)` **只接受「要什么量」，不接受「用哪个源」**。
   v1 那 30 处 `getPointerSrc() == N` 之所以存在，是因为接口逼调用方选源；
   改成声明「我要 HAND_RAY」，选源与退化策略收回 L2 一处。
2. `Producer` 交出的是 **`EyeOutput`（左右眼纹理）**，**不是 `Surface`**。
   Surface 只归 `Display`。→「谁抢屏」这个问题在 L3 层**不存在**。

---

## 5. L1 设备层

### 5.1 `GlassProfile`：硬件事实单点

这是「设备层负责管理既定硬件事实」的落点：**一个 `final` 值对象 + `CV10_PROFILE` 常量，不许有第二份副本**。

数值来源（**搬数据不搬代码**）：

| 数据 | 值 | 证据 |
|---|---|---|
| 面板 | 3200×1600 @90Hz（70Hz 为另一 mode） | EDID + `dumpsys display` |
| 单眼 | 1600×1600 | 同上 |
| 安装角 | 左 +90° / 右 −90° | 现场实测 + 自研已对齐 |
| 正方视场 | tan(half)=0.44 → 47.5° | `projM[0]=projM[5]=2.272673` 实抓反解 |
| near/far | 0.1 / 200 | 同上反解 |
| IPD | 63mm | `pose.position` 实测 ±0.0315 |
| 眼缓冲余量 | 1.28 | 原厂 2048² / 面板 1600² |
| 畸变 4 系数 | 0.9857, 0.3807, −0.5079, 0.5304 | `libvrsdk` 常量表 @0x636C0 |
| 色散 4 系数 | −0.003002, −0.007897, 0.005604, 0.007792 | 同上 |
| 光学偏移 | (1,−5,−1,6)·2.4e-5 | HID report id=9 回读 |

**收敛收益（立刻可验）**：渲染、畸变、**上报**三处都从它取。
今天 `VrGlRenderer` 里 47.5 / 1.28 / ±90 / 0.063 是**散落的字面量**，
而 Monado 问的是**手机屏**的刷新率（`STATE.md §7`）——同一份知识两个答案。

### 5.2 `Source` 实现：只读、只吐观测

| Source | 现存类 | 必声明的 Capability |
|---|---|---|
| `UsbImuSource` | `ImuReader`(495) | ORIENTATION, ~1000Hz，**无 POSITION**（9DoF 只给姿态） |
| `PhoneImuSource` | `PhoneGazeSource`(284) | ORIENTATION，低精度回退源 |
| `BleControllerSource` | `VrController`(565) + `Ffb4FrameParser`(334) | ORIENTATION(accel+mag), BUTTONS, TOUCH, BATTERY，**`NO_ANGULAR_VELOCITY`（帧里没有角速度，禁止伪造）** |
| `VirtualPadSource` | `VirtualPadSource`(191) | BUTTONS, TOUCH |
| `CmdPadSource` | `CmdPadSource`(172) | BUTTONS（adb E2E） |
| `GlassDisplaySource` | `GlassDisplay`(158) | 屏插拔/模式观测 |

**两个必须保留的既有工程成果**（别在重构中弄丢）：

1. `Ffb4FrameParser` 已经是**纯 JVM 零 android 依赖**的可测类（334 行）→ 它就是 L1 的样板，直接沿用；
2. `ImuReader` 的**激活阶梯**（`HIDIOCSFEATURE` 激活原语）与 **Mahony + 外推** 是已验证资产，
   `AttitudeSolver`(200) 本身就是零 android 依赖的纯算法类 → 挪进 L2.Pose 的 `Fusion`，**算法一行不改**。

---

## 6. L2 内核层：四个子内核

| 子内核 | 独占 | 对外只暴露 | 不变量（可验收） |
|---|---|---|---|
| **Display** | 屏幕发现/枚举/**所有权**/生命周期 | `Lease acquire(SessionId, Intent)`、`void release(Lease)`、`void declareFrameRate(float)`、`OwnerId currentOwner()` | **同一时刻只有一个 Lease**；「现在谁占屏」永远可回答；**Lease 交接零空档**（新层首帧就绪才让位） |
| **Pose** | 姿态所有权/融合/预测/退化 | `PoseEstimate estimate(Axis)`、`void recenter()` | **全 App 只有一个 IMU 读者**；单源时零开销直通；**必须带 Provenance** |
| **Render** | 几何/畸变/帧循环/EGL/Vulkan 上下文 | `FrameLoop.submit(Producer)`、`Presenter.present(EyeOutput, Lease)`、`RenderStats stats()` | **硬件补偿只做一次**；左右眼结构上不可能只错一边；**参数随实例走**（多会话互不污染） |
| **Runtime** | OpenXR 后端 | `XrBackend.start/stop/attachSurface(Surface)`、`Health health()` | **只消费 Display 给的 Surface，绝不自己抢屏** |

### 6.1 「内核稳定」的四条可验收定义

1. **无全局可变状态**：L2 内 `static` 只能是 `final` 常量。帧计数、投影参数、畸变开关一律挂实例。
   （今天 `OVERSCAN` / `SCENE_Z` / `IPD_M` / `CV10_DISTORT_ON` 都是 static，
   所以**眼镜会话与手机预览页在改同一组参数**——预览页调一次“畸变开关”会真的改掉眼镜的画面。）
2. **帧循环只有一个**，且属于 `FrameLoop` 实例，不属于某个渲染器。
3. **几何事实只有一个来源**：渲染/畸变/上报三处都从 `GlassProfile` 取。
4. **畸变是后端实现，不是内核参数**：对外只有
   `DistortionModel { float[] panelUv(float u, float v, int eye); }`，
   内部可换 `Cv10Grid`（生产闭式解，2178 顶点对拍残差 1.27e-06）或未来实测网格表，**渲染层不感知**。

### 6.2 自渲染路的视场是**已验证正确**的，不要"顺手统一"

当前渲染链的相机是**固定正方视场 + 正方眼缓冲**（`buildProj` 用 `aspect=1.0`，
`squareViewport` 把视口收成内接正方），由实抓 `projM[0]==projM[5]==2.272673` 反解得到 47.5°。

**这条链路是自洽且经过镜下验证的，重构期不得改动其数值。**

会让人误会的是：Monado 侧 `cv10_hmd.c` 用的是 **cardboard FOV（±27.5°）+ cardboard 畸变**，
与壳侧**不是同一套**。但那属于 **XR 路自己的问题**（§9），不是「壳侧 FOV 不对」。

**因此本方案只做一件事**：把 47.5° / 正方 / overscan 这些数值**从散落字面量收进 `HardwareFacts`**，
让 `Render` 只有**一个**投影函数入口。目的是**防止将来有人改一处漏两处**，
而不是趁重构把参数改掉。→ 待决 **D4**（范围仅"收敛数值来源"，**不含重新标定 FOV**）

---

## 7. L3 应用层：Producer 化

| 模块 | 现状 | v2 |
|---|---|---|
| 2D 待机 `StandbyView`(784) | 直接画进 `GlassPresentation` | `app.standby.StandbyProducer` → 实现 `Producer` |
| 3D 桌面 `DeskScene`(1040)/`Panel`/`DeskGL` | 直接吃 `VrGlRenderer` 的 static 参数 | `app.desk.DeskProducer` → 实现 `Producer`（**不重设计视觉**，见 D5） |
| 视频巨幕 `GlassPlayActivity`(648)/`DeskMedia`(551) | 自己 `new GlassPresentation` | `app.cinema.MediaProducer`，**上屏权向 `Display` 申请** |
| 上镜 `MirrorActivity`/`VdSession`(602) | 自己 `new GlassPresentation` | `app.mirror.VdProducer` |
| XR 宿主 | UDP 桥 + 广播，与壳抢屏 | `app.host.XrHostSession`，**走 `Display.lease` 交接** |
| 设置/诊断 | 直接读写渲染器静态字段（42 处） | 读 L2 的**只读诊断快照** |

**应用层红线**（门禁③已钉死）：不 `import android.opengl.*`、不 `new GlassPresentation`、不出现 displayId、不出现畸变系数。
想改视觉 → 换 `Producer` 实现；想改硬件行为 → 改内核。

---

## 8. 对 DES-20 前稿的三处修正（这是本文最重要的部分）

### 8.1 修正①：「契约带能用新语法」是错的——**本机工具链禁止 lambda**

DES-20 §8.1 说「ecj `-source 1.8` 限制不能用 lambda，契约类写普通 final 类」，
把「禁 lambda」当成**语言级别**的限制。**实测不是**：

| 验证 | 结果 |
|---|---|
| `ecj -source 1.8` 编译任何含 lambda 的类 | ❌ **失败**：`java.lang.invoke.LambdaMetafactory cannot be resolved` |
| 同一份源码用 `javac -source 8 -target 8 -cp android.jar` | ✅ **通过** |
| 同上再用 `d8 --min-api 33` 打包 | ✅ **通过**，dex 里无 `invoke-custom`（已 desugar） |
| `javac -source 17 -target 17` + `record` + `d8` | ✅ **通过** |

**结论**：禁 lambda 是 **ecj 的实现缺陷**（它拒绝解析 `java.lang.invoke.LambdaMetafactory`，
因为 `android-33.jar` 里那个类只有 stub），**不是 Android 的限制，也不是 JDK 8 的限制**。
Android 在 `min-api 33` 上完全支持 lambda / 方法引用 / record / 模式匹配（由 d8 desugar）。

**影响**：
- 换 `javac` 后，**重构期可以自由使用 lambda / `record` / 接口默认方法**，
  契约类不必再为了迁就工具链写成「一堆手写匿名类」，L2 的调度代码也会短一大截；
- **但 `d8` 必须保持 `--min-api 33`**（APK 已是 minSdk 33），desugar 才生效；
- 仓库现有代码**不需要动**（继续用匿名类也能编译），是**新增代码获得自由**。

→ 若接受，`build.sh` 的编译段从 `ecj` 换成 `javac`（已实测全量源码 315 个 class 通过）。见待决 **D2**。

### 8.2 修正②：`Producer` 交出 `EyeOutput` 而不是「纹理」——**畸变必须在面板空间做**

DES-20 §6 的 `Producer { void onFrame(Lease, EyeOutput) }` 方向对，但没写死一件事：
**预畸变作用在整块 3200×1600 面板上，不是每只眼的半屏。**

面板是**横装**的（physical 3200×1600，逻辑 1080×2640 → 整体 90° 旋转）。
两颗镜片的畸变网格必须落在**面板归一坐标**上；按「每只眼半屏」做，会丢掉「整面板旋转」这一层。
v1 的 `LensWarp` 正是栽在这里（`DistortionPass` 注释里有这段教训）。

**因此契约要写死**：`EyeOutput` 表达的是**两只眼的眼缓冲纹理 + 各自的安装角**，
而 `DistortionModel.panelUv(u, v, eye)` 的输入输出**永远是面板归一坐标**。
这条不写进契约，重写时极可能再犯一次。

> 注意这里的性质：现有 `DistortionPass` **已经做对了**这件事（它本来就是整面板 32×32 网格）。
> 契约只是把「已经正确的做法」**固化成接口约束**，防止重写时退化成半屏方案。
> 这不是修 bug，是**把正确经验变成不可退化的结构**。

### 8.3 修正③：OpenXR 不是「内核层的一个后端子内核」这么轻——**它是独立进程 + 一份 C 契约**

DES-20 把 `Runtime` 画在 L2 里，容易被读成「Monado 是内核的一个类」。
实际拓扑是**跨进程、跨语言、跨仓库**：

```
进程 A: 壳 APK（L3 + L2.Display/Pose/Render + L1）
        └─ 持有 CV10 的 Surface、持有 USB IMU claim、持有 Lease
进程 B: Runtime APK = Monado（C++/Vulkan，独立 APK，用壳 keystore 重签）
        └─ 消费 Surface + 定长帧，产出 XR 帧
进程 C: 第三方 OpenXR 应用（不改一行，经 Khronos loader + broker 发现 runtime）
```

所以 `L2.Runtime` 在壳侧**只是一个 client（`XrServiceBinder` 那一层）**，
真正的「后端」在进程 B 里，用**C 语言对着同一份 `HardwareFacts` 数值**实现。
这条决定了两件事：
1. **`HardwareFacts` 必须是可跨语言同步的纯数值表**（不能是带逻辑的 Java 对象）；
2. **C 侧不能自己发明常量**——今天的 `cv10_hmd.c` 把 FOV 写成 cardboard 的 ±27.5°、
   把畸变写成 cardboard V1，**与壳侧已验证的 47.5° / `Cv10GridUv` 完全是两套**。

⚠️ **注意方向**：这里是「**XR 路要向壳侧已验证的实现看齐**」，
不是「壳侧要改」。壳侧 `Cv10GridUv` 是 2178 顶点零参数对拍过的，它是**基准**，不是待修项。

→ 见 §10.1 的「单一数值源」做法与待决 **D4**。

---

## 9. OpenXR 运行时适配规划

> **先读 [`REF-01`](REF-01_Android_OpenXR运行时参考.md)**：Android 上 OpenXR runtime 的
> 业界标准接入方式（Khronos broker 协议 / 包可见性 / 开源参考仓库）已单独成文。
> 本节只讲**本项目**怎么用那套标准，不重复讲标准本身。

### 9.1 现状（实测）

| 项 | 状态 |
|---|---|
| runtime | Monado（C/Vulkan），独立 APK `com.vrglass.glasstheater.xr`，**壳 keystore 重签**（signature 权限 `XR_BRIDGE` 依赖同签） |
| 发现机制 | ✅ **已与业界标准一致**：`p1a` patch 注入了 `RuntimeBroker`(`org.khronos.openxr.system_runtime_broker`) + `VisibilityProvider` + `GameLauncher`，改编自 phonexr（见 REF-01 §1~§2） |
| 壳 → runtime | UDP 定长帧：`'I'` 头姿 32B @42430（`'P'`/`'E'` 引 42431 已定义、P2 未发） |
| runtime → 壳 | `XR_READY`/`XR_HEARTBEAT`/`XR_EXITED` 广播（**本机 ROM 持续丢包，已改 binder 主路径**） |
| runtime 构建 | **只能走 CI**（本机内存 1.6GB < 需求 6GB；无官方 linux-aarch64 NDK） |
| **P0 缺陷** | Monado **自建 overlay 抢 CV10**（`p3d` patch 主动 ignore 客户 surface），任意第三方 OpenXR 应用当前**不可达** |
| 已知不一致 | 主仓 `xr/patch/` **落后 CI 仓**（缺 `p3e`，`p3b` 旧版 1358B vs 12503B） |

> ⚠️ **命名澄清（易混）**：壳侧 `XrServiceBinder` bind 的
> `org.freedesktop.monado.ipc.MonadoService` 是 **Monado 自己的 IPC 控制面**；
> 而 Monado manifest 里的 `OpenXRRuntimeService` 是**标准发现面**，`onBind()` 返回 `null`，
> 只用来暴露 meta-data。**两者不是一回事**，改代码前先分清（REF-01 §1.3）。

### 9.2 v2 定位：OpenXR 是**内核层的一个渲染后端**，不是第二条渲染路


```
                    ┌──────────── L2 Render ────────────┐
  L3 Producer ─────▶│  FrameLoop → EyeOutput            │
                    │    ├─ GlPresenter   （自渲染, GLES）│
                    │    └─ XrPresenter   （OpenXR）      │
                    └───────────────┬───────────────────┘
                                    │ 两个后端拿**同一个** Surface
                             L2 Display.Lease
```

**关键决定：自渲染路与 OpenXR 路共用同一个 `Display` 和同一份 `GlassProfile`。** 由此得到三条结构收益：

1. **抢屏在结构上不可能**：只有一个 `Lease`。Monado 不再是「第二个想上屏的人」，
   而是「被授予 Surface 的后端」。
2. **几何不会分叉**：畸变/安装角/overscan 只有 L2 一处实现。
   ⚠️ 但要说清楚：**这一步不会自动让 XR 路的畸变变好**。壳侧 `Cv10GridUv` 是已验证的，
   XR 路要真正对齐它，还需要**把 CV10 的数学写进 Monado 的 `compute_distortion` 回调**
   （今天那里是 cardboard V1，**拟合不出** CV10，见 §9.7.2）。
   **分层提供的是「只改一处的结构」，不是「自动一致的数学」。**
3. **上报不再说谎**：`xrGetDisplayRefreshRate` 从 `GlassProfile` 取 90Hz，不再问手机主屏。

### 9.3 三条通路的收敛（对齐 Khronos 原生，**不新增机制**）

| 通路 | 现状 | v2 |
|---|---|---|
| `IMonado.passAppSurface(Surface)` | **今天就是活的**（壳已 bind `MonadoService`），但 `p3d` **主动 ignore** 它，改自建 comp window 抢屏 | **反转为首选**：壳持 Surface → `passAppSurface` → Monado 接收 |
| overlay 自建 | 默认路径（有 `SYSTEM_ALERT_WINDOW` 时） | **退役**，仅在没有外部 Surface 时降级 |
| 帧率意图 | 无单点声明，靠 SurfaceFlinger 仲裁 | `Display.declareFrameRate(90)`：**唯一一张帧率票** |

> 这是全案**成本最低、收益最高**的一步：反转它不新增任何机制，一次性消掉 P0。

### 9.4 进程边界与失败语义（内核稳定的一部分）

| 场景 | 正确行为 |
|---|---|
| Runtime 进程崩溃 | 壳**仍在**、**仍持 Lease**，只是 `Runtime.health = LOST`；L3 显示可见降级，**不回退到抢屏** |
| UDP 桥断流 | runtime 报 lost 追踪（**不崩**）；壳侧 12s 看门狗收口 |
| 眼镜拔出 | `Display` 收 Lease → `Render` 停帧循环 → `Runtime` 断链，顺序固定 |
| Runtime 未安装/未授权 | L3 出**可见**引导（不静默回退——v1 已定「禁静默降级」铁律） |

### 9.5 内核 ↔ runtime 契约（协议 v2 想定稿）

现有 UDP 桥是**桩协议**（字段够用，语义窄）。v2 建议升级但仍保持四条：

| 原则 | 说明 |
|---|---|
| 定长、小端、单帧自描述 | 保持现状，避免变长解析的分配与抖动 |
| **时间戳随帧走** | 每帧带 `tNs`（单调时钟），runtime 据此预测，不靠到达时刻 |
| **能力协商一次** | 连接时交换 `Capability`（有无 POSITION / 角速度 / 刷新率），不再靠魔数猜 |
| **健康显式** | `OK / DEGRADED / LOST` 三态心跳，壳侧据此在 UI 早告知 |
| **不传屏幕所有权** | 只传 Surface 与 Buffer 句柄，`Lease` 永远留在壳进程 |

### 9.6 与 Monado patch 的关系：**只做减法**

| patch | 处理 |
|---|---|
| `p1a`（构建/NDK/broker/loader） | **保留** |
| `p2`（`cv10_hmd.c` + prober + UDP 头帧） | **保留**，但**数值改为从 `HardwareFacts` 同步**（§10.1）。⚠️ 畸变模型（cardboard V1）**拟合不出 CV10**，需移植 `compute_distortion`，见 §9.7 |
| `p3a`（CV10 display 动态枚举） | **保留**（displayId 会漂移，严禁写死——已验证 9→10→22） |
| `p3b`（面板 3200×1600 / 90Hz） | **保留**，`angle`/`w_meters` 与 §10.1 对齐 |
| `p3c`（`GtXrEvents` 广播桥） | **保留但降级**：binder 为主路径，广播仅兼容 |
| `p3d`（**抢屏**） | **删除**（反转 `passAppSurface`） |
| `p3e`（`findPreferredDisplayModeId`） | 主仓缺，**先从 CI 仓同步再动** |

> ⚠️ **前置动作**：主仓 `xr/patch/` 与 CI 仓 `glasstheater-xr-ci` 不一致，**动 patch 之前必须先对齐**，
> 否则改的是过期代码。

**XR 路畸变是否要对齐壳侧？** 见 §9.7 的完整分析（这是本设计里最需要先讲清的一件事）。

---

### 9.7 Monado 到底有没有畸变能力？（源码级核实，2026-10-19）

**结论：有，而且比"预置几套模型"强得多——它是一个函数指针。**

#### 9.7.1 Monado 的畸变是"回调"，不是"参数集"

`src/xrt/include/xrt/xrt_device.h:680`：

```c
xrt_result_t (*compute_distortion)(
    struct xrt_device *xdev, uint32_t view, float u, float v, struct xrt_uv_triplet *out_result);
```

契约原文（注释）：
> The input is `u` `v` in **screen/output space (that is, predistorted)**, you are to compute and
> return the u,v coordinates to **sample the render texture**. The compositor will step through a
> range of u,v parameters to build the lookup (vertex attribute or distortion texture).

这正是壳侧 `DistortionPass.bakeUv` 在做的事——**同一件事的两种语言写法**。
`comp_compositor.c:501` 调 `u_distortion_mesh_fill_in_compute(xdev)`，
把 `compute_distortion` 采样成网格交给 GPU。所以：

| 问题 | 答案 |
|---|---|
| Monado 有畸变渲染能力吗？ | ✅ **有**，而且是内核级原语（合成器主路径） |
| 它是"几个固定模型"吗？ | ❌ 不是。`compute_distortion` 是**任意函数**，你想算什么就算什么 |
| 它预置了哪些？ | cardboard / vive / panotools / northstar-p2d / northstar-meshgrid / poly_3k(WMR) / none |
| 支持任意网格表吗？ | ✅ `u_compute_distortion_ns_meshgrid` 就是**双线性插值的任意 UV 网格**（`struct xrt_vec2 *grid[2]`） |
| 支持 R/G/B 分通道色散吗？ | ✅ `struct xrt_uv_triplet` 天然三通道（`r/g/b` 各一组 uv） |
| 支持面板旋转吗？ | ✅ `pre_rotate`（`comp_renderer.c:200`），按 `surface_transform` 的 90°/270° 交换宽高 |
| 支持双眼 SBS 布局吗？ | ✅ `views[i].viewport` 逐眼给 x/y/w/h |

**所以"Monado 能不能做 CV10 的畸变"这个问题，答案是能——但前提是有人把 CV10 的数学写成那个回调。**

#### 9.7.2 但"只对齐硬件事实"**不够**：cardboard 表达不了 CV10

这是必须纠正的预期。cardboard 的数学（`u_distortion_mesh.c:235`）是：

```c
uv = (uv * screen.size - screen.offset);   // 归一 → 像素中心系
r2 = |uv|²;
fact = 1 + k0·r + k1·r² + k2·r³ + k3·r⁴ + k4·r⁵;   // r 是 r2 的幂
uv = uv * fact;                             // 纯径向缩放
uv = (uv + texture.offset) / texture.size;
```

它是**以屏幕中心为原点的纯径向多项式**，且**三通道共用同一套 k**（`r/g/b` 输出完全相同）。

CV10 的真实模型（壳侧 `Cv10GridUv`，2178 顶点对拍）是：

```
su = (s10 + cA) - P34 * cu          ← 中心偏移：s10/s10 左右眼不同
sv = (P4/2 - cB) - P4 * cy          ← cA/cB 左右眼不同，且符号相反
r  = (su² + sv²) / B²
k  = poly(r) * f_ch(r) / (B * poly(1))   ← f_ch 逐通道(R/G/B 不同)
out = -(su, sv) * k                  ← 注意负号：方向与原厂一致
```

差异是**结构性**的，不是"系数没调对"：

| 项 | cardboard | CV10 |
|---|---|---|
| 畸变中心 | 固定屏幕中心 | **每眼独立偏移**（左 `s10=0.0327` / 右 `0.0267`，`cA/cB` 符号相反） |
| 径向基准 | 屏幕对角线尺度 | `B=0.032` + `poly(1)` 归一（面板米制） |
| 色散 | **无**（三通道同值） | **逐通道** `f_ch` × 4 个色散系数 |
| 符号 | 正向放大 | **取负**（方向相反，`LensWarp` 当年就栽在这） |

**所以**：调 `cardboard` 的 5 个 k 系数**永远拟合不出** CV10——缺的是"逐眼中心偏移 + 逐通道色散"这两个自由度。

#### 9.7.3 那"算法层面要和壳侧保持一致吗？"

**是，而且这不是可选项，是唯一合理的选择。** 理由：

1. **物理上只有一套光学**。眼镜的镜片畸变是客观事实，壳侧 `Cv10GridUv` 已经用 2178 个实抓顶点把它还原到 1.3e-06。
   如果 XR 路用另一套数学，两只眼看到的画面**几何不一致**——用户换一个应用就会发现画面"变形不一样"。
2. **壳侧算法是已验证资产**，不是待验证猜想。让它当基准，比在 Monado 里重新发明一遍便宜得多。
3. **`compute_distortion` 恰好能原样承接它**——把 `Cv10GridUv` 的目标函数翻译成 C 即可，
   连 `u_distortion_mesh_fill_in_compute` 的网格生成都现成。

**所以正确形态不是"抄参数"，而是"移植那个函数"：**

```c
// Monado 侧 cv10_hmd.c（新增，替代 cardboard）
static xrt_result_t
cv10_hmd_compute_distortion(struct xrt_device *xdev, uint32_t view,
                            float u, float v, struct xrt_uv_triplet *out)
{
    // 逐行对应 Cv10GridUv.uv() / movMatrix()：同一个公式，同一组常数
    // 常数来自 §10.1 的 cv10_facts.h（与壳侧 HardwareFacts 同源生成）
    ...
    out->r = ...;  // 三通道各自算，色散在此体现
    out->g = ...;
    out->b = ...;
    return XRT_SUCCESS;
}
```

工作量：**约 150~250 行 C + 一份对拍测试**。回归判据现成：
用 `.shots/grid2.bin` 的 2178 个锚点，C 侧输出必须与 Java 侧逐点差 <1e-5。
这比"调 cardboard 系数"确定得多，也比"重新标定一套"便宜得多。

#### 9.7.4 关于"想看看 Monado 自身的渲染效果"

这个想法很有价值，但**现在就能做，而且应该先做**——因为它决定了上面这笔工作量值不值得投：

| 做法 | 怎么做 | 能回答什么 |
|---|---|---|
| **看现状** | 用现有 `p2/p3` patch 包（cardboard V1）跑 `hello_xr`，投到 CV10 | Monado 合成器的**色彩/延迟/清晰度/帧率**底子如何（与畸变无关的项） |
| **看畸变差多少** | 同时用壳侧 `DeskPreviewActivity` 预览（Cv10 正确畸变）对比 | 屏幕直线在边缘是否明显弯/色边——**这就是 cardboard 与 Cv10 的可见差距** |
| **看潜力** | 把 `compute_distortion` 换成恒等函数（`none`）+ 前端口径对齐 | 排除畸变后，Monado 本身的图像质量上限 |

**这才是"先看效果再决定"的正确顺序**：先确认 Monado 的底子值不值得投入，
再决定要不要花那 150~250 行把畸变移植过去。**而不是反过来**——先花两周移植，然后发现合成器本身还有别的坑。

#### 9.7.5 结论

| 问题 | 答案 |
|---|---|
| Monado 有畸变渲染能力吗？ | **有**，`compute_distortion` 是内核级回调，任意函数都能塞进去；三通道色散、面板旋转、SBS 全都支持 |
| 只对齐硬件事实就够吗？ | **不够**。cardboard 缺"逐眼中心偏移"和"逐通道色散"两个自由度，**数学上拟合不出来**。必须移植 CV10 的函数本体 |
| 算法要和壳侧一致吗？ | **必须一致**。物理上只有一套光学；壳侧 2178 顶点对拍过，是基准 |
| 先做什么？ | **先看 Monado 当前效果**（§9.7.4），再决定移植时机。这两件事不必等分层完成 |

---

## 10. 落地机制

### 10.1 单一数值源（壳 Java ↔ Monado C）——重构期唯一需要「生成」的东西

`HardwareFacts` 在壳侧是 Java 常量，在 Monado 侧是 C 常量，**两份手写必然漂移**。
今天的漂移点（**注意：基准是壳侧**）：

| 项 | 壳侧（已验证，基准） | Monado 侧（`cv10_hmd.c`） |
|---|---|---|
| 视场 | 正方 47.5°（实抓 `projM` 反解） | cardboard ±27.5° |
| 畸变 | `Cv10GridUv` 闭式解（2178 顶点残差 1.3e-06） | cardboard V1 |
| 色散 | R/G/B 三通道已落地 | 无 |

**做法**：一份 `facts/cv10.json` 作为**唯一数值源**，`build.sh` 生成
`HardwareFacts.java`（壳）与 `cv10_facts.h`（runtime，随 patch 进 CI 仓）。
**生成物入库、可 diff、带「勿手改」头注释**。

**初始值的来源**：**壳侧现有常量原样搬入 JSON**（逐位相同），
Monado 侧改为读生成的头文件。**不做任何重新标定**——标定是独立事项，不与重构混做。
→ 待决 **D4**

### 10.2 现存可变 static 字段清单（55 个）——重构后全部允许为 0

`VrController` 13 / `GlassService` 11 / `VrGlRenderer` 9 / `PermShellHolder` 7 / `DeskGL` 3 /
`GlassDisplay` 2 / `VirtualPadSource` 2 / `MainActivity` 1 / `StandbyView` 1 /
`ConfigStore` 1 / `CmdPadSource` 1 / `moe.shizuku.*` 4。

处置分三类（**不是「全删」**）：

| 类 | 例子 | v2 处置 |
|---|---|---|
| **实例状态被误做成 static** | `OVERSCAN`/`SCENE_Z`/`IPD_M`/`CV10_DISTORT_ON`/`CV10_GRID`/`PTR_K`/`OE_*`/`TORSO_*`/`CONTENT_SCALE` | 挂到 `Kernel` 持有的实例；由 `ConfigStore` 读写 |
| **单例** | `sLive`/`sInst`/`sApp`/`sSvc`/`sForwarder` | 由 `Kernel` 持有引用（构造注入，不用 `getInstance()`） |
| **诊断/调试旋钮** | `LOG_RAW`/`CAL_LOG`/`sFramesRendered`/`statLast*` | 收进 `RenderStats`/`DiagSnapshot` 实例；**「能赋值但不改变行为」的 setter 一律不重建**（v1 已删过 8 个假旋钮） |

### 10.3 迁移策略：新层先能跑，老代码一行不动

```
阶段 0  契约层（纯新增，零行为变化）
阶段 1  构建分层 + 三门禁生效（故意写反向 import，构建必须失败）
阶段 2  GlassProfile 单源（数值与现常量逐位相同）
阶段 3  Display 接管屏幕所有权（5 处 new GlassPresentation 收编）
阶段 4  PoseHub 接管 IMU 所有权（全 App 唯一 ImuReader）
阶段 5  Render 接管渲染（新 GlPresenter 与老 VrGlRenderer 逐帧对拍）
阶段 6  应用层 Producer 逐个替换（巨幕 → 桌面 → 待机 → 上镜）
阶段 7  OpenXR 后端接入（passAppSurface 反转 + 协议 v2 + 数值单源）
阶段 8  拆 GlassService（2732 → 6 个类，剩约 400 行组装点）
阶段 9  删老代码（净减 ≥ 8000 行）
```

**每一阶段的验收标准都是同一句话**：
**«单元测试全绿» + «现场眼镜画面与迁移前逐帧等价»**。做不到第二条就回退，不留半成品。

**建议开工顺序**：`0 → 1 → 2` 可**本周内**完成且零风险（纯新增 + 挪常量）；
`3` 是第一个有真实行为变化的部分，单独一个迭代窗口。

### 10.4 `GlassService` 拆分（2732 → 6 个类）

| 新类 | 层 | 拿走的职责 | 生命周期 |
|---|---|---|---|
| `kernel.display.DisplayManager` | L2 | 屏发现/枚举/Presentation 建毁/首帧判据/VD 全屏接管 | 进程级（`Kernel` 持有） |
| `kernel.pose.PoseHub` | L2 | 全 App 唯一 `ImuReader`、位姿路由、回正/参考系 | 进程级 |
| `app.session.SessionRouter` | L3 | 待机/桌面/巨幕/VD/XR 五态互斥与切换、控制源选择、命令手柄路由 | 服务级 |
| `app.media.MediaLibrary` | L3 | MediaStore 扫库、播放历史、缩略图、`MediaFilters` | 服务级 |
| `app.privilege.PermissionFlow` | L3 | USB 授权、Shizuku 三态、媒体权限、弹窗冷却 | 服务级 |
| `app.ui.Chrome` | L3 | 前台通知、亮度托盘、Dock 状态行、投屏提示 | 服务级 |

拆完 `GlassService` ≈ **300~400 行**：`onCreate` 组装 6 个 + `onStartCommand` 分派命令总线 + `onDestroy` 逆序释放。
**这就是它本该有的样子：一个组装点，不是一个实现。**

**拆分顺序**：先 `Display`（所有权单点，其它都依赖它），再 `PoseHub`，其余四个可并行迁移。
**不要先拆 `SessionRouter`**——它牵动全部 30 处 `getPointerSrc()`。

---

## 11. 「干净整洁易扩展」怎么写进验收标准（不是写完就干净）

这一条是本次重构的**真实目标**，必须可度量，否则「重构完还是屎山」是大概率结局。

### 11.1 现状：屎山的三个可测特征

| 特征 | 实测 | 说明 |
|---|---|---|
| **调测代码混在产品代码里** | **9 个类 / 2134 行**（`ControllerTestActivity` 621 + `StandbyPreviewActivity` 364 + `DeskPreviewActivity` 355 + `DiagnosticsActivity` 336 + `TestPadView` 256 + `CmdPadSource` 172 + `ImuTestActivity` 149 + `VdDiagReceiver` 110 + `CmdPadReceiver` 71） | 占全仓 **10.4%**，且直接 `new`/读写生产对象 |
| **版本考古式注释** | **73 处** `★ 2026-xx-xx 收敛/实测/定案` + **38 个** `DEV-/DES-/ARCH-/FIX-` 标签 | 注释在讲「以前怎么错、哪天改的」，不是讲「现在是什么、为什么」 |
| **注释替代结构** | `VrGlRenderer` 注释占 **37%**（603/1608 行） | 注释密度高不是坏事，**但这里是拿来解释「为什么这段代码要这么绕」**——绕是因为结构不对 |

典型样本（`VrGlRenderer.java:61`）：

```java
/* ★ 2026-10-19 收敛：mSingleEye / setSingleEye 已删除。
 *   它控制的 B1「单眼预览」分支是坏组合（画到屏幕却去采样从未写入的 mEyeTexL），
 *   且两个调用方...都传 false。预览的唯一价值是... */
```

**这段话记录的是「删掉的东西」，删掉的东西不需要留在代码里。** 它该去 commit message 或 ADR。
代码里留着它，三个月后没人敢确定「现在还有没有这个分支」。

### 11.2 四条硬验收（每条都能用命令查）

| # | 标准 | 判据（可执行） |
|---|---|---|
| **C1** | **产品代码零调测依赖** | `grep -rn "DiagnosticsActivity\|TestPadView\|ControllerTestActivity" app/src/com/vrglass/xr/` = 0。调测代码进独立 `debug/` 源集，**不进 release dex** |
| **C2** | **注释只解释「为什么」，不解释「历史」** | `grep -rhoE "★+ *20[0-9]{2}-[0-9]{2}-[0-9]{2}" src/` = 0。决策历史进 `docs/adr/`，代码里只留一句「为什么必须这样」 |
| **C3** | **每个类一句话能说清职责** | 类头注释模板固定三行：`职责 / 不做什么 / 依赖谁`。说不清 = 拆 |
| **C4** | **单文件 ≤ 400 行、单方法 ≤ 60 行** | `find src -name '*.java' \| xargs wc -l \| awk '$1>400'` = 0 |

**C1 是「易扩展」的核心**：今天想改一个渲染参数，得先在 42 处静态调用里确认「诊断页会不会写它」——
这就是调测代码反向绑架产品代码。把调测隔到 `debug/` 源集后，产品代码的修改面立刻确定。

### 11.3 「易扩展」的具体落点：新增一个功能要动几个文件？

这是最实在的度量。**v2 的目标是「加一个内容形态 = 新增 1 个 `Producer` 实现，其余 0 改动」**：

| 任务 | v1 要动 | v2 要动 |
|---|---|---|
| 加一种新的 2D 内容（如本地相册） | 改 `VrGlRenderer`(内容分支) + `GlassService`(数据) + `StandbyView`(绘制) + 可能的静态开关 | **新增 1 个 `Producer`** |
| 加一种新的姿态源 | 改 `VrController`(选源) + `GlassService`(30 处判源之一) + `DeskScene`(使用) | **新增 1 个 `Source`**，`Pose.estimate()` 自动纳入 |
| 换畸变模型 | 改 `VrGlRenderer` + `DistortionPass` + 常量 | **新增 1 个 `DistortionModel`** |
| 加一个诊断指标 | 在渲染器加 static 字段 + 诊断页读 | **`RenderStats` 加一个字段**（实例，不外泄） |

**验收方式**：阶段 6 结束时，拿这四件事**真的各做一遍**，数改了几个文件。
超过「新增 1 个实现类」就是没做到。

### 11.4 调测代码怎么处置（不是删，是隔离）

调测代码本身有价值（`ControllerTestActivity` 621 行是手柄问题的取证工具）。处置是**分层隔离**而不是删：

```
app/
  src/         产品源集（release 也打包，零 test/ 依赖）
  debug/       调测源集（只进 debug 变体；可 new 产品对象、可直接读渲染器）
  tests/       纯 JVM 单测（现有 T.java 断言器）
```

- `build.sh` 增加 `-debug` 变体：把 `debug/` 一起编译打包；release 变体只打 `src/`。
- 调测入口统一收敛到一个 `debug/DebugEntry`，产品代码**零引用**（C1 判据）。
- 现有 9 个类**全部迁进 `debug/`**，产品代码里那 42 处静态读写随之消失——
  **因为它们本来大部分就是诊断页在写。**

> 这一条同时解决了架构问题和「代码不干净」问题：调测代码是那 42 处外部静态写入股的主要来源。
> 把调测隔离掉，`VrGlRenderer` 的静态参数**自然就没人从外面写了**，§10.2 的 55 个可变 static 里
> 一大半自动消失。

### 11.5 与阶段计划的接口

| 阶段 | 附带完成 |
|---|---|
| 阶段 1（构建分层） | 同时建立 `debug/` 源集与 `-debug` 变体（C1 基础设施） |
| 阶段 5（Render 重写） | C3/C4 达标（新 `GlPresenter` 按模板写，不搬旧注释） |
| 阶段 8（拆 GlassService） | C1/C2 收口，调测代码全部迁出 |
| 阶段 9（删老代码） | 四条硬验收全绿，并跑一次 §11.3 的「四件事」实测 |

---

## 12. 明确**不搬**的东西

| 对象 | 处置 | 理由 |
|---|---|---|
| `Cv10Distortion`(356) | **保留为单测基准**，不进生产 | 反汇编证据链；生产用 `Cv10GridUv` 闭式解 |
| `Cv10Pipeline`(309) | 同上（只保留 `MOV_MATRIX` 消费者） | 实抓参数记录 + 回归标尺 |
| `hvapp/ hvapp32/ huawei_re/ arm64/` | 不进仓（已在 `.gitignore`） | 逆向/移植是独立子项目 |
| `moe.shizuku.server.*`(4 个 AIDL 桩, ~1900 行) | **重写**为 `device.privilege.ShellPort`（两方法） | 现在直接躺 `src` 根下污染分层 |
| 9 个调测类（2134 行） | **迁进 `debug/` 源集**，不进 release | 见 §11.4；它们反向绑架了产品代码 |
| 73 处版本考古注释 | **迁进 `docs/adr/`**，代码里不留 | 见 §11.2 C2 |
| 8 个「假旋钮」 | **不重建** | 能赋值但不改变行为 = 误导人；v1 已逐个删过 |
| `LensWarp` 径向多项式 | **不复活** | 已被证明是「参数对、模型错」（给出枕形，原厂是桶形） |
| `GlassService`(2732) | **拆成 6 个类** | §10.4 |

---

## 13. 风险与诚实清单

| 风险 | 形态 | 缓解 |
|---|---|---|
| **新老并存期长** | 两套渲染同时在仓，静态参数互相污染，最后没人敢删老路 | 阶段 5 设**硬期限**：新老 `DistortionModel` 与投影的数值对拍写进单测（同 UV 入参必须逐位相同），对齐即删老路 |
| `Display` 成新瓶颈 | 所有 Producer 排队等 Lease，切换卡顿 | Lease 交接**零空档**（v1 已有 handoff 经验：新层首帧就绪才让位） |
| 设备层「纯」不了 | `ImuReader` 42 处 `android.usb.*`、`VrController` 31 处 `Bluetooth*` | 允许硬件命名空间，只禁 `app/view/opengl`；协议解析（`Ffb4FrameParser`）已单独纯化 |
| **OpenXR 反转失效** | `passAppSurface` 在 CV10 上仍不通 | 阶段 7 前先用**探针**验证通路；不通就维持 overlay，**其余分层收益不受影响** |
| 换 `javac` 引入未知差异 | 老代码在新编译器下行为变化 | 阶段 1 先用 `javac` 编译**现有全部源码**并跑双产物比对（APK 功能 smoke）；不放心则保留 `ecj`，只是新代码继续禁 lambda |
| patch 仓库不同步 | 改的是过期代码 | §9.6 前置：先从 CI 仓同步 |

**不建议做的三件事**：

1. **不建议把双包合并成单 APK**。`STATE.md §8` 已定案（`QUERY_ALL_PACKAGES` 合规、
   `MonadoOpenXrApplication` 冲突拖慢冷启动、崩溃隔离消失）。分层后更没必要。
2. **不建议现在做多源融合（Fusion）**。单源直通已是 90% 收益，融合是剩下 10% 里最容易引入抖动的部分。
3. **不建议为重构而重构 `Cv10GridUv`**。它是已验证正确的闭式解（残差 1.27e-06，有单测），
   新架构里只需要被 `DistortionModel` 包一层。

---

## 14. 待拍板（需要你决定，括号内是我的建议）

| # | 问题 | 我的建议 |
|---|---|---|
| **D1** | Java 包名是否升级到 `com.vrglass.xr.*`（APK 包名不变）？ | **升级**。否则分层在代码里看不出来，半年内必然退化 |
| **D2** | 构建编译器换 `javac`（可用 lambda/record）还是留 `ecj`（继续禁 lambda）？ | **换 javac**。已实测全量源码通过；新代码写契约和调度会短很多。**但这改变构建链，需要你确认**（§8.1） |
| **D3** | 物理目录是否改成 `contracts|device|kernel|app` 四模块？ | **改**。目录即架构 |
| **D4** | 硬件数值是否做「单一 JSON 源 → 生成 Java + C 头」？ | **做**，但**只做"数值搬家"**（壳侧现有常量原样入 JSON，逐位相同），**不含重新标定 FOV/畸变**。壳侧畸变已验证正常，是基准不是待修项 |
| **D5** | `DeskScene`(1040) 是否在本次重做视觉？ | **不在本次**。先迁移，不重设计；重设计单独立项 |
| **D6** | 老 `VrGlRenderer` 保留到阶段 6 结束做对照？ | **保留**。它是当前唯一能把画面正确送上眼镜的实现，是回归基准 |
| **D7** | OpenXR 反转是否作为**独立第一批**（不阻塞分层）？ | **独立**。它是 P0，收益立竿见影；分层是长线 |
| **D8** | XR 路的畸变是否要对齐壳侧 `Cv10GridUv`？ | **目标是"必须一致"**（物理上只有一套光学，壳侧 2178 顶点对拍过是基准），但**分两步**：① 先看 Monado 现状效果（§9.7.4，可立即做）；② 再移植 `compute_distortion`（约 150~250 行 C + 对拍，见 §9.7.3）。cardboard **拟合不出来**，别在这上面浪费时间调参 |

---

## 15. 一页纸总结

```
墙:   contracts  ←  device  ←  kernel  ←  app          （编译器强制, 已实测可挡反向依赖）
      └ 零 android   └ 只读硬件   └ 唯一硬件补偿处   └ 只表达意图

单点: 屏幕(Display.Lease) · 姿态(Pose.estimate) · 硬件事实(GlassProfile) · 畸变(DistortionModel)

稳定: 内核无 static 可变字段 · 帧循环唯一 · 几何单源 · 畸变可换后端

⚠️ 范围铁律（本次重构的第一原则）:
      壳侧畸变 = 已验证正确(2178 顶点残差 1.3e-06) → 只包一层接口, 数学一行不改
      要"修"的是架构(缺单点/缺墙), 不是画面(画面是对的)

OpenXR: 不是第二条渲染路, 而是 kernel.Render 的一个后端; 与自渲染共用同一个 Lease
        反转 passAppSurface(今天就是活的) → 一次性消掉抢屏 P0
        Monado 有 compute_distortion 回调(任意函数/三通道/旋转/SBS 全支持)
        cardboard 拟合不出 CV10(缺逐眼中心偏移 + 逐通道色散) → 需移植函数本体
        先看 Monado 现状效果, 再决定移植时机

干净: 调测代码 2134 行(9 类)隔离进 debug 源集, 不进 release
      73 处版本考古注释迁进 docs/adr/, 代码只解释"为什么"
      单文件 ≤400 行 / 单方法 ≤60 行 / 类头三行(职责·不做什么·依赖谁)
      加功能 = 新增 1 个实现类, 其余 0 改动

不搬: LensWarp / 4 个 AIDL 桩 / 假旋钮 / 2732 行上帝类 / 逆向资产

验收: 单测全绿 + 现场画面逐帧等价(同一组入参, 输出逐位相同)
      + 四条硬验收(C1 零调测依赖 / C2 零考古注释 / C3 职责可一句话 / C4 文件行数)
```
