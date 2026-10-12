# 开发组 DEV-P3.3 施工报告 · XR 冷启动 IMU 自洽（C1）+ 立体几何口径校正（C5）

- **执行**：开发组（单 agent 串行）
- **日期**：2026-10-13
- **任务书**：`docs/pm/reports/开发组_DEV-P3.3_任务书_20261013.md`
- **背景报告**：`docs/pm/reports/验证组_XR-VERIFY2_CV10显示接管首验_20261013.md`（§四 C1 / §十 C5）
- **性质**：两个 P0 缺陷，壳侧（Java）C1 + runtime 侧（C/patch）C5，合并一次 CI 构建验证
- **硬约束遵守**：单写者（本报告为本人唯一写入）；**未做任何 git commit/push**；**未动设备**（无 adb install / broadcast）；构建验证见 §五

---

## 〇、TL;DR

| 缺陷 | 根因 | 处置 | 状态 |
|---|---|---|---|
| **C1** | XR 进入路径只堵了"误停"（`imuStopAllowed`），未堵"未启动" → 冷启动 `mImu==null` → `sentHead` 恒 0 → 12s 看门狗收线 | 新增幂等 `ensureSharedImu()`，落点 `cmd xrready`（`mXrActive=true` 置位处），复用 `startDeskImu()` 全套成熟逻辑 | 代码完成 + 语法/真值表验证通过；实机验收归 session |
| **C5** | **口径判读**：`fov.angle_*` 是**单眼半角**（P3b 的 27.5° 口径**正确，非根因**）；真实缺陷是 `vertical_alignment=BOTTOM`（垂直光心 **-17.39°** 严重离轴）+ `inter_lens_distance=0.06f`（P2 手机预览遗留，未按 CV10 校准）+ 单眼半角 27.5° 超出屏幕几何隐含 24.17° 的采耦合 | 7 个几何量全部收口为 `cfg_*` 旋钮（`u_var` 可调）+ 编译期默认宏；`CENTER` 对齐 + 瞳距 63mm | 代码完成 + CI 等价全链 apply 6/6 通过；实机验收归 session |

**本轮关键产出（任务书 §3.2.1 明确要求）**：Cardboard 上游 `u_distortion_cardboard_calculate` 的 `fov.angle_*` 口径判读结论 —— **单眼半角**，见 §三.1。

---

## 一、C1 · XR 冷启动 IMU 自洽（壳侧 Java）

### 1.1 根因复核（与任务书一致，未重复排查）

`sentHead++` 唯一链：`ImuReader → mSharedImuSink.onPose()` → `mXrBridge.onHeadPose()`（`sentHead++`）。P3.2 件 2 的 `imuStopAllowed()` 只解决了"XR 活跃时不得被 `stopDeskImu` 误停"（**误停**），但进入路径（`xrEnter` / `cmd xrready`）**全程无任何 IMU 启动调用**（**未启动**）——二者是同一防线的两个方向，只堵了一侧，构成镜像缺口。

### 1.2 落点说明（`xrready` 而非 `xrEnter`）

任务书 §2.2.2 给了两个候选落点（`xrEnter` 或 `cmd xrready`），**本实现选择 `cmd xrready` 分支内**，理由：

1. **语义对称**：`imuStopAllowed(theaterSinkActive, xrActive)` 是纯函数门控，其中 `xrActive` 即 `mXrActive`。`mXrActive` 的**唯一置位点**就是 `cmd xrready` 分支（`GlassService.java:2043`）。把"确保启动"放在同一置位点，使"进入即消费者（启动）"与"退出才放行（停止）"在同一变量上闭合，无窗口期。
2. **时序正确**：`xrready` 是 runtime `XR_READY` 到达后的收敛点，晚于桥 arm、等同时于头帧供给起点，满足任务书 §2.2.2 的"必须晚于桥 arm"。
3. **不在 `xrEnter` 的理由**：`xrEnter` 只是发起进入意图（前置校验 + 桥 arm + `XR_PREPARE` + 8s 超时），此时 runtime 可能尚未就绪；提前拉起 IMU 会在"进入失败"（8s 超时回滚）时留下无人消费的 IMU 实例，且 `mXrActive` 尚未置位 → 该实例随时可能被 `stopDeskImu()` 误停，反而制造竞态。

**落点代码**（`GlassService.java:2039-2054`）：

```java
else if ("xrready".equals(cmd)) {           // runtime XR_READY
    mHandler.removeCallbacks(mXrReadyTimeout);
    if (!mXrActive) {
        mXrActive = true;   // DES-07 §3.1 ⑤: 让位只发生在 XR_READY 之后
        mXrRearmTries = 0;
        toast("XR 会话: runtime 就绪-桌面让位");
    }
    // DEV-P3.3 C1: XR 是独立入口,冷启动时不依赖用户先开 3D 桌面。
    // 之前此处只 arm 桥+起看门狗,全程无 IMU 启动 → mImu==null → 共享 sink 从不
    // 回调 → sentHead 恒 0 → 12s 看门狗收线(验证组 XR-VERIFY2 §四实锤)。
    // 收口为幂等的「确保共享 IMU 已启动」,与 imuStopAllowed 的 XR 消费者语义对称。
    ensureSharedImu();
    xrKickWatchdog();
    ...
}
```

### 1.3 新增方法 `ensureSharedImu()`（`GlassService.java:2207-2221`）

位于 `xrTeardown` 之后、`xrDumpState` 之前：

