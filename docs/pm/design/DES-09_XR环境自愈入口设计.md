# DES-09 XR 运行环境自愈入口设计（用户可见的手动豁免补齐入口）

> 编号：DES-09 ｜ 组：设计组 ｜ 日期：2026-10-13 ｜ 状态：待 PM 评审
> 范围：把「XR 运行环境四项豁免」（后台运行 / 省电白名单 / 活跃度档位 / 悬浮窗授权 × 两个包）做成**诊断与工具中心内一个用户可见的手动入口**：状态怎么显示、点了发生什么、失败怎么引导、边界在哪、怎么验收。
> **本稿只出设计，不含产品代码**；`app/`、`xr/`、`tools/`、`docs/00`、`docs/01` 一律未动。
> 前置依据：`docs/pm/reports/开发组_DEV-XRSHELL_20261013.md`（脚本化已落地，含全部实测事实）、`tools/gt_xr_shell_preflight.sh`（已验证的逻辑基线）、`docs/pm/reports/验证组_XR-VERIFY2_CV10显示接管首验_20261013.md:149`（C4 定级 P0）。
> 配套：`DES-01 §3.3`（白话说人话授权链）、`DES-02 §3`（操作分域铁律）、`DES-03 §9`（诊断中心视觉规范）。

---

## 0. 结论速览

**推荐方案（一句话版）**：在**诊断与工具中心新增一个「XR 运行环境」分组**，卡内一行**人话状态**（`运行环境正常(7/7)` / `运行环境待补齐(N/7)`）+ 一行**手动按钮**（`补齐运行环境`）；点按钮**先就地展开二次确认**（列出将被改动的项与当前值），**再点一次才执行**；执行走**已有的 Shizuku 通道**（`PermShellHolder.exec`，**只依赖 Shizuku、不依赖 root**，不调 `su`、不要求设备 root），**逐项先读后写、写完必回读**、只改本项目两个包、失败逐条给人话引导且**绝不影响主流程**。

**三条关键取舍**：

1. **入口落诊断中心，不落授权页、不落眼镜 tab**：这是**设备侧策略**不是运行时权限（`PermActivity` 是「申请授权」页，语义不合），也不是佩戴中要看的日常信息（眼镜 tab 是控制面，暴露「后台豁免」概念违反 DES-03 克制原则）。诊断中心是**排障域**，受众是进阶用户/排障，正好匹配。
2. **不静默、不自动**：坚守 VD3 产品原则「提示不代操作」（`GlassService.java:869-880` 的 `xrRuntimeStopped` 是同一原则的既有先例——检测到 `FLAG_STOPPED` 只提示、不自动 monkey 拉起）。**重装后自动补齐**这个已否决方向不写入本稿（见 §8 附注）。
3. **壳包不声明 `SYSTEM_ALERT_WINDOW`**：`appops` 只跟踪**清单声明过**的 op，壳包写该 op 是**静默 no-op**（本轮再次实测确认，见 §2.5）。C4 的 window type 2038 只服务 runtime 的 `MonadoView`，**壳包架构上不需要**。→ 该项对壳包显示为**「不适用」而非「失败」**，总数是 **7 项**（不是 8 项）。

**为什么值得做**：现状是「PM 记得就去敲命令」的脆弱态——重装壳包后 SAW 立刻回落 `default`（PM 本轮实测 `rejectTime=+18m` 与重装时刻吻合）。做完之后，**用户自己在手机上点两下就能补齐**，不必等 PM、不必连 adb、不必 root。

---

## 1. 入口形态与落点

### 1.1 落点裁决（四选一）

| 候选落点 | 裁决 | 理由 |
|---|---|---|
| **诊断与工具中心（`DiagnosticsActivity`）新增分组** | **✓ 采纳** | ①受众匹配：本页定位「以诊断为主、开发者工具为辅」（`DES-03:892`），正是排障域；②已有先例：XR 状态行 `diag_xrstate` 已在此页（`activity_diagnostics.xml:137-145`，`DiagnosticsActivity.java:96-105`），环境缺失与 XR 起不来是同一条排障动线；③零新页面，符合「收纳进单一入口」定案 |
| `PermActivity`（授权管理页） | ✗ 否 | 语义错位：`PermActivity` 是**运行时权限**的申请页（USB/媒体/Shizuku，`PermActivity.java:147-179`），每行形态是「状态 + 申请钮」。本设计操作的是**设备侧 appops/Doze/bucket 策略**，既不是 `requestPermissions` 能申请的东西，也不该和「视频列表读取」并列——会误导用户以为「点了就会弹系统授权窗」 |
| 「眼镜」tab（设备页） | ✗ 否 | ①`DES-03:193` 明确定案「配置页没有 amber 主按钮」，设备 tab 是**日常控制面**；②「后台豁免」属工程概念，出现在每日页面违反克制原则（同类先例：`PermActivity.java:59-61` 的白话引导头就是把技术词挡在页面的折叠区里）；③眼镜 tab 无此域的状态位可承载 |
| 新建独立页面 | ✗ 否 | `DES-03 §9.0:889` 已定案「6 个工具页收纳为设置 tab 单一入口」，反向再加一个页面违背同一原则 |

### 1.2 页面结构与视觉（对齐 `DES-03 §9.1`：苹果式分组列表）

在 `app/res/layout/activity_diagnostics.xml` 的 `ScrollView` 内容**最顶部**（即 `:20` 的「眼镜」`SectionHeader` **之前**）新增一个分组：

