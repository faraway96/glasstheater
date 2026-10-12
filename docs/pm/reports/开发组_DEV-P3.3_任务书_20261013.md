# DEV-P3.3 任务书 · XR 冷启动 IMU 自洽（C1）+ 立体几何口径校正（C5）

- **下达**：PM，2026-10-13 01:50
- **执行**：开发组（单 agent 串行，遵守"同一时刻仅一个开发 agent 存活"铁律）
- **背景报告**：`docs/pm/reports/验证组_XR-VERIFY2_CV10显示接管首验_20261013.md`（§四 C1 / §十 C5）
- **合并理由**：C1 在壳侧（Java）、C5 在 runtime 侧（C/patch），**互不冲突但同属一次 CI 构建验证**，合并为一个任务书、一次 CI run、一次插镜复验，省一轮烧包。
- **高危区纪律**：C5 触及 `cv10_hmd.c`（显示/光学高危区）→ 走"高危区四条款"（回退旋钮 + 实机验收 + 无裸奔 + 报告留痕），不豁免。

---

## 一、缺陷清单

| 编号 | 级别 | 位置 | 一句话 |
|---|---|---|---|
| **C1** | P0 | 壳 `GlassService.xrEnter()`（Java，`app/src/com/vrglass/glasstheater/GlassService.java:2091-2143`） | XR 会话冷启动时**不启动 IMU** → `sentHead=0` → 12s 看门狗收线 |
| **C5** | P0 | runtime `cv10_hmd.c`（`xr/patch/monado-glasstheater-p3b.patch`） | Cardboard 几何**口径错配** → 左右眼渲染不对称 |

---

## 二、C1 施工细则（壳侧 Java）

### 2.1 根因（已确证，勿重复排查）

- `sentHead++` 唯一链：`ImuReader 输出 → mSharedImuSink.onPose()`（GlassService:329-343）→ `mXrBridge.onHeadPose()`（XrBridgeSender:74, sentHead++:89）。
- `xrEnter()`（:2091-2143）只做：前置校验 → 桥 arm → binder bind → `XR_PREPARE` → 8s 超时 + 3s 探活。
- **全程无 `startDeskImu()` / `startTheaterImu()` / `imuon` 任何调用** → 冷启动 XR 时 `mImu==null` → `mSharedImuSink.onPose` 从不回调 → `sentHead` 恒 0。
- P3.2 件 2 的 `imuStopAllowed()`（:2691）**只堵"误停"，未堵"未启动"** = 镜像缺口。
- 方案 B（先 `desk3d` 再 `XR_ENTER`）已零改动证明：IMU 一起来头帧即通（`sentHead` 0→11155→200049 持续增长，看门狗不触发）。

### 2.2 修复要求

1. **在 XR_READY 收敛点确保共享 IMU 已启动**（幂等）。
   - 推荐新增私有方法 `ensureSharedImu()`，作为语义收口（不直接裸调 `startDeskImu()`——后者名字/日志是"桌面"语义，且其内部日志会误导归因）。
   - `ensureSharedImu()` 实现**直接复用 `startDeskImu()` 的成熟逻辑**（含 `GlassUsbGranter.ensure` USB 授权引导 + `notifyImuPermissionNeeded` 通知 + `scheduleImuHeal()` 自愈），仅调整日志文案为"XR/共享 IMU 已启动"。
   - **幂等性依赖 `mImu != null` 早退**（`startDeskImu` 已有此守卫）——重复调用不得重复启动。
   - **无镜替身模式**：`d == null` 时静默返回（保持"无镜 = display0 回退 + 视角固定"行为，不得因无镜而拒绝 XR 进入）。
2. **调用时机**：在 `XR_READY` 收敛点（`onServiceReady()` → `sendCmd(..., "xrready")` 分支，或 `xrTeardown` 的对称位置）调用 `ensureSharedImu()`。**必须晚于桥 arm、早于/等同时于头帧开始供给**。
   - 建议落点：`cmd xrready` 分支内（`mXrActive=true` 置位处附近），与 `imuStopAllowed` 的 XR 消费者语义对称。
