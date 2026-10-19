# DES-20：GlassTheater v2 分层重构总纲（设备层 / 内核层 / 应用层）

> **状态**：设计稿 v0.1（2026-10-19）· **待评审**
> **分支**：`refactor/v2-layering`（基于 `main@67f2bde`）
> **定位**：v2 重构的**唯一设计主稿**。`docs/STATE.md` 仍是现状事实源，本文是**目标态**；
> 实现进度以 §9 阶段表 + 提交历史为准。
> **与既有稿件的关系**：本文**吸收** `DES-11`（设备总线/显示总线）的契约内核，
> **纠正**其两处（§2.5 进程边界、§4.2 渲染后的「唯一实现」范围），
> 并**新增**内核层（渲染/畸变/帧循环）与应用层（UI/播放/桌面）的完整分层。
> `Source / Capability / Provenance / Lease` 概念全部保留，命名尽量兼容。

---

## 0. 一页纸

**现状实测**（本分支盘点）：`app/src` **20472 行 / 60 文件**，单包 `com.vrglass.glasstheater`。
分层事实是「按症状打补丁」，不是「按依赖砌墙」：

| 病 | 证据 |
|---|---|
| 上帝类 | `GlassService.java` **2732 行**：显示发现 + Presentation 生命周期 + IMU 所有权 + 控制源路由 + VD 会话 + XR 桥 + USB 授权 + 媒体扫描 + 亮度托盘 + 命令手柄 + 诊断广播 |
| 消费方必须知道「源」 | `getPointerSrc()` 比较分支 **30 处 / 8 文件**（DES-11 记为 21 处，已增长） |
| 全局可变状态 | 非 final `static` 字段约 **60 个**：`GlassService` 24 / `VrController` 14 / `VrGlRenderer` 10 |
| 屏幕所有权不存在 | `new GlassPresentation(...)` **5 处**（`GlassService` 3 + `GlassPlayActivity` + `MirrorActivity`），谁先抢到归谁 |
| 渲染几何多副本 | `VrGlRenderer` **1608 行**里挤着：面板 ±90° 安装角、47.5° 正方形视场、1.28 overscan、IPD、SBS-B 固定朝向、畸变 pass、环境球、巨幕、2D 待机上传 |
| 结构在诱导错误 | 已逐个删掉 **8 个「假旋钮」**（能 set 但永不生效的 setter）——说明参数摆放位置本身在误导人 |

**v2 目标**：把「硬件事实 / 硬件交互 / 应用意图」拆成方向严格的层，
让每层**能在不知道上层存在的前提下被单元测试**，并让 OpenXR 运行时成为**内核层的一个后端**，
而不是第二条平行宇宙。

**一句话**：不是把老代码搬过去，而是**重新划墙、按墙重写**；老代码是**规格说明书**，不是**素材库**。

---

## 1. 分层（用户给的三层 + 一条正交轴）

用户提的是三层。落地时补一条**跨层契约带（L0）**，并把 OpenXR 收进内核层的一个后端：

```
┌──────────────────────────────────────────────────────────────────────┐
│ L3 应用层 app/          「用户要做什么」                                │
│   Cinema(2D/视频) · Desk(3D 桌面) · Host(OpenXR 宿主) · Settings      │
│   · 只表达意图：我要上屏 / 我要 HEAD_AIM / 我要 HAND_RAY                │
│   · 不知道：屏幕 id、IMU 怎么读、畸变系数、用的是哪个源                  │
├──────────────────────────────────────────────────────────────────────┤
│ L2 内核层 kernel/       「怎么把意图变成光」                            │
│   Display(屏幕唯一所有者/Lease)  Pose(姿态唯一合成/Provenance)          │
│   Render(几何/畸变/帧循环)       Runtime(OpenXR 后端/Monado 适配)       │
│   · 唯一允许出现 GL / EGL / Vulkan / OpenXR 头文件的层                  │
│   · 唯一允许做「硬件补偿」的层（±90°、桶形预畸变、overscan、IPD）        │
├──────────────────────────────────────────────────────────────────────┤
│ L1 设备层 device/       「硬件既定事实 + 原始读数」                     │
│   GlassProfile(硬件事实唯一副本) · 各 Source 实现 · 传输(USB/BLE/屏)   │
│   · 只吐「观测 + 能力 + 健康」，绝不吐「这块屏该转到几度」               │
│   · 无 GL、无 OpenXR、无 UI；纯 JVM 可测部分最大化                      │
├──────────────────────────────────────────────────────────────────────┤
│ L0 契约 contracts/      「跨层唯一语言」零 android.* / 零 GL 的纯 Java   │
│   HardwareFacts · Observation · Capability · PoseEstimate · Provenance  │
│   Frame · LeaseId · SessionId · DiagEvent                              │
└──────────────────────────────────────────────────────────────────────┘
```