```
诊断与工具                          ← GT.LargeTitle（现状 :17-18）

XR 运行环境                          ← 新增 GT.SectionHeader
┌─ bg_card ────────────────────────────────────────────┐
│ 运行环境自检                                  ▸      │  ← diag_xrenv_state（GT.DiagRow）
│ 运行环境正常                                          │     L1 GT.Body(语义色:S 成功/W 待补/T 灰)
│ 后台运行 2/2 · 省电白名单 2/2 · 活跃度 2/2 · 悬浮窗 1/1│     L2 GT.Footnote(仅计数,无术语)
├──────────────── GT.Hairline ─────────────────────────┤
│ 补齐运行环境                                  ▸      │  ← diag_xrenv_fix（GT.DiagRow）
│ 手动执行 · 幂等 · 仅本应用两个包                      │     GT.Body + GT.Caption
└──────────────────────────────────────────────────────┘

眼镜                                 ← 现状 :20-25，原样不动
```

**为什么放最顶部（而非塞进「眼镜」组内）**：这是**全链最上游的前置条件**——runtime 起不来的话，本页下面所有「眼镜」测试卡/上镜自检/XR 桥状态**全部无意义**；`DES-03 §9.1` 的分组原则是「按域」，而「设备策略/运行环境」是一个**独立于眼镜设备是否在场的新域**（它作用于两个包的包级策略，眼镜不插时同样需要成立）。塞进「眼镜」组会同时破坏「按域分组」与「前置条件置顶」两条。

> 备选（未采纳，供 PM 对比）：把两行插在 `diag_xrstate`（`:137-145`）之后，理由是与 XR 状态行相邻。不采纳的原因：XR 桥状态行是**会话态**（XR 开着才有内容），而运行环境是**包级静态态**（任何时候都成立），两者生命周期不同，混在一组会让「这一组现在到底指什么」变模糊。

### 1.3 用户看到的完整流程

```
① 用户发现 XR 起不来 → 设置 → 诊断与工具
② 页面打开 → 顶部「运行环境自检」行显示「检查中…」→ 约 1-3s 后出结果
      ├─ 正常：L1「运行环境正常」绿色 gt_success  + L2 计数「后台运行 2/2 · 省电白名单 2/2 · 活跃度档位 2/2 · 悬浮窗 1/1」
      └─ 待补：L1「运行环境待补齐」琥珀色 gt_warning + L2 计数（未达项计数下降）
③ 点「补齐运行环境」→ 就地展开一段确认区（不是弹窗，理由见 §1.4）
      显示：「将把以下 2 项改为允许（其余已正常，不会改动）：
              后台运行限制（Runtime）
              省电白名单（Runtime）
              [确认执行]  [取消]」
④ 点「确认执行」→ 行变「正在补齐…」→ 完成后
      L1「运行环境已补齐」 + L2 全满 + toast「已补齐 2 项」 + logcat tag GtXrEnv 留痕
⑤ 若 Shizuku 未就绪 → 展开的确认区直接换成引导文案 + [去开启] / [去授权]（见 §4）
```

### 1.4 为什么是「就地展开二次确认」而不是系统弹窗

**实测事实**：全项目 `app/src/` 内**零 `AlertDialog` / 零 `Dialog`**（grep 结果为空），现有交互全部是「行内态切换 + Toast」。引入系统弹窗会是一次**新的交互范式**，违反「沿既有先例」的项目纪律。

**更重要**：本操作是**写系统设置**，必须让用户在按下前**看清要改什么**。「就地展开」比弹窗更好的地方在于：确认区里可以**同时列出「当前值 → 目标值」与「哪些项已经正常、不会被碰」**，用户能逐条核对；而且它天然支持**幂等重入**（再点一次收回去）。

**红线对照**：用户必须「明确点击→再明确点击」两次，不存在任何静默路径。

---

## 2. 状态可见性（分三层，分寸在此界定）

「诊断页面向进阶用户/排障」与「普通用户可能误入」这两个目标同时成立，所以**不能一刀切**。设计为**三层递进**，默认只给前两层，技术细节在第 3 层（展开区之后）。

### 2.1 L1 结论行（一眼可读，零术语）

| 条件 | 文案 | 颜色 |
|---|---|---|
| 全部适用项达标 | `运行环境正常(7/7)` | `gt_success` `#30D158` |
| 有待补项 | `运行环境待补齐(N/M)`（N=达标项数，M=适用项总数） | `gt_warning` `#FFD60A` |
| 通道未就绪（无法检查） | `无法检查` | `gt_text_tertiary` `#8E8E93` |
| 正在检查/补齐 | `检查中…` / `正在补齐…` | `gt_text_secondary` |

> 分子只数**适用且达标**的项。常见态（两包都在）分母 M=7；**M 必须实时算出、不得写死**（runtime 未安装时 M 会下降，见下）。L1 的 `(N/M)` 与 §2.2 的分项计数、§2.3 的明细同源，三者必须始终自洽。

**判据（重要，口径来自 DEV-XRSHELL §2.3-4）**：
- **只统计「适用项」**，两类不入分母、不报失败：①**包未安装** → 该包 4 项全「不适用」（先例 `GlassService.java:862-867`）；②**壳包 `SYSTEM_ALERT_WINDOW`** → 清单未声明，appops 写不进（§2.5 实测），本包架构上不需要。
- 因此分母在 **7**（两包都在、仅壳包 SAW 不适用）到 **3**（仅壳包在）之间浮动；**L1 的 `(N/M)` 必须用实时算出的 M**，不得写死 7。§2.2 的 L2 计数与 L3 明细同理。
- **达标 = 「不劣于目标」**，不是「恒等于目标」。bucket 判据是**数值 `<= 10`**（AOSP 常量 `EXEMPTED=5 / ACTIVE=10`），系统已给更强档位 5 时**保持不动**，绝不降级回 10。

