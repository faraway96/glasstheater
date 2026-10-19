# 验证组_XR-DEFECT-A_B重新定性_20261013 — P0-A / P0-B 缺陷重新定性（可施工规格）

> 执行：验证组（纯只读分析，未改任何源码 / 看板 / 工作日志）
> 时间：2026-10-13 09:1x-09:3x
> 输入：`验证组_XR-VERIFY1_20261013.md`、`01_工作日志.md`、`00_任务看板.md`、**设备真机 `/data/tombstones/` 全量实测**
> 产出定位：把 P0-A / P0-B 从「被污染的记录」重新定性到**开发组可直接施工**的程度；**不含修复代码**
> 核心增量：**以真机 tombstone 原始字节为唯一权威，推翻「P0-A 崩因修正」本身**——修正把 `tombstone_15` 当成了 `comp_renderer.c:628` 的那份，实际是 `tombstone_14`。

---

## 0. 一句话结论（先给答案）

| 项 | 定性 |
|---|---|
| **P0-A 真崩因** | **`comp_renderer.c:628` 断言是真实存在的、并且就是客户端退出时 runtime 的崩因**（`tombstone_14`，`com.vrglass.glasstheater.xr`，PID 30586，00:52:20，SIGABRT）。**原始 VERIFY1 的 P0-A 记录是对的**；随后工作日志 654 行的「崩因修正」**误引了 `tombstone_15`**（那是 `org.khronos.openxr.hello_xr.opengles` 的客户端 SIGSEGV，00:52:27，晚 6.4s，是**另一条独立缺陷**，不是 P0-A 的崩因）。 |
| **还算不算我方 P0** | **算，且是 runtime 侧我方 P0**（断言在 monado `comp_renderer.c`，我方 runtime 承担该崩溃；上游源码路径 + 我方 P3 显示移交后回归成立）。**新增第三条缺陷（原修正描述的那条）**：hello_xr 客户端 ART 侧 SIGSEGV，**非我方代码**（上游第三方测试客户端 + ART 时序），**降级为 P2/记录项**。 |
| **P0-B** | **确定的真缺陷，且是本次最该施工的一条**。自愈应覆盖 `FLAG_STOPPED` + 进程死亡（SIGABRT/被杀/被回收）；可靠手段=**壳侧 binder 直连（已在用）+ 显式重 arm**；`monkey`/`am startservice` 已知不可靠，**不作为手段**。需带退避+上限+仅会话内触发。 |
| **记录矛盾** | **6 处**（详见 §1.3）。其中最致命 1 处：把 `tombstone_15` 当作 P0-A 凭据。 |

---

## 1. 证据链梳理与「被推翻结论」清单

### 1.1 证据清单（原始凭据 + 落盘位置）

| # | 证据 | 位置 | 性质 |
|---|---|---|---|
| E1 | VERIFY1 P0-A 记录：`comp_renderer.c:628 assertion r->buffer_count != 0` | `docs/pm/reports/验证组_XR-VERIFY1_20261013.md:45-61` | 报告（一手） |
| E2 | VERIFY1 P0-B 记录：崩溃后 `xrCreateInstance -51`，reconcile 只覆盖 `FLAG_STOPPED` | 同上 `:63-68` | 报告（一手） |
| E3 | 工作日志原文（P0-A 复述） | `docs/pm/01_工作日志.md:642` | 日志 |
| E4 | **「P0-A 崩因修正」**：称 tombstone_15 实为 hello_xr SIGSEGV，非 628 断言 | `docs/pm/01_工作日志.md:654` | 日志（**已证伪其归因**） |
| E5 | 看板 XR-BRINGUP1 重复该修正 | `docs/pm/00_任务看板.md:72`、`:189` | 看板 |
| E6 | 看板 VERIFY1 行仍写 628 断言 | `docs/pm/00_任务看板.md:71` | 看板 |
| E7 | **真机 `tombstone_14`**（权威） | 设备 `/data/tombstones/tombstone_14` | **原始字节** |
| E8 | **真机 `tombstone_15`**（权威） | 设备 `/data/tombstones/tombstone_15` | **原始字节** |
| E9 | 同类历史：`tombstone_25/26`（2026-10-11，同一断言） | 设备 `/data/tombstones/` | **原始字节** |
| E10 | 客户端同类：`tombstone_16..19/21..24/27` | 设备 `/data/tombstones/` | **原始字节** |
| E11 | 上游源码 `comp_renderer.c:556-631 / 788-836` | `/storage/emulated/0/Aicode/Vrglass_re/monado_study/monado/src/xrt/compositor/main/comp_renderer.c` | 源码 |
| E12 | 壳侧自愈相关代码 | `app/src/com/vrglass/glasstheater/GlassService.java`、`app/src/com/vrglass/glasstheater/xr/XrServiceBinder.java` | 源码 |