**为什么单列 L0**：三层若直接互相引用具体类，墙就是纸的。契约必须是一个**零平台依赖的模块**，
这样 ① 可被纯 JVM 单测全覆盖（现有 `T.java` 断言器直接用）；
② 任何一层想「顺手 import 上层」都会在**编译期**被 `-classpath` 顺序挡住；
③ 另一个仓库的 OpenXR 运行时能对着同一份契约写实现。

**方向铁律**：`L3 → L2 → L1 → L0`，**只能向下**。反向通知（如「屏幕被抢走了」）走
**接口定义在 L0、实现注册在 L2**，绝不允许 L1 import L2。

---

## 2. 各层职责与不变量

### 2.1 L0 `contracts`：跨层唯一语言

| 契约 | 作用 | 关键不变量 |
|---|---|---|
| `HardwareFacts` | 像素/刷新率/单眼尺寸/安装角/光学常数/畸变系数/追踪器规格 | **不可变、纯数据、可序列化**；全仓唯一副本 |
| `Observation<T>` | 一次读数 `payload, timestampNs, seq, confidence` | **不可变**；时间戳随数据走（继承 DEV-HANDLE-1 成果） |
| `Capability` | 源能提供什么量、精度、**已知缺陷** | 缺陷必须诚实声明（`NO_ANGULAR_VELOCITY` 等） |
| `PoseEstimate` | `orientation, position, timestampNs, Provenance` | 必须带 `Provenance`，否则消费方分不清「测得/推算/不可用」 |
| `Frame` | 坐标系 id + 到 world 的变换 | 跨源融合前双方必须能追溯到同一 world |
| `LeaseId / SessionId` | 屏幕所有权与会话的唯一标识 | 单写者 |

> **禁止**：L0 出现 `android.*`、`androidx.*`、`android.opengl.*`。由构建脚本 grep 门禁校验（§8.3）。

### 2.2 L1 `device`：硬件既定事实 + 原始读数

两块，边界很清楚：

**① `GlassProfile`（静态事实，只读一份）** —— 从 `docs/眼镜硬件既定事实-可移植参数.md`
与 `VrGlRenderer` 常量区**搬数据、不搬代码**：

```
3200×1600 @90Hz(mode 37) / 每眼 1600×1600 / 面板安装角 ±90°
IPD 63mm / 正方形视场 tan=0.44 (47.5°) / near 0.1 far 200
畸变 4 系数 (0.9857, 0.3807, -0.5079, 0.5304)
色散 4 系数 (-0.003, -0.0079, 0.0056, 0.0078)
光学偏移 (1, -5, -1, 6)·2.4e-5 / 眼缓冲 overscan 1.28
```

这是「**设备层负责管理既定硬件事实**」的落点：一个 `final` 值对象 + 常量 `CV10_PROFILE`，
**不许有第二个副本**。渲染路径、畸变路径、上报路径（`xrGetDisplayRefreshRate`）**全部从它取**。
这条直接消掉 `STATE.md §7` 的「同一份显示知识多个不一致来源」病。

**② `Source` 实现** —— 每个传感器/输入一个类，**只做「读并吐观测」**：

| Source | 现状对应 | 备注 |
|---|---|---|
| `UsbImuSource` | `ImuReader`(495) | 眼镜 IMU 1000Hz；USB Host 免 root |
| `PhoneImuSource` | `PhoneGazeSource`(284) | 手机陀螺仪回退源 |
| `BleControllerSource` | `VrController`(565) | BLE 3DoF 手柄（无角速度，必须声明） |
| `VirtualPadSource` | `VirtualPadSource`(191) | 软手柄 |
| `CmdPadSource` | `CmdPadSource`(172) | adb 命令手柄（E2E 用） |
| `GlassDisplaySource` | `GlassDisplay`(158) | 眼镜屏的插拔/模式观测 |

