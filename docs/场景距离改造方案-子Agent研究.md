# 场景距离改造方案 — 子 Agent 研究（只读调研）

> 目标：把「巨幕距离」滑块（VrGlRenderer.WALL_Z）改造成真正的「视距/场景距离」，
> 让整个 3D 场景（环境球、巨幕、Dock、应用网格、HUD、所有 Panel）一起按比例远近变化，
> 并把 2D 待机页 CONTENT_SCALE 合并进同一视距概念。
>
> 本文为只读调研，未修改任何文件、未 commit、未构建。每条结论标注【已核实】/【推断】，
> 证据以 文件名:行号 给出。

---

## 一、代码事实基线（证据链）

### 1.1 视距参数现状
- `VrGlRenderer.java:279` `private static volatile float WALL_Z = 3.0f;`（默认 3.0，广播口 2.0-6.0）
- `VrGlRenderer.java:280-281` `setWallZ()/wallZ()` 单源读写
- `VrGlRenderer.java:283` `mDist = WALL_Z`（渲染线程私有副本，drawEye3d 用它）
- `VrGlRenderer.java:284-285` `mScreenDeg = DeskScene.wallScreenDeg(WALL_Z)`
- `DeskScene.java:406-409` `wallScreenDeg(z)`：幕布世界尺寸恒 3.606×2.028m，z 变→水平张角变（z=3→62°）

【已核实】WALL_Z 有 4 个消费点，且语义不同：
1. `DeskScene.java:420` `mWall = new Panel(0f,0f,-wallZ(),3.606f,2.028f,...)` — 仅巨幕 Panel 的 z
2. `VrGlRenderer.java:890` `float d = mDist` → `drawEye3d` 用 d 计算巨幕 quad 半宽/半高
3. `DeskScene.java:693-697` `updateRayAndHover` 里按 wallZ 重建 mWall 代理 Panel
4. `VrGlRenderer.java:284` `mScreenDeg` 初始值由 wallScreenDeg 反解

### 1.2 其它 Panel 硬编码（不随 WALL_Z 变）
【已核实】`DeskScene.java:412-415`：
- `mDock = new Panel(0f,-1.28f,-2.16f,1.62f,0.46f,0f,-30f)`
- `mLeft = new Panel(-1.18f,0.05f,-2.22f,0.92f,1.30f,28f)`
- `mHud  = new Panel(0f,1.05f,-2.2f,0.86f,0.13f,0f)`

【已核实】只有 mWall（:420）读 wallZ()，其余三块 z 是写死的 -2.16/-2.22/-2.2。
结论：拖滑块 → 只有巨幕后移，Dock/网格/HUD 停在 -2.2 一带不动，深度序列错乱。

### 1.3 Panel 几何与绘制
【已核实】`Panel.java:18-21` `x/y/z/w/h/yawDeg/pitchDeg` 全部 `public final`，构造后不可变。
【已核实】`Panel.java:96-105` `computeMvp()`：model = T(x,y,z)·Ry(yaw)·Rx(pitch)·S(drawW,drawH,1)，
即每个 Panel 有独立 model 矩阵（含 scale），最终 MVP = proj·view·model。
【已核实】`Panel.java:122-131` `rayHit(O,D,hit)`：用 `axes()`（:87-98，Ry·Rx 本地轴）和 `co={x,y,z}`
求交；命中点坐标 `px,py,pz = O + D·t`（:108）。

### 1.4 射线求交
【已核实】`DeskScene.java:690-715` `updateRayAndHover()`：
- :693-697 若 wallZ 变了则删除旧 mWall、按新 z 重建（Panel z final 的绕行写法）
- :700-701 `Ray.qRotInto(mHeadQ, Ray.ANCHOR, mRayO)`；`Ray.qRotInto(mHandleQ, Ray.FORWARD, mRayD)`
- :705-715 遍历 mPanels 取最近命中
【已核实】`Ray.java:9-12` 起点锚点 `ANCHOR={0.15,-0.30,-0.40}`（头系），`FORWARD={0,0,-1}`
【已核实】`Ray.java:22-28` `origin()=qRotVec(headQ,A)`，`dir()=qRotVec(handleQ,(0,0,-1))`