### 2.2 L2 摘要行（分项计数，仍无术语）

GT.Footnote，紧随 L1：

```
后台运行 2/2 · 省电白名单 2/2 · 活跃度档位 2/2 · 悬浮窗 1/1
```

- 只显示**计数**，不显示 `appops`/`bucket`/`deviceidle` 这些词。
- 「活跃度档位」是 `standby bucket` 的人话译名；「省电白名单」是 Doze whitelist 的人话译名。

### 2.3 L3 技术明细（点「补齐运行环境」展开后才出现）

面向排障，给足细节。每项一行，`GT.Mono`（`styles.xml:61-67`，12sp monospace / `gt_text_tertiary`）：

```
Runtime 包 com.vrglass.glasstheater.xr
  后台运行      RUN_ANY_IN_BACKGROUND   allow      已达
  省电白名单    deviceidle whitelist    在名单     已达
  活跃度档位    standby bucket          5          已达(强于 active=10)
  悬浮窗        SYSTEM_ALERT_WINDOW     allow      已达
壳包 com.vrglass.glasstheater
  后台运行      RUN_ANY_IN_BACKGROUND   allow      已达
  省电白名单    deviceidle whitelist    在名单     已达
  活跃度档位    standby bucket          5          已达(强于 active=10)
  悬浮窗        SYSTEM_ALERT_WINDOW     —          不适用(清单未声明，本包不需要)
```

**分寸说明（为什么这么切）**：
- **L1 给人话**：普通用户误入时看到「运行环境正常」不会恐慌，也不会问「什么是 appops」。
- **L3 给全细节**：诊断页存在的意义就是「不用连 adb 也能看清设备态」。`DES-03 §9.2` 的副行风格本就是「技术参数直接写在副行」（如 `IMU 测试 / 头动追踪 · 956Hz`、`恢复出厂参数 / Hmd.dll 四参数 k=0.9857,…`，`activity_diagnostics.xml:60,326`）——**本页先例就是给技术值的**，所以 L3 泄露术语不仅允许，而且是与既有风格一致。
- **中间层 L2 的计数**是给「懂一点但不排障」的人：一眼知道「有几项、哪一类缺」，不必读原始值。

### 2.4 何时重新检查（避免无谓 exec）

`PermActivity` 用 3s 轮询（`PermActivity.java:270-280`），但**本设计不照抄**：`PermActivity` 读的是本地权限态（廉价），而本检查要**逐项 spawn shell 进程**（约 8-16 次 `newProcess`），3s 轮询是浪费。

| 触发时机 | 动作 |
|---|---|
| 进页 `onCreate` | **一次**完整检查（后台线程） |
| 用户点「运行环境自检」行 | 重新检查一次（手动刷新口） |
| 补齐执行完成 | 自动重新检查并刷新 L1/L2/L3 |
| `onResume` | **不**自动重查（避免每次返回都跑 exec）；仅当页面曾离开超过 30s 时补查一次 |

### 2.5 支撑本设计的实测事实（本轮亲自复核，非引用）

| 事实 | 复核命令 | 结果 |
|---|---|---|
| 两包后台运行均 allow | `cmd appops get <pkg> RUN_ANY_IN_BACKGROUND` | 均为 `allow` |
| 两包均在 Doze 白名单 | `cmd deviceidle whitelist \| grep glasstheater` | 2 条（10339 / 10349） |
| 两包 bucket 均为 5(EXEMPTED) | `am get-standby-bucket <pkg>` | 均为 `5`（**强于**任务书要求的 `active=10`） |
| runtime SAW = allow | `cmd appops get …xr SYSTEM_ALERT_WINDOW` | `allow; duration=+12m28s714ms` |
| **壳包 SAW = default 且写不进（静默 no-op）** | 写后回读 | 写入 `rc=0` **无任何回显**，回读仍为 `default` → 证实「不适用 ≠ 失败」 |
| **壳包清单确未声明 SAW** | `dumpsys package …glasstheater \| grep -c SYSTEM_ALERT_WINDOW` | `0`（runtime 为 `1`） |
| **命令族本身不需要 root** | `su 2000 -c 'cmd appops set … RUN_ANY_IN_BACKGROUND allow'` | `rc=0`，回读一致 → 证明**该命令不需要 root 权限**（注：此实验证明的是「命令的权限面」，**非**「用户 Shizuku 的运行模式」；后者按用户定调不属于我方约束面） |

> 本轮对设备只做了**同值写入**（写入目标值与当前值相同，设备状态零变化），复核前后状态逐项一致。

---

## 3. 操作流（逐步执行序）

### 3.1 前置：通道三态（fail-closed）

执行前**必须先判 Shizuku 三态**，未就绪则**直接不执行**、不写任何东西（fail-closed，与脚本 `detect_channel()` `gt_xr_shell_preflight.sh:130-152` 同纪律）：

| 态 | 判定 | UI |
|---|---|---|
| 0 服务未运行 | `!PermShellHolder.pullBinder(ctx)` | 展开区显示引导 + `[去开启]` |
| 1 运行未授权 | `Shizuku.checkSelfPermission() != GRANTED` | 展开区显示引导 + `[去授权]` |
| 2 就绪 | 上面两条均通过 **且** `PermShellHolder.svc(ctx) != null` | 正常执行 |

**复用既有白话说人话先例**，不新造词：`GlassService.java:236-242`（`shizukuGuideTip()`：三态白话文案）、`:243-251`（`shizukuState()` 三态判定）、`PermActivity.java:162-175`（同样的三读取判定）、`PermActivity.java:299-304`（`openShizukuApp()` 跳转）。

