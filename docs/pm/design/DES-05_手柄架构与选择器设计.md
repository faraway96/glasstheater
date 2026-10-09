# DES-05 手柄架构与选择器设计（四类型 × 选择器 × 模拟手柄）

> 编号：DES-05 ｜ 组：设计组 ｜ 日期：2026-10-09 ｜ 状态：待 PM 评审（**v2：模拟·指针模式细节定案并入——全面去物理键、屏上快捷按钮、ACTION_DOWN 命中时序（§4 重写）**）
> 任务缘起（用户原话要点）：「使用什么手柄应该在 app 内选择。3dof、6dof、模拟手柄、按键手柄。模拟手柄是手机作为手柄，可以使用触摸/指针两种模式……每个手柄在 app 上应该有个手柄测试页面。这样眼镜内就不用做入口了。」
> **一句话定位**：把手柄从「BLE 真柄专用」升级为「四类型可选手柄」——手机 App 内选类型（含手机本体当手柄的触摸/指针两种模拟模式），测试入口全部收进手机端，眼镜内不再设控制源切换/测试入口。
> **必读输入复核**：docs/00 §2 控制源表（本设计=给这张表装 UI，语义零改动）；VrController.java（POINTER_SRC :60 声明，写点 4 处待 ARCH-1② 收编）；PhoneGazeSource.java（POINTER_SRC=2 全链现成）；ControllerTestActivity.java（真柄测试页现状，平移复用）；DES-04 §4/§5（手机桥/Dock/覆盖层落位参照）；DEV-VD 报告（shell 注入先例——本设计模拟触摸**不走**该通道，进程内直喂更优，§3.3）。
> **基线声明**：行号以 0fe3e82 + 当前工作副本为准，FIX-01/DESK2D/VD 批施工中行号漂移，**以函数名/语义为锚**。纪律：纯只读，除本文件外不动任何文件。硬约束：ecj 禁 lambda、原生 View（无 ViewPager/三方库）、GlassService 只增分支、**无新 public static 可变字段**、6DoF 只做占位不实现本体。

---

## 0. 结论速览

1. **四类型定案**：真柄·3DoF（现 BLE 手柄，含指向/触摸板两个子模式）/ 6DoF（占位「即将支持」）/ 模拟·触摸（手机屏当触摸板）/ 模拟·指针（手机陀螺仪=PhoneGazeSource 现成）。类型≠POINTER_SRC 一一对应：真柄含 0/1 两子模式，模拟·触摸**复用 SRC=1 管线**（数据源换成进程内直喂），模拟·指针=SRC=2（零新管线）。
2. **核心架构决定**：**虚拟手柄不改指针管线，改「Listener 提供方」**——新类 `VirtualPadSource` 以 VrController.Listener 同构接口（onTouch/onButton）进程内直喂 GlassService 现有 handleTouch→pushPose→setPointer 链，眼镜端零管线改动；唯一必须新增的分支是 **ctrlOnline()**（虚拟源在线判定，否则 `VrController.isConnected()`=false 会让指针不可见，pushPose 处 1 处分支，§7.2）。
3. **选择器落位设备 tab 手柄区**（vrctrl+pad_state 升级为类型四选一+状态行），持久化 SharedPreferences，切换经现有 cmd Intent 总线下发（**零新增静态可变字段、零新增写点**，与 ARCH-1② 边界：现有 4 处直写点由 ARCH-1 收编成 setter，本设计不碰）。
4. **眼镜端退役清单**：3D 桌面设置面板「控制源三键」（SettingsUi onPointerSrcCycle）→ 换只读说明行；DES-04 Dock「测试」格 → 换「手柄」状态格（点击提示去手机 App）；TestPadView 入口降级为诊断 cmd 专用。
5. **分批**：v1=选择器+模拟触摸+模拟指针+真柄整合+参数化测试页+眼镜端退役（~870 行，触碰文件 5）；v2=6DoF（libVR6Dof 对接，POINTER_SRC=3，另立项）。

---

## 1. 手柄类型抽象与映射表

### 1.1 四类型定义

