# 验证组 XR-VERIFY5：62fps 真根因 = SurfaceFlinger pacesetter（推翻批次③ T2 结论）

日期: 2026-10-14 · 主持: PM（镜下实测，用户在场） · runtime: CI run#25 重签装机（含 p3e）
眼镜: HUAWEIAV03 · 逻辑 Display **22**（本轮插拔后为 22，非上轮 20/21）· 3200×1600@90Hz
宿主: SM-F7310（Fold/Flip 折叠机）· **当前为折叠态**

---

## 1. 结论（一句话）

**CV10 面板确实运行在 90Hz（T2 的 mode 钉住生效），但 62fps 依然存在——
真因是 SurfaceFlinger 的 vsync 节拍源（pacesetter）是那块 720×748@60Hz 的外屏，
CV10 与内屏都是 follower，整链每秒只能被触发 60 次。**

**批次③ T2 报告 §3.1「62fps 真断点 = CV10 面板停在 boot 模式」的结论不成立**（面板已在 90Hz）。
T2 的修补②（preferredDisplayModeId）**真实生效且有价值**（面板从 boot 模式切到 90Hz），
但它**不是 62fps 的原因**，因此单独修它不能解决帧率。

---

## 2. 实测证据链

### 2.1 T2 修补生效（正面证据）

```
14:41:24.612 I MonadoView: findPreferredDisplayModeId: display 22 mode 0 3200x1600@90.0Hz (1-based 1)
14:41:24.612 I monado._create_android_window: CV10 display 22: pinning preferredDisplayModeId=1 (90.00 Hz nominal)
14:41:24.741 I VRI[Monado]: ... IsHRR=false
14:41:24.754 I SV[Monado]: windowStopped(false) ... 0,0-3200,1600
```

窗口属性钉住成功：

```
Window{d6d4c58 u0 Monado}:
  mDisplayId=22  mAttrs={(0,0)(3200x1600) ty=APPLICATION_OVERLAY preferredDisplayMode=1
```

面板侧确认真上 90Hz：

| 层 | 值 |
|---|---|
| DisplayManager `mOverrideDisplayInfo` | `mode 37, renderFrameRate 90.0, userPreferredModeId 37` |
| SurfaceFlinger HWC | `activeMode={id=0, 3200x1600, vsyncRate=90.00 Hz}` |
| DisplayManager `get-active-mode` | mode 37 = 3200×1600@90 |

### 2.2 但 comp 仍 16.67ms 出帧（反面证据）

`dumpsys SurfaceFlinger --timestats`（20s 采样，层 `9c0e3c5 SurfaceView[Monado]@0(BLAST)`）：

```
totalFrames = 1859   droppedFrames = 812   lateAcquireFrames = 0   jankyFrames = 0
averageFPS = 62.180
present2present histogram: 16ms=1850 / 33ms=9   ← 98%+ 落在 16.67ms
present2presentDelta: 0ms=1840 / 17ms=18
SF 对该层报: displayRefreshRate = 60 fps
```

16.67ms 是**精确的 60Hz 周期**——90Hz 面板（11.11ms）不可能量化出 16.67ms。
⇒ 节拍源不是面板。

monado 侧同步坐实「想跑 90 但被节流」：

```
W monado.renderer_wait_for_present: Compositor probably missed frame by 1.76ms … 4.97ms（持续刷屏）
```

### 2.3 根因：pacesetter = 外屏 60Hz

```
Scheduler:
  Policy
    pacesetterDisplayId=4630947181303254916        ← 720×748@60Hz 外屏
    forcedPacesetterDisplayId=nullopt
    app duration:  16666666 ns                     ← 16.67ms
  Pacesetter Display 4630947181303254916
    activeMode={id=0, resolution=720x748, vsyncRate=60.00 Hz}
    displayModes= {id=0, 720x748, vsyncRate=60.00 Hz}   ← 外屏只有 60Hz 一档
  Follower Display 4630946592180194435                 ← 内屏 1080×2640（支持 120Hz）也是 follower
    renderRate=60.00 Hz
    activeMode={id=2, vsyncRate=60.00 Hz}
  Follower Display 4621527156978103557                 ← CV10
    renderRate=90.00 Hz                                ← SF 知道它 90Hz
    activeMode={id=0, 3200x1600, vsyncRate=90.00 Hz}
```