### 1.5 相机与投影
【已核实】`VrGlRenderer.java:223-233` `drawSceneEye`：view = Rcam(roll)·V，`s.drawEye(...)`，
**无 eyeX 平移**。
【已核实】`VrGlRenderer.java:907-918` `drawEye3d`：view = Rcam(roll)·V，其中 :913
`Matrix.translateM(Rcam,0,eyeX,0,0)`，**有 eyeX 平移**。
【已核实】`VrGlRenderer.java:948-951` 注释明确：只有 drawEye3d 有 eyeX，drawSceneEye 没有，导致 IPD 不一致。

【已核实】投影构建 `VrGlRenderer.java:168-184` `buildProj()`：
- :172 畸变开 → `renderFovY()`（含 overscan 放大），否则 `fovY()=47.5`
- :173-175 `SQUARE_FOV=true` → `Matrix.perspectiveM(proj,0,fov,1.0f,0.1,200)`（aspect 恒 1）
【已核实】`VrGlRenderer.java:152-155` `renderTanHalf() = tan(47.5/2)·OVERSCAN`，OVERSCAN=1.28（:133）

### 1.6 Cv10 钳位段
【已核实】`VrGlRenderer.java:889-905` `drawEye3d` 内：
```
890: float d = mDist;
891: float halfW = d * tan(mScreenDeg/2) * max(0.2f, mScale);
893: float halfH = halfW / aspect;
898: if (CV10_DISTORT_ON == 1) {
899:   float visHalf = d * tan(distBaseFovY()/2) / OVERSCAN;   // = d·tan(23.75°)/1.28
900:   if (halfW > visHalf) { halfW = visHalf; halfH *= visHalf/halfW; }
901: }
```
【已核实】`distBaseFovY()`（:147-149）返回 47.5（mDistFovY 默认 47.5）。故 visHalf = d·0.43975/1.28 = d·0.34356。
当 mScreenDeg 按 wallScreenDeg 反解（3.606×2.028 世界尺寸不变）时：
halfW = d·tan(screenDeg/2) = d·tan(atan(1.803/z)/2 的反函数…) —— 实际上 wallScreenDeg 保证 halfW≈1.803（半宽 1.803m，见 :402-403）。
因此 halfW ≈ 1.803（与 d 无关，世界尺寸不变），而 visHalf = 0.34356·d。
- d ≤ 5.245 时 visHalf ≤ 1.803 → halfW 被钳到 visHalf = 0.34356·d，幕布角尺寸 = 2·atan(0.34356·d/d)… 
  实际角尺寸 = 2·atan((0.34356·d)/d) = 2·atan(0.34356) = 37.94° 恒定。
- d > 5.245 时 visHalf > 1.803 → 不钳，halfW=1.803，角尺寸 = 2·atan(1.803/d) 反而随 d 减小。

【已核实】这就是事实 2 的数学根因：5.245m 内幕布角尺寸恒 37.94°，滑块无效；超 5.25m 方向相反。

### 1.7 环境球
【已核实】`EnvSphere.java:30` `RADIUS=60f`（far=200 内，近似无穷远）
【已核实】`EnvSphere.java:192-204` `draw()`：`mViewNoT[12/13/14]=0` 剥平移，只留旋转，
`mVP = proj·viewNoT`。
【已核实】`DeskScene.java:643` `mEnv.draw(vpX,...,proj,view)` — 环境球在 drawEye 里第一层绘制。

