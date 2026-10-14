# DES-11：GlassTheater 统一架构 —— 设备总线 + 显示总线

> **状态**：设计稿（PM 自撰，2026-10-14）· **本文是架构主稿**
> **定位**：目标态设计主张。凡属设计主张标 **[主张]**；凡涉及现状的断言均附代码出处。
> **现状以 `docs/STATE.md` 为准；历史决策以 `docs/pm/design/` 各稿为准。**
>
> **本文合并并取代**：
> - `DES-05`（手柄架构）的"四类型互斥"模型
> - `DES-10`（控制源与融合架构）
> - 2026-10-14 会话中提出的"显示总线/Display Fabric"构想（当时未落盘）
>
> **合并理由**：两份稿子各自发明了 `Source` / `Source<T>` / `Pose`+`Predictor` / `PoseEstimate`
> 等重名或近似抽象。若不合并，将**亲手复现** `STATE.md §7` 诊断出的病
> ——「同一份知识有多个不一致来源」（该病当前实例：monado 三处显示查询问手机屏而非 CV10）。

---

## 0. 第一原则

这个系统里有**三个稀缺资源**，每一个都必须**单点化**：

| 稀缺资源 | 为什么稀缺 | 单点 |
|---|---|---|
| **屏幕** | 独占，被抢就没有 | `Presenter` + `Lease` |
| **姿态真相** | 多源可给，谁说了算会分裂 | `Fusion` |
| **硬件事实** | 静态，多个副本必然不一致 | `HardwareProfile` |

**现有架构的病根**：第一个**从未被设计**（"谁先抢到归谁"），第二个**不存在**
（消费方各自解读源，`GlassService` 14 处 `getPointerSrc() == N` 分支），
第三个**有四个副本**（`VrGlRenderer.rL/rR`、`LensWarp.k0..k3`、`cv10_hmd.c` 的宏+旋钮、
`MonadoView.getDisplayRefreshRate()`）。

> **一句话：不是 bug 多，是这三个"单点"不存在。**

---

## 1. 分层总图

```
┌────────────────────────────────────────────────────────────────────┐
│ ① Session 业务层 —— 只表达意图，不知道硬件                           │
│    2D 待机 / 3D 桌面 / 视频巨幕 / OpenXR 宿主                        │
│    说：「我要上屏」+「我要某个量」（如 HEAD_AIM / HEAD_POSE / HAND_RAY）│
│    不说：「用哪个源」「哪条渲染路」                                    │
└───────────────────────────┬────────────────────────────────────────┘
                            │  只依赖 Producer / PoseEstimate 契约
┌───────────────────────────▼────────────────────────────────────────┐
│ ② Services 服务层 —— 两个单点                                        │
│   ┌──────────────────────┐   ┌──────────────────────┐              │
│   │ Presenter 呈现        │   │ Fusion 估计           │              │
│   │ · 唯一持有屏幕 Surface │   │ · 唯一合成姿态          │              │
│   │ · 唯一声明帧率意图      │   │ · 能力驱动选源          │              │
│   │ · 唯一实现几何/畸变     │   │ · 产出 Provenance      │              │
│   │ · Lease 仲裁           │   │ · 单源时退化直通        │              │
│   └──────────────────────┘   └──────────────────────┘              │
│   互不知道：Presenter 不知姿态从哪来；Fusion 不知屏幕是谁的            │
└───────────────────────────┬────────────────────────────────────────┘
                            │  只依赖 Source 契约（观测 + 能力 + 健康）
┌───────────────────────────▼────────────────────────────────────────┐
│ ③ Device Fabric 设备层 —— 唯一硬件知情者                             │
│   HardwareProfile（静态事实，只读一份）                                │
│   Sources：3DoF 真柄 | 6DoF 真柄 | 手机 | 眼镜 IMU |（未来:视觉）      │
│   对外只吐「观测 + 能力 + 健康」，绝不暴露硬件细节                      │
└────────────────────────────────────────────────────────────────────┘
```

