# 开发组 DEV-ASSET-CLEAN：逆向资源全量清除 + 素材泄漏通路封堵 20261013

> 编号：DEV-ASSET-CLEAN ｜ 日期：2026-10-13 ｜ 状态：**施工完成，单测/构建/APK 三层实测通过**
> 用户指令（原文）：「之前的逆向资源都去掉吧 **包括开机动画也换掉** 对我们来说没啥意义」
> 上游盘点：`docs/pm/reports/探索组_DEV-ASSET盘点_20261013.md`（本批按其清单施工，未重复盘点）
> **纪律声明**：本批为**单体开发 agent**，只改 `assets_vr/`、`app/src/`（资产相关）、`app/build.sh`、`tools/`、`apk_work/.nomedia`（新增）。未触碰 `xr/`、`docs/00`、`docs/01`、`docs/pm/00_任务看板.md`、`docs/pm/01_工作日志.md`、`VrGlRenderer`、物理测量参数。

---

## 0. 结论速览

| 问 | 答 |
|---|---|
| **APK 素材条目 前→后** | **224 条 → 0 条**（`unzip -l` 实测，APK 内已无任何 `assets/` 条目） |
| **APK 体积 前→后** | **12,851,851 B (12.26 MB) → 260,782 B (0.25 MB)**，−98.0% |
| **单测** | `16 类 / pass=414 / fail=0`（基线 15 类 / 388 / 0 → **新增 1 类 26 例，全绿**） |
| **构建** | ✅ `bash app/build.sh` 成功产出签名 APK（V3 签名校验通过） |
| **`assets_vr/` 文件数 前→后** | **224 → 0**（目录本体保留为空，见 §5.3） |
| **最大风险 / 待决策** | 环境球观感**无法在无眼镜条件下确证**（程序化深空档 vs 原华为展馆档差异大）；`assets_vr/` 空目录 vs 删除目录的二选一策略见 §7-① |

---

## 1. 逐项处置表

> 引用证据口径：`app/src` `app/tests` `mouseapp/src` `xr` `tools` `app/build.sh`（**代码面**）。
> 全部 224 个文件均已入 git（`git ls-files assets_vr | wc -l = 224`），删除**完全可回溯**。

### 1.1 A 组：被代码实际读取的资产（施工重点）

| # | 资源 | 文件数 | 引用证据（施工前） | 动作 | 落地 |
|---|---|---|---|---|---|
| ① | 环境球图 `env/cam20_R_144.png` | 1 | `EnvSphere.java:41` ← `DeskAssets.ENV_SPHERE` | **删除素材 + 程序化替代** | `EnvSphere.loadProgrammatic()` 生成 1024×512 深空渐变+280 星点；素材缝 `loadBitmap(Bitmap)` 保留 |
| ② | 开机动画 `boot_anim/VRbootinganimation_*` | **168** | `BootAnimPlayer.java:40`(列目录)/`:94`(逐帧读) ← `DeskScene.java:397-399` | **删除素材 + 功能整体退役** | 删 `BootAnimPlayer.java`；清 `DeskScene` 全部 `mBoot` 路径（含 `sBootPlayed` 门控） |
| ③ | Gaze 环 `ui/Gaze_1.png` | 1 | `DeskScene.java:577` ← `DeskAssets.GAZE` | **删除素材 + 切自绘兜底** | `DeskScene.loadGaze():579` 直走原 `:578-585` 白圆环（几何/线宽/颜色逐位一致） |
| ④ | 面板底图 `ui/background_1.png` | 1 | 仅死常量 `DeskAssets.PANEL_BG`（零调用；`DeskScene.java:833` 记已退役） | **删除素材 + 删死常量** | `PANEL_BG` 常量随本批删除 |

> ④ 的探索组结论已复核为真：`grep -rn background_1 app/src` 仅命中 2 条**注释** + 1 条死常量定义，无任何调用点。

### 1.2 B 组：随 APK 分发但零代码引用的死重

> **逐个复核零引用（留证）**：对下列每个文件名执行
> `grep -rn -- "<文件名>" app/src app/tests mouseapp/src xr tools app/build.sh`
> 结果**全部为 ZERO（零命中）**，见 §1.4 原始输出。

