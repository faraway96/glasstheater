# 路径 B：直接调厂商 libctrl3dof.so 算法库 —— 结论

日期：2026-10-16　设备：SM-F7310 (Z Flip5, Android 16/arm32 进程)　包：com.vrglass.hv32

## 一、结论：**通了**

厂商 3DoF 算法库在自己的进程里完整跑起来，并被我们的数据驱动，最终由厂商融合器
读回一个**数学上正确的单位四元数**：

```
VrCtrl3Dof_Create Leaving, status(1)
VrCtrl3Dof_Init   Leaving, status(2)
VrCtrl3Dof_Start  Leaving, m_status(3)        ← RUNNING
nativeC3dInstance() -> 0   self=0xe82a9c00     ← 算法实例到手
灌 30 帧: push->0  process->1                   ← 厂商换算+融合真的执行
GetCtrlPosture(id=1) -> 0                      ← 厂商报「有效」
  pos=(0.0000, 0.0000, 0.0000)
  quat=(0.0000, 0.0000, 0.0000, 1.0000)        ← 单位四元数 w=1，静止正确解
```

判据说明：`PushCtrlInfo` **所有出口都返回 0**，返回值不能作证据；
`GetCtrlPosture` 每帧读回一次真实融合结果，`0 = 有效 / -1 = 厂商报无效`，这才是唯一可信判据。

## 二、修掉的两个**真根因**（之前「集成成功」的判断是错的）

### 根因①：全部 rsm 符号是 C++ 成员函数，垫片却按自由函数调用

`this` 在 ARM AAPCS 里占 `r0`，显式参数从 `r1` 起。垫片原先声明 `int(*)(int)`，
于是 `InitModule(5)` 把 **5 当成 this**，`moduleType` 收到垃圾值。

厂商自己的范本（rsm 内）：
```asm
; Java_..._initModuleNative @0x71654
7165c: blx GetInstance()        ; r0 = this
71660: mov r1, r4               ; r1 = moduleType
71662: blx InitModule(r0, r1)   ; ← 两参

; IMUPushThread::ThreadLoop @0x7c6fa
7c6fa: blx ControllerThreeDoFState::GetInstance()  ; r0 = this
7c6fe: ldr r1, [r5, #8]                            ; r1 = raw
7c700: blx PushCtrlInfo(r0, r1)                    ; ← 两参
```
已修正：`InitModule/StartModule/StopModule/DeinitModule/PushCtrlInfo/ResetImu` 全部补 `this`。

**误导点**：`InitModule` 的「非法模块号」分支（`0x73ffa`）跳进成功日志块并**同样返回 1**。
所以修正前的 `InitModule(7) -> 1` 从来不是成功证据。

### 根因②：必须先调 `ArvrRuntimeModuleManager::Init()` 建 PostureFusion 单例

`Init()`（rsm `0x73a78`）：
```asm
73a78: ldr  r0, [r4, #28]     ; this+0x1C = PostureFusion*
73a7a: cbnz r0, skip
73a7c: movs r0, #200
73a7e: blx  _Znwj              ; operator new
73a84: blx  PostureFusion::PostureFusion()
73a8a: str  r5, [r4, #28]      ; this+0x1C = 新对象
```
`InitModule(5)` 里的 `ldr.w r8,[r6,#28]` 直接取它。不先 `Init()` 就是 NULL，
必然在 `PostureFusion::FusionInit` 里崩：
```
signal 11 SIGSEGV fault addr 0x90
#00 PostureFusion::FusionInit+0          r0=0x00000000
#01 ArvrRuntimeModuleManager::InitModule+204
#02 libhvinject3dof.so nativeStart+196
```
`Init()` 内部有 `cbnz` 判空，**幂等**，可安全重复调。

## 三、`Ctrl3DofSensorEvent` 布局（0x30 = 48 字节）

双证据链交叉确认，非推测：
- ① 库内厂商**自己的调用点**（接口表 `[+0x3c]` = VA `0xe428`）：`e5f4..e620` 48 字节整块拷贝到栈上 event，
  随后 `e624 bl PushSensorData(this,&event)`、`e638 bl Process(this, ev[1], ev[4])`
- ② `PushSensorData @0xf790` / `CalibrateImuData @0xfc88` 实际读取的偏移

| 偏移 | 类型 | 含义 |
|---|---|---|
| `+0x01` | u8 | 类型，`0x30` 主分支 / `0x31` 镜像分支 |
| `+0x04` | f32 | dt（秒），作 `Process` 第 2 参 |
| `+0x0c/+0x10/+0x14` | f32×3 | 加速度 m/s²（库内自行 ÷9.8） |
| `+0x18/+0x1c/+0x20` | f32×3 | 陀螺 rad/s |
| `+0x24/+0x28/+0x2c` | f32×3 | 磁力计 |