**方向严格单向**（每层只依赖下一层）。这条铁律本身就是定界工具：
**任何症状按层三分，不需要同时怀疑三层。**

---

## 2. 契约全集（去重后）

### 2.1 `HardwareProfile` —— 硬件事实的唯一副本（静态、只读、零行为）

```java
record HardwareProfile(
    Panel    panel,     // 分辨率 / 刷新率 / 两半区安装角(±90°) / 物理偏移
    Optics   optics,    // 单眼半FOV / 瞳距 / 屏距 / 垂直光心
    Distort  distort,   // 畸变系数 / 色散系数（出厂值）
    TrackerSpec headImu,// 头IMU：速率 / 自由度 / 噪声
    TrackerSpec hand    // 手柄：速率 / 自由度 / 能力上限
) {}
```
**纯数据** → 可 diff、可版本化、可单测、**只有一个地方要看**。
**消费者**：`Presenter`（几何/畸变）、`Fusion`（能力上限）、**上报路径**（修今日"上报手机屏刷新率"）。

### 2.2 `Observation<T>` —— 不可变观测

```java
record Observation<T>(
    T    payload,
    long timestampNs,   // 采样时刻（源自己的时基）
    long seq,           // 序号，判丢帧
    float confidence    // 0..1
) {}
```
**不可变**是关键：消费者**结构上无法**读到生产者的可变字段 → 根治 `REV-01a P0×3`。

### 2.3 `Capability` —— 能力声明（架构一等公民）

```java
record Capability(
    Set<Axis>             provides,   // 能提供哪些量
    Map<Axis, Accuracy>   accuracy,   // 每个量的精度等级
    Set<Limitation>       limits,     // ★ 已知缺陷（必须诚实声明）
    int  maxRateHz,
    long nominalLatencyNs
) {}

enum Axis { ROTATION_3DOF, POSITION_3DOF, ORIENTATION_ABS, POSITION_ABS,
            SCALAR_TRIGGER, SCALAR_AXIS }

enum Limitation {
    NO_ANGULAR_VELOCITY,  // ← 现 BLE 柄（ffb4 帧实测无 gyro）
    MAG_ONLY_HEADING,     // ← 现 3DoF 柄：仅磁航向，俯仰靠 accel
    DRIFT_OVER_TIME,      // ← accel 二次积分估平移，必漂
    NO_TRANSLATION,       // ← 眼镜 IMU 无位置
    HIGH_LATENCY_BLE,
    SATURATING_ACCEL      // ← ffb4 accel ±1g 会饱和（实测）
}
```
**这是"问题定界"的第一工具**：源报什么能力 → 直接决定"用它能做什么、做不到什么"。
**声明过的缺陷不是 bug，是事实**（`UI` 应早告知，而非让用户误当故障）。

### 2.4 `Source` —— 统一形状

```java
interface Source {
    Capability capability();
    Observation<?> latest();
    void subscribe(Consumer<Observation<?>>);
    Health health();              // OK | DEGRADED | LOST（显式）
    void start(); void stop();
}
```
**加一个新源 = 实现接口 + 注册一行。不改枚举、不改选择器、不改管线。**
→ 解决现有"6DoF 被拖成 v2 另立项"（它只是另一个实现）。

### 2.5 `Frame` —— 坐标系显式化

```java
record Frame(String id, Transform toWorld) {}   // "head"/"handle-L"/"world"/"phone"
```
**硬约束**：跨源融合前，双方必须能追溯到同一 `world`。
**理由**：融合两个不同参考系的姿态，若未对齐，症状是"指向偏了 X 度"——
**无法与"传感器本身不准"区分**。显式化后两者可分（§5 定界表）。

> 注：用户早先提案的 `handleToHead`/`worldFromHead` 三矩阵，经核实
> `grep` = **0 命中**（现状不存在，非"隐含"）。本文采纳其**内核**（显式坐标系），
> 纠正其**前提**。

