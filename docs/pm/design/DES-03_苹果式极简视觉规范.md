# DES-03 产品化 UX 重设计与视觉规范（GlassTheater 手机端）

> 任务缘起：用户原话「现在界面的ui样式太丑了。参考苹果的设计美学。极简 克制。重新设计下」。
> **范围升级（用户定调 / PM 改任务书）**：用户原话「在用的功能页可以按目标重新设计。之前都是我做技术验证的 demo 页面。肯定不是最终的交付版。」——「IA 不动只动视觉层」约束**解除**。本规范升级为产品级 UX 重设计，视觉规范降为其一环。文件名沿用不改（避免打断既有引用），以文档头为准。
> **报告结构（四部分，IA 提案在前、页面规范在后，开发组按第一部分 IA 树施工）**：
> - **第一部分 目标模型与 IA 提案**——用户目标排序与修正、3 tab IA 定案树、备选对比、流程步数审计、空态总表、兼容性红线；
> - **第二部分 逐页产品化重设计**——环境条 / 影院 / 设备 / 设置 / 播放 / 授权 / 工具页：流程步数、空态、主操作层级、实现落点；
> - **第三部分 视觉 token 体系（§0-§8，已定稿复用）**——色板 / 字阶 / 间距 / 圆角 / 逐屏视觉细则 / 实现清单 / 对比度自查（受 IA 升级影响的 §3.6 / §4.1 / §4.3 / §4.4 / §4.5 / §5.1 / §6 / §8 已原位更新为 3 tab 版）；
> - **第四部分 诊断与工具中心（§9，DES-03a 定案不变）**+ V2.5 旧链路删除；下版展望 §10。
> 约束确认：纯 framework Theme.Material，无 appcompat / Material Components / 第三方库；ecj 编译禁 lambda（本文代码示例均匿名内部类）；minSdk=33 / targetSdk=33（manifest 实读）；**GlassService 协议面（sPlaying / sDeskMode / reconcile）只读不写**；DES-01 进场链路语义保持兼容（红线清单见第一部分·兼容性红线）。
> 已读文件（先读后写纪律）：`app/res/layout/activity_main.xml`（403 行 4 tab 版）、`styles.xml`、`strings.xml`、`activity_perm.xml`、`activity_glass_play.xml`、`activity_mirror.xml`、`MainActivity.java`（619 行）、`PermActivity.java`、`GlassPlayActivity.java`、全工程 grep `setTextColor|setBackground` 共 11 处。

---

# 第一部分 目标模型与 IA 提案

### 目标模型（PM 初稿 + 设计修正）

| 目标 | PM 初稿 | 修正后定位 | 频次 | 承载 |
|---|---|---|---|---|
| **G1 看片** | 第一目标 | **维持第一**：选片 → 上墙 → 舒服看完 | 高频主路径 | 影院 tab（首页） |
| **G2 镜像投屏** | 目标 | **维持**：手机画面 → 眼镜 | 中低频 | 影院页入口 → MirrorActivity |
| **G3 VR 桌面体验** | 体验型低频目标 | **降维**：不是独立目标页，而是 G1 的「显示模式参数」（标准 / VR 二选一）+ 诊断中心的一个预览工具。理由：模式切换的唯一产出是「眼镜插上后显示哪种桌面」，产品上属设备配置，不构成独立用户旅程 | 低频 | 设备 tab 插入引导卡（DES-01 壳）+ 诊断中心「桌面预览」 |
| **G4 连接维护** | 环境状态，不该是目标页 | **采纳并落实**：状态好时零打扰（全局环境条一行），异常时才浮出（警告点 + 设备页待办行） | 环境态 | 全局环境条 + 设备 tab |
| 诊断工具 | 低频收纳页 | 不变 | 低频 | 设置 → 诊断与工具（§9） |

修正一句话：G3 降维、G4 环境化之后，真正配得上「页面」的用户目标只剩两个半——看片（G1）、镜像（G2）、设备配置（G3 的壳）。**这就是 3 tab 的由来。**

### IA 提案（定案：3 tab + 全局环境条）

推荐方案 A 的 IA 树：

```
MainActivity
├─ 全局环境条 ambient_bar（32dp，一行，所有 tab 常驻，点按 → 设备 tab）
├─ Tab0 影院（首页，G1）
│   ├─ 权限卡 perm_bar（仅未授权时显示）
│   ├─ 继续观看（节标题 + 行卡；无记录时整节隐藏）
│   ├─ 媒体库 list（列表卡；空库时空态卡 list_empty）
│   ├─ 链接播放行（url 输入 + 刷新 / 播放钮）
│   └─ 手机投眼镜 mirror（入口，G2）
├─ Tab1 设备（原「眼镜」tab 扩容，G3 壳 + G4 显性面）
│   ├─ 眼镜状态卡 glass_card（§4.3）
│   ├─ 插入引导卡 guide_card（DES-01 壳原样：二选一 + 记住偏好 + usb_row）
│   ├─ 手柄区（vrctrl 主按钮，自原手柄 tab 并入）
│   └─ 技术明细折叠（tech_toggle + status）
└─ Tab2 设置
    ├─ 授权管理 perm → PermActivity
    ├─ 诊断与工具 diag → DiagnosticsActivity（§9 不变）
    └─ 版本行
```

定案理由（三句）：① 用户价值面恰好三个——内容（影院）/ 硬件（设备）/ 配置与工具（设置），手柄是配件不配独立 tab；② G4 环境化后连接状态压成一行，眼镜 tab 从「状态陈列」转型「设备操作」；③ 导航 4→3 是纯减法，正面回应「demo 页面」的批评。

备选方案对比：

| 方案 | 结构 | 优点 | 缺点 | 结论 |
|---|---|---|---|---|
| A | 3 tab + 全局环境条 | 消灭 1 按钮 tab；硬件聚合一页；导航减负 | nav 数组 / flipper 子页 4→3 的机械改动（约 30 行） | **定案** |
| B | 维持 4 tab 不动 | 零 IA 成本 | 手柄 tab 只剩 1 按钮 1 行字，正是用户批评的「demo 残留」 | 否 |
| C | 2 tab（影院 / 设置）+ 设备全环境化 | 最激进的减法 | DES-01 插入引导卡被迫迁入浮层，链路语义迁移风险高，模式切换失去可发现入口 | 下下版候选（环境条习惯养成后可再收） |

tab 更名定案：**眼镜 → 设备**。原「眼镜」tab 承载眼镜状态 + 模式 + 手柄 + 技术明细后，「眼镜」名不副实；nav id 不变（`nav_glass` 保留，仅 label 改「设备」，icon 仍用眼镜——设备页主体就是眼镜）。

### 流程步数审计（产品化验收线：核心任务 ≤3 步）

| 任务 | 步数 | 路径 | 达标 |
|---|---|---|---|
| 选片上墙 | 2 | 打开 → 点片 | ✓ |
| 链接播放 | 3 | 打开 → 粘贴 → 播放 | ✓ |
| 镜像投屏 | 2 | 影院 → 手机投眼镜 | ✓ |
| 切显示模式 | 2 | 设备 → 模式按钮 | ✓ |
| 连接手柄 | 2 | 设备 → 连接手柄 | ✓ |
| 查连接状态 | 0–1 | 环境条直读（点按进设备页） | ✓ |
| 授权管理 | 2 | 设置 → 授权管理 | ✓ |
| 诊断工具 | 3 | 设置 → 诊断与工具 → 工具行 | ✓（低频容忍） |

### 空态总表（没插眼镜 / 没片源 / 没授权时各页显示什么）

| 场景 | 现状 | 产品化空态 | 落点 |
|---|---|---|---|
| 媒体未授权 | 琥珀小字条 | 权限卡：一句话说明 + ghost「去授权」 | §2.2 / §4.2 |
| 媒体库为空 | 空列表无反馈 | 空态卡「媒体库为空。可在下方粘贴链接播放，或将视频拷入手机。」 | §2.2 |
| 无播放记录 | 「暂无播放记录…」文字 | 整节隐藏（连标题），留白即空态 | §2.2 |
| 眼镜未插入 | 状态卡 ✘ 行 | 环境条灰点；设备页状态卡首行「眼镜未连接」 | §2.1 / §2.3 |
| 手柄未连接 | 手柄 tab 一行字 | 环境条灰点；设备页手柄区按钮即空态出口 | §2.1 / §2.3 |
| 全部授权就绪 | 逐行状态 | 逐行保留（工具页透明性）+ 标题下「全部就绪」一行（P1） | §2.6 |

### 兼容性红线（本轮重设计不许碰的语义）

1. **DES-01 进场链路**：插入引导卡的「标准 / VR 二选一（mode_std/mode_vr）+ 记住偏好（mode_remember）+ usb_row 一键授权 + pickMode → GlassService.enable3dDesk/disable3dDesk 调用链 + 4s 稳定窗提示语义」全部保留；允许的只有换壳换位置——宿主从「眼镜 tab」平移为「设备 tab」（同一 flipper 子页扩容改名，不换 Activity、不改时序、不改文案语义）。
2. **GlassService 协议面只读**：本轮所有新增代码（环境条 / 空态）只调只读接口——`findGlassDisplay()`、`GlassService.currentMode()/isUsbGranted()/hasImuDevice()`、`VrController.isConnected()/getBattery()`；**禁写 sPlaying / sDeskMode，禁调 reconcile**。写入口仍只有既有 pickMode / toggleVrCtrl 原路径。
3. **4 tab 骨架的既有资产**：按钮 id 全保留（nav_pad 除外，见 §4.1）；业务监听回调零改动。

---

# 第二部分 逐页产品化重设计

> 产品化 = 每页回答四问：用户来干什么（目标）？几步达成（≤3 步）？没数据 / 没设备时看什么（空态）？第一眼该点哪（一页一个主操作）？视觉细节引用第三部分对应 §，本部分只写产品层与结构变化。

### 环境条 ambient_bar（全局新组件，G4 唯一常驻形态）

一行、32dp、彩色只允许出现在 6dp 圆点上（零打扰）；异常时点变琥珀引导进设备页。

XML 结构（activity_main.xml，置于 ViewFlipper 之上、所有 tab 之外）：