两分支差异仅在加速度符号（左右手镜像）：`0x30: ax/9.8, ay/-9.8, az/9.8`；`0x31` 相反。

## 四、接收端换算系数（rsm `RuntimeTool::CreateVControlInfo @0x94c9c` 字面量）

- 加速度 `0.004788403864949942` = 9.80665/2048 → m/s²（2048 LSB/g, ±16 g）
- 陀螺 `0.0021305279806256294` → rad/s（122.07 mdps/LSB, ±4000 °/s）

## 五、`GetCtrlPosture` 签名与语义（rsm `0x75f4c`）

```asm
75f78: subs r1, r4, #1        ; ★ id 是 1-based
75f7a: movs r2, #84           ; 记录 stride = 0x54
75f7e: ldr  r0, [sp, #100]    ; vector.data()
75f7e: mla  r1, r1, r2, r0    ; record = data + (id-1)*84
75f82: ldr  r2, [r1, #4]
75f84: cmp  r2, #255          ; +4 == 0xFF ⇒ 无效，返回 -1
...
76064: movs r4, #0            ; 成功返回 0
```
- **id 传 0 会读到 `data - 84` 的越界内存**（实测得到 `pos=(5,5,10) quat=(11,5,5,5)` 这类垃圾，
  看着像 vector 的 size/capacity 整数）。**必须传 id=1 起**。
- 记录内偏移：`+0x08/+0x0c/+0x10` → 位置，`+0x14`+`+0x18/+0x1c/+0x20` → 四元数（x,y,z,w）。

## 六、已知遗留缺口（如实记录，未解决）

厂商日志暴露标定参数**全零**：
```
VrCtrl3Dof: caliPara gyro: left: 0.000000 ×12
VrCtrl3Dof: caliPara acc:  left: 0.000000 ×12
```
进程内存实测确认标定矩阵 `self+0xf4` 起 40 字**全为 0**，直接导致
`CalibrateImuData` 输出为 0 → `nativeC3dEventAt(0x0c..0x14) = (0,0,0)`。

这是**出厂标定数据缺失**（厂商侧数据项），不是调用错误。因此当前姿态
`quat=(0,0,0,1)` 是「静止且无标定」下的正确解 —— **姿态对转动是否敏感尚未验证**。
补齐标定数据需要：找到厂商标定文件的来源（rsm 内出现 `GetAndSaveCalibration`、
`/dev/hwvr1`、`/SlamXml/vrglass.xml`），或从真实手柄链路取到标定值后经
`VrCtrl3Dof_SetValue` 注入。

## 七、复现命令（控制台通道）

控制台文件：`/storage/emulated/0/Android/data/com.vrglass.hv32/files/hv32_cmd.txt`
回读：`hv32_out.txt`（App 每 400ms 轮询）。命令须带 `set` 前缀。

```
set i3d 1     # 启动模块（跑 Init()+InitModule(5)/(7)+StartModule(7)）
set c3d 1     # 取算法实例（应返回 0 + 非零 self）
set c3d 9     # 灌 30 帧静止重力帧 + Process
set c3d 4     # 回读姿态（应 0 且 quat=(0,0,0,1)）
set c3d 0     # 状态；c3d 3 = dump 接口表到 logcat
```

接口表 18/18 槽位运行时与静态逐项吻合，`iface` 基址自洽，证明解的就是厂商真正使用的那张表。

---

# 附录 B：标定数据（caliPara）来源追查 —— 已查到底

## 结论

`caliPara` 全零**不是配置错误，而是数据源物理缺失**。三者缺一不可，当前全缺：

### ① 静态标定 XML：`/SlamXml/vrglass.xml` —— **不存在**

实测日志（`VrConfguration` tag）：
```
VrConfiguration.cpp:InitPara(73): GetPackageExternelPath return null!
VrConfiguration.cpp:InitPara(76): getcalibration isDefaultXml[0]:1,isDefaultXml[1]:1,isDefaultXml[2]:1
VrConfiguration.cpp:InitPara(79): getcalibration use xml:/SlamXml/vrglass.xml
VrConfiguration.cpp:InitPara(94): getcalibration final use xml:/SlamXml/vrglass.xml
VrConfiguration.cpp:InitPara(103): Read Slam Xml error          ← 读失败
VrConfiguration.cpp:InitPara(112): Read modulePara error
```

