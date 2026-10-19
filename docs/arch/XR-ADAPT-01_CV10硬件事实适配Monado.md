# XR-ADAPT-01 CV10 硬件事实 → Monado 适配方案（可直接执行）

> 日期：2026-10-19 · 仓库：`faraway96/glasstheater-xr`（本地 `Aicode/glasstheater-xr-ci`，HEAD `ca12293`）
> 目标：先用**已验证的硬件事实**把 Monado 的 `cv10_hmd.c` 校准到与壳侧一致，然后跑起来看效果
> 原则：**只改数值，不改算法**。畸变模型（cardboard → Cv10）是下一阶段，不混在本批

---

## 0. 前置：仓库状态核对（⚠️ 必须先做）

| 项 | 状态 |
|---|---|
| CI 仓 HEAD | `ca12293`（run#24 编译修复，绿） |
| 主仓 `xr/patch/` | **落后**：缺 `p3e`，`p1a`/`p3b` 与 CI 仓不同 |
| 结论 | **所有改动只在 CI 仓 `glasstheater-xr-ci` 做**；主仓 patch 是只读历史 |

**patch 校验和实测**：

```
p1a: 主仓 e90c9aae ≠ CI 4729b1b0   ← 不同
p2 : 一致
p3a: 一致
p3b: 主仓 fbd26fe6 ≠ CI 49044d7f   ← 不同
p3c: 一致
p3d: 一致
p3e: 主仓缺失
```

---

## 1. 硬件事实对照表（本次适配的全部内容）

### 1.1 已确认一致（不用动）

| 硬件事实 | 值 | 两侧状态 |
|---|---|---|
| 面板物理分辨率 | 3200×1600 | ✅ 一致 |
| 每眼分辨率 | 1600×1600 正方 | ✅ 一致 |
| 刷新率 | 90Hz | ✅ 一致（`nominal_frame_interval_ns = 1/90`） |
| IPD / 眼间距 | 63mm（内部 118.8mm 眼中心距） | ✅ 一致（`inter_lens=0.063`） |
| 面板反向 90° 安装 | 左 +90° / 右 −90° | ✅ 有 `CV10_EYE_ROT` 旋钮（默认 0=关，见 §3） |
| 畸变 4 系数 | 0.9857, 0.3807, −0.5079, 0.5304 | ⚠️ **未用**（用了 cardboard 0.441/0.156） |

### 1.2 ★ 必须修正：单眼半视场角（**本批唯一确定的错**）

| | 壳侧（权威） | Monado 现值 | 差异 |
|---|---|---|---|
| 单眼半视场 | **23.75°** | 27.5° | **+3.75°** |
| tan(half) | **0.4400** | 0.5206 | **+18.3%** |
| 全视场 | 47.5° | 55.0° | +7.5° |

**证据等级差异（这是关键）**：

- 壳侧 `23.75°` = **实抓 `projM[0]==projM[5]==2.272673` 反解** → `2·atan(1/2.272673)=47.49999°`
  证据：`VrGlRenderer.java:66`、`docs/眼镜硬件既定事实` §1.6。**零自由参数。**
- Monado `27.5°` = **猜的**。p3b patch 自己的注释原文：

  > `//! ...the geometry-implied per-eye half-angle is atan(0.4488) ~ 24.2 deg and the`
  > `//! public spec is 50-60 deg whole-FOV, so 27.5 deg (55 deg whole) is the tuned default.`

  **它自己算出来是 24.2°，然后按"公开规格 50-60°"取了个中间值 27.5°。**

**后果**：Monado 认为的视野比壳侧宽 18.3% → **同样内容在 XR 里会显得小 15.5%**。

**修法**：`CV10_DEF_ANGLE_DEG` 27.5 → **23.75**
（若要更精确，用 `2*atan(1/2.272673)/2 = 23.7499989°`，即 `24.2°` 那个 atan(0.4488) 也可以，
但 `0.4488` 与实抓 `0.4400` 差 2%，**以实抓为准**。）

### 1.3 面板米制：语义钉死后是自洽的（**不用改**）

之前怀疑 `w_meters=0.0754` 与壳侧 `0.0659` 矛盾，**核实后是误解**：

`Cv10Distortion.java:55-63` 语义已钉死：

| 常量 | 语义 | 值 |
|---|---|---|
| `P[0x04]` = `SCREEN_EYE_OFFSET_M` | **屏幕中心 → 单眼中心的横向偏移** | 0.0659 m |
| `P[0x0C]` = `EYE_SEPARATION_M` | **两眼中心间距** | 0.1188 m |
| 派生 | 半眼距 `= 0.5×0.1188 = 0.0594` = `Cv10GridUv.P34` ✅ | 0.0594 m |

**`0.0659` 不是面板宽度**，所以它与 `w_meters=0.0754` 不冲突。
面板单眼米宽 `0.0754/2 = 0.0377`，与 `h_meters=0.0377` **正好构成正方**——自洽。

> ⚠️ 但 `w_meters/h_meters` 的**绝对值**仍是估算（"2.1 寸对角"推算）。
> 它影响的是 cardboard 模型的米制尺度，**不影响 FOV**（FOV 由 `angle` 独立给出）。
> 本批不动，等 §1.5 的 Cv10 模型移植时再定。

### 1.4 畸变系数：cardboard vs CV10（**本批不动，但要标记**）

| | cardboard（现用） | CV10（壳侧权威） |
|---|---|---|
| 系数 | `{0.441, 0.156, 0, 0, 0}` | `{0.9857, 0.3807, -0.5079, 0.5304}` |
| 形式 | 纯径向，屏幕中心 | 每眼独立中心 + 径向 + 归一 |
| 色散 | **无** | R/G/B 三通道 |

**cardboard 表达不了 CV10**（缺逐眼中心偏移 + 逐通道色散），调系数无用。
**本批不改**，见 §4 的阶段规划。

### 1.5 其他旋钮（保持现状，镜下 A/B 用）

