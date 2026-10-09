# DES-04 眼镜 2D 桌面设计提案（StandbyView 美观化 · 功能升级版）

> 编号：DES-04 ｜ 组：设计组 ｜ 日期：2026-10-09 ｜ 状态：待 PM 评审（**v3：§8 按用户拍板重写——真屏直启否决，可信虚拟屏「应用上镜」转正为实施章**；v2：镜像投屏 + 手机应用网格并入，IA 重平衡）
> 任务缘起：用户实机反馈「待机页比较简陋，是不是直接做成美观的 2D 桌面」→ 用户定调升级「待机页应该不只是美化，还要承载眼镜 2D 桌面的功能」→ PM 改任务书（看板 #2 升级版）→ 用户拍板方向并指定增补两项。
> **一句话定位**：把插入眼镜后的 2D 首屏从「信息面板式待机页」升级为「一屏式媒体桌面」——躺姿不掏手机即可选片播放、续看、切模式、调亮度、**遥控手机投屏、启动手机应用**；氛围（时钟）仍是画面的主角。
> **范围边界（回答用户「是不是直接做成 2D 桌面」的度）**：本轮做的是**单屏桌面**——主页一屏放下，翻页只在媒体轨内部；「手机应用网格」以**覆盖层**形态进入（点开全屏网格，返回键退出），不做常驻图标主屏；「手机式主屏」（多页滑动 / 长按编辑 / 壁纸）不属本轮，见 §9 下版展望。3D 桌面（desk-alpha1）不受影响，两者是模式关系不是替代关系。
> **基线声明**：本文引用行号以 **0fe3e82 基线 + 当前工作副本**为准；FIX-01 正在施工 GlassService / GlassPlayActivity（工作副本已从 1008 行漂移至 1156+ 行），**行号会漂移，以函数名/语义为锚**。纪律：设计稿只读代码，除本文件外不动任何文件。

---

## 0. 结论速览

1. **视觉方向**：三选一推荐 **方向 A「夜航提纯」**（§3）——纯黑底 + 超大细字重时钟主角 + 表面色卡片，琥珀只给交互；Apple TV 航拍屏保的克制 + macOS 夜览时钟的大字美感，零照片素材、零常驻动画。
2. **IA（v2 重平衡）**：氛围层（上）→ 媒体区（中，核心）→ **手机桥（新：投眼镜 + 应用网格两格，ghost 弱形态）** → Dock（收 4 个高频不变）→ 状态/引导一行（底缘）；应用网格 = 全屏覆盖层（§1）。**扩容决议：Dock 不加格**——6 格 Dock 每格仅 196px 宽且把中低频操作混入高频行；镜像/应用升级为与媒体区相邻的独立「手机桥」区块，ghost 描边形态与 Dock 实格形成层级。
3. **交互**：全部走现成链路——指针（handlePose/pushPose）、轻点确认（handlePrimaryDown 扩展为**命中区域表分发**）、Home 长按回正（现成）；返回键扩展为「关闭最上层浮层」（应用网格/亮度托盘）；触摸板滑动翻页降级为 P1（§2 诚实标注）。
4. **实现**：**StandbyView 就地演进**（保留类名/SBS 几何/CONTENT_SCALE/预览 harness），总计 ~660 行级（P0 裁至 ~450）；零 GL、零常驻动画，主页 ~57 draw call/眼，预算 ≤2ms/帧（§7）。
5. **应用上镜路线定案（§8，用户 2026-10-09 拍板「真屏直接启动应该不可行」）**：真屏直启（setLaunchDisplayId 到眼镜物理屏）**否决移除**——§9.7 同族热插拔风险不赌；**可信虚拟屏转正**——`ShellService.createTrustedDisplay`（现成，scrcpy 式 shell 特权）→ ImageReader 收帧 → GL 合成上镜；**1600×900 横屏 VD + 全屏接管 + shell `input -d` 注入**；DEV-DESK2D 先接手机启动（临时），DEV-VD 批替换为 VD 链路。
6. **PM 初稿三处修正**（§1.2，均有代码依据）：onPlayMedia 落点精确化、「正在播放卡」改「继续观看卡」、滑动翻页 P1 化。

---

## 1. 功能与 IA

### 1.1 桌面一块屏的信息架构（v2）

```
┌──────────────────────────────────────────┐
│  GLASSTHEATER（字标 28px，弱化）             │ 氛围层
│  10月9日 周五（42px 二级灰）                  │
│  10:42（260px 细字重白，绝对主角）:07（90px灰） │ ← 躺姿裸眼第一读点
├──────────────────────────────────────────┤
│  最近视频        ◀ 1/5 ▶（页控）             │ 媒体区（核心）
│  ┌────────────────────────────────┐      │
│  │ 继续观看：流浪地球2.mp4  看到 12:34/1:58 │      │ ← 有历史才出现
│  │ ▓▓▓▓▓▓▓░░░░░░░░（琥珀进度条）           │      │
│  └────────────────────────────────┘      │
│  ┌────┐ ┌────┐ ┌────┐ ┌────┐           │
│  │封面 │ │封面 │ │封面 │ │封面 │  ← 4 卡媒体轨 │
│  └────┘ └────┘ └────┘ └────┘           │
│  片名     片名     片名     片名            │
├──────────────────────────────────────────┤
│ ┌· · · · · · · · · ·┐ ┌· · · · · · · · ·┐│ 手机桥（ghost 描边弱形态）
│ │ 手机投眼镜          │ │ 手机应用          ││ ← 新增：遥控触发 / 覆盖层入口
│ │ 需在手机点一次确认   │ │ 在手机上打开 ·24个 ││
│ └· · · · · · · · · ·┘ └· · · · · · · · ·┘│
├──────────────────────────────────────────┤
│ ┌────────┐┌────────┐┌────────┐┌────────┐ │ Dock（收 4 高频，不变）
│ │进 VR 桌面││关闭画面 ││亮度·100%││  测试   │ │
│ └────────┘└────────┘└────────┘└────────┘ │
│  眼镜已连接 · 手柄 85% · 标准模式（34px 三级灰）│ 状态/引导一行
│  （引导存在时此行变琥珀提示，DES-01 ④语义）     │
└──────────────────────────────────────────┘
  〔手机应用〕点开 → 全屏覆盖层：4×2 网格 8 个/页 ×3 页（§4.2）
```

**扩容决议（Dock 四格 vs 六格）**：镜像 + 应用并入 Dock 的方案否决——①每格宽度 300→196px，38px 标签「手机投眼镜」5 字已顶格，可读性崩；②Dock 语义=佩戴中**高频**镜内操作（模式/亮度/关画面/测试），镜像与应用是**中低频的「手机桥」功能**，混排让 Dock 失去「一排手都该往哪放」的肌肉记忆；③独立桥区块用 ghost 描边（无填充）与 Dock 实格分层，视觉权重递减：媒体卡＞Dock＞手机桥，符合「一屏一主任务」。

四层+桥职责与排序理由（继承 DES-01 §2.3「是什么→活着吗→什么状态→做什么」动线）：