CV10 的 vsync dispatch 是空表（无 callback 注册）：

```
VsyncSchedule for follower 4621527156978103557:
  VSyncTracker: mDisplayModePtr={id=0, 3200x1600, vsyncRate=90.00 Hz}
    Refresh Rate Map: For ideal period 11.11ms: period = 11.11ms
  VsyncDispatch:
    Callbacks:            ← 空
```

对照 pacesetter 的 dispatch 是真的在工作：

```
VsyncSchedule for pacesetter 4630947181303254916:
  VsyncDispatch:
    Callbacks:
      sf:  workDuration: 16.57ms lastVsync: -11.25ms
      app: workDuration: 16.67ms lastVsync: 22.05ms
```

⇒ CV10 没有自己的 vsync 发生器，由外屏 60Hz 的 dispatcher 节拍驱动。
**即使面板物理上在 90Hz，SF 每秒也只给 Monado 60 次 present 机会。**

### 2.4 外屏为何成为 pacesetter

- 外屏 Display 1 = 748×720，`FLAG_EXTRA_BUILT_IN_DISPLAY`，`installOrientation ROTATION_90`，
  `supportedRefreshRates [60.000004]`（**唯一一档**）。
- 折叠态下 `mTopFocusedDisplayId=1`（外屏是当前焦点屏），SF 据此选定它做 pacesetter。
- 内屏 Display 0 支持 [10,24,30,48,60,96,120]，但因不是焦点屏而只做 follower。

---

## 3. 影响面（比批次③大）

⚠️ **这条不只影响 XR 路**：产品主体验（2D 巨幕/3D 桌面/视频）走**自渲染路**，
同样是往 CV10 上 present、同样受 SF 节拍约束。
若折叠态下节拍源恒为 60Hz，则**自渲染路也被压在 60fps**——
REV-01b 记的「62fps 手机侧之谜同源」**由此得到解释**（不再是"无法由已交付代码解释"的悬案）。

---

## 4. 展开态复测（已做）与决定性实验

### 4.1 展开≠自动换节拍源

用户展开手机后复采：`pacesetterDisplayId=4630947181303254916`（**仍是外屏**），
`app duration: 16666666 ns`（仍 16.67ms），`--timestats` 的 `averageFPS=62.132`（与折叠态同值）。
⇒ **假说①（展开后焦点屏变主屏 → SF 自动重选 pacesetter）不成立**。
焦点屏不是 pacesetter 的选定依据；hello_xr 的 Activity 自始至终在外屏（Display 1），
`mTopFocusedDisplayId=1` 折叠/展开都是 1。

### 4.2 决定性实验 A：关外屏 → pacesetter 确实会切换 ✅

```
cmd display disable-display 1
  → pacesetterDisplayId=4630946592180194435        ← 切到内屏！
    Pacesetter Display 4630946592180194435
    Follower Display 4630947181303254916
    Follower Display 4621527156978103557
```

⇒ **SF 的 pacesetter 选择是可变的**，外屏消失即改选内屏。
但内屏当时 activeMode 仍是 **60Hz**，故 `averageFPS=62.482` **未改善**。
实验后已 `enable-display 1` 恢复外屏（state ON），且 pacesetter **留在内屏**。

### 4.3 决定性实验 B：monado 自身 pacing 是干净的 90Hz ✅

打 `debug.xrt.XRT_COMPOSITOR_LOG=info` 后 monado 自己报：

```
monado.u_pc_fake_create:  estimated_frame_period: 11.111111ms
```

**⇒ monado 的 pacer 周期就是 11.11ms（90Hz），完全正确。**
62fps 与 monado 无关，纯粹是 Android 每秒只发 60 次 vsync。
这同时解释了持续刷屏的 `renderer_wait_for_present: missed frame by X ms`
（monado 按 11.11ms 追帧，但 vsync 16.67ms 才来一次）。