3. **与既有生命周期的互斥审查**（必须论证，写入报告）：
   - XR 会话期 `mXrActive=true` → `imuStopAllowed(..., true)==false` → `stopDeskImu()` 不会误停 IMU（P3.2 件 2 已保证）。
   - XR 退出（`xrTeardown`）后：IMU 是否应停？**建议保持"谁用谁管"**——若退出后无桌面/巨幕消费者，允许停（`imuStopAllowed` 自然放行）；若桌面仍在，IMU 续跑。
   - 巨幕（`mTheaterActive`）/桌面（`mIdle`/`mDeskPres`）会话**不得**因 XR 进入而被破坏（`xrEnter` 已有 VD/巨幕互斥前置检查 :2093）。
4. **可观测性**：`xrstate` 输出建议补一项，标识 IMU 是否已启动（如 `imu=on/off`），便于后续免 logcat 归因。
5. **单测**（若 Java 侧可测）：`imuStopAllowed` 已有清单 `XrEnumGateTest`；C1 若抽出纯函数（如"XR 进入是否应确保 IMU"）请补用例。

### 2.3 C1 验收标准（需 session，插镜）

- 冷启动（**不先开 3D 桌面**）直接 `XR_ENTER` → `sentHead` 应**持续增长**（~200Hz）、`lastHeadMsAgo < 50ms`、**12s 看门狗不触发**、`active=true` 恒成立。
- 镜下头动画面跟随（肉眼）。
- 无镜时（眼镜拔掉）：`XR_ENTER` 仍在 display0 回退模式下正常建立会话（不因 IMU 缺失而拒绝）。

---

## 三、C5 施工细则（runtime 侧 C/patch）

### 3.1 根因（已确证，勿重复排查）

三步排除已做完（见报告 §10.2）：
1. **合成布局正确**：Monado layer buffer `3200x1600` SBS 铺满，左右眼各 1600×1600。
2. **每眼 swapchain 对称**：`hello_gt: xr init ok: system 1, swapchain 2240x2240`（双眼同尺寸正方形）→ **排除尺寸不一致**。
3. **根因 = `cv10_hmd.c` Cardboard 几何口径错配**。

`monado-glasstheater-p3b.patch` 现状：
```c
// 注释自述意图：3200x1600 SBS (1600x1600 per eye)
const uint32_t w_pixels = 3200;   // 整屏宽
const uint32_t h_pixels = 1600;   // 整屏高
const float angle = 27.5f;        // ← 单眼半角（整屏应 ~55°）
const float w_meters = 0.0754f;   // 整屏宽（双眼合计 75.4mm）
const float h_meters = 0.0377f;   // ← 被腰斩（单眼高 37.7mm，整屏高应 75.4mm？见下）
```

**口径矛盾**：`u_distortion_cardboard_calculate` 按 `screen.{w,h}_pixels/meters` 推导**双眼光轴与投影 FOV**（Cardboard 原语义：手机整屏，runtime 对称切左右半屏）。当前 `w_pixels=3200`（整屏）与 `angle=27.5°`（单眼）口径混用 → 左右眼光轴非对称分配 → 两眼投影矩阵不同。

**`inter_lens_distance_meters=0.06f`** 为 P2 手机预览遗留值，未按 CV10 校准。

### 3.2 修复要求

1. **先定"整屏口径"事实**（开发组需先算清，写入报告）：
   - CV10 单眼 2.1" 方形面板 → 单眼物理 ~37.7×37.7mm。
   - **横向 SBS 整屏** → 物理 ~**75.4mm 宽 × 37.7mm 高**（1:2 竖？不——SBS 是左右并排，整屏宽=2×单眼宽=75.4mm，整屏高=单眼高=37.7mm）。**因此整屏物理 75.4×37.7mm 与整屏像素 3200×1600 的纵横比均为 2:1，是一致的。**
   - **所以 `w_meters=0.0754 / h_meters=0.0377 / w_pixels=3200 / h_pixels=1600` 四者口径自洽**（整屏）。
   - **唯一错的是 `angle=27.5°`**：它在 Cardboard 模型里是**单眼** FOV 参数还是**整屏**？——**开发组必须先读 `u_distortion_cardboard_calculate` 上游实现确认 `fov.angle_*` 的口径**（单眼半角 or 整屏半角）。
     - 若 `fov.angle_*` 是**单眼**口径（大概率，Cardboard 模型为一副眼镜/两眼各一镜片设计）→ 当前 `27.5°` 可能**正确**，则根因转到 `inter_lens_distance` 或 `vertical_alignment`。
     - 若 `fov.angle_*` 是**整屏**口径 → 当前 `27.5°` 错误，应 ~55°。
   - **这是本轮开发的第一个动作：把 Cardboard 上游语义读清，再决定改哪个值。禁止臆测。**