| 层 | 内容 | 视觉权重 | 排序理由 |
|---|---|---|---|
| 氛围层 | 字标/日期/时钟 | 时钟=最大元素 | 桌面首先是「随身巨幕的待机画面」：躺姿余光确认活着、画面正立（兼 SBS 几何肉眼自检）；时钟放上半区，视野中央让给核心功能 |
| 媒体区 | 继续观看卡 + 最近视频轨 4 卡 + 页控 | 中央，卡片=表面色 | 桌面存在的理由：填平「2D 模式选片必须摸手机」断层；视线从时钟下垂即达 |
| 手机桥 | 手机投眼镜（遥控触发）/ 手机应用（覆盖层入口） | ghost 弱形态两格 | 用户拍板新增。与媒体区相邻（同为「内容来源」语义：本地片库 / 手机内容），但弱一档；**不进 Dock**（见上决议） |
| Dock | 模式切换/关闭画面/亮度/测试 | 底部实格 4 格 | 高频镜内操作集不变；置底=指针甩动最短 |
| 状态/引导 | 一行小字 | 最弱 | DES-01 ③④合并：引导优先级高于状态（USB 待授权必须保留）；「一次只说一件事」 |

**入场逻辑（协议零改动）**：无播放 → 2D 桌面（`showIdle` 的 `sDeskMode=false` 路径不变）；播放中/镜像中 → 巨幕或镜像接管——**镜像链路自带让位**：MirrorActivity.onCreate 即置 `sPlaying=true`（MirrorActivity.java:43），reconcile 收桌面（GlassService `:50` `wantIdle=!sPlaying`），投屏结束回调 `finish()` → 桌面粘性重建，全程零协议改动；退出播放 → `sPlaying=false`（GlassPlayActivity `:586`）→ 桌面回归。**桌面不是新状态机分支，是 DES-01 S3/S6a 的呈现升级**。

### 1.2 PM 初稿功能集修正表（设计组职责，附代码依据）

| PM 初稿 | 定稿 | 修正依据（0fe3e82 锚） |
|---|---|---|
| 媒体区「复用 onPlayMedia 镜内点播，链路现成」 | **部分成立，落点必须换**：`onPlayMedia`（GlassService，showDesk 的 DeskScene.Host 内）是 3D 桌面媒体库行点击 → `DeskMedia.playPath` → 播进 **3D 桌面 GL 视频墙 Surface**（DeskMedia.java:118 `mp.setSurface`）。2D 桌面无 GL，此链路不可用 | 2D 点播落点 = **扫库复用 + startActivity 模式**：扫库照抄 DeskMedia 的 MediaStore 查询（:77-93，DATE_ADDED DESC，≤20 条，无权限静默空库）；点击后按 `onLaunchTheater` 同款模式起 GlassPlayActivity（putExtra paths/titles → 巨幕接管 → sPlaying 协议自动生效）。播放器免费获得完整控制条/MediaSession/历史记录 |
| 「正在播放卡：播放中显示片名/进度」 | **改名「继续观看卡」**：`sPlaying=true` 期间 reconcile 收起桌面，**播放中桌面不上屏**，「播放中的桌面卡片」不存在 | 卡片可见场景 = 退出播放回到桌面后：数据源 **PlayHistory（现成）**——播放页 onStop 已记断点（GlassPlayActivity `:548-564`），`PlayHistory.latest(c,1)` 读最近一条（PlayHistory.java `:44-60`）。播放中的暂停/切换由播放页手柄键路径承担（Home=播放/暂停、返回=退出，`:60-72` 现成），桌面不重复造 |
| 「触摸板滑动=列表翻页（全现成链路）」 | **P1，非现成**：`handleTouch`（`:378-391`）现状只做接触起点/最大位移累计（轻点判定+触摸板指针源），无滑动方向语义 | P0 用页控命中区 ◀ ▶（指针点按，零新手势代码）；P1 在 handleTouch 增「抬手位移>160px 且横向 → 翻页脉冲」（~15 行）。诚实标注，避免按「现成」估工 |

### 1.3 功能清单 × 数据源 × 现成度

| # | 功能 | 数据源（只读） | 动作落点 | 现成度 |
|---|---|---|---|---|
| F1 | 最近视频轨 4 卡 + 翻页 | MediaStore 扫库（DeskMedia 同款查询，服务侧新持一份列表） | startActivity(GlassPlayActivity, 片单从第 i 条起) | 扫库现成/启动模式现成 |
| F2 | 继续观看卡 | `PlayHistory.latest(c,1)` | 同 F1（单条片单；P1 带 startPos） | 现成 / P1 +6 行 |
| F3 | Dock·模式切换 | `sDeskMode`（读） | `toggleStandbyMode()`（现成，4s 稳定窗链路不变） | 现成 |
| F4 | Dock·关闭画面 | —— | **FIX-01 #3 同语义**：撤 Presentation 让眼镜屏休眠（非物理断 DP）；基线无此函数，落点以 FIX-01 落地为准 | 对接中 |
| F5 | Dock·亮度（4 档托盘） | —— | Presentation 窗 `screenBrightness`（SettingsUi :81-93 零权限语义先例） | 语义现成，落点新 ~10 行 |
| F6 | Dock·测试 | —— | `enterTest()`（现成） | 现成 |
| F7 | 时钟/日期 | `mFmt` 1Hz tick（reconcile 现成） | `setClock` 现成；日期随 tick 顺带更新 | 现成 |
| F8 | 状态/引导一行 | `VrController.isConnected/getBattery`、`isUsbGranted`、`computeGuideTip`（现成） | `setInfo/setTip` 合并为单槽 `setStatusLine` | 现成（文案合并） |
| **F9** | **手机投眼镜（遥控触发）** | —— | 眼镜端点按 = 发起请求：置 `sMirrorRequested` 标志 + 刷新 FGS 通知为 heads-up「投屏请求 [开始投屏]」（PendingIntent→MirrorActivity）；**系统同意窗必须在手机点一次**（MediaProjection 限制，`createScreenCaptureIntent` 只能由前台 Activity 发起，MirrorActivity.java:55） | 通知 action 新 ~20 行；其余链路（MirrorActivity/MirrorService/VirtualDisplay）全现成 |
| **F10** | **手机应用网格（覆盖层）** | `LauncherApps.load(c)` → {names,pkgs}（LauncherApps.java:18-43，24 个/按名排序/跳过自己，现成公共抽取） | 点格 → `getLaunchIntentForPackage(pkg)` + NEW_TASK（`onLaunchApp` 现成模式）→ **在手机上启动** | 数据现成/启动模式现成；2D 覆盖层 UI 新 ~90 行 |
| F11 | 应用上镜（VD 批，DEV-VD） | ——（App 跑在我方 VD 上） | createTrustedDisplay → ImageReader → GL 合成 → shell `input -d` 注入（**§8 实施设计**）；Shizuku 不在线自动回退 F10 手机启动 | 机制现成（ShellService.java:29-64 / VdTool.java 先例），管线新 ~250 行 |

---

## 2. 交互模型表（手势 → 动作 → 链路落点）