```xml
<LinearLayout
    android:id="@+id/ambient_bar"
    android:layout_width="match_parent"
    android:layout_height="32dp"
    android:orientation="horizontal"
    android:gravity="center_vertical"
    android:paddingLeft="@dimen/space_screen"
    android:paddingRight="@dimen/space_screen"
    android:background="?android:attr/selectableItemBackground">

    <View android:id="@+id/dot_glass"
        android:layout_width="6dp" android:layout_height="6dp"
        android:background="@drawable/dot_off"/>
    <TextView android:id="@+id/ambient_glass"
        style="@style/GT.Footnote"
        android:layout_width="wrap_content" android:layout_height="wrap_content"
        android:layout_marginLeft="6dp" android:text="眼镜未连接"/>

    <View android:layout_width="0dp" android:layout_height="1dp"
        android:layout_weight="1"/>

    <TextView android:id="@+id/ambient_pad"
        style="@style/GT.Footnote"
        android:layout_width="wrap_content" android:layout_height="wrap_content"
        android:layout_marginRight="6dp" android:text="手柄未连接"/>
    <View android:id="@+id/dot_pad"
        android:layout_width="6dp" android:layout_height="6dp"
        android:background="@drawable/dot_off"/>
</LinearLayout>
```

新增 drawable（3 枚 6dp 圆点，`shape oval`，P0）：`dot_on.xml` solid `gt_success`；`dot_warn.xml` solid `gt_warning`；`dot_off.xml` solid `gt_text_tertiary`（未连接静默态用三级灰不用更暗色，保证 ≥3:1 可辨）。

状态机（数据源全部只读，红线 §兼容性红线-2）：

| 点 | 文字（GT.Footnote） | 条件 |
|---|---|---|
| dot_off | 眼镜未连接 | findGlassDisplay()==null |
| dot_on | 眼镜已连接 · 标准模式（或 · VR 模式） | 已连接 && （非 VR 模式 ∥ USB 已授权） |
| dot_warn | 眼镜 USB 待授权 | 已连接 && VR 模式 && hasImuDevice && !isUsbGranted |
| dot_on | 手柄 87% | VrController.isConnected() && battery≥0 |
| dot_off | 手柄未连接 | 其余 |

代码触碰（MainActivity 约 15 行）：新增 `bindAmbient()`，由既有 `bindGlassCard()` 末尾调用（display listener / switchTab 已触发 bindGlassCard，零新增事件源）；`ambient_bar.setOnClickListener → switchTab(1)`。

### 影院 tab（首页，G1）

产品定位句：**打开 App 即片库，两步上墙。**

结构（产品树；视觉细则 §4.2）：

```
环境条（全局）
├─ 权限卡 perm_bar（仅未授权时；bg_card 容器 + Footnote 说明 + ghost「去授权」）
├─ 继续观看（SectionHeader + 行卡；无记录时整节隐藏）
├─ 媒体库 list（列表卡 + 空态 list_empty）
├─ 链接播放行（bg_input 输入框 + 刷新 Secondary / 播放 Primary）
└─ 手机投眼镜（全宽 Secondary，G2 入口）
```

空态三则（P0，详见空态总表）：权限卡化（§4.2 行式升级 bg_card 容器）；`list_empty` 空态卡（TextView 默认 gone + `mList.setEmptyView(...)` 约 2 行）；无播放记录时 `refreshHistory()` 空分支补 `hist_title.setVisibility(GONE)`（约 2 行）。

主操作层级：列表行点击 = 主路径（无按钮）；「播放」是链接行提交动作、本页唯一 amber 填充钮（维持 §4.2）；刷新 Secondary 不与播放争级。

实现落点：`activity_main.xml` Tab0 段 + `MainActivity.java` 空态约 4 行。

### 设备 tab（原眼镜 tab 扩容 + 手柄并入，G3 壳 / G4 显性面）

结构（产品树；视觉细则 §4.3 / §4.4）：

```
├─ 眼镜状态卡 glass_card（§4.3：P0 单 TextView / P1 四行结构化）
├─ 插入引导卡 guide_card（DES-01 壳：二选一 + 记住偏好 + usb_row；语义零改动）
├─ 手柄区（bg_card 容器 + 16dp 内距，marginTop=space_card_gap）
│   ├─ vrctrl「连接手柄 / 断开手柄」（GT.Button.Primary，minHeight=56dp，全宽）
│   └─ pad_state 状态行（P1）：「已连接 · 电量 87%」/「未连接 · 唤醒后自动重连」（GT.Caption）
└─ 技术明细折叠（tech_toggle + status，§4.4 不变）
```

空态：眼镜未插入时状态卡首行「眼镜未连接」（gt_text_tertiary），引导卡照常显示——模式预选不依赖眼镜在线（DES-01 语义）。
主操作：模式二选一是本页主决策（Secondary + 选中描边，§4.3 P1）；vrctrl 是本页唯一 amber 填充钮——选项 ≠ 动作按钮，不冲突。
实现落点：`activity_main.xml`（原 Tab3 手柄子页删除，vrctrl 节点迁入 Tab2 手柄区；ViewFlipper 4→3 子页）；`MainActivity.java`（nav 数组 4→3、switchTab 索引、vrctrl 监听不变——findViewById 按 id 不受迁移影响）。

### 设置 tab（§4.6 + §9 不变）

产品层无新增；重申：授权管理 / 诊断与工具 / 版本行三层，**配置页没有 amber 主按钮**。

### 播放控制条（GlassPlayActivity，§4.8 不变）

产品层复核：主按钮唯一（暂停 / 播放）；退出为 Danger 级；面板显隐手势保留；步数不适用（播放中页面）。无结构改动。

### 授权页（PermActivity，§4.7 不变）

产品层新增一处（P1）：全部授权就绪时标题下显示一行 Footnote `gt_success`「全部就绪」（ok 计数约 4 行）。行式逐项透明展示保留（工具页特性）。

### 工具页毯式规则（Mirror / 测试卡 / IMU / 手柄测试 / BLE / 两预览）

低频工具页不做逐页产品化（入口已收纳 §9），统一毯式规则：
- 主题继承 AppTheme 即自动获得黑底与 token 控件染色（CheckBox / SeekBar / EditText 零改动）；
- **MirrorActivity（G2 唯一承载页，唯一多给两条的例外）**：`mir_status` 琥珀 monospace 状态行 → GT.Footnote tertiary；`mir_start`「开始镜像」→ GT.Button.Primary（本页唯一 amber 主操作）；其余 5 钮（SBS / 适应 / 缩放 / 画面 / 退出）→ GT.Button.Secondary 一排，「退出」升 Danger 级；文案「显示:SBS-B」→「SBS · B」、「远近:100%」→「缩放 · 100%」。约 10 行布局改动，P0；
- 其余工具页 P1：色值常量对齐（ControllerTestActivity L83/L230 已列 §6.2）+ 去 emoji 文案（§5.1）。

### 产品化改动汇总（并入 §6 前速览）

| 改动 | 文件 | 量 | 档 |
|---|---|---|---|
| 环境条 | activity_main.xml + 3 dot drawable + MainActivity ~15 行 | 小 | P0 |
| nav 4→3 + flipper 合并 | activity_main.xml + MainActivity ~30 行 | 中 | P0 |
| 空态三则 | activity_main.xml + MainActivity ~6 行 | 小 | P0 |
| 手柄区迁入设备 tab | activity_main.xml（节点迁移）+ 手柄区卡 | 小 | P0 |
| Mirror 页样式化 | activity_mirror.xml ~10 行 | 小 | P0 |
| 授权页就绪行 | PermActivity ~4 行 | 小 | P1 |
| 手柄状态行 pad_state | 设备 tab + MainActivity ~6 行 | 小 | P1 |

---

# 第三部分 视觉 token 体系（已定稿，复用原文）

> 以下 §0-§8 为已定稿视觉规范。范围升级**不推翻任何 token 定案**；受 IA 升级影响的章节（§3.6 / §4.1 / §4.3 / §4.4 / §4.5 / §5.1 / §6 / §8）已在原位更新为 3 tab 版。

---

## 0. 明暗方向定案

**主案：深色提纯（refined dark）。**

评估过程：
- 路线 A「深色为主但提纯」：保留黑底，把现状的脏灰（#141414/#1a1a1a 随手填色、琥珀滥用、alpha 硬压）收敛为一套系统化 token。
- 路线 B「浅色极简」：切 `Theme.Material.Light` + 白底黑字。

**定案 A。落选 B 一句话理由**：本 App 是观影遥控器（影院 tab + 全屏播放页是黑色画布，使用场景在夜间/床上/连接眼镜时），且代码里已有 7 处硬编码深底浅字色值（`GlassPlayActivity.java:78`、`MainActivity.java:271,278`、`PermActivity.java:162`、`ControllerTestActivity.java:83,230`、`desk/*` 不在本轮），浅色化要连坐改全部代码色值与 Toast/对话框表现，回归风险大；Apple 自家媒体 App（Apple TV app）在 iOS 上同样是深色提纯路线，气质一致。

设计三原则落到本项目（Apple HIG 转译）：
1. **Clarity（清晰）**：层级靠字号/字重/颜色深浅，不靠框线；正文白、辅助灰、提示更灰；删除一切 emoji。
2. **Deference（克制）**：全 App 只允许一个彩色（琥珀 accent）+ 三个语义色；彩色只出现在「可交互」与「状态」上，永远不给整段正文上色。
3. **Depth（层次）**：扁平为主，深度只靠两级表面色（黑底上的 #1C1C1E 卡片）表达，不用阴影、不用渐变。

---

## 1. Token 表

### 1.1 色彩 token（新建 `app/res/values/colors.xml`，前缀 `gt_`）

| token | 值 | 用途 |
|---|---|---|
| `gt_bg_base` | `#000000` | 窗口背景、播放页背景、底部导航背景 |
| `gt_bg_card` | `#1C1C1E` | 卡片表面（对应 iOS dark systemGray6） |
| `gt_bg_card_alt` | `#2C2C2E` | 卡内嵌套表面 / 按压态填充（dark systemGray5） |
| `gt_divider` | `#38383A` | 分隔线 hairline / 输入框描边 |
| `gt_text_primary` | `#FFFFFF` | 一级文字：标题、正文、列表主行 |
| `gt_text_secondary` | `#AEAEB2` | 二级文字：列表副行、说明、权限条 |
| `gt_text_tertiary` | `#8E8E93` | 三级文字：footnote 提示、占位符、时间码、导航未选中、技术明细 |
| `gt_accent` | `#FF9D3F` | 品牌琥珀：选中态、主按钮、焦点、激活控件（沿用品牌色，提纯用法） |
| `gt_accent_soft` | `#29FF9D3F` | 琥珀 16% 透明：选中行/选中卡底色（仅 shape solid 使用） |
| `gt_on_accent` | `#000000` | 琥珀填充上的文字/图标色（固定黑） |
| `gt_success` | `#30D158` | 语义·成功（对应 iOS dark systemGreen） |
| `gt_warning` | `#FFD60A` | 语义·警告（对应 iOS dark systemYellow；与品牌琥珀区分开） |
| `gt_danger` | `#FF453A` | 语义·错误/危险（对应 iOS dark systemRed） |

