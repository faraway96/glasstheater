# DES-10：控制源与融合架构（多源 · 可融合 · 可定界）

> ## ⚠️ 本文已被 `DES-11_统一架构_设备总线与显示总线.md` 吸收合并（2026-10-14）
>
> **请以 DES-11 为准。** 合并原因：DES-10 与"显示总线"构想各自发明了
> `Source`/`Source<T>`/`PoseEstimate`/`Pose`+`Predictor` 等重名或近似抽象，
> 若不合并将复现 `STATE.md §7` 的病（同一知识多来源）。
>
> **DES-11 对本文的两处修正**：
> 1. §4.2"模式 A/B 两种消费模式" → 改为"**一个入口 + 单源退化路径**"
>    （原表述误导：暗示消费方要在两者间选择，而那正是要消灭的耦合）。
>    新增可验收判据：**从单源切到融合，消费方代码零改动**。
> 2. 补 §3.3 **延迟分层硬约束**：慢源（BLE 手柄）永不阻塞快源（IMU 旋转）。
>
> 本文保留作**设计演进记录**。

> 状态：**设计稿（PM 自撰，2026-10-14）**
> 定位：这是**目标架构的设计主张**，不是现状描述。凡与现状有关的断言都标了出处；
> 凡属设计主张的都标 **[主张]**。**现状以 `docs/STATE.md` 为准。**
>
> 缘起（用户原话）：「我有 6DoF 手柄也要加进去，**控制源可以是多方的，也可以是融合的**，
> 架构上要考虑，比如手柄可以是 3DoF/6DoF，手机，**可以融合眼镜的姿态定位**。」

---

## 0. 现有模型的问题（本设计要改的那一条）

现有实现把"控制源"建模为**互斥枚举**：

```java
POINTER_SRC = 0  // 3DoF 真柄指向
POINTER_SRC = 1  // 触摸板拖动
POINTER_SRC = 2  // 手机陀螺仪(PhoneGazeSource)
// DES-05 预留 3 = 6DoF（未实现，UI 占位）
```

出处：`VrController.java` `getPointerSrc()` / `GlassService.java:373-383` cmd `ctrltype`；
`DES-05_手柄架构与选择器设计.md` §T2「6DoF 只做占位不实现本体」。

**这个模型有三个结构性缺陷：**

| 缺陷 | 后果 |
|---|---|
| **互斥**（选一个） | 「手柄 + 眼镜融合」「手机 + 手柄融合」**表达不出来** |
| **枚举写死** | 每加一种源要改枚举 + 选择器 + 管线分支（6DoF 就这样被拖成"v2 另立项"） |
| **能力隐含** | 3DoF/6DoF 是类型标签，**系统不知道"这个源到底能提供什么"**，只能靠分支判断 |

**新模型 [主张]：控制源不是"你选哪一个"，而是"此刻有哪些能力可用，以及如何合成它们"。**

---

## 1. 第一原则：区分「观测」「能力」「合成」

这是整套设计的地基，三个概念必须分开：

| 概念 | 定义 | 例子 |
|---|---|---|
| **观测 Observation** | 某个源在某一刻给出的**原始量**，带时间戳与不确定度 | 手柄的 accel/mag 计数；眼镜的 gyro/accel/mag；手机的 ROTATION_VECTOR |
| **能力 Capability** | 一个源**声明**自己能提供什么，及其**上限与缺陷** | 「只有旋转，无平移」「有 accel 可估平移但会漂移」「有 6DoF，亚毫米」 |
| **合成 Fusion** | 把多个观测**按能力与置信度**组合成一个更完整的估计 | 眼镜旋转（准）+ 手机/手柄 6DoF 位置（准）→ 完整 6DoF 头姿 |

**关键推论 [主张]**：
> **能力声明是架构的一等公民。** 系统必须先知道"一个源能做什么、不能做什么"，
> 才能决定"哪些量可以融合、哪些只能回退"。
> 现有实现的病根正是**没有能力声明**——所以 3DoF 手柄被当 6DoF 用、
> 无角速度的 BLE 帧被误当陀螺（DEV-HANDLE-1 已退役该误解）。