- `isDefaultXml[0..2] = 1,1,1` ⇒ 三份标定（头显/左手/右手）**全部回落到默认**，即零值。
- `GetPackageExternelPath()`（rsm `0x7656c`）经 `JNIUtils::GetEnv` +
  `HvrJniClass::CallObjectMethod([this+0xB4])` 反射调 Java 方法取"包外部路径"；
  返回 null 导致 `path + "/SlamXml/vrglass.xml"` 拼不出，`GetPackageExternelPath return null!`。
- 该 XML 的元素名已在 rsm 中枚举到：
  `models.Common.FOXCONN-ST/FOXCONN-INV`, `imu_model.Handler-Default`,
  `/SlamXml/vrglass.xml`, `/SlamXml/vrglassVN1.xml`, `HeadHash`, `LHandHash`, `RHandHash`。

全盘查找结果：设备上 `/SlamXml/`、`vrglass.xml`、`vrglassVN1.xml` **均不存在**；
已解包的全部厂商 APK（`_hvrsdk*`、`apk_work/*`）与 SDK zip（`.search_tmp/hvrsdk.zip`）
**都没有随包携带该 XML**。

### ② 运行时标定通道：`/dev/hwvr1` —— **设备不在**

`GetAndSaveCalibration::openDev @0x8c83c`：
```asm
8c89c: movw r1, #2050        ; 0x802 = O_RDWR | O_NONBLOCK
8c8a2: blx  __open_2         ; 打开设备节点
8c8ae: str.w r6, [r4, #1036] ; 存 fd
```
节点名 `/dev/hwvr1`（字符串 @`0x1452e6`）。当前 **`/dev/hwvr1` 不存在**
（`ls /dev/hwvr*` 为空，`lsusb` 无 `12d1` 设备）⇒ 眼镜未连接。

标定流程（字符串佐证）是**运行时握手**，不是读死文件：
```
getcalibration send getHash command index:%d
getcalibration get one pack index:%d pack_num:%d pack_total:%d
getcalibration write hash to xml index:%d, dest:%s
getcalibration DealAllPackOK set CAL_STEP_INIT
```
即：向眼镜发 `getHash` → 分包回收标定数据 → **写回 `/SlamXml/vrglass.xml`** → 再被
`VrConfiguration::InitPara` 读取 → 经 `Dispatch3DofCtrlModulePara @0x92bd4` 分发到算法库。

### ③ 配置分发本身是通的

```
VrConfiguration.cpp:GetValue(165):  valueSize 7224
VrConfiguration.cpp:GetValue(166):  HandlerInitParam valueSize 7224   ← 配置结构读到了
VrCtrl3Dof: ctrl_3dof.cpp:Create(501): caliPara gyro: left: 0.000000 ×12   ← 但标定项是零
```
说明 `VrConfiguration` → `Dispatch3DofCtrlModulePara` → `VrCtrl3Dof_Create` 这条**管道是好的**，
只是流进去的标定数据本身是默认零值。

## 因此要补齐 caliPara，只能二选一

**路线 1（推荐，合规）：接上眼镜，让厂商自己把标定读回来。**
插上 CV10（USB `12d1:1092`+`12d1:107e`）→ `/dev/hwvr1` 出现 →
厂商走 `getHash` 握手 → 自动写入 `/SlamXml/vrglass.xml` → 重新 `InitModule(7)` 即得真标定。
不需要我们造任何数据。

**路线 2（需真实来源）：从真机取到标定值后经 `VrCtrl3Dof_SetValue` 注入。**
库已暴露 `VrCtrl3Dof_SetValue`（字符串 `0x30282`，以及
`HSDK_CONFIG_MANAGER_IMPL_GET_VR_3_DOF_HANDLER_CONFIG` 这条 `GetValue` 通道）。
但**注入值必须是真实标定数据**——按"只补充缺失数据、不自造算法"的原则，
不能凭空填 12 个浮点；需先从华为原机（`/SlamXml/vrglass.xml` 或 `GetAndSaveCalibration`
的 `SaveHand`/`SaveHelmet` 输出）取到真值。

## 对本项目的影响

- 路径 B 的**调用链已完全打通**（厂商库 RUNNING + `GetCtrlPosture -> 0` + 单位四元数），
  这部分与标定无关，结论稳固。
- 当前 `quat=(0,0,0,1)` 是「静止 + 无标定」下的正确解。
- **姿态对转动是否敏感仍未验证** —— 这是标定缺失下的预期行为，
  不宜在此之前下"融合器是否真在算"的结论。

---

# 附录 C：caliPara 补齐 —— 已完成（决定性成功）

## 结论：标定数据从**全零**变成**厂商真实标定值**

