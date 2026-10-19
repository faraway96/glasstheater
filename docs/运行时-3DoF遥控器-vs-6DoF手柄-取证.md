# 纠正：3DoF 遥控器**不参与**融合；融合是 6DoF 手柄的逻辑

> 对象：`apk_work/sdkserver/lib/armeabi-v7a/libruntime_service_module.so`
> 方法：`readelf -sW` 取符号 + `gobjdump -d`（Thumb）逐函数比对调用图
> ★ 本文**推翻**先前 `docs/运行时-头盔与手柄混合-取证.md` 里"遥控器也参与融合"的结论。

## 一、两个入口，两套逻辑

```cpp
ArvrRuntimeModuleManager::Update3DoFPosture(int id, HW_DEVICE_INFO*)   @0x75210
ArvrRuntimeModuleManager::Update6DoFPosture(int id, HW_DEVICE_INFO*, uint64) @0x74e60
```

## 二、调用图比对（决定性）

| 被调函数 | Update3DoFPosture（**遥控器**） | Update6DoFPosture（**6DoF手柄**） |
|---|---|---|
| `PostureFusion::Fusion` | ❌ **无** | ✅ 有 |
| `VCtrlThread::GetPosture`（头盔） | ❌ 无 | ✅ 有 |
| `SlamThread::GetPosture`（SLAM） | ❌ 无 | ✅ 有 |
| `UpdateHelmetIMUInfo` / `UpdateHelmetPos` | ❌ 无 | ✅ 有 |
| `UpdateCtrlIMUInfo` / `UpdateCtrlPos` | ❌ 无 | ✅ 有 |
| `ControllerThreeDoFState::GetPosture` | ✅ **唯一数据源** | — |
| `VrQuaternion::getEulerAngles` | ✅ 有 | — |
| `HvrJniClass::NewFloatArray/SetFloatArrayRegion/CallVoidMethod` | ✅ 有（回调 Java） | — |

**结论：混合计算（头盔+手柄+SLAM 三者融合）只发生在 6DoF 路径。
3DoF 遥控器走的是"单一姿态源 + 直接回调"的独立路径。**

## 三、Update3DoFPosture 的完整流程（代码实证）

```asm
7521c: ldr.w r0,[r0,#160]              ; this+0xA0 = jmethodID（Java 回调方法）
75222: beq   0x753a6                   ; 未设置回调则直接返回
7523e: blx   ControllerThreeDoFState::GetInstance()
75244: blx   ControllerThreeDoFState::GetPosture(vector<HandlerPose>&)   ★ 唯一数据源
75248: cmp.w r0,#-1 ; ble 0x753d2      ; 返回 <=-1 → 失败分支
75250: sub.w r4,r8,#1                  ; r4 = id-1（**1-based**，与之前实测一致）
75254: movs  r0,#84                    ; ★ 每条 pose 84 字节
7525c: mla   r0,r4,r0,r1               ; pose = base + (id-1)*84
75266: vldr  s0,[r0,#28] ; vneg.f32     ; ★ 取 y 分量并取负
7526a: vldr  s2,[r0,#32] ; vneg.f32     ; ★ 取 z 分量并取负
75272: ldrd  r1,r0,[r0,#20]            ; 取 x / w
752a8: blx   VrQuaternion::getEulerAngles(pf,pf,pf)   ; 四元数 → 欧拉角
75320: vcvt.f64.f32                    ; 打日志（行号 0x402=1026）
7535c: NewFloatArray(3)                ; 欧拉角 3 float
75372: NewFloatArray(4)                ; 四元数 4 float
75386: ldr.w r1,[r5,#160]              ; jmethodID
75392: CallVoidMethod(callback, id, euler[3], quat[4])   ★ 交给 Java
```

要点：
- 姿态记录**每条 84 字节**（与 c3d 侧 `movs r2,#84; mla` 完全一致）
- **id 是 1-based**
- 四元数 **y、z 分量取负**（坐标系镜像）
- 输出**欧拉角 + 四元数**两套，经 JNI 回调给 Java 层
- **全程不调用 `PostureFusion`**

## 四、handler 类型区分（字符串实证）

```
6DoF:  Push 6dof left imu / Push 6dof right imu
       fmt:pose@org:vr6dof
       GetVR6DofInterface
       "Device is not 6DoF Gaming Kit Par-CG012"
3DoF:  Push 3dof left imu / Push 3dof right imu
       fmt:pose@org:vr3dof
```

