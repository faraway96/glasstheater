# GlassTheater 3D 桌面实现方案（参考华为 VR 桌面逆向结论）

> 前置：`05_华为VR桌面逆向_3D场景与资源.md`；资产包 `assets_vr/`
> 原则：纯 GLES20 + 复用 demo 已验证的管线（SBS/VirtualDisplay/BLE 手柄），不引入 Unity

---

## 0. 选型结论

| 选项 | 判断 |
|---|---|
| Unity 重写 | ❌ 40MB 运行时，与自定义 Presentation/VirtualDisplay/IMU 路径整合成本高，解决不了任何系统层难点 |
| 纯 GLES 场景 + View-as-Texture 混合 | ✅ **推荐**：渲染件少量代码，复杂 UI 白拿 Android 工具包 |
| 纯 GLES 自绘全部 UI | 备选：设置/列表类 UI 在 GLES 里重造太亏 |

华为架构对应关系：
华为(Unity uGUI 世界空间 Canvas) → 我们(GLES 四边形 + View VirtualDisplay 纹理)
华为(EXTERNAL 贴图 phone 材质) → 我们(现有 EXTERNAL_OES 视频管线，已就绪)
华为(HVRLinePointer 射线) → 我们(手柄姿态射线 + 面板 AABB 求交)

## 1. 渲染分层（DeskRenderer，一帧内顺序）

```
1. 环境球   球面网格(48×24段) + cam20_R.png，只随视角旋转（位于无穷远）
2. 面板     圆角四边形 × N，各自纹理；开深度测试
3. 视频墙   EXTERNAL_OES 纹理（现有 drawEye3d 路径直接贴中央面板矩形）
4. HUD      电量/信号小图标（无深度）
5. 射线     LineRenderer 风格：从手柄出发的渐变细四边形条 + Gaze 圆环 sprite（最后画，关深度）
```

双目：现有 `drawEye3d` 的 per-eye MVP 流程不变，两眼各画一遍（场景 ~20 draw call，90Hz 预算 11ms 内富余）。

## 2. 场景图（刻意保持极简）

```
com.vrglass.glasstheater.desk/
  DeskScene.java      // Panel 列表 + 环境球；update(手柄姿态) + drawEye(eye, vp)
  Panel.java          // pos/quat/size/texture/state(normal|hover|active) + rayHit(Ray)
  EnvSphere.java      // 程序化球面 VBO + 向内贴图绘制（关背面剔除或反向索引）
  Ray.java            // origin(手柄) + dir(quat 旋转 -Z)
  TextCache.java      // Canvas/StaticLayout → Bitmap → GL 纹理，LruCache(str+size)
  IconLoader.java     // PackageManager.loadIcon → Bitmap → 纹理（华为 AppLauncher 同款）
  ViewPanel.java      // VirtualDisplay(size) + setView(View) → SurfaceTexture → OES
  DeskActivity2.java  // 组装场景 + 手柄输入路由
```

复用不动：`VrGlRenderer`(SBS/投影)、`ImuReader/AttitudeSolver`、`VrController`(BLE 姿态/按键)、
`DeskActivity` 的 `createVirtualDisplay/attachPresentation` 模式。

## 3. 布局参数（对齐华为观感）

| 元素 | 位置 | 尺寸 |
|---|---|---|
| 视频墙 | 正前 z=-3m | 16:9，水平占 ~70° |
| Dock | 俯角 -30°，z=-2.5m | 5 图标（库/设置/投屏/视频/返回），图标 0.18m |
| 最近应用 | 偏航 -40° | 竖列 4 项（PanelEntity0~3 同款） |
| 设置面板 | 偏航 +40° | ViewPanel 渲染普通 LinearLayout |
| 回正 | 手柄菜单键 | 视角对齐正前（RecenterCanvas 同款） |

材质：黑色 70% 半透明底 + `assets_vr/ui/background_1.png` 白圆角描边（华为 = 白圆角浮岛 + 深空间）。
hover 态：白描边亮度 ×2 或轻微放大 1.03（华为 FooterPanel BackImage/FrontImage 翻转同思路）。

## 4. View-as-Texture 要点（ViewPanel）

```java
// 已验证模式：DeskActivity.createVirtualDisplay("GlassDesk",1280,720,...)
// 差异：这里 display 尺寸 = 面板纹理尺寸(如 800×450)，density 按 160dpi 固定
SurfaceTexture st;  // GL 线程创建，onFrameAvailable 置脏标记
VirtualDisplay vd = dm.createVirtualDisplay(..., st.getSurface(), ...);
vd.setDisplayInsets? // 不需要；面板上跑 inflate(R.layout.desk_settings) 即可
// 渲染循环：st.updateTexImage() → OES 纹理 → 面板四边形
// 交互：射线命中面板 → 命中点 UV → MotionEvent 注入 View(.dispatchTouchEvent)
```

注：View 内触控交互（滑列表）二期再做，一期 ViewPanel 只展示不交互。

## 5. 交互（射线求交，无物理引擎）

```
Ray: origin=手柄世界位姿平移, dir = q_handle * (0,0,-1)
hit: 对每块面板求 t = dot(panelPos - origin, n) / dot(dir, n)
     命中点落在四边形范围内 → 取最近者 → hover
按键: 触摸板点击 = 确认（华为 HVRTouchPad 同款）；返回键 = 关面板/回正
```

面板全部朝向用户（法线 +Z），求交 30 行；手柄姿态 → 世界系遵循 demo 既有 AX_A/AX_B 轴约定。

## 6. 分期与验收

| 期 | 范围 | 代码量 | 验收 |
|---|---|---|---|
| P1 场景 | EnvSphere + 3 块静态面板 + 视频墙 + Dock 贴图 | ~400 行 | 眼镜里看到华为风桌面并播视频 |
| P2 交互 | Ray/hover/确认 + Dock 切换面板组 | ~250 行 | 射线指哪亮哪、可点击切换 |
| P3 桌面 | 应用网格(IconLoader) + 设置 ViewPanel + 回正 + 电量 HUD | ~500 行 | 能启动手机应用、调亮度/音量 |
| P4 打磨 | boot_anim 168 帧序列帧(RGBA4444)、面板渐变、翻页 | ~200 行 | 开机动画+转场对齐华为 |

## 7. 风险与对策

| 风险 | 对策 |
|---|---|
| 眼镜 IMU 未激活（激活命令未知） | 视角固定 + 手柄回正兜底；场景集中在正前 ±50°（华为本就如此）；IMU 通了只换 mQ 来源，渲染零改动 |
| 90Hz 双目吞吐 | 场景 <25 draw call；序列帧用 RGBA4444；ViewPanel 数量 ≤3，尺寸 ≤800×450 |
| OES 与普通纹理切换状态泄漏 | 分程序：OES 用现有 prog，普通纹理 prog3，绘制按层分组不交错 |
| 手柄协议尚未全通（docs/vrhandle_协议逆向.md） | P1/P2 可先用触屏/手机端模拟射线调试，协议通了即插即用 |

## 8. 资产就位清单（assets_vr/）

- `env/cam20_R.png` 环境球 → P1
- `ui/background_1.png` 白圆角面板 → P1
- `ui/Gaze_1.png`/`HVRSetCursor_1.png`/`line_render_*` 凝视点/光标/射线 → P2
- `boot_anim/*.png` 开机 168 帧 → P4
- `meshes/`（参考用，程序化几何可替代）
- Dock 图标：华为原版在 ETC2 图集未解出 → 直接自绘或用系统图标，观感无损失