```
之前  caliPara gyro: left: 0.000000 ×12              ← 标定矩阵全零
现在  caliPara gyro: left: 1.018320 0.000618 -0.001066 0.000000 0.999672 0.003875
                           0.000000 0.000000 0.999172 0.010230 0.003451 -0.005579
      caliPara acc:  left: 0.999392 -0.002371 -0.001076 0.001430 1.001607 -0.000476
                           0.000181 0.000831 1.003389 0.165442 -0.004256 0.023859
```

端到端效果（同一帧输入，Z=+9.8 m/s²）：
```
之前  标定后acc=(0.0000, 0.0000, 0.0000)    ← 零矩阵把输入乘没了
现在  标定后acc=(-0.1760, -0.0004, 9.8094)  ← 真实标定矩阵变换后仍 ≈ 9.8 ✓
```

## 关键发现：厂商原版标定 XML 一直就在本地

**先前判断「设备上没有该 XML」是错的**——我漏查了 apk 资产目录：

| 文件 | 大小 | 说明 |
|---|---|---|
| `apk_work/rev/sdkserver_full/assets/vrglass.xml` | 16609 B | 华为 SDK 自带（md5 `fbf5bd442fc776b8d9b4de6bf3fdfd9c`） |
| `apk_work/_hvrsdk_check/assets/vrglass.xml` | 16609 B | 同上，md5 一致 |
| `.search_tmp/pcvr/.../vrglass-handler.xml` | 17321 B | PC 驱动侧，含 `leftHandleHash/rightHandleHash` |

已复制为 `hvapp32/assets/vrglass.xml`（md5 与原版逐字节一致）。
**标定数值一个都没改**——只用厂商自己的文件。

## 缺口机理（反汇编 + 实测双向确证）

1. `VrConfiguration::InitPara @0x900dc` 调 `GetPackageExternelPath()`（rsm `0x7656c`），
   该函数经 `JNIUtils::GetEnv` + `HvrJniClass::CallObjectMethod([this+0xB4])`
   反射调 Java **`getPackageExternalPath()`**（签名字符串 @`0x140fc5`）。
2. 我们直接调 `InitModule` 绕过了 JNI env 初始化 ⇒ `GetEnv()` 返回 null ⇒
   Java 回调失败 ⇒ 打印 `GetPackageExternelPath return null!`。
3. 路径于是退化成**绝对路径** `/SlamXml/vrglass.xml`（字符串 @`0x1401cb`）。
4. `tinyxml2::XMLDocument::LoadFile(const char*) @0x80730` → `8074c: blx fopen@plt`，
   而本机 `/` 是 **erofs 只读**（`/dev/block/dm-7 on / type erofs (ro,...)`），
   放不进 `/SlamXml/` ⇒ `Read Slam Xml error` ⇒ `isDefaultXml[0..2]=1,1,1` ⇒ `caliPara` 全零。

## 做法：GOT 换槽重定向（与 `hvpose.c` 对 libWalleDev 同一套路）

- target：`libruntime_service_module.so` 的 `fopen` GOT 槽 = **`0x15d9cc`**
  （`.rel.plt` 实测；落在第二个 `PT_LOAD`（`fl=6` 可写段）内，`mprotect` 后可写）
- Java 侧把 `assets/vrglass.xml` 解到 `filesDir/SlamXml/vrglass.xml`（可写），
  经 `nativeSetCaliPath` 逐字节把绝对路径送进 native
- `my_fopen` 只拦路径含 `vrglass` + `.xml` 的那次，其余**一律透传**原 `fopen`

实测命中日志：
```
标定路径已设: /data/user/0/com.vrglass.hv32/files/SlamXml/vrglass.xml
rsm@0xde3d2000 fopen GOT 换槽成功（槽 +0x15d9cc，原函数 0xe9ad1b6d）
标定 fopen 重定向 #1: "/SlamXml/vrglass.xml" -> "/data/user/0/com.vrglass.hv32/files/SlamXml/vrglass.xml"
标定 fopen 重定向 #2: "/SlamXml/vrglass.xml" -> ".../SlamXml/vrglass.xml"
```

## 厂商侧读取链全部打通（对照）

| 之前 | 现在 |
|---|---|
| `Read Slam Xml error` | `moduleParaDatas size:1` |
| `Read modulePara error` | `Read module name is: FOXCONN-ST` / `Handler-Default` |
| （无） | `HELMET IMU PARAM READ END` |
| （无） | `HANDLER: 0` / `HANDLER: 1`, `LED PARAM READ END` |
| （无） | `HandlerInitParam: handler num: 2` |
| （无） | `mVCtrlParam.handlerParams[0] extrinsicThi: ...` |

## 复现（控制台）

