# DES-12：华为库移植独立 App 方案（GlassTheater HV）

> **状态**：方案稿（PM 自撰，2026-10-14）· **架构主稿见 `DES-11`**
> **性质**：**与现有 GlassTheater 完全独立的新 app**（用户决策 2026-10-14）
> **纪律**：凡设计主张标 `[主张]`；凡涉现状断言附出处；**未验证项一律标注**
>
> **决策依据**：
> - `docs/pm/reports/探索组_EXP-HVPORT-1_华为库可移植性勘察_20261014.md`（含 PM 复核与自我更正）
> - `docs/11_官方渲染链路逆向_20261013.md`（PM 已交叉验证：其符号**逐个在真实库中命中**）
> - 用户决策：「华为库移植的方案单独写个方案文档，**和我们原实现独立，做个新的 app**」
>
> **🔁 2026-10-14 修订（`EXP-HVPORT-2`）**：本稿 §3.2/§6/§7 关于 `hvrInit` 的判断**已作废并被取代**。
> 经 `readelf` 依赖取证 + 自研 ARM64 调用图工具 + 华为自有 C# 层 IL 反汇编，
> **`hvrInit` 契约已解（单参数 `jobject activity`）且不依赖华为服务进程**；
> 上一轮"渲染走服务进程 ⇒ P4 大概率不可行"的结论**是错的**，P4 已修正为**可行**。
> 详见 `docs/pm/reports/探索组_EXP-HVPORT-2_hvrInit契约核实_20261014.md`。

---

## 0. 为什么独立成新 app（而不是改造现有）

| 理由 | 说明 |
|---|---|
| **技术栈不同** | 现有壳是纯 Java（`aapt`+`ecj`+`d8`，禁 lambda）；华为库是 **native（NDK）**，需要 `System.load` + JNI |
| **构建链不同** | 现有无 native 构建；新 app 需要 **NDK + CMake 或预编译 .so 打包** |
| **法律/生态边界** | 华为库是闭源二进制；**独立 app 使现有产品与它零耦合**（可单独删除，不污染主线） |
| **可证伪** | 成功了再决定是否合并；失败了主线零损失 |
| **风险隔离** | 现已知 6DoF 输入层可能断链（华为 Binder 服务本机不存在），独立 app 便于"能到哪算哪" |

**用户已定边界（2026-10-14）**：
- ✅ 允许上 **CI 私有仓**（`faraway96/glasstheater` 与 `-xr` 均已核实 `private=true`）
- ❌ 不进公开仓、不进对外发布产物
- ⚠️ 与 `docs/10 §5.2`「不得引入官方栈运行时依赖」红线冲突 → **按本决策更新红线**

---

## 1. 关键前提（已实证，非假设）

### 1.1 ⭐ 官方自己就用"普通 App"形态

**决定性范例**：`华为 VR 手柄` v10.0.1.345 是一个**普通 App**，
**不依赖任何系统服务**，自己 `System.load` 四个库跑通位姿链：

```java
// com.huawei.vrhandle.VrPoseJni.<clinit>（严格顺序！）
System.load(path + "/libMobileSensor.so");
System.load(path + "/libWalleAlg.so");
System.load(path + "/libWalleDev.so");
System.load(path + "/libvrpose.so");

// 之后直接调 native：
public native float[] getHelmetPose();   // 头显位姿
public native float[] getPhonePose();    // 手机位姿
public native void helmetPoseStart();
public native void helmetPoseStop();
public native void phonePoseStart();
public native void phonePoseStop();
```
**实证**：该 app 的 `smali/` 中 **`grep hivrar|IHiAR` = 空**（不依赖系统服务）。
**⇒ 「普通 App 自举位姿链」是被官方采用的可行形态。**

### 1.2 ✅ 不需要 system uid（PM 已闭合）

- `libipcclient.so`（9.7KB）**自己 `dlopen("libipcserver.so")`** —— 两端都在包内
- 证据：`strings` 见 `"dlopen libipcserver.so successed."`
- 真正需要"服务"的只有 `libremotevr`（串流）/`libGuardianArea`（安全区）

### 1.3 ✅ arm64 版本完整存在

`华为VR SDK服务_3.5.0.82.apk` 的 `assets/arm64-v8a/` = **29 个库**
（PM 首轮误判"只有 v7a"，因只解了 `lib/`）。依赖图与 v7a **逐条同构**。

### 1.4 ✅ `libvrsdk` 是「SDK + Runtime」双层形态