---

## 2. 三层契约

```
┌──────────────────────────────────────────────────────────────┐
│ ① Session 业务层 —— 只表达意图                                  │
│   「我要一个指向」/「我要头姿」/「我要手的位置」                  │
│   不知道有几个源、谁在供数、怎么融合                              │
└───────────────────────────┬──────────────────────────────────┘
                            │  只依赖 PoseEstimate 契约
┌───────────────────────────▼──────────────────────────────────┐
│ ② Fusion 估计层 —— 唯一「合成」的地方                            │
│   · 维护 Capability 注册表（谁有什么能力）                       │
│   · 按能力选择/组合观测 → 产出 PoseEstimate                     │
│   · 显式暴露「哪些量是估的、哪些是实测的、置信度多少」              │
└───────────────────────────┬──────────────────────────────────┘
                            │  只依赖 Source 契约（观测 + 健康）
┌───────────────────────────▼──────────────────────────────────┐
│ ③ Source 设备层 —— 唯一硬件知情者                                │
│   3DoF真柄 | 6DoF真柄 | 手机 | 眼镜IMU | (未来:视觉/SLAM)         │
│   每个都只吐「Observation + Capability + Health」               │
└──────────────────────────────────────────────────────────────┘
```

**方向单向**。Source 不知道谁在融合；Session 不知道有几个源。

---

## 3. 契约定义

### 3.1 `Observation` —— 不可变观测

```java
record Observation<T>(
    T payload,           // 原始量
    long timestampNs,    // 采样时刻（源自己的时基，须先对齐）
    long seq,            // 序号，用于判丢帧
    float confidence     // 该观测的置信度 0..1（由源的 Health/质量给）
) {}
```

**继承现有正确实践**：`ImuReader` 已经走 `PoseSink`（不可变快照式推送），
`REV-01a P0-1` 的修法也是"局部快照 + volatile"。本设计把它**升级为契约**，
使得"跨线程读到可变字段"在结构上不可能（详见 §7 对 P0×3 的根治）。

### 3.2 `Capability` —— 能力声明（本设计的核心新增）

```java
record Capability(
    Set<Axis> provides,      // 能提供哪些量
    AxisMask accuracy,       // 每个量的精度等级
    Set<KnownLimitation> limits,  // 已知缺陷
    int maxRateHz,
    long nominalLatencyNs
) {}

enum Axis {
    ROTATION_3DOF,     // 三自由度旋转（yaw/pitch/roll）
    POSITION_3DOF,     // 三自由度平移（可能漂移）
    ORIENTATION_ABS,   // 绝对朝向（有磁/重力参考）
    POSITION_ABS,      // 绝对位置（有外部参考/6DoF）
    SCALAR_TRIGGER,    // 按键/扳机
    SCALAR_AXIS,       // 摇杆/触摸板
}

enum KnownLimitation {
    NO_ANGULAR_VELOCITY,   // ← 现有 BLE 手柄（ffb4 帧无角速度，实测确认）
    MAG_ONLY_HEADING,      // 仅磁航向可用，俯仰靠 accel（现有 3DoF 柄）
    DRIFT_OVER_TIME,       // ← accel 二次积分估平移（眼镜侧理论可做，必漂）
    NO_TRANSLATION,        // ← 眼镜 IMU 无位置
    HIGH_LATENCY_BLE,      // BLE 调度抖动（DEV-HANDLE-1 T2 已在 dt 上处理）
    SATURATING_ACCEL,      // ±1g 饱和（ffb4 accel 实测会饱和）
}
```

**这张表就是"问题定界"的第一工具**（§6 详述）：
一个源报什么能力，直接决定了"用它能做到什么、做不到什么"。
**"手柄定位不准"这类问题，先看 `limits` 是否已声明；声明过的就不是 bug，是事实。**

### 3.3 `Source` —— 统一形状