| # | 资源组 | 文件数 | 动作 | 备注 |
|---|---|---|---|---|
| B1 | 手柄光标 `ui/HVRSetCursor_1.png` | 1 | **删除** + 删死常量 `SET_CURSOR` | 施工前仅命中常量定义行本身 |
| B2 | 回正图标 `ui/res_new_recenter_1.png` | 1 | **删除** + 删死常量 `RECENTER` | 同上 |
| B3 | 音量条 `ui/HVRVolumePattern_1.png` | 1 | **删除** | 零引用 |
| B4 | 手柄配对图 `ui/controller_pairing_1.png` | 1 | **删除** | 零引用 |
| B5 | 媒体库 UI 九宫 `ui/library_*.png` | 9 | **删除** | 9 个全部零引用（媒体库为 `drawLibraryBitmap()` 自绘） |
| B6 | 投屏面板 UV `panel_textures/PhoneTex_98.png` | 1 | **删除** | 零引用（投屏走 `EXTERNAL_OES` 直贴） |
| B7 | Maya 网格 `meshes/*.obj` | **38** | **删除** | 零引用 |
| B8 | 资产包说明 `assets_vr/README.md` | 1 | **删除** | 首行即「提取自 华为VR桌面_10.0.0.374.apk」，原**随 APK 分发** |
| | **B 组小计** | **53** | | 52 素材 + 1 README |

> **B 组与 A 组合计 224 文件**：A 组 171（env 1 + boot 168 + Gaze 1 + background_1 1）+ B 组 53（52 + README）= **224** ✅

### 1.3 C 组：项目外但会露到产品 UI 的逆向素材（**唯一真泄漏通路**）

| 资源 | 文件数 | 处置 | 详见 |
|---|---|---|---|
| `apk_work/rev/apk_extract/res/*.mp4`（`com.huawei.vrhandle` 解包） | 8 | **两道封堵**（`.nomedia` + `DeskMedia` 路径过滤） | §5 |

### 1.4 零引用复核原始证据（可复现）

```
$ for f in $(ls assets_vr/ui | grep -vE '^(Gaze_1|background_1|HVRSetCursor_1|res_new_recenter_1)\.png$'); do
    printf "%-46s -> " "$f"
    r=$(grep -rn -- "$f" app/src app/tests mouseapp/src xr tools app/build.sh 2>/dev/null)
    [ -z "$r" ] && echo "ZERO (代码零引用)" || echo "$r"
  done
HVRVolumePattern_1.png                         -> ZERO (代码零引用)
controller_pairing_1.png                       -> ZERO (代码零引用)
library_back_89.png                            -> ZERO (代码零引用)
library_backnavipanel_background_87.png        -> ZERO (代码零引用)
library_delete_83.png                          -> ZERO (代码零引用)
library_delete_cancel_91.png                   -> ZERO (代码零引用)
library_delete_confirm_80.png                  -> ZERO (代码零引用)
library_next_page_82.png                       -> ZERO (代码零引用)
library_pagenavipanel_background_85.png        -> ZERO (代码零引用)
library_place_top_81.png                       -> ZERO (代码零引用)
library_previous_page_88.png                   -> ZERO (代码零引用)

panel_textures/PhoneTex_98.png                 -> ZERO

$ grep -rn -- "meshes\|\.obj" app/src app/tests mouseapp/src xr tools app/build.sh
（无 assets 相关命中；仅 xr/patch 与 tools/pkgs.txt 的无关同名子串）
```

**删除前绝对路径核对**：删除动作在 `cd /storage/emulated/0/Aicode/Vrglass` 且 `pwd` 断言通过后执行，目标为
`assets_vr/{boot_anim,meshes,panel_textures,env,ui}` 与 `assets_vr/README.md`——均为**目录级**删除，非通配展开，无误删风险。

---

## 2. APK 素材条目前后对照（**本批核心验收证据**）

### 2.1 条目数：224 → 0

```bash
# 施工前（清空前实测）
$ unzip -l app/build/GlassTheater.apk | awk '$4 ~ /^assets\// {print $4}' \
    | sed 's|^assets/||' | awk -F/ '{print $1}' | sort | uniq -c
      1 README.md
    168 boot_anim
      1 env
     38 meshes
      1 panel_textures
     15 ui
$ unzip -l app/build/GlassTheater.apk | awk '$4 ~ /^assets\//' | wc -l
224

# 施工后（本批构建产物实测）
$ unzip -l app/build/GlassTheater.apk | awk '$4 ~ /^assets\//' | wc -l
0
```

### 2.2 逐类点名核验（施工后 APK 内**全为 0**）

| 关键词 | APK 内命中条数 |
|---|---|
| `boot_anim` | **0** |
| `cam20_R` | **0** |
| `Gaze_1` | **0** |
| `meshes` | **0** |
| `panel_textures` / `PhoneTex` | **0** / **0** |
| `README.md` | **0** |
| `library_` | **0** |
| `HVRSetCursor` / `HVRVolumePattern` | **0** / **0** |
| `res_new_recenter` / `background_1` / `controller_pairing` | **0** / **0** / **0** |

### 2.3 体积与结构对照