### 1.8 2D 待机页
【已核实】`StandbyView.java:401` `public static volatile float CONTENT_SCALE = 0.72f;`（范围 0.50-1.00）
【已核实】`StandbyView.java:408` `float sz = Math.min(half,h)·CONTENT_SCALE;`（onDraw 窗口直画路径）
【已核实】`StandbyView.java:439-440` `OFF_S = S`（S=1600，离屏位图 1600²）
【已核实】`StandbyView.java:471-483` `renderToOffscreen()` → 两块 1600² Bitmap
【已核实】`StandbyView.java:486-493` `drawOneEye()`：`k=OFF_S/S=1`，**离屏路径根本没乘 CONTENT_SCALE**，
即离屏位图是满幅内容，CONTENT_SCALE 只在 onDraw（:408）那条已退役的窗口直画路径里生效。

【已核实】`VrGlRenderer.java:1238-1266` `drawStandbyIntoEye()`：全屏 quad（NDC -1..1）铺满正方眼缓冲，
只做 rotDeg 面板补偿（:1256-1258），**无任何缩放/距离语义**。
【已核实】`VrGlRenderer.java:594-642` 待机分支：离屏位图→眼 FBO→DistortionPass 上屏，与 3D 桌面共用畸变。

【已核实/关键】CONTENT_SCALE 与 3D 视距是**完全不同的两条路径、两套数学**：
- 3D：透视投影，视距 d 决定「世界尺寸不变时内容张角」= 2·atan(size/d)
- 2D：正交满幅位图，CONTENT_SCALE 是「内容在 1600² 位图里画多大」的比例（画得小=位图里留白多=上屏后内容占视野小）

---

## 二、实现方式对比（4 种方案）

### 方案 A：改相机位置（view 矩阵沿 -Z 平移，等价整体 zoom）
- **改哪**：
  - `VrGlRenderer.java:223-233` `drawSceneEye`：在 `Veye` 里追加 `translateM(Rcam,0,0,0,-Δz)`
  - `VrGlRenderer.java:907-916` `drawEye3d`：同样追加 -Δz（但注意 :913 已有 eyeX 平移，顺序要定好）
  - 用 Δz = f(WALL_Z) 表达场景整体后退量
- **射线要不要同步**：**要**。相机后退等价于「世界原点不动、相机前移」，射线起点/方向是头系/手柄系，不随相机平移。
  若相机后退了、射线锚点不动，光标会画在旧世界坐标上，与面板的新屏幕位置错位。
  需同步：把 `Ray.ANCHOR`（`Ray.java:9`）或 `updateRayAndHover` 的 mRayO 沿 -Z 平移同量，或用逆变换把射线变换到相机系。
- **Cv10 47.5°/overscan**：**不破坏**。投影 buildProj 完全不动，47.5° 与 1.28 余量配对原样保留。
- **环境球**：`EnvSphere.draw`（:192-204）已剥平移，**不随相机 z 平移变化**（球心=头位、近似无穷远）。
  这是「整体 zoom」语义下环境球不动，符合预期（背景星野是无穷远，不会因相机平移而缩放）。
- **性能**：零额外几何，只改 view 矩阵两处；每帧一次 translateM，开销可忽略。
- **注意点**：
  - 相机 -Z 平移只改变「近处内容的相对大小」，对巨幕这种远距内容近似缩放，但**不是严格等比**（近 Panel 相对放大/缩小比远 Panel 明显）。
  - 若 WALL_Z 语义改成「整体场景距离」，Δz 应 = (WALL_Z - 3.0) 之类的偏移，而非绝对值——需定基准。

### 方案 B：场景整体缩放（给 Panel model 矩阵乘 scale 因子）
- **改哪**：
  - `Panel.java:96-105` `computeMvp()`：`Matrix.scaleM(mModel,0,drawW·k,drawH·k,1)` 或加一级 scale
  - 或 `DeskScene.drawEye()`（:617-656）里对 view 乘 scale——但那是整体，与 A 类似
  - 真正「Panel 各自 scale」需要在 model 层乘 k