**不含**：姿态融合、指针整形、点击判定、UI 提示。

> **设备层不做的事**（v1 最深的病）：**不做「这个量该怎么用」的决策**。
> v1 的 `getPointerSrc() == N` 有 30 处分支，等于让 8 个文件各自决定「手机源在场时指针怎么算」。

### 2.3 L2 `kernel`：四个子内核，各自单一职责

| 子内核 | 独占什么 | 对外只暴露 | 关键不变量 |
|---|---|---|---|
| **Display** | 屏幕的发现/枚举/所有权/生命周期 | `acquire(Intent) → Lease`、`release`、`declareFrameRate(hz)`、`currentOwner()` | **同一时刻只有一个 Lease**；「现在谁占了屏」永远可回答（今天要靠 dumpsys 数 z 序） |
| **Pose** | 姿态的融合/预测/退化 | `estimate(Axis) → PoseEstimate` | **消费方只声明要什么量，不声明用哪个源**；单源时退化为零开销直通 |
| **Render** | 几何、畸变、帧循环、EGL/GL 上下文 | `Producer.onFrame(lease, EyeOutput)`、`Presenter.present(EyeOutput)` | **硬件补偿只做一次**；左右眼结构上不可能只错一边 |
| **Runtime** | OpenXR 运行时后端 | `XrBackend.start/stop/passSurface` | **只消费 Display 给的 Surface，绝不自己抢屏**（直接对应 F1/F2/F3） |

**「内核稳定」的可验收定义**：

1. **无全局可变状态**：L2 内 `static` 只能是 `final` 常量；状态全部挂实例，由 `kernel.Kernel` 统一管生命周期。
2. **帧循环只有一个**：v1 的 `VrGlRenderer.loop()` 唯一，但被 5 个 Presentation 实例共享静态参数
   （`OVERSCAN` / `SCENE_Z` / `IPD_M` / `CV10_DISTORT_ON` / `CV10_GRID` …）。v2 让**参数随实例走**，
   多会话（眼镜上镜 + 手机预览）各自独立。
3. **几何事实只有一个来源**：渲染/畸变/上报三处**都从 `GlassProfile` 取**。
4. **畸变是后端实现，不是内核参数**：对外只暴露 `DistortionModel` 接口
   （`panelUv(u, v, eye) → float[]`），内部可换 `Cv10GridUv`（生产闭式解）或未来实测网格表，渲染层不感知。

### 2.4 L3 `app`：应用层

| 模块 | 现状 | v2 归属 |
|---|---|---|
| 2D 待机页 `StandbyView`(784) | 直接画进 `GlassPresentation` | `app.cinema.StandbyProducer` → **实现 `Producer`** |
| 3D 桌面 `DeskScene`(1040)/`Panel`/`DeskGL` | 直接吃 `VrGlRenderer` 静态参数 | `app.desk.DeskProducer` → 实现 `Producer` |
| 视频巨幕 `GlassPlayActivity`(648)/`DeskMedia`(551) | 自己 `new GlassPresentation` | `app.cinema.MediaProducer`，**上屏权向 `Display` 申请** |
| 投屏 `MirrorActivity`/`VdSession`(602) | 自己 `new GlassPresentation` | `app.mirror.VdProducer` |
| OpenXR 宿主 | UDP 桥 + 广播，与壳抢屏 | `app.xr.XrHostSession`，**走 `Display.lease` 交接** |
| 设置/诊断 | 直接读 `VrGlRenderer` 静态字段 | 读 kernel 的只读诊断快照 |

**应用层红线**：不许 `import android.opengl.*`，不许 `new GlassPresentation`，不许出现屏幕 id，
不许出现畸变系数。想改视觉，换 `Producer` 实现；想改硬件行为，改内核。

### 2.5 进程边界（纠正 DES-11 §3.5）

DES-11 主张「进程边界按崩溃隔离划」，这条保留，但补一个反例：
壳的 `GlassService` 现在同时承担「显示发现 + 常驻通知 + IMU 所有权」，
它**本身最不该崩**，却**最常被 USB/显示广播拉起**（`STATE.md F2`）。

```
进程 A: app(壳)  —— L3 + L2.Display + L2.Pose + L1 的 Source 读取
进程 B: OpenXR runtime(独立 APK, 同签) —— L2.Runtime + Monado 合成器
进程 C: 第三方 OpenXR 应用 —— 客户
```