| 指标 | 施工前 | 施工后 | 变化 |
|---|---|---|---|
| APK 字节 | 12,851,851 B（12.26 MB） | **260,782 B（0.25 MB）** | **−98.0%** |
| APK 内条目总数 | 261（224 assets + 37 资源/dex/签名） | **37** | −224 |
| `assets/` 条目 | 224 | **0** | **−224** |
| 签名 | V3 | **V3（校验通过）** | — |

> **结论**：APK 内**逆向素材条目归零**，比任务书预期（≤169）更进一步——因为环境球与 Gaze 环也一并程序化替代，无需再留任何素材文件。

---

## 3. 代码改动清单（文件:行号）

### 3.1 `app/src/com/vrglass/glasstheater/desk/DeskAssets.java`（重写）

| 改动 | 说明 |
|---|---|
| **删除** `:21 ENV_SPHERE` / `:22 PANEL_BG` / `:23 GAZE` / `:24 SET_CURSOR` / `:25 RECENTER` | 5 个华为资产路径常量全部清零 |
| **删除** `listBootAnim()`（原 `:85-116`） | 随开机动画退役 |
| **保留** `readBitmap` / `readBitmap4444` / `readBitmapScaled` / `exists` | 作为将来接入**自有**位图素材的通用降级缝（缺图返回 null，不抛异常） |

### 3.2 `app/src/com/vrglass/glasstheater/desk/DeskScene.java`

| 行 | 改动 |
|---|---|
| `:31` | 删除 `sBootPlayed`（原「进程级只播一次」门控），替换为退役说明注释 |
| `:124` | 删除 `mBoot` 字段（原 `:123`）；注释说明 |
| `:164-166` | `onButton()` 删除「开机动画期吞按键 + `boot.skip()` + return」前置分支（原 `:163-168`） |
| `:392-397` | `ensureLoaded()` 删除整段 boot 创建（`mBoot = new BootAnimPlayer` / `prepare` / `start` / `mGroupAlpha=0f` / `mAnimPhase=0`）——**含关键修正**，见 §3.6 |
| `:574-587` | `loadGaze()` **内联自绘白圆环**（原 `:576-590` 的「读图→失败兜底」改为「唯一路径」），几何/线宽/颜色与原兜底逐位一致 |
| `:620-623` | `drawEye()` 删除整段「动画期只画动画 / 每帧 update / 结束切 `mGroupAlpha=0f`+`mAnimPhase=2`」（原 `:621-629`） |
| `:659-660` | `setBootRoll()` 保留为**无害接口**（`VrGlRenderer` 三处调用点不动，本批不改渲染器）；注释标明退休后暂无消费者 |
| `:827` | `panelBase()` 注释更新：常量与素材均已清除，本方法为唯一路径 |

### 3.3 `app/src/com/vrglass/glasstheater/desk/EnvSphere.java`（重写生成器）

| 行 | 改动 |
|---|---|
| `:34` | **`UFLIP = 1` → `UFLIP = 0`**（华为图实测校准值作废，见 §4.2） |
| `:61-63` | `load(am)` 改为直通 `loadProgrammatic()`；**形参 `am` 保留不删**（调用点 `DeskScene:392` 零改动，将来接自有全景从此处进） |
| `:66-68` | **新增** `loadProgrammatic()` |
| `:37-39` | **新增** 常量 `TEX_W=1024` / `TEX_H=512` / `STAR_N=280` |
| `:90-94` | **新增** `buildDeepSpaceBitmap()`（薄封装） |
| `:100-129` | **新增** `buildDeepSpacePixels(int[],int,int)`——**纯函数**（不碰 `android.graphics`，可纯 JVM 单测） |
| `:131-136` | **新增** `skyColor(float)`：天顶`#06070C` → 地平`#14161F` → 天底`#000000` 三段渐变 |
| `:138-149` | **新增** `mix(a,b,t)` / `clamp01` |
| 球面几何（`SEG_U/SEG_V/RADIUS`/索引绕序/剥平移/`draw`） | **零改动**（几何与素材无关） |

### 3.4 `app/src/com/vrglass/glasstheater/desk/DeskMedia.java`（泄漏防御）

| 行 | 改动 |
|---|---|
| `:347-384` | **新增** `EXCLUDE_SELECTION`（4 个 `DATA NOT LIKE ?`）/ `EXCLUDE_ARGS`（4 个通配）/ `isExcludedPath(String)`（与 SQL 等价的纯 Java 判定，供单测） |
| `:389` | `query(...)` 原 `selection=null` → `selection=EXCLUDE_SELECTION, selectionArgs=EXCLUDE_ARGS` |
| `:394` | 读取循环加**硬过滤** `&& !isExcludedPath(p)`（与 SQL 双保险） |