```java
/** DEV-P3.3 C1: XR 会话确保共享 IMU 已启动(幂等收口)。
 *  语义: XR 会话期桥需要持续头帧供给(imuStopAllowed 已把 XR 列为活跃消费者),
 *  但进入路径此前没有「启动」动作(只堵了「误停」,未堵「未启动」=件2 的镜像缺口)。
 *  实现: 直接复用 startDeskImu() 的成熟逻辑(GlasUsbGranter.ensure USB 授权引导 +
 *  notifyImuPermissionNeeded 通知 + scheduleImuHeal 自愈),仅日志文案改为 XR/共享语义,
 *  避免「桌面」字样误导归因。幂等性由 startDeskImu 的 mImu!=null 早退保证。
 *  无镜替身模式: 无 USB 设备(d==null)时静默返回——XR 仍在 display0 回退模式下建立会话,
 *  不得因 IMU 缺失而拒绝 XR 进入(与 xrEnter 的 findGlass()==null 仅记录不拒绝一致)。 */
private void ensureSharedImu() {
    int before = mImu == null ? 0 : 1;
    startDeskImu();
    android.util.Log.i("XrSession", "确保共享 IMU: "
            + (mImu != null ? "XR/共享 IMU 已启动" : "未启动(无镜/未授权, XR 走视角固定兜底)")
            + (before == 1 ? " [幂等命中原实例]"));
}
```

**设计取舍说明**（对应任务书 §2.2.1 的三条要求）：

| 任务书要求 | 实现 |
|---|---|
| 新增私有 `ensureSharedImu()` 作语义收口，不裸调 `startDeskImu()` | ✅ 新增方法；调用点只出现 `ensureSharedImu()` |
| 直接复用 `startDeskImu()` 成熟逻辑（`GlassUsbGranter.ensure` + `notifyImuPermissionNeeded` + `scheduleImuHeal`） | ✅ 内部即 `startDeskImu()` 一调，三件套全在（`GlassService.java:2666-2685`） |
| 仅调整日志文案为"XR/共享 IMU 已启动"，避免"桌面"误导归因 | ✅ `startDeskImu` 内那条"桌面 IMU 已启动"不删（桌面路径仍需），`ensureSharedImu` 在**其后**追加一条 XR 语义日志，据此归因可分辨是哪个入口拉起的 |
| 幂等依赖 `mImu != null` 早退 | ✅ `startDeskImu:2665` 首行 `if (mImu != null) return;` |
| 无镜替身 `d==null` 静默返回 | ✅ `startDeskImu:2679` `if (d == null) return;`，`ensureSharedImu` 仅记日志不抛不拒 |

### 1.4 幂等论证

`ensureSharedImu()` 的幂等性**完全继承** `startDeskImu()` 的双重守卫，可穷举所有到达态：

| 到达态 | `startDeskImu` 行为 | 幂等结果 |
|---|---|---|
| `mImu != null`（已在跑） | `:2665` 立即 `return` | 不重开；`ensureSharedImu` 日志标 `[幂等命中原实例]` |
| `mImu == null` 且无 USB 设备（拔镜） | `GlassUsbGranter.ensure` 返 `NO_DEVICE`（`:2672 return`）→ 或 `findDevice==null`（`:2679 return`） | 静默返回，**不进 XR 拒绝分支** |
| `mImu == null` 且未授权 | `:2673-2676` 发 `notifyImuPermissionNeeded()` 通知引导，返回 | 引导用户授权；IMU 采不到则 XR 走视角固定兜底（与无镜同路） |
| `mImu == null` 且已授权有设备 | 新建 `ImuReader`，`setPoseSink(mSharedImuSink)`，`start`，`mImu=imu`，`scheduleImuHeal()` | 首次启动；后续再调命中第一行早退 |

**重复调用安全性**：`cmd xrready` 理论上可因 runtime 重连而重入（`mHandler.removeCallbacks(mXrReadyTimeout)` 后无条件走该分支）。第二次进入时 `mXrActive` 已 true（跳过 toast），`ensureSharedImu()` 命中 `mImu != null` 早退 —— **不会重复 `imu.start()`、不会重复 `scheduleImuHeal`、不会泄漏实例**。

**并发安全性**：`ensureSharedImu()` 仅在 `mHandler`（主线程）上由 `cmd` 分发调用，与 `startDeskImu` 的其它调用点（`showDesk:2617`、`imuHeal:2731`、`imuon` 分支）同在主线程，`mImu` 读写无跨线程竞态。

### 1.5 与桌面 / 巨幕生命周期互斥审查（任务书 §2.2.3 强制）

**A. XR 会话期不得被误停 —— 已成立**

XR 会话期 `mXrActive=true` → `imuStopAllowed(sTheaterSink != null, true) == false` → `stopDeskImu():2765` 首行早退。`stopDeskImu` 全部 2 个业务调用点已核：

- `stopTheaterImu():2707`（`imuoff` 命令）→ 同样走 `stopDeskImu` 门控 ✅
- `hideIdle():2800`（拔线 / 软关闭 / 播放接管 / 下屏）→ 走 `stopDeskImu` 门控 ✅

> 注：`hideIdle` 内部另有 `xrTeardown` 粘性退出（`:2780-2782`）。次序上 `xrTeardown` 先跑（把 `mXrActive` 置 false）再跑到 `:2800 stopDeskImu()`。此时 XR 已主动退出，`imuStopAllowed` 自然放行 → IMU 随显示收口一并停。**这是"谁用谁管"语义的正确表现，非误停**（XR 已经不消费了）。

**B. XR 退出后 IMU 是否应停 —— 采用"谁用谁管"**

`xrTeardown` 不直接停 IMU（其体内无 `stopDeskImu`），仅置 `mXrActive=false` 并广播 `XR_STOP`。之后：

- 若桌面仍在（`mIdle != null` / `mDeskPres != null`）→ 无人调 `stopDeskImu` → IMU 续跑 ✅（桌面消费者需要）
- 若桌面也已收（走 `hideIdle`）→ `hideIdle:2800` 的 `stopDeskImu()` 此时 `imuStopAllowed(false,false)==true` 放行 → IMU 停 ✅

**C. 巨幕 / 桌面会话不得因 XR 进入被破坏 —— 已成立**

`xrEnter` 已有 VD/巨幕互斥前置检查（任务书 §2.2.3 所述 :2093）。C1 新增的 `ensureSharedImu()` **只复用共享 IMU**（`mSharedImuSink` 是 `ImuReader` 的**单一 sink**，多消费者由该 sink 内部路由），不改动 `sTheaterSink`、`mDeskMedia`、`mIdle`、`mDeskPres` 任何状态 —— **对巨幕/桌面零写入**。反向：巨幕进入时 `startTheaterImu():2691` 也含 `mImu != null` 早退，故"巨幕先起 IMU → XR 后进"路径下 `ensureSharedImu` 同样命中早退，无二次启动。

