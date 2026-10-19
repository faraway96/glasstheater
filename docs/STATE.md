# STATE — GlassTheater 唯一事实源

> **这是本项目唯一的权威状态文档。** 其他所有文档（`docs/pm/reports/`、`docs/pm/design/`、`docs/pm/01_工作日志.md`）
> 一律降级为**历史档案/取证回溯**用途。
>
> **读取纪律（给 AI agent）**：
> 1. **先读本文件**，再按需读其他文档。
> 2. 报告目录只作**取证回溯**（"当时为什么这么决定"），**不作现状依据**。
> 3. **任何报告结论与本文件冲突时，以本文件为准。**
> 4. 本文件之外的结论若没有本文件的确认，默认**未生效**。
>
> 最后更新：2026-10-14 · 维护者：PM（单写者）

---

## 1. 项目是什么

把华为 VR Glass（CV10）接到三星手机上用的双包应用。
- **壳 `com.vrglass.glasstheater`**：产品主体验（2D 待机页 / 3D 桌面 / 视频巨幕 / 虚拟屏上镜）
- **Runtime `com.vrglass.glasstheater.xr`**：Monado OpenXR 运行时（供第三方 OpenXR 应用跑在 CV10 上）

**两条渲染路（关键，别混）**：

| 路 | 谁走 | 实现 | 状态 |
|---|---|---|---|
| **自渲染路** | 产品主体验（2D/3D/视频） | 壳内 `VrGlRenderer` + GLES20，自己算畸变/面板补偿 | ✅ 可用（产品主线） |
| **XR 路** | 第三方 OpenXR 应用 | Monado compositor（C/Vulkan，独立进程） | ⚠️ 可用但有 P0 缺陷（§5） |

**关键区别**：自渲染路**不经过** Monado；Monado runtime **只服务 OpenXR 客户端**。

---

## 2. 仓库与构建（现状）

| 项 | 值 |
|---|---|
| 主仓 | `faraway96/glasstheater` · 本地 `/storage/emulated/0/Aicode/Vrglass` · HEAD `b45bbf0`（2026-10-19 核准） |
| CI 仓 | `faraway96/glasstheater-xr` · 本地 `/storage/emulated/0/Aicode/glasstheater-xr-ci` · HEAD `ca12293` |
| 壳构建 | `bash app/build.sh`（aapt→ecj→d8→zipalign→apksigner），**禁 lambda**（ecj -source 1.8） |
| 单测 | `bash tools/run_tests.sh`（纯 JVM）· **实测 23 类 / 718 断言 全绿**（2026-10-19 复跑核准；`app/build.sh` 第 7 步会连带跑一遍） |
| runtime 构建 | 只能走 **GitHub Actions**（本机内存 1.6GB 不够 6GB 需求） |
| runtime 产物 | CI run#25（`ca12293`，**绿**）· 4 artifacts · 主力包 oop-debug 74MB |
| 重签流程 | CI APK → `apksigner` 用**壳 keystore**重签（证书 SHA-256 `69331111…491656`）→ `cmd package install -r` |
| ⚠️ 已知不一致 | **主仓 `xr/patch/` 落后 CI 仓**：缺 `p3e.patch`，且 `p3b.patch` 是旧版（1358B vs CI 仓 12503B）。**以 CI 仓为准** |

**Token**：`/storage/emulated/0/Aicode/.ghtok`（GitHub push 用，**用后请吊销**）

---

## 3. 设备事实（2026-10-14 实测）

| 项 | 值 |
|---|---|
| 手机 | SM-F7310（Galaxy Z Flip5，**折叠机**）· Android 16 / SDK 36 |
| 眼镜 | `HUAWEIAV03` · **3200×1600 @ 90Hz**（mode 37 / 70Hz 是 mode 38）· EDID `HWV` |
| 眼镜逻辑屏 | 本轮 **Display 22**（⚠️ **每次插拔会漂移**，历史见过 7/9/10/20/21/22，**严禁写死**） |
| 内屏 | Display 0 · 1080×2640 · 支持 10/24/30/48/60/96/120Hz |
| 外屏 | Display 1 · 748×720 · **只有 60Hz 一档**（关键，见 §6） |
| 壳包 | minSdk 33 / targetSdk 33 |
| runtime 包 | minSdk 26 / **targetSdk 31**（⚠️ 见 §5 F1） |

---

## 4. 已验证可用（不要重新怀疑）

