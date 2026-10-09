# DES-07 OpenXR 路线 B（Monado）与现有 App 集成设计

> 编号：DES-07 ｜ 组：设计组 ｜ 日期：2026-10-09 ｜ 状态：**PM 评审通过（2026-10-09）**——2 条评审意见入 P2 任务书输入（①包名对齐：定案 com.vrglass.glasstheater.xr，EXP-08 patch 的上游默认 applicationId 于 P2 施工时统一；②signature 权限前置：CI 需注入壳 keystore 作 secret），详见工作日志
> 任务缘起：二期 OpenXR 路线 B（Monado runtime）已获用户批准启动前期设计（docs/10 定稿 §1-6）；目标 = **任意第三方 OpenXR Android 应用零改造跑在 CV10 上**（docs/00 §1 会话 C、docs/10 §0）。本文回答「Monado 怎么装进 GlassTheater 现有体系」：双包拓扑、cmd 协议面、显示移交时序、UDP 桥协议、XrBridgeSender 类设计、P2~P5 分批集成面、降级矩阵与一键回退、红线自检。
> **必读输入复核**：docs/10 全文（含 2026-10-09 顶部修订注：产品 IMU 实走 USB Host API 免 root，`UsbManager.openDevice + claimInterface(true) + UsbRequest`，原「hidraw root」为遗产措辞；原风险②降级为「IMU→runtime 进程通路设计」）；docs/00 §0/§1/§3/§4/§7.5；docs/06 §9.7/§9.8；DEV-VD 报告（VD 五步管线、GlassPresentation 全屏接管、reconcile 空判先例、看门狗+全路径回退、三通道诊断惯例）；CmdPadReceiver.java / VdDiagReceiver.java（广播白名单纪律）；GlassService.java cmd 总线分支模式。
> **基线声明**：行号以 2026-10-09 工作副本为准（DEV-VD3 后），施工时以函数名/语义为锚。纪律：纯文档任务，权威文档（docs/00/01/06/10 等）一律只读；不改任何代码/构建脚本；不装机不碰 adb；只新建本文件。**本设计稿只做设计，不做实施承诺；一切「实测结论」引用均注明出处。**

---

## 0. 结论速览

1. **双包双进程**：新增独立「GlassTheater Runtime」APK（Monado 上游 openxr_android 锁 commit a6d31c6 换皮 + Khronos broker + CV10 驱动 patch），与现有壳 APK 完全分离安装——进程/崩溃天然隔离，runtime 崩溃不带走 2D 桌面/巨幕/设备层；卸载 runtime 即物理级回退，壳 APK 零耦合。
2. **设备层所有权不变**：眼镜 IMU（USB claim）、BLE 手柄、显示探测**仍全部归壳**（ARCH-1④「全 App 唯一 ImuReader」定案延伸到跨 App：全手机唯一 USB claim 持有者=壳）；壳经 localhost UDP 把 IMU/手柄数据单向喂给 runtime，runtime 侧永不反连。
3. **协议裁决**：UDP 桥走**二进制定长帧**（头 32B/柄姿态 32B/柄事件 16B，双端口 42430/42431），有意偏离 docs/10 §4.1 草图的「PHx 文本协议」——理由=零每帧堆分配红线（§5）+ 免运行时文本解析；可调试性由 1Hz hex-dump 诊断旋钮补回。
4. **显示移交零空档**：xrEnter 采用「runtime overlay 先出首帧 → 壳才让位」（DEV-VD2「通道就绪才展接管层」同一思想）；xrExit/异常一律粘性恢复桌面（先复见 2D 待机，再按需走既有 4s 稳定窗+handoff 链路回 3D）；**4s 稳定窗时序零触碰**（§3.4 专项论证）。
5. **壳侧改动面被红线圈死**：GlassService 只增分支与私有方法（reconcile 仅加两处条件项）；新代码全部落在新文件 `xr/` 包；禁 lambda、无新 public static 可变字段、VrGlRenderer/desk 包零触碰（§8 自检表）。
6. **分批**：P2 头动（5~8 人日）→ P3 显示（5~10 人日，**唯一碰高危区的批，须专门任务书**）→ P4 手柄（3~5 人日）→ P5 应用实测（3~5 人日），工期沿用 docs/10 §4.2。
7. **最大未决风险**（P1 定案输入，本文以【待验证】标注）：overlay 投 CV10 外接 display 的尺寸/方向/SBS 行为（docs/10 §3.1 风险①）；备选显示方案已预留（comp in-process → Activity Surface → Presentation，docs/10 §3.1/§4.2 里程碑决策点）。

---

## 1. 双包拓扑：壳 APK + Runtime APK

### 1.1 架构图

```
Z Flip5 (Android 16, SD 8 Gen 2, 非华为)
│
├─ 包1: com.vrglass.glasstheater（壳 APK，现有，Termux 手工构建，纯 Java/ecj）
│   ├─ 主进程: MainActivity / DiagnosticsActivity …（手机端 UI）
│   ├─ GlassService 常驻（现有全部职责不变）:
│   │   · 设备层唯一持有者: ImuReader(USB claim 独占) / VrController(BLE) /
│   │     GlassDisplay(眼镜 displayId 探测) / Presentation 管线
│   │   · 2D 待机 / 3D 桌面 / 巨幕 / VD 上镜（现状功能零回退）
│   │   · ★ 新增: XR 会话编排(xrEnter/xrExit) + XrBridgeSender(UDP 桥发送端) +
│   │     XrEventReceiver(runtime 反向事件) + XrDiagReceiver(adb 出口)
│   └─ 新增 xr/ 包: XrBridgeSender / XrFrame（协议单源定义, 见 §4/§5）
│
├─ 包2: com.vrglass.glasstheater.xr（GlassTheater Runtime APK，新增，gradle+NDK27,
│       GitHub Actions 构建, Monado 锁 commit a6d31c6 —— docs/10 §4.1/:243）
│   ├─ runtime 主进程: RuntimeBroker ContentProvider(authority=
│   │     org.khronos.openxr.system_runtime_broker, docs/10:100-104) +
│   │   GameLauncher/VisibilityProvider(docs/10:145) + XrBootReceiver(§2) +
│   │   XrHostService(FGS 宿主)
│   ├─ monado-service 进程(out-of-process flavor, docs/10:92-93/docs/00:127):
│   │   · cv10_hmd.c   — UDP 收头帧 → 姿态直通/1 帧内插(§4.4)
│   │   · cv10_controller.c — UDP 收柄帧 → TOUCH profile xrt_device
│   │   · comp_window_android 显示 patch — displayId 可配 + SBS/90°/Y 镜像
│   │     (docs/10:214-215) + 70Hz 锁帧(docs/10:188)
│   └─ （OpenXR 应用进程: 自带 Khronos loader 进程内加载/ipc_client, 零改造）
│
└─ CV10 眼镜(DP 3200×1600@70 SBS) + BLE 手柄(物理硬件)
        ↑ 任意 OpenXR Android 应用经 broker 零改造发现 runtime(docs/10:141-147)
```