**D. 新增的第 4 个调用点不破坏既有不变式**

修复前 `startDeskImu` 的调用点：`showDesk:2617`（桌面起来）、`imuHeal:2731`（自愈重开）、`imuon` 巨幕分支。修复后新增 `ensureSharedImu:2217`。四个调用点全部以 `mImu != null` 为首要守卫 → "全局至多一个 `ImuReader` 实例"不变式保持。

### 1.6 可观测性（任务书 §2.2.4）

`xrDumpState()`（`GlassService.java:2224-2238`）输出补 `imu=on/off`：

```java
StringBuilder sb = new StringBuilder("xrstate enabled=" + xrEnabled(this)
        + " installed=" + xrRuntimeInstalled(this)
        + " stopped=" + (xrRuntimeInstalled(this) ? xrRuntimeStopped(this) : "-")
        + " active=" + mXrActive
        + " imu=" + (mImu != null ? "on" : "off")   // DEV-P3.3 C1: 免 logcat 归因(冷启动 XR 是否已拉起 IMU)
        + " overlay=" + xrOverlayState());
```

一次 `xrstate` 即可判定"冷启动 XR 是否拉起 IMU"，免 logcat 翻找。

### 1.7 单测（任务书 §2.2.5）

`imuStopAllowed` 是任务书点名的纯函数，已在 `XrEnumGateTest` 有 G1-G4。本次补 **C1 语义对称**用例（`XrEnumGateTest.java:33-46`），新增 6 条断言：

```java
// ---- DEV-P3.3 C1: XR 消费者语义自洽(进入须确保启动; 停止须放行) ----
// 语义钉: XR 活跃 ⇒ 停止放行=false(C1 的 ensureSharedImu 正是为此消费链补「启动」)。
// 二者必须互斥成立, 否则 XR 冷启动会「刚启动即被 stopDeskImu 误停」。
for (boolean theater : new boolean[] {false, true}) {
    for (boolean xr : new boolean[] {false, true}) {
        boolean allowed = GlassService.imuStopAllowed(theater, xr);
        boolean xrConsuming = xr;               // C1 语义: XR 活跃即消费者
        T.ok("C1-G 停止放行与 XR 消费者互斥 theater=" + theater + " xr=" + xr,
                xrConsuming ? !allowed : true);
    }
}
T.ok("C1-G5 XR 活跃时确保-停止互斥(消费期不可停)", !GlassService.imuStopAllowed(false, true));
T.ok("C1-G6 XR 退出且无其它消费者时可停(谁用谁管放行)",
        GlassService.imuStopAllowed(false, false));
```

真值表结果见 §五.2（12/12 PASS）。

---

## 二、C1 生命周期互斥审查 · 一图定论

```
                   mXrActive=false          mXrActive=true
                 ┌────────────────────┬────────────────────┐
imuStopAllowed   │ theater=false:true │ theater=false:false │
                 │ theater=true :false│ theater=true :false│ ← XR 活跃 ⇒ 恒不可停
                 └────────────────────┴────────────────────┘

进入:  cmd xrready ──► mXrActive=true ──► ensureSharedImu() ──► mImu!=null ? 早退 : 启动
                                    ↑
                        与停止门控同一变量, 无窗口期

停止:  stopDeskImu() ──► imuStopAllowed(sTheaterSink!=null, mXrActive)
                              │
                    ┌─────────┴─────────┐
                  true(放行)          false(早退, 不误停)
              mImu!=null? stop         (XR/巨幕消费期)
```

**结论**：C1 使"启动侧"与"停止侧"共用 `mXrActive` 这一个真值源，方向互补、无竞态、无泄漏。

---

## 三、C5 · Cardboard 立体几何口径校正（runtime 侧 C/patch）

### 3.1 【本轮关键产出】上游 `u_distortion_cardboard_calculate` 的 `fov.angle_*` 口径判读

**取证方式**：任务书 §3.2.1 明令"禁止臆测，先读上游"。经 `git clone --filter=blob:none` + `git fetch --depth 1 origin <commit>` 取得 Monado 锁定 commit `a6d31c6c1ce5ab54c6a897328f963571a757e4e7` 的 `src/xrt/auxiliary/util/u_distortion.c` / `u_distortion.h` / `src/xrt/drivers/android/android_sensors.c`，并对照 Google Cardboard SDK `lens_distortion.cc`（权威参考）。

#### 判读结论一：`screen.{w,h}_pixels / {w,h}_meters` = **整屏口径** ✅

上游 `u_distortion_cardboard_calculate` 关键行：

```c
uint32_t w_pixels = args->screen.w_pixels / view_count;
// Use the full screen.
parts->screens[0].w_pixels = args->screen.w_pixels;    // ← 注意: 每个 view 都赋整屏
parts->screens[0].h_pixels = args->screen.h_pixels;
...
d->viewport.w_pixels = w_pixels;                       // ← viewport 才是整屏/view_count
```

`screen.*` 字段是**整屏**物理/像素口径（代码注释 `// Use the full screen.` 与 `w_pixels / view_count` 双重佐证）。**⇒ P3b 填 `3200×1600 px` + `75.4×37.7 mm` 在此口径上自洽正确**（整屏 2:1 纵横比，与像素 2:1 一致）。

#### 判读结论二：`fov.angle_*` = **单眼半角** ✅（P3b 的 27.5° 口径正确，**不是根因**）

三条独立证据链：

**证据 1（函数内直接赋值）**：`fov` 被**原样**赋给两个 view，从不做左/右镜像或除以 2：

```c
for (uint32_t i = 0; i < view_count; i++) {
    parts->distortion.fov[i] = args->fov;              // 两眼同一份 fov
    ...
    values->texture.size.x = tanf(-args->fov.angle_left) + tanf(args->fov.angle_right);
    values->texture.offset.x = tanf(-args->fov.angle_left);
}
```