**59 个 `hvr*` C API** 可直接调，**不必经 OpenXR loader**：
```c
hvrInit / hvrDeinit
hvrRenderStart / hvrRenderStop / hvrRenderSubmitFrame
hvrRenderGetPredictDisplayTime          ← 预测显示时刻
hvrSwapChainBeginRenderView / GetImage / GetParams / Destroy
hvrRenderCaptureEyeImage / hvrRenderGetStatistics
hvrGetHelmetInfo / hvrGetProperty / hvrSetProperty
hvrController*  × 28                    ← 手柄全套
```
⇒ **可用它的渲染能力，不改 OpenXR 路线**。

### 1.5 ✅ 6DoF 双目取帧：**已实测成立**（2026-10-14 插机）

**原疑虑**：探索组发现双目帧经华为 Binder 服务 `android.hardware.hivrar`，
而 PM 实测本机**无该服务** ⇒ 曾判"输入层断链"。

**实测结论（`EXP-HVPORT-1 附录A`）**：**该疑虑的前提被推翻** ——
6DoF kit 是**标准 UVC 摄像头 + HID 复合设备**，**Android 系统已自动识别为标准摄像头**：

```
USB: 0x12D1:0x3A09 "6DoF Gaming Kit Par-CG012" (Omnivision)
接口: class=14 subclass=1 (UVC VideoControl)
      class=14 subclass=2 (UVC VideoStreaming) ← 端点 type=2(BULK) 非 isochronous ✅
      class=3  (HID)
摄像头: Number of camera devices: 3 → 4          ← ★ 系统已注册
video节点: video2/video3 = "6DoF Gaming Kit Par-CG012: 6DoF"
         两者 index=0 ⇒ 同一 UVC 设备的双路（双目）
```

⇒ **可自己取帧（Camera2/UVC），不必经华为 Binder 服务。第③层取帧前提成立。**
**真正的硬骨头仍在下游**：`libVR6Dof::GetVR6DofInterface` 的接口对象布局。

---

## 2. 方案总览：三层可独立验证

```
┌─────────────────────────────────────────────────────────────┐
│ GlassTheater HV（新 app，与现有产品零耦合）                    │
│                                                             │
│  ① 位姿层（PoC 第一目标，风险最低）                            │
│     libMobileSensor + libWalleAlg + libWalleDev + libvrpose  │
│     → 3DoF 头姿 + 手机姿（照抄官方 VrPoseJni 形态）            │
│                                                             │
│  ② 渲染层（第二目标）                                          │
│     libvrsdk 的 hvr* C API（59 个）                            │
│     → 畸变(6阶×3通道色差) + 交换链 + 提交                      │
│                                                             │
│  ③ 6DoF 层（第三目标，**前提未验证**）                          │
│     USB 取双目帧 → libVR6Dof(GetVR6DofInterface) → SLAM       │
│     → 头 + 双手柄 6DoF                                        │
└─────────────────────────────────────────────────────────────┘
```

**三层递进，每层可独立验证、可独立失败**。不必等全部就绪。

---

## 3. 分层设计细节

### 3.1 第①层：位姿（**先做这个**）

**为什么先做**：依赖最干净（4 库）、有官方范例可照抄、不需要相机、不需要渲染。

**要做的**：
| # | 项 | 说明 |
|---|---|---|
| 1 | 打包 4 个 arm64 库 | `libMobileSensor` / `libWalleAlg` / `libWalleDev` / `libvrpose` |
| 2 | **严格按序 `System.load`** | 顺序错会失败（官方 `clinit` 实证） |
| 3 | JNI 桥 | `getHelmetPose()/helmetPoseStart()/...`（官方签名可直接照抄） |
| 4 | **IMU 数据源** | ⚠️ 官方走 `/dev/hwvr1`（`libWalleDev` 直开设备）；**本机无该节点** → 需替换为**我们的眼镜 IMU**（`ImuReader`，USB 已能读） |
| 5 | 适配层 | 把我们的 IMU 数据转成 `IMUData` 结构（⚠️ **布局未验证**） |

**已核实接口**（`readelf -sW`）：
```c
HelmetPose::start/stop/putImuData(IMUData*)/onDataReceived(chan,data,len)/getPose(VrPosture*)
PhoneControllerPose::（同形三件套）
VrPoseState::predictPose(double, VrPosture*)     ← 有预测能力
```

**⚠️ 最大未知**：`IMUData` / `VrPosture` / `HW_CTRL_INFO` 的**结构体布局**
（符号表不含成员）→ **必须逆向或实测**。**这是第①层的核心工作量。**