### 1.2 职责边界表

| 职责 | 壳 APK | Runtime APK | 依据 |
|---|---|---|---|
| IMU USB claim（12d1:107E, 60B@1021Hz） | **独占**（ImuReader.java:30-32/:108-113/:168-171, openDevice+claimInterface(true)+UsbRequest） | 无（免 root 红线，docs/10:187 方案 i） | docs/00 §1 设备层只有平台碰；修订注 |
| BLE 手柄 GATT | 独占（VrController） | 无 | 同上 |
| 眼镜 displayId 探测 | GlassDisplay.findOrFallback（GlassService.java:1997-1999） | 独立复核（DisplayManager），以壳广播值为交叉校验 | DEV-VD R1.7 findGlassVd 先例 |
| 2D/3D 桌面/巨幕/VD | 现有管线全保留 | 无 | docs/00 §3 粘性恢复 |
| OpenXR ABI/broker/合成器/驱动融合 | 无 | 全部 | docs/10 §2.1/§4.1 |
| 会话生命周期裁决（谁在场） | **壳唯一**（xrEnter/xrExit 均由壳裁决） | 服从（只报事件） | docs/00 §0 原则 2 |
| 用户 UI/授权引导 | 全部（含 runtime 的 overlay 授权引导） | 无独立 UI（仅 FGS 通知） | DES-05「眼镜内不设入口」定案方向 |

### 1.3 进程/崩溃隔离声明

1. **四进程模型**：壳主进程（UI+GlassService+设备层）/ runtime 主进程（broker+launcher）/ monado-service（合成器+驱动+UDP 收端）/ OpenXR 应用进程（loader 进程内 + ipc_client，docs/10:92-93/:252）。与 docs/00 §7.5 既定进程图一致（「monado-service 独立进程，二期；冻结 → OpenXR 会话结束即回收」）。
2. **runtime 侧任一进程崩溃** → Android 自动回收其全部窗口（overlay 消失）与 broker；壳经心跳缺失检测（§7 矩阵行 5）粘性恢复桌面。壳 APK 不因 runtime 死亡受任何牵连（无 binder 依赖、无共享 static、唯一耦合=UDP 发送端与两个 signature 广播，全部 try/catch 兜底）。
3. **壳侧崩溃** → USB claim/BLE 断开 → runtime 桥静默 → cv10_hmd 报 tracking lost 而非崩溃（docs/10:242 硬约束）；壳重启后 START_STICKY 粘性恢复现状不变。
4. **system_server 保护**：本拓扑在插入热插拔窗口内**零新增显示操作**（xrEnter 前置条件锁死在稳定窗之外，§3.4）；runtime overlay 属 Vulkan 合成器窗口，其创建/销毁时机全部由壳的会话编排门控。
5. **签名前提**【待验证】：signature 权限要求双包同签名；壳为 Termux 手工构建、runtime 为 CI 构建，需确认同一 keystore 在 CI 侧可用（P1 骨架期落实）。

---

## 2. cmd 协议面

### 2.1 设计纪律（沿既有先例，逐条对应）

- **语义单源**：所有广播动作只翻译成 cmd 串经 `GlassService.cmdPad` → `sendCmd` → `onStartCommand` 单一解析路径，无第二套实现（CmdPadReceiver.java:11-14 同款纪律；sendCmd 实现见 GlassService.java:834-841；cmdPad 包装 :720）。
- **动作白名单**：白名单外动作静默忽略（CmdPadReceiver.java:57 注释、VdDiagReceiver.java:83 同款）。
- **数值钳位**：extras 一律钳位，越界取边界，NaN/Inf 回落下界（CmdPadReceiver.clamp255/clampF :60-70、VdDiagReceiver.clamp :87-89 同款）。
- **exported 最小面**：ROM 禁 shell 直启 service，broadcast 是 adb 唯一通道（CmdPadReceiver.java:9-10、VdDiagReceiver.java:9-12 实证结论）；新增 receiver exported=true 但**动作全部无参**（安全面=VdDiagReceiver.java:8-13「动作白名单+无参+幂等」）；跨 App 反向广播一律挂 signature 级权限。
- **默认关**：桥总开关默认 false，与 vd_enabled 先例同形（DEV-VD 报告 §5.5）。

### 2.2 壳侧 cmd 总线新增分支（全部为 onStartCommand 内增 else-if 分支）

| cmd | 语义 | 写点/行为 | 对应静态包装（新增） |
|---|---|---|---|
| `xron` / `xroff` | 桥总开关（SharedPreferences `xrprefs/xr_enabled`，默认 false） | 只写 prefs+状态行；关=立即走 xrexit 收敛 | `Xr.setEnabled(c, on)` |
| `xrenter` | XR 会话进入（§3.1 时序） | 前置校验失败=可见提示不动显示；成功=mXrActive 置位 | `Xr.enter(c)` |
| `xrexit` | XR 会话退出（§3.2 时序） | mXrActive 复位+桥 disarm+广播 XR_RELEASE | `Xr.exit(c)` |
| `xrstop` | 强制回收（诊断/异常出口，幂等） | 等价 xrexit + 忽略一切状态检查 | `Xr.stop(c)`（仿 vdStop :778-781） |
| `xrstate` | 桥状态查询（取证） | logcat 一次性 dump（开关/会话态/桥统计/runtime 版本/帧计数）+ 状态行 | `Xr.state(c)`（仿 padstate 先例 CmdPadReceiver.java:51-52） |

mXrActive = 新增 **private volatile boolean 实例字段**（写点唯一=cmd xrenter/xrexit，与 mTheaterActive 同形态，GlassService.java:54-56 ARCH-1② 先例；进程被杀即复位的粘性语义不变）。**不新增任何 public static 可变字段。**