### 3.2 执行序（严格顺序 + 理由）

```
[0] 通道三态判定                  ← 未就绪则终止，零写入
[1] 逐包循环：runtime 优先，其次壳包
        ↑ 理由：runtime 是 bindService 被 MARs 拦截的一方（XR-BRINGUP1 定性的根因），
           先把它的通道救活，后面的项才有意义
[2]  每包内四项，固定顺序：
     (a) 后台运行 RUN_ANY_IN_BACKGROUND      ← 最决定性：直接治 bindService 被拦
     (b) 省电白名单 deviceidle whitelist      ← 同类后台豁免，次决定性
     (c) 活跃度档位 standby bucket            ← 档位抬升，配合 (a)(b)
     (d) 悬浮窗 SYSTEM_ALERT_WINDOW           ← C4 的 window type 2038 前置；
                                                只在 (a)(b)(c) 成立后才能体现价值
[3]  每一项内部固定四步：
     ① 前置适用性判定 → 不适用则**记「不适用」并跳过**（既不计入分母、也不报失败）：
        · 包未安装 → 该包 4 项全部「不适用」（先例：GlassService.xrRuntimeInstalled :862-867）
        · 仅 SAW → dumpsys 查清单是否声明；未声明则「不适用」
          （壳包即此类：DEV-XRSHELL §1.5 实证 + 本轮复核，见 §2.5）
     ② 读当前值
     ③ 判定：已达 → 记「已达」并**跳过写入**（幂等核心）；未达 → 写入
     ④ **写后回读**：以回读值判成败，绝不信任 rc
[4] 单项失败 → **不中断**，继续下项，逐条收集结果
        ↑ 理由：部分修复仍有价值（如只有 SAW 缺，补齐 SAW 就能止住 runtime 崩溃）；
          逐条报比一句「失败」可行动
[5] 汇总 → 回读复核 L1/L2/L3 → toast 摘要 → logcat 留痕
```

### 3.3 幂等性保证

1. **先读后写**：任何已达标的项**根本不发写命令**（不是「写了也没事」，是**不写**）。
2. **不降级**：bucket 判据 `<= 10`；系统已给 5 时明确记录「强于目标，保持不动」（`gt_xr_shell_preflight.sh:277-290` 同款）。
3. **非破坏**：只做 `allow` / 加白名单 / 抬档。**不卸载、不 force-stop、不撤销任何既有授权、不改任何无关设置**。
4. **可重复**：连点两次结果一致（第二次全「已达」，零写入）。
5. **无通配**：包名硬编码 2 个（复用 `GlassService.XR_RUNTIME_PKG` `:828` 与 `ctx.getPackageName()`），**无批量、无 glob**。

### 3.4 回读确认（不可省略）

| 项 | 读命令 | 值解析要点 |
|---|---|---|
| 后台运行 / 悬浮窗 | `cmd appops get <pkg> <OP>` | 取 `OP:` 之后到 `;` 之前的 token。**注意两种回显形态**：`OP: allow` 与 `Uid mode: OP: ignore`（本轮实测 CAMERA 即后者），解析须都覆盖 |
| 省电白名单 | `cmd deviceidle whitelist` | 匹配 `,<pkg>,` 子串（`gt_xr_shell_preflight.sh:245` 同款） |
| 活跃度档位 | `am get-standby-bucket <pkg>` | **只接受「纯数字单行」**。实测对不存在包返回**含数字的错误栈且 rc=255**（`Cannot get standby bucket for non existent package`），必须排除（`gt_xr_shell_preflight.sh:279-284` 同款防护） |

**「静默 no-op」是必须靠回读才能抓到的失败模式**——本轮复现：壳包写 SAW `rc=0` 且 stdout 为空，回读仍 `default`。若信任 rc 就会**误报成功**。这正是「写后必回读」的存在理由（`DEV-XRSHELL §2.3-2`）。

### 3.5 失败的人话引导（逐类）

| 失败情形 | 用户看到（白话） | 追加动作 |
|---|---|---|
| Shizuku 未运行 | 「补齐运行环境需要先开启免操作通道：请打开 Shizuku 应用启动服务（一次启动，长期有效）」 | `[去开启]` → `getLaunchIntentForPackage("moe.shizuku.privileged.api")`（`PermActivity.java:299-304` 现成形态） |
| Shizuku 未授权 | 「请在「授权管理」页允许 GlassTheater（一次授权永久有效）」 | `[去授权]` → 跳 `PermActivity` 或原地 `requestPermission` |
| 单项写入后回读未变 | 「「后台运行限制（Runtime）」未能生效（命令已执行但状态未变）」+ 该行原始回显收进 L3 | 其余项结果照常显示 |
| 通道整体异常/超时 | 「补齐未完成：免操作通道无响应。已改动的项不受影响，可稍后重试」 | 重试入口即本行按钮 |
| 命令被拒（SecurityException 等） | 「当前通道没有修改权限。请确认 Shizuku 服务为「运行中」后重试」 | — |
| **任意异常** | **不得崩溃、不得阻塞**：全部 `try/catch(Throwable)` 兜住，后台线程捕获后只回一个「失败」结果对象 | 页面其余功能照常 |

---

## 4. 与 Shizuku 的关系（三态完整设计）

