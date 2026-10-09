# 开发组 DEV-POLISH 交付报告（2026-10-09）

批次：DEV-POLISH 抛光批（3 项小抛光）・基线 HEAD `d0914a4`・APK `app/build/GlassTheater.apk` 已装机验证

---

## 一、任务 1：媒体库按 MIME 过滤 —— ✅ 完成

### 修法（路线 B：扩展名白名单二次过滤；白名单不含 ts）

**落点**：`MainActivity.loadVideos()`（手机端片库）与 `GlassService.scanLocalVideos()`（2D 桌面媒体卡）两处查询的读取循环内，逐条 `isVideoPath(p)` 过滤。两处本就各自持同款 MediaStore 查询（代码库现状），对称各加一份 `private static final String[] VIDEO_EXTS` + `private static boolean isVideoPath()`（约 10 行/处，无新 API 面）。白名单：`mp4/m4v/mkv/webm/avi/mov/mpg/mpeg/3gp/3gpp/wmv/flv` 共 12 项。

**路线理由（为何不选路线 A 查询侧 MIME 约束）**：
1. **路线 A 对本案无效**：`index.ts` 被 MediaScanner 以 `video/mp2ts` 收进 video 表（Android MIME 表 `.ts → video/mp2ts`），即冒犯样本**本身就带 video/\* MIME**——查询侧加 `video/*` 约束恰好放行它。本机实证：`content query` 原始 video 表第 12 行即 `/storage/emulated/0/Aicode/Vrglass/apk_work/monado_study/phonexr/supabase/functions/elix/index.ts`（与用户投诉同款案例）。
2. **白名单不含 ts**：任务书括号示例含「ts」，但含 ts 则 `index.ts` 案例原样保留、用户投诉不解决——用户实测案例优先。代价见「遗留 2」。
3. **排序不变**：过滤为循环内 `continue`，`DATE_ADDED DESC` 原样，最近优先倒序不动。

### 自测证据（本机 748x720 屏，display 1）

| # | 项 | 结果 |
|---|---|---|
| T1-1 | 原始 video 表含 index.ts（`content query`） | ✓ 存在（第 12 行），对照基线 |
| T1-2 | App 片库搜「index」 | ✓ 空态卡「媒体库为空」出现（`polish_search3.png`）→ index.ts 已被滤除 |
| T1-3 | 片库列表内容 | ✓ 全部 .mp4（`polish_rows.png`），无 .ts/.其它 |
| T1-4 | 排序 | ✓ DATE_ADDED DESC 原样（代码未动排序子句） |
| T1-5 | 2D 桌面同链 | ✓ StandbyPreview 媒体卡显示的片源即过滤后列表（`polish_standby2.png`） |

### 遗留
1. 真实 MPEG-TS 视频从此不入片库（若用户有 .ts 片源，需把「内容嗅探」级判别做进下批再放行 ts，本批不做避免 index.ts 回归）。
2. 「继续观看」里仍有 index.ts **旧播放记录**——那是 PlayHistory 用户数据非扫库结果，不在本批范围；建议下批在播放入口也挂白名单校验。

---

## 二、任务 2：软关闭自动点亮（重插=新会话自动清 soft-off）—— ✅ 完成（镜下实测留 1 项）

### 修法

**语义**：拔线时 `mDetach → stopSelf()` 销毁服务、重插由 `UsbAttachReceiver → GlassService.start()` 拉起**全新实例**——故「本服务实例首次发现眼镜屏」即「新插入会话」的插入链路首次发现点。

**落点**（均在 GlassService，只增分支）：
- 新增私有实例字段 `mGlassSeen`（在场边沿检测；随服务实例重建，天然标记新会话）；
- `mReconcile` 内、`wantIdle` 计算**之前**插入一个 if 块：`glass != null && !mGlassSeen && ModePrefs.screenOff()` → `setScreenOff(false)` + 日志；随后 `mGlassSeen = glass != null`。
- 清除后**同一 tick** `wantIdle` 读到新值 → 点亮走既有 `reconcile → showIdle` 原路径。