| id | 类型 | 本体 | 现状基础 | 批次 |
|---|---|---|---|---|
| T1 | 真柄 · 3DoF | 华为 VR 手柄（BLE ffb4 20B 帧） | VrController 全套现成（连接/按键/姿态/校准/电量） | v1（整合） |
| T2 | 真柄 · 6DoF | 生态 6DoF 手柄（docs/00 §0-5 提及 libVR6Dof） | 无 | **v2，UI 占位不可选** |
| T3 | 模拟 · 触摸 | 手机屏当触摸板 | 触点绝对映射语义现成（SRC=1），缺 App 内面板与直喂源 | v1 |
| T4 | 模拟 · 指针 | 手机陀螺仪当指向柄 | PhoneGazeSource + syncPhoneGaze + 音量键确认全链现成（SRC=2） | v1 |

### 1.2 能力矩阵 × POINTER_SRC 映射表（本设计核心）

| 选择器类型 | 子模式 | POINTER_SRC | 指向 | 确认 | 滚动/翻页 | 回正 | 震动 | 数据源类（Listener 提供方） |
|---|---|---|---|---|---|---|---|---|
| T1 真柄·3DoF | 指向 | 0 | accel 俯仰/横滚 + mag 航向（躯干跟随 TORSO_FOLLOW 现成） | 扳机 bit0 / 按压 bit1 | — | Home 长按 600ms | ✗（手柄无马达） | VrController（BLE 100Hz） |
| T1 真柄·3DoF | 触摸板 | 1 | 触点绝对映射（指哪打哪） | 按压 bit1（位移<40px） | 触点差分 | Home 长按 | ✗ | VrController（BLE） |
| T2 真柄·6DoF | — | 3（docs/00 §2 预留） | 真 6DoF | 扳机 | 摇杆 | — | 待定 | （未实现，UI 占位） |
| T3 模拟·触摸 | — | **1（管线复用）** | 面板触点绝对映射 | 面板轻点（**合成**按压沿） | 面板快滑（>300px 脉冲，落 DES-04 P1 pageStep） | 面板「回正」钮 → cmd phonerecenter | ✓（手机 Vibrator 本地 10ms） | **VirtualPadSource（新，进程内）** |
| T4 模拟·指针 | — | 2 | 手机朝向（ROTATION_VECTOR，回正记参考） | **屏上确认钮（ACTION_DOWN 即命中，§4.3）**；音量键退役出 UI（代码保留兜底） | 面板「翻页」钮 → pageStep | 面板「回正」钮 / 触屏双指（现成） | ✓ | PhoneGazeSource + CtrlPadActivity 快捷钮 |

映射原则（三条，写给开发组）：
1. **POINTER_SRC 语义零改动**：docs/00 §2 五行表原样；「类型」是 UI 层概念，落到引擎只有 SRC 0/1/2（3 预留）。选择器切换 = 置 SRC + 切 Listener 提供方 + （T4）syncPhoneGaze。
2. **T3 借道 SRC=1 而不是发明新源**：SRC=1 的「触点绝对映射+按压确认+位移<40px 轻点判定」整条语义与手机触摸面板同构（handleTouch 现成），只换触点数据来源——进程内 TouchEvent 直喂，**零 BLE 依赖、零新管线**。
3. **确认动作统一合成按键沿**：面板轻点 → VirtualPadSource 合成 `onButton(1, true)`（触摸板按压），复用 handleButton bit1 的「位移<40px 才算点击」防误触逻辑；不发明新的确认通道。

### 1.3 与 docs/00 §2 的关系声明

docs/00 §2 的「手机触屏（直接点选平台 UI）」行是**兜底通道**（指针透传手机屏直接点眼镜 UI？——现状无此实现，表内标注「永远可用的兜底」指手机 UI 本身可控）；本设计 T3 是「手机当手柄」的正选实现，两者并存不冲突：T3 面板里的触点是「操控眼镜指针」，不是「直接点选」。docs/00 不改（权威文档纪律）。

---

## 2. 选择器 UI（设备 tab 手柄区升级）

### 2.1 落位与结构

现状（DES-03 §4.4 定稿）：设备 tab 手柄区 = vrctrl 连接按钮（全宽 Primary）+ pad_state 状态行。升级为：