### 2.6 `PoseEstimate` —— 融合/直通唯一输出

```java
record PoseEstimate(
    Quat  orientation,
    Vec3  position,
    long  timestampNs,       // 估计所对应的时刻（非产出时刻）
    Provenance provenance    // ★ 核心
) {}

record Provenance(Map<Axis, AxisStatus> status) {}

enum AxisStatus { MEASURED, FUSED, EXTRAPOLATED, DEGRADED, UNAVAILABLE }
```
**`Provenance` 是本设计最重要的输出。**
今天"是延迟大还是内容错""是漂移还是码错"混为一谈，因为系统只给一个姿态、
**不告诉它怎么来的**。有了它：
`position = UNAVAILABLE`（只有 3DoF 柄）→ UI 应早告知；
`position = EXTRAPOLATED`（accel 积分）→ 长时不可信，预期漂移。

**`Predictor` 不再是独立契约** —— 预测是 `AxisStatus.EXTRAPOLATED` 的一种，
由 `Fusion` 内部实现（**必须唯一实现**，见 §3.3）。

### 2.7 `Producer` —— 什么都能上屏

```java
interface Producer {
    void onFrame(Lease lease, EyeOutput out);   // 交出左右眼纹理
}
```
自渲染（2D/3D/视频）与 **OpenXR 合成器**都只是它的实现。
→ **两条路合流**：同一 `Presenter`、同一几何实现。
**C5（左右眼不对称）在结构上不可能只错一边。**

### 2.8 `Presenter` + `Lease` —— 屏幕唯一所有者

```java
interface Presenter {
    Lease acquire(SessionId s, Intent intent);  // 申请上屏权
    void  declareFrameRate(float hz);           // ★ 唯一一张帧率票
    void  present(EyeOutput out);
}

// 所有权状态机（显式、单写者、可观测）
IDLE ──request(session)──→ GRANTED(session) ──release──→ IDLE
  ↑                              │
  └──────── preempt ─────────────┘   （仅经显式交接，非"谁先抢到"）
```
**这修掉 F1/F2/F3 的根**：Monado 不再建 overlay → 无 `hideNonSystemOverlayWindows` 问题；
无第二个窗口 → 无"被盖住"；只有一张票 → 无抢屏。
**"现在谁占了屏？"永远可回答**（今天要靠 `dumpsys` 逐层数 z 序）。

### 2.9 `Link` —— 跨进程传输（从属契约）

定长帧、单向、版本号、健康度。**仅在需要跨进程时才用。**
**进程边界按"崩溃隔离需求"划，不按功能划**（§3.5）。

---

## 3. 六条硬约束（本设计的可验收部分）

### 3.1 ★ 消费方只声明"要什么量"，不声明"用哪个源"

```
消费方：pose = fusion.estimate(HEAD_AIM)     ← 永远这一行
        ↓
Fusion 内部：有 1 个源可提供 → 退化为直通（零融合开销）
             有多个源可提供 → 按能力/精度/时间融合
消费方永远不知道是哪一种。
```

### 3.2 ★ 单源是融合的退化情形，且必须零开销

- **单源、直通** = 只有一个输入的融合 → **不得引入额外延迟/分配**
- **融合** = 同一条链的另一个配置

> **验收判据（必须可测）**：
> **从"单源"切到"融合"（或新增一个源），消费方代码零改动。**
> **若必须改消费方 → 契约被违反。**
>
> **反向证据（2026-10-14 精确统计）**：全仓 **21 处** `getPointerSrc() == N` 比较分支
> —— `GlassService` 12 / `MainActivity` 3 / `ControllerTestActivity` 2 / `VdSession` 2 /
> `TestPadView` 1 / `Ffb4FrameParser` 1。
> 这 21 处就是"**消费方必须知道源**"的代价，**正是本设计要消灭的对象**
> （消灭方式：消费方改为只声明"要什么量"，源的选择与融合收进 `Fusion`）。