### 2.3 广播面（新增两个壳侧 receiver + runtime 侧一个 receiver）

| Receiver | 包 | exported | 动作白名单 | 参数 | 保护 |
|---|---|---|---|---|---|
| `XrDiagReceiver`（新增，仿 VdDiagReceiver.java 全文形态） | 壳 | true | XR_ON/XR_OFF/XR_ENTER/XR_EXIT/XR_STOP/XR_STATE | **全部无参**（幂等，防注入面） | 无（adb 诊断通道，VdDiag 先例 DEV-VD R2 :121） |
| `XrEventReceiver`（新增） | 壳 | true | XR_READY / XR_HEARTBEAT / XR_EXITED | XR_EXITED 带 `--ei reason`（int，钳位 0..4：0=正常 1=崩溃 2=授权缺失 3=显示丢失 4=协议不匹配） | **android:permission="com.vrglass.permission.XR_BRIDGE"（signature）**——第三方应用无法伪造 |
| `XrBootReceiver`（新增，位于 runtime 包，仿 UsbAttachReceiver 形态 AndroidManifest.xml:35） | runtime | true | XR_PREPARE / XR_RELEASE / XR_OVERLAY_OFF / XR_STOP | 无参 | 同一 signature 权限 |

时序提示：runtime 侧 receiver 收到动作后自行 `startForegroundService` 拉起 XrHostService（跨 App 后台启动限制的规避形态，与壳侧 UsbAttachReceiver→GlassService 同构）。

### 2.4 状态查询三出口

`xrstate` 语义统一走 GlassService 私有方法 `dumpXrDiag()`：logcat（tag `XrBridge`）+ 2D 状态行（StandbyView STATUS_* 三级，StandbyView.java:48-50）+ 诊断页卡片（§7.3）。内容：`xr_enabled / session(ACTIVE|IDLE|ENTERING) / bridgeHead(up|down, sent=N err=N lastAge=Ms) / bridgePad(…) / runtime(pkg 版本, 心跳年龄) / overlay(授权态)`。全部**只读**，与 DEV-VD「无参幂等只建探针」的安全面声明同纪律（DEV-VD 报告 R2 :121）。

---

## 3. 显示移交时序

### 3.1 xrEnter（进入，零空档进入序）

> 核心不变式：**在 runtime overlay 确认出首帧之前，壳的桌面 Presentation 一格不撤**——与 DEV-VD2「接管层只在特权通道就绪后才 show」的顺序反转思想同源（DEV-VD 报告 R1.6 :111），方向相反：这里是「让位只在接管者就绪后才发生」。

```
用户在桌面点「OpenXR 应用」（docs/00 §3）/ 手机端 / adb(XR_ENTER)
  │
  ① 壳前置校验（任一失败→状态行+toast，显示零变化，直接返回）:
     · xr_enabled=true（桥总开关，默认关）
     · findGlassVd()!=null（GlassDisplay 兜底判据，GlassService.java:1997-1999）
     · 无互斥会话: mVdPres==null && mVd==null && !mTheaterActive（§7 行 11）
     · 屏幕稳定: !mDeskSettlePosted（4s 窗在途=刚插入/刚切桌面，拒绝）且
       （2D 待机在屏 或 GL 桌面 isFirstFrameDone——GlassPresentation.java:101）
     · runtime 已安装(PackageManager)+overlay 授权(SYSTEM_ALERT_WINDOW)+
       IMU 已授权(未授权可降级进入, 见 §7 行 12)
  ② 壳→runtime: broadcast XR_PREPARE（含壳侧探测的 displayId 供交叉校验+协议版本号）
  ③ runtime: XrBootReceiver→XrHostService(FGS)→monado-service 起合成器→
     overlay 窗口挂 CV10 displayId（TYPE_APPLICATION_OVERLAY，
     docs/10:129-134）→ **首帧=移交画面（"XR 启动中"）上屏**
  ④ runtime→壳: broadcast XR_READY（心跳开始，周期 3s）
  ⑤ 壳收 XR_READY →
     · mXrActive=true（唯一写点）
     · UDP 桥 arm（XrBridgeSender.arm()，§5；头/柄 socket 就绪）
     · BLE 手柄 ensureCtrlBound（现成，GlassService.java:2044 同款调用）
     · reconcile 下一 tick(≤1s) 读 mXrActive → wantIdle=false →
       hideIdle() 撤桌面（GlassService.java:81→:86-89 既有路径）→
       眼镜画面=overlay 全屏（无缝：桌面本就被 overlay 覆盖）
  ⑥ 壳经 GameLauncher 拉起目标 OpenXR 应用（docs/10:145），或用户手动拉起
超时: XR_PREPARE 后 8s 无 XR_READY → xrEnterFail → broadcast XR_STOP 给 runtime
     （若已起）→ 桌面全程未撤，零可见变化，状态行「XR 启动失败-已回桌面」
```

### 3.2 xrExit / 桥断 / 异常（粘性恢复桌面序）

```
正常退出(应用退出/用户 Home/手机端/adb XRExit):
  ① 壳 broadcast XR_RELEASE（runtime overlay 定格"返回桌面"帧，不闪黑）
  ② 壳 mXrActive=false → reconcile ≤1s → wantIdle=true → showIdle() 复见
     2D 待机页（非 GL，即时，showIdle 2D 路径无稳定窗门槛 GlassService.java:2001-2050）
  ③ 壳 broadcast XR_OVERLAY_OFF → runtime 撤 overlay → 待机页完整露出（零空档）
  ④ 桥 disarm + BLE 连接保持（hideIdle 的 mTheaterActive 同款条件停逻辑
     GlassService.java:2379-2383 语义参照，XR 态由 disarm 分支收口）
  ⑤ 若会话前 sDeskMode=true: reconcile→showIdle 走既有 sDeskMode 分支→
     postDeskSettle 4s 稳定窗→showDesk+handoff（GlassService.java:2002-2011/
     :2052-2072/:2074-2118 全既有链路自动完成, 本设计零触碰）

桥断/异常（粘性恢复, 全路径不留黑屏——DEV-VD §3 全路径回退表同纪律）:
  · runtime 崩溃: overlay 随进程被系统回收 → 壳心跳缺失看门狗(私有 Runnable,
    12s=4×心跳周期, 不碰 reconcile)判死 → mXrActive=false → 同 ②③(③跳过)
    → 状态行「XR 运行时已断开-已回桌面」
  · IMU 桥静默: runtime cv10_hmd 报 tracking lost（不崩溃, docs/10:242）,
    合成器继续输出应用帧; 壳 send 异常→标记 down+1Hz 重 arm(§5)
  · 拔眼镜: DisplayListener→hideIdle 既有链（GlassService.java:2351-2385）
    顶部增分支: disarm+广播 XR_STOP; runtime 侧目标 display 消失自行回收
  · OpenXR 应用崩溃: runtime session 空闲→overlay 回移交画面; runtime 经
    XR_EXITED(reason=1) 通知壳, 壳提示不自动退出(用户可能连开多个应用)
```