```
手柄区（bg_card 容器，padding 16dp 不变）
├─ 区标题行：GT.SectionHeader「手柄」+ 右侧 pad_state 状态字（GT.Caption，原 id 保留）
├─ 类型单选行 ×4（行高 56dp，radio-row 形态；选中态复用 DES-03 §4.3 btn_mode_active：
│    胶囊 + gt_accent_soft 填充 + 1dp gt_accent 描边；未选中无底无框）
│   ├─ 「3DoF 手柄」     副行：已连接 · 电量 85% ／ 未连接 · 唤醒即自动重连（GT.Caption）
│   ├─ 「6DoF 手柄」     副行：即将支持（整行 disabled，文字 gt_text_tertiary，不可点）
│   ├─ 「模拟 · 触摸」   副行：手机屏当触摸板 · 无需连接
│   └─ 「模拟 · 指针」   副行：手机陀螺仪当指向柄 · 无需连接
├─ vrctrl（保留 id）：随类型换文案——T1「连接手柄/断开手柄」；T3/T4「打开手柄面板」
│   （T1=Primary 琥珀；T3/T4=Secondary，与「选项≠动作」层级一致）
└─ 说明行（GT.Caption）：「切换即时生效；测试页见下方『手柄测试』」
```

### 2.2 交互细节

- 单选即生效：点类型行 → 本地持久化（SharedPreferences `ctrlprefs/ctrl_type`，字符串 t1/t3/t4；T2 不可选不落盘）→ 经现有 cmd Intent 总线发 `startService(cmd="ctrltype", extra=t*)` → GlassService 分支切换（§7.2）。**不经任何新静态字段**。
- T1 内子模式（指向/触摸板）**不进选择器**（避免二级嵌套），保留现有切换路径：测试页源循环（诊断）+ 3D 桌面设置面板退役后的只读显示；v1 给 T1 副行追加当前子模式只读后缀（「· 指向」/「· 触摸板」）。若用户反馈需要，P1 在 T1 行下加两枚分段胶囊。
- 切到 T3/T4 时若 BLE 在线：**不断开**（VrController 单例粘性，docs/00 §3），仅切 Listener 提供方；状态行显示「真柄在线但未使用 · 模拟手柄生效中」（GT.Caption，灰色不打扰）。
- 测试入口：手柄区底部一行 ghost「手柄测试 →」（原诊断中心 diag_ctltest 入口语义升级为参数化测试页，§5）。

### 2.3 与 DES-03 token 一致性

全部行卡/描边/字色引用既有 token（gt_accent_soft/accent/tertiary 等），**新增资源仅 0 个**——btn_mode_active（现成）、bg_card（现成）、radio 圆点用自绘 12dp 圆（选中 gt_accent / 未选中 gt_divider，无需 drawable 文件，ShapeDrawable 代码内建或复用 dot_on/dot_off）。布局新增 `ctrl_type_rows` 段（activity_main.xml 设备 tab 手柄区内，~60 行 XML）。

---

## 3. 模拟 · 触摸模式详细设计（T3，本设计最大新增件）

### 3.1 面板载体：CtrlPadActivity（双模式复用，§4 与 T4 共用）

- **形态**：独立全屏 Activity（非悬浮窗——悬浮窗需 SYSTEM_ALERT_WINDOW 权限，v1 不引）。横屏沉浸式（STATUS/NAV 隐藏），KEEP_SCREEN_ON。入口：设备 tab vrctrl「打开手柄面板」+ 通知栏常驻动作「手柄面板」（仅 T3/T4 生效期间显示，复用 GlassService 通知，action PendingIntent ~8 行）。
- **v1 不做的**：悬浮窗模式、熄屏手势、多指复杂手势（见 §3.2 诚实标注）。

### 3.2 触摸面板规格（触摸模式布局）

```
┌────────────────────────────────────────────┐
│ [返回] [回正] [音量−] [音量+]        （顶排快捷钮 48dp 高）│
├────────────────────────────────────────────┤
│                                            │
│        触 摸 面 板 区（占屏 65% 高）              │ ← 单指操作域
│        （视觉：1dp gt_divider 圆角描边 +        │
│          中心十字淡标 + 当前触点小圆回显）        │
│                                            │
├────────────────────────────────────────────┤
│  状态行：指针 (824,960) · 面板触点 (132,88) · 确认 3 次  │
└────────────────────────────────────────────┘
```