2. **候选修复方向**（按优先级，先读源码后择一/组合）：
   - **a. 瞳距校正**：`inter_lens_distance_meters` 按 CV10 实际瞳距（华为 VR Glass 标称 ~63mm，或用户实测）设定，且**必须与整屏口径自洽**（Cardboard 模型里瞳距是"两眼光学中心距离"，应与 `w_meters` 同口径）。
   - **b. FOV 口径统一**：按 3.2.1 的结论修正 `angle`（单眼 27.5° ↔ 整屏 55° 二者取正确者）。
   - **c. 垂直对齐**：`U_CARDBOARD_VERTICAL_ALIGNMENT_BOTTOM` 在方形面板下是否合适需复核。
   - **d. `screen_to_lens_distance` / `tray_to_lens_distance`**：P2 遗留值，一并复核是否需按 CV10 光学重设。

3. **保留回退旋钮**（高危区条款）：`angle` / `inter_lens_distance` / FOV 等关键量建议走 `u_var` 或编译期宏，便于镜下 A/B 快速试值，不必反复烧包。

4. **`p3b` patch 更新**：改 `cv10_hmd.c` 后须重生成/更新 `monado-glasstheater-p3b.patch`（注意 `p3c` 若随 `p3a` 重生成的历史惯例：`p3c` 与 `p3a` 有 blob/偏移耦合，**若本轮只改 `cv10_hmd.c`（属 p2/p3b 面）则 `p3c` 不受影响**；但需在 CI 干净树 apply 验证全链）。

### 3.3 C5 验收标准（需 session，插镜）

- 镜下**左右眼画面应呈现对称画面**：同一物体两眼透视一致、**仅水平视差平移**（近物平移大、远物平移小）。
- 可加**左右眼单色测试图**（左眼红底/右眼绿底，或竖条纹错位）做 A/B，肉眼判定对称性。
- 不要求本轮达到"完美畸变校正"（C5 只解决"左右眼不一样"，畸变精度归后续 K1↔K5 批）。

---

## 四、交付物

1. 代码：壳侧 C1 修复 + runtime 侧 C5 修复。
2. patch：`monado-glasstheater-p3b.patch` 更新（及必要的 p3c 一致性检查）。
3. 报告：`docs/pm/reports/开发组_DEV-P3.3_20261013.md`，须含：
   - C1：`xrEnter`/`xrready` 落点说明 + 幂等论证 + 与桌面/巨幕生命周期互斥审查。
   - C5：**Cardboard 上游 `u_distortion_cardboard_calculate` 的 `fov.angle_*` 口径判读结论**（这是本轮关键产出）+ 参数修正前后对照表 + 回退旋钮清单。
   - 红线自查（高危区四条款）。
   - commit 清单（待 PM 推送）。
   - 需 session 清单（全部涉镜项）。
4. CI：触发一次 CI run（合并 C1+C5），产物落 `xr_artifacts/`。

## 五、红线（高危区四条款，不豁免）

1. **回退旋钮**：关键光学量可调、可回退，无裸奔。
2. **实机验收**：镜下 A/B 由用户/PM 完成，开发组不得自判通过。
3. **无裸奔**：任何改动带调试留痕 + 数值实证。
4. **报告留痕**：改动与证据全部入报告。

## 六、给开发组的一句话

> **C1 = 在 XR_READY 后幂等补一次"确保共享 IMU 已启动"（复用 `startDeskImu` 全套含 USB 引导与自愈）；C5 = 先读清 Cardboard 上游 `fov.angle_*` 的口径是单眼还是整屏，再定改哪个值（大概率是 `angle` 27.5°↔55° 或瞳距 0.06 未校准），改完重烧一次 runtime。两件合一跑一次 CI。**
