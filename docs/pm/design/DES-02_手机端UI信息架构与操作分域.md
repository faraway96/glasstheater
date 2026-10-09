# DES-02 手机端 UI 信息架构与操作分域（V1 体验打磨主线）

> 编号：DES-02 ｜ 组：设计组 ｜ 日期：2026-10-08 ｜ 状态：待 PM 评审
> 范围：手机端 App 功能全清单（P0/P1/P2）、信息架构与页面结构、样式规范、**手机/眼镜/手柄操作分域总表**、实现落点（对照 EXP-01 代码地图）、无眼镜自测路径。
> 前置配套：`docs/pm/design/DES-01_进场流程与授权激活设计.md`（进场状态机/授权/IMU 选项）。
> 样式基调：原生 Material（现有 `AppTheme = Theme.Material.NoActionBar`，`app/res/values/styles.xml:3-9`），**无第三方 UI 框架**（纪律）。

---

## 0. 结论速览

- 现有 `MainActivity` 是**单页 ScrollView 平铺 12 个按钮**（`activity_main.xml:1-124`），已到可维护性边界。本设计改为**底部导航 4 tab**（影院 / 眼镜 / 手柄 / 设置），实现上用「单 Activity + ViewFlipper 切换可见性」，零第三方库、零新组件依赖。
- 操作分域铁律：**眼镜端只保留「佩戴中不可替代、必须镜内完成」的操作**（播放暂停/回正/面板显隐/桌面导航/模式切换），全部为手柄按键或指针点击，**眼镜端永远没有键盘输入**；其余 100% 归手机（有键盘）+ 手柄（快捷键）。
- 每项功能标注【现状/新增/修改】；高风险类改动（`GlassService`/`VrGlRenderer`）显式标出。

---

## 1. 功能全清单（P0 = 本版必须有 / P1 = 紧随 / P2 = 以后）

### 1.1 现有功能盘点（全部来自代码实证）

| 功能 | 现状实现 | 引用 |
|---|---|---|
| 媒体库选片 | MediaStore 扫库（最近优先倒序）→ ListView 点选播放 | `MainActivity.loadVideos :174-200`、`launch :236-249` |
| URL 播放 | 输入框 + 「播放」按钮（本地路径/网络 URL 均可） | `MainActivity :115-126` |
| 镜像投屏 | MediaProjection → GL SBS → 眼镜（三档矫正） | `MirrorActivity/MirrorService`（EXP-01 §1.4） |
| 测试卡 | SBS 几何验证 | `TestCardActivity + SbsTestView`（EXP-01 §1.5） |
| IMU 测试 | Hz/帧/姿态/回正/镜像开关 | `ImuTestActivity`（EXP-01 §1.5） |
| 3D desk 开关 | 「3D desk on glasses」按钮 → `enable3dDesk` | `MainActivity :103-109`、`GlassService :227-231` |
| 巨幕桌面入口（旧 V2.5 无线显示器） | 「🖥️ 巨幕桌面」按钮 | `MainActivity :98-102`（⚠️ docs/06 §9.6 警告勿与预览混跑） |
| 手柄连接开关 | 「手柄连接」toggle → `VrController.start/stop` | `MainActivity.toggleVrCtrl :139-165` |
| 手柄扫描（GATT 探测） | BLE 扫描页 | `BleScanActivity`（EXP-01 §1.5） |
| 手柄测试（手机端） | 5 键沿+计数/姿态/90° 校准/轴向/平滑三档 | `ControllerTestActivity`（EXP-01 §1.5） |
| 权限管理页 | 6 行授权状态+一键申请 | `PermActivity`（EXP-01 §1.5） |
| 巨幕播放控制 | ◀◀/⏸/▶▶/旋转/适应/3DoF/3D/回正/进度条/退出 | `activity_glass_play.xml:49-149`、`GlassPlayActivity :60-80` |
| 显示器状态卡 | 外接屏枚举列表 | `MainActivity.updateStatus :262-276` |
| 手机源输入件 | 音量键=确认、双指=回正（源=2 时拦截） | `MainActivity :212-234` |