| 手势 | 检测点（现成） | 桌面动作 | 链路落点 | 现成/新 |
|---|---|---|---|---|
| 指针移动（手柄姿态 / 触摸板拖动 / 手机陀螺仪） | `handlePose`→`pushPose`（三源合成 + One Euro + 120..1480 钳位均现成） | 光标移动 + 悬停高亮 | `StandbyView.setPointer(x,y,on)`（现成） | 现成，零改动 |
| 触摸板轻点（接触沿 + 位移<40px） | `handleButton` bit1 | 确认 | `handlePrimaryDown()` → **改造点**：hitTest/hitMode 两分支 → `hitRegion(x,y)` 命中区域表分发（浮层优先：应用网格＞亮度托盘＞主页） | 机制现成，分支扩展 |
| 扳机 | `handleButton` bit0 | 同上 | 同上 | 同上 |
| 手机端确认（C2） | cmd `phoneconfirm`（`else handlePrimaryDown()` 分支现成） | 自动继承全部区域 | 零改动 | 现成 |
| Home 长按 600ms | `mRecenterRun` | 指针回正 | 现成 | 现成 |
| Home 短按 | bit4 | 主页态无操作；**VD 态=退出应用回桌面**（§8.3）；播放页 Home=暂停不冲突（sPlaying 时桌面不可见） | —— | 零成本 |
| 返回 bit5 | 现仅测试页消费 | 主页态=关闭最上层浮层（应用网格覆盖层 → 亮度托盘）；**VD 态=注入 App 内返回**（§8.3） | View 内 `dismissTop()` / exec 注入 | 新 ~8 行 |
| 音量 bit2/bit3 | 未接管 | 系统音量 | 现状默认 | 零成本 |
| 触摸板横向滑动 | `handleTouch` 位移数据现成、方向判定无 | （P1）翻页脉冲（媒体轨/应用网格通用） | `handleTouch` 抬手分支 → `pageStep(±1)` | P1 新 ~15 行 |
| 双击 / 长按卡片 | —— | 不引入（防误触；躺姿误触代价=意外起播/意外发投屏请求） | —— | 显式不做 |

**悬停/确认反馈**（继承现机制，泛化到全部区域）：悬停=琥珀描边 6px（ghost 格为描边增亮）+ 填充升档；确认=350ms 闪烁（现 `flashButton`/`flashMode` 机制泛化为 `flashRegion(id)`，含 `postInvalidateDelayed(400)` 收尾，零常驻帧循环）。

**遥控触发镜像的反馈闭环**（F9 的眼镜端体验）：点「手机投眼镜」→ 闪烁 + 状态行切提示「投屏请求已发：解锁手机点『开始投屏』」；手机端若 App 前台 → MainActivity 轮询发现标志直接跳 MirrorActivity；不在前台 → heads-up 通知可达。用户在手机点「开始镜像」+ 系统同意窗确认后，MirrorActivity 置 `sPlaying=true` → 眼镜端桌面自动让位给镜像画面（现成协议）。**眼镜端不显示「投屏中」常驻态**（投屏中桌面已被收起，无需渲染）。

**命中区域表数据结构**（给开发组的落地形态建议）：

```java
/* View 内静态表:区域 id / bounds / 语义;绘制与命中共用一份数据,杜绝两处坐标漂移 */
private static final int R_NONE=0, R_MODE=1, R_OFF=2, R_BRI=3, R_TEST=4,
        R_BRI0=5, R_BRI1=6, R_BRI2=7, R_BRI3=8,
        R_HIST=9, R_MED0=10, R_MED1=11, R_MED2=12, R_MED3=13,
        R_PGL=14, R_PGR=15,
        R_MIRROR=16, R_APPS=17,                    // 手机桥两格
        R_APP0=20, /* ..R_APP7=27 */;              // 应用网格覆盖层(浮层态才命中)
private int hitRegion(float x, float y);            // 分层:覆盖层>托盘>主页
public int hit(float x, float y) { return hitRegion(x, y); }  // GlassService 分发用
```

GlassService 分发（handlePrimaryDown 非测试分支替换，~30 行）：`switch (mStandby.hit(mPtrX, mPtrY))` → R_TEST:enterTest / R_MODE:toggleStandbyMode / R_OFF:fix01CloseScreen / R_BRI:mStandby.toggleTray / R_BRI0..3:applyBrightness(preset) / R_HIST·R_MED*:launchPlay(paths,titles,index) / R_PGL·R_PGR:mStandby.pageStep / **R_MIRROR:requestMirror()（新 ~20 行：标志+通知）** / **R_APPS:mStandby.toggleAppOverlay()（View 内）** / **R_APP0..7:launchApp(pkg)（getLaunchIntentForPackage+NEW_TASK，onLaunchApp 同款 ~10 行）**。

---

## 3. 氛围层视觉方向（原「美观化提案」并入）

### 3.1 三个候选方向

| 方向 | Canvas 绘制描述 | 预期观感 | 增量 draw call/眼 | 裁决 |
|---|---|---|---|---|
| **A 夜航提纯** | 背景 `drawColor(#000000)`；时钟后方一枚**静态中性光晕**（RadialGradient：白 5%→0%，圆心 (800,400) r=520，1 次 drawRect）；时钟 `sans-serif-light` 260px 纯白；卡片全用表面色 | macOS 夜览时钟：黑得纯粹，字大得安静，躺姿余光只有数字在；光晕让时钟「浮」出纯黑而不抢戏 | +2 | **✓ 推荐** |
| B 地平线暖调 | 底部向上 LinearGradient（#0A0A0A→#1C1C1E）+ 时钟后**琥珀光晕**（#14FF9D3F→0） | Apple TV 航拍的「氛围光」感，更暖更「客厅」 | +3 | 备选。琥珀光晕与「彩色只给交互」铁律有张力；眼镜屏低亮度下渐变 banding 风险更高 |
| C 极光带 | 多段 LinearGradient 色带 + 几何线条，模拟极光/航拍地景 | 最「壁纸」，但纯 Canvas 手绘极易显廉价；用户在意的恰是克制 | +8~12 | ✗ 否。逐帧流动版直接触红线（§7.1） |

**推荐 A 的理由**：① 用户审美锚是 Apple 系（DES-03 全文立论）；② 待机页是**常驻画面**，克制=耐看，氛围光晕是最廉价的高级感，动态极光是最廉价的廉价感；③ 功耗红线要求零逐帧动画，「呼吸感」改由**字重与留白**表达（细字重大数字 + 充足负空间）；④ 绘制成本最低，给媒体区/手机桥预算让路。
**时钟 320→260px 说明（v2）**：为手机桥腾出 110px 纵向预算，时钟从 320px 收至 260px——仍显著大于旧版现状（230px）与全屏任何其他元素，「绝对主角」地位不变；日期行/字标同步微缩（§4.1）。

**眼镜端色彩特批说明**：光晕是白色透明度梯度（5%→0），不新增灰阶 token、不违反「琥珀仅点睛」；若实机 banding 明显，一票降级为无光晕（常量开关，§10 清单 #2）。色值沿用 DES-03 §1.1 token 表（Canvas 端以常量落 StandbyView，注释标 token 名；RES 收敛共享常量类时再迁移）：