| 旋钮 | 现值 | 说明 |
|---|---|---|
| `cfg_inter_lens_meters` | 0.063 | 与壳侧 63mm 一致 ✅ |
| `cfg_screen_to_lens_meters` | 0.042 | **P2 手机预览遗留**，无 CV10 实测 |
| `cfg_tray_to_lens_meters` | 0.035 | 同上 |
| `cfg_vertical_alignment` | CENTER | 已从 BOTTOM 改为 CENTER |
| `cfg_eye_rot` | 0 | ⚠️ **默认关** = 无 ±90° 补偿，见 §3 |

---

## 2. 本批改动清单（最小、可回滚）

**只动一个常量**：

```c
// xr/patch/monado-glasstheater-p3b.patch
-#define CV10_DEF_ANGLE_DEG 27.5f
+//! 单眼半视场 = 壳侧实抓 projM[0]=projM[5]=2.272673 反解 2*atan(1/2.272673)=47.5°
+//! → half = 23.75°（tan=0.4400）。原 27.5° 是"按公开规格 50-60° 取中值"的猜测，
+//! 会使 XR 视野比壳侧宽 18.3%，内容显小 15.5%。证据：docs/眼镜硬件既定事实 §1.6。
+#define CV10_DEF_ANGLE_DEG 23.75f
```

**为什么只改这一个**：
- 其余项要么已一致（分辨率/90Hz/IPD），要么语义误解已澄清（米制），
  要么属于下一阶段（畸变模型）。
- 一次只改一个变量，**才能知道效果变化是谁带来的**。这是 `STATE.md §6.1` 的测量纪律。

---

## 3. ⚠️ 跑之前必须先确认：`CV10_EYE_ROT` 默认是关的

p3e patch 里：

```c
#define CV10_EYE_ROT_DEFAULT 0
// 批次③ T1: 默认 0 = 逐位现状 (零回归)
```

**而壳侧是 ±90° 补偿**（`rL = 90 + rotX` / `rR = -90 + rotX`）。

这意味着：**当前 Monado 直出的画面，双眼会被物理转 ∓90°**（p3e 注释自己写了这个缺陷）：
> `CV10 面板两半区反向 90° 安装... comp 直出路线无补偿 → 双眼画面被物理转 ∓90°, 世界锚定物左右眼反向移动`

**所以跑起来看效果时，预期会看到画面旋转错乱——这不是适配失败，是已知的 T1 未开启。**

**建议**：第一次跑时，**同时准备 `CV10_EYE_ROT=1` 的 A/B**：
- 跑 A（默认 0）：验证管线通不通（画面反正是转的）
- 跑 B（`CV10_EYE_ROT=1`）：验证几何方向对不对

`u_var` 可以运行时改（不需要重烧），但要看它在 oop 模式下是否可达。

---

## 4. 阶段规划（本批只做第 1 步）

| 步 | 内容 | 工作量 | 何时做 |
|---|---|---|---|
| **1（本批）** | 修 `ANGLE_DEG` 27.5→23.75 | 1 行 | **现在** |
| 2 | 跑起来看效果（§5），确认 `CV10_EYE_ROT` 要不要开 | 一轮 CI + 装机 | 紧接第 1 步 |
| 3 | 移植 CV10 畸变到 `compute_distortion` | ~150-250 行 C + 对拍 | 看完效果再定 |
| 4 | 协议 v2 / passAppSurface 反转 | 见 ARCH-01 §9 | 独立批次 |

---

## 5. 跑起来的步骤（可直接执行）

### 5.1 改完 patch 后

```bash
cd /storage/emulated/0/Aicode/glasstheater-xr-ci
git add xr/patch/monado-glasstheater-p3b.patch
git commit -m "fix(xr): CV10 单眼半视场 27.5°→23.75°(壳侧 projM 实抓反解, 原值为规格猜测)"
git push
```

> ⚠️ **push 需要 token**：`/storage/emulated/0/Aicode/.ghtok`（用后请吊销）。

### 5.2 CI 产出后

1. 下载 `glasstheater-runtime-outofprocess-debug` artifact（P1b 直装，debug 签名）
2. **用壳 keystore 重签**（signature 权限 `XR_BRIDGE` 依赖同签）：
   ```bash
   apksigner sign --ks app/keystore/glasstheater.keystore \
       --ks-pass pass:glasstheater --key-pass pass:glasstheater \
       --out runtime-resigned.apk runtime-oop-debug.apk
   ```
3. `adb install -r runtime-resigned.apk`
4. 插眼镜 → 确认 displayId（**会漂移，严禁写死**）
5. 跑 `hello_gt`（CI 第二个 job 产出，或本地 `xr/hello`）

### 5.3 看什么（对照 §1 的预期）

| 观察项 | 预期（改了 ANGLE 后） | 若不对说明什么 |
|---|---|---|
| 画面是否出现 | 应该出现 | 管线问题（与 FOV 无关） |
| 内容大小 | 应接近壳侧（不再小 15.5%） | ANGLE 没生效 / u_var 被覆盖 |
| 双眼画面 | ⚠️ **可能各自转 ∓90°** | `CV10_EYE_ROT=0`（已知） |
| 边缘畸变 | ⚠️ **会明显不对** | cardboard ≠ CV10（已知，第 3 步解决） |
| 帧率 | 应接近 90 | 见 `estimated_frame_period` |

**关键心态**：这一轮的目标**不是"画面完美"**，而是：
1. ✅ 管线通了（能出图）
2. ✅ 确认 FOV 修正的可见效果
3. ✅ 确认 `CV10_EYE_ROT` 到底要不要默认开
4. ✅ 为第 3 步（畸变移植）建立基线

---

## 6. 风险与诚实标注

| 项 | 说明 |
|---|---|
| **`w_meters` 绝对值仍是估算** | 2.1 寸对角推算，无实测。影响米制尺度，不影响 FOV |
| **`screen_to_lens` / `tray_to_lens` 是 P2 遗留** | 无 CV10 实测值，纯卡片板模型参数 |
| **`CV10_EYE_ROT` 默认关** | 跑起来大概率看到旋转错乱，属已知 |
| **cardboard 畸变与 CV10 差一个量级** | 边缘会明显不对，属已知 |
| **本批不解决任何畸变问题** | 只在 FOV 上对齐 |