### 1.2 分级清单（P0/P1/P2）

| 级 | 功能 | 标注 | 说明 |
|---|---|---|---|
| **P0** | 底部导航 4 tab 改版 | 新增 | 见 §2；承载下列全部入口 |
| **P0** | 眼镜状态卡（连接/授权/模式/手柄四行） | 修改（自 `updateStatus` 升级） | 常驻「眼镜」tab 顶部 |
| **P0** | 插入引导卡：模式二选一（标准/VR）+ 记住偏好 | 新增 | DES-01 §4；替代裸「3D desk on glasses」按钮 |
| **P0** | 待机页四段改版 + 模式按钮 | 修改 | DES-01 §2.3 |
| **P0** | 授权管理页白话化 + 折叠高级区 | 修改 | DES-01 §3.3；`PermActivity` 文案层改造 |
| **P0** | 媒体库 tab（列表+URL 合并，权限后置申请） | 修改 | 功能不变，时机改为首次进 tab（DES-01 §3.2） |
| **P0** | 手柄 tab（连接开关 + 状态 + 测试入口合并） | 修改 | 功能不变，入口聚合 |
| **P1** | 播放控制条精修：上/下集快捷 + 音量手势提示 | 修改 | `activity_glass_play.xml` 已有全按键，只补 UX 文案与触区（≥48dp） |
| **P1** | 媒体库搜索/过滤（文件名包含匹配） | 新增 | 纯本地过滤，无新权限 |
| **P1** | 播放历史/继续观看（最近 5 条置顶） | 新增 | SharedPreferences 记 path+position |
| **P1** | 手柄 10 分钟未连自动停扫 | 新增 | DES-01 §6.1；`VrController` 加一个 Handler 超时 |
| **P1** | POST_NOTIFICATIONS 一次性申请 | 新增 | DES-01 §3.1 #6 |
| **P1** | 待机页无眼镜预览 harness（StandbyPreview） | 新增 | 见 §5；服务 §5 自测 |
| **P2** | 桌面内巨幕选片流（桌面媒体库 → 手机确认弹窗） | 新增 | 依赖 `DeskMedia`（现状桌面媒体库已可点播 `GlassService.onPlayMedia :673-676`） |
| **P2** | 字幕/音轨选择 | 新增 | MediaPlayer 接口可达，工作量另评 |
| **P2** | 帧时间统计面板（若 DES-01 §6.3 已纳入则前移 P1） | 新增 | docs/00 §7.1 对策③ |
| **P2** | ConfigStore 收敛（十余个 static volatile 旋钮，EXP-01 R7 / docs/00 §7.6） | 修改 | 独立技术债任务，不混入本版 |
| **P2** | 旧 V2.5 巨幕桌面入口降权/隐藏 | 修改 | docs/06 §9.6 已警告误触风险，移入「设置→开发者」折叠区 |

**排除项**（本版不做，与看板一致）：OpenXR/PC 串流（🧊）；手柄 OTA（docs/00 §7.7 明确不做）；电致调光（docs/01 排除）。

---

## 2. 页面结构图（信息架构树）

**选型：底部导航（4 tab），不用抽屉。** 理由：单手可达（Flip5 折叠态下半屏操作）、tab 数 ≤5 无需抽屉、每个 tab 都有常驻状态可扫（状态卡）。