```
GT_BG=0xFF000000(gt_bg_base) GT_CARD=0xFF1C1C1E(gt_bg_card) GT_CARD_ALT=0xFF2C2C2E(gt_bg_card_alt)
GT_DIV=0xFF38383A(gt_divider) GT_TXT=0xFFFFFFFF(gt_text_primary) GT_TXT2=0xFFAEAEB2(gt_text_secondary)
GT_TXT3=0xFF8E8E93(gt_text_tertiary) GT_ACC=0xFFFF9D3F(gt_accent) GT_ACC_SOFT=0x29FF9D3F(gt_accent_soft)
GT_ON_ACC=0xFF000000(gt_on_accent) GT_WARN=0xFFFFD60A(gt_warning)
```

### 3.2 字型

- 时钟：`Typeface.create("sans-serif-light", NORMAL)`（API21+ 内置）；**去 fakeBold**——现状 230px 粗体是「简陋感」主因之一。light 缺字回退 normal（待实机确认 #1）。
- 其余全部系统 sans-serif；**无 emoji**（DES-03 §5.1 铁律，现状状态区「🎮🔋」随改版清除）；时间码用默认字体（34px 下比例数字跳动可忽略，不引 monospace 增重）。
- 字标 GLASSTHEATER：`Paint.setLetterSpacing(0.35f)` 拉开，全桌唯一「品牌装饰」。

---

## 4. 视觉规格（坐标级，1600×1600 逻辑坐标，安全区 120..1480）

> 单位均为内容逻辑 px（`drawHalf` 的 k 缩放/±90° 旋转机制原样保留，`CONTENT_SCALE=0.72` 不动）。绘制顺序即序号。

### 4.1 主页逐元素规格表

| # | 元素 | 几何（l,t,r,b / 基线） | 样式 | 引用 token |
|---|---|---|---|---|
| 1 | 背景 | 全幅 0..1600 | `drawColor` | GT_BG |
| 2 | 光晕 | 圆心 (800,400) r=520 包围盒 drawRect | RadialGradient 白 0x0DFFFFFF→0x00FFFFFF | 特批（§3.1） |
| 3 | 字标 | 居中，基线 y=155 | 28px，letterSpacing 0.35 | GT_TXT3 |
| 4 | 日期行 | 居中，基线 y=220，「10月9日 周五」 | 42px | GT_TXT2 |
| 5 | 时钟 HH:mm | 组居中 x=800，基线 y=500 | 260px，sans-serif-light | GT_TXT |
| 6 | 秒 :ss | 同基线 y=500，缀于 HH:mm 右 26px；整组合居中 | 90px | GT_TXT2 |
| 7 | 节标题「最近视频」 | 左对齐 x=180，基线 y=585 | 36px | GT_TXT2 |
| 8 | 页计数「1/5」 | 右对齐 x=1420，基线 y=585 | 30px | GT_TXT3 |
| 9 | 翻页箭头 ◀/▶ | 命中区见 §5；字形=2 段折线 stroke 8px，中心 (1255,573)/(1335,573) | 线色 GT_TXT3，悬停 GT_ACC | GT_TXT3 |
| 10 | 继续观看卡（条件：历史非空） | (180,620)-(1420,790)，r=36，h=170 | 填充 GT_CARD；悬停描边 GT_ACC 6px | GT_CARD/GT_ACC |
| 10a | 〃 标签「继续观看」 | x=230，基线 y=678 | 30px | GT_TXT3 |
| 10b | 〃 片名 | x=230，基线 y=736，单行截断 | 44px | GT_TXT |
| 10c | 〃 时间「看到 12:34 / 1:58」 | 右对齐 x=1370，基线 y=678 | 32px | GT_TXT3 |
| 10d | 〃 进度条 | 轨 (230,752)-(1370,758) r=3；填充按 pos/dur | 轨 GT_DIV，填充 GT_ACC | GT_DIV/GT_ACC |
| 11 | 媒体卡 ×4 | 卡序 x=180/497/814/1131，w=290；封面 (x,railTop)-(x+290,railTop+170) r=24；**railTop = 有历史 850 / 无历史 730**（媒体块在空档内居中） | 封面填充 GT_CARD；悬停描边 GT_ACC 6px + 填充 GT_ACC_SOFT | GT_CARD/GT_ACC_SOFT |
| 11a | 〃 封面 monogram | 封面中心，片名首字符 | 100px | GT_DIV（水印级） |
| 11b | 〃 悬停播放符 | 封面中心，▶ 实心三角（w≈56） | 仅悬停时画，GT_TXT | GT_TXT |
| 11c | 〃 片名 | 居中 x+145，基线 railTop+228，单行截断 | 36px | GT_TXT |
| 11d | 〃 副行（时长/「本地视频」） | 居中，基线 railTop+274 | 30px | GT_TXT3 |
| 12 | 亮度托盘（条件：亮度格激活） | (260,960)-(1340,1095)，r=28 | 填充 GT_CARD，描边 GT_DIV 2px | GT_CARD/GT_DIV |
| 12a | 〃 档位胶囊 ×4 | x=260/540/820/1100，y=992..1062（w=240 h=70）r=35，标「15%/40%/70%/100%」 | 激活：GT_ACC_SOFT 填充+GT_ACC 描边 4px+字 GT_TXT；常态 GT_DIV 描边 2px+字 GT_TXT2；34px 基线 1040 | GT_ACC_SOFT/GT_ACC |
| 13 | 手机桥格 ×2（ghost 弱形态） | (140,1155)-(780,1255) / (820,1155)-(1460,1255)，r=28，h=100 | **无填充，GT_DIV 描边 2px**；悬停描边 GT_ACC+填充 GT_ACC_SOFT | GT_DIV/GT_ACC |
| 13a | 〃 主标 | 格内 x+44 左对齐，基线 cell.top+46：「手机投眼镜」/「手机应用」 | 36px | GT_TXT |
| 13b | 〃 副行 | 同缩进，基线 cell.top+86：「需在手机点一次确认」/「在手机上打开 · N 个」 | 26px | GT_TXT3 |
| 14 | Dock 格 ×4 | x=140/480/820/1160，y=1290..1405（w=300 h=115）r=28 | 填充 GT_CARD；悬停填充 GT_CARD_ALT+描边 GT_ACC；确认闪烁 GT_ACC_SOFT | GT_CARD/ALT/ACC |
| 14a | 〃 标签 | 格中心，基线 y=1362 | 38px；亮度格动态「亮度·100%」，模式格二态「进 VR 桌面」/「回 2D 桌面」 | GT_TXT |
| 15 | 状态/引导行 | 居中，基线 y=1448 | 34px | 状态=GT_TXT3；引导=GT_ACC（USB 待授权类待办=GT_WARN） |
| 16 | 指针十字 | 现样（臂 140/线宽 16/环 r36，三态缩放） | 本轮不动（绿色指针是控制语义非装饰；换白环+琥珀列待确认 #10） | 现状 0xFF40FF70 |

### 4.2 应用网格覆盖层（点「手机应用」进入，返回键退出）