铁律：
- 现状 `#ff9d3f` 出现在 perm_bar 提示、眼镜状态卡整卡、usb_row、tech status、播放页 vrctrl/info——**全部取消**，按上表重分配（彩色只留交互与状态）。
- **禁止**布局里再出现硬编码 `#xxxxxx` 颜色与 `android:alpha` 弱化文字；一律引用 `@color/gt_*`（现状 `alpha=0.6/0.55/0.5` 全部改为对应灰阶 token）。
- 深浅灰只用上表 6 个中性色，不允许新增第 7 个灰。

`styles.xml` 主题改写（文件名不变，manifest 不动）：

```xml
<style name="AppTheme" parent="@android:style/Theme.Material.NoActionBar">
    <item name="android:windowBackground">@color/gt_bg_base</item>
    <item name="android:colorPrimary">@color/gt_bg_base</item>
    <item name="android:colorAccent">@color/gt_accent</item>
    <item name="android:statusBarColor">@color/gt_bg_base</item>
    <item name="android:navigationBarColor">@color/gt_bg_base</item>
    <item name="android:textColorPrimary">@color/gt_text_primary</item>
    <item name="android:textColorSecondary">@color/gt_text_secondary</item>
    <item name="android:textColorHint">@color/gt_text_tertiary</item>
    <item name="android:colorControlActivated">@color/gt_accent</item>
    <item name="android:colorControlNormal">@color/gt_text_tertiary</item>
</style>
```

> `colorControlActivated` 一项同时解决 CheckBox 勾选色、SeekBar 进度/滑块色、EditText 光标色——零代码。

### 1.2 字号阶梯（系统字体，全部进 styles.xml）

字体只用系统 family：`sans-serif`（正文）、`sans-serif-medium`（标题/强调，API21+ 系统内置）、`monospace`（仅技术明细）。不内置字体文件。中文由系统回退 NotoSansCJK 渲染，medium 字重在 CJK 下等价「苹方中黑」观感。

| style 名 | 对应 iOS 语义 | 值 |
|---|---|---|
| `GT.LargeTitle` | LargeTitle | `android:textSize=28sp`、`fontFamily=sans-serif-medium`、`textColor=gt_text_primary`、`letterSpacing=0` |
| `GT.Title` | Headline | `17sp`、`sans-serif-medium`、`gt_text_primary` |
| `GT.Body` | Body | `16sp`、`sans-serif`、`gt_text_primary` |
| `GT.Footnote` | Subhead/Footnote | `13sp`、`sans-serif`、`gt_text_secondary` |
| `GT.Caption` | Caption2 | `11sp`、`sans-serif`、`gt_text_tertiary`、`letterSpacing=0.02` |
| `GT.SectionHeader` | 分组小标题 | `13sp`、`sans-serif-medium`、`gt_text_secondary`、`letterSpacing=0.02` |
| `GT.Mono` | 技术寄存器 | `12sp`、`monospace`、`gt_text_tertiary`、`lineSpacingExtra=4dp`（仅技术折叠区/IMU 行允许用） |

对应 styles.xml 追加（节选，其余同构）：

```xml
<style name="GT.LargeTitle">
    <item name="android:textSize">28sp</item>
    <item name="android:fontFamily">sans-serif-medium</item>
    <item name="android:textColor">@color/gt_text_primary</item>
</style>
<style name="GT.Caption">
    <item name="android:textSize">11sp</item>
    <item name="android:letterSpacing">0.02</item>
    <item name="android:textColor">@color/gt_text_tertiary</item>
</style>
```

### 1.3 间距（8pt 网格，新建 `app/res/values/dimens.xml`）

| token | 值 | 用途 |
|---|---|---|
| `space_screen` | `16dp` | 页面左右/上边距（现状 12dp 统一升 16dp） |
| `space_card_pad` | `16dp` | 卡片内四边内距（现状 10dp） |
| `space_card_gap` | `12dp` | 卡片之间的垂直间距 |
| `space_item_gap` | `8dp` | 卡内元素间距 |
| `space_section` | `24dp` | 分组标题与上一组的间距 |
| `height_row` | `48dp` | 单行触控行最小高（硬性 ≥48dp） |
| `height_list_row` | `64dp` | 媒体库/设置两行列表行高 |
| `height_nav` | `56dp` | 底部导航条高（不变） |

### 1.4 圆角与描边

| token | 值 | 用途 |
|---|---|---|
| `radius_card` | `12dp` | 所有卡片、历史行、列表容器 |
| `radius_button` | `24dp` | 胶囊按钮（配 48dp 高 = 正圆端） |
| `radius_input` | `10dp` | 输入框 |
| 描边宽 | `1dp` | 仅输入框与选中模式卡使用；其余场景靠表面色分层，不加描边 |

### 1.5 触控目标

一切可点元素 `minHeight≥48dp`；底部导航格 56dp；列表/设置行 56–64dp。全部通过按钮/行 style 内 `android:minHeight` 固化，不再逐个布局写。

---

## 2. 资源命名规范（本轮新资源全部按此执行）

| 类型 | 前缀/格式 | 示例 |
|---|---|---|
| 颜色 | `gt_` + 语义 | `gt_text_secondary` |
| 尺寸 | `space_` / `radius_` / `height_` | `space_card_pad` |
| 容器背景 drawable | `bg_` | `bg_card.xml` |
| 按钮 drawable | `btn_` | `btn_primary.xml` |
| 图标 VectorDrawable | `ic_` | `ic_tab_cinema.xml` |
| 列表/行布局 | `item_` | `item_media_row.xml` |
| 样式 | `GT.` 系 | `GT.Button.Primary` |
| 主题 | 沿用 `AppTheme`（改名会牵动 manifest，禁止） | — |

---

## 3. 全局资源定稿（可直接创建的文件全文）

### 3.1 `res/values/colors.xml`（新增）
§1.1 表逐行落成 `<color name="...">值</color>`，13 项，无省略。

### 3.2 `res/values/dimens.xml`（新增）
§1.3/§1.4 表逐项落成 `<dimen name="...">值</dimen>`。

### 3.3 `res/drawable/bg_card.xml`（卡片）
```xml
<ripple xmlns:android="http://schemas.android.com/apk/res/android"
    android:color="#33FFFFFF">
    <item>
        <shape android:shape="rectangle">
            <solid android:color="@color/gt_bg_card"/>
            <corners android:radius="@dimen/radius_card"/>
        </shape>
    </item>
</ripple>
```

### 3.4 `res/drawable/bg_input.xml`（输入框：聚焦变琥珀描边）
```xml
<selector xmlns:android="http://schemas.android.com/apk/res/android">
    <item android:state_focused="true">
        <shape android:shape="rectangle">
            <solid android:color="@color/gt_bg_card"/>
            <corners android:radius="@dimen/radius_input"/>
            <stroke android:width="1dp" android:color="@color/gt_accent"/>
        </shape>
    </item>
    <item>
        <shape android:shape="rectangle">
            <solid android:color="@color/gt_bg_card"/>
            <corners android:radius="@dimen/radius_input"/>
            <stroke android:width="1dp" android:color="@color/gt_divider"/>
        </shape>
    </item>
</selector>
```

### 3.5 按钮体系（三级）

| 级别 | drawable | 样子 | 用在哪 |
|---|---|---|---|
| 主按钮 | `btn_primary.xml` | 胶囊填充 `gt_accent`，文字 `gt_on_accent`（黑），`GT.Button.Primary`（16sp medium） | 每屏最多一个：播放、连接手柄 |
| 次按钮 | `btn_secondary.xml` | 胶囊填充 `gt_bg_card_alt`，文字 `gt_text_primary`，`GT.Button.Secondary`（15sp） | 一般操作：刷新、测试入口、模式选择 |
| 危险按钮 | `btn_danger.xml` | 胶囊填充 `gt_bg_card_alt`，文字 `gt_danger`，`GT.Button.Danger`（15sp） | 破坏性操作（当前仅播放页「退出」可用此级） |
| 幽灵按钮 | 不建文件，`android:background="?android:attr/selectableItemBackground"` | 无底无框，文字 `gt_accent` 15sp | 行内动作：去授权、一键授权、申请 |

`btn_primary.xml` 全文（secondary/danger 同构，仅 solid/textColor 换）：
```xml
<ripple xmlns:android="http://schemas.android.com/apk/res/android"
    android:color="#33000000">
    <item>
        <shape android:shape="rectangle">
            <solid android:color="@color/gt_accent"/>
            <corners android:radius="@dimen/radius_button"/>
        </shape>
    </item>
</ripple>
```

按钮 style 通用项（三个 style 都含）：`android:minHeight=48dp`、`android:paddingStart/End=20dp`、`android:textAllCaps=false`、`android:stateListAnimator=@null`（压掉 framework 凸起阴影——扁平是本轮的关键一刀）。

### 3.6 底部导航 3 枚自绘 tab 图标（P0 定案：图标+文字；IA 升级后 4→3）

**定案理由**：纯文字大写方案对中文无效（中文无大写，`letterSpacing` 拉开的中文反而松散），故采用极简 stroke 风格 VectorDrawable（24dp 视口、`strokeWidth=1.5`、圆头圆角），未选中 `gt_text_tertiary`、选中 `gt_accent`。vector 内画布色写 `#FFFFFF`，颜色统一由 `ImageView.setImageTintList` 注入（tint 是 SRC_IN 叠色，画布任意纯色均可）。
**IA 升级变更**：导航 4→3（第一部分·IA 提案），`ic_tab_pad` **不再需要、不建文件**（手柄 tab 撤销；设备页无图标诉求，vrctrl 是文字按钮）；以下保留 3 枚。

`res/drawable/ic_tab_cinema.xml`（放映三角）：
```xml
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    android:width="24dp" android:height="24dp"
    android:viewportWidth="24" android:viewportHeight="24">
    <path android:pathData="M9.5,6.5 L17.5,12 L9.5,17.5 Z"
        android:strokeColor="#FFFFFF" android:strokeWidth="1.5"
        android:strokeLineCap="round" android:strokeLineJoin="round"
        android:fillColor="#00000000"/>
</vector>
```

`res/drawable/ic_tab_glass.xml`（眼镜：双圆角镜片 + 鼻梁）：
```xml
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    android:width="24dp" android:height="24dp"
    android:viewportWidth="24" android:viewportHeight="24">
    <path android:pathData="M4,10.5 h2.5 a1.5,1.5 0 0 1 1.5,1.5 v2 a1.5,1.5 0 0 1 -1.5,1.5 h-2.5 a1.5,1.5 0 0 1 -1.5,-1.5 v-2 a1.5,1.5 0 0 1 1.5,-1.5 z"
        android:strokeColor="#FFFFFF" android:strokeWidth="1.5" android:strokeLineJoin="round" android:fillColor="#00000000"/>
    <path android:pathData="M17.5,10.5 h2.5 a1.5,1.5 0 0 1 1.5,1.5 v2 a1.5,1.5 0 0 1 -1.5,1.5 h-2.5 a1.5,1.5 0 0 1 -1.5,-1.5 v-2 a1.5,1.5 0 0 1 1.5,-1.5 z"
        android:strokeColor="#FFFFFF" android:strokeWidth="1.5" android:strokeLineJoin="round" android:fillColor="#00000000"/>
    <path android:pathData="M8,12 c1,-1.25 7,-1.25 8,0"
        android:strokeColor="#FFFFFF" android:strokeWidth="1.5" android:strokeLineCap="round" android:fillColor="#00000000"/>
</vector>
```

