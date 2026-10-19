# REF-02 VR 眼镜标定模型：开源实现盘点与选型

> 取证日期：2026-10-19 · 证据主要来自**本机 Monado 上游源码**（`a6d31c6`），比二手资料可靠
> 回答的问题：VR 眼镜的标定/畸变模型有没有开源实现？CV10 该用哪种？

---

## 0. 一句话结论

**有开源实现，但"开源"的层次不同**：

| 层次 | 有吗 | 说明 |
|---|---|---|
| **畸变数学库**（算 UV 的函数） | ✅ **大量** | Monado 内置 7 种，OpenCV/lensfun 也有 |
| **标定工具链**（实测反推参数） | ✅ 有，但老旧 | OSVR Distortionizer 等 |
| **针对某款眼镜的现成参数** | ❌ **没有** | 每家的参数都是出厂标定/逆向得到的 |
| **OpenXR 标准畸变模型** | ❌ **不存在** | OpenXR 规范里没有畸变模型，只有 `compute_distortion` 回调 |

**核心事实**：`xrt_device.compute_distortion` 是**函数指针**，所以"用什么模型"完全由驱动作者决定。
OpenXR 刻意不标准化畸变——**这正是为什么每家都要自己做**。

---

## 0.5 ⚠️ 已被 §0.6 推翻：一个**错误的**等价性推导（保留作教训）

> **本节结论是错的，别照做。** 保留原因：这是一个"验证方法本身有缺陷"的典型案例，
> 比结论更值得记住。**正确结论见 §0.6。**

（本节 2026-10-19 补。曾一度推翻本系列前面"cardboard 拟合不出 CV10"的判断。）

### 0.5.1 实测结论

把两条公式的**归一化形式**摆在一起：

```
cardboard:  factor(r²) = 1 + k0·r² + k1·r⁴ + k2·r⁶ + k3·r⁸ + k4·r¹⁰
CV10 归一:  factor(r²) = poly(r²)/poly(0) = 1 + (c1/c0)·r² + (c2/c0)·r⁴ + (c3/c0)·r⁶
```

**这是同一个多项式族。** 精确映射只需：

```c
k0 = c1/c0 = 0.3807/0.9857 =  0.386223
k1 = c2/c0 = -0.5079/0.9857 = -0.515268
k2 = c3/c0 = 0.5304/0.9857 =  0.538095
k3 = k4 = 0
```

### 0.5.2 验证结果（本机核算）

| 验证项 | 结果 |
|---|---|
| 归一化曲线偏差（33×33 网格） | **8.882e-16** |
| **完整链路偏差**（含 MOV_MATRIX，左右眼 × 17×17） | **9.930e-16** |
| 折算到 1600px 眼缓冲 | **0.0000 px** |

**这是机器精度级别的等价。** 不是"近似"，是**同一个函数换了写法**。

### 0.5.3 为什么我之前判断错了

我此前说"cardboard 缺逐眼中心偏移"——**错**（§9.2 已纠正：cardboard 有 `offset.x` 按眼分支）。

我又说"cardboard 是纯径向，CV10 有中心偏移所以不同"——**也错**：
**CV10 的 `(su, sv)` 本身就是从畸变中心出发的线性偏移量**，
所以它同样是"以某中心为原点的纯径向"。

**唯一真正的差异是全局比例因子**：CV10 的 factor 在 r²=0 处是 `c0/(B·BASE) = 22.18`，
而 cardboard 恒为 1。**但这只是个常数倍数，被 `texture.size` 归一化掉。**

### 0.5.4 唯一不能用参数表达的：逐通道色散

cardboard 三通道输出相同（`result->r = result->g = result->b`）。
CV10 的色散实测幅度：

| r² | R 偏离 | B 偏离 |
|---|---|---|
| 0.5 | −0.70% | +0.95% |
| 1.0 | −1.09% | +1.34% |
| 2.0 | −1.88% | +2.12% |
| 3.0 | −2.67% | +2.90% |

**约 ±1~3% 的径向缩放差 → 边缘折算 8~16px 色边。**

**量级与网格插值误差（9px）相当**，是否可见需镜下判断。

### 0.5.5 修正后的结论

| 问题 | 原判断 | **修正后** |
|---|---|---|
| cardboard 能拟合 CV10 吗 | ❌ 不能 | ✅ **能，机器精度等价** |
| 需要移植 CV10 数学吗 | 需要 | **不需要**——只需改 5 个 k 系数 |
| 真正缺什么 | 中心偏移 + 色散 | **只有色散**（±1~3%，8~16px） |