- A→B：**只传 Surface + 定长帧（现有 UDP 桥保留）+ 事件广播**；
- B 崩溃不影响 A 的屏幕所有权（A 仍持 Lease，只是 `Runtime` 后端 `LOST`）；
- **Display 的唯一所有者永远在 A**。这是 F1/F2/F3 的根治点：
  Monado 不再自建 overlay（反转 `p3d` 的 ignore 分支），改为接收 A 传过去的 Surface
  （Khronos 原生通路 `IMonado.passAppSurface`，DES-11 §4 已核实今天就是活的）。

---

## 3. 模块与构建期强制（这是「架构合理」的落点）

### 3.1 目录

```
app/
  contracts/   L0  纯 Java（零 android / 零 GL）  src/com/vrglass/xr/contract/*.java
  device/      L1  src/com/vrglass/xr/device/*.java, device/source/*.java
  kernel/      L2  kernel/display, kernel/pose, kernel/render, kernel/runtime
  app/         L3  src/com/vrglass/xr/app/*.java, res/, AndroidManifest.xml
  tests/           现有纯 JVM 测试（T.java 断言器不变）
  build.sh         现有 aapt→ecj→d8 管线 + 层序校验
```

> **命名空间**：APK 包名仍是 `com.vrglass.glasstheater`（不破坏安装身份与签名），
> Java 包名升级为 `com.vrglass.xr.*` 以显式表达分层。两者不冲突：包名是 APK 身份，Java 包是代码组织。

### 3.2 依赖方向：编译期强制，不靠自觉

当前 `build.sh` 是「一把梭 `find src -name '*.java'`」，**没有任何方向约束**。v2 加三步：

1. **分模块编译**：`contracts → device → kernel → app`，每步 `-classpath` 只含更低层产物。
   高层的类对低层**编译期不可见** → 反向依赖直接编译失败，不是 code review 才拦。
2. **L0/L1 纯度门禁**：
   `grep -rn 'android\.\|androidx\.\|opengl\.' contracts/` 必须为 0；
   `device/` 只允许 `android.hardware.* / android.bluetooth.* / android.usb.*`，
   不允许 `android.app.* / android.view.* / android.opengl.*`。
3. **L3 红线门禁**：`grep -rn 'android\.opengl\|new GlassPresentation\|CV10_' app/src/` 必须为 0。

> 这三条 grep 就是**可执行的架构**。没有它们，三层会在三个月内退化成三个包名的 v1。

### 3.3 明确不迁移的东西（对应「不用把老的所有东西都搬过来」）

| 对象 | 处置 | 理由 |
|---|---|---|
| `Cv10Distortion`(356) | **保留为测试基准**，不进生产路径 | 反汇编复刻的证据链；生产已用 `Cv10GridUv` 闭式解 |
| `hvapp/ hvapp32/ huawei_re/ arm64/` | 不进仓（已在 .gitignore） | 逆向/移植独立子项目 |
| `moe.shizuku.server.*`(4 个 AIDL 桩) | 重写为 `device.privilege.ShizukuPort` | 现在直接躺在 `src` 下污染分层 |
| `DiagnosticsActivity` 6 工具页 | 重做（只保留只读诊断） | 现在直接读渲染器静态字段 |
| 8 个「假旋钮」 | **不重建** | v1 已逐个删除；v2 不允许「能赋值但不改变行为」的 setter |
| `GlassService`(2732) | **拆成 6 个类** | 见 §5 |

---

## 4. OpenXR 运行时适配规划

### 4.1 现状（`STATE.md` + `xr/patch/` 实测）

- runtime = **Monado**（C/Vulkan，独立 APK `com.vrglass.glasstheater.xr`，用壳 keystore 重签）；
- 壳 → runtime：UDP 定长帧（`XrFrame`：`'I'` 头姿 32B@42430，`'P'`/`'E'` 预留@42431）；
- runtime → 壳：`XR_READY`/`XR_HEARTBEAT`/`XR_EXITED` 广播（signature 权限保护）；
- **P0**：Monado 自建 overlay 抢 CV10（`p3d` 主动 ignore `passAppSurface`），
  叠加 targetSdk=31 的旧版对话框机制 → **任意第三方 OpenXR 应用当前不可达**。