| # | 元素 | 几何 | 样式 | token |
|---|---|---|---|---|
| O1 | 背景 | 全幅 | `drawColor` GT_BG（**不透明**，完全接管） | GT_BG |
| O2 | 标题「手机应用」 | 左 x=170，基线 y=130 | 44px | GT_TXT |
| O3 | 页计数「1/3」 | 右对齐 x=1430，基线 y=130 | 30px | GT_TXT3 |
| O4 | 应用格 ×8（4 列 ×2 行，与 LauncherApps「3 页 × 2×4」同构） | 列 x=170/493/816/1139（w=290）；行 y=220..500 / 560..840（h=280，行距 60）r=28 | 填充 GT_CARD；悬停描边 GT_ACC+GT_ACC_SOFT | GT_CARD/ACC |
| O4a | 〃 应用标识 | 格内上部居中：P0=应用名首字符 88px；P1=图标位图（约 112×112，载入时一次性 decode，参考 3D 桌面深色图标机制 `DeskScene.setApps`） | P0 字色 GT_DIV；P1 位图原样 | GT_DIV |
| O4b | 〃 应用名 | 格内底部居中，基线 cell.bottom-36，单行截断 | 34px | GT_TXT |
| O5 | 翻页 ◀/▶ + 计数 | 复用主页箭头几何，中心 (1255,118)/(1335,118)；命中区同 §5 R_PGL/R_PGR（浮层态） | 同主页 | GT_TXT3 |
| O6 | 底部提示 | 居中，基线 y=1400：「指针点按启动 · 返回键关闭」 | 30px | GT_TXT3 |

翻页：`pageStep(±1)` 同一入口按当前浮层态分发（媒体轨 5 页 / 应用 3 页）；P1 触摸板滑动同落点。

### 4.3 绘制顺序（单眼）

主页：背景 1 → 光晕 2 → 字标/日期/时钟/秒 3-6 → 节标题/页控 7-9 → 继续观看卡 10 → 媒体卡 11 → 亮度托盘（条件）12 → 手机桥 13 → Dock 14 → 状态/引导 15 → 指针 16。覆盖层态：整屏重画为 §4.2 序列（跳过主页全部元素）——两态互斥，无双份绘制成本叠加。

### 4.4 空态

| 场景 | 表现 |
|---|---|
| 无播放历史 | 继续观看卡整卡不画，媒体轨上移（railTop=730），无占位框（留白即空态） |
| 媒体库为空（无权限/无视频） | 节标题改「最近视频 · 媒体库为空」GT_TXT3；轨区不画卡；其余照常 |
| 手机桥·应用清单为空/扫描失败 | 应用格副行「扫描失败 · 可在手机端查看」；点按仅闪烁不动作（LauncherApps 异常返回空数组现成行为） |
| 镜像请求无响应（手机不在手边/未解锁） | 状态行提示保留 10s 后回落状态摘要；通知仍在通知栏可补点（不做超时重发，防打扰） |
| 手柄未连接 | 无光标；桌面完整可读；状态行透传「手柄未连接：唤醒即自动重连」 |
| 授权缺口 | 状态行槽位让给引导提示，优先级序沿用 `computeGuideTip`：USB＞蓝牙权限＞手柄未连＞常驻引导 |

---

## 5. 命中区域表（区域 id / 范围 / 条件 / 动作 / 函数落点）

> 坐标=1600 内容逻辑 px，与 §4 绘制同一份数据。命中判定经现有 `mPtrX/mPtrY`（已钳位 120..1480）。分层优先级：**应用网格覆盖层 ＞ 亮度托盘 ＞ 主页**；同层逆序（后画者先命中）。

| id | 名称 | bounds (l,t,r,b) | 显示条件 | 动作 | 函数落点（0fe3e82 锚） | 现成/新 |
|---|---|---|---|---|---|---|
| R_MODE | 模式切换格 | 140,1290,440,1405 | 恒显 | 切 VR/2D 模式 | `toggleStandbyMode()` | 现成 |
| R_OFF | 关闭画面格 | 480,1290,740,1405 | 恒显 | 撤 Presentation 让屏休眠 | **FIX-01 #3 落地函数**（基线无） | 对接中 |
| R_BRI | 亮度格 | 820,1290,1120,1405 | 恒显 | 开/合亮度托盘 | View 内 `toggleTray()` | 新（View 内） |
| R_TEST | 测试格 | 1160,1290,1460,1405 | 恒显 | 进测试页 | `enterTest()` | 现成 |
| R_BRI0..3 | 亮度档 15/40/70/100% | 260,992,500,1062 / 540,992,780,1062 / 820,992,1060,1062 / 1100,992,1340,1062 | 托盘开 | 设亮度 | 新 `applyBrightness(float)`：Presentation 窗 `screenBrightness` | 新 ~10 行 |
| R_MIRROR | 手机投眼镜格 | 140,1155,780,1255 | 恒显 | 发投屏请求（标志+heads-up 通知） | 新 `requestMirror()`（GlassService ~20 行；MirrorActivity/MirrorService 链路现成） | 通道新 |
| R_APPS | 手机应用格 | 820,1155,1460,1255 | 恒显 | 开/关应用网格覆盖层 | View 内 `toggleAppOverlay()` | 新（View 内） |
| R_APP0..7 | 应用格 0..7 | 列 x=170/493/816/1139（+290）；行 y=220..500 / 560..840 | 覆盖层开 | 启动该应用到手机 | `launchApp(pkg)`：`getLaunchIntentForPackage`+NEW_TASK（onLaunchApp 同款） | 模式现成 |
| R_HIST | 继续观看卡 | 180,620,1420,790 | 历史非空 | 续播该片 | 新 `launchPlay({path},{title},0)`（startActivity 模式同 `onLaunchTheater`；P1 增 startPos） | 启动模式现成 |
| R_MED0..3 | 媒体卡 0..3 | (180/497/814/1131), railTop, +290, railTop+170 | 扫库非空 | 从第 i 条起播（片单=当前页起剩余） | 同 R_HIST | 同上 |
| R_PGL/R_PGR | 翻页 ◀/▶ | 主页态 1220,540,1290,610 / 1300,540,1370,610；覆盖层态 1220,85,1290,155 / 1300,85,1370,155 | 列表/应用>每页容量 | 页 ±1（按浮层态分发） | View 内 `pageStep(±1)`（P1 滑动同落点） | 新（View 内） |

API 变更：`hitTest/hitMode` 保留为委托（`hit()==R_TEST/R_MODE`），**StandbyPreviewActivity 零改动继续可用**；新增 `hit(x,y):int` 供 GlassService 分发。预览 harness 假数据增补：应用清单 {names,pkgs} 8 条 + 历史一条（约 6 行）。

---

## 6. 新增功能设计细节（镜像遥控 / 应用网格）

### 6.1 手机投眼镜（F9）——遥控触发，不在眼镜端复刻镜像 UI

**为什么眼镜端只能是「遥控」**：MediaProjection 同意窗（`createScreenCaptureIntent`）必须由**前台 Activity** 发起并在手机上点确认——系统限制，无绕行；且 Service 从后台拉 Activity 撞后台启动限制（docs/06 §9.2，DES-01 §4.1 已实证）。因此眼镜端格子的职责=「把手机送到确认窗前」，镜像的全部控制（模式/缩放/退出）留在 MirrorActivity 手机端（DES-03 §工具页已覆盖其产品化）。