**这是整个适配工作中最大的简化**：从"~200 行 C 移植"降级为"**改 5 个常数**"。

> ⚠️ **但参数链仍要修正**：`w_meters` / `screen_to_lens` 的语义错误（§9.3）
> 会让采样 UV 跑到 1.6~6.8（正常应在 [0,1]）。
> **数学等价 ≠ 参数正确**，这两件事要分开修。

---

## 0.6 ✅ 最终结论：cardboard **不能**通过调参表达 CV10（定量证明）

### 0.6.1 §0.5 的验证错在哪

§0.5 我写出"归一化后是同一个多项式族"，并验证偏差 8.9e-16。**但那个验证有致命缺陷**：

```
§0.5 的做法（错）：  给 cardboard 喂 **CV10 定义的 r²**
正确做法：           cardboard 用**它自己构造的** uv 算 r²
```

两条公式的 `r²` **含义完全不同**：

| | r² 的构造 |
|---|---|
| cardboard | `uv = screen.size·u - offset`，`r² = |uv|²` |
| CV10 | `su = (s10+cA) - P34·cu`，`r² = (su²+sv²)/B²` |

**用同一个 r² 去比对两个多项式，当然能对上**——那只证明了"两个多项式能重合"，
没有证明"cardboard 能在自己的坐标系里实现 CV10 的映射"。**这是一个循环论证。**

### 0.6.2 正确的定量结论

联合拟合 cardboard 的**全部可调参数**（`w,h,IL,S2L,k[5]` + 全局 scale）：

| 条件 | 残差 | 折算像素（1600px 眼缓冲） |
|---|---|---|
| **物理约束**（w/h/IL/S2L 均为正） | 1.61e-01 | **≈ 75.9 px** |
| 无约束（允许负宽/负眼距） | 1.42e-02 | ≈ 6.7 px（**非物理，不可用**） |
| 当前 Monado 参数 | 1.97e+00 | ≈ 926 px（严重错误） |

**即使放开物理约束，也做不到机器精度；在物理约束下最好 75.9px。**

### 0.6.3 根因：畸变中心被**绑死**，不是阶数不够

cardboard 的 `offset.x` 由源码强制推导：

```c
values->screen.offset.x = ((w_meters ∓ inter_lens_distance_meters)/2) / screen_to_lens;
```

**畸变中心的位置 = `(W∓IL)/2 / S2L`，被 `w`/`IL`/`S2L` 三个物理量锁死。**

而 CV10 的中心是独立的 `s10 + cA`：

| 眼 | CV10 中心(网格归一位置) | cardboard 中心 |
|---|---|---|
| 左 | cu = **0.5512** | cu = 0.0822 |
| 右 | cu = **0.4488** | cu = 0.9178 |

**要匹配需要矛盾的条件**：

```
系数： w/S2L  = -P34     ← w/S2L 必为正（物理宽度），-P34 为负  ✗
```

**这是结构性冲突，不是"参数没调好"。**

### 0.6.4 所以最终答案

| 问题 | **最终答案** |
|---|---|
| cardboard 一定不适配吗？ | ✅ **是**，但原因不是"多项式不够"，而是**畸变中心构造被绑死** |
| Monado 内置算法有接近的吗？ | **没有**。cardboard 是最近的一个，物理约束下仍有 75.9px 偏差 |
| 只需改 5 个常数吗？ | ❌ **不行**（§0.5 的结论作废） |

**必须写自定义 `compute_distortion`**——这不是"想要更好"，是"cardboard 结构上做不到"。

### 0.6.5 好消息：工作量仍然比预想小

虽然是自定义函数，但**几何部分可以复用 cardboard 的输入域**，只替换"如何由 (u,v) 算采样 UV"：

```c
static xrt_result_t
cv10_compute_distortion(struct xrt_device *xdev, uint32_t view,
                        float u, float v, struct xrt_uv_triplet *out)
{
    struct cv10_hmd *d = cv10_hmd(xdev);
    const struct cv10_eye_params *e = &d->eyes[view];   // s10/cA/cB

    // 1) CV10 的 su/sv（线性，中心由 s10/cA/cB 决定）
    float su = (e->s10 + e->cA) - CV10_P34 * u;
    float sv = (CV10_P4 * 0.5f - e->cB) - CV10_P4 * v;

    // 2) 径向因子（4 阶多项式）
    float r2 = (su*su + sv*sv) / (CV10_B * CV10_B);
    float k  = cv10_poly(r2) / (CV10_B * CV10_BASE);

    // 3) 逐通道色散（cardboard 做不到的部分）
    out->r.x = -su * k * cv10_disp(r2, CH_R);  // 注意负号！
    out->r.y = -sv * k * cv10_disp(r2, CH_R);
    out->g.x = -su * k;                        // G 基准
    out->g.y = -sv * k;
    out->b.x = -su * k * cv10_disp(r2, CH_B);
    out->b.y = -sv * k * cv10_disp(r2, CH_B);
    return XRT_SUCCESS;
}
```