### 3.5 `app/build.sh` / `tools/`

| 文件 | 行 | 改动 |
|---|---|---|
| `app/build.sh` | `:32-48` | `-A` 改为条件数组 `AOPT=()`：目录存在才传 `-A`，并打印条目数；附**实测三态证据注释**（见 §5.3） |
| `tools/run_tests.sh` | `:8` / `:44` | 头注登记新测试；注册 `com.vrglass.glasstheater.desk.AssetCleanTest` |
| `app/tests/.../desk/AssetCleanTest.java` | 新增 | 26 例：泄漏过滤 13 例 + 深空生成 13 例 |
| `tools/preview_env_sphere.sh` + `tools/envsphere_preview/.../EnvPreview.java` | 新增 | 开发预览工具（**不入 APK**）：复用产品类纯函数导出贴图 PNG，供无眼镜肉眼确认 |

### 3.6 ⚠️ 本批**顺带修掉的一个潜在缺陷**（用户可见，非本批引入）

**现象（施工前就存在，只是被片头掩盖）**：`DeskScene.ensureLoaded()` 旧码在创建开机动画时置
`mGroupAlpha = 0f; mAnimPhase = 0;`。而把 alpha 恢复为 1 的**淡入相位 `mAnimPhase=2` 只在片头正常播完时被设置**
（旧 `:624`）或**组切换时**被设置（`:277`）。因此：

- 华为 168 帧在包内时 → 片头正常播完 → 走 `:624` 设 `mAnimPhase=2` → 面板渐入，**掩盖**了该赋值；
- **一旦删素材**（片头 `start()` 于 `BootAnimPlayer.java:45` 立即早退）→ `mAnimPhase` **永远停在 0** →
  `stepGroupAnim()` 两个分支都不进 → `mGroupAlpha` **永远 0** → `mLeft.setAlphaMul(0)`（`:656`）→
  **主面板组完全透明**，要等首次**组切换**按键才会点亮。

**处置**：删素材的同时**一并删掉 `mGroupAlpha=0f/mAnimPhase=0` 赋值**（行 `:392-397`），使 `mGroupAlpha` 保持默认 `1f`
→ 进程冷启动直接显示场景。这正是 PM 补充意见要求的「不留悬空引用（编译 + **行为**）」中的**行为**面。

> **诚实边界**：该缺陷为**静态代码推演**所得（本次未实机跑眼镜验证），推演链完整且指向确定（`mAnimPhase` 无其他恢复路径）。
> 处置方向是「删除产生 0 初值的语句」，属**降低风险**而非新增风险——即使我对渲染器的理解有偏差，删除该赋值也不会比保留更差。

---

## 4. 素材替换方案详解（①③ 两项）

### 4.1 Gaze 环 → 切已有自绘兜底（零新增代码）

`DeskScene.java:578-585` 本就内置了「读图失败时的白圆环兜底」（64²、半径 22、线宽 6、纯白描边）。
本批把**兜底提升为唯一路径**，删除读图分支——几何/线宽/颜色与原先**逐位一致**，即「最坏情况的自绘」正是现在常态渲染的图。
调用方 `drawRayAndCursor`（`:753`）与琥珀 hover tint（`:810`）逻辑**未动**。

### 4.2 环境球 → 程序化深空档（DES-06 §6-N2 已规划的路线）

**为什么选程序化生成而不是找素材**：任务书明确「不要凭空捏造美术资源文件；用代码程序化生成是首选」，
且 DES-06 `:163-164` 早已把「深空档」定为**版权对冲出口**（「深空档完全不依赖华为图，是分发前替换的现成出口」）。
故本批落地深空档，**零素材文件、零设计依赖**。

| 项 | 值 |
|---|---|
| 生成方式 | `EnvSphere.buildDeepSpacePixels()` 纯函数（`java.util.Random` **固定种子 `0x5EED`** → 每次逐像素一致，可回归） |
| 尺寸 | 1024×512 等距柱状 2:1（ARGB_8888 = 2 MB；原华为图 2048² = 16 MB，**省 8×**） |
| 渐变 | `v=0` 天顶 `#06070C` → `v=0.5` 地平 `#14161F` → `v=1` 天底 `#000000` |
| 星点 | 280 颗，含 4 邻域晕；亮度权重 `(0.10+0.90·up²)` → **越靠天顶越亮**；3 种色温（白/冷白/暖白） |
| alpha | **全像素 255**。关键：`EnvSphere.draw():105` 执行 `glDisable(GL_BLEND)`，alpha 不参与合成、半透明只会被预乘逻辑变暗——故星点靠 `mix()` **混色变暗**而非半透明（有单测 E8 钉住） |
| 经度接缝 | 星点写入时 x 坐标**环回**（`put()`），全景左右接缝无缝 |