### 4.2 v2 定位：OpenXR 是内核层的一个渲染后端，不是第二条渲染路

```
                 ┌──────────────── L2 Render ────────────────┐
L3 Producer ────▶│ Presenter.present(EyeOutput)              │
                 │   ├─ GlBackend   (自渲染: 现有 GLES 路)    │
                 │   └─ XrBackend   (OpenXR: Monado 合成器)   │
                 └───────────────┬───────────────────────────┘
                                 │ 两条后端都从 Display 拿同一个 Surface
                          L2 Display.Lease
```

**关键决定**：自渲染路与 OpenXR 路**共用同一个 `Display` 与同一份 `GlassProfile`**。
由此得到三条结构性收益：

1. **抢屏在结构上不可能**：只有一个 `Lease`，Monado 不再是「第二个想上屏的人」，而是「被授予 Surface 的后端」。
2. **几何不会分叉**：畸变/安装角/overscan 只有 `Render` 一处实现，OpenXR 合成器的输出与自渲染输出走同一段畸变代码。
3. **上报不再说谎**：`xrGetDisplayRefreshRate` 从 `GlassProfile` 取 90Hz，不再问手机主屏（`STATE.md §7`）。

### 4.3 三条通路的收敛（对齐 Khronos 原生）

| 通路 | 现状 | v2 |
|---|---|---|
| `passAppSurface` | `p3d` 主动 ignore，改自建 comp window 抢屏 | **反转为首选**：壳持 Surface → `IMonado.passAppSurface` → Monado 接收 |
| overlay 自建 | 默认路径（有 SAW 权限时） | **退役**：仅在没有外部 Surface 时作为降级 |
| 帧率意图 | 无单点声明，靠 SF 仲裁 | `Display.declareFrameRate(90)` **唯一一张帧率票** |

> 这条通路今天就是活的（`XrServiceBinder.java:27` 已 bind `MonadoService`），
> 反转它**不新增任何机制**。这是全案成本最低、收益最高的一步（DES-11 §4 同结论）。

### 4.4 内核 ↔ runtime 契约（v2 想定稿的部分）

现有 UDP 桥是**桩协议**（`'I'`/`'P'`/`'E'`，32B/16B，字段够用但语义窄）。v2 建议升到 v2 协议，但仍保持：

| 原则 | 说明 |
|---|---|
| **定长、小端、单帧自描述** | 保持现状，避免变长解析带来的分配与抖动 |
| **时间戳随帧走** | 每帧带 `tNs`（单调时钟），runtime 侧据此预测，不靠到达时刻 |
| **能力协商一次** | 连接时交换 `Capability`（有无 POSITION_ABS / 手柄轴数 / 刷新率），不再靠魔数猜 |
| **健康显式** | `OK / DEGRADED / LOST` 三态心跳，壳侧据此在主 UI 早告知（而非让用户当故障排查） |
| **不传屏幕所有权** | 只传 Surface 与 Buffer 句柄，Lease 永远留在壳进程 |

### 4.5 与 Monado patch 的关系

`xr/patch/` 那 6 个 patch（p1a/p2/p3a/p3b/p3c/p3d）**不改掉，只做减法**：

- 保留：CV10 显示枚举、`findPreferredDisplayModeId`、IMU 注入、`passAppSurface` 接收侧；
- 删除：`p3d` 的「ignore client-cached surface, self-building comp window」分支；
- 新增：把「面板尺寸/dpi/刷新率上报」从 `wm.getDefaultDisplay()` 改为 `dm.getDisplay(cv10Id)`。

> ⚠️ **已知不一致**：主仓 `xr/patch/` 落后 CI 仓（缺 `p3e.patch`，`p3b` 是旧版）。
> v2 落地前必须先**以 CI 仓 `glasstheater-xr-ci` 为准**同步一次，否则改的是过期代码。

---

## 5. `GlassService` 拆分（2732 → 6 个类）

这是全案**唯一必须动刀**的地方，也是最容易做砸的地方。拆分依据不是「行数平均」，
而是**依赖谁 + 生命周期归谁**：