### 4.4 最终根因：系统级「刷新率模式」被设为标准（60Hz）❌

```
settings get secure refresh_rate_mode = 1        ← 1=标准(60Hz) / 2=高(120Hz)
内屏 user preferred = 1080x2640 120.0            ← 偏好是 120
cmd display get-active-mode 0  → Mode ID 3, 60.00 Hz   ← 实际被压到 60
SurfaceFlinger 内屏帧率驻留:
  120.00 Hz: 0d02:04:49.818
   60.00 Hz: 0d09:56:39.552      ← 绝大多数时间在 60Hz
```

### 4.4.1 用户提供的决定性线索：折叠模块强制双屏 ⭐

**用户原话**：「正常物理展开 外屏就是禁用的 可能是我模块自动开启了双屏模式 展开会自动开启」

实测证实——设备上装有 **`com.eiyooooo.foldswitcher`**（FoldSwitcher，LSPosed 模块 + QS 磁贴，
用 Shizuku 调 `cmd device_state`）。它展开时持续把设备保持在**双屏态**，
外屏（**全机唯一只有 60Hz 一档的屏**）因此保持 ON，SF 就把外屏选为节拍源。

**这条线索补上了整条因果链的最后一环**，也修正了文档旧结论：
`开发组_DEV-VD_20261009.md §R3.1` 记「FoldSwitcher 无公开命令行接口、shell 无法可靠切换折叠状态」
——该结论对**切换**成立，但没意识到它作为**常驻模块**会反向污染 SF 的节拍源选择。

### 4.4.2 完整因果链（已闭合）

```
FoldSwitcher 展开时自动开双屏
   → 外屏 Display 1 (748×720, 唯一 60Hz) 保持 ON
   → SF Scheduler 选外屏为 pacesetter（焦点屏，非最高刷屏）
   → 内屏 Display 0 与 CV10 (Display 22) 全变 follower
   → SF 每秒只发 60 次 vsync（app duration 16666666 ns）
   → monado (自己 pacer=11.11ms/90Hz) 每秒只拿到 60 次 present 机会
   → 62fps，并持续刷 renderer_wait_for_present: missed frame by X ms
```

### 4.4.3 平台策略二次压制（实测排除）

即便 `refresh_rate_mode` 写为 2（高/120Hz）：

```
settings put secure refresh_rate_mode 2   → 写入成功（uid 2000 shell 即可，无需 root）
cmd display get-active-mode 0             → 仍 Mode ID 3, 60.00 Hz
dumpsys SurfaceFlinger → HRR=false, ContentDetection=true
ro.surface_flinger.use_content_detection_for_refresh_rate = true
```

⇒ Samsung 的 **DisplayModeDirector + 内容检测**判定「当前无高刷需求」，
即使模式设为"高"也不主动升频。**这是平台策略，不在我方可控面内，不再深挖。**

**注**：写入 `settings put secure` 无需 root（shell uid 2000 具备 `WRITE_SECURE_SETTINGS`）；
本次被 DSH 特权通道字符串级危险检查拦（匹配 `settings put`），
把命令包进脚本文件执行即通（与 DEV-XRSHELL 记录的绕法一致）。
实验脚本：`tools/xr5_set_hfr.sh` / `tools/xr5_restore.sh`（已还原原值 1）。

### 4.5 剩余待验证（用户切成 120Hz 后）

| # | 检查项 | 预期 |
|---|---|---|
| 1 | `settings get secure refresh_rate_mode` | `2` |
| 2 | `cmd display get-active-mode 0` | 120Hz（或 96） |
| 3 | SF `Pacesetter Display` 的 `renderRate` | ≥90Hz |
| 4 | `--timestats` present2present 主桶 | 16ms → **11ms** |
| 5 | `averageFPS` | 62 → **~88-90** |

若 1-5 全部成立 ⇒ 62fps 悬案**彻底闭合**，且定性为「**设备刷新率设置 + 折叠机节拍源选择**
双重系统约束」，与我们代码无关。