**约 60-90 行 C**（不是 200+），因为：
- 不需要自己管网格生成（`u_distortion_mesh_fill_in_compute` 现成）
- 不需要管 FOV/视口（`u_cardboard_distortion_calculate` 那套仍可用于几何）
- 只需要实现"一个点到三个通道 UV"这个纯函数

**而且有 2178 个实抓顶点做回归对拍，精度可验证到 1e-6。**

---

## 1. Monado 内置的 7 种模型（开源，可直接用）

源码：`src/xrt/auxiliary/util/u_distortion_mesh.{c,h}`

| 模型 | 函数 | 数学形式 | 分通道色散 | 典型使用者 |
|---|---|---|---|---|
| **卡板 (Cardboard)** | `u_compute_distortion_cardboard` | 5 阶径向多项式 | ❌ 无 | 手机盒子、低成本 |
| **Vive** | `u_compute_distortion_vive` | 径向 + 各自视口 | ❌ | HTC Vive |
| **Panotools** | `u_compute_distortion_panotools` | 全景相机模型 | ❌ | 早期 OSVR |
| **NorthStar P2D** | `u_compute_distortion_ns_p2d` | **16 项二维多项式** | ❌ | North Star（开源 HMD） |
| **NorthStar Meshgrid** | `u_compute_distortion_ns_meshgrid` | **任意 UV 网格 + 双线性插值** | ❌ | 标定后拟合 |
| **Poly-3K (WMR)** | `u_compute_distortion_poly_3k` | **OpenCV 径向模型** k1/k2/k3 | ✅ 有（`channels[3]`） | Windows MR |
| **None** | `u_distortion_mesh_none` | 恒等 | — | XREAL Air |

### 1.1 两个特别有价值的

**① `u_compute_distortion_poly_3k`：直接移植 OpenCV 模型**

`u_distortion_mesh.h:195` 原文注释：

```c
/* k1,k2,k3 params for radial distortion as
 * per the radial distortion model in
 * https://docs.opencv.org/4.x/d9/d0c/group__calib3d.html */
double k[3];
```

数学（`u_distortion_mesh.c:409`）：

```c
float r2 = m_vec2_dot(pix_coord, pix_coord);
float d = 1.0f + r2 * (k1 + r2 * (k2 + r2 * k3));   // 经典 Brown-Conrady 径向
```

**而且它自带 `channels[3]`（每通道一套参数）→ 支持色散。**
这是 Monado 里**唯一现成的、与 CV10 需求最接近**的模型。

**② `u_compute_distortion_ns_meshgrid`：任意网格表**

`u_distortion_mesh.h:142`：`struct xrt_vec2 *grid[2]` + `num_grid_points_u/v`。
实现是双线性插值（`u_distortion_mesh.c:329`）。

**意义：只要能把 CV10 的采样网格导成一张表，就能直接喂给它，零数学移植。**

---

## 1.9 Oculus Rift 是什么？（背景补充）

**Oculus Rift CV1**（2016 年消费版 VR 头显）是 Facebook/Oculus 的第一代消费级 PC VR 产品。
Monado 里的 `drivers/rift/` 驱动同时支持两个型号：

| 型号 | 说明 | 源码 |
|---|---|---|
| **DK2**（Development Kit 2, 2014） | 开发者版，OLED 单屏 | `RIFT_VARIANT_DK2` |
| **CV1**（Consumer Version 1, 2016） | 消费版，双 OLED 屏 + 外置红外追踪 | `RIFT_VARIANT_CV1` |

源码注释原文（`rift_driver.c:9`）：
> `Based largely on simulated_hmd.c, with reference to the DK2 firmware and OpenHMD's rift driver.`

**它为什么对 CV10 有参考价值**：

1. **同代光学架构**：CV1 是"双独立显示屏 + 复合透镜"，与 CV10 的物理结构**同类**
   （对比 Cardboard 的"单屏 + 单片塑料透镜"）；