| 新类 | 层 | 从 `GlassService` 拿走的职责 | 生命周期 |
|---|---|---|---|
| `kernel.display.DisplayManager` | L2 | 眼镜屏发现/枚举/Presentation 创建与销毁/首帧判据/Vd 全屏接管呈现 | 进程级单例（`Kernel` 持有） |
| `kernel.pose.PoseHub` | L2 | 全 App 唯一 `ImuReader` 所有权、`mSharedImuSink` 路由、回正/参考系 | 进程级单例 |
| `app.session.SessionRouter` | L3 | 待机/桌面/巨幕/VD/XR 五态的互斥与切换、控制源选择、命令手柄路由 | 服务级 |
| `app.media.MediaLibrary` | L3 | MediaStore 扫库、播放历史、缩略图、媒体过滤（`MediaFilters`） | 服务级 |
| `app.privilege.PermissionFlow` | L3 | USB 授权（`GlassUsbGranter`）、Shizuku 三态、媒体权限、系统弹窗冷却 | 服务级 |
| `app.ui.Chrome` | L3 | 前台通知、亮度托盘、Dock 状态行、heads-up 投屏提示 | 服务级 |

**`GlassService` 剩下的部分** ≈ 300~400 行：`onCreate` 组装上面 6 个 + `onStartCommand` 分派命令总线 + `onDestroy` 逆序释放。
这就是它**本该有的样子**：一个组装点，不是一个实现。

**拆分顺序（重要）**：先建 `Display`（因为它是所有权单点，其它都依赖它），再拆 `PoseHub`，
其余四个可以在新旧并存期并行迁移。**不要先拆 `SessionRouter`**——它会牵动全部 30 处 `getPointerSrc()`。

---

## 6. 关键契约草案（可直接落成 Java）

```java
// ===== L0: contracts =====

/** 硬件既定事实：全仓唯一副本，不可变。 */
public final class HardwareFacts {
    public final int   panelW, panelH;        // 3200 x 1600
    public final int   eyeW, eyeH;            // 1600 x 1600
    public final float refreshHz;             // 90
    public final float[] panelRollDeg;        // {+90, -90}  面板安装角
    public final float ipdM;                  // 0.063
    public final float tanHalfFov;            // tan(47.5/2 deg) = 0.44
    public final float near, far;             // 0.1 / 200
    public final float overscan;              // 1.28
    public final float[] distortionK;         // 4 系数
    public final float[] dispersiveK;         // 4 系数
    public final float[] opticalOffset;       // (1,-5,-1,6)
}

/** 不可变观测：时间戳随数据走，消费者结构上读不到生产者可变字段。 */
public final class Observation<T> {
    public final T     payload;
    public final long  timestampNs;   // 采样时刻（源自己的单调时钟）
    public final long  seq;           // 序号，用于判丢帧
    public final float confidence;    // 0..1
}

/** 源能提供什么、精度如何、已知缺陷是什么。缺陷不是 bug，是事实。 */
public final class Capability {
    public final EnumSet<Axis> provides;
    public final EnumSet<Limitation> limits;
    public final int  maxRateHz;
    public final long nominalLatencyNs;
}

/** 姿态唯一输出：必须带 Provenance，否则消费方分不清「测得/推算/不可用」。 */
public final class PoseEstimate {
    public final float[] orientation;  // xyzw
    public final float[] position;     // xyz，无位置源时 UNAVAILABLE
    public final long    timestampNs;  // 估计所对应的时刻，不是产出时刻
    public final Provenance provenance;
}

public enum AxisStatus { MEASURED, FUSED, EXTRAPOLATED, DEGRADED, UNAVAILABLE }

// ===== L1: device =====

public interface Source {
    Capability capability();
    Observation<?> latest();
    void subscribe(Consumer<Observation<?>> sink);
    Health health();               // OK | DEGRADED | LOST
    void start(); void stop();
}

// ===== L2: kernel =====

public interface Display {
    Lease acquire(SessionId s, Intent intent);   // 唯一上屏入口
    void  declareFrameRate(float hz);            // 唯一一张帧率票
    OwnerId currentOwner();                      // 「现在谁占了屏」永远可回答
}

public interface Pose {
    PoseEstimate estimate(Axis axis);            // 消费方永远这一行，不选源
}

public interface Producer {                      // 自渲染 / OpenXR 都只是实现
    void onFrame(Lease lease, EyeOutput out);
}
```

**注意两处刻意的设计**：