**触发通道（双通道，P0 都做，合计 ~25 行）**：
1. **通知 action（主通道）**：GlassService 现有 FGS 通知（onCreate 构建处）追加 action 按钮「开始投屏」（PendingIntent → MirrorActivity）。点镜内格子 → 通知升级为 heads-up（IMPORTANCE_HIGH 临时通道）+ 声音提醒；用户看一眼手机、点通知、点「开始镜像」、点系统同意窗 = 手机侧 3 次点按（现状路径 5+ 次）。
2. **前台标志（辅通道）**：`public static volatile boolean sMirrorRequested`（GlassService 静态量，与 sPlaying 同风格）；MainActivity 现有轮询（onResume/环境条 bind）发现标志且前台 → 直接 `startActivity(MirrorActivity)` 并清标志。

**文案**：镜内副行「需在手机点一次确认」；请求后状态行「投屏请求已发：解锁手机确认」。Android 13 MediaProjection token 在服务存活期内可复用、14+ 每次会话重新确认——文案不承诺「仅首次」，实测 ROM 行为列待确认 #13。

### 6.2 手机应用网格（F10）——覆盖层，与 3D 桌面同数据源

- 数据：`LauncherApps.load(this)`（公共抽取现成，24 个/按名排序/跳过自己/{names,pkgs} 双数组），GlassService 扫一次喂 `mStandby.setApps(names, pkgs)`（插入后扫一次即可，不随 1Hz 刷新；应用安装变化属低频，重插眼镜自然刷新）。
- 启动：`getPackageManager().getLaunchIntentForPackage(pkg)` + FLAG_ACTIVITY_NEW_TASK——`onLaunchApp`（showDesk Host 内）现成同款，抽成私有方法两处复用（~5 行）。
- 形态：**全屏不透明覆盖层**（§4.2），8 个/页 ×3 页与 LauncherApps 分页同构；不做主页常驻图标区——主页保持「媒体一主任务」，应用网格是按需进入的第二态（这是「一屏一主任务」克制与用户「要有打开手机应用功能」的交集解）。
- 图标：P0 用首字符 monogram（零 decode、零内存）；P1 图标位图（`loadIcon()` → Bitmap 一次性 decode 缓存 24 张 ≈ 24×112×112×4 ≈ 1.2MB，扫库后台线程做），3D 桌面已有深色图标机制可参考。

---

## 7. 实现落点与代价

### 7.1 功耗红线对照（docs/00 §7.1：眼镜屏 90Hz 常亮是功耗大头，待机页是常驻画面）

| 红线项 | 本设计对照 |
|---|---|
| 禁逐帧重绘动画常驻 | **零动画循环**：无 postInvalidate 循环 / Choreographer / ValueAnimator / 光晕呼吸动画。重绘源仅三类，全部现状机制：①1Hz 时钟 tick（reconcile 现成）；②指针交互驱动（移动时 ~60Hz，静止零重绘）；③状态变更 setter（翻页/托盘/覆盖层，事件驱动单帧） |
| 「呼吸感」≤1fps 约束 | 不用动画实现：呼吸感=细字重+留白（§3.1 方向 A 定义性取舍）；若坚持「光晕呼吸」，唯一合规形态=分钟级 alpha 步进（搭 1Hz tick 每 60 拍一档），默认不做（待确认 #11） |
| 文字实时更新 | 秒级走现成 setClock；状态行走现成 1Hz；卡片/页控/覆盖层数据变更走 setter |
| SBS 双目 | `CONTENT_SCALE` 与 drawHalf ±90° 机制原样；全部规格为内容坐标，双眼同源零额外逻辑 |
| 绘制成本 ≤2ms/帧 | 见 §7.3 预算；超限裁剪序：光晕→monogram→卡片描边→托盘/桥描边 |

### 7.2 StandbyView 就地演进 vs 新建类

| | 甲：就地演进 StandbyView（**推荐**） | 乙：新建 Desk2DView |
|---|---|---|
| SBS 几何/CONTENT_SCALE/flash 机制 | 直接复用 | 拷贝 ~120 行几何样板 |
| GlassService 触碰面 | 最小（`mStandby` 类型不变，showIdle 零改动） | 改字段类型 + import + 预览接线 |
| StandbyPreviewActivity | 自动获得新桌面预览（hit 委托保兼容） | 需同步改预览类 |
| 代码量 | **~+530 行** | ~+680 行 + 60 行接线 |

推荐甲。乙的唯一论点「不动旧文件」在 git 面前不成立，且双份几何代码必然漂移。

### 7.3 代码量与 draw call 预算

| 落点 | 增量 | 内容 |
|---|---|---|
| StandbyView.java | ~+530 行 | 命中区域表（含浮层分层）+hit()/flashRegion；§4 主页全部绘制；§4.2 覆盖层 ~90 行；手机桥 ~30 行；托盘/页控/覆盖层态机 ~40 行；日期格式化；数据 setter（setMediaList/setHistory/setApps/setBrightnessPct） |
| GlassService.java | ~+115 行 | MediaStore 扫库（DeskMedia 同款去播放器）~30；区域分发 ~30；applyBrightness ~10；launchPlay ~15；**requestMirror（标志+通知 action/heads-up）~20**；launchApp 抽取复用 ~10 |
| GlassPlayActivity.java | P1 +8 行 | `startPos` extra + onPrepared seekTo（断点续播） |
| MainActivity.java | ~+8 行 | 前台发现 sMirrorRequested 跳转（辅通道） |
| 合计 | **~660 行（P0 裁至 ~450**：去滑动翻页/去 startPos/P0 monogram/通知单通道） | 触碰文件 3（P0）/4（P1） |

**纪律自查**：`sPlaying` 只读；不碰 reconcile/4s 稳定窗/desk 协议/`sDeskMode` 默认值；GlassService 只增分支与私有方法（与 DES-01 §8 对 handlePrimaryDown 的风险评级同级：低-中）；建议与 FIX-01 同批合入减少行号冲突；禁 lambda（匿名内部类）；色值常量集中定义注释 token。

**draw call 预算（单眼）**：主页 = 背景 1 + 光晕 1 + 文本 4 + 页控 4 + 历史卡 6 + 媒体卡 16 + 手机桥 2×4=8 + Dock 12 + 状态 1 + 指针 4 ≈ **57**（托盘开 +13 ≈ 70）；覆盖层态 ≈ 34。双眼 ~70-140。构成=drawText/drawRoundRect/drawRect(渐变) 各 ≤20，HW Canvas 单 call 微秒级，260px 大字两枚为最重项；**估 1.3~1.9ms/帧**（中端 SoC，待实机确认 #6）。现状基线 ~20 call/眼。

**内存**：P0 零位图；P1 缩略图 20 张 ≈2.2MB + 应用图标 24 张 ≈1.2MB，均后台一次性 decode + LRU，绘制仅 drawBitmap（不在 draw 线程 decode）。

---