> **【PM 裁定 2026-10-13｜文案口径冲突已裁决】**
> 本稿 §3.1（引用 `GlassService` 技术原文，含「Shizuku」字样）与本节（产品文案不出现「Shizuku」）存在冲突。**裁定：以本节为准——产品可见文案统一用白话译名「免操作通道」，不出现「Shizuku」。**
> **依据**：①本项目既有产品原则 = **去术语**（`DES-03` 苹果式极简视觉规范；`XrEnvFix.java:67` 已落实「产品可见文案零术语：不出现 Shizuku/shell/uid/appops/bucket/deviceidle/Doze」）②诊断页虽面向进阶用户，但**L1/L2 是人话层**，术语仅允许出现在 **L3 技术明细**（`GT.Mono`）③既有 `activity_diagnostics.xml:229/247` 中出现的「需眼镜+Shizuku」是**旧文案**，不构成应当沿用的先例——本次新分组按新口径执行。
> **施工落点**：DES-09 A 批已按此执行（`XrEnvFix.java:71` 文案=「补齐运行环境需要先开启免操作通道：请打开免操作通道应用启动服务」），**无需回改**。


| 态 | 页面表现（L1） | 展开区内容 | 可点 |
|---|---|---|---|
| **未运行** | `无法检查` + `需要先开启免操作通道` | 白话引导 + `[去开启]`（跳 Shizuku App） | 只 `[去开启]`，**执行按钮置灰/换成引导** |
| **未授权** | `无法检查` + `请在授权页允许 GlassTheater` | 白话引导 + `[去授权]` | 只 `[去授权]` |
| **就绪** | 正常出 `运行环境正常/待补齐(N/M)` | 技术明细 + `[确认执行]` / `[取消]` | 全部 |

**措辞硬约束（沿 DES-01 §3.3「不出现的词」）**：产品可见文案**不出现** `Shizuku`、`shell`、`uid`、`appops`、`bucket`、`deviceidle`、`Doze`。→ 但 §2.3 的 **L3 技术明细是唯一豁免**：那里是排障区，`DES-03 §9.2` 先例（`956Hz` / `Hmd.dll 四参数` 直接写在诊断页副行）支持它给原始值。**分界线：L1/L2 与按钮、引导文案零术语；L3 展开区可给命令级细节。**

**「一次授权永久有效」这句要保留**：它是 DEV-VD3 已定稿的白话（`GlassService.java:239`），用户已建立认知，不重造。

---

## 5. 边界与红线

| # | 红线 | 本设计的处置 | 自检 |
|---|---|---|---|
| 1 | 只改本项目两个包 | 包名硬编码 2 个：`GlassService.XR_RUNTIME_PKG`（`GlassService.java:828`）+ `ctx.getPackageName()`。**无 glob、无批量、无第三方包、无全局 settings** | ✅ |
| 2 | 不静默执行 | 进入页面**只读**；写入需**两次明确点击**（展开 + 确认）。无任何 `onCreate/onResume/Service` 自动写路径 | ✅ |
| 3 | 只依赖 Shizuku（不依赖 root） | 走 `PermShellHolder.exec`（`PermShellHolder.java:34-55`，经 `IShizukuService.newProcess`）。**不调用 `su`**、不依赖 KernelSU、不要求设备 root。执行身份取决于用户的 Shizuku 模式，**不属于我方约束面**；与 `docs/00 §7.3`「运行时零 root 依赖」的**意图**一致（该原则的准确表述=只依赖 Shizuku 能力） | ✅（本轮实测该命令族在非 root 身份下可写） |
| 4 | 失败不阻塞主流程 | 全部在后台 `Thread`（先例 `PermActivity.java:182-195` 的 `su-test` 线程）；`try/catch(Throwable)` 兜底；失败只改文案，**不抛异常、不崩溃、不禁用其他卡片** | ✅ |
| 5 | 不降级、不破坏 | bucket `<=10` 判据；只 allow/加白名单/抬档；不 uninstall / 不 force-stop / 不撤销既有授权 | ✅ |
| 6 | 不新增系统权限 | **不改 `AndroidManifest.xml`**、**不给壳包加 `SYSTEM_ALERT_WINDOW`**（加了也无收益——C4 只服务 runtime 的 `MonadoView`，`DEV-XRSHELL §5.1` 已论证，本稿裁定不采纳 (b) 路） | ✅ |
| 7 | 提示不代操作（VD3 原则） | 补齐成功后**不自动重进 XR 会话**，只提示「已补齐，请重新进入 XR 会话」；检测到缺失**只提示**，与 `GlassService.xrRuntimeStopped`（`:869-880`）同原则 | ✅ |
| 8 | 禁 lambda / 匿名内部类 | 新增代码全部匿名内部类 + 显式 `Runnable`（`VrController.java:31` 注释明示的管线硬约束，`DES-02:169`） | ✅（实施批 grep 复核） |
| 9 | 不新增 public static 可变字段 | 状态经只读方法返回；运行态用局部变量/私有字段（VER-02 刹车令，`GlassService.java:898-899`） | ✅ |
| 10 | 权威文档/看板只读 | 本稿为唯一新建物；`docs/00`/`docs/01`/看板/日志/`app/`/`xr/`/`tools/` 零改动 | ✅ |

---

## 6. 施工拆解建议（若 PM 批准）

> **只给建议，不含实现代码。** 落点全部是**加法**（新文件 + 布局加行 + 一个 Activity 内增绑定），**不触碰任何高风险类**（`VrGlRenderer` / `GlassService.reconcile` / 4s 稳定窗 全零触碰）。

### 6.1 建议的三个批次