- **射线要不要同步**：**要**。Panel 的 w/h 变 → `mDrawW/mDrawH`（:21-25 calibrateDraw）变 → `rayHit`（:102-103 用 dw/dh）求交边界变。若只 scale 绘制不 scale 几何，命中区域与显示不符。
- **Cv10 47.5°/overscan**：**不破坏**（投影不动）。
- **环境球**：EnvSphere 不走 Panel 路径（独立 draw :192），scale 不作用其上 → 环境球**不变**，与「整体场景一起变」目标冲突，需单独处理。
- **性能**：每 Panel 多一次 scaleM，可忽略。
- **缺点**：
  - Panel.z final 仍不动，纯 scale 缩放的是「面板大小」，不是「距离」——**近处面板放大后可能互相穿透/出屏**，且与「视距」直觉不完全一致（用户要的是远近，不是放大缩小）。
  - 环境球要额外 scale（但 EnvSphere 剥平移且 RADIUS=60，scale 它 = 改投影或改球半径，意义存疑）。
  - 不如 A 语义干净。

### 方案 C：把所有 Panel 的 z 乘系数（Panel.z final 改可变 + 射线同步）
- **改哪**：
  - `Panel.java:18` `z` 去掉 final，加 `setZ()`（或 scale 时重建）
  - `DeskScene.java:412-415,420` 所有 Panel 的 z 存「基准 z」，运行时按系数缩放
  - `Panel.java:122-131` rayHit 里 `co` 读的是 `z` 字段（:106），改可变后自动同步，但需保证 GL 线程读写时序
- **射线要不要同步**：z 变了，rayHit 的 `co={x,y,z}`（:106）自动用新 z，**射线本身不用改**（起点/方向是头/手柄系，与 Panel z 无关）。
  但要处理 `DeskScene.java:693-697` 那段「按 wallZ 重建 mWall」的绕行逻辑——若 z 可变，这段可删或改 setZ。
- **Cv10 47.5°/overscan**：**不破坏**（投影不动）。
- **环境球**：环境球不在 mPanels，z 系数不作用它 → **环境球不变**，与目标冲突，需单独处理（但它本就是无穷远，实际也不该随 z 缩放）。
- **性能**：可忽略。
- **缺点**：
  - Panel.z 是 `final` 且被 rayHit/computeMvp 多处读，改可变需仔细评估 volatile/线程安全（:18 是普通 final float，非 volatile；GL 线程读、service 线程写需要 volatile）。
  - 只移动 Panel 不移动相机，仍是「各面板各自改 z」而不是「整体视距」，与 A 相比语义更绕。
  - 环境球仍要单独处理。

### 方案 D：改投影 FOV（等价 zoom）
- **改哪**：`VrGlRenderer.java:168-184` buildProj 的 fov 按视距反解
- **射线**：**要同步**（FOV 变 → 屏幕点对应世界方向变，射线起点/方向虽是世界系不变，但「点到哪」的映射变了——不过射线本身是 3D 求交，与 FOV 无关，**其实不用改射线**，只影响光标在屏幕上的投影，而光标是 3D 贴面，不依赖 FOV）。
- **Cv10 47.5°/overscan**：**大概率破坏**。47.5° 是实抓 libvrsdk projM 反解（:66-99），与镜片实际视场同构；overscan 1.28 是「面板 1600 vs 眼缓冲 2048」的采样余量配对。改 fov 会：① 破坏「正方视场 + 正方视口」与镜片的匹配（:98-100）；② overscan 的采样余量语义失效（:120-132），边缘重新出现亮带/裁切。
- **环境球**：会变（投影变，球也放大缩小），但这正是「破坏光学配对」的代价。
- **性能**：可忽略。
- **结论**：**不可行/高风险**，红线。

---

## 三、Cv10 钳位段（VrGlRenderer.java:898-905）怎么处理

【已核实】钳位逻辑在 `drawEye3d` 里，针对的是「巨幕 quad」的 halfW/halfH（:890-893 计算、:898-905 钳位），
与 DeskScene 的 Panel 无关（Panel 走 `drawSceneEye→s.drawEye`，不经过这段）。

