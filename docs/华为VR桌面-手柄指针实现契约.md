# 华为 VR 桌面：手柄指针实现契约（逆向）

> 对象：`华为 VR 桌面_10.0.0.374.apk`（`com.huawei.vrlauncherx`）
> 载体：`assets/bin/Data/Managed/Assembly-CSharp.dll`（Unity 2018.2.21f1，Mono，可直接读元数据）
> 方法：自写 ECMA-335 解析器读 TypeDef/Field/MethodDef/Signature
> 用途：GlassTheater hv32 的「手柄当指针」按此契约实现（不臆造）

## 1. 组件拓扑（从元数据方法名还原）

```
Controller3Dof            手柄姿态来源（leftHandler/rightHandler，含 hover/click 音效）
   │  ShowController(bool) / mIsShow / mLeftController / mRightController
   ▼
HVRArmModel               手臂模拟（把手柄姿态延伸成手臂+指针朝向）
   │  m_PointerPosition / m_PointerRotation / m_WristRotation / m_ElbowPosition
   │  m_PointerTiltAngle / m_TorsoDirection / m_HandedMultiplier
   │  GetControllerRelativeOrientation(...) / GetExtentionRitio(float)
   │  UpdateControllerPosition() / UpdateShoulderDirection()
   ▼
HVRLinePointer            指针本体（射线）
   │  m_Line / m_Anchor / m_LineRenderer     射线可视化
   │  m_MaxLineDistance / m_Distance         射程
   │  m_ObjUpDir / m_ObjForwardDir           ★ 轴映射（姿态→射线方向）
   │  m_IsPointerIntersecting / m_PointerIntersection  命中点
   │  m_MeshRenderer / ShowCircle(bool)      光标圆环
   │  UpdateLineRenderPosition() / RaycastAll(byte)
   │  OnLineEnter / OnLineExit / OnLineHover 悬停事件
   ▼
HVRInputModule            EventSystem 输入模块
   │  m_LinePointers / AddLinePoint / RemoveLinePoint
   │  activePointer / processPointers / GetRaycastResult
   │  IsLeftControllerButtonDown() / IsRightControllerButtonDown() ...
   ▼
HVRGraphicRaycaster       uGUI 面板拾取（Raycast(bool,uint)）
HVRPhysicsRaycaster       3D 物体拾取
HVRRaycasterBase          两者基类
   ▼
ReticleController         光标显隐（Show()/Hide()，字段 spriteRenderer）
```

## 2. 关键设计点（可复用的结论）

### 2.1 姿态 → 射线的轴映射是**显式字段**，不是隐含约定
`HVRLinePointer` 有 `m_ObjUpDir` 与 `m_ObjForwardDir` —— 说明**手柄姿态到射线方向
需要明确的轴映射配置**。这正是我们切 `IMU_CTRL` 时缺的东西：
直接把厂商四元数当相机朝向 ⇒ 相机转到绝对方向 ⇒ 银幕出视野。

### 2.2 手柄姿态是**相对量**，不是绝对朝向
证据：`HVRArmModel.GetControllerRelativeOrientation(...)`（名字即
**Relative**Orientation）+ `m_TorsoDirection`（躯干方向作参考）+ `m_HandedMultiplier`。
即：手柄姿态要相对**头/躯干**参考系表达，指针才有稳定意义。

### 2.3 指针 ≠ 相机
`Controller3Dof`/`HVRLinePointer` 是**独立于相机的对象**：
- 相机由头显姿态驱动（`HVRCamCore`）
- 指针由手柄姿态驱动（`HVRLinePointer`）
两者**分开**。我们的做法把两者混为一谈（手柄源直接改相机），
所以一用手柄画面就跑掉 —— **这正是问题根源**。

### 2.4 交互闭环
`RaycastAll` → 命中 `m_PointerIntersection` → `OnLineEnter/Hover/Exit` →
`HVRInputModule.processPointers` → uGUI 事件 → `ReticleController.Show/Hide`。

## 3. 对 hv32 的正确实现路线

按华为契约，手柄应做成**指针**而不是**相机源**：

1. **相机仍由头显驱动**（`IMU_VENDOR` / `IMU_GLASS` 不变）——
   手柄**不接管相机**，这样"画面跑掉"从根上不会发生。
2. 新增 `HvCtrlPointer`（对应 `HVRLinePointer`）：
   - 输入：手柄四元数（路径 B 输出）+ 头显四元数
   - 轴映射：显式 `m_ObjForwardDir` 常量（对应华为字段）
   - 相对量：`q_rel = q_head⁻¹ · q_ctrl`（对应 `GetControllerRelativeOrientation`）
   - 输出：射线起点（手柄/肩部位置）+ 方向
3. 绘制：射线（线段）+ 端点光标圆环（对应 `m_LineRenderer` / `ReticleController`）
4. 命中：与银幕/面板矩形求交（对应 `RaycastAll`）
5. `回正`：重设相对参考（对应华为 `RecenterCanvas` / `ReadyResetCenterCoroutine`）

## 4. ⚠ 修正此前 hv32 实现的错误

| 此前做法 | 问题 | 按华为契约的正确做法 |
|---|---|---|
| `IMU_CTRL` 直接当**相机**源 | 手柄绝对朝向 → 相机乱转 → 画面出视野 | 手柄作**指针**，相机仍由头显驱动 |
| 无轴映射常量 | 组件朝向不对 | 显式 `m_ObjForwardDir`/`m_ObjUpDir` |
| 回正无手柄分支 | 按回正静默无效 | 重设相对参考矩阵 |