### 3.3 reconcile 触碰面声明（VD 先例逐字对齐）

| 位置 | 现状 | XR 增量 | 先例 |
|---|---|---|---|
| GlassService.java:81 `wantIdle = glass != null && !mTheaterActive && !ModePrefs.screenOff(...)` | 巨幕接管收桌面 | 追加一项 `&& !mXrActive`（判定式加项，结构零改动） | mTheaterActive 同形态读法（ARCH-1② 定案） |
| GlassService.java:90 `if (mIdle != null && !mTestMode && mVdPres == null)` | VD 上镜态暂停 1Hz 状态行重绘 | 追加 `&& !mXrActive`（**空判条件，即 DEV-VD「reconcile 仅加 mVdPres==null 空判条件」同款**，DEV-VD 报告 §1 :18） | mVdPres==null（GlassService.java:162 声明） |
| reconcile 周期/时序/其余分支 | — | **零触碰**（postDelayed 1000 :107、在场边沿、软关闭复位全部原样） | DEV-VD §6 红线自查 :82 同承诺 |

### 3.4 docs/06 §9.7 4s 稳定窗零触碰论证

高危区事实（docs/06:195-211）：眼镜 DP 屏挂载后 T+1.1s 内上 GL Presentation 与 system_server 软重启强相关；处置定案=插入默认 2D 待机、GL 桌面必须过 4s 稳定窗（延迟 4000ms+复验仍在屏+非播放，GlassService.java:2052-2072）、sDeskMode 默认 false（GlassService.java:46）。XR 集成对它的处置：

1. **窗口内零新增显示操作**：xrEnter 前置校验含 `!mDeskSettlePosted` + 首帧完成（§3.1 ①）——XR 显示接管在物理上不可能发生于插入稳定窗内；插入链路（UsbAttachReceiver→GlassService→reconcile→showIdle）一行不改。
2. **xrExit 的唯一 GL 创建路径=既有 desk3d 链**：恢复 3D 桌面时先复见 2D 待机（非 GL、即时）、overlay 撤净后，再由既有 postDeskSettle(4000ms)→复验→showDesk→handoff 自动完成（§3.2 ⑤）——GL 表面创建发生的时刻是「屏上已有稳定 2D 画面且整个 XR 会话期间 display 从未离场」，与 §9.7 的「DP 挂载后 1.1s」高危时刻隔了整个会话时长；定时器数值、复验条件、mDeskSettlePosted 复位点（hideIdle :2367）**一行不动**。
3. **overlay≠GL Presentation**：Monado 合成器是 Vulkan+TYPE_APPLICATION_OVERLAY 系统窗（docs/10:133-135），不进壳的 Presentation 体系；但其创建/销毁时机仍被壳会话编排门控在稳定窗之外（①②），不依赖「overlay 大概率安全」的假设。
4. **残余风险与兜底**：overlay 在外接 display 的行为本身是 P1/P3 待验证项（docs/10:186/:261）；备选显示方案（comp in-process → Activity Surface → Presentation，docs/10:186/:232）已列为 P3 里程碑决策点，若启用则该 Presentation 的上屏同样受 4s 稳定窗前置条件约束（写入 P3 任务书，§6）。

---

## 4. UDP 桥协议定案

### 4.1 裁决：二进制定长帧（有意偏离 docs/10 草图的文本协议）

docs/10 §2.1/§4.1 草图为 PhoneXR 同款「PHx 文本行」（:97-98/:205）。本设计**裁决改二进制**，理由按权重：

1. **零每帧堆分配红线（§5）**：文本协议每帧需 String 拼接+byte[] 转换，200Hz×2 流≈每秒数百次临时对象，直接违反壳侧 GC 纪律（ImuReader.java:367「单读线程复用，免 GC 抖动」既已确立的纪律）；二进制=预分配 byte[] 原地写偏移，零分配。
2. **保真与 CPU**：f32 直接 LE 拷贝，无十进制往返；runtime 侧 native 解析为固定偏移 memcpy，免 strtok/strtod（300Hz 合流包率下不可忽略）。
3. **对齐既有代码风格**：Ffb4FrameParser/ImuReader 全部是定长二进制帧+手工偏移解析（Ffb4FrameParser.java:95-257、ImuReader.java:383-403），壳侧无任何文本帧先例。
4. **可调试性补偿**：新增诊断旋钮 `xrhex`（cmd/诊断页）：1Hz 把最近一帧各类型 hex+解析视图打 logcat——PhoneXR 选文本的「肉眼看包」诉求由此满足，不上线在协议里。

偏差登记：docs/10 §4.1 草图（:205/:212）为可行性期示意，本文为定案；runtime 侧 cv10 驱动按本文帧表实现，PHx 文本不实现。

### 4.2 端口与流向

| 端口 | 流向 | 内容 | 包率 |
|---|---|---|---|
| 127.0.0.1:42430 | 壳 → runtime，**严格单向** | 头帧 'I'（32B） | ≈200Hz（ImuReader sink 节流 5ms，ImuReader.java:65/:416） |
| 127.0.0.1:42431 | 壳 → runtime，**严格单向** | 柄姿态帧 'P'（32B）+ 柄事件帧 'E'（16B） | 姿态 ≤~100Hz（解析层 8ms 节流 Ffb4FrameParser.java:254）+ 事件驱动 |

