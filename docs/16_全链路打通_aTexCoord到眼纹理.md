# 全链路打通：aTexCoord → uMovMatrix → 眼纹理（2026-10-18 第三轮）

## 一、结论摘要

上一轮遗留的「±3.4 的 aTexCoord 与 MOV_MATRIX（输入域 [-1,1]）之间还缺一层换算」
**并不存在**。那层"缺的换算"是我自己算错矩阵（行主序当列主序）造成的假象。

换成实抓的新证据后，整条链路是自洽的，每一段都有实测对拍：

| 环节 | 结论 | 证据 | 误差 |
|---|---|---|---|
| getUV → aTexCoord | 闭式，两眼参数不同 | 2178 个实抓顶点 | **1.3e-06** |
| aPosition 定位 | uMVPMatrix = **单位矩阵** | 实抓 MAT4 | — |
| aTexCoord → oTexCoord | 列主序透视除，proj.z ∈ [0.90,1.09] | 实抓 uMovMatrix | 中心点落 (0.466,0.538) |
| 眼纹理尺寸 | **2048 × 2048** | glTexImage2D 钩子 | — |
| 绘制视口 | **2048 × 2048** | glViewport 钩子 | — |
| 越界处理 | 片元着色器**画黑** | .rodata GLSL 原文 | — |

## 二、这一轮新拿到的三个实测事实

### 2.1 VBO 里是 2178 个顶点，不是 1089

```
glBufferData size = 139392 B = 2178 × 64 B
2178 = 2 × 33 × 33        ← 左右眼各一份网格
```

旧抓取器里有一行 `if (vtxCount > 1089) vtxCount = 1089;`，
把缓冲区**截断了一半**，所以之前只看到左眼。已修。

```
顶点 0..1088      pos.x ∈ [-1, 0]     左眼
顶点 1089..2177   pos.x ∈ [ 0, 1]     右眼
```

### 2.2 左右眼用**两组不同常数**跑同一个 getUV

| | s10 | cA | cB |
|---|---|---|---|
| 左眼（flag=0） | 0.0327 | +4.125e-05 | -2.0625e-04 |
| 右眼（flag=1） | 0.0267 | -4.125e-05 | +2.475e-04 |

B（=0.032）两眼相同。**之前用同一组参数跑两眼，是画面变形的原因之一。**

两只眼各自闭合：

```
左眼 max|err| = 1.61e-06
右眼 max|err| = 1.27e-06
```

### 2.3 VBO 属性布局（stride = 64 B = 16 float）

| 偏移 | 内容 | 着色器名 |
|---|---|---|
| [0][1] | pos.x pos.y | `aPosition.xy` |
| [2][3] | R.x R.y | `aTexCoordR` |
| [4][5] | G.x G.y | `aTexCoordG` |
| [6][7] | B.x B.y | `aTexCoordB` |
| [8] | col/32 | `aGridPosition.x`（ATW 双姿态插值因子）|
| [9] | 0.45 常量 | `aGridPosition.y` |
| [10..15] | R,G,B 的 2 倍拷贝 | 未使用 |

绘制时刻的 `glDrawElements` 快照与 `glBufferData` 时刻逐字节一致，
证明 dump 出来的就是真正上 GPU 的 UV。

## 三、矩阵到底做了什么

按 Java `mulMat4` 的**列主序**正确展开（代入 z=-1, w=1）：

```
proj.x = 0.499979·x - 0.047557·y + 0.498097
proj.y = 0.000000·x + 0.450520·y + 0.538028
proj.z = 0.000000·x - 0.095113·y + 0.996195
```

- `proj.z` 在 **0.90 ~ 1.09** 之间，透视除**真实起作用**（不是恒等，也不是纯仿射）
- 网格中心 (col=16,row=16) → `oTexCoord = (0.4660, 0.5378)`，正好是画面中心
- 实抓 `uMovMatrix == uMovMatrix2` 逐位相同 → `mix()` 退化为单一矩阵

## 四、"越界"是设计，不是错误

把整张网格走完链路：

```
左眼 u ∈ [-1.890, +1.606]   v ∈ [-0.760, +2.943]   881/1089 落在 [0,1]
右眼 u ∈ [-0.660, +3.031]   v ∈ [-0.713, +3.120]   879/1089 落在 [0,1]
```

越界的是**网格四角**。原厂片元着色器原文：

```glsl
if (oTexCoord.x < 0.0 || oTexCoord.x > 1.0 ||
    oTexCoord.y < 0.0 || oTexCoord.y > 1.0) {
    outputColor = vec4(0.0, 0.0, 0.0, 1.0);   // 画黑
} else {
    outputColor = texture(uTexture0, vec3(oTexCoord, eyeIndex));
}
```

即 **33×33 方形网格 + 圆形有效视野**。四角越界被画黑，形成圆外黑边。
这也解释了为什么当初用 `CLAMP_TO_EDGE` 会出现"亮带"——越界本该画黑，却去采样了边缘像素。

## 五、还有一个没定的：双通道还是单通道

```
glViewport        = 2048 × 2048 （只有这一种尺寸参与畸变）
glTexImage2D      = 2048 × 2048, ifmt=0x8058 (GL_RGBA8)
glDrawElements    = count 6144, 每次画完整块网格
glDrawArrays      = count 6144
片元 uniform      = sampler2DArray + eyeIndex
```

6144 个索引覆盖全部 2178 个顶点，且只画一次 → 一个视口里画完整块网格。
配合左眼 `pos.x ∈ [-1,0]`、右眼 `pos.x ∈ [0,1]`，**倾向"单通道：2048² 里左右眼各占一半"**。

但 `sampler2DArray + eyeIndex` 又暗示眼纹理是分层的。要最终定案，还需抓
`glBindFramebuffer` / `glFramebufferTextureLayer` / `glDrawArrays` 的视口配对。
**这是目前唯一未闭合的点**，且它不影响 getUV 这层移植正确性。

## 六、代码改动

- `Cv10GridUv`：补上左右眼双分支 + `movMatrix()` 顶点着色器复刻
- `Cv10GridUvTest`：38 条，左眼 11 个 + 右眼 11 个实测锚点
- `DistortionPass.bakeUv`：改为「getUV → movMatrix」的原厂两步
- `hvgrab.c`：
  - 去掉 1089 顶点截断
  - 新增 `glViewport`（type=15）与 `glTexImage2D`（type=16）钩子

## 七、工具

| 脚本 | 用途 |
|---|---|
| `verify_cols64.py` | 判定 cols=32/64 |
| `fit_eyeB.py` | 左右眼常数穷举，各自闭合 |
| `verify_final.py` | 双眼逐点对拍 + 走矩阵 |
| `end2end.py` | 端到端复刻 |
| `grid_raw.py` | 从原始抓包读 size/posx/posy |
| `mat_progs.py` | 按 program 分组列矩阵 |
| `tex_report.py` | 眼纹理 / 视口尺寸 |
| `draw_ctx.py` | draw 与 viewport 时间序配对 |
| `vbo_snapshot.py` | BufferData vs Draw 时刻字节对比 |
