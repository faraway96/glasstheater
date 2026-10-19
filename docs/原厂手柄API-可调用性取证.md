# 原厂手柄 API 能否直接调用 —— 代码取证：**能，且库已在 App 内**

> 对象：`libPluginProxy.so` / `libvrunityplugin.so` / `libremotevr.so`（均在 `com.vrglass.hv32` 的 `lib/arm/`）
> 方法：`readelf -sW` + `gobjdump -d -M force-thumb`
> 日期：本轮。**结论：官方设计了外部调用入口，不是封闭的。**

## 一、App 内已加载的原厂库（来自 `/proc/<pid>/maps`）

```
libPluginProxy.so              ← HVR_Android_GetController* 全套导出
libvrunityplugin.so            ← ★ 真实实现
libremotevr.so                 ← TrackingDevice / VrContext
libvrpose.so                   ← 头盔/手机姿态（**无手柄**）
libruntime_service_module.so   ← PostureFusion / ControllerThreeDoFState
libctrl3dof.so                 ← 3DoF 算法库
libWalleAlg.so / libWalleDev.so / libMobileSensor.so
libHVRSDKServerApp.so / libvrsdk.so / libxr_loader.so ...
```

## 二、★ 完整调用链（已还原）

```
HVR_Android_GetHelmet()            → 头盔对象
HVR_Android_GetControllerHandle()  → ★ 手柄根句柄
HVR_Android_GetValidControllerIndices(handle, out[16])  → 有效手柄索引
HVR_Android_GetControllerByIndex(handle, idx)           → 单个 controller 对象
HVR_Android_GetControllerPosture(ctrl, out)             → 姿态
HVR_Android_GetControllerGyroscope(ctrl, out)           → 陀螺
HVR_Android_GetControllerAccelerometer(ctrl, out)       → 加速度
HVR_Android_ResetControllerCenter(ctrl)                 → 回正
```

### 实证：`TrackingDevice::init()` @`0x20ee9`
```asm
20ef4: blx HVR_Android_GetHelmet                ; str r0,[r4,#4]  头盔
20efa: blx HVR_Android_GetControllerHandle      ; str r0,[r4,#8]  ★ 根句柄
20f06: blx HVR_Android_RegistControllerStatusCallBack
20f36: HVR_Android_GetValidControllerIndices(this+8, ...)   ; 轮询有效手柄
```

### 实证：`TrackingDevice::UpdateControllerData(int id)` @`0x219b5`
```asm
219c2: ldreq r0,[r4,#8]                      ; this+8 = 根句柄
219c4: blxeq HVR_Android_UpdateControllerData
219c8: add.w r0,r4,r5,lsl #2                 ; r0 = this + id*4
219d2: ldr   r0,[r0,#16]                     ; ★ this+16+id*4 = 第 id 个 controller 对象
219cc: add.w r1,r4,r5,lsl #5 ; adds r1,#24   ; ★ 输出缓冲 = this + id*32 + 0x18
219d4: blx   HVR_Android_GetControllerPosture(r0, r1)   ★
```

## 三、接口内部极简（纯虚表转发，零初始化）

| 接口 | 地址 | 实现 |
|---|---|---|
| `GetControllerPosture` | `0x188b7`(112B) | `r0[0]`=vtable → `vtable[+0x18]` 调用；出参 xyz **取负** |
| `GetControllerGyroscope` | `0x18967`(16B) | `vtable[+0x2c]` 尾调用 |
| `ResetControllerCenter` | `0x18889`(16B) | `vtable[+0x0c]` 尾调用 |
| `GetControllerByIndex` | `0x18ea9`(14B) | `vtable[+0x04]` 尾调用 |
| `GetValidControllerIndices` | `0x18e59`(80B) | `vtable[+0x00]` 调用 |

```asm
HVR_Android_GetControllerPosture:
  188ba: cbz  r0, ret -1              ; 空指针
  188be: ldr  r1,[r0,#0]              ; vtable
  188c0: ldr  r2,[r1,#24]             ; vtable[+0x18]
  188c4: blx  r2
  188c6: vldr s0,[r4,#8] ; vneg.f32   ; ★ x/y/z 取负
```

**`libPluginProxy.so` 是纯转发层**（`PluginProxy.cpp`）：
```asm
61b0: blx dlsym(handle, "HVR_Android_GetControllerPosture")
61c6: bx  r2                          ; 尾调用真实实现
```
它依赖仅 `libdl/liblog/libc/libm` —— **可直接 dlopen**。

## 四、`libvrpose.so` 无手柄接口（重要排除项）