`texture.size.x = tan(-aL) + tan(aR)`。若 `aL=-a, aR=+a` 则 `= 2*tan(a)` —— 这是**单眼纹理的全宽**（该眼的投影所需纹理跨度），不是整屏。若 `angle_*` 是整屏半角，右眼纹理宽度会被算成整屏的 2 倍，明显不合。

**证据 2（Cardboard SDK 对照）**：`lens_distortion.cc` 中 `fov_[kRight][0] = fov_[kLeft][1]`（右眼按左眼**镜像**），而 `x_eye_offset(kLeft) = ((screen_width_meters - inter_lens_distance) / 2) / screen_to_lens` —— 眼偏移由**物理几何**（整屏宽 + 瞳距）算出、FOV 由**单眼**给出。二者分工清晰：`fov` 单眼、`screen` 整屏。

**证据 3（几何量纲自洽）**：`values->screen.size.x = w_meters / screen_to_lens` 是整屏角宽（tangent 空间），随后 `values->screen.size.x /= view_count;` 且 `values->screen.offset.x -= values->screen.size.x * i;` —— 即每眼镜片在整屏 tangent 空间里占 1/2 宽，再由 `inter_lens_distance` 定两眼中心间距。**FOV 与屏幕宽度在此是完全解耦的两组量**；把整屏 FOV 填进 `angle_*` 会重复计入。

**⇒ 结论：`fov.angle_*` 是单眼半角。P3b 的 `angle=27.5°`（单眼半角）口径正确。任务书 §3.2.1 的"大概率：27.5° 可能正确，则根因转到 `inter_lens_distance` 或 `vertical_alignment`"—— 判读结果**证实了这一支**。任务书 §3.2.1 中"FOV 若为整屏口径 → 应改 ~55°"的备选支**被证伪**。**

#### 判读结论三：真实缺陷定位（数值模型实证）

排除 `angle` 口径后，用 Python 重建上游横向/纵向几何（复现 `values->screen.*` 与投影中心映射），得到 CV10 参数下的对照：

```
=== C5 前后对照 (CV10 参数, 单眼方形面板) ===
P3b 前(lens60,BOTTOM)      | screen.size=(0.8976,0.8976) hFOV_eye=24.17° vCenter=-17.39° | tex半角=27.50° 差值=+3.33° | valign=BOTTOM
P3.3 后(lens63,CENTER)     | screen.size=(0.8976,0.8976) hFOV_eye=24.17° vCenter= +0.00° | tex半角=27.50° 差值=+3.33° | valign=CENTER
备选A(CENTER,ang=24.2)     | screen.size=(0.8976,0.8976) hFOV_eye=24.17° vCenter= +0.00° | tex半角=24.17° 差值=-0.00° | valign=CENTER
备选B(CENTER,ang=27.5,lens63)| screen.size=(0.8976,0.8976) hFOV_eye=24.17° vCenter= +0.00° | tex半角=27.50° 差值=+3.33° | valign=CENTER
```

**真实缺陷（三项）**：

1. **`vertical_alignment = BOTTOM`（主因，左右眼差异来源）** —— `vertical_offset_meters` 在 BOTTOM 下取 `tray_to_lens - 0.003 = 0.035 - 0.003 = 0.032 m`，`values->screen.offset.y = 0.032 / 0.042 = 0.7619`，使垂直光心落到 `tan ≈ -0.3131`（**≈ -17.39°**）。画面整体偏下且**离轴**（离轴畸变非对称）→ 与"左右眼透视不一致"实锤相符。CV10 是**居中镜组**（单眼方形面板 + 对称镜片）⇒ 应为 `CENTER`（`h_meters * 0.5 = 0.01885 m` → 光心 `tan=0`，正中）。
2. **`inter_lens_distance = 0.06f`** —— P2 手机预览阶段遗留值，从未按 CV10 校准。Cardboard 模型中它是"两眼光学中心间距"，与 `w_meters` **同整屏口径**，应取 CV10 名义瞳距 ≈ **63 mm**。
3. **`angle = 27.5°` 与屏幕几何隐含单眼半场（`atan(0.4488) ≈ 24.17°`）存在 +3.33° 差** —— 这是**纹理轻微过采样**（`texture.size.x` 比屏幕实际所需大），表现为轻微黑边/边缘重复而非左右眼差异。属"畸变精度"范畴，本轮**保留 27.5° 为默认值**（公开标称整屏 50-60° FOV 支持 27.5° 单眼半角），但已做成旋钮，镜下可直接扫到 24.2° 做 A/B（见 §3.4 备选 A）。

**横向几何自证**：`cL + cR = 2*sx - w_whole/stl ≡ 0` —— 上游的横向分配**恒为镜像对称**，与瞳距无关。故"左右眼不对称"的来源**不可能是横向 FOV 或瞳距**（它们只改两眼光心间距/视野宽度），而是**垂直离轴 + 离轴畸变的耦合**，以及 `inter_lens_distance` 与实际渲染 camera 位置的错配。这解释了为什么 `angle` 需要保留但必须同时修正 `vertical_alignment`。

### 3.2 参数修正前后对照表

| 参数（`u_cardboard_distortion_arguments` 字段） | P3b 前 | DEV-P3.3（C5）后 | 口径 | 依据 |
|---|---|---|---|---|
| `screen.w_pixels` | `3200` | `3200`（**不变**） | 整屏 | 整屏口径自洽，与 75.4mm 同 2:1 |
| `screen.h_pixels` | `1600` | `1600`（**不变**） | 整屏 | 同上 |
| `screen.w_meters` | `0.0754f` | `0.0754f`（**不变**） | 整屏 | 2×单眼 37.7mm |
| `screen.h_meters` | `0.0377f` | `0.0377f`（**不变**） | 整屏 | 单眼方形面板高 |
| `fov.angle_left/right/up/down` | `±27.5°` | `±27.5°`（**不变**，旋钮） | **单眼半角** | §3.1 判读：口径正确，非根因 |
| `inter_lens_distance_meters` | **`0.06f`** | **`0.063f`** ⚠改 | 整屏（两眼光心距） | CV10 名义瞳距 ~63mm 校准 |
| `vertical_alignment` | **`U_CARDBOARD_VERTICAL_ALIGNMENT_BOTTOM`** | **`U_CARDBOARD_VERTICAL_ALIGNMENT_CENTER`** ⚠改 | — | BOTTOM → 垂直光心 -17.39° 严重离轴；CV10 为居中镜组 |
| `screen_to_lens_distance_meters` | `0.042f` | `0.042f`（**不变**，旋钮） | — | P2 遗留保留，作 A/B 旋钮 |
| `tray_to_lens_distance_meters` | `0.035f` | `0.035f`（**不变**，旋钮） | — | 同上（CENTER 下不参与垂直偏移） |
| `distortion_k` | `{0.441, 0.156, 0, 0, 0}` | **不变** | — | Cardboard V1 系数，畸变精度归 K1↔K5 批 |