**证据等级约定**（沿用项目惯例）：
- **【实锤】**= 反汇编实抓 / 实机回读，可复核
- **【推断】**= 结构有据、数值未还原
- **【猜测】**= 无依据取值 → 本批要消灭的就是这一类

---

## 7. 执行状态（2026-10-19 本批已完成的部分）

| 项 | 状态 |
|---|---|
| `CV10_DEF_ANGLE_DEG` 27.5 → **23.75** | ✅ **已改进 `glasstheater-xr-ci`，未提交** |
| patch 格式正确性（hunk 头 `+44,41`→`+44,43`） | ✅ 已同步修正 |
| **7 个 patch 按 CI 顺序完整应用验证** | ✅ p1a→p2→p3a→p3b→p3c→p3d→p3e **全部干净应用**（在 `a6d31c6` 上游树的临时副本上实测） |
| 改动落入源码确认 | ✅ `cv10_hmd.c:76 #define CV10_DEF_ANGLE_DEG 23.75f` |
| 改动范围 | ✅ **仅此一行 + 注释**，无任何附带改动 |

**验证方式**（可复现）：

```bash
cp -r Vrglass_re/monado_study/monado .xrtest   # a6d31c6 上游树
cd .xrtest
P=/storage/emulated/0/Aicode/glasstheater-xr-ci/xr/patch
for p in p1a p2 p3a p3b p3c p3d p3e; do git apply "$P/monado-glasstheater-$p.patch"; done
grep -n CV10_DEF_ANGLE_DEG src/xrt/drivers/android/cv10_hmd.c   # → 23.75f
```

### 尚未做（需要你确认后执行）

| 项 | 说明 |
|---|---|
| `git commit` + `push` | 需用 `.ghtok`；**未执行**，等你确认 |
| 触发 CI 构建 | push 后自动跑 |
| 装机实测 | 需下载 artifact + 壳 keystore 重签 + adb install |

---

## 8. 一句话

**Monado 现在唯一一处和壳侧"确定性冲突"的是单眼半视场角（27.5° 是猜的，实抓是 23.75°）。
这一处已改好并验证 patch 可干净应用。**

**但 §9 的定量核算推翻了"只调参数就行"的预期**：cardboard 虽通用（且支持每眼独立中心），
但 ① 逐通道色散表达不了；② 当前参数链有语义错误（`w_meters` 与 `screen_to_lens` 不自洽，
实测采样 UV 跑到 1.6~6.8，正常应在 [0,1]）。所以"简单适配参数"做不到，
但"必须完全重写"也不准确——真实工作量介于两者之间，需先跑起来看残差。**

---

## 9. 三个问题的定量回答（2026-10-19 补，含推翻我自己前面的判断）

### 9.1 cardboard 是通用实现吗？—— 是，但**不是给"VR 眼镜"设计的**

源码位置：`monado/src/xrt/auxiliary/util/u_distortion_mesh.c:235`

它是 **Google Cardboard 规范**的实现——Cardboard 是**手机塞进塑料盒**的方案，模型假设：

| Cardboard 的物理假设 | CV10 的真实情况 |
|---|---|
| 手机平面屏 + 单片塑料透镜 | 双眼两块独立面板 + 复合镜组 |
| 两眼共用一块屏，中间无物理分隔 | **两块独立 1600×1600 面板**，物理间隔 |
| 镜片与屏平行、无安装角 | 面板**反向 ±90° 横装** |
| 单一径向畸变，三通道同值 | 逐眼中心偏移 + **逐通道色散** |

**所以它是"通用"的（任意 cardboard 参数都能算），但不是"为 VR 眼镜这类双眼独立面板设计的"。**
它的通用性体现在参数多，限制体现在**模型形状**。

### 9.2 ★ 推翻我前面的说法：cardboard **确实支持每眼独立中心**

我之前说"cardboard 缺逐眼中心偏移"，**这是错的**。`u_distortion.c:85-91`：

```c
if (i == 0) {
    values->screen.offset.x = ((args->screen.w_meters - args->inter_lens_distance_meters) / 2)
                              / args->screen_to_lens_distance_meters;
} else if (i == 1) {
    values->screen.offset.x = ((args->screen.w_meters + args->inter_lens_distance_meters) / 2)
                              / args->screen_to_lens_distance_meters;
}
```

**两只眼各有一套 `values`，`offset.x` 由 `inter_lens_distance` 推导，左右不同。**
所以"Cv10DistortionTest R1/R2 给出的方向与原厂相反"这个证据是**方向问题，不是能力问题**。

**修正后的准确表述**：

| 能力 | cardboard | CV10 需求 | 差异性质 |
|---|---|---|---|
| 每眼独立中心 | ✅ 有（由眼距推导） | ✅ 需要 | **可表达** |
| 径向多项式 | ✅ 5 阶 | ✅ 4 阶 | **可表达**（降阶） |
| 逐通道色散 | ❌ **无**（三通道同值） | ✅ R/G/B 不同 | **不可表达** |
| 符号/方向 | 由 k 符号决定 | 原厂为负 | **可调** |

**真正不可表达的只有"逐通道色散"一项**，其余都能通过参数表达。
这比"完全拟合不出"要弱得多。

### 9.3 但"简单适配参数"**做不到**，因为参数链有真实错误

我按 cardboard 真实公式做了量化（`u_distortion.c` 全链路复算），用**当前 Monado 参数**：

| 输出点 | cardboard 采样 u |
|---|---|
| cu=0.0 | 0.33 |
| cu=0.5 | **1.61** |
| cu=1.0 | **6.77** |

**正常应落在 [0,1]。现在是 1.6~6.8，意味着严重超出纹理边界。**

根因是两个**语义错误**（不是调参能解决的）：

| 项 | 现值 | 问题 |
|---|---|---|
| `screen.w_meters` | 0.0754（整面板宽） | 源码 `screen.size.x = w_meters / S2L` **未除以 view_count**，而 `offset` 公式 `(W ± IL)/2` 又按**整屏**写 → **两者语义不一致** |
| `screen_to_lens` | 0.042（P2 手机预览遗留） | 需满足 `w/S2L ≈ 2·tan(FOV) = 0.88`，实际 `0.0754/0.042 = 1.80`，**是期望值的 2 倍** |