**§9.7 敏感区自查**：仅复位既有 FIX-01③ 标志位；reconcile 周期（1s）/4s 稳定窗/showIdle 时序**零改动**；改动处已加 §9.7 注释。**ModePrefs 消费者未实施**（重插只清 screenOff，不读 mode/remember、不写 sDeskMode——自动进 VR 仍留待 §9.7 闸门）。

### 自测证据（无眼镜场景）

| # | 项 | 结果 |
|---|---|---|
| T2-1 | 设备页「关闭眼镜画面」置位 | ✓ 按钮变「重新点亮眼镜画面」+ logcat `眼镜画面: 已软关闭` |
| T2-2 | 软关闭跨服务重建持久（现状语义保持） | ✓ force-stop 冷启后按钮仍「重新点亮」——**无眼镜不误清**（`glass != null` 边沿条件挡住）|
| T2-3 | 「重新点亮」恢复 | ✓ logcat `screenon → 重新点亮 mode=2D 待机` |
| T2-4 | 重插自动清除 | 代码路径就绪（边沿+标志复位）；**真实重插需眼镜实机**，见「遗留 1」 |

### 遗留
1. **镜下实测项**：插眼镜→软关闭→拔线→重插，验证自动出待机页 + logcat `重插眼镜(新会话): 自动清除软关闭态`。逻辑路径已由 T2-1/2/3 与代码走查覆盖，实机一条待验。
2. 语义边界（明示取舍）：服务进程在**眼镜保持插入**时被系统杀死重建的场景，重建后首次发现眼镜屏同样会清标志（= 屏幕自己亮回）。因「服务会话≈插入会话」是该服务既有生命周期模型（拔线即 stopSelf），此偏差仅出现在异常重建场景，接受并记录。

---

## 三、任务 3：UIR 遗留 P1（第七节偏差 #3）—— ✅ 3/5 子项完成

任务范围点名的 3 项全做；偏差 #3 另含 2 项（授权页「全部就绪」行 / 设置页 iOS 列表化）不在本批范围，未做。按 UIR 报告**原文**「状态卡四行结构化（保持 §4.3 P0 单 TextView 定稿）」执行（DES-03 §4.3 P1 规格=四行 label/value 双列）——任务书中「四行改两行」为猜测，**未采纳**，以报告原文为准。

### 3a. 状态卡四行结构化 —— ✅
- `activity_main.xml`：`glass_card` TextView → 垂直 LinearLayout（id 保留容器），4 行水平 label（`GT.Footnote`，weight=1）+ value（`GT.Body`），行高 ≥32dp；眼镜屏行下加副行 `glass_val_sub`（型号/分辨率/刷新率，`GT.Caption`）。
- `MainActivity.bindGlassCard()`：四行拼接改 4 组 value `setText`+语义色（连接=primary/授权=success|danger/未接=tertiary），约 15 行改动，数据源仍全是既有只读查询（findGlassDisplay/isUsbGranted/hasImuDevice/currentMode/VrController），零新事件源。
- **证据**：设备 tab dump：`眼镜屏→未检测到眼镜 / USB 授权→— / 当前模式→标准(2D 待机) / 手柄→未连接`，四组渲染正确。

### 3b. 三个 item 行样式 —— ✅
- 新增 `item_media_row.xml`（64dp 行高、paddingH 16dp、主行 GT.Body 单行 ellipsize + 副行 GT.Caption 单行 ellipsize）：片库 Adapter 构造参改 `R.layout.item_media_row`，`getView` 绑 `media_title/media_sub`。
- 新增 `item_history_row.xml`（两行同构 + 底 bg_card，行距 8dp 仍由代码 LayoutParams）：`refreshHistory()` 由 Button 快捷改 inflate 两行卡。
- 新增 `item_perm_row.xml`（行高 ≥56dp：标题 GT.Body + 描述 GT.Caption + 状态 GT.Footnote + ghost「申请」）：`PermActivity.row()` 改 inflate，状态/按钮注册进既有 `mStatus/mBtn` 映射，`set()` 语义色链路零改动。
- **证据**：片库行（白标题+灰路径+分割线，`polish_rows.png`）、历史行（两行卡，`polish_cinema.png`）、授权行（已授权绿/眼镜未插入红、ghost 申请钮按 canRequest 正确隐藏，`polish_perm.png`）三处实机渲染正确。