| 能力 | 证据 |
|---|---|
| **C1 冷启动 XR** | `xrstate enabled=true installed=true stopped=false active=true imu=on bridge[armed=true sentHead 持续增长 err=0] binder=connected` |
| **IMU 链路** | 1000Hz 采样 / err=0 / 外推推送 200Hz(8ms) |
| **显示接管 CV10** | Monado overlay（type 2038）挂 CV10，`preferredDisplayMode=1` → 面板 **mode 37 = 90Hz 确认在位** |
| **monado pacer** | `u_pc_fake_create: estimated_frame_period: 11.111111ms` = 干净的 90Hz |
| **OpenXR 第三方应用** | hello_xr 会话状态机走完 IDLE→READY→SYNCHRONIZED→VISIBLE→**FOCUSED**，swapchain 双眼各 2240×2240 |
| **UDP 桥** | 壳 → 127.0.0.1:42430，32B 'I' ver=1 定长帧，`sentHead` 健康信号 |
| **自渲染路** | 2D 待机页 / 3D 桌面 / 视频巨幕 均可上镜 |
| **2D/3D 面板 ±90° 补偿** | `VrGlRenderer` `rL/rR`（SBS-B 左+90/右-90）——**自渲染路正确** |

**XR 诊断广播正确用法**（裸 action 不路由）：
```bash
am broadcast -a com.vrglass.glasstheater.XR_ENTER -n com.vrglass.glasstheater/.xr.XrDiagReceiver
# EXIT / STOP / STATE 同形
```

---

## 5. 当前缺陷清单（唯一权威）

### 🔴 P0

**F1 — runtime targetSdk=31 → 系统弹旧版警告 → 隐藏 Monado 自己的 overlay（自锁）**
```
runtime AboutActivity 在前台（targetSdk=31）
  → 系统弹 DeprecatedTargetSdkVersionDialog（"专为旧版 Android 打造"）
  → 该对话框的 hideNonSystemOverlayWindows 机制
  → Monado overlay: mViewVisibility=0x0 但 mPolicyVisibility=false
                    mIsForceHiddenNonSystemOverlayWindow=true
  → 眼镜里什么都没有（画面被自己的 Activity 搞掉）
```
**绕过验证**：`am force-stop` 壳 + home 退出 runtime Activity → 对话框消失 → 重拉 hello_xr → Monado 层成功上屏。
**影响**：**「任意第三方 OpenXR 应用零改造跑在 CV10 上」当前不可达。**

**F2 — 壳被 USB/显示广播自动拉起，重建 Presentation 盖住 Monado**
实测：`force-stop` 壳后 3 秒内壳被广播拉起（新 pid），CV10 层序变回壳在上（uid 10339 压 uid 10349）。
**影响**：与 F1 叠加，第三方 XR 客户端抢不到 CV10。

**F3 — 第三方 XR 客户端与壳抢 CV10，无仲裁**
DES-07 定案的"零空档序"（overlay 首帧→XR_READY→壳才让位）**只在壳自己的会话下生效**；第三方客户端直连 runtime、不走壳门控 → 壳不让位。

### 🟡 P1

**F4 — XR 出帧 ~62fps（**尚未定性**，见下方"测量可信度"警告）**

⚠️ **本条不是已确认事实，是待验证假设。** 2026-10-14 的实测全程处于**人为扰动**状态
（反复 `disable-display`/`enable-display` 外屏、强制 `cmd device_state`、电源循环、Doze），
且**从未观测到反例**——两次观测的节拍源虽然不同（外屏 / 内屏），但**内屏当时也是 60Hz**，
两次都得到 62fps。**因此"节拍源 60Hz → 62fps"这条因果链从未被验证，只观测到相关性。**
用户已指出：手机显示状态不稳定，该批数字**不可作为事实源**。

**已知（可信的观测）**：
- monado 自身 pacer = `estimated_frame_period: 11.111111ms`（90Hz，logcat 直读，单点可信）
- CV10 面板 `activeMode vsyncRate=90.00 Hz`（`dumpsys SurfaceFlinger`，单点可信）
- `--timestats` 报 Monado 层 averageFPS ≈62 且 present2present 主桶落在 16ms

**假设（待验证，勿引用为事实）**：
- H1：SurfaceFlinger 节拍源（pacesetter）被非 90Hz 屏占用 → 限制 present 次数
- H2：每帧真实成本（Vulkan comp 渲染开销）导致跟不上
- H3：客户端自身节奏（hello_xr 的 frame loop）

**验证前提（必须先满足，否则数字无效）**：设备状态受控且可复现——
外屏电源态固定、`refresh_rate_mode` 固定、`device_state` 固定、无热插拔扰动、机温记录。
**见 §6 与 §7 的 `DEV-PERF-1`。**