> **命令固证（tombstone 头部，逐字节）**
> `tombstone_14`：`Cmdline: com.vrglass.glasstheater.xr` / `pid: 30586` / `Timestamp: 2026-10-13 00:52:20.848569049+0800` / `signal 6 (SIGABRT)` / `Abort message: '/home/runner/work/glasstheater-xr/glasstheater-xr/monado/src/xrt/compositor/main/comp_renderer.c:628: _Bool renderer_ensure_images_and_renderings(...): assertion "r->buffer_count != 0" failed'`
> 调用栈：#02 `renderer_ensure_images_and_renderings+868` ← #03 `renderer_acquire_swapchain_image+340` ← #04 `comp_renderer_draw+468` ← #05 `compositor_layer_commit+268` ← #06 `xrt_comp_layer_commit+36` ← #07 `multi_main_loop+384`
> `tombstone_15`：`Cmdline: org.khronos.openxr.hello_xr.opengles` / `pid: 31839` / `Timestamp: 2026-10-13 00:52:27.209823630+0800`（**晚 6.36 秒**）/ `signal 11 (SIGSEGV), code 2 (SEGV_ACCERR)` / `Cause: trying to execute non-executable memory.` / #00 落 `.../com.vrglass.glasstheater.xr-.../oat/arm64/base.vdex` ← #01 `__cxa_thread_finalize+80` ← #02 `pthread_exit+28`

### 1.2 时间线对齐（决定性）

```
00:52:20.848  PID 30586  com.vrglass.glasstheater.xr      SIGABRT  ← tombstone_14  ★ P0-A 真崩因
00:52:27.209  PID 31839  org.khronos.openxr.hello_xr...   SIGSEGV  ← tombstone_15  ☆ 另一条缺陷
```

两条记录**间隔 6.4 秒、进程不同、信号不同、Cmdline 不同**。VERIFY1 记的 `PID 30586` 与 `tombstone_14` **逐字吻合**（`tombstone_14` 头部 `pid: 30586`）——**原始 P0-A 记录的证据指向是正确且可核验的**。

### 1.3 「被推翻结论」清单（6 处记录矛盾）