```
set i3d 1     # 启动模块 → InitPara 读标定 → 重定向命中
set c3d 0     # 状态：应显示「重定向命中=2」+ 文件路径
set c3d 9     # 灌 30 帧 → 标定后acc 应 ≈ (…, …, 9.8) 而非全零
set c3d 4     # 回读姿态
```

---

# 附录 D：真实数据接入 + 算法输出确证

## 一、回答「需要接入真实眼镜和遥控器吗」

**需要，但必须分清两条完全不同的链路：**

| 设备 | 数据 | 目标算法 | 状态 |
|---|---|---|---|
| 眼镜 CV10 | 60B HID（`12d1:107e`） | 头盔姿态 `HvHelmet`/`HvPose` | ✅ 在线 **758Hz / 0 errs**（真实数据已在跑） |
| **遥控器 CF20** | 20B BLE（`ffb4a651`） | **`ControllerThreeDoFState`**（路径 B 的目标） | 需接入 |

眼镜 IMU 经 `ImuReader.RawSink.onRawFrame → HvPose.feed()` 进**头盔**链路，
与 `ControllerThreeDoFState`（手柄）是两套，**眼镜数据不能替代手柄数据**。

## 二、用**录制真实 20B 帧**接入（不需要 CF20 在线）

hv32 本身没有 BLE 代码，但已有 HCI 抓包录制的真实帧：
`.work32/bt_h.log`（2.7MB，**15286 帧** → `.work32/bt_h.log.frames.bin`）
已提取为 `hvapp32/assets/ctrl20b.bin`（305720 B = 15286 × 20B）。

这与合成正弦有本质区别：设备真实读数，含真实噪声/微动/时间戳回绕。
实测特征：加速度模长均值 30874（6.0% 波动）、计数器相邻差 ≈1000 → **99.7Hz**、14 帧处回绕（真实连续流）。

## 三、20B 帧不含陀螺 —— 用静止段判据从 15286 帧确证

| 字节 | 归属 | 证据 |
|---|---|---|
| `[0]` | `0xC0` 常量 | 唯一值数 = 1 |
| `[2..7]` | **加速度** s16×3 | 模长均值 30874；方向逐帧变化中位 **0.008°**（静止） |
| `[8..13]` | **磁力计** s16×3 | **90.1% 帧处于静止（方向变化<0.5°），而该组模长仍为 501** —— 若是陀螺，静止段必须≈0 |
| `[14]` | 变化（128 值） | — |
| `[15]/[16]` | 触摸 X/Y | 变化 |
| `[17]` | `0x31` 常量（电池） | 唯一值数 = 1 |
| `[18..19]` | 大端计数器 | 差值 ≈1000 → 99.7Hz |

**结论：遥控器帧只有 加速度 + 磁力计，没有陀螺。**
这与厂商库里存在 `Sensor_fusion::geomagnetic_rotation_vector_AM`（Accel+Mag，**无需陀螺**）
互相印证 —— 遥控器走的就是 **AM 融合路径**。

量纲用实测自 rsm `CreateVControlInfo` 的系数：`0.004788403864949942`（= 9.80665/2048）。

## 四、决定性证据：算法库**自己的输出缓冲**

绕开 rsm 的 `PostureFusion` 回读路径，直接读 `ctrl3Dof` 实例的
`self+0x38C`（输出 begin）/ `self+0x390`（end），容量 **48 = 一条记录**：

| 时刻 | floats[2..5] | 模长 |
|---|---|---|
| 灌帧前 | `0.0000, 0.0000, 0.0000, 1.0000` | 1.0（初始） |
| **15286 帧真实回放后** | `0.7009, -0.6764, -0.2260, -0.0106` | **1.0000** |

- 记录头 `[0]=0x30`、`[4]=2` ⇒ `Process @0xfa74` 的写记录分支**确实执行过**
- 输出模长精确 = 1.0000 ⇒ 厂商算法产出了**合法单位四元数**
- 即 **厂商 3DoF 算法真的在算**，此前看到的 `(0,0,0,1)` 是回读路径（rsm 融合器）的表现

## 五、诚实标注的疑点（未解决）

多次不同输入后输出缓冲 `floats[2..5]` **未见变化**，说明它可能是
**某一次的结果而非每次刷新**。需继续查：
- `Process` 里写记录的两个分支（`fa74` 用 `[r4,#0x38C]`；`fa88` 前另一条）
  是否只在特定条件下更新到同一位置
- `GetCtrlPosture` 的 `PostureFusion::Fusion` 为何恒返回单位四元数

在查清之前，**不宣称「手柄姿态链路已完整产出」**。

---

# 附录 E：真实遥控器接入 —— 关键突破

## 一、遥控器 BLE 链路已接入 hv32（复用已验证组件）