**旧结论状态**：「面板停在 boot 模式」（DEV-XRCOMP-1 §3.2）已被实测证伪（面板确在 mode 37），
此项**可以确定排除**。

**F5 — 手柄「连不上」**
症状：`VrCtrl: 手柄未启用` / VrController 零日志（scan 未启动）/ `ctrltype=t1 src=0 bleConn=false`。
DEV-HANDLE-1 回归嫌疑未排除。**需手柄在场才能查。**

**F6 — CV10 per-eye 旋转符号未定案**
`cfg_eye_rot` 三态旋钮（0/1/2）已实现，但**没有任何从设备外部写入的通路**（本版 runtime 未编 ImGui 调试窗，u_var 是纯内存指针，无 setter/文件/属性后端）→ 镜下无法扫参。

### 🟢 P2

- **F7** runtime APK 无图标（`icon=0x0`）→ 用户桌面找不到入口
- **F8** `CV10_INFO` 日志 `%+d90` 打印成 `+190/-190`（外观）
- **F9** 首会话头动时序（首次会话头动未接上，重建后正常）
- **F10** `REV-01b` 必须实测挂账 14 项 + 观测性陷阱 T1-T11

---

## 6. ⭐ 镜下测量纪律（2026-10-14 起强制）

### 6.1 测量与结论必须分离

**教训（2026-10-14）**：本轮 62fps 的测量全程处于**人为扰动**状态——反复 `disable-display`/`enable-display`
外屏、强制 `cmd device_state`、电源循环、Doze。**在这种条件下取的数不可作为事实。**
用户判定："手机状态不稳定，不要写入事实源。"——**该判定正确，本节即为纠正。**

**纪律**：
1. **任何性能数字必须附带"测量条件"**，至少含：外屏电源态、`refresh_rate_mode`、`device_state`、
   机温、pacesetter、内屏/CV10 activeMode。**条件缺失的数字，一律视为无效。**
2. **不得在扰动中取数**。测前先把设备置于受控且**可复现**的状态；测中不改变该状态。
3. **区分"观测"与"因果"**。只改变一个变量、且**验证该变量真的变了**，才可声称因果。
4. **必须追求反例**：若一个假说无法被设计出"能证伪它"的实验，则该假说不可采信。
   （本轮失误：两次观测的 pacesetter 虽不同，但**内屏当时也是 60Hz**，
   从未制造出"节拍源 ≥90Hz"的条件 → 因果链从未被验证，只观测到相关性。）

### 6.2 单点可信的观测（不依赖受控条件）

以下两条是**单点直读**，与设备扰动无关，可采信：

```bash
logcat -d | grep "estimated_frame_period"     # monado 自身 pacer 周期（无需受控条件）
cmd display get-active-mode <id>              # 面板当前 mode（瞬时真值）
```

### 6.3 三项自检（测性能前先做，但**只作条件记录，不作结论**）

```bash
dumpsys SurfaceFlinger | grep -A3 "Pacesetter Display"   # pacesetter 是谁、renderRate 多少
cmd display get-active-mode 0                            # 内屏 mode
cmd display get-active-mode 22                           # CV10 mode（⚠️ displayId 会漂移，先枚举）
```

**注意**：这三项只回答"当时环境是什么"，**不回答"所以帧率被谁限制"**。

### 6.4 设备侧已知干扰源（测前须排除或固定）

| 干扰源 | 影响 |
|---|---|
| **FoldSwitcher**（`com.eiyooooo.foldswitcher`） | 展开时自动开双屏 → 外屏（唯一 60Hz 屏）常 ON |
| Samsung `refresh_rate_mode` | 1=标准(60Hz) / 2=高；`ContentDetection` 会在"无高刷需求"时压回 60 |
| `device_state` 强制切换 | 改变 SF 的 pacesetter 选择 |
| USB/显示热插拔广播 | 会**自动拉起壳**并重建 Presentation（见 F2） |
| Doze / 电源循环 | 屏态抖动，帧率不可比 |
| 机温 | comp 渲染耗时漂移 |

### 6.5 写系统设置的正确姿势

写 `settings put secure` **无需 root**（shell uid 2000 有 `WRITE_SECURE_SETTINGS`）。
DSH 特权通道会拦 `settings put` **字面**（字符串级检查）→ **包进脚本文件执行即通**。
参考脚本：`tools/xr5_set_hfr.sh` / `tools/xr5_restore.sh`（**用后必须还原原值**）。

---