`res/drawable/ic_tab_set.xml`（设置：三道滑杆，替代高成本的齿轮路径，同样是 iOS 常用设置意象）：
```xml
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    android:width="24dp" android:height="24dp"
    android:viewportWidth="24" android:viewportHeight="24">
    <path android:pathData="M4,7 H20 M4,12 H20 M4,17 H20"
        android:strokeColor="#FFFFFF" android:strokeWidth="1.5" android:strokeLineCap="round" android:fillColor="#00000000"/>
    <path android:pathData="M9,7 m-2,0 a2,2 0 1 1 4,0 a2,2 0 1 1 -4,0 M15,12 m-2,0 a2,2 0 1 1 4,0 a2,2 0 1 1 -4,0 M11,17 m-2,0 a2,2 0 1 1 4,0 a2,2 0 1 1 -4,0"
        android:fillColor="#FFFFFF"/>
</vector>
```

### 3.7 底部导航 cell style（§4.1 引用）

```xml
<style name="GT.TabCell">
    <item name="android:layout_width">0dp</item>
    <item name="android:layout_height">match_parent</item>
    <item name="android:layout_weight">1</item>
    <item name="android:orientation">vertical</item>
    <item name="android:gravity">center</item>
    <item name="android:background">?android:attr/selectableItemBackgroundBorderless</item>
</style>
<style name="GT.TabIcon">
    <item name="android:layout_width">24dp</item>
    <item name="android:layout_height">24dp</item>
</style>
<style name="GT.TabLabel">
    <item name="android:layout_width">wrap_content</item>
    <item name="android:layout_height">wrap_content</item>
    <item name="android:layout_marginTop">2dp</item>
    <item name="android:textSize">10sp</item>
</style>
```

辅助图标：`ic_chevron.xml`（行右箭头，`M9,5 l6,7 l-6,7` stroke 2）——**P0**（DES-03a 诊断中心行依赖，全文见 §9.2）；`ic_play.xml` / `ic_pause.xml`（播放页 P1 圆钮，`M8,5.5 L18.5,12 L8,18.5 Z` 实心 / `M8,5 h3 v14 h-3 z M13,5 h3 v14 h-3 z` 实心）——P1。

---

## 4. 逐界面规范

> 每屏格式：现状问题（实读布局得出）→ 目标 XML 层级 → 消耗 token → 实现落点。id 一律保留，逻辑零改动。

### 4.1 底部导航（3 tab 版——IA 升级定案，见第一部分·IA 提案）

**变更**：手柄 tab 撤销（单按钮内容并入设备 tab），导航 4→3：影院 / 设备 / 设置。`nav_cinema / nav_glass / nav_set` id 保留，`nav_pad` id 删除；`ic_tab_pad` 不再需要（§3.6 同步）。

完整 XML（替换原 4 格导航；id 规则不变：容器持原 id，label / icon 持新 id）：

```xml
<LinearLayout
    android:layout_width="match_parent"
    android:layout_height="@dimen/height_nav"
    android:orientation="vertical">

    <View
        android:layout_width="match_parent"
        android:layout_height="1px"
        android:background="@color/gt_divider"/>

    <LinearLayout
        android:layout_width="match_parent"
        android:layout_height="match_parent"
        android:orientation="horizontal">

        <LinearLayout style="@style/GT.TabCell" android:id="@+id/nav_cinema">
            <ImageView android:id="@+id/nav_icon_cinema"
                style="@style/GT.TabIcon" android:src="@drawable/ic_tab_cinema"/>
            <TextView android:id="@+id/nav_label_cinema"
                style="@style/GT.TabLabel" android:text="影院"/>
        </LinearLayout>

        <LinearLayout style="@style/GT.TabCell" android:id="@+id/nav_glass">
            <ImageView android:id="@+id/nav_icon_glass"
                style="@style/GT.TabIcon" android:src="@drawable/ic_tab_glass"/>
            <TextView android:id="@+id/nav_label_glass"
                style="@style/GT.TabLabel" android:text="设备"/>
        </LinearLayout>

        <LinearLayout style="@style/GT.TabCell" android:id="@+id/nav_set">
            <ImageView android:id="@+id/nav_icon_set"
                style="@style/GT.TabIcon" android:src="@drawable/ic_tab_set"/>
            <TextView android:id="@+id/nav_label_set"
                style="@style/GT.TabLabel" android:text="设置"/>
        </LinearLayout>
    </LinearLayout>
</LinearLayout>
```

（`GT.TabCell / GT.TabIcon / GT.TabLabel` 三个 style 不变，沿用原定稿。）

**代码触碰点（MainActivity.java，IA 版约 30 行）**：
- L47：`private final Button[] mNavs` → `private final TextView[3]`，新增 `private final ImageView[] mNavIcons = new ImageView[3];`
- L227-230：改取 `nav_label_cinema/glass/set` 3 个 TextView + `nav_icon_*` 3 个 ImageView；数组循环上限 4→3
- L231-242：监听器挂 3 个 cell（`findViewById(R.id.nav_cinema)` 等）；原 `nav_pad` 监听块删除
- L268-282（`initTabs`/`switchTab`）：常量改 `NAV_ACTIVE=0xFFFF9D3F` / `NAV_INACTIVE=0xFF8E8E93`，染色循环 4→3：

```java
private static final int NAV_ACTIVE   = 0xFFFF9D3F;   // gt_accent
private static final int NAV_INACTIVE = 0xFF8E8E93;   // gt_text_tertiary

private void tintNav(int active) {
    for (int k = 0; k < mNavs.length; k++) {
        mNavs[k].setTextColor(k == active ? NAV_ACTIVE : NAV_INACTIVE);
        mNavIcons[k].setImageTintList(
                android.content.res.ColorStateList.valueOf(
                        k == active ? NAV_ACTIVE : NAV_INACTIVE));
    }
}
```
`initTabs()` 调 `tintNav(0)`，`switchTab(int i)` 调 `tintNav(i)`，原两处 setTextColor 循环删除。
- ViewFlipper 子页 4→3：原 Tab3 手柄 ScrollView 整体删除（`vrctrl` 节点迁入 Tab2 手柄区，见 §4.4；`switchTab` 无需改索引——删的是末位子页）。

### 4.2 影院 tab（首页，G1；activity_main.xml Tab0 段）

**现状问题**：
1. perm_bar 提示句整句琥珀 12sp——提示被误用品牌色；
2. 搜索框 hint 带 🔍、无容器，Material 下划线输入框观感廉价；
3. `hist_title`「▶ 继续观看」emoji 当 section 标题；`hist_box` 由代码塞入一摞全宽凸起 Button，视觉极重；
4. ListView 固定 300dp、无分隔线、行密度低（`simple_list_item_2` 默认行高疏朗、副行颜色不受控）；
5. 刷新/URL/播放三个凸起 Button 挤一行；`mirror` 按钮 emoji + 全宽凸起。

**目标 XML 层级**（外层 ScrollView→LinearLayout 的 `padding=12dp` → `@dimen/space_screen`）：

```
LinearLayout(vertical, padding=@dimen/space_screen)
├─ perm_bar (保留 id；DES-03 升级为权限卡：容器 background=@drawable/bg_card + padding=@dimen/space_card_pad，二产品化空态见第二部分)
│   ├─ TextView: GT.Footnote，textColor=@color/gt_text_secondary，文案见 §5
│   └─ perm_bar_go: GT.Button.Ghost（borderless + accent 文字）
├─ search (EditText): background=@drawable/bg_input，paddingH=12dp，
│   minHeight=48dp，hint 按 §5（去 🔍），textColorHint=gt_text_tertiary（主题已带）
├─ hist_title: style=GT.SectionHeader，marginTop=@dimen/space_section，text="继续观看"
├─ hist_box (保留 id，行样式见下)
├─ list (ListView 保留 id):
│   android:divider="@color/gt_divider" android:dividerHeight="1px"
│   android:padding="8dp" android:background="@drawable/bg_card"
│   高度 300dp 本轮保留（在 ScrollView 内改 weight 会引入测量风险，属功能行为，不碰）
├─ URL 行 LinearLayout(horizontal, marginTop=@dimen/space_card_gap):
│   ├─ refresh: GT.Button.Secondary（固定宽度 wrap_content 不变）
│   ├─ url (EditText): background=@drawable/bg_input，marginStart=8dp，paddingH=12dp
│   └─ play_url: GT.Button.Primary
└─ mirror: GT.Button.Secondary，全宽，marginTop=@dimen/space_card_gap，文案按 §5
```

**列表行与历史行**：
- P0（零代码）：`simple_list_item_2` 的 text1/text2 颜色由主题 `textColorPrimary/textColorSecondary` 自动接管（白/灰），行高仍由系统控件决定——可接受；历史行保持代码 Button，但 `refreshHistory()`（MainActivity.java L483-513）内补三行：`b.setBackgroundResource(R.drawable.bg_card); b.setPadding(48, 28, 48, 28);`（px，=16dp/12dp 近似，P0 用此快捷）并把 `"▶ " + title` 的 `▶ ` 前缀删掉。
- P1（自定义行）：新增 `res/layout/item_media_row.xml` 与 `item_history_row.xml`，Adapter `getView` 改 inflate 自定义行：行高 `@dimen/height_list_row`、paddingH 16dp、主行 `GT.Body` 单行 ellipsize、副行 `GT.Caption` 单行 ellipsize；历史行两行结构同构，底 `@drawable/bg_card`，行距 8dp。

**Token**：`gt_bg_card` `gt_divider` `gt_text_secondary/tertiary` `radius_card` `space_*`；按钮体系三级。

**实现落点**：`activity_main.xml`（Tab1 段重写）、`styles.xml`、新增 `bg_card/bg_input/btn_primary/btn_secondary` 4 drawable；P1 增 2 个 item 布局 + `MainActivity.java` Adapter 段（L89-114）与 `refreshHistory()` 改造（约 25 行）。

### 4.3 设备 tab（原 Tab2 眼镜，IA 升级更名）——状态卡 + 插入引导卡