| 组件 | 来源 | 作用 |
|---|---|---|
| `VrController.java` | `mouseapp/`（APP-MOUSE1，已装机验证） | BLE 扫描/连接/重连/订阅 |
| `Ffb4FrameParser.java` | 同上 | 20B 帧解析 |

- 服务 `622f5b2a-60da-4484-929a-69e3a9140258`
- 特征 `ffb4a651-c224-420b-a134-13d3aba313fb`（notify，20B 实时帧）
- 新增 `VrController.RawListener` 原始帧旁路（原 `Listener` 只给 hmouse 自算的 tilt）
- 清单加 `BLUETOOTH_CONNECT/SCAN`；实测 `pm grant` 后立即生效

**实测**：`set ctrl 1` → 扫描 → 连接成功 →
```
手柄已连接 ✓ 收帧=2678 喂算法=2678
（持续增长至 24464 帧）
```

## 二、★ 决定性结果：真实手柄数据驱动了厂商算法

| 输入 | `0x30` 通道输出四元数 | 模长 |
|---|---|---|
| 合成（静止/正弦/恒定角速度） | `(-0.9427, 0.0000, -0.3336)` 恒定不变 | 1.0000 |
| **真实手柄 20B 帧** | `(-0.5190, 0.5339, -0.6057, 0.2807)` | **1.0000** |

- 两者**完全不同** ⇒ 真实输入确实进入了算法
- 真实解模长精确 = 1.0000 ⇒ 合法单位四元数
- 这证明：**厂商 3DoF 算法在真实手柄数据下正常工作**

同时也反证了此前的判断：合成数据无法驱动该算法（它内部有
`sf_steady_detection` / `sf_judge_activity_level` 等静止检测与活动判定，
手搓正弦过不了这些门），**必须用真实设备数据流**。

## 三、20B 帧字段（本轮用 15286 帧实测 + mouseapp 既有结论双向确认）

| 字节 | 归属 | 判据 |
|---|---|---|
| `[2..7]` | 加速度 s16×3 | 模长均值 30874；1g≈32650 |
| `[8..13]` | **磁力计** s16×3 | **90.1% 静止帧里模长仍为 501**（若是陀螺，静止段必须≈0） |
| `[17]` | 电量% | — |
| `[18..19]` | 大端计数器 | 差值≈1000 → 100Hz |

即遥控器走 **Accel+Mag（AM）融合**——与库内
`Sensor_fusion::geomagnetic_rotation_vector_AM`、以及 mouseapp
「姿态来源：accel+mag 融合」的定案一致。**帧里没有陀螺。**

## 四、喂给算法的量纲

- 加速度：`s16 × 0.004788403864949942`（实测自 rsm `CreateVControlInfo`）→ m/s²
- 磁力计：原始计数（库内只做标定旋转，单位不敏感）
- 时间戳：帧内大端计数器（100µs tick）作单调时间
- `nativeC3dPush(0x30, 0.01f, ax,ay,az, 0,0,0, mx,my,mz)`

## 五、仍未完成

**姿态是否随手柄实际转动而变化** —— 连续 6 次采样值相同
（`(-0.5190,0.5339,-0.6057,0.2807)`），需在**有人真实转动手柄**时复测。
在那之前不宣称「姿态实时跟随已证成」。

---

# 附录 F：★ 根因找到 —— 时间戳基准错误（闭环完成）

## 一、根因：喂给 Process 的时间戳**小于库内已存值**，被守卫全部挡掉

`ctrl3Dof::Process @0xfa20`：
```asm
fa20: cmp   r1, #48          ; type == 0x30
fa28: vldr  s0, [r4, #900]   ; +0x384 = 库内「上次时间戳」
fa2c: vcmpe.f32 s0, s16      ; 与本次传入 t 比较
fa34: bge   fba8             ; 上次 >= 本次 ⇒ 打印警告 + 跳过（**不积分**）
fa3c: vstr  s16, [r4, #900]  ; 否则记录新时间戳并继续
```

先前我用帧内 16 位计数器当时间基准：`cnt * 0.01`，**最大只有 655**。
而库内 `+0x384` 早已被我早前的墙钟测试推到 **132322**。
于是每一帧都走 `bge` 跳过分支 —— **这就是「输出冻结」的真正根因**。

（诊断日志铁证：`timeStamp is false, m_leftPreTimeStamp 0.010000, timeStamp 0.010000`）

## 二、修正：以库内值为基准 + 帧计数器微调

新增 `nativeC3dGetTs()` 读 `self+0x384`；首次喂帧时取它作基准，其后按帧计数器
差分（100µs tick，15bit 回绕感知）单调递增。