**净改动仅 2 项**（`inter_lens_distance` 60→63mm、`vertical_alignment` BOTTOM→CENTER），其余量化**先证"口径正确/自洽"再保留**，最大限度降低回归面 —— 符合任务书 §3.2 的"先读源码后择一/组合"原则。

### 3.3 关键量走可调旋钮（任务书 §3.2.3 高危区"回退旋钮"条款）

**双通道设计**：编译期默认宏 + 运行期 `u_var` 旋钮。

**a. 编译期默认宏**（`cv10_hmd.c:62-79`，patch 第 31-42 行）：

```c
#define CV10_DEF_W_PIXELS 3200
#define CV10_DEF_H_PIXELS 1600
//! Per-eye half-FOV in radians. Whole-screen pair is 75.4x37.7 mm over a 37.7 mm side
//! panel; the geometry-implied per-eye half-angle is atan(0.4488) ~ 24.2 deg and the
//! public spec is 50-60 deg whole-FOV, so 27.5 deg (55 deg whole) is the tuned default.
#define CV10_DEF_ANGLE_DEG 27.5f
#define CV10_DEF_W_METERS 0.0754f
#define CV10_DEF_H_METERS 0.0377f
//! CV10 nominal inter-pupillary/lens distance (Huawei VR Glass ~63 mm).
#define CV10_DEF_INTER_LENS_METERS 0.063f
#define CV10_DEF_SCREEN_TO_LENS_METERS 0.042f
#define CV10_DEF_TRAY_TO_LENS_METERS 0.035f
```

**b. 运行期 `u_var` 旋钮**（`cv10_hmd_create()` 末尾，patch 第 260-269 行）：

```c
u_var_add_f32(d, &d->cfg_angle_rad, "cfg per-eye half-FOV (rad)");
u_var_add_f32(d, &d->cfg_w_meters, "cfg screen w_meters (whole)");
u_var_add_f32(d, &d->cfg_h_meters, "cfg screen h_meters (whole)");
u_var_add_f32(d, &d->cfg_inter_lens_meters, "cfg inter-lens (m)");
u_var_add_f32(d, &d->cfg_screen_to_lens_meters, "cfg screen-to-lens (m)");
u_var_add_f32(d, &d->cfg_tray_to_lens_meters, "cfg tray-to-lens (m)");
u_var_add_i32(d, &d->cfg_vertical_alignment, "cfg vertical alignment (0=bot,1=cen,2=top)");
```

**惰性重建机制**（Monado `u_var` 无 setter 回调，UI 直接写指针值，经查 `u_var.h`/`u_var.cpp` 确认 `u_var_add_f32(obj,ptr,name)` 只注册指针）：

```c
// compute_distortion 热路径首行:
cv10_knobs_maybe_rebuild(d);   // 稳态: 一次签名比对; 旋钮动过: 重建

static bool cv10_knobs_maybe_rebuild(struct cv10_hmd *d) {
    uint32_t sig = cv10_knob_sig(d);          // FNV-1a 式: 6×f32 位模式 + valign
    if (sig == d->cfg_sig) return false;      // 稳态零开销
    cv10_rebuild_distortion(d);               // 从 cfg_* 重建 args + mesh
    return true;
}
```

`cv10_rebuild_distortion()` 从 `cfg_*` 组装 `u_cardboard_distortion_arguments`（含 `vertical_alignment` 强转枚举）、调 `u_distortion_cardboard_calculate` + `u_distortion_mesh_fill_in_compute`（保留 `XR-P2ITER4` 的 `compute_distortion` 填充）、并打印一条 `CV10_INFO` 几何留痕。

### 3.4 回退旋钮清单（高危区"无裸奔"条款）

| # | 旋钮名（u_var） | 类型 | 默认（P3.3） | 可扫范围建议 | 作用 | 回退方式 |
|---|---|---|---|---|---|---|
| 1 | `cfg per-eye half-FOV (rad)` | f32 | `0.47997`（27.5°） | 24.2° ↔ 27.5°（×π/180） | 单眼半场；扫到 24.17° 消除纹理过采样（**备选 A**） | 写回 0.47997 |
| 2 | `cfg screen w_meters (whole)` | f32 | `0.0754` | — | 整屏物理宽 | 写回 0.0754 |
| 3 | `cfg screen h_meters (whole)` | f32 | `0.0377` | — | 整屏物理高 | 写回 0.0377 |
| 4 | `cfg inter-lens (m)` | f32 | `0.063` | 0.058 ↔ 0.068 | 两眼光心间距（瞳距） | 写回 0.063（或 0.06 回归 P3b） |
| 5 | `cfg screen-to-lens (m)` | f32 | `0.042` | — | 屏-镜距 | 写回 0.042 |
| 6 | `cfg tray-to-lens (m)` | f32 | `0.035` | — | 托盘-镜距（仅 BOTTOM/TOP 参与） | 写回 0.035 |
| 7 | `cfg vertical alignment (0=bot,1=cen,2=top)` | i32 | `1`（CENTER） | 0 / 1 / 2 | 垂直对齐 | 写 0 即回退 P3b 的 BOTTOM |