**降级**：若结构体逆向失败 → 仍可用 `libvrpose` 的 Java 层
（`Java_com_huawei_vrhandle_VrPoseJni_*`），但那要求它的 IMU 通路成立（依赖 `/dev/hwvr1`）→ **可能不可行**。

### 3.2 第②层：渲染

**要做**：
| # | 项 | 说明 |
|---|---|---|
| 1 | `hvrInit` 契约 | ✅ **已解**（`EXP-HVPORT-2`）：`int hvrInit(jobject activity)` 单参数，参数 = `UnityPlayer.currentActivity.GetRawObject()`。**不依赖服务进程**（`initClient` 唯一调用点 `ImmApi::initial` 在 `libvrsdk` 内零调用者）；渲染在**调用者进程**（`initGLExtFunctionPointer` + `VrLocalRenderer`/`hvr.render.apprender`）。**仅余动态实测**（工具链阻塞） |
| 2 | **畸变参数** | 库从**系统属性**读：`hvr.distortion{R,B,G}.key0..5` + `hvr.radius{R,B}`（**21 个参数**）→ **必须自己算出并喂入**（`hvrSetProperty`） |
| 3 | 交换链 | `hvrSwapChainBeginRenderView/GetImage/GetParams` |
| 4 | 提交 | `hvrRenderSubmitFrame` |
| 5 | 显示目标 | 指向 **CV10**（非华为眼镜） |

**⭐ 核心价值（PM 已证实）**：华为畸变是 **6 阶 × R/G/B 三通道 + 独立半径 = 21 参数**，
而现有 `LensWarp` 是 **4 阶单通道、色差未实装**。**这是"原生更强"的实证。**

**⚠️ 关键风险**：**参数是配华为眼镜的，CV10 必须重标定**。
21 参数标定比 4 参数难得多 → **这是第②层的主要成本**。

### 3.3 第③层：6DoF（**前提未验证**）

**若 USB 可取帧**：
```
Camera2 / UVC 取流 → libVR6Dof 的 GetVR6DofInterface()（插件式：PnP/AIDetection/BlobDetection）
                   → SLAM（内嵌 OpenCV 4.5.2）→ 头 + 手柄位姿
```
**已核实**：
- `GetVR6DofInterface` = **唯一 C 入口**，返回插件接口对象
- `handle %d : led size %u` + `BlobDetect use total image` ⇒ **手柄靠 LED 光点追踪**（同一条视觉链）
- `libarvr_slam` **无图像输入符号** ⇒ 输入层在 `libVR6Dof` 或上层

**⚠️ 三大未知**：①USB 能否取帧（未实测）②接口对象布局 ③标定逐台（`vrglass.xml` 绑特定 SN）

---

## 4. 技术架构（新 app，复用 DES-11 契约）

**关键 [主张]：新 app 直接采用 `DES-11` 的契约设计**，因为它的价值正好在这里兑现：

```
Device Fabric
  ├─ HuaweiPoseSource    ← 第①层：libvrpose（含 Capability.limits 声明）
  ├─ GlassesImuSource    ← 现有 ImuReader（USB，已验证）
  ├─ Usb6DofSource       ← 第③层：USB 相机 + SLAM
  └─ BleHandleSource     ← 现有 3DoF 柄（可选）

Services
  ├─ Fusion   ← 华为位姿 + 眼镜 IMU 融合（**DES-11 §3.3 延迟分层是刚需**：
  │             15fps 位置 + 1000Hz 旋转，不分层会一顿一顿）
  └─ Presenter ← 第②层：hvr* 渲染 API（或自研 LensWarp，**可切**）
```

**`Capability` 声明（新 app 的价值）**：
```java
HuaweiPoseSource.capability = {
    provides: { ROTATION_3DOF, ORIENTATION_ABS },
    limits:   { SLAM_EXTERNAL_DEPENDENCY, CALIBRATION_PER_DEVICE }
}
Usb6DofSource.capability = {
    provides: { ROTATION_3DOF, POSITION_ABS, ORIENTATION_ABS },
    limits:   { UVC_BANDWIDTH, SLAM_COMPUTE_COST, CAMERA_15FPS }
}
```

---

## 5. 与现有产品的关系（零耦合）

| | 现有 GlassTheater | GlassTheater HV（新） |
|---|---|---|
| 包名 | `com.vrglass.glasstheater` | **待定**（建议 `com.vrglass.glasstheater.hv`） |
| 构建 | aapt+ecj+d8（纯 Java） | **需 NDK / 预编译 .so 打包** |
| 依赖 | 零 native | 华为 4~8 个 .so |
| 定位 | 产品主线 | **研究/验证 app** |
| 关系 | **不依赖、不引用** | 可复用 `DES-11` 契约设计（复制，非共享代码） |