**UFLIP 处置（任务书点名）**：`EnvSphere.UFLIP` 由 `1` **复位为 `0`**。
理由：原值 1 是按华为 cam20_R 实拍全景「实测校准」的镜像补偿；现贴图由 `buildDeepSpacePixels()` 在 **UV 空间直接生成**，
经度 0 → 正前方 `-Z`，与 `build()` 的顶点映射同源，**无需任何镜像**。单测 E2 钉住该值。
若将来换**自有全景照片**出现左右镜像，改回 1 即可（单点开关，不动几何）。

### 4.3 无眼镜条件下的观感证据

本机无眼镜，无法主观验收视口内观感。作为**替代证据**，本批导出贴图本体供肉眼确认（复用产品类原函数，非重写算法）：

```bash
bash tools/preview_env_sphere.sh          # → app/build/env_deepspace_preview.png
✔ 尺寸=1024×512 (2MB ARGB_8888)  星点像素=796  UFLIP=0
```

![程序化深空环境球贴图（等距柱状全景；上=天顶 下=天底）](app/build/env_deepspace_preview.png)

> 图中可见：上部深蓝黑渐变（天顶）→ 下部纯黑（天底）+ 确定性星点，天顶方向星点更密更亮。**这就是线上实际贴到球面的同一张图**。

---

## 5. 素材泄漏通路（C 组）的修法与实测验证

### 5.1 现象复现（PM 的量化结论，本批用设备侧原始数据独立复核确认）

```bash
$ content query --uri content://media/external/video/media --projection _id:_data:duration
Row: 0  _id=37     /storage/emulated/0/DCIM/Screen recordings/Screen_Recording_2026....mp4  duration=4836
Row: 1  _id=49878  /storage/emulated/0/Download/GlassTest.mp4                             duration=90080
Row: 2  _id=50304  /storage/emulated/0/Movies/VR3D_test_SBS.mp4                           duration=0
Row: 3  _id=50309  /storage/emulated/0/Movies/Unicorn_3D_SBS_trailer.mp4                  duration=137515
Row: 4  _id=51155  /storage/emulated/0/Aicode/Vrglass/apk_work/rev/apk_extract/res/09.mp4  duration=1867   ← 逆向
Row: 5  _id=51160  .../apk_work/rev/apk_extract/res/0V.mp4                                duration=1700   ← 逆向
Row: 6  _id=51168  .../apk_work/rev/apk_extract/res/1K.mp4                                duration=3933   ← 逆向
Row: 7  _id=51489  .../apk_work/rev/apk_extract/res/T-.mp4                                duration=5367   ← 逆向
Row: 8  _id=51518  .../apk_work/rev/apk_extract/res/W5.mp4                                duration=6667   ← 逆向
Row: 9  _id=51520  .../apk_work/rev/apk_extract/res/WN.mp4                                duration=1800   ← 逆向
Row:10  _id=51545  .../apk_work/rev/apk_extract/res/Y1.mp4                                duration=NULL   ← 逆向
Row:11  _id=51571  .../apk_work/rev/apk_extract/res/al.mp4                                duration=4000   ← 逆向
Row:12  _id=61802  ...//storage/emulated/0/Aicode/Vrglass_re/monado_study/phonexr/.../elix/index.ts                    duration=NULL   ← 非视频(误索引进视频表)
Row:13  _id=72239  /storage/emulated/0/DCIM/Screen recordings/Screen_Recording_2026....mp4  duration=10440
```

> ✅ **PM 的量化结论完全成立**：8 个 mp4 确实在 MediaStore（Row 4–11），且 `DeskMedia` 施工前
> `selection=null`（`DeskMedia.java:353`）无路径过滤 → **会作为海报/墙候选出现在眼镜媒体墙上**。
> **额外发现**：Row 12 是一个 `.ts` 源文件（`/storage/emulated/0/Aicode/Vrglass_re/monado_study/.../index.ts`）被**误索引进视频表** —— 说明该通路不只泄漏 mp4。

### 5.2 两道处置（按任务书「两道都做」）

**第 ① 道（治本）：`apk_work/.nomedia`**
- 新增文件 `/storage/emulated/0/Aicode/Vrglass/apk_work/.nomedia`（含说明注文）。
- **未删除 8 个 mp4 本体**（遵守「那是分析素材，只加 `.nomedia` 阻断索引」红线）。
- `find . -name .nomedia` → 全仓仅此 1 个（施工前为 0，与探索组「全仓为空」结论一致）。