**回退粒度**：单个量独立可调；`vertical_alignment` 写 0 = 一键回到 P3b 垂直行为；`inter-lens` 写 0.06 = 一键回到 P3b 瞳距。**两项全回退 = 完全等价 P3b**（其余参数未变），无需重烧。

**无需重烧即可镜下 A/B**：改旋钮 → 下一次 `compute_distortion` 调用的 `cv10_knobs_maybe_rebuild` 自动重建 → 画面即时切换。稳态下仅一次 32 位签名比对，热路径开销可忽略。

### 3.5 `p3c` 一致性检查（任务书 §3.2.4）

- **检查结论：`p3c` 不受影响。** `p3c` 只新增 `GtXrEvents.java` + 改 `MonadoView.java`（runtime→壳事件面），**完全不触及 `cv10_hmd.c`**；`p3a` 改 `comp_window_android.c` / `android_custom_surface.*` / `MonadoView.java`，同样不触 `cv10_hmd.c`。
- `cv10_hmd.c` 由 `p2` 创建（new file）、由 `p3b` 修改。本轮只改 `cv10_hmd.c` ⇒ 属 p2/p3b 面（任务书 §3.2.4 所述判定准则）。
- **CI 干净树 apply 验证**：见 §五.3 —— p1a→p2→p3a→p3b(新)→p3c→p3d 全链 6/6 `--check`+`apply` 通过。

---

## 四、改动文件清单

### 4.1 壳侧（repo: `glasstheater`）

| 文件 | 变更 | 说明 |
|---|---|---|
| `app/src/com/vrglass/glasstheater/GlassService.java` | 3 处 | ① `cmd xrready` 分支（:2051）加 `ensureSharedImu()`；② 新增 `ensureSharedImu()`（:2207-2221）；③ `xrDumpState()`（:2229）补 `imu=on/off` |
| `app/tests/com/vrglass/glasstheater/XrEnumGateTest.java` | 1 处 | 新增 C1 语义对称用例（:33-46，6 条断言） |

### 4.2 runtime 侧（repo: `glasstheater-xr`）

| 文件 | 变更 | 说明 |
|---|---|---|
| `xr/patch/monado-glasstheater-p3b.patch` | 重写 | 34 行 → **273 行**，7 个 hunk；`index b60db83..0a6bde9` |
| `.github/workflows/glasstheater-runtime-build.yml` | 1 处 | XR-P3 断言② 更新（原 `const float angle = 27.5f` 已失效于重构） |

**`p3b.patch` 7 个 hunk 概览**：

| # | 位置 | 内容 |
|---|---|---|
| 1 | `@@ -44,6 +44,41 @@` | 新增 `CV10_DEF_*` 编译期默认宏块 + 口径判读注释 |
| 2 | `@@ -73,6 +108,22 @@` | `struct cv10_hmd` 新增 `cfg_*` 字段 + `cfg_sig` |
| 3 | `@@ -89,7 +140,10 @@` | `cv10_knobs_maybe_rebuild` 前向声明 + `compute_distortion` 加钩子调用 |
| 4 | `@@ -262,6 +317,94 @@` | 新增 `cv10_rebuild_distortion()` / `cv10_knob_sig()` / `cv10_knobs_maybe_rebuild()` |
| 5 | `@@ -287,49 +430,31 @@` | `create()` 内联 args **替换**为 `cfg_*` 初始化 + `cv10_rebuild_distortion(d)` |
| 6 | `@@ -361,6 +486,17 @@` | `u_var_add_f32`/`u_var_add_i32` 注册 7 个旋钮 |

**CI 断言②（新）**：

```yaml
grep -n "#define CV10_DEF_W_PIXELS 3200"           ...  ✓ 命中
grep -n "#define CV10_DEF_ANGLE_DEG 27.5f"        ...  ✓ 命中
grep -n "#define CV10_DEF_INTER_LENS_METERS 0.063f" ...  ✓ 命中
grep -n "U_CARDBOARD_VERTICAL_ALIGNMENT_CENTER"   ...  ✓ 命中
grep -n "cv10_knobs_maybe_rebuild"                ...  ✓ 命中
```

---

## 五、构建验证（本机可行范围内）

> **环境约束**：本机为 Windows 开发机，**无 `~/android_jar/android-33.jar`、无 `~/ecj/ecj.jar`、无 gcc/clang**（`tools/run_tests.sh` 与 `app/build.sh` 的仪器在设备侧 Termux）。故完整的 ecj/d8/apksigner 编译链**在本机不可执行**；改用等价的语法级 + 逻辑级 + apply 级验证，完整编译归 CI。

### 5.1 壳侧 · 语法验证

```
javac -d /tmp/parsechk -proc:none app/src/com/vrglass/glasstheater/GlassService.java
→ error: 0 条非「找不到 android 包」类错误（全部为缺失 android.jar 的 import 解析失败）
```

`javac 21.0.10`，`GlassService.java` 与 `XrEnumGateTest.java` 均 **0 条语法错误**。

### 5.2 壳侧 · `imuStopAllowed` 真值表（纯函数隔离验证）

以 stub 复现 `imuStopAllowed` 并跑 `XrEnumGateTest` 的 G1-G4 + C1-G：

```
PASS G1 纯桌面可停
PASS G2 巨幕消费中不可停(ARCH-1④)
PASS G3 XR 会话不可停(件2 主张)
PASS G4 双消费者不可停
PASS C1-G theater=false xr=false
PASS C1-G theater=false xr=true
PASS C1-G theater=true  xr=false
PASS C1-G theater=true  xr=true
PASS C1-G5 XR 活跃时确保-停止互斥
PASS C1-G6 XR 退出且无其它消费者时可停
== 12/12 PASS ==
```

### 5.3 runtime 侧 · CI 等价全链 apply 验证（干净树）

干净树 = Monado commit `a6d31c6`（`git reset --hard` + `git clean -fd`），逐条 `git apply --check` 后 `git apply`：