| 手势 | 判定（阈值与现有语义对齐） | 合成事件 | 说明 |
|---|---|---|---|
| 单指按下+移动 | 始终 | `onTouch(x, y, true)` 连续流 | 触点绝对映射：面板像素 → 0..255 归一（与 BLE 触点同刻度）→ 内容坐标 1600（现有 handleTouch 换算 :384 原样复用） |
| 抬手 | —— | `onTouch(x, y, false)` | 指针停在原地（SRC=1 语义现成 :558） |
| 轻点 | 接触期位移 <40 内容px（与 handleButton bit1 同阈值 :449） | 抬手时合成 `onButton(1, true)` 一帧 | 确认。**防误触阈值直接复用现判定**，VirtualPadSource 不自建逻辑 |
| 快滑 | 抬手时最大位移 >300 内容px 且时窗 <250ms | 合成 `pageStep(±1)` 一次 | 翻页脉冲，落 DES-04 P1 的同一入口（媒体轨/应用覆盖层/VD 内滚动） |
| 长按拖动锁定 | 按住 >400ms 后进入相对增量模式 | `onTouch` 增量流 | **P1**（v1 只做绝对映射；相对模式=手指微调远端小目标，待用户反馈必要性） |
| 双指 | —— | v1 不消费 | 保留（T4 模式的双指=回正，现成 cmd） |

快捷钮：返回=合成 `onButton(5,·)`；回正=发 cmd `phonerecenter`（现成，玻璃端 mEuro 滤波复位 :631）；音量±=AudioManager（手机本地，现状语义）。**点按确认时手机 Vibrator 轻震 10ms**（本地，加分反馈，v1 可选开关）。

### 3.3 进程内直喂链路（数据流图，本设计的架构核心）

```
CtrlPadActivity.onTouchEvent（主线程）
   │ 坐标归一（面板px → 0..255）+ 手势判定（§3.2 表）
   ▼
VirtualPadSource（新类，~120 行；进程内单例，实现「提供方」接口）
   │ 直接回调 —— 无 BLE、无 Binder、无 Intent、无 shell
   ▼
GlassService.mVrListener（现有 VrController.Listener，主线程契约沿用）
   ├─ onTouch(x,y,contact) ──▶ handleTouch（现成 :378）──▶ pushPose（现成 :355）
   │                                              ├─ SRC=1 且 mTouchOn → mPtrX/Y=触点绝对（:553）
   │                                              └─ setPtrPressed + StandbyView.setPointer（现成）
   ├─ onButton(1,true)（合成沿）──▶ handleButton（现成 :449）──▶ handlePrimaryDown ──▶ hitRegion 分发（DES-04 §5 现成）
   └─ onButton(5/4,·)（快捷钮）──▶ 同 handleButton
```

**为什么不是 shell `input -d` 注入**（对照 DEV-VD 通道）：VD 注入是「喂别人的屏」（跨应用，只能 shell）；模拟触摸是「喂自家管线」（同进程 View 事件）——进程内直调零延迟（<1ms vs 30-80ms）、无节流需要、无 ROM 兼容性面。**VD 注入通道与本设计不交叉**；唯一交汇点：VD 态下模拟触摸的快滑/拖动经同一 pushPose 产出 mPtr，VdSession.onPad* 消费（DEV-VD 已按 SRC=1 触点语义实现，:407-433，天然兼容）。

**VirtualPadSource 接口**（给开发组）：

```java
/* 与 VrController.Listener 同构的提供方;GlassService 按 ctrl_type 选择挂谁 */
public class VirtualPadSource {
    public interface Host { /* = VrController.Listener 四回调的转发目标 */ }
    public void start(Host h);               // 幂等
    public void stop();
    public void dispatchTouch(int x255, int y255, boolean contact);   // CtrlPadActivity 调
    public void dispatchButton(int bit, boolean down);                // 快捷钮/合成沿
    public boolean isActive();               // ctrlOnline() 消费
}
```