```java
interface Source {
    Capability capability();
    Observation<?> latest();
    void subscribe(Consumer<Observation<?>>);
    Health health();                      // OK / DEGRADED / LOST（显式）
    void start(); void stop();
}
```

**所有源同一模子**：3DoF 真柄、6DoF 真柄、手机、眼镜 IMU 全部实现它。
**加一个新源 = 实现一个接口 + 注册一行。不改枚举、不改选择器、不改管线。**

> 这直接解决现有"6DoF 被拖成 v2 另立项"的问题：6DoF 手柄在本设计里
> 只是**另一个 `Source` 实现**，不是一条新分支。

### 3.4 `PoseEstimate` —— 融合的输出（消费方唯一看到的东西）

```java
record PoseEstimate(
    Quat orientation,
    Vec3 position,          // 可能是 estimates 而非 measured
    long timestampNs,
    Provenance provenance   // ★ 关键：每个量的来源与可信度
) {}

record Provenance(
    Map<Axis, AxisStatus> status
) {}

enum AxisStatus {
    MEASURED,      // 实测：源直接给了
    FUSED,         // 融合：多源合成
    EXTRAPOLATED,  // 外推：预测出来的
    DEGRADED,      // 降级：只有部分源可用
    UNAVAILABLE    // 不可用：没有源能提供
}
```

**★ `Provenance` 是本设计最重要的输出。**

理由：今天"是延迟大还是内容错""是漂移还是码错了"混在一起，
因为系统对外只给一个姿态，**不告诉你这个姿态是怎么来的**。
有了 `Provenance`：

- `orientation = MEASURED`（眼镜 IMU 直给）→ 可信
- `position = EXTRAPOLATED`（外推）→ 长时不可信，预期漂移
- `position = UNAVAILABLE`（只有 3DoF 柄）→ **UI 应当早告知用户，而不是让他以为是 bug**

---

## 4. 融合模型：能力驱动的合成

### 4.1 融合不是"选一个"，而是"按能力拼装"

```
目标：完整 6DoF 头姿 {orientation, position}

可用源                      能力                     结果
────────────────────────────────────────────────────────────
眼镜 IMU                    ROTATION_3DOF +         orientation = MEASURED
                            NO_TRANSLATION           position    = UNAVAILABLE
                            
+ 手机（放桌面/背后）         ROTATION_3DOF           （无增益，仍是 3DoF）
                            
+ 6DoF 手柄（手持）           ROTATION + POSITION_ABS  orientation = FUSED（眼镜为主）
                                                     position    = FUSED（柄为参考）
                            
+ 眼镜 accel 二次积分         POSITION_3DOF            position    = EXTRAPOLATED
                            + DRIFT_OVER_TIME          （短期可用，必漂）
                            
+ 6DoF 柄校正积分             POSITION_ABS             position    = FUSED（漂移被约束）
```

**规则 [主张]**：
1. **按能力选源，不按类型选源**。有 `POSITION_ABS` 的优先于只有 `POSITION_3DOF` 的。
2. **绝对量约束相对量**。`POSITION_ABS`（6DoF 柄）负责**约束** `POSITION_3DOF`（accel 积分）的漂移。
3. **精度等级决定权重**，不写死"哪个赢"。
4. **任一源失效 → 降级而非失败**，且降级在 `Provenance` 里显式可见。

### 4.2 两种消费模式（对应用户的"可以是多方的，也可以是融合的"）

```
模式 A：单源直通（"多方的"）
  Session 指定 sourceId → 该源观测直出（低延迟、无融合开销）
  用途：手柄测试页、诊断、需要确定性时

模式 B：融合估计（"融合的"）
  Session 要「头姿」→ Fusion 层按能力拼装
  用途：产品主体验、3DoF 抖动改善、6DoF 定位
```

**两者是消费方式，不是两套架构**——同一个 `Source` 集合，两种 `PoseEstimate` 产出策略。

### 4.3 ★ Tracker 与 HMD 的坐标系必须显式（回应你早先的提案）