**第 ② 道（防御同类）：`DeskMedia` 查询加路径过滤**
排除 4 个**分析/构建/逆向产物**目录（不碰任何用户媒体目录）：
`%/apk_work/%`、`%/assets_vr/%`、`%/.search_tmp/%`、`%/dev_distort_shots/%`

### 5.3 实测验证

**过滤断言**（设备侧实跑 SQL，与 Java 判定同源）：

```bash
$ content query --uri content://media/external/video/media --projection _data \
    --where "_data NOT LIKE '%/apk_work/%'"
Row: 0 _id=37     /storage/emulated/0/DCIM/Screen recordings/Screen_Recording_2026....mp4
Row: 1 _id=49878  /storage/emulated/0/Download/GlassTest.mp4
Row: 2 _id=50304  /storage/emulated/0/Movies/VR3D_test_SBS.mp4
Row: 3 _id=50309  /storage/emulated/0/Movies/Unicorn_3D_SBS_trailer.mp4
Row: 4 _id=72239  /storage/emulated/0/DCIM/Screen recordings/Screen_Recording_20261012....mp4
```

> **8 条逆向 mp4 全部消失；4 条用户合法视频（DCIM×2 / Download / Movies）全部保留** —— 与红线「不得把用户合法视频也过滤掉」一致。

**回归钉住**（`AssetCleanTest` F1–F13，纯 JVM）：
- F1–F5：5 类被排除路径命中；
- **F6–F9：DCIM / Download / Movies / Pictures 用户媒体全部保留**（防误杀回归）；
- F10：`Download/my_apk_workshop.mp4` **不**误杀（名字含 `apk_work` 但不是该目录 → 证明按**目录路径**而非子串名匹配）；
- F11–F12：null / 空串安全；
- F13：`EXCLUDE_SELECTION` 的 `?` 占位符数 == `EXCLUDE_ARGS.length` == 4（防参数错位导致防御静默失效）。

**.nomedia 的局限（诚实说明）**：`.nomedia` 只阻止**后续**扫描，**不会**自动清除 MediaStore 里已有的行
（本批实测 `.nomedia` 添加后 `LIKE '%/apk_work/%'` 仍为 9 行）。故本批的**即时效力由第 ② 道（应用侧过滤）承担**——
它不依赖 MediaStore 状态，对已有行同样生效。第 ① 道是治本（阻止未来新增/重扫），两道互补，这也是任务书要求「两道都做」的实质理由。
> 设备侧重扫（`scan_file`）本批未执行：属系统级只读/写面动作，且第 ② 道已独立成立，无必要。

---

## 6. `run_tests.sh` 与 `build.sh` 实跑结果

### 6.1 全量单测（`bash tools/run_tests.sh`）

```
[AttitudeSolverTest] pass=11 fail=0      [DeskRowOfTest]        pass=11 fail=0
[OneEuroTest]        pass=8  fail=0      [DeskDesk3dTest]       pass=32 fail=0
[GyroGripFrameTest]  pass=20 fail=0      [GyroProjectTest]      pass=68 fail=0
[GyroAxisRotTest]    pass=43 fail=0      [GyroIntegrationTest]  pass=35 fail=0
[GazeShaperTest]     pass=18 fail=0      [CmdPadSourceTest]     pass=25 fail=0
[Ffb4FrameParserTest]pass=47 fail=0      [XrEnumGateTest]       pass=18 fail=0
[ImuReaderPlausibleTest] pass=11 fail=0  [AssetCleanTest]       pass=26 fail=0  ← 本批新增
[VirtualPadSourceTest]   pass=20 fail=0
[RayPanelTest]           pass=21 fail=0
✔ 单元测试全部通过
```

| 指标 | 基线（探索组盘点载明） | 本批实测 | 结论 |
|---|---|---|---|
| 测试类数 | 15 | **16** | +1（`AssetCleanTest`） |
| pass | 388 | **414** | +26 |
| fail | 0 | **0** | ✅ 无回归 |
| 退出码 | 0 | **0** | ✅ |

### 6.2 构建（`bash app/build.sh`，工作目录 = 项目根）

```
[1/7] aapt 生成 R.java + 资源表
[2/7] ecj 编译 Java            ← 零编译错误(无悬空引用)
[3/7] d8 转 dex
[4/7] 打包资源
      assets_vr/ 存在, 条目数=0 (0=无资产, 预期)
[5/7] zipalign
[6/7] 签名
✔ 构建完成: /storage/emulated/0/Aicode/Vrglass/app/build/GlassTheater.apk
[7/7] JVM 单元测试(tools/run_tests.sh)
  ✔ [7/7] 单元测试全部通过
```