- **现状根因**：`halfW` 由 `mScreenDeg` 反解（世界尺寸 1.803m 不变），`visHalf` 由 `d·tan(23.75)/1.28` 决定，
  两者在 d 变化时此消彼长，导致 :900 的 `halfW > visHalf` 在 d≤5.245 恒成立 → 钳死到 37.94°。

- **视距改造后**：
  - 若采用方案 A（相机平移）或 B/C（场景缩放），**巨幕 quad 的 halfW 也应随场景距离一起缩放**，而不是保持 1.803m 不变。
  - 此时钳位段是否仍会把幕布钳死，取决于 halfW 的新表达式。若 halfW 改为「随视距缩放的 worldSize」，且 visHalf 也随视距变化，两者比例关系变化 → 需重新推导。
  - **建议**：钳位的本意是「巨幕别超出 47.5° 正方视场」（:894-897 注释：超出视野 37% → 画面过大）。
    视距改造后，若整体场景（含巨幕）都按视距缩放，巨幕角尺寸自然被视距控制，钳位段的「防超视野」职责可由视距上限取代。
    **倾向：保留但改条件**——把 `visHalf` 的计算从「d·tan(fov/2)/overscan」改为基于新的场景距离语义，或直接**删除/降级为 soft 上限**（当视距滑块已保证巨幕不超视野时）。

- **具体建议（三选一，按侵入性排序）**：
  1. **保留，改量**：`visHalf` 的 `d` 换成「场景基准距离」，让钳位与新距离语义一致（最小改动）。
  2. **删掉，靠视距上限**：把巨幕最大角尺寸约束放进 WALL_Z 的上限钳位（广播口 2.0-6.0 处），删 :898-905。
  3. **改成 soft**：钳位仍保留但改用渐变衰减，避免硬切。

  【推断】推荐方案 2 或 1，取决于视距滑块的新上限是否已覆盖「巨幕不超 47.5°」的约束。

---

## 四、2D 待机页与 3D 场景如何统一

【已核实】两条路径数学定义不同：
- 3D：透视投影，视距 d → 内容张角 = 2·atan(worldSize/2/d)
- 2D：正交满幅 1600² 位图，CONTENT_SCALE → 内容在位图里占比（画小=占视野小）

【已核实/关键发现】`StandbyView.java:408` 的 `CONTENT_SCALE` 只在 **onDraw 窗口直画路径**（已退役）
里用；离屏路径 `drawOneEye()`（:486-493）`k=OFF_S/S=1`，**根本没乘 CONTENT_SCALE**。
也就是说当前离屏渲染（GL 管线实际走的路径）下，CONTENT_SCALE 可能已失效——需要先确认离屏路径是否该补回 scale。

【推断】**不建议强行用同一个参数**，理由：
1. 3D 视距是「米」，物理意义是相机到内容的距离；2D 是「比例」，物理意义是内容占位图的比例。
2. 强行合并会引入一个「虚拟距离↔位图占比」的非线性映射（离屏位图是正交，没有透视），
   映射到多少度视野需要额外约定（例如「待机内容等效放在 d 米处、尺寸 S 米」），反而复杂。
3. 两条路径的消费者不同：3D 由 WALL_Z 驱动、2D 由 CONTENT_SCALE 驱动，各自独立可调更安全。

【推断】**推荐：分开两个参数，但界面合并成一个「视距」语义组**：
- 3D 用 WALL_Z（米），2D 用 CONTENT_SCALE（比例）。
- UI 上同一滑块区，滑块值映射到两个参数（例如滑块 0-1 → WALL_Z=2..6、CONTENT_SCALE=0.50..1.00），
  让用户感知「一个视距」，但底层仍是两个独立参数，各自语义精确、互不污染。
- 若一定要合并，优先把「视距」定义为 3D 的米数，2D 侧用「等效距离 → 位图占比」查表/公式换算，
  但这属于后续增强，不是必须。

---

## 五、射线/命中同步

【已核实】射线起点/方向是**头系/手柄系**（`Ray.java:9-12` ANCHOR/FORWARD），经四元数旋转到世界系
（`DeskScene.java:700-701`），**与相机 view 矩阵、与 Panel 位置解耦**。