### 3.3 ★ 延迟分层：慢源永远不阻塞快源

`DES-PRED` 实测预算：**运动到光子全程 18~22ms**，而当前预测值仅 **8ms**。

```
快层（每帧必须可用，永不等待）：头旋转   ← 仅 IMU（USB，采样年龄 5~10ms）
慢层（异步注入，迟到不阻塞出帧）：位置校正 ← 6DoF 柄(BLE) / accel 积分
```

> **规则**：**融合是"慢源修正快源"，不是"等所有源齐了再算"。**
> 头姿的旋转**永远**只依赖 IMU；手柄位置只能**约束/校正慢变量**（位置漂移），
> **不得**让姿态主路径等待 BLE。
>
> **理由**：BLE 是**抖动**（不只是延迟），抖动比延迟更伤 VR（不均匀顿挫）。
> 20ms 预算里等一次 BLE 抖动就可能超。
>
> ⚠️ **诚实标注**：BLE 手柄的**实测延迟我们尚无数据**。
> 「是否真的会超预算」必须靠 `DEV-PERF-1` 实测，**不得先验假定**。

### 3.4 ★ 显示知识单源，含**上报路径**

今日实锤（`MonadoView.java`）：monado 三处显示查询**全用 `wm.getDefaultDisplay()`（手机主屏）**：
```
:140 getRealMetrics      → 面板尺寸/dpi 上报
:156 getRefreshRate      → xrGetDisplayRefreshRate 上报给 XR 客户端  ★
:211 getSupportedModes   → 支持的刷新率列表上报
```
我方 CV10 patch 只改了**渲染目标**与**窗口模式偏好**（p3e 是唯一用 `dm.getDisplay(id)` 的）。
→ **上报路径仍在问手机屏**（`refresh_rate_mode=1` 时把 60Hz 报给客户端，而非眼镜 90Hz）。

**约束**：`HardwareProfile` 是唯一权威，**渲染路径与上报路径都从它取**。
（这也是 `[主张]` 收敛点的**修正**：先前只提渲染路径，漏了上报路径。）

### 3.5 ★ 进程边界按崩溃隔离划

```
主应用进程（最不该崩）：Presenter（屏幕所有者）+ Session + Fusion
另一进程（可能崩）：OpenXR 合成器 / 第三方 XR 客户端
两者之间：只传 Buffer（AHardwareBuffer + fence），不传屏幕所有权
```
**收益**：崩溃隔离保留，且**屏幕所有权仍单点**。
→ 用户问的"一个应用还是两个应用"在本设计下**变为正交问题**：
**包怎么分不影响正确性。**

### 3.6 ★ 不可变快照 + 显式健康

消费者只读 `Observation`（不可变）；健康是**显式状态**（`OK/DEGRADED/LOST`），
不是"靠猜"（今天要判"IMU 是否没数据"得看 `sentHead=0` 再反推）。
→ 根治 `REV-01a P0×3` 与 `P0-3`（`stopTheaterImu` 门控恒真 → 共享 IMU 永不停）。

---

## 4. ⭐ 平台原生通路（决定性发现，2026-10-14 核实）

**"壳持有 Surface、Monado 接收"不需要新造机制——Khronos 标准通路今天就是活的。**

```java
// IMonado.aidl（上游自带）
interface IMonado {
    void connect(in ParcelFileDescriptor pfd);
    void passAppSurface(in Surface surface);      // ★ 交给 runtime 合成器
    boolean canDrawOverOtherApps();
}
```

调用链（上游原生）：
```
Client.java:176   monado.passAppSurface(surface)
   → IMonado.Stub（跨进程 AIDL）
   → MonadoImpl.passAppSurface(:74) → nativeAppSurface
   → service_target.cpp:228  android_globals_store_window(nativeWindow)
   → comp_window_android.c 使用该 window
```