遥控器（CV10 配套 3DoF 遥控器）= **vr3dof** 这一套。

## 五、对 hv32 的意义（纠正）

| 先前判断 | 纠正后 |
|---|---|
| "运行时把头盔与遥控器混合" | ❌ 错。**遥控器不参与融合** |
| "GetCtrlPosture 内部先 Fusion 再返回" | ⚠️ 仅部分成立：`GetCtrlPosture(int,double,VrVector3&,VrQuaternion&)` **确实**调 Fusion（@0x75f74），但那是**6DoF 路径的姿态查询**；3DoF 遥控器走 `Update3DoFPosture` 独立路径 |
| "手柄缺陀螺所以融合失败" | 对 6DoF 成立；**对遥控器不适用** |

**遥控器真正的姿态来源就是 `ControllerThreeDoFState::GetPosture`**，
而 `ControllerThreeDoFState` 内部由 `ctrl3Dof`（`libctrl3dof.so`）用
**PushCtrlIMU 进来的 IMU 数据**解算 —— 这正是路径 B 已经验证过的那条。

## 六、待确认（下一步）

1. 遥控器的 IMU 从哪进 `ControllerThreeDoFState`：是手机 BLE 20B 帧（accel+mag），
   还是眼镜端转发的全量 IMU？→ 看 `ArvrRuntimeModuleManager::UpdateCtrlIMUInfo`
   的调用者（谁往手柄 IMU 里填数据）
2. `Push 3dof left imu` / `Push 3dof right imu` 这两个日志点的实际触发者

---

## 七、遥控器 IMU 的真实入口（已定位）

### 调用链

```
ControllerThreeDoFState::PushCtrlInfo(unsigned char* frame)   @0xc0774
  c0780: ldrb r0,[r0,#28]      ; this+0x1C 使能位（StartModule 置 1）
  c0784: beq  0xc08f8          ; ★ 未启动 → 直接返回（静默失败）
  c0790: movs r0,#96           ; HW_CTRL_INFO 结构 96 字节
  c0800: RuntimeTool::CreateVControlInfo(frame, 0, &ctrl0)   ; type=0 → 左手
  c080a: RuntimeTool::CreateVControlInfo(frame, 1, &ctrl1)   ; type=1 → 右手
  c0812: ldrb r5,[r5,#48]      ; ★ frame[0x30] = 48 = 类型字节
  c0878: ControllerThreeDoFState::PushCtrlIMU(HW_CTRL_INFO, VControlType)
  c08cc: ControllerThreeDoFState::PushCtrlIMU(HW_CTRL_INFO, VControlType)
```

### 与先前实测的交叉印证

| 本文（运行时） | 先前实测（`libctrl3dof.so`） |
|---|---|
| `frame[0x30]` = 类型字节 | `Ctrl3DofSensorEvent+0x01` = 0x30 主 / 0x31 镜像 |
| 每条 pose **84** 字节 | `GetCtrlPosture` 里 `movs r2,#84; mla` |
| `this+0x1C` 使能位 | `StartModule(7)` 后实测 `+0x1C=01` |
| `CreateVControlInfo` 换算原始计数 | 系数 `0.004788403864949942`（acc）实测一致 |

**即：遥控器的 IMU 就是从 `PushCtrlInfo` 的原始帧进来的** ——
这和路径 B 已验证的注入点**是同一个**，不需要走 6DoF 那套融合。

### 关键区别再重申

| 路径 | IMU 入口 | 是否融合 | 姿态来源 |
|---|---|---|---|
| **3DoF 遥控器** | `PushCtrlInfo` → `PushCtrlIMU` | ❌ **不融合** | `ControllerThreeDoFState` 单源 |
| 6DoF 手柄 | `UpdateCtrlIMUInfo`（在 `UpdateData`/`Update6DoFPosture` 内） | ✅ 头盔+手柄+SLAM 融合 | `PostureFusion` |

## 八、因此对「指针不跟手」的正确归因

遥控器路径**不依赖**头盔数据、**不依赖** SLAM、**不依赖**融合 —— 它只依赖：
`phone BLE 20B 帧 → PushCtrlInfo → CreateVControlInfo → PushCtrlIMU → ctrl3Dof 解算`

所以指针不跟手的原因**只能是**：
1. 20B 帧缺陀螺（物理限制，只能 accel+mag → 绝对倾斜+磁航向）
2. 或数据量纲/轴序与 `CreateVControlInfo` 的期望不符

**不是**"没参与融合"或"头盔数据缺失"。