```
$ apksigner verify --print-certs app/build/GlassTheater.apk
V3.0 Signer: certificate DN: CN=GlassTheater, O=Vrglass, C=CN
V3.0 Signer: certificate SHA-256 digest: 69331111627fb6c225e3e6d7753d57e2bb3afdb2176ac29cd856b0dbee491656
$ aapt dump badging app/build/GlassTheater.apk
package: name='com.vrglass.glasstheater' versionCode='1' versionName='1.0' ... targetSdkVersion:'33'
uses-permission: name='android.permission.READ_MEDIA_VIDEO'   ← 媒体权限与过滤逻辑配套, 未改
```

**结论**：构建 ✅ 成功，签名 ✅ 有效，步骤 7 单测 ✅ 全绿，**零编译错误**（`assets_vr/` 清空未引发任何代码路径编译问题）。

### 6.3 `aapt -A` 空目录行为（任务书点名确认，**实测三态**）

| 输入 | 实测结果 |
|---|---|
| ① `-A` 指向**不存在**的目录 | `ERROR: asset directory '...' does not exist`，**exit=1**（`set -e` 下会**中断构建**） |
| ② `-A` 指向**存在但空**的目录 | **exit=0**，产物正常，0 条 `assets/` 条目 ✅ **本批走此路径** |
| ③ **不传** `-A` | **exit=0**，产物正常 |

> 因此 `build.sh` 的存在性判断是**必需**的（非冗余）：它专门兼容情形 ①。
> 本批**保留 `assets_vr/` 目录本体（清空内容）**，故线上走情形 ②；判断逻辑同时保证「目录被整体删除」时可安全降级到情形 ③。

---

## 7. 诚实边界：已做 / 未做

### 7.1 已做（有实测证据）

| 项 | 证据 |
|---|---|
| 224 个逆向素材文件全量删除（含用户点名的 168 帧开机动画） | `assets_vr` 文件数 224→0；`git status` 225 条删除 |
| 逐文件零引用复核 | §1.4 原始输出（11 ui + PhoneTex + 38 obj + README 全 ZERO） |
| 开机动画**功能整体退役**、无崩溃路径 | 删素材+删 `mBoot` 全路径+`sBootPlayed`；编译通过；片头 `prepare()` 原有「缺帧→`mFrames=null`→`start()` 早退」降级路径已随类删除，无需再走 |
| Gaze 环切自绘 | `loadGaze()` 唯一路径=原兜底白圆环（逐位一致） |
| 环境球程序化替代 + UFLIP 复位 | `buildDeepSpacePixels()`；`UFLIP=0`；贴图 PNG 导出肉眼确认；单测 E1–E12 |
| 泄漏通路两道封堵 | `.nomedia` + `DeskMedia` 过滤；设备侧 SQL 实测 8 条消失 / 用户 4 条保留；单测 F1–F13 |
| APK 素材条目归零 | `unzip -l` 224→0；逐类点名核验全 0 |
| 单测 / 构建 / 签名 | 16 类 414/0；构建 exit=0；V3 签名校验通过 |
| `aapt` 空目录行为 | 三态实测（①exit=1 / ②exit=0 / ③exit=0） |

### 7.2 未做 / 无法确证（**请 PM 知悉**）

| # | 项 | 说明 |
|---|---|---|
| 1 | **环境球观感无法主观验收** | 本机**无眼镜**。我只能导出贴图本体（§4.3 图）并保证「贴到球面的是同一张图、球面几何零改动」。**深空档与原华为展馆档观感差异极大**（照片级室内全景 → 深空），属产品观感决策，需人工戴镜确认。 |
| 2 | **未在设备上安装运行本 APK** | 本批只做「构建 + 静态/单测 + APK 内容核验」，**未实机运行**（未 `adb install`、未跑眼镜）。故「进桌面即见面板」等渲染期行为属**静态推演 + 编译验证**，非实机实证。 |
| 3 | `mGroupAlpha` 缺陷处置未经实机验证 | §3.6 的推演链完整（`mAnimPhase` 无其他恢复路径），但未实机复现。处置方向为「删除产生 0 初值的语句」，只会降低风险。 |
| 4 | MediaStore 已有行未清除 | `.nomedia` 不回溯清库（§5.3）；即时效力由应用侧过滤承担。设备侧重扫本批未执行。 |
| 5 | `env_deepspace_preview.png` 属**构建产物级**附件 | 落在 `app/build/`（已 gitignore），**不入仓**；复现命令见 §4.3。 |
| 6 | 未动 `VrGlRenderer` 的三处 `setBootRoll` 调用 | 遵守红线（不改渲染器）。`setBootRoll` 保留为无害接口；`mBootRoll` 现为「只写不读」字段（编译无警告因 `-nowarn`）。是否清理属 P1 代码整洁项。 |