## 8. 可信虚拟屏「应用上镜」实施设计（DEV-VD 批）

> **决策记录（用户 2026-10-09 拍板，PM 转达）**：原 v2「真屏直启」（`setLaunchDisplayId` 到眼镜物理 DP 屏）**否决移除**——外接物理屏上的 Activity 异常（黑屏/崩溃/显示栈扰动）与 §9.7「插入即 GL 软重启」同族，热插拔敏感面不赌。**可信虚拟屏路线转正**：VD 由我方建毁、生命周期自持，眼镜物理屏始终走稳定的 2D Presentation 管线（只换纹理源），§9.7 风险面归零。V2.5 遗产 `ShellService.createTrustedDisplay`（scrcpy 式伪造 owner，ShellService.java:29-64）完好存活，直接复用。

### 8.1 机制定稿（五步管线，建屏/收帧/启动/合成/注入件件有现成锚）

**前提依赖：Shizuku 通道在线**（`PermShellHolder.ready`，与静默 USB 授权同一通道，DES-01 §3.3）——建屏与注入都走 shell 特权；**Shizuku 不在线 → F10 自动走「启动到手机」临时链路，无感降级不报错**。

| 步 | 动作 | 现成锚（0fe3e82） |
|---|---|---|
| ① 建 VD | `ImageReader.newInstance(1600,900,RGBA_8888,3)` → 取其 Surface → `PermShellHolder.user().createTrustedDisplay(surface, 1600, 900, 320)` → displayId | IShellService.java:22；ShellService.java:29-64（owner 伪造 com.android.shell + PUBLIC/OWN_CONTENT/TRUSTED/SUPPORTS_TOUCH/OWN_FOCUS flags 全现成）；ImageReader 先例 VdTool.java:57-73 |
| ② 收帧 | `onImageAvailable` → `acquireLatestImage` → RGBA 帧上载 GL 外部纹理（复用镜像 VrGlRenderer OES 管线形态） | VdTool.java:60-73 收帧循环先例 |
| ③ 启动应用 | **主通道 shell**：`exec("am start --display <id> -n <pkg/activity>")`（shell 与 VD owner 同身份，免跨 uid 启动兼容性赌）；兜底 app 内 `startActivity + ActivityOptions.setLaunchDisplayId(id)`（TRUSTED+PUBLIC 屏多数 ROM 接受） | VdTool.java:37-46 同语义先例；exec=IShellService.java:99 |
| ④ 合成上镜 | 眼镜 Presentation 切 GL 态，VD 纹理 SBS 双目合成（同镜像管线机制）；内容区 appRect=(0,350)-(1600,1250) 宽度 1:1 | GlassPresentation setVideoSize/setSbsMode 现成 |
| ⑤ 注入 | 指针→VD 坐标换算 → `exec("input -d <id> ...")`（§8.3 映射表） | `input -d` API 29+，minSdk 33 满足 |

**分辨率定案：1600×900 横屏 16:9 @ dpi 320**（≈800×450dp，「大屏手机横屏」尺寸感）。理由：①宽度与眼内容 1600 1:1 映射，无缩放模糊，文本可读性最好；②横屏比例=「横屏巨幕」目标形态（docs/01:38 原词语义），视频类 App 天然适配；③渲染量 1.44M px **低于手机自身屏**（~2.5M px），App 渲染负担反而轻；④**单眼 1600×1600 方形否决**——非标准纵横比触发部分 App 的 aspectRatio 崩溃/布局异常，指针映射也别扭。内存：ImageReader 3 缓冲 ≈17MB + GL 纹理 ≈6MB，增量 **<25MB**。dpi 实测布局异常时降 420（→610dp 宽）微调（待确认 #15）。

### 8.2 呈现形态定案：a) 全屏接管（Home 短按退出）；窗口面板否决

**b) 窗口面板否决**（下版再议）。理由：①**可读性**——手机 UI 缩到「桌面一隅」角分辨率不足（媒体卡密度顾虑 #3 的放大版），全屏宽度 1:1 才保文本可读；②**交互单态**——全屏下指针全域即 VD 域，无需「桌面指针 / App 指针」双域切换与焦点仲裁；③**心智一致**——「上应用=进入内容」，与巨幕观影同构；退出=Home 短按（bit4 短按主页态现状无操作，语义正好赋给它，零冲突）；④**功耗**——VD 态 Canvas 桌面暂停 1Hz 重绘（reconcile tick 跳过），合成器只画 VD 纹理，比双内容合成更省。

### 8.3 输入注入（坐标映射表）

合成区 appRect=(0,350)-(1600,1250)（内容坐标）；VD 逻辑 1600×900；**宽度 1:1 无缩放，换算只有 Y 平移**：`X = mPtrX`；`Y = mPtrY − 350`（clamp 0..900）。mPtr 在 appRect 外 → 不注入（光标照常显示）。

| 手柄动作（现成检测） | 条件 | 注入命令（经 exec，全部节流） |
|---|---|---|
| 轻点确认（触摸板 bit1 位移<40 / 扳机 bit0） | mPtr 在 appRect 内 | `input -d D tap X Y` |
| 触摸板拖动（POINTER_SRC=1 接触中） | **150ms 节流** | `input -d D swipe X1 Y1 X2 Y2 120`（步进拖动——exec 每次 fork ~30-80ms，必须节流防打环；手感=步进非连续，待确认 #15） |
| 快滑（接触位移>300px） | 抬手判定 | `input -d D swipe X Y X±600 Y 200`（App 内滚动/翻页） |
| 返回 bit5 | VD 态 | `input -d D keyevent 4`（App 内返回；长按回正语义不受影响） |
| Home 短按 bit4 | VD 态 | **本地退出**：毁 VD → 回桌面（不注入） |
| 音量 bit2/3 | —— | 不接管（系统音量） |
| 文本输入 | —— | **不做**（无键盘）；输入框密集型 App 进黑名单，状态行提示手机操作 |

### 8.4 生命周期与黑名单

- **建**：应用格确认 → Shizuku 在线？否→手机启动回退 → 建屏（§8.1①）→ GL 挂纹理 → 启动应用（③）→ Canvas 桌面切 VD 态（暂停 1Hz 重绘）。VD **单实例**（ShellService.mDesk 单字段现成语义：新建即释放旧屏）——一次一个应用，够用。
- **毁**：①Home 短按（用户退出）；②帧看门狗——启动后 3s 无有效帧=建屏/启动失败；运行中**持续全黑 ≥2s**=应用自行退出（启发式：静态页无帧属正常，只认全黑；`destroyDisplay()` 现成，ShellService.java:85）；③拔线 hideIdle；④Shizuku binder 死亡（PermShellHolder 15s 陈旧撤销现成回调）。
- **内存**：<25MB 增量（§8.1），随 VD 销毁全量归还；无常驻占用。
- **黑名单**：①硬编码跳过——输入法/桌面/壁纸/系统 UI 类（包名前缀表）；②运行时自学习——看门狗判拒 → 本次自动改「启动到手机」+ 状态行「该应用不支持眼镜屏，已在手机打开」+ 记入 SharedPreferences 黑名单，下次该应用直接手机启动；③黑名单手机设置页可查看/清除（P1）。