**所以"只需要简单适配参数"这个预期，在数据的层面就不成立**——当前参数本身就是错的（P2 遗留），
不是"接近了只差微调"。

### 9.4 安装方向：**代码已有，但默认关着**

`p3e` 的 `cv10_eye_rot` 做的是：把畸变网格顶点 `(x,y) → (∓y, ±x)`，即 ±90° 旋转。

```c
const float a = (d->cfg_eye_rot == 1) == (view == 0) ? 1.0f : -1.0f;
pos[0] = -a * y;
pos[1] =  a * x;
```

| 项 | 状态 |
|---|---|
| 实现 | ✅ 已有（p3e T1） |
| 默认值 | ❌ **0 = 关闭**（`CV10_EYE_ROT_DEFAULT 0`） |
| 壳侧对应 | ✅ 已开启（`rL = 90 + rotX` / `rR = -90 + rotX`） |

**所以"安装方向要适配"这件事，不是要新写代码，而是要把它默认打开。**
但它只旋转**畸变网格顶点**，不旋转**内容本身**——这两者是不同的层，
开了之后是否就够，必须镜下看。

### 9.5 补充：VR 眼镜标定模型的开放实现盘点

详见 [`REF-02`](REF-02_VR眼镜标定模型开源实现.md)。三条关键结论：

1. **开源实现有 7 种**（Monado 内置：cardboard/vive/panotools/ns-p2d/ns-meshgrid/poly-3k/none），
   但 **OpenXR 规范刻意不标准化畸变模型**——`compute_distortion` 是函数指针，
   用什么是驱动作者的自由。这就是为什么"每家都要自己做"。
2. **★ CV10 的模型与 Oculus Rift 同构**：
   ```
   Rift:  scale_split *= 1 + ca[0] + d²*ca[1]      // 通道偏移 + 斜率×d²
   CV10:  dispersion  = (1 + DISP[0]) + DISP[1]*r  // 通道偏移 + 斜率×r
   ```
   差异只在径向曲线表示法（Rift 用 10 段 Catmull-Rom 样条，CV10 用 4 阶多项式）。
   **CV10 不是特殊模型，是"多项式版 Rift"** → 移植风险远低于预期。
3. **`u_compute_distortion_poly_3k` 是现成的最佳模板**：
   它本身就是 **OpenCV 径向模型 + `channels[3]` 分通道**（`u_distortion_mesh.h:195`），
   与 CV10 需求结构一致，照着写即可。

**另外注意 XREAL Air**（同为 DP 外接眼镜）：Monado 对它的处理是 **`none`（不做畸变）**。
说明"外接眼镜不一定需要应用层畸变"——但壳侧实测证明 CV10 **确实需要**，两者光学方案不同。

### 9.6 ★★ 又一次修正：cardboard 与 CV10 **数学等价**（本系列最终结论）

本节推翻 §9.1/§9.3 的核心结论。**实测核算如下**（`REF-02 §0.5` 有完整推导）：

**两条公式展开后是同一个多项式族：**

```
cardboard:  factor(r²) = 1 + k0·r² + k1·r⁴ + k2·r⁶ + ...
CV10 归一:  factor(r²) = poly(r²)/poly(0) = 1 + (c1/c0)r² + (c2/c0)r⁴ + (c3/c0)r⁶
```

**精确映射（5 个常数）：**

```c
k0 = c1/c0 =  0.386223
k1 = c2/c0 = -0.515268
k2 = c3/c0 =  0.538095
k3 = k4 = 0
```

**验证（本机核算）：**

| 验证项 | 偏差 |
|---|---|
| 归一化曲线（33×33） | 8.9e-16 |
| **完整链路**（含 MOV，左右眼 ×17×17） | **9.9e-16** |
| 折算像素 | **0.0000 px** |

**这是机器精度等价，不是近似。**

### 9.6.1 我前面两次判断都错了

| 我说过的 | 实际 |
|---|---|
| "cardboard 缺逐眼中心偏移" | ❌ 错。cardboard 有 `offset.x` 按眼分支（§9.2 已纠正） |
| "CV10 有中心偏移所以不是纯径向" | ❌ 也错。CV10 的 `(su,sv)` **本身就是从中心出发的偏移量**，同样是纯径向 |
| "cardboard 拟合不出 CV10" | ❌ **错。机器精度等价**（本节） |

**唯一真正的差异**：CV10 的 factor 在 r²=0 处是 `c0/(B·BASE)=22.18`，cardboard 恒为 1。
**但这只是全局常数倍数，被 `texture.size` 归一化掉。**

### 9.6.2 三个问题的最终答案

| 问题 | 最终答案 |
|---|---|
| cardboard 一定不适配吗？ | ❌ **不是。数学上完全适配**，只需改 5 个 k 系数 |
| Monado 内置算法有接近的吗？ | ✅ **cardboard 就是最接近的那个**——事实上是同一个族 |
| 还需移植 CV10 数学吗？ | **不需要**。从"~200 行 C"降到"**改 5 个常数**" |

**唯一 cardboard 表达不了的**：逐通道色散（R/G/B 同值），实测偏差 ±1~3% 径向缩放
→ 边缘约 8~16px 色边。是否可见需镜下判断。

### 9.6.3 ⚠️ 但参数链仍然要修（两件事别混）

| | 状态 |
|---|---|
| **数学模型** | ✅ cardboard = CV10，改 5 个 k 即可 |
| **参数链** | ❌ 仍有语义错误：`w_meters`/`screen_to_lens` 不自洽，采样 UV 跑到 1.6~6.8（应 [0,1]） |

**数学等价 ≠ 参数正确。** 必须先修参数链，再谈 k 系数对不对。

### 9.6.4 修正后的执行计划

| 步 | 内容 | 工作量 |
|---|---|---|
| 1 | FOV 27.5→23.75 | ✅ 已改 |
| 2 | 修 `w_meters` / `screen_to_lens` 语义 | 小（2 个常数 + 1 行逻辑） |
| 3 | k 系数换成 CV10 映射值 | **5 个常数** |
| 4 | `CV10_EYE_ROT` 开不开 | 1 个常量 |
| 5 | 色散（cardboard 做不到）| 需改 `compute_distortion` 实现（唯一的真代码改动） |