**而壳侧今天已经 bind 到这个 service**：`XrServiceBinder.java:27`
`SERVICE_CLS = "org.freedesktop.monado.ipc.MonadoService"`。

**触发条件**（`Client.java:168`）：
```java
if (!monado.canDrawOverOtherApps() && activity != null) { ...passAppSurface(surface); }
```
即：**只有 runtime 没有 SAW 权限时才走外部 Surface**；有权限则自建 overlay。
我方现状 = `overlay=granted` → 走 overlay；且 **p3d patch 又主动加了一条**：
```c
// "CV10 display %d present: ignoring client-cached surface, self-building comp window"
```
→ **正规通路被主动关掉，改为抢屏**。这正是 F1/F2/F3 的机制来源。

> **结论 [主张]**：把这条通路**反转为首选**（而非"无 SAW 时的降级"），
> 即可**不新增任何机制**地实现"壳持有 Surface + Monado 接收"。
> **这是本设计成本最低、收益最高的一步。**

---

## 5. 问题定界表（最实用的产出）

**症状 → 唯一可疑层。** 机制：`Capability` + `Provenance` + `Health` + `Lease` 四者叠加。

| 症状 | 首先查 | 然后查 | **可以排除** |
|---|---|---|---|
| 画面不跟随 | `Source.health()` | `Observation.timestampNs` 差 | 融合、渲染 |
| 抖动 | 各源 `timestampNs` 对齐 | `Limitation.HIGH_LATENCY_BLE` | 几何、面板 |
| 延迟大 | `timestampNs` → 产出时刻差 | `nominalLatencyNs` | 画面正确性 |
| 手柄指向偏 | `Frame` 坐标系对齐 | `Capability.accuracy` | 融合权重 |
| 手柄漂移 | `Provenance` 是否 `EXTRAPOLATED` | `DRIFT_OVER_TIME` 声明 | **代码 bug（物理事实）** |
| 6DoF 变 3DoF | `Capability.provides` 有无 `POSITION_ABS` | 源是否 `LOST` | 融合逻辑 |
| 融合后比单源差 | `Provenance` 权重 | 精度等级配置 | 底层源质量 |
| 画面方向/左右眼不对 | **只有** `HardwareProfile.panel` | — | 渲染、预测、传输 |
| 谁占了屏 | `Lease` 状态机 | — | 不用数 z 序 |
| 帧率低 | `Presenter` 帧率意图 + 平台 | — | 不用怀疑三方 |
| 切会话黑屏/闪 | `Lease` 交接时序 | — | 不用翻渲染代码 |
| 换台眼镜就崩 | `HardwareProfile`（只此一处要改） | — | 其余零改动 |

---

## 6. 诚实天花板（架构不能创造硬件没有的信息）

1. **BLE 3DoF 柄无角速度**（`ffb4` 帧实测无 gyro）→ 指向精度有**物理上限**。
   架构能做的是**声明它**（`Limitation.NO_ANGULAR_VELOCITY`），不是消除它。
2. **眼镜 IMU 无位置传感器**。accel 二次积分**必然漂移**（虽有 accel/gyro/mag 三轴，
   见 `ImuReader:25`），短时可估、长时不可用。**必须**有 `POSITION_ABS` 源约束。
3. **3DoF 头显无平移视差** → 巨幕只能靠虚拟距离模拟，非真 6DoF。
4. **BLE 调度抖动**是系统性的（`DEV-HANDLE-1 T2` 已用帧计数 dt 缓解），
   但端到端延迟下限受连接间隔约束，**不在我方可控面**。
5. **平台策略可干扰**（如折叠模块 FoldSwitcher 影响 SF 节拍源）。
   架构降低暴露面（单点声明意图 + 唯一所有者），但**不能消灭**第三方模块副作用。

**这些必须写进 `Capability.limits` 并在 UI 体现**，否则会被反复误当 bug 排查。

---

## 7. 落地路径（渐进，不重写）