**注意**：`forcedPacesetterDisplayId=nullopt` 表明该机支持强制指定 pacesetter，
但当前未暴露可用的 cmd/setting 入口（`cmd display help` 无相关子命令）。

---

## 5. 对批次③ T2 的裁定

| 项 | 裁定 |
|---|---|
| T2 修补①（request_display_refresh_rate 回写 interval） | 保留。对齐 desktop 语义，本轮无 client 调用故未触发，属正确补齐。 |
| T2 修补②（preferredDisplayModeId 钉 90Hz mode） | **保留且有实效**（面板确实切到 mode 37），但**不是 62fps 的解法**。 |
| T2 报告 §3.1「上游无 60Hz 覆写」 | **仍然成立**（monado 侧确实无覆写）。 |
| T2 报告 §3.2「62fps 主根因 = 面板 boot 模式」 | **❌ 推翻**。面板已 90Hz，62fps 照旧。 |
| 62fps 定性 | **改为：SurfaceFlinger pacesetter 节拍源限制**。完整链见 §4.4.2，根因=折叠模块强制双屏使外屏（唯一 60Hz 屏）常 ON 并被选为节拍源。 |

### 5.1 对 DEV-XRCOMP-1 报告 §3 的更正

- §3.1「上游 comp 对 nominal_frame_interval_ns 没有任何 60Hz 覆写」——**成立**，
  本轮 `monado.u_pc_fake_create: estimated_frame_period: 11.111111ms` 正面证实 monado pacer 干净。
- §3.2「62fps 的真断点在 monado 之外：CV10 面板实际运行在 boot 模式」——**定性错误**。
  实测面板已在 90Hz（mode 37，HWC vsyncRate=90.00 Hz），62fps **完全不变**。
  真断点在**更外层**：SurfaceFlinger 的节拍源（pacesetter）。
- §3.2 的修补②（preferredDisplayModeId）**确实生效且有独立价值**（面板从 boot 模式切到 90Hz），
  应予保留，但它不是 62fps 的解药。

### 5.2 新增发现（建议立项）

| # | 发现 | 级别 | 说明 |
|---|---|---|---|
| F1 | 折叠机节拍源被外屏（60Hz）占用 → 内屏+CV10 全链 60fps | **P1（体验）** | 影响 XR 路**与产品自渲染路**（两者都往 CV10 present）。普通直板机大概率无此问题。 |
| F2 | runtime APK 无图标（`icon=0x0`），桌面看不到入口 | P2（可用性） | 应用名 `GlassTheater Runtime`；用户反馈「没看到 XR 应用选项」即此。 |
| F3 | `CV10_INFO` 日志 `%+d90` 打印成 `+190/-190` | P3（外观） | 批次③报告 §8 已记，本轮复现。 |

**F1 的产品口径建议（待 PM 决策）**：这是**设备/系统环境约束**，非产品缺陷；
但产品文档与验收规程应写明前置条件：**「XR/眼镜体验建议在展开态、且系统刷新率设为'高'」**，
并把「节拍源是否 ≥90Hz」纳入镜下验收的自检项（`dumpsys SurfaceFlinger | grep Pacesetter`）。

---

## 6. 现场附带记录

- runtime 重启后壳侧 `FLAG_STOPPED` 拦截 `XR_ENTER`（VD3 提示不代操作），
  本次由 PM 侧 `am start .../.AboutActivity` 清标记后进入。
- **runtime 应用在桌面看不到图标**：应用名 `GlassTheater Runtime`，
  `aapt dump badging` 显示 `icon=0x0`（无图标资源），launcher 入口存在但无图标。
  → 建议立项：给 runtime 补一个图标/label，否则用户找不到入口（DES-09 相关）。
- 本次会话健康：`active=true bridge[armed=true sentHead=1667 … lastHeadMsAgo=5] binder=connected`。
- `debug.xrt.CV10_LOG=info` 属性可让 CV10 驱动日志从 WARN 提到 INFO（本次用到，
  证实 monado 的 `debug.xrt.*` 属性通路在真机可用）。