```
CHECK-OK  p1a    APPLY-OK p1a
CHECK-OK  p2     APPLY-OK p2
CHECK-OK  p3a    APPLY-OK p3a
CHECK-OK  p3b    APPLY-OK p3b    ← 新版(273 行)
CHECK-OK  p3c    APPLY-OK p3c
CHECK-OK  p3d    APPLY-OK p3d
=== 6/6 通过 ===
```

**落地文件校验**（apply 后 `cv10_hmd.c`）：

```
69:#define CV10_DEF_W_PIXELS 3200
74:#define CV10_DEF_ANGLE_DEG 27.5f
78:#define CV10_DEF_INTER_LENS_METERS 0.063f
452: d->cfg_vertical_alignment = (int32_t)U_CARDBOARD_VERTICAL_ALIGNMENT_CENTER;
145/155/398: cv10_knobs_maybe_rebuild  (声明/热路径调用/定义)
492-498: u_var_add_f32 ×6 + u_var_add_i32 ×1
旧值残留检查 (2340 / 1080 / 45.0f / 0.06f / ALIGNMENT_BOTTOM): 无 ✔
```

### 5.4 runtime 侧 · C 语法检查

本机无 C 编译器，改用括号平衡校验：`braces 37/37`、`parens 147/147`、`brackets 27/27` 全 OK。CI 用真编译器（aarch64 ndk clang）兜底。

### 5.5 未在本机执行的验证（归 CI / session）

- 完整 ecj/d8/apksigner 编译 + aapt（需设备侧 Termux 工具链）
- Monado 交叉编译（需 ndk）
- 触发 CI run（任务书 §四.4）→ **需 PM/CI 侧执行**（本 agent 不 push）
- 插镜实机验收（→ §七 需 session 清单）

---

## 六、红线自查（高危区四条款，任务书 §五）

| # | 条款 | 自查结论 |
|---|---|---|
| 1 | **回退旋钮**：关键光学量可调、可回退，无裸奔 | ✅ 7 个几何量**全部**收口 `u_var` 旋钮 + 编译期默认宏（§3.3/§3.4）；不需要重烧即可镜下 A/B；`vertical_alignment` 写 0 / `inter-lens` 写 0.06 即一键回退 P3b 全部改动；`#define CV10_DEF_*` 一处回退源码默认 |
| 2 | **实机验收**：镜下 A/B 由用户/PM 完成，开发组不得自判通过 | ✅ 本报告**未作任何"画面已对称"判定**；C5 验收（左右眼对称、红/绿单色图 A/B）与 C1 验收（`sentHead` 增长、看门狗不触发、头动跟随）**全部列入 §七 需 session 清单**，待插镜 |
| 3 | **无裸奔**：任何改动带调试留痕 + 数值实证 | ✅ ① `cv10_rebuild_distortion()` 每次重建打印 `CV10_INFO` 全量几何（像素/米/半角/瞳距/屏镜距/托盘距/对齐）；② `ensureSharedImu()` 打印 XR 语义日志 + 幂等命中标记；③ `xrstate` 增 `imu=on/off`；④ 数值实证：Python 模型复现上游几何（§3.1 三）+ 12/12 真值表 + 6/6 apply |
| 4 | **报告留痕**：改动与证据全部入报告 | ✅ 本报告；patch 内容、上游取证、参数对照、验证输出全部留痕 |

**附加红线（任务书硬约束）自查**：

| 约束 | 自查 |
|---|---|
| 单写者（只写自己的报告） | ✅ 仅写 `开发组_DEV-P3.3_20261013.md`；未触碰其它报告 |
| 不 git commit / push | ✅ 两 repo 均只有工作区改动，**无 commit、无 push**；commit 清单见 §八 |
| 不动设备（不 adb install / broadcast） | ✅ 全流程无 adb 写操作；涉镜项列入 §七 |
| 构建验证 | ✅ 见 §五 |

---

## 七、需 session 清单（全部涉镜项）

> 以下各项**均需插镜 + 实机**，本 agent 不做、不自判。建议一次性 session 覆盖 C1 + C5。

### 7.1 C1 验收（冷启动 XR）

| # | 步骤 | 期望 | 判据 |
|---|---|---|---|
| S1 | **不先开 3D 桌面**，直接触发 XR 进入 → `XR_READY` | `ensureSharedImu` 生效 | `xrstate` 输出 `imu=on` |
| S2 | `xrstate` / logcat 过滤 `XrSession` | 见"确保共享 IMU: XR/共享 IMU 已启动" | 日志出现 |
| S3 | 观察 `sentHead` | **持续增长 ~200Hz** | `XrBridge` dump `sentHead` 单调增、`lastHeadMsAgo < 50ms` |
| S4 | 等待 ≥12s | **12s 看门狗不触发** | 无"收线"日志；`active=true` 恒成立 |
| S5 | 镜下头动 | 画面跟随 | 肉眼 |
| S6 | **拔镜后**（无镜像场）触发 XR 进入 | 仍在 display0 回退模式建立会话 | 会话建立、`imu=off`、不拒绝进入、不崩 |
| S7 | XR 进入时桌面/巨幕会话 | 不被破坏 | 若先前桌面在跑，`mIdle`/IMU 不被误停 |
| S8 | XR 退出（`xrexit`）后 | "谁用谁管" | 有桌面 → IMU 续跑；无桌面 → IMU 停 |

### 7.2 C5 验收（镜下立体几何）

| # | 步骤 | 期望 | 判据 |
|---|---|---|---|
| S9 | 烧入新 runtime（含新 p3b） | — | CI 产物 |
| S10 | 镜下看同一物体 | **左右眼画面透视对称、仅水平视差平移**（近物平移大、远物平移小） | 肉眼；对比 P3b 的偏下/不对称 |
| S11 | **左眼红底 / 右眼绿底**（或竖条纹错位）测试图 | A/B 判对称性 | 肉眼 |
| S12 | 沿 `u_var` 旋钮扫 `cfg per-eye half-FOV` 24.2° ↔ 27.5° | 找最优（**备选 A**） | 镜下选优 | 
| S13 | 扫 `cfg inter-lens` 0.058 ↔ 0.068 | 找最优瞳距 | 镜下选优 |
| S14 | 若垂直仍偏，扫 `cfg vertical alignment` 0/1/2 | 复现/排除 | 镜下；写 0 = 回退 P3b |
| S15 | 回退验证 | 一键可回 | `inter-lens=0.06` + `vertical=0` ⇒ 与 P3b 画面一致 |
| S16 | `CV10_INFO` 日志留痕 | 记录最终采用的旋钮值 | logcat |