```
导出：HelmetPoseGet / HelmetPoseStart / HelmetPoseStop
     PhoneControllerPoseGet / PhoneControllerPoseStart / PhoneControllerPoseStop
     Java_com_huawei_vrhandle_VrPoseJni_getHelmetPose / getPhonePose / getPhoneYaw
```
**只有头盔和手机，没有手柄** —— 印证手柄姿态不走 VrPoseJni。

## 五、可行性判定

| 问题 | 判定 | 依据 |
|---|---|---|
| 库在不在 App 内 | ✅ **在** | `/proc/pid/maps` |
| 能否 dlopen | ✅ 能 | `libPluginProxy.so` 只依赖系统库 |
| 接口是否零初始化 | ✅ 是 | 全是 vtable 转发 |
| 调用链是否完整 | ✅ 完整 | `GetControllerHandle → GetValidControllerIndices → GetControllerByIndex → GetControllerPosture` |
| 是否需要华为系统服务 | ⚠️ **待验** | `GetControllerHandle` 返回的句柄内部指向真实服务；若服务不存在可能返回空 |

## 六、下一步（实测验证）

1. 在 `hvinject3dof.c` 里 `dlopen("libPluginProxy.so")`
2. `dlsym` 四个函数：`GetControllerHandle` / `GetValidControllerIndices` /
   `GetControllerByIndex` / `GetControllerPosture`
3. 依次调用并打印返回值与输出
4. **判据**：
   - 若 `GetControllerHandle` 返回非空 且 `GetValidControllerIndices` 返回有效索引
     ⇒ **原厂 API 可用，直接拿到官方姿态（比我们自己解算更准）**
   - 若返回空/0 ⇒ 说明依赖华为系统服务，此路不通，回退到当前 accel+mag 方案

这是本轮最有价值的一条路 —— 一旦走通，就能拿到**原厂同款姿态**，
包括可能存在的陀螺数据（`GetControllerGyroscope`）。

---

# 七、★ 实测结果：API 可加载但根句柄为空（根因已定位）

## 7.1 实测（`set vapi 1`）

```
I HV32-PROBE-API: dlopen 成功: libvrunityplugin.so
I HV32-PROBE-API: dlsym: handle=0xdee5993d indices=0xdee5fe59 byIndex=0xdee5fea9
                  posture=0xdee5f8b7 gyro=0xdee5f967 accel=0xdee5f977
                  reset=0xdee5f889 update=0xdee5fe4d
I HV32-PROBE-API: GetControllerHandle() = 0x0
W HV32-PROBE-API: ★ 根句柄为空 ⇒ 依赖华为系统服务，此路不通
```

- ✅ 库能 `dlopen`
- ✅ 8 个符号全部 `dlsym` 成功
- ❌ `GetControllerHandle()` 返回 **NULL**

## 7.2 根因（`HvrApiImp::getControllerHandle` @`0x494d8`，`libvrsdk.so`）

```asm
494ee: ldr  r5,[r6,#16]         ; 已缓存的句柄
494f0: cbnz r5, 49528           ; 非空 → 直接返回
494f2: ldrb r0,[r6,#136]        ; ★ this+0x88 = 初始化完成标志
494f6: cbz  r0, 49528           ; ★ 为 0 → 返回 NULL（我们遇到的正是这条）
494f8: new 16
49508: 构造句柄对象（vtable 来自全局）
4951a: ScheduleManager::getInstance()
49522: ScheduleManager::EnableDevice(InteractionModuleType=2, options)  ★
49526: str r5,[r6,#16]          ; 缓存
```

**`this+0x88`（`HvrApiImp` 的初始化标志）为 0 ⇒ 直接返回 NULL。**

## 7.3 初始化链（已还原）

```
HVR_SetInitVariables()  @libvrunityplugin.so 0x13b00
  13b02: blx HVR::getHandle()
  13b06: str r0,[r6,#16]                     ; 填充
        ↓
HVR::getHandle()  @libvrsdk.so 0x47a24
  47a36: ldr r4,[r5,#0]                      ; 单例
  47a38: cbnz r4 → 返回
  47a3a: new(144)
  47a42: blx HvrApiImp::HvrApiImp()          ; ★ 构造（纯本地，不依赖系统服务）
  47a46: 存单例
        ↓
HvrApiImp::getControllerHandle(ControllerOptions*)
  要求 this+0x88 != 0，否则返回 NULL
```

**关键：`HVR::getHandle()` 是纯本地懒初始化，不依赖系统服务。**
缺的是上层初始化（设置 `this+0x88`，即完成 `initRender` / `initInteractive` 流程）。

## 7.4 判定与后续选择