用户早先提的 `HandleProfile`（手柄到头显的变换、"worldFromHead ≠ worldFromHandle"）
**在第一版核对时被判定"前提错"**：全仓 `grep handleToHead|worldFromHead|worldFromHandle`
= **0 命中**，即**这些变换根本不存在**，不是"隐含在代码里"。

**本设计采纳其合理内核 [主张]**：显式建模
```java
record Frame(         // 一个坐标系
    String id,        // "head" / "handle-L" / "world" / "phone"
    Transform toWorld // 或 toParent + 树
) {}
```
**并强制**：跨源融合前，双方必须能追溯到同一 `world`。
**理由**：融合两个不同参考系的姿态，若坐标系未显式对齐，
症状表现为"手柄指向偏了 X 度"——**无法与'传感器本身不准'区分**。
显式化后，两者可分（§6 定界表）。

---

## 5. 时间：融合的第一性问题

多源融合的失败，绝大部分**不是数学问题，是时间问题**。

```
手柄观测 t_h ──BLE 抖动──→ 到达 t_h'
眼镜观测 t_g ──USB──→ 到达 t_g'
        两者到达时刻差可能 >> 采样间隔
```

**要求 [主张]**：
1. 每个 `Observation` 携带**采样时刻**（已有：`Ffb4FrameParser` T2 已改用帧计数 dt，
   `ImuReader` 已用帧时间戳——**这一点现状是对的，本设计继承**）。
2. **时基对齐**是 Source 层的责任，不是 Fusion 层的。
3. `PoseEstimate.timestampNs` 是**估计所对应的时刻**，不是产出时刻。
4. 预测/外推**只有一个实现**（今天预测参数散落、无从验证，见 §6 定界表）。

---

## 6. 问题定界表（这是本设计最实用的产出）

**症状 → 唯一可疑层。** 因为每层职责单一、每层有显式健康与来源。

| 症状 | 首先查 | 然后查 | **可以排除** |
|---|---|---|---|
| 画面不跟随 | `Source.health()` | `Observation.timestampNs` 差 | 融合算法、渲染 |
| 抖动 | 各源 `timestampNs` 对齐 | `KnownLimitation.HIGH_LATENCY_BLE` | 几何、面板 |
| 手柄指向偏 | `Frame` 坐标系对齐 | `Capability.accuracy` | 融合权重 |
| 手柄漂移 | `Provenance` 是否 `EXTRAPOLATED` | `DRIFT_OVER_TIME` 声明 | 代码 bug（是物理事实） |
| 6DoF 变 3DoF | `Capability.provides` 是否含 `POSITION_ABS` | 源是否 LOST | 融合逻辑 |
| 手机源无响应 | `Source.health()` | 权限/传感器可用性 | 手柄链路 |
| 融合后比单源差 | `Provenance` 权重 | 精度等级配置 | 底层源质量 |
| 延迟 | `timestampNs` → 产出时刻 差 | `nominalLatencyNs` | 画面正确性 |
| 换设备就错 | `Capability` 声明 | `Frame` 定义 | 其余全部 |

**机制**：`Capability`（能力）+ `Provenance`（来源）+ `Health`（健康）三者叠加，
使**每个症状必然落在唯一一层**。

---

## 7. 它顺带根治的现有缺陷

| 现有缺陷 | 本设计为何能根治 |
|---|---|
| **REV-01a P0×3**（跨线程读无 volatile 字段：`mXrBridge`/`mDeskPres`/`mIdle`） | `Observation` 不可变 + `Source` 契约化 → 消费者**结构上无法**读到生产者的可变字段。这是把现有"局部快照"修法**升级为不可能违反的约束** |
| **DES-05 6DoF 被拖成 v2** | 6DoF = 另一个 `Source` 实现，非新分支 |
| **3DoF 当 6DoF 用**（DEV-HANDLE-1 退役的"假陀螺"误解） | `Capability.limits` 显式声明 `NO_ANGULAR_VELOCITY` |
| **手柄"连不上"难定位**（F5：`VrController` 零日志） | `Health` 是显式状态：`LOST` 与"从未启动"可分 |
| **预测参数拍脑袋**（`missed frame by X ms` 持续刷） | `Predictor` 是纯函数（无 IO/无线程）→ 可单测、可 A/B |