- 避开 PhoneXR 的 42424（docs/10:97）以便对照实验共存；42430/42431 占用情况【待验证：P1 `netstat`/`/proc/net/udp` 检查，冲突则双端常量同步改】。
- **双端口双 socket 是有意的**：头帧生产者=ImuUsb 线程（ImuReader.java:121-123），柄帧生产者=VrController GATT binder 线程（VrController.java:433→:452）——一 socket 一线程独占，彻底回避 DatagramSocket 多线程 send 的线程安全【待验证】问题（libcore 未承诺），且任一流故障互不牵连。
- 单向流声明：runtime **永不**向壳回 UDP（状态/事件一律走 §2.3 XR_READY/XR_HEARTBEAT/XR_EXITED 广播）；壳侧 socket 不 connect 不 listen，仅 send。

### 4.3 帧格式（协议单源=壳侧 xr/XrFrame.java 常量 + 本表；runtime 侧逐字节对齐）

全部 LE；版本字节 ver=1；协议版本在 XR_PREPARE 广播 extra 里再校验一次，不匹配=拒绝进入（reason=4）。

**头帧 'I'（32B）** —— 数据源=共享 IMU sink 第二消费者（§5），转发**壳侧已解算+已外推的姿态**（ImuReader.java:416-426 输出点）：

| 偏移 | 类型 | 含义 |
|---|---|---|
| 0 | u8 | magic 'I' (0x49) |
| 1 | u8 | ver=1 |
| 2..3 | u16 | flags（bit0=IMU 在跑，其余 0） |
| 4..7 | u32 | seq（发送序号，回绕允许） |
| 8..11 | u32 | tMs（SystemClock.uptimeMillis，runtime 算陈旧度/内插） |
| 12..27 | f32×4 | qx,qy,qz,qw（回正后显示位姿，与 PoseSink.onPose 同源 ImuReader.java:41/:426；已含 DEV-KNOB 外推 ImuReader.java:63/:422-425） |
| 28..31 | — | 保留 0 |

**柄姿态帧 'P'（32B）** —— 同布局，magic 'P' (0x50)；f32×4=VrController.Listener.onPose 的 {x,y,z,w}（VrController.java:53/:541-542，accel 倾斜+mag 航向解算产物，Ffb4FrameParser.java:202-244）。**无角速度字段——诚实边界**：BLE 帧终审无可用角速度（docs/00 §5.1、docs/10 §5.1 :238），runtime 侧不得伪造 angular velocity、预测只做 1 帧内插（docs/10 §5.1 硬约束照抄为 runtime 驱动验收项）。

**柄事件帧 'E'（16B）** —— 键沿/触点/电量，事件驱动（VrController.onFrame 分发面 VrController.java:466-486 的直接转录）：

| 偏移 | 类型 | 含义 |
|---|---|---|
| 0 | u8 | magic 'E' (0x45) |
| 1 | u8 | ver=1 |
| 2..3 | u16 | seq |
| 4..7 | u32 | tMs |
| 8 | u8 | kind：0=按键 1=触点 2=电量 |
| 9 | u8 | kind0: bit(0..5，Ffb4FrameParser.java:128 沿判定)；kind1: touchX(0..255)；kind2: 0 |
| 10 | u8 | kind0: down(0/1)；kind1: touchY；kind2: batteryPct（0xFF=未知，VrController.getBattery :104） |
| 11 | u8 | kind1: contact(0/1)；其余 0 |
| 12..15 | — | 保留 0 |

触点流沿用解析层 25ms≈40Hz 节流与沿必发语义（Ffb4FrameParser.java:113），桥不再二次节流。

### 4.4 姿态解算位置定案与延展项

- **P2 交付形态**：壳转发成品四元数（本表），runtime cv10_hmd 直通+按 tMs 做 1 帧内插——解算/回正/外推全部复用壳侧已验证链（AttitudeSolver + DEV-KNOB，docs/10 §5.3「融合器值得投入」的性能优势由壳侧 Mahony+mag 承载），runtime 零融合代码=P2 工期压缩。
- **延展项（非本期，登记不实施）**：docs/10 §4.1 ① 草图的「runtime 侧 9 轴融合」需桥转发原始 9 轴帧——将使 ImuReader 读流循环（ImuReader.java:365-465，高危敏感区）新增逐帧第二出口，触碰设备层热点路径。只有当 P5 实测证明「壳解算+UDP+1 帧内插」的头动延迟不达标（>30ms 验收线，docs/10 §4.2 P2）才立项，届时单独立项评审。
- **可降级（红线，docs/10:242）**：桥静默 ≥500ms（头）/≥1s（柄）→ cv10_hmd 报 lost tracking、cv10_controller 移除控制器——runtime 侧**必须**表现为 OpenXR 语义层降级（app 看到追踪丢失/手柄消失），**禁止**崩溃/退出/黑 overlay；壳侧 send IOException→标记 down→1Hz 重 arm，绝不向上抛。双向均不重连显示状态（显示接管与会话态独立于桥健康度，桥恢复即数据恢复）。

---

## 5. XrBridgeSender 类设计（壳侧新文件，xr/ 包）

### 5.1 定位与数据面挂点

```
ImuReader(IMU 线程) ─→ mSharedImuSink(GlassService.java:309-319 路由器)
                          ├─★新增第二消费者分支: mXrBridge.onHeadPose(x,y,z,w)
                          ├─ sTheaterSink（巨幕出口，先例 GlassService.java:283-289/:311-312）
                          └─ 桌面 Presentation 直投（:313-318 原样）
VrController(GATT binder 线程) ─→ onFrame 分发(VrController.java:452-486)
                          └─★XrBridgeSender 以 Listener 注册(VrController.java:212-219,
                             多监听者 CopyOnWriteArrayList :122；第二消费者先例=
                             MainActivity/测试页共享连接, ARCH-1 报告 :93)
```

- **ARCH-1④ 所有权延伸**：mSharedImuSink 路由器即 ARCH-1 报告预留的「串流/二期 PoseHub 挂点」（开发组_ARCH-1_20261009.md :88「串流/二期 PoseHub 挂点即此路由器」、:115「二期 UDP sink 并入此」）——本设计兑现该预留，挂法=路由器体内**头部增一分支**（匿名私有回调内增分支，DEV-VD §6「匿名私有回调+既有方法内增分支」红线允许项 :82），不建第二个 PoseSink、不动 ImuReader 一行。
- **Ffb4FrameParser 输出转发**：桥不解析帧——消费的是 parser 产物经 VrController 分发后的语义回调（onPose/onButton/onTouch，VrController.java:51-56），与 2D/桌面指针同一条已验证数据面，零重复解析。