```
MainActivity（单 Activity + 底部导航，ViewFlipper 换页）
├─ Tab1 影院
│   ├─ 权限条（无媒体权限时显示）→ [去授权]（P0，修改）
│   ├─ 媒体库列表（名称/时长/路径两行项，点选=播放）
│   │   ├─ 长按项 → 「投眼镜并循环」快捷（P2）
│   │   └─ 搜索框（P1）
│   ├─ URL 行：输入框 + [播放]（现状保留）
│   └─ [镜像投屏]（现状保留）
├─ Tab2 眼镜
│   ├─ 状态卡：眼镜屏 ✔/✘ · USB 授权 · 当前模式 · 手柄状态（P0）
│   ├─ 插入引导卡：标准模式 / VR 模式 二选一 + [记住我的选择]（P0，新增）
│   │   ├─ 选 VR 且 USB 未授权 → 内联「[授权]」（静默优先，DES-01 §3.3）
│   │   └─ 「插入后自动进 VR」开关（默认关，P1）
│   ├─ [眼镜测试卡] [IMU 测试]（现状入口收纳）
│   └─ 技术状态明细（display 列表，折叠；现状 updateStatus 输出收纳于此）
├─ Tab3 手柄
│   ├─ 状态行 + [连接/断开] 大按钮（现 toggleVrCtrl 升级）
│   ├─ [手柄测试（手机）] → ControllerTestActivity（现状）
│   ├─ [BLE 扫描（GATT 探测）] → BleScanActivity（现状，开发者向）
│   └─ 提示行：「手柄唤醒即自动重连；双击触摸板=回正」
└─ Tab4 设置
    ├─ [授权管理] → PermActivity（白话化，DES-01 §3）
    ├─ [待机页预览]（P1 新增，见 §5）
    ├─ [开发者]折叠区：巨幕桌面(V2.5)、日志开关(raw/cal)、ConfigStore 导出(P2)
    └─ 关于：版本/构建日期
```

**眼镜端页面树**（对照，非本稿主体，详见 DES-01 §2.3）：

```
2D 待机页(StandbyView)：身份区→时钟区→状态区→引导区→[VR 模式按钮]→[🧪 测试]
   └─ 测试页(TestPadView)：现状不动
3D 桌面(DeskScene)：现状不动（Dock 四组 + 媒体库 + 应用网格 + 设置面板）
巨幕(GlassPlayActivity 上眼镜屏)：现状不动
```

### 2.1 样式基调简明规范（原生 Material）

| 项 | 规范 | 依据/理由 |
|---|---|---|
| 主题 | 沿用 `AppTheme`（Material 深色，`styles.xml:3-9`） | 现状；眼镜场景 App 多在暗环境使用 |
| 主色 | `#ff9d3f`（琥珀，现 colorAccent） | 现状全链一致（StandbyView 标题/播放页手柄行同色） |
| 语义色 | 成功 `#1B8A3A` / 错误 `#B3261E` / 次要文字 alpha 0.6 | `PermActivity :127` 与 `:94` 现状 |
| 字号 | 标题 16sp / 正文 14sp / 辅助 12sp / 状态卡等宽 13sp monospace | 现状混用 12-16sp，收敛为四档（`activity_main.xml:18`、`activity_perm.xml` 行样式沿用） |
| 触控目标 | ≥48dp 高（现按钮默认满足；新增内联小按钮注意） | Material 单手规范 |
| 横竖屏 | 主界面竖屏单手；播放页 `configChanges` 全保留（manifest:93-96 现状）横屏出宽控制条 | Flip5 折叠/展开双态 |
| 列表项 | 两行（名称 + 时长·路径），现 `simple_list_item_2` 样式保留 | `MainActivity :44-58` |

---

## 3. 操作分域总表（一行一个操作）

设计原则：**眼镜端只保留「不可替代在镜内完成」的操作**（佩戴中、手机不在手边时的控制 + 桌面内导航），全部经手柄按键/指针，无键盘输入；键盘输入类 100% 手机端。

