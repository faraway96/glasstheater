# 单通道定案：上屏只有一次 draw（2026-10-18 第四轮）

## 一、关键方法：以最后一次 framebuffer 绑定为准

第一轮抓包看到 2397 次 `glBindFramebuffer`、FBO 1..8 反复切换，很容易误判成“多通道渲染”。
**但中间 FBO 都是中间产物**，真正决定屏幕内容的是**最后一次画到默认帧缓冲（fb=0）的那次 draw**。

按这个口径重算，答案非常干净：

```
画到默认帧缓冲 (fb=0) 的 draw：  仅 1 次
    prog      = 0x1b
    count     = 6144
    viewport  = 738 x 369
    纹理      = tex 28 (unit0)
```

## 二、结论：单通道

```
6144 = 2 × 32 × 32 × 3
```

两只眼各 32×32 个三角形，**一次 draw 全部画完**。不存在“左眼画一次、右眼画一次”的双通道。

## 三、完整证据链

| 判据 | 实测值 | 说明 |
|---|---|---|
| `glFramebufferTexture2D` | 779 次 | 挂的是普通 2D 纹理 |
| `glFramebufferTextureLayer` | **0 次** | 从没往 array 的层挂过 FBO |
| `glTexImage3D` | 1 次（1×1×1）| 占位，不是眼缓冲 |
| `glTexImage2D` 2048×2048 | 8 张 | 眼缓冲 = 普通 2D 纹理 |
| 上屏 draw | **1 次** | count=6144 一次画完两眼 |
| 上屏纹理 | **tex 28** | 只有这一张 |
| `glViewport` | 2048×2048 / 738×369 | 没有“半幅”视口 |
| `glFramebufferTextureMultiviewOVR` | 存在但未调用 | 多视图是备选路径 |

## 四、纠正一个误读

之前判断“`sampler2DArray` + `eyeIndex` 暗示分层”，**是误读**。

那两个 uniform 出自 `.rodata` 里**另一套 program**（`0xf4d5b` 系列），
是给“高分辨率 + 锐化 + 去畸变增强”那条路径用的。
实际跑的畸变路径（prog `0x1b`）用的是普通 `sampler2D`。

## 五、VBO 里两只眼的布局

```
顶点 0..1088      pos.x ∈ [-1, 0]     左眼
顶点 1089..2177   pos.x ∈ [ 0, 1]     右眼
```

配合 `uMVPMatrix = 单位矩阵`，pos 直接就是 NDC：左眼天然占据视口左半、右眼右半。
这就是“一张纹理装两只眼”的实现方式。

## 六、对本项目的意义

**不需要改动现有实现。**

本项目采用“每眼一张 2048² 正方 FBO、各自畸变、各占屏幕半幅内接正方”，
与原厂“单张纹理并排 + 一次 draw”在几何上**等价**：

| | 原厂 | 本项目 |
|---|---|---|
| 每眼纹理 | 2048² 中占一半 | 2048² 独占一张 |
| draw 次数 | 1 次（6144 索引）| 2 次（各 3072 索引）|
| 每眼有效像素 | 与正方取样一致 | 正方 |
| 成像结果 | — | **一致** |

原厂选单张并排是**性能优化**（少一次 draw、少一张纹理绑定），不改变成像结果。
本项目保持双通道实现即可，无需为了“对齐原厂”去改成单张。

## 七、取证工具

| 脚本 | 用途 |
|---|---|
| `last_frame.py` | **只看 fb=0 的 draw**（本次定案的关键口径）|
| `one_draw.py` | 证据汇总与结论 |
| `fbo_timeline.py` | BindFBO / Draw / Viewport 时间线 |
| `tex_flow.py` | 纹理绑定与 draw 配对 |
| `tri_report.py` | 各类 FBO/纹理调用的总量统计 |

抓取器新增钩子（`hvgrab.c`）：

```
type=17  glBindFramebuffer
type=18  glFramebufferTexture2D / glFramebufferTextureLayer
type=19  glDrawArrays
type=20  glTexImage3D
type=21  glActiveTexture
type=22  glBindTexture
```