### 3.4 必须新增的服务分支：ctrlOnline()（唯一的坑，显式立项）

`pushPose` 以 `VrController.isConnected()` 决定指针可见性（现值 :573 `mStandby.setPointer(mPtrX, mPtrY, VrController.isConnected())`），3D 桌面/VD 同源消费——**T3/T4 下 BLE 未连 → isConnected()=false → 指针永远不可见**（模拟手柄整条链路静默失效）。定案：GlassService 增私有方法 `private boolean ctrlOnline()` = `mCtrlVirtual ? mVirtualPad.isActive() : VrController.isConnected()`，替换 pushPose/状态行/桌面 HUD 等**读点共 ~4 处分支**（grep isConnected 计入）。这是「GlassService 只增分支」红线下的一次合法增分支，也是 ARCH-1 边界外唯一必改的行为点。

---

## 4. 模拟 · 指针模式（T4；v2 细节定案：**全面去物理键，操作全走屏上快捷按钮**）

> 用户原话（2026-10-09 定案）：「指针模式也不要用物理键了，可以用手机屏幕放快捷按钮。」——确认/返回等全部屏上按钮，不依赖音量键等物理键。

### 4.1 指向链路（不变，全现成）

PhoneGazeSource（ROTATION_VECTOR 9 轴零漂，60Hz 节流，回正记参考）→ syncPhoneGaze 启停（「在屏 && SRC==2」开关对齐）→ 2D 指针投影 / 3D 桌面射线双出口。**音量键确认退役出 UI 引导**：MainActivity 音量键拦截代码保留（零改动，作隐藏兜底），选择器/面板/文案不再提及物理键。

### 4.2 屏上按钮规格（CtrlPadActivity 指针模式布局）

**按钮最小集（用户定案）**：确认（主）/ 返回；**保留屏上既有钮**（本就是屏幕按钮，非物理键）：回正、翻页◀▶；**P1 可选**：拖动锁定。

| 态 | 布局（拇指可达区分区） |
|---|---|
| **横屏（主态，v1 面板锁定横屏）** | 右下角：**确认大圆钮 88dp**（拇指自然域，距右/下边缘 24dp）；左下角：返回钮 48dp；顶部细排（远离拇指域防误触）：回正 / 翻页◀ / 翻页▶ 各 48dp；其余全屏=指针提示区（中央淡十字随指向回显，**不接收点击**） |
| **竖屏（P1）** | 上 45%=指针提示区；下 55%=按钮区：确认大圆钮 88dp 底部居中（拇指域），其上一行 返回 / 回正 / 翻页◀▶ 各 48dp |

通用约束：一切可点元素 ≥48dp（DES-03 §1.5）；**按钮区与指针判定区互斥**——按钮各自消费自身 touch 事件（View 边界分发天然保证），按按钮永不产生指针移动；指针提示区纯回显。样式全引用 DES-03 token：确认主钮=圆形 `btn_primary`（gt_accent 填充 + gt_on_accent 黑字/图标）；返回/回正/翻页=`btn_secondary`（gt_bg_card_alt 填充 + gt_text_primary）；按下态自绘（填充升档 gt_bg_card_alt→gt_divider），不依赖 ripple。

**传感器坐标系前置**（两态布局的实现前提）：Android 传感器轴需按屏幕方向重映射——竖屏态必须 `SensorManager.remapCoordinateSystem(...)` 按当前 Display rotation 重映射后再入 PhoneGazeSource 数学（现状按「取景框」自然轴向假设，无重映射）。横屏锁定 v1 零改动；竖屏随 P1 落地，重映射正确性列入「待用户确认项 ①」（§8 末）。

### 4.3 事件时序（手感细节，本节核心定案）

**问题**：手指点按瞬间手机会轻微晃动（±1~2°，映射 1600 内容空间约 15~30px）——若在「抬手时刻」取指向，命中的是晃动后的位置，小目标必脱靶。

**定案：确认取「点按时刻（ACTION_DOWN）的指向」，命中在 down 即执行**：