2. **有完整的开源畸变实现**：`rift_distortion.c` 把 Oculus 的官方模型（Catmull-Rom 样条 + 逐通道色散）
   完整复刻了，是 Monado 里**最接近真实 VR 眼镜**的参考实现；
3. **它的色散公式与 CV10 同构**（见 §2）。

**注意**：Rift 的**参数**是 Oculus 官方的（随机型固定），不能用于 CV10；
有价值的是**模型结构**和**工程做法**（逐通道、每眼独立、样条拟合）。

---

## 2. ★ 关键发现：CV10 的模型与 Oculus Rift **同构**

这是本次最有价值的发现。对比两边源码：

**Oculus Rift**（`drivers/rift/rift_distortion.c:79`）：

```c
float scale_split.x *= 1.0f + ca[0] + d2 * ca[1];   // R 通道
float scale_split.z *= 1.0f + ca[2] + d2 * ca[3];   // B 通道
```

**CV10**（`Cv10GridUv.java:107`）：

```java
dispersion(r, CH_R) = (1 + DISP_R[0]) + DISP_R[1] * r;   // R
dispersion(r, CH_B) = (1 + DISP_B[0]) + DISP_B[1] * r;   // B
```

**结构完全一样**：都是

```
最终采样 = 径向缩放(d²) × (通道偏移 + 通道斜率 × d²)
```

差异只在径向曲线的**表示法**：

| | Oculus Rift | CV10 |
|---|---|---|
| 径向曲线 | 10 段 **Catmull-Rom 样条** | **4 阶多项式** |
| 色散 | 偏移 + 斜率 × d² | 偏移 + 斜率 × r |
| 每眼独立中心 | ✅ | ✅ |
| 归一化基准 | `max_r` | `B` + `poly(1)` |

**结论：CV10 不是"特殊模型"，它就是"多项式版 Rift 模型"。**
这大幅降低了移植的心理负担和技术风险——不需要发明什么，只是换一种曲线表示。

---

## 3. 开源标定工具链（有，但要注意时代）