> **【PM 裁定 2026-10-13｜L3 明细归批调整】**
> 本稿原把 **L3 技术明细**列在**批次 B**（见下方 B 表第三行），但**批次 A 已实现 L3**（零写入风险，且 §7.2 的 B1/B2/B3 验收本就要求 L3 可读）。
> **裁定：接受 L3 归批次 A**——理由：①L3 是**只读渲染**，不含任何写入，与 A 批「零写入」红线不冲突；②提前交付即可让排障者**不连 adb 就看到四项豁免的技术明细**，价值前置；③避免「A 批交付了却因 L3 缺失卡验收」的返工。
> **对批次 B 的影响**：B 批仍负责 **L3 在写入后的「回读刷新」**与**二次确认容器**，但**不必再新建 L3 渲染**（复用 A 批产物）。下方 B 表第三行据此调整口径。

**批次 A（只看不写，先落地可见状态）**
| 项 | 内容 | 风险 |
|---|---|---|
| 新增 `app/src/com/vrglass/glasstheater/XrEnvFix.java` | 只读能力：`check(ctx)` 返回结构化的 7 项状态（含「不适用」）；包名常量复用 `GlassService.XR_RUNTIME_PKG` | 低（新文件，无副作用） |
| `activity_diagnostics.xml` | 顶部新增「XR 运行环境」分组：`diag_xrenv_state`（状态行）+ `diag_xrenv_fix`（按钮行，批次 A 可先置灰或仅显示「自检」） | 低（纯布局） |
| `DiagnosticsActivity.java` | 绑 `diag_xrenv_state`，后台线程跑 `check()` → 刷 L1/L2 + toast | 低（同页既有 `diag_xrstate` 形态） |

→ 批次 A 交付即可让 PM/用户**不连 adb 就看到四项豁免的真实状态**，本身就有排障价值，且**零写入风险**。

**批次 B（写入路径）**
| 项 | 内容 | 风险 |
|---|---|---|
| `XrEnvFix.java` 增 | `apply(ctx, callback)`：§3.2 的逐步执行序 + §3.3 幂等 + §3.4 回读 + §3.5 失败分类；结果对象逐项返回 | 中（写系统设置——但幂等+回读+仅两包已收敛风险面） |
| `DiagnosticsActivity.java` 增 | 就地展开二次确认区（垂直 `LinearLayout` + 两钮）；`[确认执行]` 起后台线程；`[取消]` 收起 | 低 |
| `activity_diagnostics.xml` 增 | 插在 `diag_xrenv_fix` 之下的默认 `GONE` 确认容器（L3 `GT.Mono` 明细 + 两钮） | 低 |

**批次 C（可选，免 UI 出口 + 单测）**
| 项 | 内容 | 依据 |
|---|---|---|
| `xr/XrDiagReceiver.java` 增动作 | `XR_ENVCHECK` / `XR_ENVFIX`（无参白名单幂等）→ adb 免 UI 检查/补齐 | 与 `VD_TEST` / `XR_ENTER` 同款三通道惯例（`XrDiagReceiver.java:20-40`、`DES-07 §7.2`） |
| 新增 `app/tests/.../XrEnvParseTest.java` + `tools/run_tests.sh` 加一行 | 纯 JVM 可测部分：appops 两种回显形态解析、`Uid mode:` 前缀、bucket 错误栈排除、`<=10` 达标判定、「不适用」不计入分母 | `XrEnumGateTest` 同类先例（`run_tests.sh:42`） |

### 6.2 是否需要改 Manifest / 资源

| 项 | 结论 |
|---|---|
| `AndroidManifest.xml` | **不需要改**。不新增权限（走既有 Shizuku 通道）；批次 C 若加 `XR_ENVCHECK/XR_ENVFIX` 动作，需在 `XrDiagReceiver` 的 `intent-filter` 补两行 action（同 `:103-115` 形态） |
| 新增 style | **不需要**。复用 `GT.DiagRow` / `GT.Body` / `GT.Footnote` / `GT.Caption` / `GT.Mono` / `GT.Hairline` / `GT.Button.Ghost` |
| 新增 drawable | **不需要**。复用 `bg_card` / `ic_chevron` |
| 新增 id | 建议 `diag_xrenv_state` / `diag_xrenv_fix` / `diag_xrenv_confirm` / `diag_xrenv_detail` |

### 6.3 与 `tools/gt_xr_shell_preflight.sh` 的关系（建议）

脚本头注释（`:8-11`）已自我定位为**「开发/装机/排障期的调试辅助工具，不是产品自愈机制」**，并指向本设计（`DES-09_*`）。本设计与该定位**互补不重复**：

- **产品内入口（本稿）**：用户在手机上点，经 Shizuku 通道执行，**只依赖 Shizuku、不依赖 root**，仅碰本项目两个包。
- **脚本**：装机/CI/排障期在终端跑，覆盖面同、逻辑同源。
- **建议（供 PM 决策）**：①两者**共享同一套判据口径**（`<=10` 不降级、SAW 不适用≠失败、写后回读）——建议把口径写进代码注释互相引用，避免将来单边漂移；②**不建议**把脚本塞进 `build.sh`（构建机 ≠ 目标设备），与 `DEV-XRSHELL §4` 结论一致；③`tools/` 脚本**本次不改**（超出本任务红线）。

---

## 7. 验收清单

> 标注：**[无镜]** = 不需要戴眼镜即可验（本设计**绝大部分落在此类**——豁免是设备侧包级策略，与眼镜是否在场无关）；**[插镜]** = 必须真机+眼镜。

### 7.1 编译与回归 [无镜]
- [ ] A1 `bash app/build.sh` 全链过（aapt → ecj → d8 → zipalign → apksigner），0 error
- [ ] A2 `bash tools/run_tests.sh` 全绿；若实施批次 C，`XrEnvParseTest` pass 且总数 +N
- [ ] A3 `grep -rn "su\b\|Runtime.getRuntime().exec" app/src/.../XrEnvFix.java` → 无 `su` 依赖（红线 3）
- [ ] A4 `grep -rn "lambda\|->" app/src/.../XrEnvFix.java` → 无 lambda（红线 8）