**现状问题**：
1. `glass_card`：单 TextView，背景裸色 `#141414` 直角、整卡文字琥珀、monospace、内容是 `✔/✘/🔋` emoji 拼的四行字符串——信息卡被做成了终端输出；
2. `guide_card`：背景裸色 `#1a1a1a` 直角；标题 15sp bold；两个模式按钮是全宽凸起 Material Button 且用 `✔ ` 前缀表达选中；CheckBox 默认样式；提示行用 `alpha=0.55/0.6` 硬压；usb_row 文字琥珀。

**目标（P0，单 TextView 快改）**：
```
glass_card (TextView 保留 id):
    background=@drawable/bg_card, padding=@dimen/space_card_pad,
    style=GT.Body(16sp sans-serif 白), 删 fontFamily="monospace" 与 textColor="#ff9d3f"
guide_card (LinearLayout 保留 id):
    background=@drawable/bg_card, padding=@dimen/space_card_pad, marginTop=@dimen/space_card_gap
    guide_title: style=GT.Title，text="插入引导"
    说明行: style=GT.Footnote，marginTop=4dp，删 alpha
    mode_std / mode_vr: style=GT.Button.Secondary，全宽，marginTop=8dp，minHeight=48dp（保留）
    mode_remember: 主题 colorControlActivated 已染色，textColor 默认 primary，textSize=13sp→GT.Footnote
    提示行: style=GT.Caption（删 alpha=0.55），marginTop=8dp
    usb_row: usb_row_text textColor=@color/gt_warning（这是真正的「警告待办」），GT.Footnote；
             usb_row_go: GT.Button.Ghost
```
配套代码（`MainActivity.java bindGlassCard()` L377-402 / `refreshGuideCard()` L330-337）：状态卡文案按 §5 改写（去 `✔ ✘ 🔋`）；`refreshGuideCard()` 删两处 `"✔ " +` 前缀拼接。

**目标（P1，结构化四行状态卡）**：`glass_card` 由 TextView 改为垂直 LinearLayout（id 保留在容器上，代码 `mGlassCard` 类型 TextView→View 或改绑子 id）：

```
glass_card (LinearLayout vertical, bg_card, pad=16)
├─ 行×4，每行 LinearLayout horizontal height≥32dp gravity=center_vertical:
│   ├─ label TextView (0dp weight=1, GT.Footnote): 眼镜屏 / USB 授权 / 当前模式 / 手柄
│   └─ value TextView (wrap, GT.Body):
│       眼镜屏: 已连接(gt_text_primary)+副行型号/分辨率 GT.Caption / 未检测到眼镜(gt_text_tertiary)
│       USB 授权: 已授权(gt_success) / 未授权(gt_danger) / —(gt_text_tertiary)
│       当前模式: 标准模式 / VR 模式 (gt_text_primary)
│       手柄: 已连接 87%(gt_success) / 未连接(gt_text_tertiary)
```
行与行之间不加分隔线（留白即分组）。代码改 `bindGlassCard()` 为 4 次 `setText`（约 15 行改动）。

**插入引导卡的选中态（P1 定案）**：新增 `res/drawable/btn_mode_active.xml`（胶囊 + `solid=gt_accent_soft` + `stroke=1dp gt_accent`），`refreshGuideCard()` 内按保存模式切换两个按钮的 backgroundResource 与文字色（accent/primary），约 6 行。

**实现落点**：`activity_main.xml` Tab2 段、`MainActivity.java` L330-337 / L377-402、新增 `btn_mode_active.xml`（P1）。

### 4.4 设备 tab（原 Tab2 眼镜）其余内容 + 手柄区 + 技术明细（IA 升级版）

本 tab 结构 = 眼镜状态卡（§4.3）+ 插入引导卡（§4.3，DES-01 壳语义零改动）+ **手柄区（下，自原手柄 tab 并入）** + 技术明细（下）。产品层见第二部分·设备 tab。

- **手柄区**（新增 bg_card 容器 + padding=@dimen/space_card_pad，marginTop=@dimen/space_card_gap）：
  - `vrctrl`：GT.Button.Primary，全宽，minHeight=56dp，text=「连接手柄」（代码 toggle 后「断开手柄」）；本 tab 唯一 amber 填充钮；
  - `pad_state` 状态行（P1，新增 TextView）：GT.Caption，「已连接 · 电量 87%」/「未连接 · 唤醒后自动重连」，VrController onState 回调里 set（约 6 行）。
- `tech_toggle`：GT.Button.Secondary 全宽，文字「技术明细」；代码 L215 一处 `setText(show ? "…▴" : "…▸")` 的箭头字符删除，展开/收起本身即是状态反馈（1 行）。定案：技术明细是**页内折叠区**不是独立页面，**不**移入诊断中心，保留在设备 tab。
- `status`（技术明细正文）：保留 monospace（这是全 App 唯二允许的技术寄存器场景之二），但 textColor `#ff9d3f` → `@color/gt_text_tertiary`，套 `@drawable/bg_card` + padding 16dp，与上方内容形成一张「技术卡」。

### 4.5 原 Tab3 手柄 tab（**已删除**——IA 升级定案，本节作变更记录）

原「手柄」tab（vrctrl / ctltest / ble_scan + 提示行）整体撤销：
- `ctltest` / `ble_scan`：已收纳进诊断与工具中心（§9，DES-03a）；
- `vrctrl`：并入设备 tab 手柄区（§4.4，视觉规格原样保留：GT.Button.Primary、56dp、连接手柄 / 断开手柄）；
- 提示行文案随迁设备 tab 手柄区（GT.Caption）：「手柄唤醒即自动重连；双击触摸板=回正；10 分钟未连接自动停扫。」
- ViewFlipper 子页 4→3（删末位子页，switchTab 索引不变）；`nav_pad` id 与 `ic_tab_pad` 删除。

### 4.6 Tab4 设置（activity_main.xml L301-357）

**现状问题**：4 个凸起 emoji 按钮竖排；折叠区无层级；版本号 alpha=0.5。

**目标（P0，DES-03a 调整后）**：
```
LinearLayout(padding=@dimen/space_screen)
├─ perm: GT.Button.Secondary 全宽，text="授权管理"
├─ diag: GT.Button.Secondary 全宽，marginTop=8dp，text="诊断与工具"   ← 新增 id=diag，跳 DiagnosticsActivity（§9）
└─ 版本行: style=GT.Caption，marginTop=@dimen/space_section，gravity=center，删 alpha
```
调整说明：`standby_preview` 移入诊断中心（§9.2）；`dev_toggle` + `dev_box` + `desk` 按钮整体删除——dev_box 内只装着「巨幕桌面」一个残留入口（DES-03a 删除项），折叠区失去存在理由，连带 `MainActivity` 的 `mDevBox` 字段（L59/L87）与切换监听（L218-224）一并清除。

**目标（P1，iOS 设置列表化）**：`perm` 与 `diag` 两行收进一张卡：行高 56dp、paddingH 16dp、行间 `View` 1px `gt_divider`（左右缩进 16dp）、行右端 `ic_chevron` 16dp `gt_text_tertiary`；行容器持原 id（代码 `findViewById(R.id.perm).setOnClickListener` 无 cast，零代码改动）。注意 `tech_toggle`（设备 tab，保留项）有 `(Button)` cast + setText，若将来列表化需同步改 cast。

### 4.7 PermActivity（activity_perm.xml + PermActivity.java）

**现状问题**：标题「🔐 授权管理」18sp bold；代码动态行（`row()` L116-156）：标题 15sp / 描述 12sp alpha=0.6 / 状态 `✅ ❌` emoji + 绿红裸色 / 凸起「申请」Button；行间无分隔。

**目标**：
- XML：外层 padding 10dp→`@dimen/space_screen`；标题 style=GT.LargeTitle，text=「授权管理」，marginTop 8dp。
- 代码（P0，`PermActivity.java` 两处共约 8 行）：
  - L162：`st.setTextColor(ok ? 0xFF1B8A3A : 0xFFB3261E)` → `ok ? 0xFF30D158 : 0xFFFF453A`（gt_success / gt_danger）；L161 文案去掉 `"✅ "/"❌ "` 前缀，颜色即语义。
  - `row()`：`btn.setBackgroundResource(R.drawable.btn_secondary); btn.setTextColor(0xFFFFFFFF); btn.setAllCaps(false); btn.setMinHeight(96);`（px=48dp）；行分隔：`parent.addView` 后插 1px divider View，或简单方案——`row.setPadding(0,28,0,28)` 不变、给每行 `row.setBackgroundDrawable(null)` 保持扁平，P0 只做色与按钮，P1 行卡化。
- P1：`row()` 改为 inflate `res/layout/item_perm_row.xml`（行高 ≥56dp：标题 GT.Body + 描述 GT.Caption + 右侧状态 GT.Footnote 语义色 + ghost「申请」），代码约 20 行。

### 4.8 播放控制条（activity_glass_play.xml）

**现状问题**：黑底 + 白标题尚可；但 `vrctrl` 琥珀 monospace emoji、两排 8 个凸起 Material 灰按钮、`⏸/◀◀/▶▶` emoji 字符、`info` 半透明琥珀、底部提示 alpha=0.5——控制条是全 App 视觉最重的界面。

**目标（P0）**：
```
根 LinearLayout: padding 12dp→@dimen/space_screen
├─ 顶行: title (GT.Body, 白, marquee 保留) + exit: GT.Button.Danger，text="退出"
├─ vrctrl (TextView 保留 id): style=GT.Footnote；颜色由代码给：已连接 0xFF30D158 / 未连接 0xFF8E8E93
├─ 第一排 5 钮(prev/toggle/next/rotate/stretch): GT.Button.Secondary，minWidth=48dp 保留，
│   marginTop=6dp→8dp；文案按 §5（上一集 / 暂停 / 下一集 / 旋转 / 适应）
├─ 第二排 3 钮(btn3dof/btn3d/btncenter): 同上；动态后缀「:开/:关」改「·开/·关」(见 §5)
├─ 进度行: cur/dur textColor @color/gt_text_tertiary（保留 monospace——时间码是数字，等宽合理），
│   SeekBar 主题 colorControlActivated 自动染琥珀，零改动
├─ info (IMU 行): style=GT.Mono，删 textColor="#88ff9d3f" 与 alpha
└─ 手势提示行: style=GT.Caption，删 alpha=0.5
```
代码触碰：`GlassPlayActivity.java` L78 `0xff9dff9d : 0xffff9d3f` → `0xFF30D158 : 0xFF8E8E93`；L77 `"🎮 手柄已连接 | "` → `"手柄 · "`（状态文案表 §5）；全部动态 `setText`（3DoF/3D/旋转/适应开关态）按 §5 替换字面量。
P1：`toggle` 改 56dp 圆形主钮（`bg: btn_primary` 的圆形变体 `btn_round_primary.xml`，corner=28dp），icon 用 `ic_play/ic_pause` + `setImageResource` 切换（约 10 行）。