```
手指落在确认钮 ─ACTION_DOWN─▶ 立即发 cmd phoneconfirm
                                ─▶ GlassService 以当前 mPtrX/mPtrY 命中（hitRegion / 桌面射线）
                                ─▶ 抖动去抖窗：此后 120ms 内到达的 SRC=2 姿态帧不更新指针
                                   （GlassService SRC=2 姿态消费处加时间戳门，~8 行）
手指抬起 ─ACTION_UP─▶ 无动作（命中已在 down 完成；UP 仅恢复按钮 pressed 态）
```

- **为什么 down 即命中**：down 时刻=点按时刻，其后晃动再大也与已执行的命中无关；比「up 时取冻结值」少一套冻结/解冻机制（~15 行 vs ~30 行），且语义与手感一致（按下那下就是确认）。
- **120ms 去抖窗**：down 后的晃动帧若照常更新指针，视觉上光标会在命中后跳走（「点中了但光标跑了」的错乱感）；窗内姿态帧丢弃（备选 ×0.2 衰减，v1 用丢弃），窗后恢复。误触发防护从简：down 后 150ms 内滑出钮 48dp 视为误触滑过——命中已发生、接受（单次误确认代价=焦点变化，可再点回，不引入撤销机制）。
- 返回/回正/翻页钮：无指向语义，正常 up 触发，无时序特殊处理。

### 4.4 灵敏度与引导

灵敏度三档（`ctrlprefs/gaze_sens`，测试页切换，形态对齐 ControllerTestActivity 平滑三档）；引导文案更新：「像取景框一样举手机指向目标 · 按屏幕右下确认钮」（去音量键表述）。

---

## 5. 参数化手柄测试页（眼镜内测试入口退役的承接面）

**入口**：设备 tab 手柄区「手柄测试 →」+ 诊断中心原 diag_ctltest 行（文案改「手柄测试」）。**形态**：ControllerTestActivity 改造为参数化单 Activity + 顶部三段分段切换（ViewFlipper 三子页，原生控件，无三方库）；默认落在当前选择器类型的分区。

| 分区 | 内容 | 现状基础 | 增量 |
|---|---|---|---|
| 真柄 · 3DoF | 5 键沿+计数 / 姿态角 / 触点+轨迹 / 90° 校准向导 / 轴向预设 / GL 帧统计 / 连接管理 | ControllerTestActivity 全部现成 | 平移进 Flipper（布局包一层，逻辑零改动，~40 行） |
| 6DoF | 「即将支持」占位卡 + libVR6Dof 简介 | 无 | 静态，~10 行 |
| 模拟 · 触摸 | ①触摸回显：面板触点轨迹+归一坐标实时数字；②命中测试：屏上画 3 个可点格子，点中变琥珀+计数（等价验证 GlassService hit 链路）；③快滑判定回显（脉冲方向+次数）；④确认计数（合成沿） | 判定阈值/换算全复用 | ~90 行（自绘回显 View 复用 TestPadView 思路，原生 Canvas） |
| 模拟 · 指针 | ①陀螺仪视图：yaw/pitch 实时数字+面板内十字随动回显；②灵敏度三档切换；③回正按钮（验证记参考）；④确认按钮（验证 phoneconfirm 链路+桌面命中回执） | PhoneGazeSource Sink 现成 | ~80 行 |

**「每个手柄有测试页」的验收语义**：任一类型下，用户不看眼镜也能在手机上完成「这手柄好没好」的自检——真柄测硬件（键/姿态/校准），模拟触摸测链路（触摸→归一→命中），模拟指针测朝向（陀螺仪→映射→确认）。

---

## 6. 眼镜端变更（「眼镜内不用做入口」的退役清单）