**红线**：
- 新 app **不得**被现有产品引用
- 华为 .so **只进新 app 的构建**，不进主线构建
- 主线 CI 不受影响

---

## 6. 落地路径（逐步可验证）

| 阶段 | 内容 | 风险 | 前置 |
|---|---|---|---|
| **P0** | ~~USB 实测~~ | ~~低~~ | ✅ **已完成**（`EXP-HVPORT-1 附录A`：UVC+HID，系统识别为摄像头，双目双节点） |
| **P1** | 新 app 骨架 + 4 库打包 + `System.load` 按序 + JNI 桥 | 中 | 无 |
| **P2** | **`IMUData`/`VrPosture` 结构体逆向**（第①层核心） | **高** | P1 |
| **P3** | 眼镜 IMU → `putImuData` 适配 → 拿到 3DoF 位姿 | 中 | P2 |
| **P4** | 渲染：`hvrInit(jobject)` + 交换链 → CV10 出画面 | 中 | ✅ **契约已解**（`EXP-HVPORT-2`）；仅余 JNI 胶水实测（工具链阻塞） |
| **P5** | **21 个畸变参数标定** | 高 | P4 |
| **P6** | 6DoF：USB 取帧 → `GetVR6DofInterface` → SLAM | 高 | ✅P0 已过（取帧成立）；**卡点=接口对象布局** |

**建议**：~~P0~~（✅已完成）→ **P1 → P2 → P3** 先走通"位姿"这条最干净的路。
**P4/P5（渲染）与 P6（6DoF）分别独立评估**——渲染的价值是"色差"，6DoF 的价值是"空间定位"。

---

## 7. 风险与未验证项（诚实清单）

| # | 风险 | 级别 | 状态 |
|---|---|---|---|
| R1 | ~~"6DoF 可从 USB 发现"未实测~~ | ~~决定性~~ | ✅ **已排除**（附录A 实测：标准 UVC，系统注册为摄像头） |
| R2 | `IMUData`/`VrPosture` 结构体布局未知 | 高 | 待逆向 |
| R3 | **21 个畸变参数需为 CV10 重标** | 高 | 未开始 |
| R4 | ~~`hvrInit` 是否强依赖 `libHVRSDKServerApp`/系统属性~~ | ~~高~~ | ✅ **已排除**（`EXP-HVPORT-2`：`DT_NEEDED` 仅 `libipcclient`+系统 GL 栈；`ImmApi::initial` 零调用者；渲染提交路径无 IPC） |
| R5 | 标定逐台（`vrglass.xml` 绑 SN `BBGYPD2119J00317`） | 中 | 未解 |
| R6 | 库为 Android 10 时代产物 + 老 `libstdc++` | 中 | 长期兼容性 |
| R7 | 法律/生态（闭源分发） | 中 | **用户已决策**：自用 + 私有 CI |
| R8 | 华为 runtime 仅 3 扩展（无 Vulkan） | 中 | 若用它做 OpenXR 则受限；**本方案不用它做 runtime** |

**未验证项汇总**（本方案所有标 ⚠️ 处）：
①USB 取帧 ②结构体布局 ~~③`hvrInit` 依赖~~（✅ `EXP-HVPORT-2` 已解） ④标定格式 ⑤畸变参数来源 ⑥LED 追踪参数
⑦`hvrInit` 动态实测（静态契约已定，胶水待工具链）

---

## 8. 待用户/PM 决策

1. **新 app 包名**（建议 `com.vrglass.glasstheater.hv`）
2. **P0 是否先做**（需用户插 6DoF kit）—— 决定 R1，进而决定第③层是否可行
3. **第②层（渲染）是否投入** —— 价值是"6阶+三通道色差"，成本是"标 21 参数"
4. **是否双 app 共存** 还是将来合并（本方案默认**独立共存**）
5. **`docs/10 §5.2` 红线更新**（PM 待落笔）

---

## 9. 与既有文档关系

| 文档 | 关系 |
|---|---|
| `DES-11` 统一架构 | **本方案复用其契约设计**（Source/Capability/Fusion/Presenter），但独立实现 |
| `EXP-HVPORT-1` 勘察报告 | 本方案的**事实基础**（含 PM 复核与自我更正） |
| `docs/11` 官方渲染链路逆向 | **本方案的调用契约说明书**（PM 已交叉验证符号命中） |
| `STATE.md` | 现状以它为准；本方案为目标态 |