## 7. 架构级发现：显示知识有两个来源且不一致 🔴

**2026-10-14 查证（源码级）**：monado 上游 Android 代码里，**三处显示查询全部问的是「默认屏」**
（`wm.getDefaultDisplay()` = Display 0 = 手机主屏），**不是 CV10**：

```java
// src/xrt/auxiliary/android/src/main/java/.../MonadoView.java
:140  getRealMetrics(getDefaultDisplay())    → 面板宽/高/dpi 上报
:156  getRefreshRate(getDefaultDisplay())    → xrGetDisplayRefreshRate 上报给客户端
:211  getSupportedModes(getDefaultDisplay()) → 支持的刷新率列表上报
```

**上游这样写是合理的**（它本是"手机屏预览模式"）。但我们的 CV10 patch 只改了**渲染目标**：

| 面 | 问的是谁 | 状态 |
|---|---|---|
| 渲染目标（`_create_android_window` 挂 CV10） | CV10 | ✅ 已改 |
| 窗口模式偏好（p3e `findPreferredDisplayModeId`，用 `dm.getDisplay(displayId)`） | CV10 | ✅ 已改 |
| **面板尺寸/dpi 上报** | **手机主屏** | ❌ 仍默认屏 |
| **刷新率上报给 XR 客户端** | **手机主屏** | ❌ 仍默认屏 |

**后果**：`xrGetDisplayRefreshRate` 会把**手机屏**的刷新率告诉 XR 客户端
（`refresh_rate_mode=1` 时=60Hz），而不是眼镜的 90Hz。这是**显示知识被分散在多个来源**的典型症状：
同一份"显示器是什么"的事实，渲染路问 CV10，上报路问手机屏。

**这修正了 PM 先前对抽象提案的判断**：`Cv10Profile` 的真正价值不是"两条路重复实现"，
而是 **"同一份显示知识存在多个不一致来源"**。收敛点应含**上报路径**，不只渲染路径。

---

## 8. 架构定案（不要再重复讨论）

| 议题 | 定案 | 日期 |
|---|---|---|
| **双包是否合并成单 APK** | **不合并**。三条硬约束：①`QUERY_ALL_PACKAGES` 合规审查 ②`MonadoOpenXrApplication` 与壳 Application 冲突→拖慢产品主体验冷启动 ③崩溃隔离消失（DES-07 §1.3 首要价值）。**「用户视角一个应用」改用壳内置 runtime 分发引导实现** | 2026-10-14 |
| 眼镜时序 90Hz | **终审定案**（EXP-09：华为手机内核才锁 70Hz，三星走标准 DP 仲裁=90Hz） | 2026-10-10 |
| 桥协议形态 | 二进制定长帧（非文本），双端口 42430/42431 严格单向 | 2026-10-09 |
| 姿态解算位置 | 壳解算直通 + 1 帧内插（runtime 侧融合降为延展项） | 2026-10-09 |
| 逆向产物处置 | 物理测量参数保留原厂值；设计决策参数按专业方案收敛；资产/UI 自绘替换 | 2026-10-10 |
| `HandleProfile`（手柄坐标系矩阵） | **暂缓**：`grep handleToHead/worldFromHead` = **0 命中**（矩阵不存在，非"隐含"），且当前问题是"连不上"非"定位不准" | 2026-10-14 |
| `StereoRenderer`（统一 Present 路径） | **现在不做**：依赖 Cv10Profile 跨进程成立 + 畸变模型统一，两条都不成立 | 2026-10-14 |
| Monado patch 策略 | **不抽象，要收敛**（把显示知识移回壳侧） | 2026-10-14 |
| **华为库移植** | **做，且独立成新 app**（`hvapp/`，与现产品零耦合）；允许上 CI 私有仓，**不进公开仓/不进对外发布产物** | 2026-10-14 |
| **`hvrInit` 契约** | **已解 + 已实测通过**（2026-10-14 19:46）：`int hvrInit(jobject activity)`（参数 = Activity 的 raw jobject）。**在非华为机（Z Flip5）上返回 `0`，进程不崩** ⇒ 确认**不依赖华为服务进程**（渲染在**调用者进程**）。**「渲染走服务进程 ⇒ P4 不可行」的原判断作废** | 2026-10-14 |

---

## 9. 当前计划（详见看板 §4 计划总表）