### 3c. 播放页圆形主钮 —— ✅
- 新增 `btn_round_primary.xml`（oval gt_accent 填充+黑 ripple）、`ic_play.xml`/`ic_pause.xml`（24dp 矢量，色=gt_on_accent）。
- `activity_glass_play.xml`：toggle 由 Secondary 文字钮改 56dp ImageButton（圆底+图标）。
- `GlassPlayActivity`：`mToggle` 类型 Button→ImageButton；3 处 `setText("播放"/"暂停")` 收敛为 `setToggleIcon(boolean)`（`setImageResource` + `contentDescription` 同步）；手势/手柄/Home 键触发的 `toggle()` 链路零改动。
- **证据**：播放页琥珀 56dp 圆钮（`polish_play.png` 播放中=双竖条 ic_pause）→ 点按后变实心三角 ic_play（`polish_play2.png`），二态切换正确。

### 未做（不在本批 3 项范围）
- 授权页「全部就绪」行、设置页 iOS 列表化（偏差 #3 其余 2 子项）。
- 偏差 #2（pad_state 刷新时机在 bindGlassCard 只读路径）维持原状——守「既有业务监听回调零改动」红线，优先级高于 P1 建议（UIR 原报告同理由）。

---

## 四、交付门槛核验

| 门槛 | 结果 |
|---|---|
| build.sh 六步（aapt→ecj→d8→打包→zipalign→签名） | ✓ 全过（`✔ 构建完成`） |
| 装机 | ✓ `Success`（127.0.0.1:5555） |
| 冒烟：MainActivity 三 tab | ✓ 影院/设备/设置切换正常（截图×4） |
| 冒烟：媒体库只剩视频文件 | ✓ T1-2/T1-3 |
| 冒烟：设备页关闭按钮仍在 | ✓ 「关闭眼镜画面」钮在位（`polish_device.png`）+ 全链语义验证（T2） |
| StandbyPreview 一跑 | ✓ SBS 双目待机页正常出画（时钟/日期/媒体卡） |
| FATAL | ✓ logcat `FATAL EXCEPTION`=0，crash buffer vrglass 记录=0 |
| force-stop 交还 | ✓ 进程已杀（ps 0 残留） |
| 红线自查 | GlassService 只增分支（1 if + 私有字段/常量/helper）✓；禁 lambda（全匿名类）✓；禁三方库 ✓；无新 public static 可变字段（新增 static 全部 private final 只读数组）✓；VrGlRenderer/desk 包零触碰（git status 无）✓；ModePrefs 插入消费者未实施 ✓ |

**改动清单**（6 改 6 增）：`GlassService.java`、`MainActivity.java`、`GlassPlayActivity.java`、`PermActivity.java`、`activity_main.xml`、`activity_glass_play.xml`；新增 `item_media_row.xml`、`item_history_row.xml`、`item_perm_row.xml`、`btn_round_primary.xml`、`ic_play.xml`、`ic_pause.xml`。验证截图存 `apk_work/polish_*.png`（工作区，不入库）。

**环境交代**：测试机为折叠屏 SM-F7310。**内外屏实测拓扑**（本批踩中 VD1 教训后确认）：CLOSED 折叠态下，外屏=port 132/DisplayManager id 1/748×720/state ON（**App 与全部 UI 自动化实际发生地**），内屏=port 131/DisplayManager id 0/1080×2640/state OFF（黑屏，input 默认路由至此=「点了没反应」假象）。**两套 id 体系勿混**：`input -d N` 用 DisplayManager id（本批全部 `-d 1`）；`screencap -d` 用 SurfaceFlinger `--display-id` 列出的 HWC 大数 id；`uiautomator dump` 对 ScrollView 内 ListView 子项不可靠，以截图目验为准。本批全程未强制 device_state（未用 `state 3`），测毕防御性 `state reset`（无覆盖=零操作），committed state=0 CLOSED 物理铰链控制，符合 VD2 测试纪律；force-stop 后进程 0 残留、crash buffer 0 记录；本机无眼镜，任务 2 镜下重插实测 1 项留实机清单。