| 项 | 判定 |
|---|---|
| 库可加载 | ✅ |
| 符号可解析 | ✅ |
| 直接调用可用 | ❌ 根句柄为空 |
| 根因 | `HvrApiImp` 未完成初始化（`this+0x88 == 0`） |
| 修复代价 | 需要走完 `HVR_SetInitVariables` → `HvrApiImp` 初始化 →
`ScheduleManager::EnableDevice(2, ...)` 整条链 |

### 两条路

**路 A（继续走原厂 API）**
需要复刻 `libvrsdk.so` 的初始化序列。风险：
- `HvrApiImp` 初始化涉及渲染/交互子系统，可能与 App 已有的 OpenXR 渲染冲突
- `EnableDevice(InteractionModuleType=2)` 需要真实 VR 服务/设备管理器
- 涉及大量未导出内部状态，容易崩

**路 B（保持现状，改进体验）** ← 已实现且可用
- 已在用 `libctrl3dof.so` + `runtime_service_module.so`（原厂算法库）
- accel+mag 解算已验证工作（姿态随真实运动变化）
- 已加限幅 + 低通改善手感

### 建议
先做**路 B 的参数调优**（限幅/低通，已加 `ptmax`/`ptsm` 旋钮），
因为路 A 的收益不确定（即便拿到原厂姿态，输入仍是同样的 accel+mag，
**没有陀螺** —— 而 `GetControllerGyroscope` 需要手柄真的上报陀螺，
这取决于固件而非 API）。

除非要确认一件事：**原厂 API 是否从别的通道拿到了陀螺**。
若要做这个判断，最小代价是路 A 的初始化 + 打印 `GetControllerGyroscope` 结果。

---

# 八、★ 按用户建议：直接看 VR 桌面用的是哪条路（已挖到）

## 8.1 VR 桌面（com.huawei.vrlauncherx）的手柄姿态调用链

`Assembly-CSharp.dll` → `Controller3Dof`（MonoBehaviour）
```
Controller3Dof
  ├─ rightHandler / leftHandler    : HVRControllerUtils 类型
  ├─ mRightController / mLeftController
  └─ LateUpdate: rightHandler.M43() → mRightController；mRightController.M39()
```
`HVRControllerUtils` 只封装**按键**（`IsAvailable` / `IsButtonDown` /
`IsButtonPressed` / `IsButtonUp`），**不含姿态**。

姿态来自 `HVRCORE.dll` 的 **`ControllerImp`**：

```
ControllerImp::GetPosture():
  call get_platform()          ← 平台判定
  ldc.i4.s 11                  ← ★ platform == 11
  br +191                      ← 不等于 11 → 直接返回默认值，**不调 native**
  ldfld mNativeHandle
  call M306                    ← HVR_Android_GetControllerPosture
```

`ControllerImp` 的完整方法表（IL 实证）：
```
GetControllerStatus   → M301
IsAvailable           → M302
ResetCenter           → 常量返回
GetControllerType     → M304
GetBatteryLevel       → M305
GetPosture            → M306   ★
GetTriggerData        → M307
GetTouchpadTouchPos   → M308
GetGyroscope          → M309   ★
GetAccelerometer      → M310   ★
IsTouchpadTouching    → M311
... 直到 M323 StopVibration
```

**每个方法都先判 `platform == 11`，只有成立才走 native。**

## 8.2 所以 VR 桌面和我们用**同一条路**

| | VR 桌面 | 我们（探针） |
|---|---|---|
| 库 | `libvrunityplugin.so` / `libvrsdk.so` | 同 |
| 入口 | `HVR_Android_GetController*` | 同 |
| 前置 | `HvrApiImp` 初始化 + `platform==11` | **缺** |
| 结果 | `mNativeHandle` 非空 | `GetControllerHandle()` = NULL |

**结论：没有"另一条隐秘的路"可抄 —— 原厂就是这条路。**
差别只在**初始化**：VR 桌面跑在华为 VR 平台环境下（`platform==11`），
且由 `HvrApiImp` 完成 `initRender`/`initInteractive` 后才拿到句柄。

## 8.3 `platform == 11` 的含义

`ldc.i4.s 11` 是 `UnityEngine.RuntimePlatform` 的枚举值比对。
`HVRControllerUtils` 里同样是 `get_platform; ldc.i4.s 11; brfalse` ——
即 **只有华为的 `RuntimePlatform` 值才走真正的 native 实现**，
否则退化为键鼠模拟（IL 里大量 `GetKey(304/303)`、`GetMouseButton(0/1/2)` 就是退路）。

