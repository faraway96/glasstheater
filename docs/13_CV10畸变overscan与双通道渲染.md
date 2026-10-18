# CV10 畸变移植：双通道渲染与 overscan（2026-10-18）

## 一、结论

**原厂眼缓冲带 1.28× overscan，是畸变边缘不出亮带的关键。** 补齐后顶部亮带消失（用户实机确认）。

## 二、原厂架构（hvapp32 实测，非推导）

```
prepareSwapchain(pose, viewM, projM, eye)
    ↓ 厂商自己设置 viewport
vp = 0,0,2048,2048        每眼 2048×2048 正方形 FBO
projM[0] == projM[5] == 2.272673    正方形 47.5° 投影
near = 0.1  far = 200.0   （由 projM[10]=-1.0010005、projM[14]=-0.20010005 联立反解）
```

面板 3200×1600，SBS 对半 → 每眼面板 1600×1600。
**眼缓冲 2048² / 面板 1600² = 1.28 倍 overscan。**

## 三、为什么必须有 overscan

桶形预畸变要把边缘内容**往外推**，采样点必然落到原图边界之外：

| 眼缓冲余量 | 界外采样的结果 |
|---|---|
| 1.28×（原厂） | 仍有真实内容 → 画面完整 |
| 1.00×（我们改前） | 越界被 GL_CLAMP 钳成边缘像素 → 整片拉伸 = 亮带 |

实测越界幅度（`.shots/grab_vbo2.bin` + uMovMatrix 推算）：
顶 v>1 越界 **+9.7%**，左右 u<0 / u>1 各 **5.5%**。

## 四、实施

### 4.1 每眼正方形 FBO（对齐原厂）

```java
private static int eyeSquareSide(int W, int H) {
    int s = Math.min(W, H);
    if (s > 2048) s = 2048;   // 与原厂 2048 一致
    s &= ~3;                   // 4 对齐
    return s <= 0 ? 256 : s;
}
```

渲染路径内所有 `W/H` 改为 `mRW/mRH`（视口必须与 FBO 同尺寸，否则每眼被压成竖条）。

### 4.2 overscan 渲染视场

```java
private static volatile float OVERSCAN = 1.28f;
private float renderTanHalf() {
    return (float) Math.tan(Math.toRadians(fovY()) / 2.0) * OVERSCAN;
}
private float renderFovY() {
    return (float) Math.toDegrees(2.0 * Math.atan(renderTanHalf()));
}
```

注意 **不能直接 fovY×1.28** —— tan 与角度非线性，必须走 tan 域相乘。
仅在 `CV10_DISTORT_ON == 1` 时生效，非畸变路径逐位不变。

### 4.3 网格反向缩小

渲染视场放大 k 倍后，畸变网格位置反向缩小 1/k，使可见范围仍对应 47.5°：

```java
float k = VrGlRenderer.overscan();
float sx = px / k, sy = py / k;
```

### 4.4 运行时开关

```
am broadcast -a com.vrglass.glasstheater.CV10D_OVERSCAN --ef k 1.28
```
范围 1.0~2.0，默认 1.28。

## 五、实测验证

| 状态 | 顶部 |
|---|---|
| 无 overscan（k=1.0） | 顶部亮带 / 环绕 |
| overscan=1.28 | **正常**（用户实机确认） |

## 六、踩过的坑（勿重犯）

1. **GL_REPEAT 是错的**。曾以为越界靠环绕解决 → 实测顶部出现「从底部滚上来的 Dock 图标」，
   即 v 越界被取到对边。已回退 `CLAMP_TO_EDGE`。正确做法是加大 overscan 让越界处有真实内容。
2. **uMovMatrix 的输入域是 [-1,1]**，不是 VBO 里 aTexCoord 实测的 -3.4。
   三个锚点严格线性：`M·(-1,-1,-1,1)/z=(0.042,0.080)`、`M·(0,0,-1,1)/z=(0.500,0.540)`、
   `M·(1,1,-1,1)/z=(1.055,1.097)` —— 恰好铺满 [0,1]。喂 -3.4 会得 -0.78（越界）。
   那份 -3.4 数据是 VBO 里的**另一份拷贝**（同套 UV 的 2 倍版本），不是矩阵入参。
3. **getUV 的 d 口径仍未闭合**：row=0 的 8 个实测锚点可对拍（斜率比稳定 ±0.98~1.01），
   但 row>0 时 d 涨到 10.6、多项式过冲到 p=5411，与实测差几个数量级。缺全网格数据。

## 七、取证工具（本轮新增）

`hvapp32/jni/hvgrab.c`：
- `glUseProgram` 钩子 → 维护当前 program，矩阵记录带 program id（解决 per-program location 歧义）
- `glDrawElements` 钩子 → 绘制时刻快照 attrib 布局（size/type/stride/ptr）+ VBO 实际字节
- 幂等保护 → GOT 换槽不可逆，重复安装会自递归（曾见 install=12/24/36/48，mat4 冻结）
- 必须 `--ez grab true` 从启动就装，否则赶不上 VrVBO 构造（曾差 19 秒，全静态钩子都抓不到）

记录类型：12=DRAW, 13=VBO 快照。