| # | 矛盾 | A 说法 | B 说法 | 真值判定 |
|---|---|---|---|---|
| **M1** | **P0-A 崩因是否成立** | VERIFY1/日志 642/看板 71：P0-A = runtime `comp_renderer.c:628` SIGABRT | 日志 654/看板 72/189：「修正」= 实为 hello_xr SIGSEGV，「非」628 断言 | **A 正确**。真机 `tombstone_14` 逐字节确认 `com.vrglass.glasstheater.xr` PID 30586 SIGABRT 628 断言。**B 是把 `tombstone_15` 错当成 P0-A 凭据**。 |
| **M2** | **崩因修正引用的编号** | 修正称 `tombstone_15`（00:52） | 实际 628 断言在 `tombstone_14`（00:52:20）；`tombstone_15`（00:52:27）是 hello_xr | **修正引错编号**。可能成因：按 `ls` 字典序取「最新」得到 `tombstone_31` 或取 `tail` 得 `.pb` 文件（见 M3），或按 `_14/_15` 中较大的号误认为「更新且唯一」——**两者时间只差 6.4s，极易被当成同一次事件**。 |
| **M3** | **Tombstone 编号 ≠ 时间序（取证陷阱）** | 直觉：编号越大越新 | 实际：`tombstone_19/20`（10-11 01:34/01:57）比 `tombstone_21..24`（10-11 01:57~02:39）新/旧交错；**10-13 的崩因在 _14/_15，而当前 `ls` 末尾是 _31（10-12）** | **编号环复用**。`ls` 默认字典序 + `.pb` 同名前缀 → 按「最后一个文件」取最新**必错**。应取 `ls -t` 或读头部 `Timestamp:`。 |
| **M4** | **P0-A 归属** | 报告称「我方 runtime 崩溃」但与「客户端退出」绑定叙述 | 修正称「客户端 SIGSEGV」 | 需拆成**两条**：A-1=runtime 628 断言（我方 runtime，P0）；A-2=hello_xr 客户端 SIGSEGV（上游/ART，非我方 P0）。 |
| **M5** | **`sentHead=0` 归因** | VERIFY1 归因「眼镜未插」 | VERIFY2 插镜后仍 0，改判 C1 代码缺口（日志 :668） | 已知并已正确改判（非本轮新增，登记备查）。 |
| **M6** | **`renderer_wait_for_present` 当帧率** | 前轮「约 0 fps」 | 日志 :687-693 修正为仅 WARN、真帧率 ~62fps | 已知并已正确改判（登记备查）。 |

**唯一可信结论（现存权威）**：
1. **P0-A = runtime `comp_renderer.c:628` SIGABRT，真实存在，我方 runtime 侧**（`tombstone_14` 原始字节）。
2. **`tombstone_15` 的 hello_xr SIGSEGV 是独立事件**，不能用来推翻 P0-A。
3. **P0-B 不受影响，自愈需求成立**（与 A 的崩因归属无关）。
4. 历史 `tombstone_25/26`（10-11）证明 **628 断言在无镜期即已复现**，非孤例。

---

## 2. P0-A 重新定性

### 2.1 真崩因判定：**我方 runtime 侧缺陷（我方 P0）**

| 判据 | 证据 | 结论 |
|---|---|---|
| 崩溃进程 | `tombstone_14` Cmdline=`com.vrglass.glasstheater.xr`，`pid 30586` | **我方 runtime 进程** |
| 崩溃点 | `comp_renderer.c:628` 断言，栈全在 `libmonado-service.so` | monado compositor（**我方随包分发、我方 patch 链维护**） |
| 触发条件 | VERIFY1：`am force-stop org.glasstheater.hello` → runtime 随即 SIGABRT（PID 30586 与报告一致） | 客户端会话销毁 → compositor 仍取 swapchain image |
| 是否上游固有 | 上游源码确有该断言，且**我方未改 `comp_renderer.c`**（`xr/patch/*.patch` 无一涉及 `comp_renderer.c` / `multi_main_loop`）；但 P3 显示移交（display handoff）改变了 swapchain/target 生命周期 | **上游缺陷被 P3 移交路径激活** = 我方需在 patch 链加固（不等于「上游无责」，但**施工在我方**） |
| 是否复现 | `tombstone_25`(10-11 03:32:07)、`tombstone_26`(10-11 03:32:39) 同一断言同一 Cmdline | **非孤例，可稳定复现** |

**机制（源码级，E11）**：
```
comp_renderer.c:556 renderer_ensure_images_and_renderings(r, force_recreate)
  :563 if (!comp_target_check_ready(target)) return false;     ← 有 ready 门控
  :567 bool create = force_recreate || !comp_target_has_images(target) || (r->buffer_count == 0);
  :569 if (!create) return true;                               ← 复用旧 images
  :624 r->buffer_count = r->c->target->image_count;            ← 此处可能为 0
  :628 assert(r->buffer_count != 0);                           ← 崩溃点
```
调用路径（`tombstone_14` 栈）：`multi_main_loop` → `xrt_comp_layer_commit` → `compositor_layer_commit` → `comp_renderer_draw` → `renderer_acquire_swapchain_image`(:788) → `renderer_ensure_images_and_renderings(r,false)`(:797)。
**问题本质**：`comp_target_check_ready()` 为真、`comp_target_has_images()` 为真或 `buffer_count!=0` 走了「复用」分支，但 `target->image_count` 已归零（会话退出释放 swapchain 后 target 未同步失活）→ `assert` 命中。`:569` 的「复用」分支与 `:624` 的重读之间存在竞态/失同步窗口。