| 操作 | 手机端 | 眼镜端 | 手柄 | 说明 |
|---|---|---|---|---|
| 选片（媒体库） | 影院 tab 列表点选【现状】 | —（无键盘） | VR 桌面媒体库面板射线点播【现状 `GlassService.onPlayMedia :673-676`】 | 手机为主入口；桌面轮播兜底 |
| URL 播放 | 影院 tab 输入+播放【现状】 | — | — | 键盘只在手机 |
| 播放/暂停 | 控制条 ⏸【现状 `activity_glass_play.xml:62-67`】 | — | Home 键【现状 `GlassPlayActivity :64`】 | 佩戴中镜内可完成 |
| 音量 | 手机音量键（系统）【现状，线控=标准音量键 docs/01:18】 | — | 手柄音量±键【现状 `GlassPlayActivity :65-68`】 | 双通道冗余 |
| 进度 | SeekBar 拖动【现状 `:134-140`】 | — | —（触摸板拖进度 P2 再评） | 手柄无精确指向进度需求 |
| 上/下集 | ◀◀/▶▶【现状 `:55-75`】 | — | P1：巨幕内返回键长按=下一集（待评审） | |
| 画面比例/旋转 | 适应/充满、旋转 0/90/180/270【现状 `rotate/stretch :76-89`】 | — | — | 纯设置类归手机 |
| 3DoF 头动开关 | 「3DoF:开/关」【现状 `btn3dof`】 | — | — | 开关类归手机 |
| SBS 3D 开关 | 「3D:开/关」【现状 `btn3d`】 | — | — | 同上 |
| 面板显隐（播放控制条收起） | —（手机端本就看得到） | — | 触摸板按压【现状 `GlassPlayActivity :70`】 | 镜内不可替代：摘下手机看片时唯一控制 |
| 退出播放 | 退出按钮【现状 `:26-30`】 | — | 返回键【现状 `:69`】 | 双通道 |
| 回正 | 「回正」按钮【现状 `btncenter`】；双指触屏（源=2）【现状 `MainActivity :225-234`】 | — | 双击触摸板 / Home 长按【现状 `GlassService :174-186,395-398`】 | 全源回正统一语义 |
| 镜像开关 | 影像投屏入口 + 三档矫正【现状 MirrorActivity】 | — | — | 授权弹窗在手机 |
| 2D↔VR 模式切换 | 引导卡二选一（记住偏好）【P0 新增】 | 待机页模式按钮【P0 新增，DES-01 §2.3⑤】 | 手柄指针点待机页按钮 | 三入口同链路（desk3d/desk2d），4s 稳定窗统一生效 |
| 指针源切换 | 设置页（P1 收纳）【现状散在 ControllerTest/桌面面板】 | VR 桌面设置面板三键【现状 `SettingsUi` + `onPointerSrcCycle :677-684`】 | — | docs/00 §2 手动切换，不自动降级 |
| 手柄连接 | 手柄 tab 大按钮【现状 `toggleVrCtrl` 升级】 | —（指针出现即连接反馈） | 唤醒手柄即自动重连【现状 `VrController mRescan :137-140`】 | 30s 扫描超时提示（现状 `:141-149`） |
| 手柄测试/90° 校准 | 手柄 tab → 测试页【现状 ControllerTestActivity】 | 🧪 测试按钮 → TestPadView【现状】 | 按键自检 | 双端并存，多监听互不干扰（`ControllerTestActivity :12-14`） |
| 授权 | 设置→授权管理 + 引导卡内联【P0 修改】 | —（仅引导区提示行）【P0 新增】 | — | 眼镜端无授权 UI，只透传状态 |
| 桌面亮度/音量 | —（手机设置不动眼镜屏） | VR 桌面设置面板滑条【现状 `SettingsUi`，亮度走窗口 screenBrightness 零权限 docs/06 §9.3】 | 射线拖动滑条【现状 ViewPanel MotionEvent 注入】 | 眼镜屏亮度只能镜内/桌面窗口调 |
| 桌面应用启动 | —（不在手机列） | VR 桌面应用网格【现状 P3】 | 射线点选/触摸板翻页【现状 docs/06 §9.4】 | V1 打磨不动 |