| 工具 | 状态 | 适用性 |
|---|---|---|
| **[OSVR Distortionizer](https://github.com/OSVR/distortionizer)** | 老旧但源码完整 | ⭐⭐⭐ 概念可借鉴（棋盘格实测 → 拟合），代码本身过时 |
| **[distortionizer-SteamVR](https://github.com/wescotte/distortionizer-SteamVR)** | OSVR 的 fork | ⭐⭐ 改 SteamVR 配置用，非通用 |
| **OpenCV `cv2.calibrateCamera` / `fisheye`** | ✅ 活跃、成熟 | ⭐⭐⭐⭐⭐ **真正实用的选择** |
| **lensfun** | ✅ 活跃 | ⭐⭐⭐ 相机镜头库，非 HMD 导向 |

**实际可用的路线**（如果要自己标定）：

```
1. 眼镜显示棋盘格 → 相机透过镜片拍摄
2. OpenCV cv2.calibrateCamera / cv2.fisheye.calibrate 反解畸变系数
3. 系数喂给 Monado 的 poly_3k（它本来就是 OpenCV 模型）
```

**但我们不需要标定**——因为 CV10 的参数已经被**逆向实抓**得到（2178 顶点、残差 1.3e-06），
比重新标定更准。**这是这个项目相对其他开源项目的独特优势。**

---

## 4. OpenXR 为什么没有标准畸变模型

这是设计使然，不是遗漏：

| 事实 | 含义 |
|---|---|
| OpenXR 规范里**没有**畸变模型 API | 只有 `compute_distortion` 回调（`xrt_device.h:680`） |
| 上游注释明确说"you are to compute and return..." | 把数学完全交给驱动 |
| `xrGetVisibilityMaskKHR` 只给"哪些像素可见" | 不是畸变 |

**所以每个 runtime 都必须自己实现**，这就是为什么 Monado 里一个驱动一个模型（16 个驱动 7 种模型）。

---

## 5. 对 CV10 的路线（**§0.5 之后成本大幅下降**）

### 5.1 修正后的推荐：**先用 cardboard + 换 k 系数**（几乎零成本）

| 路线 | 做法 | 工作量 | 色散 | 几何精度 |
|---|---|---|---|---|
| **A. cardboard + CV10 k 系数** | 修参数链 + 换 5 个 k | **极小** | ❌ 无（±1~3%，8~16px 色边） | ✅ **机器精度等价**（9.9e-16） |
| **B. 自定义 compute_distortion** | 写 C 实现逐通道色散 | ~150-250 行 C | ✅ 有 | ✅ 高 |
| **C. meshgrid 网格表** | 导出 33×33 表 | 中 | ❌ | 高 |

**现在推荐 A 打底、B 按需**，而不是一上来就 B。理由：

1. **cardboard 几何精度已经等同 CV10**（§0.5 实测 9.9e-16）；
2. 唯一差距是色散，量级 ±1~3% → 边缘 8~16px；
3. **是否可见必须镜下判断**——如果不可见，B 的 200 行 C 就是白写；
4. A 的成本是**改 5 个常数**，试错成本几乎为零。

**只有当镜下确认色边明显时，才做 B。**

### 5.2 若要做 B，实现要点（照 Rift 的结构写）

```c
// Monado 侧新增 cv10_hmd_compute_distortion
static xrt_result_t
cv10_compute_distortion(struct xrt_device *xdev, uint32_t view,
                        float u, float v, struct xrt_uv_triplet *out)
{
    // 1) 复用 cardboard 的几何 (screen.size/offset 已算好)
    u_compute_distortion_cardboard(&d->cardboard.values[view], u, v, &tmp);
    // 2) 在 tmp 基础上施加逐通道色散 (CV10 公式)
    float r2 = ...;   // 由 (su,sv) 算出
    out->r = tmp.r * dispersion(r2, CH_R);
    out->g = tmp.g;                              // G 为基准
    out->b = tmp.b * dispersion(r2, CH_B);
    return XRT_SUCCESS;
}
```

**这样只需写色散部分（~30-50 行），几何完全复用 cardboard。**
比"完整移植"便宜得多——这是 §0.5 结论带来的第二个红利。

---

## 6. 各家真机的模型对照（Monado 源码实证）

| 设备 | 用的模型 | 源码位置 |
|---|---|---|
| Oculus Rift CV1 | Catmull-Rom 10 段 + 色散 | `drivers/rift/rift_distortion.c` |
| HTC Vive | 径向 | `drivers/vive/vive_device.c:1137` |
| Windows MR | **OpenCV poly-3k + 色散** | `drivers/wmr/wmr_hmd.c:1977` |
| PSVR / PSVR2 | 各自实现 | `drivers/psvr/`, `drivers/psvr2/` |
| North Star | 16 项二维多项式 / 网格 | `drivers/north_star/ns_hmd.c:481` |
| **XREAL Air**（外接眼镜，与 CV10 同类） | **none（不做畸变）** | `drivers/xreal_air/xreal_air_hmd.c:1191` |
| OpenHMD 兼容设备 | 转发到具体模型 | `drivers/ohmd/oh_device.c:857` |
| Cardboard 类 | 5 阶径向 | `drivers/android/android_sensors.c:362` |

**★ XREAL Air 值得注意**：它和 CV10 一样是 DP 外接眼镜，Monado 对它的处理是
**`u_distortion_mesh_none`——完全不做畸变**。

原因推测（**未验证**）：XREAL Air 的光学畸变由**眼镜固件/显示链路内部**处理，
或者其光学设计足够简单（Birdbath 方案 + 高折射率镜片），
以至于 Monado 层面不做补偿也可接受。

**对 CV10 的启示**：如果 CV10 的畸变能在硬件/系统层被处理，我们也不用做。
但壳侧实测证明**必须在应用层做**（否则画面明显不对），所以 CV10 和 XREAL 不同。

---

## 7. 参考出处

- Monado 畸变实现（本机权威源）：`Vrglass_re/monado_study/monado/src/xrt/auxiliary/util/u_distortion_mesh.{c,h}`、`u_distortion.{c,h}`
- Monado Rift 模型：`src/xrt/drivers/rift/rift_distortion.c`
- OpenXR `compute_distortion` 契约：`src/xrt/include/xrt/xrt_device.h:680`
- OSVR Distortionizer：[github.com/OSVR/distortionizer](https://github.com/OSVR/distortionizer)
- OpenCV 相机标定：[Camera Calibration and 3D Reconstruction](https://docs.opencv.org/4.x/d9/d0c/group__calib3d.html)
- OpenXR 可见性掩码（非畸变）：[xrGetVisibilityMaskKHR](https://registry.khronos.org/OpenXR/specs/1.1/man/html/xrGetVisibilityMaskKHR.html)