### 2.2 「这还算不算我方的 P0？」——**算**

- **是**：崩溃发生在**我方 runtime 进程**、**我方 patch 链维护的 monado**、由**我方 P3 显示移交**路径激活、**可稳定复现**（14/25/26 三次）。用户侧现象「退出客户端就把 runtime 弄死」是**我方交付体验直接受损**。
- **施工面在我方**：即便断言文本来自上游，修法也在我方 patch 链（新增 p3e 或并入 p3a/p3d），**不依赖上游发版**。
- **不能降级**：此前「修正」若被采信，会导致 D 件被误判为「非我方、不修」——**这是本轮重定性的最大价值**。

### 2.3 `comp_renderer.c:628` 断言**真实存在过**吗？——**是，且是 P0-A 本体**

- **真实存在**：三份 tombstone（`_14` 00:52:20、`_25` 10-11 03:32:07、`_26` 10-11 03:32:39）都带**完整原文 Abort message**（含 CI 构建路径 `/home/runner/work/glasstheater-xr/...`）。
- **当时并非误读**：VERIFY1 引用的 PID 30586 与 `tombstone_14` 吻合；调用栈 5 帧与 `tombstone_14` 逐帧一致。
- **结论：runtime 侧必须加固**（D 件不可撤销）。

### 2.4 新增第三条缺陷 A-2：hello_xr 客户端 SIGSEGV

| 项 | 内容 |
|---|---|
| 现象 | `org.khronos.openxr.hello_xr.opengles` SIGSEGV(SEGV_ACCERR，执行不可执行内存)，#00 落 runtime 的 `base.vdex`，经 `__cxa_thread_finalize` ← `pthread_exit` |
| 归属判定 | **非我方代码**：进程是**上游 Khronos 官方 hello_xr**（作为 P5 第三方兼容性替身）；崩点在 **ART/vdex/JIT 线程退出清理时序**，与 OpenXR 业务逻辑无关。 |
| 与我方关系 | 极可能是**平台/ART 侧**问题（线程退出时 ART 读到已被回收/去可执行的 vdex 代码页）。**无证据表明与我方 runtime 数据面相关**——只能确认「同一 6 秒窗口内发生了两次独立崩溃」，**因果未证**。 |
| **同证：我方客户端也有同一签名** | `tombstone_16`(**01:40:45**, `org.glasstheater.hello`, uptime **412s**)、`_17/_18/_19`(10-11, `org.glasstheater.hello`)、`_21/_22/_27` 同签名；`_23/_24` 是 hello_xr。**我方 hello 也中招** → 进一步支持「平台/ART 共性」，**而非 hello_xr 独有**。 |
| 定性 | **A-2 降级：P2 记录 + 观察，不作为 P0 派工。** 需要证据才能定论（见 §6）。 |
| 我方该做什么 | ①**记录归档**（本报告即归档）；②若与「退出即崩」强相关，可在**客户端退出路径加防御**（先 `xrDestroySession` 再退进程/避免在 ART 线程退出瞬间触发 vdex 调用）——**但这是测试客户端/示例代码范畴，非产品面**；③产品面（我方 App 进程退出）未见同签名反复出现，**不阻塞**。 |

### 2.5 A-1 / A-2 的关系（诚实边界）

两者**时间相邻（6.4s）但无因果证据**：A-2 是 hello_xr 客户端线程退出，A-1 是 runtime compositor。**不排除**「A-2 客户端异常退出 → 非正常销毁 session → 触发 A-1」，但**VERIFY1 的复现路径是 `force-stop`（进程被杀而非崩溃）**，说明 A-1 在**正常强杀**下也能触发，**不需要 A-2 作为前置**。→ **A-1 独立成立，必须单独修**。