【已核实】`Panel.rayHit`（`Panel.java:122-131`）用 Panel 的 `x/y/z`（:106 `co`）做平面求交。

分方案结论：
- **方案 A（相机平移）**：相机平移只改 view 矩阵，**世界坐标不动**，射线起点/方向也不动 →
  **射线求交本身不用改**（求的是世界系命中），但**光标贴面投影**（`DeskScene.java:789-800`）
  用 `mVP = proj·view`（:653 在 drawEye 里算），view 变了 → mVP 变了 → 光标自动跟随。
  唯一要核对的是：相机后退后，近处 Panel 的屏幕位置变了，射线指向的「旧世界点」是否还落在 Panel 上——
  因为 Panel 世界坐标没动，射线也没动，命中关系**不变**，光标仍贴对面板，只是屏幕位置随 view 变。
  **结论：方案 A 射线几乎不用改，只需确认 mVP 用的是更新后的 view（已是）。**
- **方案 B（scale Panel）**：Panel w/h 变 → mDrawW/mDrawH 变（:21-25）→ rayHit 边界（:102-103）自动跟随。
  但若只 scale 绘制不 scale 几何，需手动同步 mDrawW/mDrawH。**要同步**。
- **方案 C（改 z）**：z 变 → rayHit 的 co（:106）自动用新 z → 命中自动跟随。**要同步的是 z 字段的线程安全**（final→volatile）。
- **方案 D（改 FOV）**：射线是 3D 求交，与 FOV 无关，**不用改**，但 FOV 改会破坏光学，方案本身不可行。

【推断】无论哪种方案，**射线起点/方向公式（Ray.qRotInto）都不用改**；只有「几何量」（Panel w/h/z 或相机 view）变了才需要让 rayHit/mVP 用到更新后的值。方案 A 是唯一「几何量几乎不动、只动 view」的方案，射线同步成本最低。

---

## 六、风险清单（红线）

【已核实，一改就坏的红线】：
1. **`VrGlRenderer.java:147-149` distBaseFovY() + :87 FOV_Y=47.5**：
   47.5° 是实抓 libvrsdk projM 反解，与镜片实际视场同构（:66-99）。改它 → 光学失配，画面畸变/边缘亮带/裁切。
2. **`VrGlRenderer.java:133` OVERSCAN=1.28**：面板 1600 vs 眼缓冲 2048 的采样余量配对（:120-132）。
   改它或改 fov 都会破坏预畸变的边界外采样，边缘亮带复现。
3. **`Panel.java:18` `public final float z`**：被 rayHit（:106）、computeMvp（:98）、
   DeskScene（:694 读 mWall.z、:696 重建）多处读。改非 final 需处理 volatile/线程安全，
   且 :693-697 的「重建 Panel」绕行逻辑会失效。
4. **`DeskScene.java:412-415` 硬编码几何常量**（-2.16/-2.22/-2.2、1.62/0.46 等）：
   这些是「与已验证 hvapp32 基线一致」的深度序列（VrGlRenderer.java:269-272），乱改会破坏
   Dock/网格/HUD 的相对深度关系。
5. **`VrGlRenderer.java:890-905` 钳位段**：删错会把巨幕撑出 47.5° 视野（:894-897 注释），
   或让滑块方向再次反向。
6. **`EnvSphere.java:192-204` 剥平移**：环境球靠「清零 view 平移列」保持无穷远语义，
   若把它也纳入缩放会破坏「背景星野无穷远」的观感，需谨慎。
7. **`StandbyView.java:408 vs 486-493`**：CONTENT_SCALE 只作用于 onDraw，离屏路径没乘。
   若把 2D 视距接到 CONTENT_SCALE 却忘了离屏路径，2D 待机页大小调节会「看似生效实则无效」。

【推断风险】：
8. 方案 A 的相机 -Z 平移量若与 WALL_Z 绝对值绑定，需定基准（例如 3.0 为原点），否则默认态画面偏移。
9. 方案 C 改 Panel.z 非 final，需 GL 线程与 service 线程的可见性保证（volatile + 单源写）。