---

## 5. 文案语气表

### 5.1 去 emoji 对照表（全部 P0，改 XML 与代码内字面量）

| 位置 | 现文案 | 新文案 |
|---|---|---|
| main:search hint | 🔍 搜索片名(本地过滤) | 搜索片名 |
| main:hist_title | ▶ 继续观看 | 继续观看 |
| main:hist 行（代码） | ▶ {标题}\n看到 12:34 | {标题}\n看到 12:34 |
| main:refresh | 刷新媒体库 | 刷新媒体库（不变，去凸起即可） |
| main:mirror | 📱 手机画面投眼镜(矫正镜像) | 手机投眼镜 |
| main:testcard | 📺 眼镜测试卡(显示文字) | 眼镜测试卡（DES-03a 移入诊断中心 `diag_testcard`） |
| main:imutest | 🧭 IMU 测试(956Hz 头动追踪) | IMU 测试（DES-03a 移入诊断中心 `diag_imu`） |
| main:tech_toggle | 技术状态明细 ▸ / ▴ | 技术明细 |
| main:mode_std | 标准模式 —— 2D 巨幕 · 省电稳定(推荐)（含代码 ✔ 前缀） | 标准模式 · 2D 巨幕（推荐） |
| main:mode_vr | VR 模式 —— 3D 桌面 · 头动追踪（含代码 ✔ 前缀） | VR 模式 · 3D 桌面 |
| main:vrctrl（设备 tab 手柄区） | 🎮 手柄连接(3DoF 按键+姿态) / 🎮 手柄断开 | 连接手柄 / 断开手柄 |
| main:ctltest | 🕹 手柄测试(手机) | 手柄测试（DES-03a 移入诊断中心 `diag_ctltest`） |
| main:ble_scan | 🎮 手柄扫描(GATT 探测) | BLE 扫描（DES-03a 移入诊断中心 `diag_ble`，标题以 §9.2 为准） |
| main:perm | 🔐 授权管理 | 授权管理 |
| main:standby_preview | 🖥 待机页预览(无眼镜自测) | 待机页预览（DES-03a 移入诊断中心 `diag_standby`） |
| main:dev_toggle | 开发者 ▸ / ▴ | **整行删除**（DES-03a：dev_box 仅剩巨幕桌面残留项，折叠区连带删除） |
| main:desk | 🖥️ 巨幕桌面(V2.5 旧版·勿与预览混跑) | **删除**（DES-03a：V2.5 链路，开发组直删） |
| nav（IA 3 tab） | 🎬 影院 / 👓 眼镜 / 🎮 手柄 / ⚙ 设置 | 图标 + 影院 / 设备 / 设置（手柄 tab 撤销，第一部分·IA 提案） |
| mirror:mir_mode/mir_scale（§2.7） | 显示:SBS-B / 远近:100% | SBS · B / 缩放 · 100% |
| 玻璃状态卡（代码） | 眼镜屏 ✔ 已连接 / ✘ 未检测到… / USB…✔/✘ / 手柄…🔋87% | 眼镜屏 · 已连接 / 眼镜屏 · 未检测到 / USB · 已授权 / USB · 未授权 / 手柄 · 已连接 87% / 手柄 · 未连接 |
| tech status（代码） | ✔ 眼镜屏已连接 / ✘ 未检测到眼镜 | 已连接：眼镜屏 / 未检测到眼镜屏（技术区保留符号可，但统一去 ✔✘） |
| perm（代码） | ✅ 已授权 / ❌ 未授权 | 已授权 / 未授权（颜色表语义） |
| perm 标题 | 🔐 授权管理 | 授权管理 |
| play:exit | 退出 | 退出（不变，样式升 Danger 级） |
| play:vrctrl（代码） | 🎮 手柄未启用 / 🎮 手柄已连接 \| … | 手柄未连接 / 手柄 · {状态} |
| play:prev/toggle/next | ◀◀ 上集 / ⏸ / 下集 ▶▶ | 上一集 / 暂停 / 下一集（动态切换：暂停⇄播放） |
| play:rotate/stretch | 旋转0° / 适应 | 旋转 · 0° / 适应（动态同构） |
| play:btn3dof/btn3d | 3DoF:关 / 3D:关 | 3DoF · 关 / 3D · 关（开同构） |
| play:info（代码） | IMU … 格式串 | 保留（技术寄存器，唯一豁免区） |

### 5.2 措辞克制示例（10 条，落 Toast/状态文案，P1 逐条替换代码内字面量）

1. 「眼镜未连接。插入 VR Glass 后自动识别。」（原：✘ 未检测到眼镜(插入 VR Glass)）
2. 「手柄未连接。唤醒手柄后将自动重连。」（原：手柄 ✘ 未连接(唤醒手柄自动重连)）
3. 「正在连接手柄…」
4. 「手柄已连接。」
5. 「需要媒体权限才能读取本地影片。链接播放不受影响。」（原：需要读取视频列表才能扫描本地影片(拒绝仍可用链接播放)）
6. 「已选择标准模式。插入眼镜后将显示 2D 巨幕。」（原 Toast：标准模式:插入眼镜显示 2D 巨幕待机）
7. 「已选择 VR 模式。插入眼镜后启用 3D 桌面与头动追踪。」
8. 「授权完成。再次插入时不再询问。」（原：留意系统弹窗,勾选「默认使用」以后不再问）
9. 「请先填写视频地址。」（原：先输入 URL 或路径）
10. 「媒体库读取失败，可改用链接播放。」（原：媒体库读取失败: {异常串}——异常细节降级进技术明细，不打给用户）

措辞总则：句号结尾；不喊感叹号；不用括号补丁式长句；状态用「· 」连接主语与值；系统异常串不直接上屏。

---

## 6. 实现清单

### 6.1 新增文件（21 个；IA 升级后 ic_tab_pad 移除、新增 3 枚状态点）

| # | 文件 | 分档 |
|---|---|---|
| 1 | `app/res/values/colors.xml` | P0 |
| 2 | `app/res/values/dimens.xml` | P0 |
| 3 | `app/res/drawable/bg_card.xml` | P0 |
| 4 | `app/res/drawable/bg_input.xml` | P0 |
| 5 | `app/res/drawable/btn_primary.xml` | P0 |
| 6 | `app/res/drawable/btn_secondary.xml` | P0 |
| 7 | `app/res/drawable/btn_danger.xml` | P0 |
| 8 | `app/res/drawable/ic_tab_cinema.xml` | P0 |
| 9 | `app/res/drawable/ic_tab_glass.xml` | P0 |
| 10 | `app/res/drawable/ic_tab_set.xml` | P0 |
| 11 | `app/res/drawable/ic_chevron.xml` | **P0（DES-03a 提前：诊断行 chevron 依赖）** |
| 12 | `app/res/layout/activity_diagnostics.xml` | **P0（DES-03a 新增，全文见 §9.2）** |
| 13 | `app/src/com/vrglass/glasstheater/DiagnosticsActivity.java` | **P0（DES-03a 新增，骨架见 §9.5）** |
| 14 | `app/res/drawable/dot_on.xml`（6dp oval solid gt_success） | **P0（IA 环境条）** |
| 15 | `app/res/drawable/dot_warn.xml`（6dp oval solid gt_warning） | **P0（IA 环境条）** |
| 16 | `app/res/drawable/dot_off.xml`（6dp oval solid gt_text_tertiary） | **P0（IA 环境条）** |
| 17 | `app/res/drawable/btn_mode_active.xml` | P1 |
| 18 | `app/res/layout/item_media_row.xml` | P1 |
| 19 | `app/res/layout/item_history_row.xml` | P1 |
| 20 | `app/res/layout/item_perm_row.xml` | P1 |
| 21 | `app/res/drawable/btn_round_primary.xml` + `ic_play.xml` + `ic_pause.xml` | P1 |

> `ic_tab_pad`（原 #10）已随 IA 4→3 移除，不建文件（§3.6）。

### 6.2 修改文件（10 个）

| 文件 | 改动 | 分档 |
|---|---|---|
| `app/res/values/styles.xml` | 主题 10 项 token + 约 19 个 GT.* style（含 Tab*/DiagRow/Chevron/Hairline） | P0 |
| `app/res/layout/activity_main.xml` | **IA 重构**：环境条 + ViewFlipper 4→3（手柄子页撤销、vrctrl 迁入设备 tab 手柄区）+ nav 3 格 + 空态节点（list_empty）+ 权限卡化；4 tab 内容视觉重排 | P0 |
| `app/res/layout/activity_perm.xml` | 标题样式 + padding | P0 |
| `app/res/layout/activity_glass_play.xml` | 控制条按钮/文字样式化 | P0 |
| `app/res/layout/activity_mirror.xml` | §2.7：状态行样式 + 按钮三级化 + 文案 ~10 行 | P0 |
| `app/src/.../MainActivity.java` | **IA**：nav 3 格化/染色 ~30 行；环境条 bindAmbient ~15 行；空态 ~6 行。**DES-03 基础**：hist 行样式+文案 ~6 行；状态卡/引导卡/Toast 文案 ~15 行。**DES-03a**：删 6 个工具入口监听块（L136-140/144-148/154-158/159-163/164-168/174-178）+ `mDevBox` 字段与切换段（L59/L87/L218-224）+ 新增 `diag` 入口监听 3 行 | P0 / P1（状态卡结构化、Adapter 行、模式选中态、pad_state ~45 行） |
| `app/src/.../GlassPlayActivity.java` | L77-78 颜色与文案；动态 setText 字面量 ~10 行 | P0 |
| `app/src/.../PermActivity.java` | L161-162 颜色/emoji、row() 按钮样式 ~8 行 | P0 |
| `app/src/.../ControllerTestActivity.java` | L83/L230 颜色常量对齐语义色（工具页毯式规则） | P1 |
| `app/AndroidManifest.xml` | **仅 +1 行**：`<activity android:name=".DiagnosticsActivity" android:exported="false"/>`（DES-03a）；其余不动 | P0 |

明确不碰：`desk/ViewPanel.java`、`desk/SettingsUi.java`（眼镜端 Canvas，范围外）；**GlassService 协议面（sPlaying/sDeskMode/reconcile）只读不写（第一部分红线）**；manifest 除上述一行注册外不动；全部业务逻辑与监听回调语义。V2.5 删除项（DeskActivity/DeskHomeActivity/DeskKeepService、activity_desk*.xml、manifest 三条旧注册 + `desk` 按钮及其监听）按 PM 定案由开发组直删，不在本表。

### 6.3 工作量