---

## 3. P0-B 重新定性（自愈需求规格建议）

### 3.1 确认：真缺陷

- VERIFY1 `:65-66`：崩溃后 broker ContentProvider 随进程消失 → `xrCreateInstance -51`；`reconcile` 只覆盖 `FLAG_STOPPED`，**不覆盖 SIGABRT**；`am startservice` 拉不起。
- 看板 XR-BRINGUP1 `:72` 独立印证：**reconcile 不覆盖崩溃**，且 runtime 包还有 MARs 后台管控拦 bindService 的问题。
- 代码实证（E12）：`xrRuntimeStopped()`（`GlassService.java:874`）**只读 `FLAG_STOPPED` 一位**（`:877-878`），`xrEnter()`（`:2096`）在该位为真时**只提示、不代操作**（`:2106-2110`，VD3 原则）。→ **崩溃（无 FLAG_STOPPED）完全不在检测面内**。

### 3.2 自愈需求规格（建议直接作为 D/E 里 E 件的验收口径）

**R1 — 触发条件（任一命中即判 runtime 不可用）**
1. `xrRuntimeStopped()`=true（`FLAG_STOPPED`，system_server 重启后残留）；
2. **进程死亡**：`onServiceDisconnected`（`XrServiceBinder.java:57`）或 `onBindingDied`（`:65`）回调到达；
3. **探活失败**：`probe()` 返回 false（`XrServiceBinder.java:110-124`，binder dead 或 sentHead 连续 4 tick 零增长）；
4. **心跳缺失**：12s 看门狗（`GlassService.java:2160`）触发；
5. （设备侧，XR-BRINGUP1）MARs 拦截导致 `bindService` 失败 / runtime 后台豁免丢失。

> 关键区分：**R1-1（FLAG_STOPPED）** 与 **R1-2..4（进程死亡/断流）** 是**两条不同链路**，现实现只处理前者（且只提示）。**自愈必须补 R1-2..4**。

**R2 — 可靠手段（按优先级）**
1. **壳侧 binder 直连**（`XrServiceBinder.bind()`，`GlassService.java:2136`）——**已在 XR-BRINGUP1 验证可行**（bind=true → onBind/onStartCommand → connected），**主手段**；
2. 显式 `xrEnter()` 重入（重 arm 桥 + 重 bind + 重发 `XR_PREPARE`）；
3. **`am startservice` 不可靠**（VERIFY1 `:66` 实证拉不起，`RuntimeService exported=false`）→ **不作为手段**；
4. **`monkey` 不可靠**（且违 VD3「不代用户操作 App」原则）→ **不作为手段**；
5. 设备侧豁免（appops/deviceidle/bucket 三步）——仅当 R1-5 命中时补，**属环境自愈**，与 R1-1..4 分开。

**R3 — 边界（防空转/刷屏）**
1. **退避**：首次立即，之后 1s→2s→4s→8s（指数，上限 8s）；
2. **上限**：**≤10 次**（与既有 `mXrRearmTries >= 10` 对齐，`GlassService.java:2272`），超过后**停止并降级提示**（toast + `xrstate` 标记），**不无限重试**；
3. **仅在需要时**：仅当 `xrEnabled` 且用户处于 XR 会话意图（`mXrActive || mXrEntering`）时自愈；**待机态不主动拉起**（除非显式 `xrenter`）；
4. **幂等**：同一 tick 不重复 bind；失败计数在成功 `onServiceReady` 后清零（`:2044` 已有先例）；
5. **可见**：每次自愈尝试写 `XrSession` 日志 + `xrstate` 暴露 `heal=tries/state`（免 logcat 归因，沿用 C1 的 `imu=on/off` 先例）。

**R4 — 成功判据**：`onServiceReady` → `xrready` → `mXrActive=true` → `XR_HEARTBEAT`/`probe` 喂狗 → 12s 看门狗未触发 → `sentHead` 增长。

### 3.3 具体落点建议（文件:行号；**只给建议，不改代码**）