1. `Pose.estimate(Axis)` 只接受「要什么量」，**不接受「用哪个源」**。
   这是把 v1 那 30 处 `getPointerSrc() == N` 分支**结构性消灭**的唯一办法。
2. `Producer` 交出的是 `EyeOutput`（左右眼纹理），**不是 Surface**。
   Surface 只归 `Display`，`Producer` 永远拿不到它 → 「谁抢屏」这个问题在本层不存在。

---

## 7. 迁移策略（新老并存，不做大爆炸）

**原则：新层从第一天就能跑，但老代码一行不动**，直到某个 Producer 被替换并现场验证通过。

```
阶段 0  契约层落地（纯新增，零行为变化）
阶段 1  构建期分层门禁生效（新模块独立编译）
阶段 2  Display 接管屏幕所有权（老的 5 处 new GlassPresentation 收编）
阶段 3  PoseHub 接管 IMU 所有权（全 App 唯一 ImuReader）
阶段 4  Render 接管渲染（GlBackend 上线，老 VrGlRenderer 作为对照后端）
阶段 5  OpenXR 后端接入（passAppSurface 反转）
阶段 6  应用层 Producer 逐个替换（巨幕 → 桌面 → 待机 → VD）
阶段 7  拆 GlassService，删老代码
```

**每个阶段的验收标准都是同一句话**：
**«单元测试全绿» + «现场眼镜上画面与迁移前逐帧等价»**。
做不到第二条就回退，不留半成品。

---

## 8. 风险与反向意见（诚实清单）

### 8.1 这个方案最可能死在哪

| 风险 | 具体形态 | 缓解 |
|---|---|---|
| **新老并存期长** | 两套渲染同时在仓，静态参数互相污染，最终没人敢删老路 | 阶段 5 设**硬期限**：GlBackend 与 `DistortionPass` 的数值对拍写进单测（同一组 UV 入参必须逐位相同），对齐后老路立即删除 |
| **`Display` 单点成为新瓶颈** | 所有 Producer 排队等 Lease，切换会话时卡顿 | Lease 交接要**零空档**（v1 已有 FIX-01② handoff 经验：新层首帧就绪才让位） |
| **设备层「纯」不了** | `ImuReader` 用了 17 处 `android.usb.*`，`VrController` 用了 22 处 `android.bluetooth.*` | 允许 hardware 命名空间，**只禁止 app/view/opengl**；USB/BLE 的协议解析（`Ffb4FrameParser` 334 行）单独抽成纯 JVM 类 |
| **OpenXR 反转不如预期** | `passAppSurface` 在 CV10 上仍不通（SAW 权限时序等） | 阶段 7 前先用探针验证通路，不通就维持 overlay，**其余分层收益不受影响** |
| **`ecj -source 1.8` 限制** | 不能用 lambda / var / record | 契约类写成**普通 final 类 + 构造器**，不用 record；比较器用手写匿名类（仓库已全面遵守） |

### 8.2 我不建议做的三件事

1. **不建议把双包合并成单 APK**。`STATE.md §8` 已定案，且分层后更没必要——
   包怎么分不影响正确性（DES-11 §3.5）。
2. **不建议现在就做 `Fusion`（多源融合）**。设备层与内核层稳定后再说；
   现阶段单源直通已经是收益 90% 的部分，融合是剩下 10% 里最容易引入抖动的那部分。
3. **不建议为了重构而重构 `Cv10GridUv`**。它是**已验证正确**的闭式解
   （2178 顶点对拍残差 1.27e-06，有单测）。新架构里它只需要被 `DistortionModel` 包一层。

### 8.3 我认为可以更激进的地方

- **`VrGlRenderer` 不要「重构」，要「重写」**。1608 行里同时混着 9 个职责，
  且已被证明是「假旋钮」的温床。建议按 §6 的 `Producer`/`Presenter` 契约**新写一份**
  约 600 行的 `GlBackend`，逐帧对拍通过后直接替换，不做手术式改造。
- **`getPointerSrc()` 不要「逐步减少」，要「一次删光」**。30 处分支分布在 8 个文件，
  逐步减少会让中间态长期存在；一次性改成 `pose.estimate(HAND_RAY)` 反而更可控。

---

## 9. 阶段表（可勾选）