| 分档 | 内容 | 人日 |
|---|---|---|
| P0 基础换肤 | 6 个 values/drawable 批量文件 + 3 布局视觉重排 + 3 个 Activity 色值文案 + 实机回归 | **2.5** |
| P0 IA 产品化 | 环境条 + nav 3 tab/flipper 合并 + 手柄区迁入 + 空态三则 + Mirror 页 + 回归 | **1** |
| P0 DES-03a | DiagnosticsActivity + activity_diagnostics.xml + manifest 注册 + 三 tab 删工具入口/删 dev 折叠区 + 回归 | **0.5** |
| P1 | 3 个 item 行 + 状态卡/设置列表/模式选中态/播放圆钮/pad_state/授权就绪行 + 文案 10 条替换 + 回归 | **2** |
| 合计 | | **6（±0.5）** |

V2.5 删除项由开发组按 PM 定案直删（git tag `desk-alpha1` 兜底），不计入上表。

P0 完成即交付「产品化 + 换肤」双可感知版本：3 tab IA、环境条、空态、配色、字体层级、卡片化、按钮体系、去 emoji、图标导航、诊断收纳全部到位；P1 是列表行密度、状态卡结构与 iOS 设置列表的精修。

---

## 7. 对比度自查表（WCAG 2.1 相对亮度实算，主案全部组合）

底色基准：`gt_bg_base #000000` L=0；`gt_bg_card #1C1C1E` L≈0.0117。公式 (L1+0.05)/(L2+0.05)。

| 前景 | 背景 | 比值 | 要求 | 结论 |
|---|---|---|---|---|
| gt_text_primary #FFFFFF | gt_bg_card #1C1C1E | 17.0 | ≥4.5 正文 | 通过 |
| gt_text_primary #FFFFFF | gt_bg_base #000000 | 21.0 | ≥4.5 | 通过 |
| gt_text_secondary #AEAEB2 | gt_bg_card | 7.7 | ≥4.5 正文/副行 | 通过 |
| gt_text_tertiary #8E8E93 | gt_bg_card | 5.2 | ≥4.5（11sp Caption 亦按正文要求） | 通过 |
| gt_text_tertiary #8E8E93 | gt_bg_base #000000 | 6.4 | ≥3 导航未选中（图形+文字） | 通过 |
| gt_accent #FF9D3F | gt_bg_base | 10.1 | ≥3 选中图标 / ≥4.5 选中文字 | 通过 |
| gt_accent #FF9D3F | gt_bg_card | 8.2 | ≥4.5 ghost 按钮文字 | 通过 |
| gt_on_accent #000000 | gt_accent #FF9D3F | 10.1 | ≥4.5 主按钮文字 | 通过 |
| gt_success #30D158 | gt_bg_card | 8.4 | ≥4.5 状态文字 | 通过 |
| gt_danger #FF453A | gt_bg_card | 5.0 | ≥4.5 状态/危险按钮文字 | 通过 |
| gt_danger #FF453A | gt_bg_base | 6.2 | ≥4.5 | 通过 |
| gt_warning #FFD60A | gt_bg_card | 12.0 | ≥4.5 | 通过 |
| gt_divider #38383A | gt_bg_card | ≈1.9 | 装饰性分隔线，无文字承载 | 豁免（WCAG 对纯装饰无要求） |
| gt_accent_soft #29FF9D3F | gt_bg_card | — | 选中底色，文字为其上层前景色承担对比 | 豁免 |

结论：无任何组合低于线；灰阶三级（17.0 / 7.7 / 5.2）同时保证信息层级可感知。

---

## 8. 施工顺序建议（开发组）

1. `colors.xml` + `dimens.xml` + `styles.xml`（主题与全部 GT.* style）——一次落地，全局即刻提纯；
2. 6 个 P0 基础 drawable + 3 枚 tab 图标 + 3 枚状态点 + `ic_chevron`；
3. **IA 重构**（第一部分定案）：ViewFlipper 4→3（手柄子页撤销、vrctrl 迁入设备 tab）+ nav 3 格 + 环境条 `bindAmbient()`；
4. `activity_main.xml` 三页内容重排（影院含空态三则 / 设备含手柄区 / 设置含诊断入口）+ `MainActivity.java` 文案段；
5. `activity_glass_play.xml` + `GlassPlayActivity.java` 色值文案；
6. `activity_perm.xml` + `PermActivity.java` + `activity_mirror.xml`（§2.7）；
7. 诊断与工具中心（DES-03a，§9）；
8. 实机回归（重点见下方清单）；
9. P1 批次。

回归自查清单：① 3 tab 图标选中态切换；② 插拔眼镜，环境条点/文字即时刷新（dot_on/off/warn 三态）；③ 设备 tab 手柄连接可用、文案正确（连接手柄⇄断开手柄）；④ **DES-01 链路走查**：插眼镜 → 引导卡二选一 → 记住偏好 → 重插自动应用 → 4s 稳定窗语义不变；⑤ 空态三则（无权限卡 / 空库卡 / 无历史整节隐藏）；⑥ EditText 聚焦描边、CheckBox/SeekBar 主题染色；⑦ 全 App grep 无 `#ff9d3f` 之外的裸 hex（colors.xml/drawable 内除外）、无 emoji 字符（`play:info` IMU 行豁免）；⑧ 诊断中心 6 行逐一可达、目标页与 §9.2 表一致；⑨ 三个 tab 与设备 tab grep 无 `nav_pad/testcard/imutest/ctltest/ble_scan/standby_preview/desk/dev_box` 残留 id。

---

# 第四部分 诊断与工具中心 + 旧链路删除（DES-03a 定案，维持不变）

---

## 9. 诊断与工具中心页（DES-03a 补充定案）

> 用户原话：「之前的 demo 页面。如果还要测试使用的可以收到一个入口里面，用不到的可以删了。」
> PM 已定案三条：① V2.5 旧无线桌面链路直删（本节不出规范）；② 6 个工具页收纳为设置 tab 单一入口；③ 眼镜/手柄 tab 删散落入口后只留功能内容。

### 9.0 定案摘要与删除清单（开发组直删，本规范不覆盖）

| 类别 | 内容 |
|---|---|
| 删除（闭环死代码） | `DeskActivity.java`、`DeskHomeActivity.java`、`DeskKeepService.java`、`activity_desk.xml`、`activity_desk_home.xml`、manifest 三条 activity/service 注册、MainActivity 设置页「巨幕桌面」按钮（`desk` id，L342-346）及其监听（L164-168）。git tag `desk-alpha1` 兜底 |
| 收纳入口 | TestCardActivity、ImuTestActivity、ControllerTestActivity、BleScanActivity、DeskPreviewActivity、StandbyPreviewActivity 六页 → 设置 tab 新增「诊断与工具」 |
| 关联去留 | `tech_toggle`/`status` 技术明细折叠区是页内内容不是页面，**保留在设备 tab**（原眼镜 tab，IA 升级更名，§4.4）；MainActivity L258-263 adb `--es open standby/deskpreview` 自测钩子保留不动 |

英文名定案：**Diagnostics**（页面以诊断为主、开发者工具为辅；「Tools」过泛不用）。中文页名：「诊断与工具」。新 Activity 类名 `DiagnosticsActivity`。

### 9.1 页面视觉规范（苹果式分组列表）

三条视觉定案：
1. **无图标**：行 = 标题 + 副行说明 + 右端 chevron。理由（克制原则）：6 枚新 vector 的信息增益为零（文字+说明已可扫读），且与设置页入口行保持同一视觉语言；若日后需要，按 §2 规范补 `ic_` 前缀 vector 即可，结构不变。
2. **分组**：按域分 2 组——「眼镜」（测试卡、IMU、待机页预览、桌面预览）+「手柄」（手柄测试、BLE 扫描），与 3 tab（影院/设备/设置）的域结构同源。组 = `GT.SectionHeader` 小标题 + 8dp + 一张 `bg_card` 圆角卡（卡内行 1px hairline 分隔、缩进 16dp，即 iOS grouped list）。
3. **无返回钮**：沿用系统返回/手势，与全 App 现状一致（所有二级页都无返回钮）；不加 Toolbar。

新增 style（styles.xml 追加）：
```xml
<style name="GT.Hairline">
    <item name="android:layout_width">match_parent</item>
    <item name="android:layout_height">1px</item>
    <item name="android:background">@color/gt_divider</item>
    <item name="android:layout_marginLeft">@dimen/space_card_pad</item>
    <item name="android:layout_marginRight">@dimen/space_card_pad</item>
</style>
<style name="GT.DiagRow">
    <item name="android:layout_width">match_parent</item>
    <item name="android:layout_height">@dimen/height_list_row</item>
    <item name="android:orientation">horizontal</item>
    <item name="android:gravity">center_vertical</item>
    <item name="android:paddingLeft">@dimen/space_card_pad</item>
    <item name="android:paddingRight">@dimen/space_card_pad</item>
    <item name="android:background">?android:attr/selectableItemBackground</item>
</style>
<style name="GT.Chevron">
    <item name="android:layout_width">16dp</item>
    <item name="android:layout_height">16dp</item>
    <item name="android:layout_marginLeft">8dp</item>
    <item name="android:tint">@color/gt_text_tertiary</item>
</style>
```
（`GT.Hairline` 同时供 §4.6 P1 设置列表复用。）

`ic_chevron.xml` 全文（P0）：
```xml
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    android:width="16dp" android:height="16dp"
    android:viewportWidth="24" android:viewportHeight="24">
    <path android:pathData="M9,5 l6,7 l-6,7"
        android:strokeColor="#FFFFFF" android:strokeWidth="2"
        android:strokeLineCap="round" android:strokeLineJoin="round"
        android:fillColor="#00000000"/>
</vector>
```

### 9.2 布局与行内容定稿（`app/res/layout/activity_diagnostics.xml` 全文，新建）

行内容表（6 行定稿，id 新建 `diag_*`）：

| id | 标题（GT.Body） | 副行（GT.Caption） | 目标 Activity | 原入口 |
|---|---|---|---|---|
| `diag_testcard` | 眼镜测试卡 | SBS 几何与色彩验证 | TestCardActivity | 眼镜 tab `testcard`（删） |
| `diag_imu` | IMU 测试 | 头动追踪 · 956Hz | ImuTestActivity | 眼镜 tab `imutest`（删） |
| `diag_standby` | 待机页预览 | 无眼镜自测 · 2D 巨幕 | StandbyPreviewActivity | 设置 tab `standby_preview`（删） |
| `diag_deskprev` | 桌面预览 | 无眼镜自测 · 3D 桌面 | DeskPreviewActivity | 原仅 adb 钩子，本次新增常驻入口 |
| `diag_ctltest` | 手柄测试 | 按键 · 姿态 · 90° 校准 | ControllerTestActivity | 手柄 tab `ctltest`（删） |
| `diag_ble` | BLE 扫描 | GATT 探测 · 开发者 | BleScanActivity | 手柄 tab `ble_scan`（删） |