**分域判据速查**：①要打字 → 手机；②佩戴中临时控制 → 手柄；③戴镜状态下的视觉确认/桌面导航 → 眼镜+手柄；④一切设置与授权 → 手机。

---

## 4. 每个新增/改动的实现落点（对照 EXP-01 代码地图）

| # | 改动 | 落点（类/布局） | 要点与风险 | 标注 |
|---|---|---|---|---|
| 1 | 底部导航骨架 | `MainActivity.java` + `activity_main.xml` 重构：外层垂直 LinearLayout = ViewFlipper(内容) + 水平 LinearLayout(4 tab 按钮)；tab 切换=`setVisibility`，全部匿名内部类 OnClickListener（现风格 `:67-126`） | 低风险（纯手机 UI，不触设备层）；现有 12 个按钮原样搬入各 tab，逻辑零改动 | 修改 |
| 2 | 眼镜状态卡 | `MainActivity` 新增私有方法 `bindGlassCard()`：读 `findGlassDisplay()`（`:251-260` 现成）+ `GlassService` 新增静态查询 `isUsbGranted()`/`currentMode()` | **GlassService 属核心类**（EXP-01 §1.7）：只加 2 个 static 只读方法与 1 个模式字段，不动 reconcile/稳定窗/sPlaying 协议 | 修改（低风险面） |
| 3 | 插入引导卡 + 模式持久化 | `MainActivity`（引导卡 View）+ 新增 `ModePrefs.java`（SharedPreferences 读写「标准/VR/自动进VR开关」）+ 选 VR 时调现成 `GlassService.enable3dDesk`（`:227-231`） | 低风险；不引入新权限；持久化落点将来并入 ConfigStore（docs/00 §7.6） | 新增 |
| 4 | 自动进 VR 定时器 | `GlassService`：插入后 postDelayed 15s → 复验在屏+非播放 → 发 desk3d（复用现 Handler `mHandler`） | **中高风险（涉插入时序）**：默认关；触发链=已验证 desk3d 路径；开关状态读 `ModePrefs`；代码注释须引 §9.7 | 新增（默认关） |
| 5 | 待机页四段+模式按钮 | `StandbyView.java`（新增引导区绘制+`mModeBtn` 矩形+`hitMode()`）+ `GlassService.handlePrimaryDown :376-382` 增加命中分支 + `updateStandbyInfo :482-492` 文案扩展 | 中风险：`GlassService` 高风险类但只加分支；`StandbyView` 纯 View 低风险；hitTest 模式照抄 `:81-82` | 修改 |
| 6 | 授权白话化 | `PermActivity.java`：`row(...)` 文案参数白话化 + Shizuku 三行收进折叠区 + USB 行补「免弹窗」按钮（静默优先逻辑已有 `:193-211`） | 低风险（文案与入口层级，授权逻辑零改动） | 修改 |
| 7 | 拒绝冷却标志 | `GlassService.startDeskImu` 加 `sUsbDialogShownThisSession` boolean | 低风险；防 reconcile 反复弹窗 | 新增 |
| 8 | 媒体权限后置 | `MainActivity :128-131` 移除启动即申请，改影院 tab 首次可见时申请 | 低风险 | 修改 |
| 9 | 帧时间统计（若纳入） | `VrGlRenderer.drawViewport` 计时段（只计数）+ `ControllerTestActivity`/设置页展示 | **高风险类**（EXP-01 §1.7：roll/FOV/轴系标定密集）——只加 long 相加与计数，禁止动渲染路径；建议与 EXP-01 R3 清理同批评审 | 新增（高风险标注） |
| 10 | 手柄停扫超时 | `VrController`：连接成功即 Handler 清理；未连 10min → `stop()`（复用 `mScanTimeout` 模式 `:141-149`） | 低风险（`VrController` 高交互面但改动为独立超时） | 新增 |
| 11 | 待机页预览 harness | 新增 `StandbyPreviewActivity`（把 `StandbyView` 挂手机 Activity，喂假时钟/假指针） | 低风险；manifest 注册 exported=false（同 `DeskPreviewActivity :78-80` 形态） | 新增 |
| 12 | 播放历史/继续观看（P1） | `MainActivity` + SharedPreferences；`GlassPlayActivity` onStop 记 position | 低-中（GlassPlayActivity 中风险面，只加两行持久化） | 新增 |