这就是为什么在三星上：
- `platform != 11` ⇒ Unity 层直接走**键鼠退路**，根本不调 native
- 我们绕过 Unity 直接调 native ⇒ native 内部 `HvrApiImp` 未初始化 ⇒ 返回 NULL

## 8.4 最终判定

| 项 | 结论 |
|---|---|
| VR 桌面是否用了别的路 | **否，就是同一条 `HVR_Android_GetController*`** |
| 为什么它行我们不行 | 它跑在 `platform==11` 的华为 VR 环境，且已完成 `HvrApiImp` 初始化 |
| 我们缺什么 | ① `HvrApiImp::initRender`/`initInteractive` ② `platform==11` 的环境 |
| 能否补齐 | `initInteractive` 可尝试直接调（见 `vinit` 探针）；`platform==11` 是 Unity 层判定，**与我们无关**（我们不经 Unity） |

---

# 九、★ 路 A 最终结果：拿到句柄，但数据源依赖 Java VR 服务

## 9.1 逐层推进（全部实测）

| 步骤 | 结果 |
|---|---|
| `dlopen("libvrsdk.so")` | ✅ 成功 |
| `HVR::getHandle()` | ✅ `0xe97aabe0`（单例创建） |
| `this+0x88`（initFlag） | ✅ **= 1**（构造时已初始化，无需额外 init） |
| `HvrApiImp::initInteractive()` | ✅ 调用成功（vtable 槽位 4） |
| `getControllerHandle(NULL)` | ✅ **返回非空 `0xe923a4b0`** |
| `getValidIndices(idx, 8)` | ❌ **返回 -1，未填任何索引** |

## 9.2 关键：vtable 槽位语义修正

根句柄的 vtable（`libvrsdk.so`，符号核对）：

| 槽 | 函数 | 签名 |
|---|---|---|
| `[0]` | `ControllerHandleImp::getValidIndices` @`0x49de9` | **`(int* out, int n)`** ← 有输出参数 |
| `[1]` | `ControllerHandleImp::getControllerByIndex` @`0x49e01` | `(int idx) → obj*` |
| `[2]` | `ControllerHandleImp::registControllerStatusCallback` @`0x49ed1` | |
| `[3]` | （D0 析构等） | |

早前误判 `vtable[0]` 为无参的 `HVR_Android_GetValidControllerIndices`，
导致全 `-1`。修正签名后仍为 `-1`，说明**问题不在调用方式**。

## 9.3 真正的断点：数据源依赖 Java 层 VR 服务

`ControllerHandleImp::getValidIndices` → `ScheduleManager::GetControllerValidIndices`
→ **`HvrControllerClass::GetValidIndices` @`0x96bf5`**：

```asm
96c06: blx HvrJniClass::CallIntMethod(jmethodID, ...)      ; ★ 调 Java 方法
96c3a: blx HvrJniClass::CallObjectMethod(jmethodID, ...)   ; ★ 调 Java 方法
96c46: blx JNIUtils::JNIUtils()
96c4a: blx JNIUtils::GetEnv()
```

**最终数据来自 Java 层的 VR 服务（`HvrJniClass` → `JNIUtils::GetEnv` → Java 对象方法）。**

这解释了为什么所有索引都是 -1：**App 进程里没有可用的华为 VR Java 服务对象**
（`HvrJniClass` 的 `jmethodID` 未绑定 / Java 侧未注册）。

## 9.4 回答「需要连眼镜吗」

| 方案 | 需要什么 | 结论 |
|---|---|---|
| **路 A：原厂 API** | 骨架句柄 ✅ 已拿到；但数据来自 Java VR 服务（`HvrJniClass`） | 需要**华为 VR 服务在跑**，三星上没有 → 不通 |
| **路 B：BLE 20B 帧 + `libctrl3dof`** | **只需手柄**（BLE 已连）；眼镜**不参与手柄链路** | ✅ 已跑通（放行 100%、姿态随运动变化） |

**结论：走我们现在这条（路 B）只需要手柄，不需要眼镜。**

依据（已在代码里确认）：
- `Update3DoFPosture` 只调 `ControllerThreeDoFState::GetPosture`，
  **不碰** `VCtrlThread`（头盔）、**不碰** `SlamThread`、**不碰** `PostureFusion`
- 手柄 IMU 入口是 `ControllerThreeDoFState::PushCtrlInfo`，数据来自 BLE 20B 帧
- 眼镜只在**头盔姿态**链路上用（`libhvpose` / `HvPose.feed`），与手柄无关

⚠️ 唯一注意：`i3d 1`（3DoF 模块初始化）必须执行，它内部会 `InitModule` 建立
`PostureFusion` 单例 —— 但**不需要眼镜在线**，那只是模块初始化。