```xml
<?xml version="1.0" encoding="utf-8"?>
<!-- DES-03a: 诊断与工具中心(§9)。纯静态行,无 adapter;行 id 见 §9.2 表。 -->
<ScrollView xmlns:android="http://schemas.android.com/apk/res/android"
    android:layout_width="match_parent"
    android:layout_height="match_parent"
    android:fillViewport="true">

    <LinearLayout
        android:layout_width="match_parent"
        android:layout_height="wrap_content"
        android:orientation="vertical"
        android:padding="@dimen/space_screen">

        <TextView style="@style/GT.LargeTitle"
            android:layout_width="match_parent"
            android:layout_height="wrap_content"
            android:layout_marginTop="8dp"
            android:text="诊断与工具"/>

        <TextView style="@style/GT.SectionHeader"
            android:layout_width="match_parent"
            android:layout_height="wrap_content"
            android:layout_marginTop="@dimen/space_section"
            android:layout_marginBottom="@dimen/space_item_gap"
            android:text="眼镜"/>

        <LinearLayout
            android:layout_width="match_parent"
            android:layout_height="wrap_content"
            android:orientation="vertical"
            android:background="@drawable/bg_card">

            <LinearLayout style="@style/GT.DiagRow" android:id="@+id/diag_testcard">
                <LinearLayout
                    android:layout_width="0dp" android:layout_height="wrap_content"
                    android:layout_weight="1" android:orientation="vertical">
                    <TextView style="@style/GT.Body"
                        android:layout_width="match_parent" android:layout_height="wrap_content"
                        android:text="眼镜测试卡"/>
                    <TextView style="@style/GT.Caption"
                        android:layout_width="match_parent" android:layout_height="wrap_content"
                        android:layout_marginTop="2dp"
                        android:text="SBS 几何与色彩验证"/>
                </LinearLayout>
                <ImageView style="@style/GT.Chevron" android:src="@drawable/ic_chevron"/>
            </LinearLayout>

            <View style="@style/GT.Hairline"/>

            <LinearLayout style="@style/GT.DiagRow" android:id="@+id/diag_imu">
                <LinearLayout
                    android:layout_width="0dp" android:layout_height="wrap_content"
                    android:layout_weight="1" android:orientation="vertical">
                    <TextView style="@style/GT.Body"
                        android:layout_width="match_parent" android:layout_height="wrap_content"
                        android:text="IMU 测试"/>
                    <TextView style="@style/GT.Caption"
                        android:layout_width="match_parent" android:layout_height="wrap_content"
                        android:layout_marginTop="2dp"
                        android:text="头动追踪 · 956Hz"/>
                </LinearLayout>
                <ImageView style="@style/GT.Chevron" android:src="@drawable/ic_chevron"/>
            </LinearLayout>

            <View style="@style/GT.Hairline"/>

            <LinearLayout style="@style/GT.DiagRow" android:id="@+id/diag_standby">
                <LinearLayout
                    android:layout_width="0dp" android:layout_height="wrap_content"
                    android:layout_weight="1" android:orientation="vertical">
                    <TextView style="@style/GT.Body"
                        android:layout_width="match_parent" android:layout_height="wrap_content"
                        android:text="待机页预览"/>
                    <TextView style="@style/GT.Caption"
                        android:layout_width="match_parent" android:layout_height="wrap_content"
                        android:layout_marginTop="2dp"
                        android:text="无眼镜自测 · 2D 巨幕"/>
                </LinearLayout>
                <ImageView style="@style/GT.Chevron" android:src="@drawable/ic_chevron"/>
            </LinearLayout>

            <View style="@style/GT.Hairline"/>

            <LinearLayout style="@style/GT.DiagRow" android:id="@+id/diag_deskprev">
                <LinearLayout
                    android:layout_width="0dp" android:layout_height="wrap_content"
                    android:layout_weight="1" android:orientation="vertical">
                    <TextView style="@style/GT.Body"
                        android:layout_width="match_parent" android:layout_height="wrap_content"
                        android:text="桌面预览"/>
                    <TextView style="@style/GT.Caption"
                        android:layout_width="match_parent" android:layout_height="wrap_content"
                        android:layout_marginTop="2dp"
                        android:text="无眼镜自测 · 3D 桌面"/>
                </LinearLayout>
                <ImageView style="@style/GT.Chevron" android:src="@drawable/ic_chevron"/>
            </LinearLayout>
        </LinearLayout>

        <TextView style="@style/GT.SectionHeader"
            android:layout_width="match_parent"
            android:layout_height="wrap_content"
            android:layout_marginTop="@dimen/space_section"
            android:layout_marginBottom="@dimen/space_item_gap"
            android:text="手柄"/>

        <LinearLayout
            android:layout_width="match_parent"
            android:layout_height="wrap_content"
            android:orientation="vertical"
            android:background="@drawable/bg_card">

            <LinearLayout style="@style/GT.DiagRow" android:id="@+id/diag_ctltest">
                <LinearLayout
                    android:layout_width="0dp" android:layout_height="wrap_content"
                    android:layout_weight="1" android:orientation="vertical">
                    <TextView style="@style/GT.Body"
                        android:layout_width="match_parent" android:layout_height="wrap_content"
                        android:text="手柄测试"/>
                    <TextView style="@style/GT.Caption"
                        android:layout_width="match_parent" android:layout_height="wrap_content"
                        android:layout_marginTop="2dp"
                        android:text="按键 · 姿态 · 90° 校准"/>
                </LinearLayout>
                <ImageView style="@style/GT.Chevron" android:src="@drawable/ic_chevron"/>
            </LinearLayout>

            <View style="@style/GT.Hairline"/>

            <LinearLayout style="@style/GT.DiagRow" android:id="@+id/diag_ble">
                <LinearLayout
                    android:layout_width="0dp" android:layout_height="wrap_content"
                    android:layout_weight="1" android:orientation="vertical">
                    <TextView style="@style/GT.Body"
                        android:layout_width="match_parent" android:layout_height="wrap_content"
                        android:text="BLE 扫描"/>
                    <TextView style="@style/GT.Caption"
                        android:layout_width="match_parent" android:layout_height="wrap_content"
                        android:layout_marginTop="2dp"
                        android:text="GATT 探测 · 开发者"/>
                </LinearLayout>
                <ImageView style="@style/GT.Chevron" android:src="@drawable/ic_chevron"/>
            </LinearLayout>
        </LinearLayout>
    </LinearLayout>
</ScrollView>
```

### 9.3 设置页调整后层级树（全局导航一图）

```
设置 tab（§4.6，P0 阶段两入口均为 GT.Button.Secondary 全宽；P1 列表化后如下）
├─ 授权管理        → PermActivity
├─ 诊断与工具      → DiagnosticsActivity（新）
└─ 版本行（GT.Caption 居中）

DiagnosticsActivity（新）
├─ 眼镜组：眼镜测试卡 / IMU 测试 / 待机页预览 / 桌面预览
└─ 手柄组：手柄测试 / BLE 扫描
```

### 9.4 「眼镜」「手柄」tab 删入口后的布局简化

**设备 tab（原眼镜 tab，Tab1）删 `testcard`/`imutest` 并入手柄区后**：
```
ScrollView > LinearLayout(vertical, padding=@dimen/space_screen)
├─ glass_card   状态卡（§4.3，P0 单 TextView 版 / P1 四行结构化版）
├─ guide_card   插入引导卡（§4.3，DES-01 壳）
├─ 手柄区       vrctrl 主按钮 +（P1）pad_state 状态行（§4.4）
├─ tech_toggle  「技术明细」折叠开关（GT.Button.Secondary）
└─ status       技术明细正文（GT.Mono + bg_card，默认 gone）
```
删除/并入后设备 tab = 状态 + 决策 + 配件 + 排障四类内容，无测试入口——测试属低频行为，进诊断中心。

**原手柄 tab（Tab3）**：整体撤销（§4.5 变更记录），ViewFlipper 4→3。

**原手柄 tab（Tab3）**：DES-03 IA 升级后整体撤销——`vrctrl` 并入设备 tab 手柄区（§4.4），`ctltest`/`ble_scan` 在诊断中心（上表），ViewFlipper 4→3。详见 §4.5 变更记录。

### 9.5 代码骨架与触碰点

`DiagnosticsActivity.java`（新建，约 25 行，ecj 无 lambda）：
```java
package com.vrglass.glasstheater;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.view.View;

/** DES-03a: 诊断与工具中心——6 个工具页统一入口(§9)。纯静态行,零业务逻辑。 */
public class DiagnosticsActivity extends Activity {
    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        setContentView(R.layout.activity_diagnostics);
        bind(R.id.diag_testcard, TestCardActivity.class);
        bind(R.id.diag_imu,      ImuTestActivity.class);
        bind(R.id.diag_standby,  StandbyPreviewActivity.class);
        bind(R.id.diag_deskprev, DeskPreviewActivity.class);
        bind(R.id.diag_ctltest,  ControllerTestActivity.class);
        bind(R.id.diag_ble,      BleScanActivity.class);
    }
    private void bind(int id, final Class<?> target) {
        findViewById(id).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                startActivity(new Intent(DiagnosticsActivity.this, target));
            }
        });
    }
}
```

其余触碰点（详见 §6.2 表）：
- `AndroidManifest.xml` +1 行：`<activity android:name=".DiagnosticsActivity" android:exported="false"/>`；
- `MainActivity.java`：删 6 个工具入口监听块（`testcard` L154-158、`imutest` L159-163、`ctltest` L144-148、`ble_scan` L136-140、`desk` L164-168、`standby_preview` L174-178）+ `mDevBox` 字段（L59/L87）与切换段（L218-224）+ 设置页新增 `diag` 入口监听 3 行（`startActivity(new Intent(this, DiagnosticsActivity.class))`）。

### 9.6 分档与回归

全部 **P0**（+0.5 人日，已并入 §6.3）。回归项见 §8 清单 ⑥⑦：诊断中心 6 行逐一可达且目标正确；眼镜/手柄/设置三 tab grep 无 `testcard/imutest/ctltest/ble_scan/standby_preview/desk/dev_box` 残留 id。

---

## 10. 下版展望（眼镜端 Canvas，本轮不做）

眼镜端 StandbyView/桌面是另一套画布美学（GL/Canvas 直绘），下版建议与手机端共用同一套语义 token：纯黑底、单一琥珀交互色、灰阶三级文字、去符号化文案；桌面卡片同样收敛为「两级表面色 + 12dp 圆角 + 8pt 网格」，使插上眼镜的瞬间与手机端观感同源。届时 `desk/ViewPanel.java`、`desk/SettingsUi.java` 中现存 3 处硬编码色（0xFF101014 等）并入 `gt_bg_card` 语义。