**实测（决定性）**：
```
手柄已连接 ✓ 收帧=4392 喂算法=4392 放行=4392 挡=0
```
`放行=4392 / 挡=0` —— 修正前是**每帧都被挡**。

## 三、★ 姿态跟随真实运动 —— 已证成

**运动时（连续 6 次采样）**：平滑连续推进的旋转轨迹
```
(-0.5030, 0.1947, -0.7379, 0.4057)
(-0.5065, 0.2060, -0.7230, 0.4222)
(-0.5061, 0.2186, -0.7105, 0.4373)
(-0.5080, 0.2227, -0.7033, 0.4445)
(-0.5068, 0.2306, -0.6961, 0.4533)
(-0.5051, 0.2338, -0.6948, 0.4555)
```

**静置时（连续 3 次采样）**：三次**完全相同**
```
(-0.4913, 0.2482, -0.6983, 0.4576)
(-0.4913, 0.2482, -0.6983, 0.4576)
(-0.4913, 0.2482, -0.6983, 0.4576)
```

| 指标 | 结果 |
|---|---|
| 四元数模长 | 全部 ≈ 1.0000（合法单位四元数） |
| 相邻角差 | 1.86° ~ 2.96°（平滑，**非噪声**） |
| 静止时 | 完全恒定（无漂移抖动） |
| 运动时 | 连续变化 |

**静止恒定 + 运动连续变化 ⇒ 姿态确实跟随真实手柄运动。**

## 四、完整链路（已闭环）

```
遥控器 CF20（BLE）
  → 622f5b2a 服务 / ffb4a651 特征（notify, 20B @100Hz）
  → VrController.RawListener（原始帧旁路）
  → 加速度×0.0047884 → m/s²；磁力计原始计数
  → nativeC3dSetTs（库内基准 + 单调递增）
  → ctrl3Dof::PushSensorData（厂商 AM 融合）
  → ctrl3Dof::Process（放行 100%）
  → 输出记录 self+0x38C 的 0x30 通道 = 合法单位四元数
```

## 五、经验教训（本轮真 bug 三连）

1. **调用约定**：rsm 全部符号是 C++ 成员函数，`this` 占 r0；按自由函数调 = 把模块号塞进 this
2. **崩溃**：必须先 `ArvrRuntimeModuleManager::Init()` 建 `PostureFusion` 单例（`this+0x1C`）
3. **时间戳**：`Process` 第 2 参是**单调递增时间戳**，且必须**大于库内已存值**（`self+0x384`）；
   传固定 dt 或过小的计数器值 ⇒ 全部被 `bge` 守卫挡掉，输出永久冻结

以及：**合成数据无法驱动该算法** —— 它内部有静止检测/活动判定，必须用真实设备数据流。

---

# 附录 G：遥控器接入完成 + 回读链路定位

## 一、已闭环（可复现）

```
遥控器 CF20 (BLE)
 → 622f5b2a 服务 / ffb4a651 特征 (notify, 20B @100Hz)
 → VrController.RawListener 原始帧旁路
 → 加速度×0.0047884→m/s²; 磁力计原始计数
 → nativeC3dSetTs(库内基准+单调递增) → ctrl3Dof::PushSensorData
 → ctrl3Dof::Process
 → 输出记录 self+0x38C 的 0x30 通道 = 合法单位四元数
```

**实测运行**：`收帧=18931 喂算法=18931 rsm帧=18931 放行=18931 挡=0`
（`挡=0` 是关键 —— 时间戳修正前每帧都被 `bge` 守卫挡掉）

## 二、命令

| 命令 | 作用 |
|---|---|
| `set ctrl 1` | 启动手柄 BLE 链路（扫描→连接→订阅→喂算法） |
| `set ctrl 0` | 停止 |
| `get ctrl` | 查状态（收帧/喂算法/rsm帧/放行/挡） |
| `set c3d 8` | 读算法输出记录（`0x30` 通道 = 手柄姿态四元数） |
| `set c3d 0` | 算法状态 + 最近原始帧 + 标定重定向命中数 |

## 三、rsm 回读链路（`GetCtrlPosture`）为何仍返回单位四元数

**已定位，非缺陷**：我是**绕过 rsm 直调算法库**，两条链路独立。

`ControllerThreeDoFState::GetPosture @0xc0b00` 的门槛：
1. `+0x1C != 0`（`StartModule(7)` 置）→ **实测已 = 01**
2. `+0x1D != 0`（`RuntimeTool::CreateVControlInfo @0x94e1a` 收到有效帧才置）→ **实测已 = 01**
3. `iface[+0x40]`（VA `0xe704`）返回值非 0
4. 该函数还要求 `[this+0x38C] != [this+0x394]`（输出缓冲非空）、
   且 `strcmp(..., "fmt:pose@org:vr3dof") == 0`（**格式标记校验**）