| 阶段 | 内容 | 换到什么 | 风险 | 前置 |
|---|---|---|---|---|
| **1** | **反转 `passAppSurface` 为首选**：壳持有 Surface，Monado 接收（§4 原生通路，删 p3d 的 ignore 分支） | **F1/F2/F3 一次性消掉** | 中 | 无（可立即做） |
| **2** | `Presenter.declareFrameRate(90)` 单点声明帧率意图 | 帧率问题变成**一个**可证伪变量 | 极低 | 无 |
| **3** | `Observation` + `Source` 契约（包住现有 4 源，行为不变） | 统一形状；`P0×3`/`P0-3` 结构免疫 | 低 | 无 |
| **4** | `Capability` 声明（给现有源填表，**不改行为**） | **定界能力立即可用**；UI 可早告知 | 极低（纯数据） | 无 |
| **5** | `PoseEstimate` + `Provenance`（**先做单源直通**） | 消费方可看"量从哪来、可不可信" | 低 | 3,4 |
| **6** | `Frame` 坐标系显式化 | "指向偏"可分因 | 中 | 5 |
| **7** | `Presenter`/`Producer`/`Lease` 成型，两条路合流 | 几何分叉、抢屏、变更影响面 | 中大 | 1,2 |
| **8** | `HardwareProfile` 单源化（**含上报路径**） | 显示知识多来源 | 中 | 7 |
| **9** | **建可信测量**（`DEV-PERF-1`） | 后续每一步才可验证 | 低 | **必须在 10 前** |
| **10** | Fusion（模式 B）：先"绝对量约束相对量"一条规则 | 3DoF 抖动改善 | 中 | 4,5,9 |
| **11** | 接 6DoF 真柄（`libVR6Dof`） | 真 6DoF | 中 | **需硬件在场** |

**顺序理由**：
- 1→2 与设备层**完全无关**，可**立即做**，且直接消 P0。
- 3→5 是"加契约、不改行为"，风险最低、**立刻**获得定界能力。
- **9 必须在 10 前**：融合前必须知道 BLE 实测延迟，否则 §3.3 的"分层"是拍脑袋。
- 11 需 **6DoF 硬件在场**才能验证。

---

## 8. 与既有设计/文档的关系

| 既有 | 关系 |
|---|---|
| **`DES-10`**（控制源与融合） | **已被本文吸收合并**。本文修正了它两处：①"模式 A/B 两种消费模式"→ §3.1/3.2 的"一个入口 + 退化路径"（原表述误导，暗示消费方要选）②补 §3.3 延迟分层硬约束 |
| **`DES-05`**（手柄架构） | 本文**取代**其"四类型互斥"模型；保留其"改 Listener 提供方不改管线"内核并收紧为 `Source` 契约 |
| `DES-PRED`（预测对齐） | §3.3 为其提供契约基础；`Predictor` 并入 `Fusion`（`AxisStatus.EXTRAPOLATED`） |
| `DES-07`（OpenXR 集成） | 其"双包拓扑/四进程/零空档序"仍有效；本文 §3.5 把"进程边界"从按功能划改为**按崩溃隔离划** |
| `DEV-HANDLE-1`（dt 唯一时间源） | §2.2 继承其成果（时间戳随数据走），不推翻 |
| `STATE.md` | **现状以 STATE.md 为准**；本文为目标态主张 |

---

## 9. 待决策（用户/PM）

1. **6DoF 手柄来源**：`libVR6Dof` SDK 是否可得？（决定阶段 11 可行性）
2. **手机作为控制源**：独立源 / 融合输入 / 两者都要？
3. **是否上视觉/SLAM** 作为 `POSITION_ABS`？还是只靠 6DoF 手柄？
4. **融合失败的产品行为**：降级继续（用 3DoF）还是提示（"当前无 6DoF"）？
   （`VD3 提示不代操作` 原则的延伸）
5. **是否立项**，从哪个阶段开始（建议 **1+2 立即做**，3-5 紧随）。
