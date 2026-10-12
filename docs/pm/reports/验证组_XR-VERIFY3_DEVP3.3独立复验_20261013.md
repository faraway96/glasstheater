# 验证组 · XR-VERIFY3 —— DEV-P3.3(C1+C5)PM 独立复验

日期：2026-10-13
复验人：PM（独立于开发组，不复用其结论）
对象：DEV-P3.3 交付（壳侧 C1 + runtime 侧 C5），任务书 `开发组_DEV-P3.3_任务书_20261013.md`
性质：**签署前独立复验**（CI 触发 / 烧机之前的门禁）

---

## 一、复验结论（先行）

| 项 | 结论 | 证据 |
|---|---|---|
| 壳侧 C1 编译 | **PASS** | 设备端 ecj：`[2/3] COMPILE OK (0 errors)` |
| 壳侧 C1 真值表 | **PASS** | `XrEnumGateTest` 独立跑：`pass=18 fail=0`（旧 12 + 新增 C1 语义对称 6） |
| 壳侧回归面 | **PASS** | 全量 14 个测试类 `PASS=14 FAIL=0` |
| runtime C5 补丁链 | **PASS** | 干净 `a6d31c6` 树逐链 `--check`+`apply`：p1a→p2→p3a→p3b→p3c→p3d **6/6 全过** |
| C5 旧值残留 | **PASS** | `cv10_hmd.c` 中 `2340/1080/45.0f/0.06f/BOTTOM` **零命中** |
| CI 断言（A1/A2/A3 七条） | **PASS** | 逐条本地 grep：7/7 命中（详见 §四） |
| 未越界（p3c 不受影响） | **PASS** | p3b 独立可 apply；p3c 内容未被 p3b 触碰 |

**签署意见：允许进入提交 + CI 触发 + 烧机（S17）。**

---

## 二、复验环境

- 设备：Samsung SM-F7310（Z Flip5，Android 16，arm64-v8a），KernelSU root（`uid=0 context=u:r.ksu:s0`）
- 设备端工具链：termux @ `/data/data/com.dsharnessmobile.shell/files/`，`usr/bin/{aapt,java}`、`usr/lib/libandroid-support.so`
  - **关键坑**：termux 二进制（bash/rm/aapt）必须在 `LD_LIBRARY_PATH=<usr>/lib` 下运行，否则
    `CANNOT LINK EXECUTABLE ... library "libandroid-support.so" not found`。复验脚本收口为
    `LD_LIBRARY_PATH=$P/lib exec $P/bin/bash <script>`，脚本内再 `export LD_LIBRARY_PATH`。
- monado 基线：`/tmp/c5tree/monado` @ `a6d31c6`（与 CI `MONADO_COMMIT` 完全一致）
- 复验脚本：`D:/code/ai/vrglass/xr_artifacts/gt_run2.sh`（可重放）

---

## 三、C1 复验明细（壳侧）

### 3.1 编译（真实 ecj，非 javac 声明）
```
[1/3] aapt gen R.java          OK
[2/3] ecj compile src+tests    COMPILE OK (0 errors)
[3/3] run truth-table tests    PASS=14 FAIL=0
```

### 3.2 XrEnumGateTest 单跑输出
```
[XrEnumGateTest] pass=18 fail=0
```
断言构成（复验清点）：
- 原真值表 12 条：`imuStopAllowed` 全组合（theater×xr）
- **新增 C1 语义对称 6 条**（`XrEnumGateTest.java` :40-45 区）：
  - `C1-G`「停止放行与 XR 消费者互斥 theater=? xr=?」（循环全组合）
  - `C1-G5`「XR 活跃时确保-停止互斥（消费期不可停）」→ `!imuStopAllowed(false,true)`
  - `C1-G6`「XR 退出且无其它消费者时可停（谁用谁管放行）」

语义要点：C1 的修复本质是让 `xrEnter` 路径**确保共享 IMU 已启动**（`ensureSharedImu()` 幂等收口），
真值表这 6 条把「XR 是 IMU 消费者 ⇒ 与 `imuStopAllowed` 的停止语义对称」钉死，防止再次出现
「XR 冷启动无 IMU → sentHead 恒 0 → 12s 看门狗收线」的回归。

### 3.3 落地确认
```
GlassService.java:2051    ensureSharedImu();            // xrready 分支内, mXrActive=true 之后
GlassService.java:2215    private void ensureSharedImu() // 新增方法(幂等收口)
```
`imuStopAllowed` 未改动（`return !theaterSinkActive && !xrActive;` 原样），C1 只用「确保启动」补齐，未动「停止」语义 —— 与任务书约束一致。

---

## 四、C5 复验明细（runtime 侧）

### 4.1 补丁链（干净树逐链）
```
APPLY OK: p1a
APPLY OK: p2
APPLY OK: p3a
APPLY OK: p3b
APPLY OK: p3c      ← 确证不受 p3b 改动影响
APPLY OK: p3d
```
（apply 过程的 trailing-whitespace 警告为素材行尾风格，非失败。）