---

## 七、推荐方案与理由

**推荐：方案 A（相机沿 -Z 平移，等价整体 zoom）为主，辅以 2D 独立参数合并 UI。**

理由：
1. **不破坏 Cv10 光学配对**：投影 buildProj、47.5°、overscan 1.28 全部不动，风险最低。
2. **环境球自动正确**：EnvSphere 已剥平移（:192-204），相机 z 平移不影响它 → 背景星野自然保持无穷远，
   符合「场景远近变化时背景不动」的正确光学直觉。
3. **射线同步成本最低**：Panel 世界坐标、射线起点/方向都不动，命中关系不变；只有 mVP（:653）
   用更新后 view，光标自动跟随，几乎零额外同步。
4. **语义干净**：视距 = 相机到场景的距离，拖滑块 → 相机后退/前进 → 所有 Panel（含巨幕）一起远近变化，
   正是用户要的「视距」。
5. **改动面小**：主要改 `drawSceneEye`（:223-233）和 `drawEye3d`（:907-916）两处 view 构建，
   外加巨幕 quad 的 halfW 计算（:890-893）让它随视距缩放，和钳位段（:898-905）的条件调整。

**巨幕 quad 的配套调整**（关键，否则巨幕仍被 halfW=1.803 锁死）：
- 当前巨幕 quad 的 halfW 由 `mScreenDeg` 反解为世界尺寸 1.803m 不变（:284-285 由 wallScreenDeg 定）。
- 若相机平移实现「整体远近」，巨幕也应随场景缩放。但巨幕 quad 是 `drawEye3d` 里手写顶点（:922-926
  `-halfW,...,-d`），其 `-d` 是 mDist。若相机再平移，巨幕的「屏幕角尺寸」= 世界尺寸/(d+Δz)。
- 需把巨幕 quad 的 z 从 `-d` 改为 `-(d+Δz)`（与相机平移量一致），或把 halfW 按 (d+Δz) 重算，
  才能让巨幕与其它 Panel 一致地远近变化。

**2D 待机页**：保持独立参数 CONTENT_SCALE，UI 上合并进「视距」组（同一滑块映射两个参数）。
理由见第四节：两套数学不可硬合并，但可感知合并。

---

## 八、分步实施清单（每步可独立验证、可独立回退）

> 建议每步用 git 或 undo 快照留档，一步一验。

### 步骤 1：引入「场景距离」参数并打通相机平移（方案 A 核心）
- 在 `VrGlRenderer.java` 新增 `SCENE_Z`（或复用 WALL_Z 重命名语义），默认 3.0。
- `drawSceneEye`（:223-233）追加 `Matrix.translateM(Rcam,0,0,0,-(SCENE_Z-3.0))`（基准 3.0）。
- `drawEye3d`（:907-916）同样追加。
- **验证**：手机预览拖视距，Dock/网格/HUD 随巨幕一起远近变化，环境球不动。
- **回退**：删除 translateM 即回退。

### 步骤 2：巨幕 quad 随视距缩放
- `drawEye3d`（:890-893）halfW/halfH 与 z（:922-926 的 `-d`）改为随 SCENE_Z。
- 或让巨幕 quad 也走「相机平移 + 世界尺寸按距离缩放」的统一模型。
- **验证**：巨幕与其它 Panel 同步远近，不再被 37.94° 钳死。
- **回退**：单独还原 halfW 计算。

### 步骤 3：处理 Cv10 钳位段
- `VrGlRenderer.java:898-905`：视距上限已保证巨幕不超 47.5° 时，删掉或改 soft；
  否则把 `visHalf` 的 `d` 换成新的场景距离基准。
- **验证**：极端视距下巨幕不超视野、无边缘亮带。
- **回退**：恢复原钳位。