**前 4 步全是改常数。第 5 步才是唯一需要写 C 的地方，且可以先不做（看色边是否可见）。**

---

## 10. 面板安装方向：改用 Monado 标准通道（2026-10-19 最终实现）

### 10.1 结论：原 p3e 的做法不正确，已改

| | 原 p3e（`cv10_rotate_mesh_pos`） | **现在（`views[].rot`）** |
|---|---|---|
| 做什么 | 网格生成后，手转每个顶点的 pos | 设置 `views[i].rot`（Monado 标准字段） |
| 影响范围 | **只影响顶点位置** | **同时影响顶点位置 + 畸变采样输入坐标** |
| 默认值 | 0 = 关（需开启） | **恒开**（物理事实，不是旋钮） |
| 正确性 | ⚠️ 几何与 UV 错配 90° | ✅ 两者一致 |

### 10.2 为什么改（源码依据）

`views[i].rot` 在 Monado 里有**两个**消费点，必须同时成立：

| 消费点 | 源码 | 作用 |
|---|---|---|
| ① 顶点位置 | `comp_renderer.c:256` `calc_vertex_rot_data()` | 决定眼网格四边形落在面板哪里 |
| ② **采样输入** | `render_distortion.c:255` `m_mat2x2_transform_vec2(&rot, &uv, &uv)`，**在调 `compute_distortion` 之前** | 决定每个面板像素采样未畸变图像的哪个点 |

**原方案只覆盖了 ①**：四边形转了，但采样坐标系没转 → **几何与畸变不一致**。

壳侧的做法正好对应 ②：`VrGlRenderer.buildEyeView` 里
`Matrix.rotateM(Rcam, 0, rollImg, 0, 0, 1)` —— 转的是**相机**，
等价于"转采样输入坐标系"，而非"转网格顶点"。

### 10.3 实现要点

```c
static void
cv10_apply_panel_orientation(struct cv10_hmd *d)
{
	struct xrt_hmd_parts *parts = d->base.hmd;
	if (parts == NULL || parts->view_count < 2) return;

	/* 物理事实: 左眼 +90°, 右眼 -90° (相对差 180°) */
	parts->views[0].rot = u_device_rotation_right;   /* +90° */
	parts->views[1].rot = u_device_rotation_left;    /* -90° */
}
```

**两个关键约束**：

1. **必须在 rebuild 之后调用**——因为 `u_distortion.c:70`
   每次 `u_distortion_cardboard_calculate()` 都会把
   `parts->views[i].rot` **重置成 `u_device_rotation_ident`**。
2. **删掉了 `cfg_eye_rot` 旋钮**——面板方向是物理事实，不是可调参数。
   （原来那三态旋钮的注释自己写"符号靠 A/B 定案，不做纸面预判"，
   但物理事实是确定的，不需要 A/B。）

### 10.4 符号约定的验证

`u_device.c` 的矩阵定义（列主序）：

```c
u_device_rotation_right = {{0,1},{-1,0}};   /* (1,0) -> (0,1) */
u_device_rotation_left  = {{0,-1},{1,0}};   /* (1,0) -> (0,-1) */
```

按"左眼 +90°"的物理事实，映射为 `views[0]=right` / `views[1]=left`。

> ⚠️ **诚实标注**：这个映射方向（right 是否等于物理 +90°）**尚未镜下验证**。
> 如果实际画面反了，只需交换这两个枚举值——一行改动，且已是标准字段，
> 不涉及算法。**这是首次跑起来最可能需要微调的地方。**

### 10.5 p8 patch 现在包含两件事

| 内容 | 行数 |
|---|---|
| CV10 原生畸变（替换 cardboard，含三通道色散 + MOV 投影） | ~110 |
| 面板方向走 `views[].rot`（替换 `cv10_rotate_mesh_pos`） | ~60 |
| 合计 | **269 行** |

**验证状态**：

| 项 | 结果 |
|---|---|
| 8 个 patch 从干净 `a6d31c6` 顺序应用 | ✅ PASS |
| `clang -fsyntax-only`（带 sysroot + 配置桩） | ✅ **exit=0** |
| C 数值 vs 壳侧实抓锚点（2178 顶点抽样） | ✅ 误差 1.7e-6 |
| C(float32) vs Java(double) 全链路 | ✅ 误差 2.1e-7 |

---

## 11. 真机首跑结果与「头动无响应」根因（2026-10-19 实测）

### 11.1 已跑通的部分（全链路验证）

| 环节 | 证据 |
|---|---|
| Broker 发现 | `OpenXR-Loader: Got runtime: package com.vrglass.glasstheater.xr, so: libopenxr_monado.so` |
| IPC | `monado-ipc-client: blockingConnect` → `bind` |
| Runtime 启动 | `Monado(XRT) v25.1.0-824-ga6d31c6c1 starting up` |
| CV10 驱动 | `Got devices: 0: 'GlassTheater CV10' (id=1)` |
| display 枚举 | `MonadoView: CV10 display enumerated: displayId=14`（动态，未写死） |
| Vulkan 交换链 | `comp_target_swapchain_create_images` → `first frame is available` |
| 渲染循环 | `renderer_wait_for_present: Compositor probably missed frame by 4.63ms` |
| 输出目标 | `Monado` SurfaceView 在 **displayId=14**（眼镜屏） |
| 用户确认 | **hello_xr 打开后眼镜里能看到画面** ✅ |

**结论：runtime、驱动、合成器、上屏全部工作。**

### 11.2 ★ 头动无响应的根因（两个独立问题）

#### 问题 A：壳的 XR 会话「进入即退出」（会话自杀）

实测日志（22:33:27）：

```
.081  确保共享 IMU: XR/共享 IMU 已启动 [幂等命中原实例]     ← IMU 在跑 ✅
.081  XR_READY: runtime 就绪(mXrActive=true, 看门狗 12s 起)
.207  hideIdle: XR 会话随显示收口退出                        ← 126ms 后 ❌
```

**时序分析**：

`hideIdle()`（`GlassService.java:2657`）里有一段 XR 收口逻辑：