### 7.2 只读检查正确性 [无镜]
- [ ] B1 当前设备态下进页 → L1 显示 `运行环境正常(7/7)`，L3 明细与外部 `cmd appops get` / `cmd deviceidle whitelist` / `am get-standby-bucket` 输出**逐项一致**
- [ ] B2 壳包 SAW 行显示 `— 不适用(清单未声明，本包不需要)`，**且不计入分母**（分母是 7 不是 8）
- [ ] B3 bucket 显示为 `5` 且标注 `已达(强于 active=10)`，无任何写入发生
- [ ] B4 注入不存在的包名/断网等异常路径 → 显示「无法检查」，**不崩溃**

### 7.3 幂等与零写入 [无镜]
- [ ] C1 全达标状态下点「补齐」→ 展开确认区显示「全部已正常，无需改动」；`[确认执行]` 后 L3 全部 `已达`，**外部复核四项值零变化**
- [ ] C2 连续执行两次 → 第二次结果与第一次一致，无重复写入

### 7.4 真实自愈闭环 [无镜]（**关键，完全不需要眼镜**）
- [ ] D1 **人为破坏**：`cmd appops set …xr RUN_ANY_IN_BACKGROUND ignore` + `cmd deviceidle whitelist -…xr` → 进页 L1 显示 `运行环境待补齐(5/7)`、L3 两行标「未达」
- [ ] D2 点「补齐」→「确认执行」→ L1 变 `运行环境正常(7/7)`；**外部** `cmd appops get` = `allow`、白名单计数恢复 → **自愈闭环成立**
- [ ] D3 **破坏 bucket**（`am set-standby-bucket …xr rare`）→ 补齐后回读 `<=10`；若系统给回 5 则记录「保持不动」而非降到 10
- [ ] D4 **破坏 runtime SAW**（`cmd appops set …xr SYSTEM_ALERT_WINDOW default`）→ 补齐后回读 `allow`
- [ ] D5 **壳包 SAW 白名单外写**：确认补齐流程**对壳包 SAW 根本不发写命令**（L3 恒「不适用」）
- [ ] D6 人为断掉 Shizuku（停止服务）后进页 → L1 `无法检查` + 引导文案 + `[去开启]` 可跳转；**全程零写入、零崩溃**
- [ ] D7 执行中途停掉 Shizuku（破坏通道）→ 逐项结果照常返回，失败项给人话，**App 不崩**
- [ ] D8 logcat `-s GtXrEnv` 能看到逐项「已达/写入/回读/不适用」的完整留痕

### 7.5 XR 端到端因果链 [无镜可到 READY，插镜才可看画面]
> 依据：`docs/pm/01_工作日志.md:660`（无镜回退实证：CV10 不在场时 `xr init ok` + compositor 出帧）。故「豁免生效 ⇒ runtime 能起」这一步**可以在无镜下验到 bind/READY**。
- [ ] E1 [无镜] 破坏豁免 → `XR_ENTER` → 预期复现 `bind MonadoService: ok=false`（logcat `XrSession`）；经本入口补齐 → 重进 `XR_ENTER` → `ok=true` → `MonadoService connected(binder=true ping=true)` → `XR_READY`（`mXrActive=true`）
- [ ] E2 [插镜] 补齐后插镜进 XR 会话 → CV10 画面接管正常、`xrstate overlay=granted`
- [ ] E3 [插镜] 重装壳包 → SAW 回落 `default`（复现 PM 实测）→ **用户自己在该入口点两下补齐** → runtime 不崩（对照 `XR-VERIFY2` C4 的 `BadTokenException` 症状消失）
- [ ] E4 [无镜] 补齐后**不自动**重进 XR 会话（只提示），符合红线 7

---

## 8. 诚实边界：设计判断 vs 依赖未来验证

### 8.1 属于本稿设计判断（尚未实测）
1. **「就地展开二次确认」优于系统弹窗**——理由基于「项目零 Dialog 先例」的 grep 事实 + 透明度（可逐条列「当前值→目标值」）。**未做可用性实测**。
2. **落点=诊断中心最顶部**——基于 `DES-03 §9.1` 分组原则与「前置条件置顶」的推理，**未做用户走查**。
3. **L1/L2/L3 三层分寸**——基于诊断页「受众是进阶用户/排障」的定位（任务书给定）与 `DES-03 §9.2` 既有「副行给技术值」先例。三层具体文案**待 PM 审定**。
4. **不照抄 `PermActivity` 的 3s 轮询，改为进页一次+手动刷新**——基于 exec 成本（8-16 次进程 spawn）的估算，**实际耗时未实测**（见 8.2）。
5. **壳包不加 `SYSTEM_ALERT_WINDOW`**——采纳 `DEV-XRSHELL §5.1` 的判断 (a)（C4 只服务 runtime 的 `MonadoView`）。若 PM 认为壳包将来需要悬浮窗，须另开 `app/` 清单变更任务。