---

## 8. 待 PM 决策清单

| # | 事项 | 我的建议 | 理由 |
|---|---|---|---|
| ① | **`assets_vr/` 空目录：保留目录本体 vs 整体删除** | **保留空目录**（本批已如此） | ① 保留可让 `build.sh` 走「存在但空」路径（aapt exit=0），行为最可预期；② 目录是将来接**自有**素材（环境球全景/boot 片头）的既定落点，删了还要重建；③ `-A` 存在性判断已同时兼容两种状态，改删也不会坏。**但若 PM 认为「空目录会让人误以为该目录仍有资产」，可改删——一行 `rmdir` 即可，`build.sh` 已兼容。** |
| ② | **开机动画：彻底退出 vs 换自有片头** | 建议**先按「无片头」交付**，把「自有片头」登记进 DES-06b(P1) | 用户原话是「开机动画也换掉」「没啥意义」。本批已按 PM 补充意见「没有自有素材就让它自然跳过」。真要新片头需动效美术，非本批范围。**用户可见变化已明确：进程冷启动不再有片头，进桌面即见面板。** |
| ③ | **环境球深空档是否定稿** | 建议**先看 §4.3 贴图**再定；若要更「展馆」的观感需设计出稿 | 深空档是 DES-06 §6-N2 已定的版权对冲出口，本批落地了它。观感属审美决策（DES-06 `:242` 已列「深空档星点密度/亮度审美定稿」为待办）。参数集中在 `EnvSphere:37-43`，调整成本极低。 |
| ④ | **8 个 vrhandle mp4（`apk_work/rev/apk_extract/res/`）是否彻底删除** | 建议**保留**（本批只加 `.nomedia`） | 遵守红线「不删分析素材」。若 PM 判定逆向分析价值已耗尽，可另行删除（`apk_work/` 已 gitignore、不随 APK 分发，删除对产品零影响）。 |
| ⑤ | **Row 12 的 `.ts` 误索引进视频表** | 建议由 PM 登记为新发现，不单独派工 | 本批第 ② 道过滤已顺带覆盖（`/apk_work/` 下所有路径一律排除），无需额外动作。但它提示「MediaStore 误索引」是更广的问题，值得后续单独观察。 |
| ⑥ | **`mBootRoll` 只写不读字段是否清理** | 建议**留到 P1 与 `VrGlRenderer` 调用点一起清** | 单独清需改渲染器（本批红线禁止），ROI 低。 |
| ⑦ | **探索组盘点报告 §5-①/② 的遗留疑问**（`line_render` 实物缺失、`HVRSetCursor`/`res_new_recenter` 是否为 P1 预留） | 本批已按「零引用即删」处理 | 这两个文件确为零引用（仅常量定义行），已随素材清除；`DeskAssets` 中对应常量一并删除。**若 PM 原本有 P1 复用计划，请告知——可从 git 恢复（`git checkout HEAD -- assets_vr/ui/...`）。** |

---

## 9. 附：本批核查命令（可复现）

```bash
cd /storage/emulated/0/Aicode/Vrglass

# 1) assets_vr 现状(应为 0 文件)
find assets_vr -type f | wc -l

# 2) APK 内 assets 条目(应为 0)
unzip -l app/build/GlassTheater.apk | awk '$4 ~ /^assets\//' | wc -l

# 3) 逐个点名核验逆向素材已不在 APK
for p in boot_anim meshes panel_textures README.md cam20_R Gaze_1 library_ PhoneTex; do
  echo "$p -> $(unzip -l app/build/GlassTheater.apk | grep -c -- "$p")"
done

# 4) 全仓无残留引用(应只剩注释)
grep -rn "BootAnimPlayer\|listBootAnim\|sBootPlayed\|DeskAssets\.GAZE\|DeskAssets\.ENV_SPHERE\|PANEL_BG\|SET_CURSOR\|RECENTER" \
  app/src app/tests mouseapp/src xr tools app/build.sh

# 5) 单测 / 构建
bash tools/run_tests.sh
bash app/build.sh

# 6) 泄漏通路:设备侧核实
content query --uri content://media/external/video/media --projection _id:_data:duration
content query --uri content://media/external/video/media --projection _data --where "_data NOT LIKE '%/apk_work/%'"

# 7) 环境球贴图预览
bash tools/preview_env_sphere.sh
```

---

*开发组 DEV-ASSET-CLEAN 完 ｜ 2026-10-13 ｜ 关联：`docs/pm/reports/探索组_DEV-ASSET盘点_20261013.md` · `DES-06_3D桌面重设计提案.md` §6-N2/§3.2 · `assets_vr/README.md`(已删) · 看板 DEV-ASSET 卡*