```java
if (mXrEntering) {
    mXrEntering = false;          // 豁免本次
} else if (mXrActive || ...) {
    xrTeardown("hideIdle: XR 会话随显示收口退出");   // 否则收口
}
```

而 `mXrEntering` **只在 `xrEnter()` 里置位**（`:1988`），其注释写明用途：

> `mXrEntering = true; // XR-P2FIX2: READY 后 reconcile 收起待机页的那次 hideIdle 走进入豁免`

**但本次测试中 `xrEnter()` 从未被调用**（日志 grep `xrenter` 零命中）——
是 `hello_xr` 启动后 **runtime 主动广播 `XR_READY`** 触发的。

于是：
1. `mXrEntering` 从未置 true
2. `xrready` 分支设置 `mXrActive = true`
3. `reconcile`（≤1s 周期）见 `wantIdle = glass!=null && !theater && !mXrActive` = **false**
4. 走 `hideIdle()` → 因 `mXrEntering == false`，**直接 `xrTeardown`**
5. teardown 里 `mXrBridge.disarm()` → **UDP 桥被关闭 → 姿态不再发送**

**这就是「头动无变化」的直接原因：不是姿态数据算错，是桥被自己关了。**

#### 问题 B：`XR_READY` 广播被系统拦截（更早的隐患）

22:11 的日志里还有：

```
BroadcastQueue: intent XR_READY ... is skipped in RestrictedPackage to
                com.vrglass.glasstheater/.xr.XrEventReceiver
```

本机 ROM 对 `XR_READY` 广播有**限制包策略**（`STATE.md` 里「ROM 持续丢包」的实证之一）。
这也是为什么主路径后来改成了 binder（`XrServiceBinder`）。本次 XR_READY 能到，
走的是 binder 的 `onServiceReady → sendCmd("xrready")`，说明 binder 路径是好的。

### 11.3 修复方向

**方案 1（推荐，最小）**：把 `mXrEntering` 的置位从 `xrEnter()` 移到 **`xrready` 分支**

理由：`mXrEntering` 的语义是「**即将发生一次因进入而导致的 hideIdle**」，
而 `mXrActive = true` 才是真正会导致 reconcile 收起待机页的时刻。
放在 `xrready` 里与 `mXrActive = true` 同点，语义更准，且覆盖 binder 冷启动路径。

```java
// xrready 分支内，mXrActive = true 之后
mXrEntering = true;   // 紧随其后必然有一次 reconcile→hideIdle，需豁免
```

**方案 2**：`hideIdle` 里的 XR 收口条件加上「XR 刚进入的宽限期」

```java
} else if ((mXrActive || armed) && !justEnteredXrWithin(2000)) {
```

**方案 3**：`reconcile` 从未置位时的 `xrready` 路径不触发 `hideIdle`

**风险提示**：方案 1 改动最小但需确认 `xrEnter` 路径不受影响
（`xrEnter` 里也置位了，两处都置位无副作用——幂等）。

### 11.4 另一个观察：蓝色方块

用户报告「画面中间有个蓝色方块」。这是 **hello_xr 的正常内容**
（Khronos 官方 hello_xr 会画一个旋转的立方体 + 地面网格）。
**不是缺陷**，是测试应用的场景。

### 11.5 已验证不受影响的部分

| 项 | 状态 |
|---|---|
| FOV 修改（23.75°） | ✅ 已编译进 so（二进制验证 23.75 出现 1 次） |
| CV10 原生畸变 | ✅ `cv10_disp` 符号在位 |
| 面板方向 `views[].rot` | ✅ `panel orientation applied` 在位，旧 `eye-rot applied` 已删 |
| IMU 采集 | ✅ 949Hz，`流`/`gyro窗` 正常 |
| 动态 display 枚举 | ✅ displayId=14 动态解析 |

**唯一未验证的是「画面的几何正确性」（FOV/畸变/方向是否肉眼正确）——
因为 `screencap` 拿不到眼镜屏画面，必须由用户戴镜确认。**

---

## 12. ★ 眼镜屏实际画面分析（2026-10-19 22:36 真机截图）

### 12.1 截图方法（关键技巧，之前踩过坑）

`screencap -d` 要的是 **SurfaceFlinger 长 ID**，不是 `displayId`：

```bash
# ❌ 错: screencap -d 14  → "Display Id '14' is not valid"
# ✅ 对: 先查长 ID
adb shell dumpsys SurfaceFlinger --display-id | grep HUAWEIAV03
#   → Display 4621527156978103557 (HWC display 1) ... pnpId=HWV ... "HUAWEIAV03"
adb exec-out screencap -p -d 4621527156978103557 > glasses.png
#   → 3200x1600 PNG ✅
```

### 12.2 画面实测形状

**形状**: 典型桶形(barrel)，中心行最宽、四角收缩。

| 面板 y | 实测宽度 | 占比 |
|---|---|---|
| 80 | 769 | 48% |
| 240 | 1285 | 80% |
| 400 | 1406 | 88% |
| 800（中心） | **1520** | **95%** |
| 1200 | 1489 | 93% |
| 1440 | 1353 | 85% |
| 1520 | 1287 | 80% |

**蓝色方块**（hello_xr 的立方体）位置:

```
实际中心: (1594, 926)
面板中心: (1600, 800)
偏移:     dx = -6 px (可忽略)
          dy = +126 px  ← 垂直偏移明显
```

### 12.3 与模型预测的对比（发现系统性偏差）

用我们的 CV10 模型预测每行可见宽度，与实测对比：

| 面板 y | v | 预测 | 实测 | 差 |
|---|---|---|---|---|
| 80 | 0.050 | 1112 | 769 | **−343** |
| 160 | 0.100 | 1392 | 1133 | −259 |
| 240 | 0.150 | 1456 | 1285 | −171 |
| 400 | 0.250 | 1520 | 1406 | −114 |
| 800 | 0.500 | 1576 | 1520 | −56 |
| 1200 | 0.750 | 1488 | 1489 | +1 |
| 1440 | 0.900 | 1032 | 1353 | **+321** |
| 1520 | 0.950 | 0 | 1287 | **+1287** |

**关键观察**：误差随 y **单调变化**（顶部负、底部正）→ 说明是**垂直平移/尺度**问题，不是随机误差。