**实现纪律（全部条目适用）**：禁 lambda → 匿名内部类（`VrController.java:32` 注释明示，EXP-01 §2.2 管线硬约束）；无 Gradle/aapt -A 路径坑不涉新资源；`GlassService`/`VrGlRenderer` 改动须在 PR 描述标注风险与回归面；新控件不引第三方库。

---

## 5. 无眼镜自测路径（DeskPreviewActivity / 单机）

| 可自测项 | 路径 | 依据 |
|---|---|---|
| VR 桌面渲染/射线/设置面板/媒体库轮播 | `DeskPreviewActivity`（`exported=false`，须 ADB 启动：`am start -n com.vrglass.glasstheater/.DeskPreviewActivity`；单眼/`--es mono 0` 双目） | docs/06 §9.6、EXP-01 §3.1（⚠️ 当前会话 ADB T0 未授权，EXP-01 §3 前置事实②） |
| 已知缺口：预览下应用网格翻页不可达 | `DeskPreviewActivity.dispatchTouchEvent :256-287` 未把滑动转发 `DeskScene.onTouch` | EXP-01 §3.1 存疑项——建议随 DEV-V1UX 补 4 行转发 |
| 2D 待机页新版式 | P1 新增 `StandbyPreviewActivity`（§4 #11）：假数据驱动 StandbyView，版式/引导文案/hit 区域无需眼镜 | 新增（现状无 2D 待机页 harness） |
| 授权管理页 | 直接打开 `PermActivity`：状态检测/Shizuku 折叠区/文案全可验；仅「USB 已插入」状态行需真机 | `PermActivity.refresh :133-165` |
| 手柄全功能 | 手柄 tab：连接/测试页按键计数/姿态/校准，多监听不杀眼镜侧连接 | `ControllerTestActivity :12-14` |
| 媒体库/URL/播放控制条 UI | 影院 tab 全可验；点播放无眼镜时行为**待实机确认**（`GlassPresentation` 无外接 display 时的表现，建议预览时提示「需眼镜」——`DeskPreviewActivity.onLaunchTheater :160-162` 已是同款兜底文案） | 现状 |
| 模式引导卡/偏好持久化 | 全可验（纯手机逻辑+SharedPreferences） | §4 #3 |
| 自动进 VR 定时器 | 逻辑可用假 display 状态单测；真实插入时序**必须实机**（DES-01 §7 C5） | §4 #4 |

---

## 6. 风险与回归面汇总（给 PM/验证组）

1. **最高风险改动只有两处**：`GlassService`（#2/#4/#5/#7，均为加法且避开 reconcile/稳定窗/sPlaying 协议）与 `VrGlRenderer`（#9 只加计数）。建议这两处各自独立 PR + EXP-01 §1.7「改动前必读注释」流程。
2. **回归门禁**：DES-01 §7 A1（插入不崩 §9.7）+ C2/C6（桌面/巨幕移交粘性）每次合包必跑；无眼镜回归用 DeskPreview 9 项（EXP-01 §3.1，VER-01 基线）。
3. **待实机确认项汇总**：无眼镜点播放的表现；ROM 蓝牙扫描定位开关；90Hz 屏模式切换行为（影响 P2 降帧）；§9.7 复现归因（影响 #4 开关默认值翻转）。

---

*DES-02 完 ｜ 配套：`docs/pm/design/DES-01_进场流程与授权激活设计.md`*