### 步骤 4：射线/命中回归测试
- 确认 `DeskScene.java:653` mVP 用更新后 view，光标贴面正确。
- 逐面板验证 hover/点击命中不偏移。
- **回退**：无改则无回退。

### 步骤 5：2D 待机页并入 UI（独立参数）
- 确认 `StandbyView.java` 离屏路径（:486-493）是否该补 CONTENT_SCALE（当前未乘）。
- UI 滑块同时写 WALL_Z 与 CONTENT_SCALE（映射 0-1 → 2-6m / 0.50-1.00）。
- **验证**：2D 待机页内容大小随视距滑块变化。
- **回退**：取消 UI 联动，保留两个独立旋钮。

### 步骤 6：全链路回归 + 光学实测
- 眼镜真机：确认 47.5° 不失配、无亮带、无裁切、深度序列正确。
- **回退**：整体回退到步骤 0 快照。

---

## 九、不要做什么清单

1. **不要改 `distBaseFovY()` / `FOV_Y=47.5` / `OVERSCAN=1.28`**（:147-149/:87/:133）——
   会破坏与镜片的光学同构，边缘亮带/畸变失配。
2. **不要改投影 FOV（方案 D）**——破坏正方视场与镜片、overscan 配对，不可行。
3. **不要动 `Panel.java:18` 的 final 修饰**除非有明确的线程安全方案（方案 C 才有此需求，本推荐方案 A 不需要）。
4. **不要单独移动巨幕而留其它 Panel 不动**——这正是当前语义错误的来源，改造目标就是消除它。
5. **不要删 `EnvSphere` 的剥平移**（:192-204）——环境球无穷远语义靠它，删了背景星野会随相机位移。
6. **不要把 2D CONTENT_SCALE 硬编码成「米」的视距**——两套数学不可硬合并（见第四节）。
7. **不要忽略离屏路径与 onDraw 路径的 CONTENT_SCALE 分歧**（StandbyView.java:408 vs 486-493）——
   只改 UI 不改离屏会「假生效」。
8. **不要动 `DeskScene.java:412-415` 的深度序列常量**（-2.16/-2.22/-2.2）除非有明确的重新定标——
   它们是已验证基线的深度关系（VrGlRenderer.java:269-272）。
9. **不要忘记巨幕 quad 与其它 Panel 的视距一致性**——巨幕走 drawEye3d（手写顶点）、其它走 drawSceneEye（Panel），
   两处 view 都要改且巨幕 halfW 要同步，否则「巨幕远、其它近」的错位仍在。

---

## 附：关键行号索引

| 主题 | 位置 |
|------|------|
| WALL_Z 定义 | VrGlRenderer.java:279-281 |
| wallScreenDeg | DeskScene.java:406-409 |
| Panel 构造（硬编码） | DeskScene.java:412-415 |
| mWall 读 wallZ | DeskScene.java:420 |
| mWall 重建绕行 | DeskScene.java:693-697 |
| Panel.z final | Panel.java:18 |
| Panel computeMvp | Panel.java:96-105 |
| Panel rayHit | Panel.java:122-131 |
| 射线锚点/前向 | Ray.java:9-12 |
| 射线求交调用 | DeskScene.java:690-715 |
| drawSceneEye（无 eyeX） | VrGlRenderer.java:223-233 |
| drawEye3d（有 eyeX） | VrGlRenderer.java:907-918 |
| buildProj（47.5/overscan） | VrGlRenderer.java:168-184 |
| 巨幕 quad 顶点 | VrGlRenderer.java:922-926 |
| Cv10 钳位 | VrGlRenderer.java:898-905 |
| distBaseFovY | VrGlRenderer.java:147-149 |
| EnvSphere 剥平移 | EnvSphere.java:192-204 |
| CONTENT_SCALE 定义 | StandbyView.java:401 |
| CONTENT_SCALE 使用（onDraw） | StandbyView.java:408 |
| 离屏 drawOneEye（未乘 scale） | StandbyView.java:486-493 |
| 待机纹理上屏（无距离） | VrGlRenderer.java:1238-1266 |