### 5.2 类骨架（设计示意，非代码交付）

```
package com.vrglass.glasstheater.xr;

public final class XrBridgeSender implements VrController.Listener {
    // —— 全部实例字段; 零 public static 可变字段; 零 lambda（匿名 Runnable/内部类） ——
    private DatagramSocket mHeadSock, mPadSock;        // 各归一个线程 send, §4.2
    private final byte[]   mHeadBuf = new byte[32];    // 预分配复用
    private final byte[]   mPadBuf  = new byte[32];
    private final byte[]   mEvtBuf  = new byte[16];
    private DatagramPacket mHeadPkt, mPadPkt, mEvtPkt; // arm() 时一次性 new, 复用
    private volatile boolean mArmed;                   // 会话门控(§5.3)
    private int mHeadSeq, mPadSeq, mEvtSeq;            // 仅各自线程写, 免锁
    private volatile long mSentHead, mSentPad, mSentEvt, mErr, mLastHeadMs;

    void arm(InetAddress lo);        // 建 2 socket+3 packet; addListener(this)
    void disarm();                   // armed=false → close; removeListener(this)
    // —— 头侧(ImuUsb 线程调): 从 mSharedImuSink 第二消费者分支进入 ——
    void onHeadPose(float x, float y, float z, float w);   // 手工 LE 写偏移→send
    // —— 柄侧(GATT binder 线程调): VrController.Listener 四方法 ——
    public void onPose(float[] quat);                      // 'P' 帧
    public void onButton(int bit, boolean down);           // 'E' kind0
    public void onTouch(int x, int y, boolean contact);    // 'E' kind1
    public void onState(String s);                         // 忽略(连接态不进桥)
    // —— 诊断 ——
    void dumpDiag(StringBuilder sb);                       // 只读快照, xrstate 用
}
```

要点逐条：
1. **零每帧堆分配**：hot path（onHeadPose/onPose/onTouch）只做手工位移写 byte[]（Ffb4FrameParser.le16 同风格 :290-292）+ 复用 DatagramPacket send；无 String/format/自动装箱/迭代器。send 抛 IOException → mErr++ 并由 disarm 收口，异常不外泄（GlassService 全线 try/catch 纪律同款）。
2. **会话门控**：仅 xrEnter 成功（XR_READY 后）至 xrexit/回收之间 mArmed=true；门控外所有 send 静默短路——桥流量是会话态的函数，桌面/巨幕/VD 期间零 UDP 包。
3. **线程模型**：mHeadSock 仅 ImuUsb 线程写；mPadSock/mEvtBuf 仅 GATT binder 线程写；seq 各归其线程；跨线程可见性只靠 volatile 计数器（诊断读），帧数据本身单线程封闭。
4. **1Hz 重 arm**：send 失败后 disarm→由 GlassService 私有 Handler 回调 1Hz 重试 arm（有限次 10 次后放弃并状态行降级提示），重试逻辑全在壳侧私有方法，不进 receiver/cmd 面。
5. **降级联动**：桥 down 不影响显示会话（§4.4）；xrstate/diag 卡可见 `head=down err=N`，用户可据此判断（诊断页卡片，§7.3）。

### 5.3 GlassService 侧集成点清单（全部=增分支/私有方法/私有实例字段）

| 落点 | 增量 | 红线对照 |
|---|---|---|
| 字段区（:161-168 邻位） | `private xr.XrBridgeSender mXrBridge;` `private volatile boolean mXrActive;` | 私有实例字段（VD 先例 :159-168） |
| mSharedImuSink（:309-319） | 体内首行增 `if (mXrBridge != null) mXrBridge.onHeadPose(x,y,z,w);` | 匿名回调内增分支（DEV-VD :82 允许项） |
| reconcile（:81/:90） | 各加一条件项（§3.3 表） | 结构零改动，双先例 |
| onStartCommand（:1666+） | xron/xroff/xrenter/xrexit/xrstop/xrstate 六分支 | 增 else-if 分支（:1724-1733 vdtest 同款） |
| 静态包装区（:772-787 邻位） | Xr.setEnabled/enter/exit/stop/state 五个 static 只读方法 | 仿 vdTest/vdStop/vdAppCheck 先例（方法非可变字段） |
| hideIdle（:2351-2385） | 顶部邻位增：mXrActive 时 disarm+广播 XR_STOP（与 destroyVdQuiet :2352-2354 同位同级） | 增分支不改时序 |
| onDestroy（:2400-2408） | 增 disarm 一行 | 增分支 |
| 新文件 | xr/XrBridgeSender.java、xr/XrFrame.java、XrDiagReceiver.java、XrEventReceiver.java | 全在新文件，禁 lambda，ecj -source 1.8 |

---

## 6. 分批计划（P2~P5；P1 骨架为前置输入非本稿范围）

> 工期基线=docs/10 §4.2（:222-232）；每批给出集成面边界、预估改动文件、验收口径。批间硬顺序：P2→P3→P4→P5（P3 依赖 P2 的桥链路自证，P4 可与 P3 后半并行，P5 收口）。

### P2 头动（5~8 人日，docs/10:227）

- **集成面边界**：壳=xr/ 新文件+XrBridgeSender 头流+xrenter/xrexit cmd 面+XR_READY 心跳；runtime=cv10_hmd.c（UDP 收+直通/内插）+prober 注册+协议版本握手。**不碰显示通路**（P2 期 runtime 输出仍走 P1 的 hello-world 通路/手机屏），**不碰柄**（'P'/'E' 帧字段预留不发送）。
- **预估改动文件**：壳新增 `xr/XrBridgeSender.java`、`xr/XrFrame.java`、`XrDiagReceiver.java`、`XrEventReceiver.java`；壳修改 `GlassService.java`（§5.3 表）、`AndroidManifest.xml`（receiver+permission 声明）、`DiagnosticsActivity.java`（XR 状态卡 1 行）；runtime 新增/改 `cv10_hmd.c`、`android_prober.c`、monado patch 头。
- **验收口径**：docs/10 §4.2 P2 原文（转头延迟体感 <30ms 含显示通路；1 分钟静置 yaw 漂移 <2°；低头/仰头不翻滚）+ 壳侧回归（桌面/巨幕/VD 零回归、FATAL=0）+ 桥降级演练（§7 行 6：kill 壳侧 socket→runtime 报 lost 不崩溃）。