| # | 退役项 | 现状锚 | 处置 | 理由 |
|---|---|---|---|---|
| 6-1 | 3D 桌面设置面板「控制源三键」（倾斜0/触摸板1/手机2 直写 ：126） | desk/SettingsUi.java :30/:126（onPointerSrcCycle 钩子） | **三键行移除**，原位换一行只读「手柄：{类型名} · 在手机 App 更换」（GT.Caption）；Hooks 接口的 onPointerSrcCycle 回调保留但桌面不再渲染入口（ARCH-1 收编 setter 后钩子整体删除） | 控制源选择统一手机端（用户定调）；眼镜面板保留**只读可见性**（躺着知道当前用什么手柄） |
| 6-2 | GlassService onPointerSrcCycle Host 回调（SRC 循环 0/1/2 :1669-1672） | showDesk Host | 回调体清空/移除（选择器成为唯一写入口）；togglePointerSrc（:678，TestPadView 用）保留为**诊断临时切换**，测试页文案标注「诊断用，正式以 App 选择器为准」 | 单写入口原则（ARCH-1② 方向），本设计不新增写点 |
| 6-3 | DES-04 Dock「测试」格（R_TEST → enterTest → TestPadView） | DES-04 §5 | **换「手柄」格**：显示当前手柄类型+在线态（「手柄 · 模拟触摸」/「手柄 · 未连接」），轻点 → 状态行提示「手柄设置与测试在手机 App」；命中区/坐标零改动（REGIONS 表换语义即可），Dock 保持 4 格零返工 | 用户：「眼镜内就不用做入口了」；同时保住眼镜端「现在用什么手柄」的可见性 |
| 6-4 | enterTest/TestPadView 眼镜端测试页 | GlassService :506 | **类保留、入口降级**：仅诊断 cmd（"test"）触发（验证组/排障用）；手机端选择器与测试页成为用户唯一路径 | 测试需要看手机屏读数，眼镜端 1600 逻辑 px 排版的天生劣势 + 用户明确要求 |
| 6-5 | DES-04 状态行手柄段 | DES-04 §4.1 #15 | 文案随 ctrlOnline/类型：T1「手柄 85%」；T3/T4「手柄 · 模拟触摸」；在线判定换 ctrlOnline()（§3.4） | 与选择器语义一致 |

---

## 7. 实现落点与 ARCH-1 接口边界

### 7.1 接口边界（谁先谁后）

| 事项 | 归属 | 说明 |
|---|---|---|
| POINTER_SRC setter 化（4 处直写收编：desk/SettingsUi :126、GlassService :1669、GlassService :678、ControllerTestActivity :177） | **ARCH-1② 先行** | DES-05 不碰这 4 处；其中 :126/:1669 两处在 DES-05 v1 中被退役（6-1/6-2），实际收编量降为 2 处 |
| 选择器的类型切换写入路径 | DES-05 v1 | 走 cmd Intent 总线（`cmd="ctrltype"`），**零新增静态写点**；GlassService 增 cmd 分支（只增分支红线达标） |
| `VrController.stop→removeListener`（B6） | ARCH-1⑤ 先行 | DES-05 的「切类型不断 BLE」依赖多监听语义（CopyOnWriteArrayList 现成），B6 落地后更干净；v1 在现状多监听机制上实现，无阻塞 |
| ConfigStore（§7.6） | ARCH-1③ | DES-05 的 `ctrlprefs` 域按 ConfigStore 命名预留（前缀 `ctrl_`），ARCH-1 落地时平移 |
| ctrlOnline() 分支 | DES-05 v1（唯一行为增改点） | ARCH-1 落地时若做「源抽象统一」，ctrlOnline 并入其接口，DES-05 配合平移 |

### 7.2 GlassService 增量明细（全部「只增分支/私有方法」合规）

1. cmd 总线新分支 `ctrltype`（~15 行：解析/落 prefs/调 rebindCtrlSource）；
2. `rebindCtrlSource()` 私有方法（~25 行：按类型挂 VrController 或 VirtualPadSource 到 mVrListener；幂等）；
3. `ctrlOnline()` 私有方法 + 4 处读点替换（~12 行）；
4. 通知栏「手柄面板」action（T3/T4 生效期，~8 行）；
5. 状态行/Dock 手柄格文案分支（~10 行）。**合计 ~70 行**。

### 7.3 文件清单与行数预估