### 8.2 依赖未来验证（本稿明确不假装已知）
1. ~~**uid 2000 下 appops 写路径**~~ → **【PM 2026-10-13 裁定：此边界已不再是我方前置条件，降级为背景说明】** 用户定调「不管 Shizuku 是 adb 还是 root 模式，只要能成功执行就行，我们只依赖 Shizuku 执行」。故**不再要求"App 内发起"的对照实验**（见本节下方 PM 评审补注）。
   - 背景（保留知情）：本机 `shizuku_server` 实测以 `root` 运行（`ps` 显示 uid=0），故 App 经 `PermShellHolder.exec` 发起的命令**继承该身份**。用户环境可能不同（普通 adb 模式），**但这不改变我方设计**：只依赖 Shizuku 能执行，失败则报错引导。
   - 已实测成立的部分：`su 2000 -c` 下 appops/deviceidle/bucket 三项**写面 rc=0 且回读一致**，证明**命令本身不需要 root 权限**。

> **【PM 评审补注 2026-10-13｜用户定调，取代此前的"对照实验"要求】**
>
> **用户口径（原文）**：「我们不用管用户的 shizuku 是 adb 模式还是 root 模式，只要能成功执行就行，我们只依赖 shizuku 执行」。
>
> **据此裁定**：
> 1. **我方只依赖「Shizuku 能力」本身**——不依赖 KernelSU、不调 `su`、不要求设备 root；**用户以何种模式启动 Shizuku（adb / root）不属于我方的约束面**。命令能成功执行即成立；失败则报错 + 引导，**不去探测/适配其运行模式**。
> 2. **此前 PM 补注中「批次 B 开工前必须做 root/adb 模式对照实验」的要求，予以撤销**——那是把「用户环境差异」错当成了「我方前置条件」。**批次 B 无需此实验，可直接按 A→B→C 推进。**
> 3. **§1 措辞修正**：不再写「`PermShellHolder.exec`（uid 2000，零 root）」这种把身份写死的表述（真机上该通道身份取决于用户的 Shizuku 模式，可能是 root）；改为「经 **Shizuku 通道**（`PermShellHolder.exec`）执行」。原则表述统一为「**只依赖 Shizuku，不依赖 root**」。
>
> **本项目既有实证（同通道早已在成功执行特权操作）**：`ShellService.createTrustedDisplay`（需 `ADD_TRUSTED_DISPLAY`，实机跑通）、`ShellService.grantGlassUsb`（需 `MANAGE_USB`，在用）。二者权限面**不低于** `cmd appops set`——**同一通道没理由开不了更简单的锁**。故本设计不新增任何通道能力假设。
>
> **必须保留的工程纪律（与模式无关）**：**写完必回读**。因为 `cmd appops set` 对**包清单未声明的 op** 会**静默返回 rc=0 但值不变**（壳包 SAW 即此模式，DEV-XRSHELL §1.5 与设计组均实测）。**不得以 rc=0 判定成功**。
2. **`newProcess` 逐项 exec 的实际耗时**：未实测。若 7 项检查 > 3s，需改为「每包一次 `;` 串联批量读 + 单解析」。设计已预留（§3.4 的值解析对批量输出同样成立）。
3. **`am get-standby-bucket` 在 Android 16 + 三星 ROM 的退出码语义**：本轮实测对不存在包 `rc=255` + 错误栈；正确包的 `rc` 未单独记录。解析已按「只收纯数字单行」防护，**不依赖 rc**，故风险可控。
4. **补齐后是否立刻生效**：豁免类策略对**未来**的 `bindService` 调用生效，**对已失败/已在跑的会话是否立即恢复未知**。故设计采取「提示用户重新进入 XR 会话」而非自动重试（红线 7）。
5. **重装后 SAW 回落的精确触发条件**：PM 实测「重装壳包后 SAW 立刻回落 `default`」（`rejectTime` 与重装时刻吻合），**本稿未独立复现该时刻**，引用为既有事实。

### 8.3 已否决备选（简短附注，不写入方案）
- **「App 启动时静默自检 + 自动补齐」**（PM 曾提，**已否决**）：违反 VD3 产品原则「提示不代操作」，且静默写系统设置无用户知情。本稿**全文无任何自动写路径**（§5 红线 2 自检项）。
- **「补一个悬浮窗/常驻通知，检测到缺失就自动补」**：同上否决。
- **「把脚本挂进 `build.sh` 自动跑」**：构建机 ≠ 目标设备，`DEV-XRSHELL §4` 已论证不宜。

### 8.4 需 PM 决策的点
1. **批次范围**：是否按 A / B / C 三批走？还是 A+B 合并一次交付、C 延后？（建议：A 先落地拿可见状态，B 紧随；C 视是否需要 adb 免 UI 通道）
2. **入口位置**：诊断中心**最顶部**（本稿推荐）vs 塞进「眼镜」组内 `diag_xrstate` 旁。本稿推荐前者，理由见 §1.2。
3. **二次确认形态**：就地展开（本稿推荐，与项目零 Dialog 先例一致）vs 系统弹窗。
4. **L1/L2/L3 文案定稿**：三层措辞待审定（§2）。
5. **壳包 SAW**：确认采纳「不适用、不改清单」（本稿推荐）——若需壳包也具备悬浮窗能力，须另开 `app/AndroidManifest.xml` 变更任务。
6. **批次 C 的 adb 出口动作名**：`XR_ENVCHECK` / `XR_ENVFIX` 是否沿用此命名（与 `XR_ENTER` / `XR_STATE` 同族）。
7. **与脚本的口径互引**：是否要求代码注释显式引用 `tools/gt_xr_shell_preflight.sh` 的判据行号，防单边漂移（§6.3）。

---

*DES-09 完 ｜ 配套：`docs/pm/design/DES-01_进场流程与授权激活设计.md`、`DES-02_手机端UI信息架构与操作分域.md`、`DES-03_苹果式极简视觉规范.md` §9 ｜ 依据：`docs/pm/reports/开发组_DEV-XRSHELL_20261013.md`、`tools/gt_xr_shell_preflight.sh`*