---

## 8. 它**不能**解决的（诚实天花板）

架构不能创造硬件没有的信息：

1. **BLE 3DoF 柄无角速度**（`ffb4` 帧实测无 gyro 字段）→ 指向精度有**物理上限**。
   架构能做的是**声明它**，不是消除它。
2. **眼镜 IMU 无位置传感器**。accel 二次积分**必然漂移**，
   短时可估、长时不可用。**必须**有 `POSITION_ABS` 源（6DoF 柄/SLAM）才能约束。
3. **3DoF 头显无平移视差** → 巨幕只能靠虚拟距离模拟，非真 6DoF。
4. **BLE 调度抖动**是系统性的（DEV-HANDLE-1 T2 已用帧计数 dt 缓解），
   但**端到端延迟下限受 BLE 连接间隔约束**，不在我方可控面。

**这些必须写进 `Capability.limits` 并在 UI 体现**，否则会被反复误当 bug 排查。

---

## 9. 落地路径（渐进，不重写）

| 阶段 | 内容 | 换到什么 | 风险 |
|---|---|---|---|
| **1** | `Observation` + `Source` 契约（先包住现有 4 个源，行为不变） | 统一形状；P0×3 结构免疫 | 低（纯包壳） |
| **2** | `Capability` 声明（先给现有源填表，**不改行为**） | 问题定界能力立即可用；UI 可早告知 | 极低（纯数据） |
| **3** | `PoseEstimate` + `Provenance`（先做"单源直通"模式 A） | 消费方能看到"量从哪来、可不可信" | 低 |
| **4** | `Frame` 坐标系显式化 | "指向偏"可分因 | 中（需对齐现有轴系） |
| **5** | Fusion（模式 B）：先"绝对量约束相对量"一条规则 | 3DoF 抖动改善 / 6DoF 融合 | 中 |
| **6** | 接入 6DoF 真柄（`libVR6Dof`，`docs/00 §0-5` 提及生态已有） | 真 6DoF | 中（需 SDK + 实测） |

**顺序理由**：1→3 是"加契约、不改行为"，风险最低且**立刻**获得定界能力；
4→6 才动行为，且**必须先有 6DoF 硬件在场**才能验证。

---

## 10. 与既有设计的关系

| 既有 | 关系 |
|---|---|
| `DES-05`（手柄架构定稿） | **本设计是它的演进**：DES-05 的"改 Listener 提供方不改管线"内核被保留并收紧为 `Source` 契约；其"四类型互斥"模型被 §0 所述的新模型取代 |
| 用户早先提的 `HandleProfile` | **采纳其内核**（显式坐标系 `Frame`），但**纠正其前提**（那些矩阵现状不存在，非"隐含"） |
| `DES-PRED`（预测对齐） | 本设计 §5 为其提供契约基础：预测是 `AxisStatus.EXTRAPOLATED` 的一种 |
| `DEV-HANDLE-1`（dt 唯一时间源） | 本设计 §5 继承其成果（时间戳随数据走），不推翻 |
| `docs/STATE.md` | **现状以 STATE.md 为准**；本设计是目标态主张 |

---

## 11. 待用户/PM 决策

1. **6DoF 手柄来源**：`libVR6Dof` SDK 是否可得？（决定阶段 6 可行性）
2. **手机作为控制源的定位**：是"独立源"（模式 A）还是"融合输入"（模式 B）？
   还是两者都要？（影响 §4.2）
3. **是否要视觉/SLAM 作为 `POSITION_ABS`**？还是只依赖 6DoF 手柄？
4. **融合失败时的产品行为**：降级（用 3DoF 继续）还是提示（"当前无 6DoF"）？
   （对应 `VD3 提示不代操作` 原则的延伸）
5. **本设计是否立项**，以及从哪个阶段开始（建议阶段 1-2）。