### 4.2 C5 落地值（`src/xrt/drivers/android/cv10_hmd.c`）
| 旋钮 | 值 | 口径判读 |
|---|---|---|
| `CV10_DEF_W_PIXELS` | 3200 | **整屏**像素宽（非单眼） |
| `CV10_DEF_H_PIXELS` | 1600 | **整屏**像素高 |
| `CV10_DEF_ANGLE_DEG` | 27.5f | **单眼半角**（→ `fov.angle_* = ±cfg_angle_rad`） |
| `CV10_DEF_W_METERS` | 0.0754f | 整屏物理宽 |
| `CV10_DEF_H_METERS` | 0.0377f | 整屏物理高 |
| `CV10_DEF_INTER_LENS_METERS` | 0.063f | 瞳距 63mm（P2 遗留 60mm → 校正） |
| `cfg_vertical_alignment` | `U_CARDBOARD_VERTICAL_ALIGNMENT_CENTER` | **原 BOTTOM → CENTER（C5 真正的病灶）** |

旧值残留扫描：`2340 / 1080 / = 45.0f / 0.06f / BOTTOM` → **零命中**。

### 4.3 口径判读复核（PM 独立读源码）
`cv10_rebuild_distortion()` 组装 `u_cardboard_distortion_arguments`：
```c
.screen   = { .w_pixels = d->cfg_w_pixels /*3200*/, .h_pixels = d->cfg_h_pixels /*1600*/,
              .w_meters = 0.0754f, .h_meters = 0.0377f },      // 整屏口径 ✔
.inter_lens_distance_meters = d->cfg_inter_lens_meters,          // 0.063f ✔
.fov      = { .angle_left = -d->cfg_angle_rad, .angle_right = d->cfg_angle_rad,
              .angle_up   = +d->cfg_angle_rad, .angle_down  = -d->cfg_angle_rad }, // 单眼半角 ✔
.vertical_alignment = (enum u_cardboard_vertical_alignment)d->cfg_vertical_alignment, // CENTER ✔
```
`u_distortion_cardboard_calculate()` 的 Cardboard 契约：`screen.*`=整屏、`fov.angle_*`=单眼半角 ——
C5 修正后口径自洽，**27.5° 单眼半角为正确值（此前「角度错」的初判被推翻）**，
真正致病项 = `vertical_alignment=BOTTOM`（垂直光心 tan≈-0.3131≈-17.4°，严重偏心）+ `inter_lens=60mm`。

### 4.4 旋钮懒重建（可镜下 A/B、免重烧）
- `cv10_knob_sig(d)` 计算 cfg_* 签名；`cv10_knobs_maybe_rebuild(d)` 在 `compute_distortion` 路径比对，
  仅签名变化才 `cv10_rebuild_distortion(d)`；`u_var` 旋钮 → **无需重烧即可镜下试参**。
- 这直接服务 C5 会话验证 S10-S13（扫单眼半角 24.2↔27.5、瞳距 58↔68mm、垂直对齐）。

### 4.5 CI 断言七条（本地逐条 grep，7/7 命中）
| 编号 | 断言 | 命中行 |
|---|---|---|
| A1a | `android_custom_surface_find_cv10_display` @ `comp_window_android.c` | :98 / :171 |
| A1b | `findCv10DisplayId` @ `MonadoView.java` | :182 |
| A2a | `#define CV10_DEF_W_PIXELS 3200` | :69 |
| A2b | `#define CV10_DEF_ANGLE_DEG 27.5f` | :74 |
| A2c | `#define CV10_DEF_INTER_LENS_METERS 0.063f` | :78 |
| A2d | `U_CARDBOARD_VERTICAL_ALIGNMENT_CENTER` | :452 |
| A2e | `cv10_knobs_maybe_rebuild` | :145/:155/:398 |
| A3a | `CV10 display %d present: ignoring client-cached surface` @ `comp_window_android.c` | :179 |
| A3b | `cv10_display_id >= 0` @ `comp_window_android.c` | :100 / :176 |

---

## 五、与开发组自述的交叉比对

| 开发组自述 | PM 复验 | 一致 |
|---|---|---|
| 壳侧 javac 0 语法错误 | ecj（更强）0 错误 | ✔（复验更强） |
| `imuStopAllowed` 真值表 12/12 PASS | XrEnumGateTest 18/18 PASS（含新增 6） | ✔ |
| 干净树 6/6 `--check`+`apply` 通过 | 独立重跑 6/6 | ✔ |
| p3c 不受影响 | p3c 独立 apply 通过 | ✔ |
| 落地文件旧值零残留 | 独立 grep 零命中 | ✔ |

无分歧。**复验通过。**

---

## 六、遗留 / 交接

1. **C1 会话验证（S1-S8）** 与 **C5 会话验证（S9-S16）** 需烧机后在镜下做，见任务书验收表。
2. C5 会话验证务必覆盖：左右眼对称（仅水平视差）、红/绿单色 A/B、单眼半角扫描、瞳距扫描、垂直对齐扫描、回滚验证。
3. C3（P1）USB `kernel_state=DISCONNECTED` 仍未定位，独立跟踪。