### 12.4 定量诊断

**扫描垂直偏移**（模型 v 加上偏移后重新预测）：

| 偏移 | 平均绝对误差 |
|---|---|
| +0.000（原样） | 319 px |
| −0.040 | 98 px |
| **−0.076** | **95 px（最优）** |

**最优偏移 −0.076 = −122 行**，与蓝色方块测得的 **+126 行** 高度一致（符号相反，因为一个是内容偏移、一个是模型补偿）。

**但即使补偿后仍残留 95px 误差**，说明：

1. **主因是垂直偏移 ~126px**（约占面板高度 7.9%）
2. **次因**是形状本身也有差异（桶形强度不完全匹配）

### 12.5 可能的原因（按可能性排序）

| # | 原因 | 依据 | 验证方法 |
|---|---|---|---|
| **1** | **`v` 轴原点/方向与 CV10 网格定义不一致** | 误差随 y 单调变化，典型的轴偏移特征 | 检查 Monado 的 `v`（0=顶/1=底）与 `Cv10GridUv` 的 `row` 方向 |
| **2** | 面板安装有此方向的物理偏移 | 蓝方块 dy=126px 是真实内容偏移 | 眼镜装配公差，属硬件事实 |
| **3** | `cB`（垂直中心偏移参数）在 Monado 侧用法有误 | `cB` 只有 −2e-4 量级，不足以产生 126px | 检查 `sv = (P4/2 - cB) - P4*v` 的符号 |
| **4** | 相机/截图坐标系与渲染坐标系有 Y 翻转 | 需确认 Android 屏幕 Y 轴方向 | 对比上下黑边分布 |

**最可能的是 #1**：Monado 的 `v` 语义（屏幕行 0..1，通常 0=顶）与
`Cv10GridUv` 的 `row`（0..32，来自原厂网格遍历顺序）**可能方向相反或原点不同**。

这个假设可以直接验证：**把 `sv` 计算里的 `v` 换成 `1-v` 再截一次图对比**。
但前一节测试显示「翻转」的 MAE（168）比「偏移 −0.05」（101）差，
说明**不是简单翻转，而是平移**。

### 12.6 需要用户确认的三件事

| 观察 | 若成立 → 说明 |
|---|---|
| 画面整体偏下（内容中心低于视野中心） | 垂直偏移是真实的，需补偿 |
| 画面上下都在，但上方黑边明显更多 | 同上 |
| 头动不动 | `mXrEntering` bug（§11.2），与几何无关 |

### 12.7 已确认正常的部分

| 项 | 证据 |
|---|---|
| 双眼分别出图 | 左右眼各 1600 宽，形状对称 |
| 桶形畸变生效 | 中心 95%、边缘 80%，符合桶形预畸变 |
| 蓝方块正常显示 | 内容渲染正确 |
| 无花屏/撕裂 | 截图干净 |

**结论：畸变在起作用，但存在约 126px（7.9% 面板高）的垂直偏移，需要定位是
「轴定义不一致」还是「物理安装偏移」。**

---

## 13. `mXrEntering` 修复与验证（2026-10-19 22:52）

### 13.1 改动（`GlassService.java`，30 行）

| 位置 | 改动 |
|---|---|
| 字段区 `:71-77` | 新增 `mXrEnteringAtMs`（时间窗起点）+ `XR_ENTERING_WINDOW_MS = 3000` |
| `xrready` 分支 `:1914` | **新增置位**（核心修复）：`mXrEntering = true; mXrEnteringAtMs = now()` |
| `xrEnter` `:2004` | 保留置位，**同步补时间戳**（否则时间窗判它残留） |
| `hideIdle` `:2678-2685` | 改为时间窗判定 `enteringFresh`；无论命中与否都消费标志并清时间戳 |

**为什么加时间窗**：只置位不清会残留。若 READY 后并无待机页可收，标志长期滞留，
会把**后续真实退出**也误豁免（该收不收 → 桥不 disarm）。时间窗 = 3 个 reconcile 周期。

### 13.2 验证结果（真机 22:51:58）

```
22:51:58.789  XR_READY: runtime 就绪(mXrActive=true, 心跳看门狗 12s 起)
22:51:59.132  hideIdle: XR 进入豁免(待机页收起不收口会话)   ← ✅ 走豁免
22:52:02.472  ImuReader: 流 944Hz 帧=14182 错=0 ...          ← IMU 持续供数
```

**对比修复前**（22:33:27）：

```
22:33:27.081  XR_READY: runtime 就绪
22:33:27.207  hideIdle: XR 会话随显示收口退出                ← ❌ 自杀
```

全程 `grep -iE "XR_EXITED|xrTeardown|disarm|收口退出"` **零命中** → 会话稳定存活。

### 13.3 ★ 重要方法论教训：`screencap` 不能验证动态画面

本轮踩了一个坑，必须记录：

```bash
# 所有截图 md5 完全相同, 即使 force-stop 重启后也一样
1fccda281176fa62d7692cf6a42004df  pose_1.png
1fccda281176fa62d7692cf6a42004df  pose_2.png
1fccda281176fa62d7692cf6a42004df  fixed_1.png   ← 重启后仍相同
1fccda281176fa62d7692cf6a42004df  fixed_2.png
```

**对照实验**：外屏（display 0）连续两帧也相同 → 证明**是本机 `screencap` 的固有行为**
（返回冻结快照），不是画面真的不更新。

**结论**：
- ✅ `screencap -d <长ID>` 可用于**取单帧看静态布局/畸变形状**
- ❌ **不能**用来判断画面是否在动（渲染是否响应姿态）

**替代验证手段**：
1. `dumpsys SurfaceFlinger --latency <layer>` 看帧时间戳
2. 用户肉眼观察（最可靠）
3. runtime 侧加日志（需改 patch + 重跑 CI）

---

## 14. 头动生效 + 实时画面几何验证（2026-10-19 23:15）

### 14.1 头动无响应的三个根因（全部修复）