### P3 显示（5~10 人日，docs/10:228）——⚠ 唯一碰高危区的批，须专门任务书

- **集成面边界**：runtime=comp_window_android displayId 可配 + MonadoView 尺寸/SBS/90°/Y 镜像适配 + 70Hz 锁帧（docs/10:214-215/:188，光学规律复用 docs/06 §9.8 实测 rL=+90/rR=-90）；壳=§3.1/§3.2 完整会话编排（XR_READY 前让位、超时回滚、粘性恢复）。**壳侧不新增任何 GL/表面代码**——所有显示面归 runtime。
- **预估改动文件**：runtime `comp_window_android.c`、`android_custom_surface.cpp/.java(MonadoView)`、显示 patch；壳 `GlassService.java`（xrEnter 编排私有方法+看门狗 Runnable）、`GlassDisplay.java`（displayId 交叉校验出口，只读）。
- **专门任务书必须载明**（P3 任务书模板条款）：
  1. §9.7 声明：4s 稳定窗/插入链路零触碰承诺（§3.4 逐条带入）；
  2. 时序红线：让位只发生在 XR_READY 之后、超时回滚不撤桌面；
  3. 高危实验纪律：每轮显示实验前 force-stop 预览进程、复验 display 状态（docs/06 §9.7 测试纪律 :211 + DEV-VD R3.1 折叠屏预检 :152）；
  4. 里程碑决策点：overlay 通路失败→启用备选（comp in-process Activity Surface → Presentation），备选 Presentation 上屏同样受 4s 窗前置约束，工期 +3~5 人日（docs/10:232 上限 ~36 人日同步改记）。
- **验收口径**：docs/10 §4.2 P3 原文（双眼 SBS 无翻转/镜像；畸变可接受；稳定 70fps 半小时、发热可控）+ 零空档进出（进出各 20 次无黑屏/无 system_server 异常，logcat 无 EPIPE）。

### P4 手柄（3~5 人日，docs/10:229）

- **集成面边界**：壳=XrBridgeSender 'P'/'E' 流激活（§4.3 已设计，P4 仅打开发送）+xrEnter 联动 ensureCtrlBound；runtime=cv10_controller.c + TOUCH profile 五键/触摸板/电量映射 + 指针射线（docs/09 思路）。壳侧预计零新文件（P2 已建）。
- **预估改动文件**：壳 `XrBridgeSender.java`（开柄流）、`GlassService.java`（xrEnter 联动一行分支）；runtime `cv10_controller.c`、`android_prober.c`。
- **验收口径**：docs/10 §4.2 P4 原文（按键延迟 <50ms；指针误差可玩；触摸板滑动映射滚轮/摇杆）+ docs/10 §5.1 诚实边界（不伪造 angular velocity、快甩失锁属预期）+ BLE 断连重连演练（§7 行 8）。

### P5 应用实测（3~5 人日，docs/10:230）

- **集成面边界**：无新代码面（调优配置+诊断增强为限）：broker 实测 2~3 个真实 OpenXR 应用、comp pass 裁剪、分辨率档位（1536²/896²）、长稳；壳=诊断页「XR 兼容性报告」卡片+A/B 回退全演练（§7）。
- **预估改动文件**：runtime 构建配置/patch 调优；壳 `DiagnosticsActivity.java`（报告卡）。
- **验收口径**：docs/10 §4.2 P5 原文（至少 1 个第三方 OpenXR 应用完整可玩；30 分钟无崩溃；记录不支持名单及原因）+ 降级矩阵 12 行逐行过一遍 + 卸载 runtime 回退演练（§7.4）。

---

## 7. 故障降级矩阵 + A/B 一键回退

### 7.1 降级矩阵（12 行；「粘性恢复桌面」= §3.2 序）

| # | 故障 | 检测方 | 壳侧行为 | runtime 侧行为 | 用户可见 |
|---|---|---|---|---|---|
| 1 | 桥总开关关（默认） | xrEnter 前置校验 | 拒绝进入，不动显示 | 无 | 状态行「XR 未开启-去手机设置」 |
| 2 | runtime 未安装 | PackageManager 探测（xrEnter①） | 拒绝+引导安装 | — | 同上形态 |
| 3 | overlay 授权缺失 | xrEnter①授权探测 | 拒绝+引导（授权管理页，PermActivity 先例） | — | 「XR 需要悬浮窗权限」 |
| 4 | runtime 启动超时（8s 无 XR_READY） | 壳私有超时 Runnable | 广播 XR_STOP；桌面全程未撤 | 收 STOP 自回收 | 「XR 启动失败-已回桌面」 |
| 5 | runtime 崩溃（任一进程） | 心跳缺失 ≥12s（私有看门狗） | mXrActive=false→粘性恢复桌面 | （进程已亡，系统回收窗口） | 「XR 运行时已断开-已回桌面」 |
| 6 | IMU 桥断（socket 静默/壳 send 异常） | runtime ≥500ms 计时；壳 send 异常 | 标记 down→1Hz 重 arm（≤10 次）→降级提示 | cv10_hmd 报 tracking lost，**不崩溃**（docs/10:242） | 应用内追踪丢失提示（app 自身语义） |
| 7 | 柄桥断（≥1s 无 'P'/'E'） | runtime 计时 | 同行 6 机制（pad socket 独立） | cv10_controller 移除控制器 | 手柄从应用中消失，应用正常 |
| 8 | BLE 手柄断连 | VrController 现有重连 | 无新增（事件流断续即行 7 表现） | 控制器消失/重现 | 现有重连体验 |
| 9 | 会话中拔眼镜 | DisplayListener→hideIdle 既有链 | 顶部增分支：disarm+XR_STOP | 目标 display 消失，自行回收 | 拔线即回手机态（现状语义） |
| 10 | OpenXR 应用崩溃 | runtime session 空闲+XR_EXITED(reason=1) | 状态行提示，不自动退出 | overlay 回移交画面，心跳继续 | 「应用已退出-可回桌面或再启动」 |
| 11 | 会话互斥（VD 上镜中/巨幕中点 XR，或反之） | xrEnter①互斥守卫 / VD 链路现有守卫 | 拒绝+提示（VR 与 VD 互斥：共用接管语义） | — | 「请先退出当前会话」 |
| 12 | IMU 未授权（用户拒弹窗） | xrEnter①（可降级进入） | 允许进入但桥只发 flags=0 空头帧 | 恒 lost tracking | 「头动不可用（未授权 IMU），显示/手柄正常」 |