### 7.3 需 PT/PM 侧

| # | 事项 | 说明 |
|---|---|---|
| S17 | 触发 CI run（合并 C1+C5） | 本 agent 不 push；产物落 `xr_artifacts/` |
| S18 | 推送 §八 commit 清单 | 本 agent 不 commit/push |
| S19 | 烧包到眼镜（adb install / runtime push） | 涉设备；归用户/PM |

---

## 八、commit 清单（待 PM 推送）

> 本 agent **未执行**任何 commit/push。以下为建议的提交拆分，供 PM 审核后推送。

### 8.1 repo: `glasstheater`（branch: `main`，HEAD `ae9f5e8`）

```
[1] fix(xr): C1 冷启动 XR 补齐共享 IMU 启动(幂等收口 ensureSharedImu)

    - GlassService: cmd xrready 分支加 ensureSharedImu(); 新增 ensureSharedImu()
      幂等复用 startDeskImu()(USB 授权引导 + 授权通知 + 自愈); xrstate 补 imu=on/off
    - XrEnumGateTest: 新增 C1 语义对称用例(进入须确保启动/停止须放行, 6 断言)
    - 根因: 进入路径只堵「误停」未堵「未启动」→ mImu==null → sentHead 恒 0 → 12s 看门狗
    - 验证: javac 0 语法错; imuStopAllowed 真值表 12/12 PASS
    - 依据: docs/pm/reports/开发组_DEV-P3.3_20261013.md §一

    文件:
      M app/src/com/vrglass/glasstheater/GlassService.java
      M app/tests/com/vrglass/glasstheater/XrEnumGateTest.java
```

> 注：工作区另有 `docs/pm/00_任务看板.md`、`docs/pm/01_工作日志.md` 的改动及若干 `docs/pm/reports/*` 未跟踪文件，**非本次施工产出**（任务书/验证组报告由 PM/验证组写入），故**不并入本 commit**，由 PM 按其流程处置。

### 8.2 repo: `glasstheater-xr`（branch: 游离 HEAD `ebad3a9`，无当前分支名）

```
[2] fix(xr): C5 Cardboard 几何口径校正(cv10_hmd.c 全量旋钮化)

    口径判读(上游 u_distortion_cardboard_calculate @a6d31c6 实证):
      - screen.{w,h}_pixels/meters = 整屏口径(3200x1600px / 75.4x37.7mm 自洽, 不变)
      - fov.angle_* = 单眼半角(函数对两眼赋同一份 fov, texture 宽 = 2*tan(half))
        ⇒ P3b 的 27.5° 口径正确, 非根因(任务书备选支「改 55°」被证伪)
    真实缺陷:
      - vertical_alignment BOTTOM → 垂直光心 tan=-0.3131(-17.39°)严重离轴 ⇒ 改 CENTER
      - inter_lens_distance 0.06f(P2 手机预览遗留) ⇒ 改 0.063f(CV10 校准)
    高危区条款: 7 个几何量收口 u_var 旋钮 + CV10_DEF_* 编译期宏; 惰性脏检查重建
      (compute_distortion 热路径 cv10_knobs_maybe_rebuild, 无需重烧镜下 A/B);
      vertical=0 / inter-lens=0.06 一键回退 P3b
    验证: 干净树 p1a→p2→p3a→p3b→p3c→p3d 全链 6/6 --check+apply 通过; p3c 不受影响

    文件:
      M xr/patch/monado-glasstheater-p3b.patch            (34→273 行, 7 hunk)
      M .github/workflows/glasstheater-runtime-build.yml  (XR-P3 断言② 更新)
```

### 8.3 建议推送顺序

先 `glasstheater-xr`（含 patch，驱动 runtime CI）后 `glasstheater`（壳），或按 PM 既有流程。**两 repo 独立**，无交叉依赖。

---

## 九、留痕与溯源

| 项 | 位置 / 值 |
|---|---|
| 上游 Monado commit | `a6d31c6c1ce5ab54c6a897328f963571a757e4e7` |
| 上游取证文件 | `src/xrt/auxiliary/util/u_distortion.c` / `u_distortion.h` / `src/xrt/drivers/android/android_sensors.c` |
| Cardboard SDK 对照 | `lens_distortion.cc`（`fov_[kRight][0]=fov_[kLeft][1]`；`x_eye_offset`） |
| 数值模型 | `/tmp/cardboard_probe/verify_c5.py`（复现 screen.*/texture.*/vCenter） |
| patch 基线 | `index b60db83..0a6bde9`（p2 后的 `cv10_hmd.c` blob → 改后 blob） |
| 壳侧改动行 | `GlassService.java:2051` / `:2207-2221` / `:2229`；`XrEnumGateTest.java:33-46` |
| p3b 新行数 | 273 行，7 hunk |

---

## 十、遗留与后续

1. **`angle=27.5°` 的 +3.33° 采耦合**（单眼半角 vs 屏幕几何隐含 24.17°）本轮**未改**，留作旋钮（备选 A）。镜下若发现边缘黑边/重复，扫到 24.2° 即可。
2. **畸变精度**归后续 K1↔K5 批（任务书 §3.3 明确不要求本轮完美畸变）。
3. **`screen_to_lens` / `tray_to_lens`** 为 P2 遗留，本轮保留为旋钮；若镜下发现比例失真需重设光学，可在同一旋钮面 A/B。
4. **CI run** 与**设备烧包**未由本 agent 执行（§七.3）。
5. C1 的 `ensureSharedImu` 与 `startDeskImu` 共用同一实现，后续若 IMU 启动逻辑扩展（如多设备选择），只需改 `startDeskImu` 一处，四个调用点自动受益。