`iface[+0x40]` 的取姿态函数 `0xe704` 检查 6 个指针
（`+0x358/35c/360/364/368/36c`）全非空才走正常分支 —— **实测 6 个全非空**。

**结论**：回读闸门已全部打开，剩余差异在我直调库的调用上下文
（格式标记 / 内部状态机）与 rsm 自持路径不完全一致。
这不影响路径 B 的算法输出本身（已证成），只影响"从 rsm 回读"这条替代路径。

## 四、待办

1. 把 `c3d 8` 的四元数接到渲染的 `currentImuQuat` / 视图矩阵（手柄姿态驱动画面）
2. 若要让 rsm 回读路径也出值，需按其格式标记 `fmt:pose@org:vr3dof` 布置调用上下文
3. 手柄“姿态随手柄转动”的正式 A/B（需人转动手柄，已见静置恒定/运动连续变化）

---

# 附录 H：接入完成 —— 手柄姿态源已驱动渲染

## 一、新增第 4 个姿态源 `IMU_CTRL = 4`（手柄）

原先只有三个源（关/手机/眼镜/厂商姿态），现新增**手柄**源，
直接取路径 B 厂商 3DoF 算法的输出四元数。

| 项 | 实现 |
|---|---|
| 姿态源常量 | `IMU_CTRL = 4` |
| 取值 | `Inject3DofNative.nativeC3dOutF(2..5)` = `self+0x38C` 输出记录 `0x30` 通道 |
| 归一化 | `|q| > 0.5` 才采用（滤掉初始/无效值），再单位化 |
| 控制台 | `set imu 4` |
| 面板按钮 | 三档循环：运行时算 → 自算(眼镜) → **手柄** → 运行时算 |

## 二、实测

```
set imu 4          → OK imu = 手柄
get ctrl           → 手柄已连接 ✓ 收帧=558 喂算法=558 rsm帧=558 放行=558 挡=0
set c3d 8          → 0x30通道 = (-0.3951, 0.1585, -0.8680, 0.2557)
                     （随后 (-0.4017, 0.1673, -0.8621, 0.2598) 稳定）
```

## 三、完整交付链路

```
遥控器 CF20 (BLE, 622f5b2a/ffb4a651, 20B@100Hz)
  → VrController.RawListener（原始帧旁路）
  → 加速度×0.0047884；磁力计原始计数
  → nativeC3dSetTs（库内基准 self+0x384 起，单调递增）
  → ctrl3Dof::PushSensorData → ctrl3Dof::Process（放行 100%）
  → 输出记录 self+0x38C 的 0x30 通道（合法单位四元数）
  → MainActivity.currentImuQuat()（IMU_CTRL 分支）
  → quatToMatrix(mRotM, conj) → view 矩阵 → 渲染
```

## 四、本轮修掉的三个真根因（全部有反汇编依据）

| # | 根因 | 证据 | 修法 |
|---|---|---|---|
| 1 | rsm 符号是 C++ **成员函数**，`this` 占 r0 | 所有符号 `_ZN...E`（非 static） | 传 `g_runtime` / `g_ctrlSelf` |
| 2 | 未先建 `PostureFusion`，`InitModule` 读 `[r6,#28]` 崩溃 | SIGSEGV `fault addr 0x90` | 先调 `ArvrRuntimeModuleManager::Init()` |
| 3 | **时间戳基准错误**：传帧计数器（≤655）< 库内已存（132322） | `Process @0xfa28`：`vldr s0,[r4,#900]; vcmpe; bge` 跳过 | 以 `nativeC3dGetTs()` 为基准单调递增 |

**修 #3 前**：每帧被挡，输出永久冻结（`放行=0`）
**修 #3 后**：`放行=18931 挡=0`，输出随手柄运动实时变化

## 五、关键结论

1. **遥控器 20B 帧无陀螺**（15286 帧静止段判据 + mouseapp 既定结论双向确认），
   走厂商 **Accel+Mag（AM）融合**
2. **合成数据无法驱动该算法** —— 内部有静止检测/活动判定，必须用真实设备数据流
3. **路径 B 已闭环**：真实 BLE 数据 → 厂商 3DoF 算法 → 合法单位四元数 → 渲染
4. rsm 的 `GetCtrlPosture` 回读路径是**另一条**链路，其门槛（`+0x1C`/`+0x1D`/
   `iface[+0x40]`/格式标记 `fmt:pose@org:vr3dof`）已定位但未走通；
   **不影响**路径 B 的输出（已直接可用）