### 7.2 A/B 一键回退设计（项目三通道惯例：诊断页卡片 + broadcast + cmd）

1. **cmd 通道**：`xrstop`（强制回收，幂等）/`xrstate`（取证）——任何异常一条命令收敛回桌面（仿 vdstop 先例 GlassService.java:1727-1730）。
2. **broadcast 通道**：`am broadcast -a com.vrglass.glasstheater.XR_STOP / XR_STATE / XR_ENTER / XR_EXIT -n …/.XrDiagReceiver`——免 UI 收敛与取证（VdDiagReceiver 免 UI 通道先例，DEV-VD R2 :121）。
3. **诊断页卡片**：DiagnosticsActivity「眼镜」区新增 XR 卡（状态行+进入/退出/强制回退三钮+桥统计），与「应用上镜自检」卡同区同形（DEV-VD3 入口三件套先例，DEV-VD 报告 V2 :173）。
4. **物理级回退（最终兜底）**：卸载 Runtime APK——broker 随包消失，任何 OpenXR 应用经 Khronos loader 查询不到 runtime（自然回退到「无 runtime」报错），壳 APK 零依赖零残留；xr_enabled 关闭即可达到日常等效（入口消失）。回退优先级：xrstop → xr_enabled=off → 卸载 runtime。
5. **粘性原则**：一切回退的落点是「2D 待机页可见」（现状主链，长期验证稳定，docs/06 §9.7/:225），3D 桌面恢复永远走既有 desk3d/4s 窗/handoff 链，回退路径上零新时序。

### 7.3 可观测性

xrstate dump（§2.4）+ logcat tag 约定：壳 `XrBridge`/`XrSession`，runtime `cv10_hmd`/`cv10_comp`——与既有 VdSession/GlassService 日志取证习惯一致（DEV-VD 清单「logcat 过滤」用法 :140）。

---

## 8. 红线自检表

| # | 红线 | 本设计处置 | 自检 |
|---|---|---|---|
| 1 | 禁 lambda（壳侧新增代码，ecj -source 1.8） | xr/ 包四个新文件+GlassService 增量全部匿名内部类/显式 Runnable；runtime APK 为独立 gradle 工具链（docs/10 §4.1），**壳红线不外溢、runtime 不受 ecj 约束**（边界显式声明） | ✅（实施批以 grep 复核，DEV-VD :83 先例） |
| 2 | 无新 public static 可变字段 | 新增 static 仅：Xr 五个只读包装方法、XrFrame 常量、receiver 私有 clamp 方法；会话态=mXrActive/mXrBridge 私有实例字段 | ✅ |
| 3 | VrGlRenderer 高危区 | 零触碰（显示面全归 runtime；壳侧无任何 GL/表面新增代码） | ✅ |
| 4 | §9.7 4s 稳定窗高危区 | 时序零触碰：postDeskSettle/4000ms/mDeskSettlePosted/showIdle/hideIdle 逐行不动（§3.4 四条论证）；xrEnter 前置条件把 XR 显示操作锁死在稳定窗外 | ✅（P3 任务书复述承诺） |
| 5 | reconcile 高危区 | 仅两处条件项：:81 加 `!mXrActive`（mTheaterActive 同形态）、:90 加 `!mXrActive`（mVdPres==null 空判先例，DEV-VD :18）；周期/结构/其余分支零改动 | ✅ |
| 6 | 产品零 root | IMU=USB Host API（ImuReader.java:168-171，修订注定案）；BLE=GATT；显示=DisplayManager；runtime overlay=SYSTEM_ALERT_WINDOW 用户一次授权；全链无 su/pm root 面；不复活 DEV-VD V1 已撤销的 root 自动拉起形态 | ✅ |
| 7 | 子进程崩溃隔离 | 双包双进程（§1.3）：runtime 崩溃→壳看门狗粘性恢复；壳崩溃→runtime 桥静默降级不崩溃（docs/10:242 硬约束写入 runtime 驱动验收）；system_server 零新增风险面（§9.7 纪律） | ✅ |
| 8 | 权威文档只读/看板不碰/只新建自己文件 | 本文为唯一新建物；docs/00/01/06/10、看板、工作日志零改动 | ✅ |

---

## 附A：【待验证】汇总（P1/P2/P3 任务书输入）

| # | 事项 | 定案批次 | 依据 |
|---|---|---|---|
| 1 | overlay 投 CV10 外接 display 的尺寸/方向/SBS 行为 | P1 首要实验 / P3 定案 | docs/10:186/:261 |
| 2 | 备选显示方案（in-process → Presentation）启用与否 | P3 里程碑决策点 | docs/10:186/:232 |
| 3 | CV10 displayId 枚举形态与 70Hz 模式 | P1（dumpsys） | docs/10:263 |
| 4 | UDP 桥长时稳定性/功耗/延迟（1021Hz 源→250Hz 级桥流量） | P1/P2 实测 | docs/10:262 |
| 5 | 42430/42431 端口本机占用 | P1 netstat | §4.2 |
| 6 | 双包同签名 keystore 在 CI 可用 | P1 骨架期 | §1.3 |
| 7 | broker 对第三方 OpenXR 应用发现/加载成功率 | P5 | docs/10:265 |
| 8 | DatagramSocket 双线程 send（已用双 socket 规避，无需验证，留档） | — | §4.2 |
| 9 | 「壳解算直通」头动延迟是否达标（不达标才立项 runtime 侧融合+原始帧桥） | P5 实测裁决 | §4.4 |
| 10 | 会话前 sDeskMode=true 时 xrExit 后 3D 桌面自动恢复的完整链路体验 | P3 实测 | §3.2 ⑤ |

## 附B：对既有文档的两处显式偏差登记

1. **UDP 桥协议格式**：docs/10 §2.1/§4.1 草图为 PHx 文本协议，本设计定案二进制定长帧（§4.1 四条理由），已在 §4.1 声明为有意偏差。
2. **runtime 侧融合位置**：docs/10 §4.1 ① 草图为 runtime 内 9 轴融合；本设计 P2 定案「壳解算直通+1 帧内插」，runtime 融合降级为 P5 不达标时的延展项（§4.4）——不改变 docs/10 §3 路线裁决与 §5 硬约束任何结论。