### 8.5 F10 升级路径与失败兜底

- **DEV-DESK2D（本批，先行）**：R_APP 点击 = 「启动到手机」临时链路（§5 落点不变，UI 零返工），应用格副行暂「在手机上打开」。
- **DEV-VD 批（替换）**：R_APP 点击替换为 VD 链路（§8.1 五步），副行升「在眼镜上打开 · 不支持时回手机」；分发条件 = Shizuku 在线 && 非黑名单；开关「应用上镜」**默认开**（用户已拍板转正），关闭即永远走手机链路。
- **失败兜底（任何路径不留黑屏）**：建屏失败（createTrustedDisplay 返回 -1）→ 手机启动 + 状态行说明；启动失败（am start 非零 / 看门狗 3s 无帧）→ 毁 VD + 手机启动；应用崩溃（全黑帧）→ GL 合成器对失效纹理显示「应用已退出 · 按 Home 返回」占位卡，2s 后自动毁 VD 回桌面。全程眼镜物理屏始终由 Presentation 管线持有（VD 只换纹理源），无系统级落井面。

---

## 9. 下版展望（「完整 2D 桌面」的边界外）

| 项 | 说明 | 前置 |
|---|---|---|
| 主页常驻图标区/多页桌面 | 手机式主屏形态（多页、长按编辑、壁纸）——与 3D 桌面定位重叠，需 PM 另立产品决策；本轮应用网格以覆盖层形态已满足「打开手机应用」诉求 | VD 上镜批（DEV-VD）实测稳定 |
| 缩略图封面 | MediaStore 缩略图异步 decode（§7.3 已留位） | 待确认 #8 |
| 惯性/手势滚动 | handleTouch 滑动脉冲扩展为连续滚动（需评估 invalidate 频率与功耗红线） | P1 翻页实测后 |
| 播放中桌面 overlay | 巨幕画面上叠加进度/暂停浮层（需 GlassPlayActivity 合作） | FIX-01 稳定后 |
| 「启动并镜像」组合宏 | 应用网格点按 → 自动串联 v1 启动 + 镜像请求（两步并一步） | 镜像遥控通道实测稳定后 |
| 指针白环化 | 指针改白环+琥珀激活态，与 token 体系归一 | 待确认 #10 |

---

## 10. 待实机确认清单（编号可勾选；#1/#8 可先经 StandbyPreviewActivity 手机侧预验）

- [ ] 1. 260px `sans-serif-light` 时钟的镜片光学可读性（躺姿裸眼、光晕开/关对比）；light 缺字回退表现
- [ ] 2. 光晕 RadialGradient 在眼镜屏低亮度下的 banding/色噪；明显→常量开关关闭（降级不损布局）
- [ ] 3. CONTENT_SCALE 0.72 下媒体卡 290px 封面的实际角分辨率：指针点按是否需要「卡片放大为 2×2 大格」降级案
- [ ] 4. 手机桥（y 1155..1255）与 Dock（y 1290..1405）、状态行（y 1448）在镜内的清晰视野判定（docs/00 §7.4 的 120..1480 是指针钳位，视觉舒适区未标定）
- [ ] 5. `screenBrightness` 作用于眼镜 Presentation 窗的实际生效与档位观感（SettingsUi 在 3D 桌面已验证同语义，眼镜 2D 屏需复验）
- [ ] 6. 帧成本实测：onDraw 时间戳打点，目标 ≤2ms；超限按 §7.1 裁剪序执行
- [ ] 7. 手柄指向俯仰可达域：底部三行（桥/Dock/状态）的指针实际落点分布（决定是否需要边缘磁吸）
- [ ] 8. monogram 封面/应用标识观感接受度；不接受 → P1 缩略图/图标提前
- [ ] 9. R_OFF 关闭画面后的**唤醒路径**（重插/手柄按键/手机端）与 FIX-01 设备页按钮行为一致性
- [ ] 10. 指针绿色（0xFF40FF70）在卡片/ghost 格上的可见性与品牌一致性
- [ ] 11. 秒字段 1Hz 跳动的余光干扰度；明显 → 降级 HH:mm（功耗无差）
- [ ] 12. 轻点位移阈值 40px 在密集卡片区的误触率（误触代价=意外起播/意外发投屏请求）
- [ ] 13. **镜像遥控通道**：heads-up 通知在锁屏/后台/各 ROM 的可达性；前台标志辅通道的轮询及时性；MediaProjection 同意窗每会话确认的实际频率（Android 13 token 复用 vs 14+ 重确认）；眼镜端让位时序（MirrorActivity 置 sPlaying → reconcile 收桌面）实测无黑档
- [ ] 14. 应用网格覆盖层：LauncherApps 24 个上限在本机实际应用数下的分页表现；覆盖层开关时桌面重绘无残影
- [ ] 15. **VD 上镜批（§8）**：`am start --display` 与 app 内 `setLaunchDisplayId` 双通道在本机 ROM 的实际表现（含跨 uid 拒启动案例）；帧看门狗「静态页无帧 vs 应用退出全黑」误判率；`input -d` 注入延迟与 150ms 节流拖动的步进手感；dpi 320 布局抽检与黑名单命中率；VD 纹理→双目合成 MTP 延迟（操作到画面 <100ms 目标）；Shizuku 中途掉线的回收完整性（VD 释放/回手机链路）

---

## 11. 变更影响面（供 PM 评审）

| 改动 | 落点 | 风险 | 备注 |
|---|---|---|---|
| 2D 桌面版式（含手机桥）+ 命中表 + 应用覆盖层 | StandbyView.java（纯 View 就地演进） | 低 | 预览 harness 自动可用（假数据 +6 行） |
| 区域分发/扫库/亮度/启动播放/launchApp | GlassService.java 增分支+私有方法 | 低-中 | 高风险类，不动 reconcile/稳定窗/sPlaying 写点；建议与 FIX-01 同批合入 |
| 镜像遥控（标志+通知 action/heads-up） | GlassService.java ~20 行 + MainActivity ~8 行 | 低 | 通知 action 属标准做法；heads-up 需临时高优先级通道（不常驻） |
| 断点续播 | GlassPlayActivity.java +8 行 | 低 | P1；播放页正在 FIX-01 施工，**务必后置** |
| 关闭画面 Dock 项 | 依赖 FIX-01 #3 落地函数 | 对接 | 基线无此函数，命名以开发组为准 |
| 应用上镜（VD 批，DEV-VD） | IShellService 调用 + ImageReader→GL 合成 + input 注入 + 看门狗，~250 行（§8.1-8.5） | 中（shell 特权面+新管线；但眼镜物理屏管线零改动，§9.7 风险面归零） | §8 修订稿即实施依据；真屏直启已否决不排期；前置=DESK2D 合流 |

*DES-04 v3 完 ｜ 关联：DES-01 §2.3（六段语义源）· DES-03 §0/§1（token 源）· FIX-01（关闭画面/R_OFF 对接）· §8 依据 ShellService.createTrustedDisplay / tools/vdtool（V2.5 遗产）· 看板 #2 升级版 / DEV-VD 立项*