| # | Bug | 症状 | 修复 | 证据 |
|---|---|---|---|---|
| 1 | `mXrEntering` 只在 `xrEnter` 置位 | READY 后 126ms 会话自杀 | `XR-P2FIX3` 迁到 `xrready` | `hideIdle: XR 进入豁免` |
| 2 | **桥只在 `xrEnter` 创建** | **姿态一帧不发（真正头动根因）** | `XR-P2FIX5` 在 `xrready` 补建+arm | `bridge[armed=true sentHead=6295]` |
| 3 | `xr_enabled` 默认 false 且无外部入口 | 桥永不放行 | `XR-P2FIX4` 加 `XR_ON/OFF` 广播 | `enabled=true` |

### 14.2 姿态数据流验证（决定性证据）

```
xrstate ... bridge[armed=true sentHead=6295 sentEvt=0 padSeq=0 err=0 down=no lastHeadMsAgo=4]
```

`sentHead` 稳定增长：2858 → 4839 → 6295（约 240 帧/秒），`lastHeadMsAgo` 个位数 ms，`err=0`。

### 14.3 实时截图（MD5 变化证明画面在更新）

| 时刻 | MD5 | 大小 |
|---|---|---|
| 修复前（冻结） | `1fccda28...` | 474192 |
| 修复后（实时） | `762a1624...` | 516016 |

**此前「截图不变」是 `screencap` 抓冻结帧的假象，现已排除。**

### 14.4 实时画面几何分析

**桶形畸变形状稳定**（与修复前一致，证明畸变参数未受 bug 影响）：

| y | 宽 | 占比 |
|---|---|---|
| 80 | 2268 | 70.9% |
| 800（中心） | 3030 | 94.7% |
| 1520 | 2786 | 87.1% |

**绿色方块（hello_xr 立方体）双眼分布**：

| 眼 | 方块中心 | 说明 |
|---|---|---|
| 左眼 | (440, 1114) | 偏左下 |
| 右眼 | (2750, 696) | 偏右上 |

**这是正常的立体视差** —— 立方体在 3D 空间有深度偏移，左右眼看到的投影位置不同，
这正是「画面会随姿态移动」的直观体现。不是 bug。

### 14.5 仍未验证的（需用户戴镜判断）

| 项 | 原因 |
|---|---|
| 垂直偏移 ~126px 是否影响观感 | §12 发现的偏移，需戴镜确认是否该补偿 |
| `views[].rot` 符号（左右是否反转） | 画面动了但方向是否正确只有戴镜能判 |
| 边缘色散 | CV10 分通道色散，需看边缘是否偏色 |

---

## 15. Wolvic 崩溃根因与 Kotlin 参数断言修复（2026-10-20）

### 15.1 现象

Wolvic（Igalia/wolvic，Firefox Reality 后继，OpenXR WebXR 浏览器）oculusvr arm64 版
**能直接安装**（`install → Success`，三星 ROM 不查 oculus 特性），但启动即崩：

```
E monado.android_lifecycle_callbacks_create: Exception ... NoSuchMethodError:
  No static method checkNotNullParameter(Ljava/lang/Object;Ljava/lang/String;)V
  in class Lkotlin/jvm/internal/Intrinsics;
F libc: Fatal signal 6 (SIGABRT) ... XrResult failure [XR_ERROR_RUNTIME_UNAVAILABLE]
```

### 15.2 根因链（完整）

```
1. Wolvic release 版 app/build.gradle: minifyEnabled=true + shrinkResources=true（R8 混淆）
2. R8 shrink 移除 kotlin-stdlib 的 Intrinsics.checkNotNullParameter
   —— R8 静态分析看不到「Monado runtime 运行时动态加载的 Kotlin 类」会调用它
3. Monado 的 ActivityLifecycleListener.kt（Kotlin 编译）构造函数
   `private val nativePtr: Long` 非空 → 编译器自动插入 checkNotNullParameter 调用
4. C++ JNI getMethod("<init>", "(J)V") 构造该类 → 调被 shrink 掉的方法 → NoSuchMethodError
5. 连锁 XR_ERROR_RUNTIME_UNAVAILABLE → Wolvic 崩
```

### 15.3 为什么 Open Saber 能跑、Wolvic 不能

| 应用 | R8 混淆 | 结果 |
|---|---|---|
| Open Saber（Godot，未混淆） | ❌ | ✅ 跑通 |
| hello_xr / hello_gt（未混淆） | ❌ | ✅ 跑通 |
| **Wolvic（release，R8 shrink）** | ✅ | ❌ 崩 |

**本质：Monado Android runtime 与「R8 混淆过的第三方 app」共享 JVM 时的架构性冲突。**
runtime 的 Kotlin 类被动态加载进 app 进程，调用了 app 的 R8 已 shrink 掉的 stdlib 方法。

### 15.4 修复（P9 patch）

在 runtime 的 `openxr_android/build.gradle` 加：

```gradle
kotlinOptions {
    jvmTarget = JavaVersion.VERSION_17
    freeCompilerArgs += "-Xno-param-assertions"
}
```

`-Xno-param-assertions` 禁用 Kotlin 编译器对构造函数参数自动插入的非空断言
（`Intrinsics.checkNotNullParameter`）。runtime 自控所有构造调用，无正确性损失。

**为何不改 nativePtr 为 Long?**：Kotlin 的 `Long?` 编译成 `java.lang.Long` 对象，
JNI 签名从 `(J)V` 变 `(Ljava/lang/Long;)V`，C++ 侧 `getMethod("<init>", "(J)V")` 会找不到构造函数。
`-Xno-param-assertions` 不改签名，是更干净的解。

### 15.5 通用价值

此修复**不是只针对 Wolvic**——任何「开了 R8 shrink 的第三方 OpenXR 应用」都会踩同一个坑。
一次修复，全部受益。这是 Monado 上游本身的设计缺陷（上游 111 个 commit 里未修）。

### 15.6 Monado 版本差异快照（2026-10-20）

| 项 | 值 |
|---|---|
| 我们 pin | `a6d31c6`（2026-09-11） |
| 上游最新 | `34584b3`（2026-10-18） |
| 差距 | 111 个 commit，约 5 周 |

这 111 个 commit 里**没有** Kotlin 参数断言 / lifecycle 相关修复，故 P9 仍是我们独有的必要修复。