| # | 阶段 | 产出 | 验收 | 依赖 |
|---|---|---|---|---|
| 0 | **契约层** | `contracts/` 12 个类 + 单测 | `grep android contracts/` = 0；单测覆盖 `HardwareFacts/Capability/Provenance` | 无 |
| 1 | **构建分层** | `build.sh` 分模块编译 + 3 条 grep 门禁 | 故意写一个反向 import，构建**必须失败** | 0 |
| 2 | **`GlassProfile` 单源** | `CV10_PROFILE` 常量；渲染/畸变改从它取 | 数值与现常量**逐位相同**；`VrGlRenderer` 里不再硬编码 47.5/1.28/±90 | 0 |
| 3 | **`Display` 所有权** | `kernel.display.*`，5 处 `new GlassPresentation` 收编 | 会话切换零空档；`currentOwner()` 与实际 z 序一致 | 1,2 |
| 4 | **`PoseHub`** | 全 App 唯一 `ImuReader`；`Pose.estimate(Axis)` | 巨幕/桌面/待机三态切换无姿态断档（现 F9 同类） | 1 |
| 5 | **`GlBackend`** | 新渲染后端约 600 行 | 与旧 `VrGlRenderer` **逐帧对拍**，UV/投影/roll 逐位相同 | 2,3 |
| 6 | **`Producer` 化** | 巨幕 → 桌面 → 待机 → VD 逐个实现 | 每替换一个，现场眼镜画面与替换前等价 | 5 |
| 7 | **OpenXR 后端** | `passAppSurface` 反转 + 协议 v2 | hello_xr 全状态机走完且**不抢屏**；第三方应用可见 | 3,5 |
| 8 | **拆 `GlassService`** | 6 个类，原类剩约 400 行 | 单测全绿 + 五态切换回归全过 | 3,4,6 |
| 9 | **删老代码** | 删 `VrGlRenderer`(1608) 等 | 仓体积净减 ≥ 8000 行 | 6,8 |

**建议的开工顺序**：`0 → 1 → 2` 可以**本周内**完成且零风险（纯新增 + 挪常量），
`3` 是第一个有真实行为变化的部分，建议单独一个迭代窗口。

---

## 10. 待决策（需要你拍板）

| # | 问题 | 我的建议 |
|---|---|---|
| **D1** | Java 包名是否升级到 `com.vrglass.xr.*`（APK 包名保持 `com.vrglass.glasstheater` 不变）？ | **建议升级**。否则「分层」在代码里看不出来，成员也难以约束 |
| **D2** | 物理目录是否改成 `app/contracts|device|kernel|app` 四模块？ | **建议改**。目录即架构，单目录塞 4 层会立刻退化 |
| **D3** | 是否保留 `VrGlRenderer` 作为对照后端直到阶段 6 结束？ | **建议保留**。它是当前唯一已知能把画面正确送上眼镜的实现，是回归基准 |
| **D4** | OpenXR 反转是否作为**独立第一批**（不阻塞分层）？ | **建议独立**。F1/F2/F3 是 P0，收益立竿见影；分层是长线 |
| **D5** | 3D 桌面 `DeskScene`(1040) 是否在 v2 重新设计？ | **建议不在本次范围**。先迁移，不重设计；重设计单独立项 |
| **D6** | `moe.shizuku.server.*` 这套 AIDL 桩是否保留？ | **建议重写为 `device.privilege`**，只暴露「执行一条 shell 命令」与「三态查询」 |

---

## 11. 与既有文档的关系

| 既有 | 关系 |
|---|---|
| `docs/STATE.md` | **现状唯一事实源**，本文不推翻其任何结论；本文只描述目标态 |
| `DES-11`（设备总线+显示总线） | **吸收**其契约内核；**纠正** §3.5 进程边界（补反例）、§7 阶段 9 的定位（本文并入阶段 0~2） |
| `DES-07`（OpenXR 集成） | 其「双包拓扑/零空档序」仍有效；本文 §4 把它从「两条渲染路」改为「一个 Display + 两个后端」 |
| `DES-05`/`DES-10` | 已被 DES-11 取代，本文继承该结论 |
| `docs/眼镜硬件既定事实-可移植参数.md` | **本文 §2.2 的数据来源**；v2 后该文档的数据逐条搬进 `HardwareFacts` 常量，文档降级为证据索引 |
| `docs/13/14/15/16/17`（畸变取证系列） | `Cv10GridUv` 的正确性依据；v2 不改算法，只包一层接口 |