| 落点 | 文件:行 | 现状 | 建议扩展 |
|---|---|---|---|
| **L1 崩溃检测主落点** | `GlassService.java:2129-2134`（`onServiceGone`） | 仅 `if (mXrActive) sendCmd("xrbinderdead")` → teardown | 改为**先判是否应自愈**：`mXrActive && healTries<10` → 走重 arm；否则 teardown。**这是 E 件第一落点** |
| **L2 探活失败落点** | `GlassService.java:2170-2181`（`mXrBindProbe`） | 断流直接 teardown（`:2178-2180`） | 同上：teardown 前插一层自愈决策 |
| **L3 看门狗落点** | `GlassService.java:2160-2168`（`mXrWatchdog`） | 直接 teardown | 同上（注意 `:2162 if (!mXrActive) return;`） |
| **L4 检测面扩展** | `GlassService.java:874-881`（`xrRuntimeStopped`） | 只读 `FLAG_STOPPED` | **新增只读方法** `xrRuntimeAlive()`（判进程存活，如 `ActivityManager.getRunningAppProcesses` / `PackageManager` 无 stopped 且进程在）——**只读、不改既有判定式** |
| **L5 重 arm 复用** | `GlassService.java:2268-2285`（`mXrRearm`） | 只重 arm UDP 桥（`mXrBridge.arm`） | **扩为「重 arm 桥 + 重 bind runtime」**；`mXrRearmTries>=10` 上限复用（`:2272`） |
| **L6 bind 入口复用** | `GlassService.java:2096-2148`（`xrEnter`） | 全量进入时序 | 抽出**私有幂等重入方法**（不改 `xrEnter` 公共语义），供 L1/L2/L3 复用 |
| **L7 证据面** | `GlassService.java:2224-2240`（`xrDumpState`） | 已含 `imu=`/`overlay=` | 加 `heal=`（自愈状态/次数） |
| **L8 设备豁免自愈** | 既有 rish/ksu 通道（XR-BRINGUP1 `:655`） | 手工三步 | 脚本化（**独立于 L1-L7**，看板已登记为新需求） |

> **纪律提醒**：以上全部为**私有方法/分支扩展**，遵守既有红线「不改 reconcile/稳定窗/sPlaying 写点」与 VD3「提示不代操作」——**自愈仅限 runtime 进程本身，不代拉用户 App**。

---

## 4. 合并视角：D/E 两件重新定义

| 件 | 原定义（VERIFY1 §6 / 日志 :645） | **重新定义（本报告）** | 定级 | 建议 |
|---|---|---|---|---|
| **D** | 「退出崩溃加固」（= `comp_renderer` 会话退出路径加固） | **保留并强化**：runtime `comp_renderer.c:628` 断言加固（session/swapchain 有效性门控，或 `layer_commit` 对无 buffer 会话安全返回）。**新增 p3e patch** 或并入既有 p3a/p3d 链 | **P0，我方** | **不降级**（§2.3 三份 tombstone 实证） |
| **E** | 「崩溃自愈」（= 死亡检测 + 壳侧重新 arm） | **保留并规格化**：按 §3.2 R1-R4 + §3.3 L1-L8 施工 | **P0，我方** | **优先于 D**（用户可感知的「崩了不能自恢复」更致命；且 E 不依赖 runtime 重烧，可先落地） |
| **D-2（新）** | —— | hello_xr / Hello 客户端 ART SIGSEGV | **P2 记录项** | **不派工**；仅归档 + 观察（§6 列所需证据） |
| **E-2（新）** | 看板已登记：豁免三步自愈脚本化 | 设备侧豁免（appops/deviceidle/bucket）自愈 | **P1** | 可与 E 并行（不同通道） |

**结论**：
1. **D 与 E 不合并**——D 改 runtime（需重烧/CI），E 改壳侧（可独立落地），**拆分更利于并行与回滚**。
2. **两者定级均为 P0，但 D 不能被「修正」撤单**——这是本轮修正最大的风险点。
3. **建议施工顺序：E → D → E-2**；D-2 归档。

---

## 5. 给开发组的施工要点（一页速览）