| 文件 | 类型 | 增量 | 内容 |
|---|---|---|---|
| VirtualPadSource.java | 新 | ~120 行 | 触点归一/手势判定（轻点/快滑阈值）/Listener 转发/isActive |
| CtrlPadActivity.java | 新 | ~320 行 | 双模式面板（触摸区+指针视图）+快捷钮+震动+状态行 |
| ControllerTestActivity.java | 改 | ~+180 行 | Flipper 参数化三分区（真柄平移/触摸回显+命中测试/陀螺仪视图） |
| MainActivity.java | 改 | ~+80 行 | 设备 tab 选择器四行 UI 逻辑+持久化+cmd 下发+vrctrl 文案切换 |
| activity_main.xml | 改 | ~+60 行 | 手柄区四选一行卡（复用 btn_mode_active/bg_card） |
| GlassService.java | 改 | ~+70 行 | §7.2 五项 |
| desk/SettingsUi.java | 改 | ~−20/+6 行 | 三键退役→只读行 |
| activity_controller_test.xml | 改 | ~+80 行 | Flipper 三子页布局 |
| **合计** | 2 新 6 改 | **~870 行（v1）** | v2 6DoF 另立项（libVR6Dof 对接 + SRC=3，预计 300+ 行） |

红线自查预声明：无 lambda（全部匿名内部类）；原生 View（ViewFlipper/自绘 Canvas）；无新 public static 可变字段（类型状态在 SharedPreferences+私有实例字段）；GlassService 只增分支与私有方法；6DoF 不实现本体。

---

## 8. 用户验收清单（v1；前置=插眼镜+App 装机）

- [ ] 1. 设备 tab 手柄区四类型可见，6DoF 灰显「即将支持」不可点；其余三类可单选，选中态琥珀描边，重启 App 记忆保持
- [ ] 2. 选「模拟·触摸」→「打开手柄面板」→ 横屏面板出现；单指滑动=眼镜端指针跟手（2D 桌面/3D 桌面各验一次）；轻点=命中（ Dock/媒体卡可点开）；BLE 手柄关机状态下全链可用（零 BLE 依赖验收）
- [ ] 3. 快滑=媒体轨翻页/应用覆盖层翻页；顶排返回钮=关闭覆盖层/应用内返回（VD 态）；回正钮=指针回中
- [ ] 4. 选「模拟·指针」→ 手机举起指向=眼镜指针随动；**屏上确认钮=命中确认（无任何物理键参与）**；返回钮=关闭浮层/返回；双指触屏=回正；灵敏度三档生效；**手感专项：点按确认瞬间轻晃手机，命中的仍是点按时刻指向、且 120ms 去抖窗内光标不漂移**
- [ ] 5. 切回「3DoF 手柄」→ 唤醒真柄自动重连，指向/触摸板子模式均可切可用；切模拟时真柄不断链、状态行「真柄在线但未使用」
- [ ] 6. 手柄测试页三分区：真柄键沿计数/校准向导照旧可用；模拟触摸回显坐标与命中测试格变琥珀；模拟指针十字随动+灵敏度+确认回执
- [ ] 7. 眼镜端：3D 桌面设置面板控制源三键已消失、显示「手柄：xxx · 在手机 App 更换」；Dock「测试」格变「手柄」格且显示当前类型；原眼镜端测试页仅诊断命令可入
- [ ] 8. 拔线重插/服务被杀重启 → 手柄类型与连接状态粘性恢复；VD 上镜态下模拟触摸拖动/快滑可用（与 DEV-VD onPad 语义兼容）
- [ ] 9. 全程手机无弹窗骚扰；类型切换 ≤1s 生效（眼镜端状态行同步刷新）
- [ ] 10. 躺姿可用性：面板单手可操作（拇指域内完成滑动+轻点）；确认轻震反馈开/关可接受

**待用户确认项**（设计无法单方定案）：①~~面板横屏锁定 vs 跟随系统旋转~~ **已定案：横屏主态锁定（v1）**，竖屏态随 P1——其 `remapCoordinateSystem` 重映射正确性需实机确认（§4.2 前置）；②长按拖动锁定（相对模式）是否需要（v1 未做，T3/T4 通用）；③「启动并镜像/上镜」时模拟手柄自动跟随切换的手感；④震动反馈默认开还是关；⑤模拟·指针竖屏态优先级（影院场景横屏是否足够）。