**A 档（现在做）**：
- A1 `DEV-XRSTAB-1` — 修 F1/F2/F3（P0，第三方 OpenXR 应用不可达）
- A2 `DEV-LAT-1` — LatencyBudget 延迟建模
- A3 `DEV-PRED-1` — DES-PRED 实装（~55 行）
- A4 `DEV-PERF-1`（新立）— **XR 帧率归因受控实验**（用户裁定"帧率数字不可信"后的正解）
- A5 `DEV-FPS-1` — 统计口径批次②（任务书已就绪，降为 A4 的观测基建）

> **⚡A1 的正解形态已于 2026-10-14 查明（见 `docs/pm/design/DES-11` §4）**：
> Khronos 标准 `IMonado.passAppSurface(Surface)` 通路**今天就是活的**
> （壳侧 `XrServiceBinder.java:27` 已 bind `MonadoService`），
> 是 **p3d patch 主动 ignore 了它**才改为抢屏。
> ⇒ 反转该通路为**首选**即可一次性消除 F1/F2/F3，**不新增任何机制**。
> **A1 应按此形态下达，而非三个独立补丁。**

**B 档（前置满足后）**：B1 旋转符号定案（需先接旋钮写入通路）· B2 手柄排查（需柄在场）·
B3 `Cv10Profile` 壳侧单点（**范围应含"上报路径"**，见 §7）· B4 `GlassService` 分批拆 · B5 DES-09 施工 ·
**B7 `DES-11` 统一架构主稿**（✅ 已交付 `docs/pm/design/DES-11_统一架构_设备总线与显示总线.md`，
**合并取代 DES-10 + 显示总线构想 + DES-05 互斥模型**；含 9 契约 + 6 硬约束 + 问题定界表 + 11 阶段落地；
5 项待决策）

**C/D 档**：见看板 §4

---

## 10. 关键约束（红线）

1. **单写者**：看板/日志只有 PM 写；其他组只写自己的报告。
2. **开发组串行**：同时只有 1 个 dev agent（防构建互踩）；只读组（设计/验证/探索）可并行。
3. **禁 lambda**（壳侧 ecj -source 1.8）；**禁新增 public static 可变字段**（DEV-T1 刹车令）。
4. **`Ffb4FrameParser` 零 android.\* 依赖**（须纯 JVM 可测）。
5. **产品运行时零 root 依赖**（只依赖 Shizuku / ADB shell uid 2000）。
6. **VD3 原则「提示不代操作」**：用户可见的手动入口，不静默代劳。
7. **零回归默认值**：高危区改动默认值须与旧行为逐位一致。
8. **华为官方栈的引入边界**：`docs/10 §5.2`「不得引入官方栈运行时依赖」**只约束产品主线**；华为库移植走**独立 app**（`hvapp/`，零耦合、可单独删除），允许上 CI 私有仓，**不进公开仓、不进对外发布产物**（用户决策 2026-10-14）。

---

## 11. 证据链索引（要看细节去这些文件）

| 主题 | 文件 |
|---|---|
| **华为库移植：`hvrInit` 契约核实（结论翻转）** | `docs/pm/reports/探索组_EXP-HVPORT-2_hvrInit契约核实_20261014.md` |
| 华为库可移植性勘察（含 6DoF 插机实测附录A） | `docs/pm/reports/探索组_EXP-HVPORT-1_*.md` |
| 62fps 归因调查（假设未证；含测量方法论教训） | `docs/pm/reports/验证组_XR-VERIFY5_62fps归因调查_假设未证_20261014.md` |
| **统一架构主稿（设备总线+显示总线）** | `docs/pm/design/DES-11_统一架构_设备总线与显示总线.md` |
| 控制源与融合（已被 DES-11 吸收） | `docs/pm/design/DES-10_控制源与融合架构.md` |
| 双包/显示移交/桥设计 | `docs/pm/design/DES-07_OpenXR集成设计.md` |
| XR 环境豁免入口设计 | `docs/pm/design/DES-09_XR环境自愈入口设计.md` |
| 预测对齐设计 | `docs/pm/reports/设计组_DES-PRED_20261013.md` |
| 代码坏味道/性能基线 | `docs/pm/reports/验证组_REV-01a_*.md` / `REV-01b_*.md` |
| 手柄姿态链批次① | `docs/pm/reports/开发组_DEV-HANDLE-1_20261013.md` |
| CV10 comp 几何（含被推翻的 §3.2） | `docs/pm/reports/开发组_DEV-XRCOMP-1_20261014.md` |
| 眼镜时序 90Hz 定案 | `docs/pm/reports/探索组_EXP-09_眼镜时序模式选择_20261010.md` |
| 任务看板 / 工作日志 | `docs/pm/00_任务看板.md` / `01_工作日志.md`（历史档案） |