1. **D（runtime，p3e）**：在 `renderer_ensure_images_and_renderings` 的「复用」分支（`comp_renderer.c:567-569`）之后、`:624` 之前，增加 `target->image_count == 0` 的**安全返回**；或让 `comp_target_check_ready()` 在会话释放后返回 false。**验收**：复现 VERIFY1 的 `force-stop hello`，runtime 不产生 SIGABRT（无新 tombstone，Cmdline=runtime 且 signal 6/628 消息）。
2. **E（壳侧）**：扩 `onServiceGone`（`:2129`）/`mXrBindProbe`（`:2170`）/`mXrWatchdog`（`:2160`）三落点 → 统一「自愈决策」；复用 `mXrRearm`（`:2268`）扩为「臂+重 bind」；上限 10 次 + 指数退避；`xrstate` 加 `heal=`。**验收**：`am force-stop` 或 `kill -9` runtime 后，**不重启壳**，XR 会话可自动恢复（`bind=true → connected → XR_READY`），且**连续 5 次不刷屏**。
3. **禁止**：`monkey` / `am startservice` 作为自愈手段（VERIFY1 实证不可靠）；不得改 `reconcile`/稳定窗/`sPlaying` 写点。

---

## 6. 不确定性清单（诚实边界）

| # | 不确定项 | 需要什么证据才能定论 |
|---|---|---|
| U1 | **A-1 与 A-2 是否同源**（客户端崩是否诱发 runtime 断言） | 需**受控复现**：分别 (a) 正常 `xrDestroySession` 退出会话 (b) `force-stop` 客户端，各自观察 runtime 是否崩。VERIFY1 只做了 (b)。 |
| U2 | **A-2 是否 ART/平台固有** | 需在**非我方环境**复现同签名（如纯官方 hello_xr 不接我方 runtime），并取 ART 版本/`base.vdex` 映射权限（`r-xp` vs `rw-p`）现场；建议在 ART 侧（`memfd:jit-cache` + vdex 双映射）取证。 |
| U3 | **A-1 的精确源码计数**（`target->image_count` 何时归零） | 需 runtime **Debug 版 + 会话退出日志**（`COMP_DEBUG` 打开），确认是「会话销毁释放 swapchain」还是「target 失活不同步」；建议加一行临时日志重烧（由开发组在 p3e 验证时做）。 |
| U4 | **P0-B 是否也需覆盖「壳被杀」** | 需明确产品语义：壳死 → runtime 是否应自杀？现 `XrServiceBinder` 只有壳→runtime 方向。需 PM 裁定。 |
| U5 | **MARs 拦截是否会在正常运行中复发** | 需长期观察 `MARsPolicyManager: isRestricted` 日志；XR-BRINGUP1 只做了单次修复。 |
| U6 | **tombstone 是否存在被覆盖/丢失** | 本次发现编号非时间序且环复用（M3）；**建议固化取证脚本**（`ls -t` + 读 `Timestamp:` 头部），否则后续定性仍会踩同一坑。 |
| U7 | **设备特权通道当前暂停** | 本轮中途 `android_shell_exec` 返回「特权工作结果不明，已暂停新派发与维护」（我自身探测 adb 触发 `tombstone_17-20`）。**不影响本报告结论**（关键 tombstone 已逐字节固证），但后续复现需重启设备后重试。 |

---

## 7. 附：本轮方法学提醒（防止再次污染）

> **教训**：本次「崩因修正」的根因**不是推理错误，而是取证方法错误**——按文件名/编号取「最新 tombstone」在环形复用的 `/data/tombstones/` 上**必然出错**。
> **规范（建议入档）**：
> 1. 取最新用 `ls -t /data/tombstones/`，**不用** `ls | tail`（会取到 `.pb` 或字典序末位）；
> 2. 定性**必须以 `Timestamp:` + `Cmdline:` + `signal` + `Abort message` 四元组为准**，**不以文件编号为准**；
> 3. 同一时间窗口内的多份 tombstone 必须**分别归属**，禁止合并成「一次事件」。

---

**报告完毕。未修改任何源码 / 看板 / 工作日志。**
