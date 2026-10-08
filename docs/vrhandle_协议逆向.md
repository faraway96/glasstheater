# 华为 VR Glass 3DoF 手柄私有 GATT 协议逆向

> 目标: `com.huawei.vrhandle` v10.0.1.345 (`classes.dex`)
> 方法: androguard 直接读 Dalvik 字节码(此版本 `m.get_source()` 不可用,逐指令分析)
> 辅助脚本: `apk_work/rev/dumpdex.py`(方法 dump / 字符串 / 类列表)、`apk_work/rev/xref.py`(交叉引用)
> 日期: 2026-02

---

## 0. 核心结论(终版,2026-10-08)

1. **私有 GATT 通道 = `[serviceId][commandId][TLV...]`**(TLV 大端 varint,tag bit7=嵌套):只承载 OTA/电量/错误码/连接管理。
2. **FFB4 notify(ffb4a651)= 手柄实时流,20B 全字段定标(§12/§15/§16)**:
   `[0]`按键掩码(0xC0|bit0扳机保留|**bit1触摸接触**|bit2音量−|bit3音量+|bit4Home|bit5返回) · `[1]`未知 · `[2..7]`加速度 i16 LE(±1g FS 实锤, 32735±111=1g) · **`[8..13]`=磁力计 XYZ(非陀螺, §16 判决)** · `[15]`=触点X `[16]`=触点Y(0,0=离手) · `[17]`=电量% · `[18..19]`=BE16 计数器
3. **帧内无角速度** → gyro 积分 3DoF 在手机直连链路物理不可用(§16/§17 积分判别终审);App 指针定稿 = 触摸拖动 + 加计倾斜 + 磁偏航(文档 00 §2)。
4. 眼镜回传给华为 SDK 的老格式报告含压缩 gyro int8——那来自手柄↔眼镜私有链路的全量 IMU,与 FFB4 是两条独立通道(§3.8/§14.8)。

---

## 1. 通道与特征

| 项 | 值 | 方向 | 用途 |
|---|---|---|---|
| Service | `622f5b2a-60da-4484-929a-69e3a9140258` | | 私有服务 |
| Char `233827e4` | `233827E4-09CC-45A4-A59B-4D024138CBBE` | App→手柄 Write | 命令/OTA 数据下行(`t0.s5->j`, `s5.b2()` 写入,带 10ms 重试/500ms 忙等) |
| Char `233827e5` | `233827E5-09CC-45A4-A59B-4D024138CBBE` | 手柄→App Notify | 上行帧(e5)。`T1()` → msg(arg1=1) |
| Char `ffb4a651` | `ffb4a651-c224-420b-a134-13d3aba313fb` | 手柄→App Notify | 第二上行。`T1()` → msg(arg1=2),**app 不解析,经 M2 直通 VR 应用** |

Notify 分发链(已验证):
`s5.T1 → s5$d msg(what=1, arg1=通道号) → p0.d.j(DeviceInfo, len, data, src) → VRHandleService.M2`

**M2 分发**(25 条指令,完全还原):
```
src==1 (BLE):  j1.w0(data) → j1.z0() 解析      // 本文档主角
src==1 或 3 :  f.j(info, len, data, src)       // 原始帧经 AIDL 直通 VR 应用 (com/huawei/vrhandle/f)
src==3 (USB):  只直通,不进 j1                  // USB 数据格式在 sdkserver 侧解析
```

---

## 2. 内层 TLV 编码规范(r0.h5 / s0.h / s0.i)

从 `h5.c()` / `h5.d()`(78/62 条指令)逐指令还原:

```
TLV 元素 := tag(1B) len(varint, 大端base128) value(len 字节)
tag    : bit7 (0x80) = 1 → value 是嵌套 TLV 消息(递归);低 7 位 = tag 号
len    : 变长,每字节高 7 位为数据,MSB=1 表示还有后续字节
         ★ 大端序: value = b0<<14 | b1<<7 | b2 (b0 是最高位组) —— 与 protobuf 的小端 varint 相反!
         最多 4 个长度字节 (超过返回 null,解析中止)
value  : 原始字节。叶子字段的值以 hex 字符串形式在 Java 层流转 (k2.d: bytes→大写HEX;
         解析时 Integer.parseInt(hex,16) / Long.parseLong —— 即多字节标量一律【大端】)
```

解析结果类:
- `s0.i`:`b()`=叶子字段列表(`s0.h{tag_hex, type, value_hex}`)、`a()`=嵌套消息列表
- 访问方式:`i.b().get(n).a()`=tag hex、`.b()`=value hex → `parseInt(hex,16)`

帧进入解析前的统一处理(`r3.C([B, int skipHexChars)`):
`k2.d(data)` 全帧转大写 hex → `substring(skip)` 砍掉前 skip 个字符(skip=4 砍 2 字节头 [svc][cmd];skip=6 砍 3 字节)→ `h5.c()` 解析 TLV。

> 验证抓包提示:任何 notify 抓到后,去掉前 2 字节,剩下的按上面 TLV 手解即可对上。

---

## 3. 上行帧字节布局(notify,e5 通道)

### 3.1 帧分发总表(`j1.z0` + `a0$a.a`)

| 帧 `[b0][b1]` | 处理器 | TLV 起点 | 含义 | 置信度 |
|---|---|---|---|---|
| `[09][03]` | `A0→r3.d0→e0→J→L` | data[2:] | **OTA ACK/流控**(见 3.2) | 高 |
| `[09][05]` | `A0→r3.f0→g0→H0` | data[2:] | **OTA 传输总长度**(见 3.3) | 高 |
| `[09][06]` | `A0→r3.k0→y0` | data[2:] | **电池状态应答**(见 3.4) | 高 |
| `[09][07]` | `A0→r3.i0→B0` | data[2:] | **设备错误码**(见 3.5) | 高 |
| `[09][09]` 或 `[09][xx]→a0层 data[1]==0x7F` | `a0.z→F→r3.y` | data[3:] (skip=6) | **OTA 结果状态**(tag 0x13+0x7F) | 中 |
| a0层 `data[1]==0x01` | `a0.B→G→r3.B→A` | data[2:] | **OTA 参数应答**(见 4.1) | 高 |
| a0层 `data[1]==0x02` | `a0.A→H→r3.a0→b0` | data[2:] | **OTA 状态应答**(tag4+0x7F) | 高 |
| `[01][11]` | `x0→r3.c0` | data[2:] | **电量百分比应答**(见 3.6) | 高 |
| `[09][xx]` 且 `data[2]==0x7F` | (忽略) | | 心跳/占位帧,仅打日志 | 中 |

注:a0 层(`La1/a0$a;`)是 VR 应用经 AIDL(`com/huawei/vrhandle/e`)与 service 交互后,由上行帧回调驱动的一层分发;`data[0]` 未检查,只按 `data[1]` 分流。

### 3.2 帧 `[09][03]` — OTA ACK / 流控

`r3.e0()` 解析 → `s0.a`:

| TLV tag | 类型 | 写入 | Java 语义 | 说明 |
|---|---|---|---|---|
| `0x01` | bytes(变长) | `s0.a.d(List<Integer>)` | **ACK 位图**。每字节展开 8 个 bit,**每字节内 LSB 在前**(`r3.Z`: `Integer.toBinaryString` 后 `StringBuffer.reverse()`),按包序排列,1=该包已收到 | 重发判定:L() 里 bit==0 的包才重发 |
| `0x02` | uint32 BE (parseLong) | `s0.a.e(long)`→`J` 取 `(int)` | `L(offset, ...)` 的 **offset 参数**:本次(重)传起始文件偏移 | |
| `0x03` | uint32 BE (parseLong) | `s0.a.f(long)`→`J` 取 `(int)` | `L(..., total, ...)` 的 **total 参数**:本次要求发送的总字节数 | |

`j1.L(offset, total, ackBits)`(77 条指令,完整还原)——OTA 分包发送器:
```
chunkSize = MTU - 9            // g=otaUnitSize(来自F0参数,即协商后的单元大小)
packets   = total / chunkSize (+1 if 余数)
for i in 0..packets-1:
    len = min(chunkSize, total - sent)
    若 offset+total-sent > 文件长度 → 回调 g(104004, "ota transfer abnormal"),终止
    chunk = file[offset + sent .. +len]
    if seq > 255: seq = 0                       // 8bit 序号回绕
    if ackBits[i] == 0:  发送 O(seq, chunk)      // 只补发未确认的包
    sent += len; offset += chunkSize(循环内)
最后 G0() 重置 OTA 超时看门狗
```
`j1.O(seq, chunk)` → 命令 `09 04`(见 §4.2)。

进度计算(`j1.J`):`pct = j / m * 100`,`j`=已发送字节游标、`m`=总长(来自 9/5 帧),回调 `p0.h.q(pct)`。
**注意**:9/3 的 tag1 位图是 OTA ACK,不是按键掩码(初看极易误判,L() 的文件分片逻辑是铁证)。

### 3.3 帧 `[09][05]` — OTA 传输总长度

`r3.g0()` → `s0.b`:

| TLV tag | 类型 | 写入 | 语义 |
|---|---|---|---|
| `0x01` | uint64 BE | `s0.b.c(long)`(field b) | **未使用**(无 getter,死字段,推测预留) |
| `0x02` | uint64 BE | `s0.b.b(long)`(field a) | **总字节数** → `j1.m`(double),H0() 同时置 `o=true`(传输进行中标志) |

`j1.H0`:`m==0` 直接返回;否则进度分母生效。

### 3.4 帧 `[09][06]` — 电池状态应答

`r3.k0`(取**第一个叶子** value → `parseInt(hex,16)` → `j1.y0(v)`):

| 值 | 行为 |
|---|---|
| `0` | 回调 `p0.h.i(0)`(推测:电池异常/未充电状态)→ 回发 `[09][06]`(空 payload,`E0()`) |
| `1` | 回调 `p0.h.i(j1.i)`(i=DeviceRestartTimeout*1000,推测复用)→ 回发 `[09][06]` |
| 其它 | 忽略,仅日志 |

同时 `y0()` 置 `o=false`(结束 OTA 进行中标志)、取消 msg6 定时器。

### 3.5 帧 `[09][07]` — 设备错误码

`r3.i0`(第一个叶子 → int)→ `j1.B0(code)`:
```
code == 100000 (0x186A0)  → 成功,忽略
code != 100000            → 回调 p0.h.g(code, "device abnormal"),置 p=true(连接判死,后续 z0 全部短路)
```

### 3.6 帧 `[01][11]` — 电量百分比

`j1.x0`:要求 `data[1]==0x11`,否则整帧忽略。
`r3.c0`(第一个叶子 → `parseInt(hex,16)`)→ `j1.k`(默认值 10)。
`j1.c0()` 把 k 拼进字符串上报(供 IPC 查询电量)。

> 下行查询命令未在本 APK 内发现构造点(见 §4.5 推测)。

### 3.7 FFB4 帧布局(100Hz 实时 IMU+按键流)★活体抓包 2990 帧实测 + 静态交叉

> ⚠️ **本节为历史推测版,已被 §12 终审定标(双会话 3669 帧事件窗分析)取代/修正**,要点:
> [1]/[14]=**磁力计两轴**(★§14.8 磁铁试验终审, 推翻「电容基线」说)、**[15]=触摸板X / [16]=触摸板Y**(0=空闲哨兵, 抬手 ~0.25s 后清零)、[17]=电量%、[18..19]=帧时间戳(非 [16..19] u32)、轴归属 b15=X。下表保留作推断过程记录。

**消费路径已钉死**:s5.T1(arg1=2) → M2(info,len,data,src=2) → **`f.j(...)` AIDL 直通 VR 应用 → native runtime 解析**。
已穷尽手机侧四个 APK 的 Java(vrhandle jar 全量 / sdkserver dex / launcher dex / vscreen dex)+ 全部 native 库的 UUID 二进制搜索:**无任何 FFB4 解析代码**——按键/IMU 语义定义在手柄固件与眼镜端 runtime,手机上只有搬运工。

| 偏移 | 类型 | 含义 | 置信度 |
|---|---|---|---|
| `[0]` | u8 | **按键掩码**:恒 `0xC0` 基础位 + bit5/4/3/2/0 = 5 个键;**位语义已由 SDK 框架层钉死**(见 §3.8):bit0=触摸板按下(trigger)、bit2=音量−、bit3=音量+、bit4=Home、bit5=返回;bit1=confirm(本手柄保留);bits6/7=恒定位(推测 valid/连接标志) | **高(实测+框架对照)** |
| `[1]` | u8 | **磁力计轴(8bit)**(§14.8 磁铁实验终审;早期"温度"说已否决) | 高(磁铁响应实测) |
| `[2..3]` | int16 **LE** | accel X(1g ≈ 32650 → ±4g 量程) | 高(实测) |
| `[4..5]` | int16 LE | accel Y | 高(实测) |
| `[6..7]` | int16 LE | accel Z | 高(实测) |
| `[8..13]` | 3×i16 LE | **磁力计 XYZ(非陀螺!§16 积分判别+90° 往返记忆实验终审)**;拿动/磁铁/姿态变化即变, 静止=稳定偏置向量 | 高(双实验) |
| `[14]` | u8 | 未知噪声(触摸/非触摸均 26..94) | 低 |
| `[15]` | u8 | **触摸板触点 X**(0-255;实测滑动单调扫掠) | 高(活体+实现双验证) |
| `[16]` | u8 | **触摸板触点 Y**(0-255;0,0 未严格成立——抬手后保持最后值 ~0.25s 再清零) | 高(活体+实现双验证) |
| `[17]` | u8 | 电量 %(实测 53-62) | 高(多会话) |
| `[18..19]` | u16 **BE** | 计数器(每帧 +1001/+2002, 随连接参数 50/100Hz 变) | 高(实测) |

**★触摸滑动实现链(反编译可见部分,回答"滑动怎么实现/是否走蓝牙")**:
1. **坐标在蓝牙数据帧内**(非 HID 事件):老格式 `extractRawData` 铁证——触点 [15]=X、[16]=Y(u8 0–255),`touched = ([15]!=0 || [16]!=0)`,(0,0)=未触摸;字段名 thumbstickX/Y 是 6DoF 摇杆复用,3DoF 手柄即触摸板;
2. **滑动=消费端 native 坐标差分**:`libHvrApi.so` 导出 `hvrControllerIsTouchpadSwipeUp/Down/Left/Right`、`hvrControllerGetTouchpadTouchPos`、`hvrControllerIsButtonNearTouch/Touching/LeaveTouch`(电容 near-touch 概念);`libPluginProxy.so` 导出 `HVR_Android_GetControllerTouchpadTouchPos`、`HVR_Android_IsControllerTouchpadTouchDown/Up/Touching`、`HVR_SetTouchPad`;
3. SDK 服务 Java 层数据来自 native:`ArvrRuntimeModuleManager.getControllerData` → `updateInfoNative(id,3,0)` → `mBtnInfo[]`(ControllerData 缓存);
4. **注意勿混淆**:`PhoneController.processMoveEvent` 的 "swipe up, home down" 是**手机屏当遥控**的分区手势(区域1=触摸板/2=返回/上滑=Home),与手柄无关;
5. FFB4 新格式 [14..15] 的字节级解析器不在手机侧(眼镜端 runtime native),`'Hvr_press_touchpad'` 字符串存在于 3.5.0.82 dex 池但仅被 native 引用。

**FFB4 触摸验证法(一次抓包钉死 [14]=X / [15]=Y)**:左→右划看 [14] 单调 0→255;上→下划看 [15] 单调;手指离板看 [14]=[15]=0;按住(bit0=1)同时滑动看坐标连续变化。

**[1] 的静态验证结论**:无 FFB4 解析代码可对照(消费方在眼镜端 native)。验证法:加热/冷藏手柄看 [1] 是否 0.1°C 梯度慢变。
- 按键对号:已由 SDK 框架位定义钉死(§3.8),无需再实测对号(可复核)。

> **E5「零帧」答疑(静态铁证)**:E5 是事件驱动的管理通道,j1/a0 的全部下行命令集 = OTA 组 + 电量组 + 9/3 回显,**不存在"解锁数据流"的握手命令**。FFB4 的 100Hz 流在 CCCD 订阅后自动发出,无需任何 E4 命令。想让 E5 出数据:发 `09 09 01 01 01`(OTA 准备,看 `09 01` 能力应答)或 `09 06`(电量查询)。
>
> **按键相关代码不存在于手机 vrhandle 侧**(穷举验证):vrhandle jar 无按键类(E5 帧处理器只有 OTA/电量,9/3 已证明是 OTA ACK);sdkserver 的 `vrtouch` AIDL(`IInputEventListener.onKeyEvent/onPointerEvent`、`IVrTouchManager.setPhoneControllerMode`)是**手机屏当触摸板**通道,与手柄无关;launcher=Unity 宿主、vscreen=XR 渲染器,均无 GATT UUID。
> ★**后续在 华为VR SDK服务 3.5.0.82 的 assets/hvrframework.dex 中找到框架层按键定义,见 §3.8。**

### 3.8 ★SDK 框架层补漏(华为VR SDK服务_3.5.0.82.apk → assets/hvrframework.dex)

用户提示后全量解包 hvrsdkserverapp 3.5.0.82(66.8MB),在 **`assets/hvrframework.dex`**(622KB,此前从未分析)发现**控制器框架**:

```
com/huawei/hwvrexternaldevice/interactive/controller/ButtonType   — 按键名常量表
com/huawei/hwvrexternaldevice/interactive/controller/ControllerData — 标准手柄状态 Parcelable
com/huawei/vrframework/DefaultController    — 默认手柄控制器(含 20 字节帧解析器!)
com/huawei/vrframework/{PhoneController, ThirdPartyController, VrControllerManager}
com/huawei/hwvrexternaldevice/interactive/IHWVRInteractiveDevice — 查询式 AIDL
```

**按键位语义(`DefaultController.extractRawData([B)` 203 条指令逐条还原)**——与 §3.7 实测 5 键完全对齐:

| 帧[0] 位 | CtrlData 字段 | 语义(3DoF 手柄) |
|---|---|---|
| bit0 (`0x01`) | `trigger=1.0` | **触摸板按下** |
| bit1 (`0x02`) | `confirm` + `thumbstick` | 本手柄未使用(6DoF 保留) |
| bit2 (`0x04`) | `volumeDec` | **音量−** |
| bit3 (`0x08`) | `volumeInc` | **音量+** |
| bit4 (`0x10`) | `home` | **Home** |
| bit5 (`0x20`) | `back` | **返回** |
| bits6/7 (`0xC0`) | 未解析 | 恒 1,推测 data-valid/连接标志 |

**`extractRawData` 解析的 20 字节报告**(★用户确认 VR Glass 眼镜 = CV10 → 这不是"旧手柄格式",而是 **CV10 眼镜端 ROM VRHandleService 把手柄 FFB4 raw IMU 融合后(官方 WalleAlg)输出给 SDK 框架的现役报告**;与 §3.7 的 FFB4 同为 20 字节但布局不同):

| 偏移 | 类型 | 含义 |
|---|---|---|
| `[0]` | u8 | 按键掩码(上表) |
| `[1..2]` | int16 **BE** | rotation_x = raw/32767 |
| `[3..4]` | int16 BE, **取负** | rotation_y = −raw/32767 |
| `[5..6]` | int16 BE, **取负** | rotation_w = −raw/32767 |
| `[7..8]` | int16 BE | rotation_z = raw/32767 |
| `[9..11]` | **int8**(带符号字节) | acc xyz = raw×16/127 (**±16 g**) |
| `[12..14]` | int8 | gyro xyz = raw×2000/127 (**±2000 dps**) |
| `[15]` | u8 | thumbstickX = raw/255 |
| `[16]` | u8 | thumbstickY = raw/255;且 [15]==0&&[16]==0 → thumbstick_touched |
| `[17]` | int8 | batteryLevel |
| `[18..19]` | — | 未解析 |

**数据链(bind action 铁证)**:框架 `bindService` 绑定 **action `com.huawei.vrhandle.service.vrdeviceservice`** → `IVRHandleServiceAidl.getControllerData(I)[B` 返回 20 字节帧 → `extractRawData` → `CtrlData`(四元数+IMU+按键)。**本机 vrhandle 10.0.1.345 无此接口**(dex 中无 `getControllerData`)→ 该闭环在**眼镜端 ROM 的 vrhandle** 上:FFB4 raw IMU(§3.7)→ 眼镜端服务(WalleAlg 融合,§6)→ 老格式 20 字节报告 → 框架。

**结论**:两代硬件两种 20 字节报告。手机侧 vrhandle 10.0.1.345 的 FFB4 = **raw IMU 流**(自己融合);SDK 框架消费的是**融合后四元数报告**(眼镜端产出)。自研 App 读 FFB4 后需自行做 IMU 融合(或只做 3DoF 水平指向:accel 归一化 + gyro 积分,参 §6 libWalleAlg 思路)。

---

## 4. 下行命令序列(写 233827e4)

两条通路最终都到 `s5.b2([B)`(setValue + writeCharacteristic,失败 10ms 后重写,写忙则 500ms 等待):
- **service 内部**:`j1.D0(cmd)` → `t0.l8.p2` → 查 identify 对应连接 → `l8.D→Q1→l→P1` → `d3.B1` 入队(handler msg1)→ `d3.D1/E1` → `s5.b2`
- **VR 应用 IPC**:`com/huawei/vrhandle/e.n(cmd)`(AIDL)→ `VRHandleService$f.n → L0 → W2` → `l8.p2`(同上)
- `d3.E1`:payload >20 字节时**按 20 字节分片**逐包写(默认 MTU 场景);`commandType==3` 时按 `d3.j` 间隔直写

### 4.1 OTA 完整命令时序(还原自 a0/j1 全链)

```
[VR应用 IPC e.d(...)] 请求升级 (文件路径, MD5?, DataOtaParameters, 回调)
   │
   ▼
① 手柄 → App:  09 01 <TLV: OTA能力参数>          (a0$a: data[1]==1 → r3.B → DataOtaParameters)
      tag 0x01: uint64 BE  ackEnable        (==1 → j1.n=true: 9/3 帧回显模式开)
      tag 0x02: uint64 BE  otaInterval      (包间隔 ms, 推测)
      tag 0x03: uint32 BE  otaUnitSize      (→ j1.g, 每包 chunkSize = g-9)
      tag 0x04: uint32 BE  deviceRestartTimeout (→ j1.i, *1000ms)
      tag 0x05: uint32 BE  waitTimeout      (→ j1.h, *1000ms, ACK 等待/看门狗)
   │
   ▼
② App → 手柄:  09 09 01 01 01                    (a0.g0; "OTA 准备就绪/参数确认")
   │
   ▼
③ 手柄 → App:  09 02 <TLV{tag4: 状态码, tag0x7F: 附加码}>   (a0$a: data[1]==2 → s0.e → X())
      状态码 == 100000 (0x186A0) → 成功
   │
   ▼
④ App → 手柄:  09 02                              (a0.E; "开始传输", 空 payload, data=[09 02])
   │
   ▼
⑤ 手柄 → App:  09 05 <TLV{tag2: 总字节数 uint64 BE}>         (H0: j1.m=总长, o=true)
⑥ App → 手柄:  09 04 <seq(1B)> <chunk(≤MTU-9 B)>            (j1.O←L; seq 0..255 回绕)
      ... 按 ackEnable 两种模式:
      · 确认模式(ackEnable==1): 手柄周期性回 09 03 <TLV{0x01:ACK位图, 0x02:offset, 0x03:total}>
        → L() 补发位图中为 0 的包; 收到任意 9/3 时若 j1.n=true 会把该帧 payload 原样回写手柄 (C0→D0, 09 03 回显)
      · 非确认模式: (推测)上层按 otaInterval 定时经 a0.h0 发数据块:
        09 01 <TLV{tag1: chunk, tag2: 序号, tag3: 标志}>   (a0.C→h0)
   │
   ▼
⑦ 手柄 → App:  09 7F <3字节头><TLV{tag 0x13: ?, tag 0x7F: 结果码}>   (a0.z→F→r3.y, skip=6)
      结果码 != 100000 → 回调 g(code, b4.k(code)) 失败; ==100000 → 静默成功
⑧ 结束/异常: 手柄 09 06 → y0(): o=false; 错误 09 07 → B0(): p=true 判死
看门狗: F0/G0 每次 ACK 轮 armed msg6 (waitTimeout*1000, 默认30000ms)
        超时 → 回调 g(1, "ota upgrade timeout")
```

### 4.2 已还原下行命令总表

| 字节 | 命令 | 语义 | 构造点 | 置信度 |
|---|---|---|---|---|
| `09 02` | OTA 开始传输 | 空 payload | `a0.E()` | 高 |
| `09 04 <seq> <chunk>` | OTA 数据包(确认模式) | seq 1B 回绕;chunk ≤ unitSize-9 | `j1.O()`←`L()` | 高 |
| `09 06` | 电池查询/ACK | 空 payload,与 9/6 应答配对 | `j1.E0()` | 中 |
| `09 09 01 01 01` | OTA 准备确认 | 3 个 0x01(推测:协议版本/模式标志) | `a0.g0()` | 高(字节)/低(语义) |
| `09 01 <TLV>` | OTA 参数应答/数据块 | ⑤ 前是能力应答帧;下行复用为非确认模式数据块 | `a0.h0()` | 中 |
| `09 01 <TLV{0x01:chunk,0x02:seq,0x03:flag}>` | 非确认模式数据块 | h0: tag1=数据, tag2=g(seq) hex, tag3=g(flag) 1B | `a0.C→h0` | 中 |

### 4.3 `j1` 字段速查(OTA 状态机)

| 字段 | 类型 | 含义(全部由字节码证实) |
|---|---|---|
| `e` | byte[] | OTA 固件文件内容(`P()`→`N()` 读文件) |
| `g` | int | otaUnitSize(每包 chunkSize = g - 9) |
| `h` | int | ACK 等待超时 ms(默认 30000) |
| `i` | int | 设备重启超时 ms(默认 180000) |
| `j` | int | 已发送字节游标(进度分子) |
| `k` | int | 电量百分比(默认 10) |
| `l` | int | 历史最大进度% |
| `m` | double | 传输总字节数(进度分母) |
| `n` | boolean | ackEnable==1 → 9/3 帧回显模式 |
| `o` | boolean | OTA 传输进行中 |
| `p` | boolean | 致命错误标志(z0 入口短路) |

---

## 5. USB 有线通道(任务 3)

**结论:支持 USB 连接,但本 APK 只做"探测+裸转发",不解析 USB 数据。**

链路(全部字节码验证):
```
USB 数据 → t0.l8.g2(info, mode, data, cb) → r0.n1.w(info, data, cb)
   n1.c == 1 (探测阶段1): n1.x():
       data.length < 12 → 丢弃
       data[9]==7 || data[9]==8   → 置 g[0]   (HID 描述符项? 推测: usage page)
       6 ≤ data[10] ≤ 8           → 置 g[1]
       data[11]==7 || data[11]==8 → 置 g[2]
   n1.c == 3 (探测阶段2): n1.y():
       节流(5s 窗口计数) → n1.j(data) 校验通过后
       → cb.j(info, 4, data, 3)   // source=3 !
VRHandleService.M2(source==3) → f.j(...) AIDL 直通 VR 应用
VRHandleService.Y2(int) → n1.z(int): 重置探测状态 (c=模式, g[]=false)
```

- `com/huawei/vrhandle/f.j(DeviceInfo, int, byte[], int)` 是 AIDL 回调,USB 帧不经 j1/TLV 解析 → **USB 数据格式由 VR 侧(sdkserver)定义,与 BLE 帧不同源**。
- dex 中 USB 库为 `m1/o`(usb-serial-for-android 系,controlTransfer 封装);`n1.x` 的 12 字节头 + [7/8]/[6..8] 判定与 **USB HID 报告描述符项**高度吻合(推测:确认设备是 HID 类手柄)。
- **推测**:USB 模式下手柄以标准 USB HID 上报输入,`source=3` 的裸帧是探测/枚举数据;真正的按键/姿态由 Android Input 系统接管。验证:活体抓包时插 USB,看 `f.j` 收到的 source=3 帧内容与 /dev/hidraw 或 getevent 是否一致。

---

## 6. VrPoseJni 与姿态算法(任务 4)

`com/huawei/vrhandle/VrPoseJni` 的 6 个 native 方法(`getHelmetPose()[F`、`getPhonePose()[F`、`getPhoneYaw`、`helmetPoseStart/Stop`、`phonePoseStart/Stop`)**不在本 APK**。`<clinit>`(59 条指令)从 `com.huawei.hvrsdkserverapp` 的 nativeLibraryDir 绝对路径 `System.load` 4 个库:

| 库 | 位置(apk_work/sdkserver 已解出) | 关键符号/字符串 | 结论 |
|---|---|---|---|
| `libMobileSensor.so` | sdkserver/lib/armeabi-v7a | `VrQuaternion`/`VrMatrix3d` 数学库;acc/gyro/mag 三传感器抽象 | 传感器+数学底座 |
| `libWalleAlg.so` | 同上 | `imu_fusion_init/start/reset/command`(alg_module_t 插件框架);"Long time in big difference between magYaw and gyroYaw" | **acc+gyro+mag 融合**,带磁力计航向校正——华为自研 "Walle",非标准 Mahony/Madgwick 字样 |
| `libvrpose.so` | 同上 | `VrPoseState::predictPose(double, VrPosture*)`、`VrQuaternion::getEulerAngles` | 四元数为内部姿态表示,`predictPose` 做**外推预测**(POSE 预测,降低 MTP 延迟) |
| `libWalleDev.so` | 同上 | 无 JNI 导出(内部库) | 设备侧 Walle 组件 |

另有 `libctrl3dof.so`:源码路径字符串 `Parsifal_3dof/.../ControllerThreeDoF/src/ctrl_3dof.cpp` —— 手柄 3DoF 控制器(射线/瞄准),`VrCtrl3Dof_Create` 等。

**对手柄接入的含义**:3DoF 手柄的指向姿态**不走私有 GATT**。最可能路径:手柄作为 **BLE HID 设备**由 Android 系统接入(本 APK 与 sdkserver 的 so 里均未出现 622f/2338/ffb4 UUID 之外的 HID UUID 字符串,HID 处理在系统层);手柄内部固件自行融合 IMU(3DoF 只需 yaw),经 HID report 上报相对角度/按键/触摸。
**推测,需验证**:活体抓包同时开 `adb shell getevent -l`,若手柄按键出现在 input 设备上即证实 HID 路径。

**VrPoseJni 调用参数(字节码确认)**:
- `VRHandleService.e3()` → `new VrPoseJni().helmetPoseStart()`;`f3()` → `phonePoseStart()`(无参,生命周期驱动);
- `i1(String)` 字符串查询接口:按 `"helmetPose"`/`"phonePose"` 前缀分流 → `getHelmetPose()/getPhonePose()[F` → `Arrays.toString` 返回(调试/查询用,无算法参数);
- **姿态算法输入不经过本 app**:四库从 hvrsdkserverapp 目录加载,传感器来自系统 HAL。

**libipcclient.so 结论(收尾)**:本 APK 唯一 native 库,内容是 `dlopen("libipcserver.so")` 的壳(字符串证据:`gIpcServerLib`/dlopen 错误消息);**全 dex 无任何加载点(`System.loadLibrary("ipcclient")` 不存在)→ 本 APK 内死代码**(推测为 SDK 模板残留);其 IPC 对端 = sdkserver 进程的 libipcserver.so。vrhandle ↔ VR 应用/SDK 的真实 IPC 全部走 Android Binder AIDL(`com/huawei/vrhandle/{e,f,g,d,b,c}` + `IVRHandleServiceAidl`)。

**按键相关代码穷举结论(回应"jar 里有没有按键")**:无。vrhandle jar 全量 .class 扫描(类名+常量池)只有 androidx UI 噪声;E5 帧处理器只有 OTA/电量(9/3 已证明是 OTA ACK);sdkserver 的 `vrtouch` AIDL(`IInputEventListener.onKeyEvent/onPointerEvent`、`IVrTouchManager.setPhoneControllerMode`)是**手机屏当触摸板**通道,与手柄按键无关;launcher=Unity 宿主、vscreen=XR 渲染器,均无 GATT UUID。→ 手柄按键掩码 `0xC0|bit{5,4,3,2,0}` 的语义映射只存在于手柄固件 HID 层 + 眼镜端 runtime,手机侧只能靠逐键实测对号。

---

## 7. Java 实现建议(App 端手柄接入)

```java
// 1) GATT 接入
UUID SVC    = UUID.fromString("622f5b2a-60da-4484-929a-69e3a9140258");
UUID CH_CMD = UUID.fromString("233827E4-09CC-45A4-A59B-4D024138CBBE"); // write
UUID CH_UP  = UUID.fromString("233827E5-09CC-45A4-A59B-4D024138CBBE"); // notify (主通道)
UUID CH_UP2 = UUID.fromString("ffb4a651-c224-420b-a134-13d3aba313fb"); // notify (备用/直通)
// 写特性建议 WRITE_TYPE_DEFAULT;写失败 sleep(10ms) 重试,写忙 wait(500ms)——仿 s5.b2
// 订阅两个 notify 的 CCCD

// 2) 帧解析
class Frame {
    int svc, cmd;      // data[0], data[1] (无符号)
    byte[] tlv;        // data[2..]
}
// TLV 解析(严格按 §2,注意大端 varint 与 protobuf 相反!已 javap 交叉验证):
List<Tlv> parse(byte[] buf) {
    List<Tlv> out = new ArrayList<>();
    int p = 0;
    while (p < buf.length) {
        int tag = buf[p++] & 0xFF;
        long len = 0;
        for (int i = 0; i < 4 && p < buf.length; i++) {   // 大端 varint: 先到的字节是高位组
            int b = buf[p++] & 0xFF;
            len = len * 128 + (b & 0x7F);                 // 与 h5.d 完全一致
            if ((b & 0x80) == 0) break;
        }
        byte[] val = Arrays.copyOfRange(buf, p, (int)(p + len)); p += len;
        if ((tag & 0x80) != 0) out.add(Tlv.nested(tag & 0x7F, parse(val)));
        else                   out.add(Tlv.leaf(tag & 0x7F, val));
    }
    return out;
}
// 多字节标量: new BigInteger(1, val).longValue()  (大端)

// 2b) FFB4 实时帧解析(100Hz, 布局见 §3.7, 字节序混合: IME 小端 / 时间戳大端!)
class Ffb4 {
    int keys;        // (buf[0] & 0xFF)              按键掩码 0xC0|bit{5,4,3,2,0}
    float tempC;     // ((buf[1] & 0xFF)) * 0.1f     温度(推测, 待验证)
    float ax, ay, az // 各 int16 LE: (short)((buf[i]&0xFF) | (buf[i+1]<<8)); accel 1g≈32650
    float gx, gy, gz // gyro 同上
    short unk;       // [14..15] int16 LE, 语义未知
    long tsUs10;     // [16..19] u32 大端: ((b16&0xFF)<<24)|... ; 单位 10µs
}

// 3) 分发
switch (frame.cmd) {
    case 0x03: /* OTA ACK: tag1 位图(字节内 LSB first), tag2 offset, tag3 total; 补发 09 04 */ break;
    case 0x05: /* otaTotal = tag2 */ break;
    case 0x06: /* 电量状态: 首leaf 0/1; 回发 09 06 */ break;
    case 0x07: /* 错误码: 首leaf; 0x186A0=成功 */ break;
}
// 电量: [01][11] 帧首 leaf = 百分比
// 进度% = sentBytes * 100 / otaTotal

// 4) OTA 写循环(确认模式)
int unitSize = otaUnitSize;            // 来自 09 01 参数帧 tag3
int chunkLen = unitSize - 9;           // 与 L() 一致
// seq 从 0,>255 回绕;发完一轮等 09 03 ACK,只补发位图=0 的包;每轮重置 30s 看门狗
```

注意事项:
- `z0()` 入口有 `p`(致命错误)短路;错误码 0x186A0=成功。
- 单包下行 payload 若 >20B 会被 d3 切 20B 分片——自定义实现建议直接请求 `requestMtu(517)` 后按 unitSize 发,不必复刻 20B 分片。
- 9/3 帧在 ackEnable==1 时需把原帧 `[09 03]` 之后的 payload **原样回写**手柄(C0→D0 回显),遗漏会导致手柄停发 ACK。

---

## 8. 置信度总表与验证方法

| 结论 | 置信度 | 活体验证方法 |
|---|---|---|
| 2 字节头 + TLV(大端 varint, tag7=嵌套) | **高**(h5.c/d 逐指令) | 抓 notify:去前 2B 手解 TLV 对拍 |
| 9/3=OTA ACK 位图(offset/total) | **高**(L() 文件分片铁证) | OTA 时抓 9/3,位图与已收包数对拍 |
| 9/5 tag2=总长、进度=j/m | **高** | OTA 时对 H0 值与固件文件大小 |
| 9/6 电量状态 / 回发 09 06 | 中 | 拔/充电手柄看 9/6 帧值变化 |
| 9/7 错误码 0x186A0 | **高** | 断电/异常场景抓帧 |
| [01][11]=电量百分比 | **高**(默认值10+存储字段) | 不同电量读帧;**下行查询命令未知**——推测由 sdkserver 经 IPC 下发,抓 write 流量找 [01 11] 模式 |
| OTA 时序 ①~⑧ | 中-高 | 完整跑一次 OTA 抓全流量比对;esp32/Braktooth 侧模拟手柄最可靠 |
| 09 09 01 01 01 语义 | 低(字节高/语义低) | 只发该帧观察手柄是否回 09 01/09 02 |
| E5 无"解锁"握手命令;FFB4 订阅即出流 | **高**(命令集穷举) | 已实测证实(2990 帧) |
| FFB4 帧布局(IMU LE + 时间戳 BE) | **高**(2990 帧实测) | 已验证 |
| **按键位 bit0=触摸板/bit2=音量−/bit3=音量+/bit4=Home/bit5=返回** | **高**(实测+SDK 框架 extractRawData 双重印证) | 逐键按压对号 |
| FFB4[1]=磁力计轴(8bit) | 高(§14.8 磁铁实验) | 已终审 |
| FFB4[14]=未知噪声 | 高(全程统计) | 无标定价值,存档 |
| FFB4[15]=触点X / [16]=触点Y | 高(活体滑动+实现双验证) | 已终审 |
| USB=探测+直通,数据源=HID | 中(javap 复核 data[9]/[10]/[11] 与 source=3) | 插 USB 抓 source=3 帧 + getevent 对拍 |
| 两代 20 字节报告:FFB4=raw IMU / 老格式=四元数(§3.8) | **高**(extractRawData 203 指令逐条) | 框架 CtrlData rotation 字段与手柄实转角度对比 |
| 姿态融合在眼镜端(WalleAlg) | 中-高 | 眼镜端框显 vs FFB4 raw 数据对比 |

## 9. 本次逆向新增脚本与解包(可复用)

- `apk_work/rev/dumpdex.py` — 方法字节码 dump / 类列表 / 字段 / 字符串搜索(lxml 桩内置)
- `apk_work/rev/xref.py` — vrhandle dex 全指令交叉引用
- `apk_work/rev/fwd.py` / `fwx.py` / `impl.py` — hvrframework.dex 的字段/方法/实现搜索
- `apk_work/rev/jar/` — MT 转的 classes.jar 解压(用于 javap -c -p 交叉验证,7 处关键结论全部吻合)
- `apk_work/rev/sdkserver_full/` — 华为VR SDK服务 3.5.0.82 全量解包(classes.dex + assets/hvrframework.dex)
- `apk_work/rev/apk_extract/` — vrhandle 本体 APK 的 lib/assets 解包(lib 仅 `libipcclient.so`)

(未改动 `app/`、`docs/` 下任何既有文件;`docs/vrhandle_协议逆向.md` 为本轮新建/更新。)

## 12. FFB4 帧终审定标(数据驱动 + 反编译双验证)

> 数据: `swipe.log` 1389 帧(①左右×2-3 → ②上下×2-3 → ③离板 3s → ④按住滑)+ `click.log` 2280 帧(含上述全程 + 末段 5 次轻点, 间隙 0.2-0.3s)。
> 方法: hex 全帧重新解析(废弃旧脚本 b1/x14/y15 标签)、bit1 事件窗分割、逐字节 TV(总变化量)/单调性/中心性判定、跨代布局对照。
> 分析脚本: `apk_work/rev/ffb4_final.py` / `ffb4_round2.py` / `ffb4_frames.pkl`。

### 12.1 终版字段表(20/20 字节全部有归属, 无未知残留)

| 字节 | 类型 | 含义 | 实测 | 置信 |
|---|---|---|---|---|
| `[0]` | u8 位图 | **触摸/按键状态**: `0xC0` 恒位(推测 valid/连接标志); **bit1=触摸板电容接触**(轻点+滑动全程同步); bit0=扳机(6DoF 保留,**本手柄未接线, 3668 帧全程 0**); bit2/3/4/5=音量−/音量+/Home/返回(框架定义, 本会话未按) | 全程仅 0xC0(无输入)/0xC2(触摸) | 高 |
| `[1]` | u8 | **磁力计轴 A(8bit)**(★§14.8 磁铁试验修正, 原「电容基线」说作废): 磁铁靠近满量程摆动 0-255、磁铁驻留后钉死恒值; 无旋转时恒定(246-248) | 高 |
| `[2..7]` | 3×i16 **LE** | accel XYZ(1g≈32650 counts; 静止合力实测 0.87-1.1g) | — | 高 |
| `[8..13]` | 3×i16 **LE** | gyro XYZ(±2000dps 量程, ≈16.4 LSB/dps; **静止零偏实测 X≈−260 / Y≈+250 / Z≈+70**, 姿态解算须扣) | b9=0xFF 恒(零偏小幅负) | 高 |
| `[14]` | u8 | **磁力计轴 B(8bit)**(★§14.8 修正): 滚转 90° 摆 ~40 counts(≈地磁水平分量)、磁铁窗 0-255、磁铁驻留 [202-220] 稳定 | 高 |
| `[15]` | u8 | **触摸板 X 坐标**(0-255, 128=中心): 触摸实测 37-220(跨度 183); **空闲=0 哨兵**(抬手保持 ~0.25s 后清零); 跨代对照老格式 [15]=thumbstickX | 触摸均值 134≈中心 | 高 |
| `[16]` | u8 | **触摸板 Y 坐标**(0-255): 本会话 126-155(手势沿 X 轴, Y 仅弧线漂移 ±10-20); 空闲=0 哨兵 | 触摸均值 140≈中心 | 高 |
| `[17]` | u8 | **电量 %**(58→62, 10 分钟自然波动; 跨代对照老格式 [17]=batteryLevel) | 58-62 | 高 |
| `[18..19]` | u16 **BE** | **帧时间戳**: 10µs tick; 相邻帧差 +1895~2499(中位 ≈2000 → 帧周期 ≈20ms ≈50Hz; 上代会话 +1001 ≈10ms/100Hz → 速率可配); **15bit 回绕**(b18 bit7 恒 0=保留位) | 差直方 {1500:466, 2000:920} | 中高 |

### 12.2 触摸滑动/点击机制(线上无手势报文)

蓝牙 FFB4 帧流只携带**原始坐标 (b15,b16) + 接触位 (b0.bit1)**, 无"滑动/点击"事件:
- **滑动** = 消费端对相邻帧坐标做差分;
- **轻点** = bit1 短脉冲(实测 5 次 0.08-0.12s, 坐标稳定 141/135±6 —— 持续时间+位移量在软件层区分);
- 消费端 native API(反编译印证): `libHvrApi.so hvrControllerIsTouchpadSwipeUp/Down/Left/Right`、`hvrControllerGetTouchpadTouchPos`、`hvrControllerIsButtonTouching/NearTouch`。

### 12.3 实测铁证逐条裁决

| # | 实测 | 裁决 |
|---|---|---|
| 1 | b[0] 全程仅 0xC0/0xC2, 物理按压不置 bit0 | bit0=6DoF 扳机保留位(未接线); 本手柄一切触摸(含重按)=bit1; 框架 bit1→confirm, 轻点即"确认"键 ✓ |
| 2 | b15 大幅单调扫掠 94→208→93 | W00=①左右相位**往返**(右→左 0.79s 一次触摸完成); b15=手势主轴 → **b15=横向 X** ✓ 跨代 [15]=X |
| 3 | b16 "同步"扫掠 ±10-20 | 非独立手势轴, 是拇指弧线耦合: **窗内 r(b15,b16)=−0.97**(强反相关); 本会话手势全部沿 pad-X |
| 4 | 抬手后 b15/b16 "保持最后值" | **只保持 ~0.2-0.3s**(实测 W05→清零 0.20s、末 tap→清零 0.28s), 之后归 (0,0); tap 间隙 0.22s < 0.25s 故看似保持; **(0,0)=空闲哨兵**(首触摸前与长空闲均 0)——修正草稿"无哨兵"说 |
| 5 | b1 扫掠 194→3→246→12→24 | 非坐标: **磁力计轴随姿态/外部磁场变化**(★§14.8 修正); 「与手势窗不重合」= 姿态与磁环境双重因素 |
| 6 | b14 抖动 26-94 | **磁力计轴 B**(★§14.8 修正): 随滚转姿态摆动(90°≈40 counts≈地磁水平分量), 磁铁靠近饱和 0-255 |
| 7 | b17=58-62 恒 | 电量 %, 10 分钟 62→58 ✓ |
| 8 | [18..19] 每帧 +2002 | 帧时间戳(10µs tick → ~20ms/帧); 非"[16..19] u32"(b16=坐标/b17=电量 不属于时间戳) |

### 12.4 轻点会话(click.log 末段, 74071.9-74073.2)

5 次轻点(非 4): 时长 0.08-0.12s, 间隙 0.20-0.30s; 触点稳定 b15=131-144 / b16=128-144(中心附近); bit1 脉冲沿陡(≤1 帧 ≈20ms); 间隙内坐标保持(间隙 < 清零时延 0.25s)。

### 12.5 两层帧尾布局对照(手柄 BLE 原始层 vs CV10 眼镜端融合层,尾部同位一致)

| 字节 | FFB4(本代) | 老格式(extractRawData/CV10) |
|---|---|---|
| [15] | 触摸板 X | thumbstickX(触摸板 X)✓ 同位 |
| [16] | 触摸板 Y | thumbstickY(触摸板 Y)✓ 同位 |
| [17] | 电量 % | batteryLevel ✓ 同位 |
| [1..8] | 电容基线A + accel×3 | 四元数 int16 BE(x,y,z,w) ✗ 不同 |
| [9..14] | gyro×3 + 电容基线B | acc int8×3 + gyro int8×3 ✗ 不同 |
| [18..19] | 帧时间戳 | (老格式止于 [17], 无) |

### 12.6 遗留不确定项 — 全部关闭(2026-10-08)

1. b1/b14 电气语义 → **已定:磁力计两轴(8bit)**(§14.8 磁铁驻留实验)。
2. 触点轴归属 → **已定:[15]=X、[16]=Y**(活体滑动单调扫掠 + App 实现工作验证)。
3. accel 满量程 → **已定:FS=±1g**(快甩 58 帧饱和于 32767)。
4. 0xC0 两位 → 高位假设(量程标志)已被 LOG_RAW 终审否决(全程恒定);语义未定,无功能影响。
5. 时间戳速率跨代差异 → **已定:50/100Hz 随连接参数,tick 10µs 恒定**(§14.1)。
6. gyro 零偏 → **命题作废**([8..13] 非陀螺, §16);App 端倾斜解无积分零偏问题。


## 13. 体感指向实现管线

> ⚠️ **本节"陀螺积分管线"已被 §16/§17 判决推翻**([8..13]=磁力计非陀螺, 积分不可用)。现行管线(as-built, 0f90ccb)= **加计倾斜绝对解(roll/pitch)+ 磁偏航(yaw)+ 触摸板拖动**, 见 docs/00 §2 与 App 源码 VrController/GlassService。本节保留 CAL_LOG 标定流程与当时的实现记录, 供历史追溯。

> 本章按**已上线现状**记录(非从零设计)。源码: `app/src/com/vrglass/glasstheater/`。

### 13.1 管线图(现状)

```
FFB4 20B (BLE notify, ~20ms/帧)
  └─ VrController.onFrame()
       ├─ CAL_LOG → Log.i("CalLog") 原始标定流(§13.5)
       ├─ le16 小端解包 → 单位换算: GYRO_DPS_PER_LSB(默认 2000/32768, 可校准持久化)
       │                 ACCEL_LSB_PER_G = 32650
       ├─ AXIS_PRESET 轴向贴片(传感器轴→体轴, 全 det=+1 Proper Rotation)
       ├─ 静止零偏扣除(BIAS_FRAMES=150 ≈1.5s 采均值; BIAS_MOVE_LSB=120 原始幅度超限=被移动→重采)  [d9bab36]
       └─ AttitudeSolver.update(gx,gy,gz, ax,ay,az)
            └─ Mahony 6 轴(TWO_KP=1.0; IB_MAX=0.02 rad/s 零偏钳位防振动 windup;
                             MAG_GAIN=0 —— 2026-10-06 实测眼镜内磁场 43~61µT 被整机搅乱, mag 自动跳过)
  ├─ 长按 Home → VrController.recenter() (GlassService)
  └─ getPose()/getEulerDeg() → VrGlRenderer
       └─ tan 模型指向投影: 世界锚定巨幕 quad, halfW = d·tan(FOV/2)·scale
          (与 raycast 数学等价), 渲染指向线+落点
```

### 13.2 关键代码索引

| 位置 | 内容 |
|---|---|
| `AttitudeSolver.java` | Mahony 6 轴本体; `recenter()`; `getPose()/getEulerDeg()`; `IB_MAX` 防风扰; `MAG_GAIN=0` 关 mag 的实测依据(注释内) |
| `VrController.java:414-430` | FFB4 解包+单位换算+CAL_LOG; `AXIS_PRESET` 轴向贴片 |
| `VrController.java:88-90,442-455` | 静止零偏自采(1.5s/150 帧 + 被移动重启采样) |
| `VrController.java:45,115,172-175` | `GYRO_DPS_PER_LSB` 假设值/持久化载入/`calibrateGyroScale(factor)` |
| `GlassService.java:105` | 长按 Home → recenter |
| `GlassService.java:270-285` | 90° 量程校准向导(\|Δ−90°\|>40° 拒绝; 否则 factor=90/Δ 写入量程) |
| `VrGlRenderer.java:278-310` | 巨幕 quad 世界锚定 + tan 投影(指向落点渲染) |

### 13.3 yaw 漂移三件套对照

| 措施 | 状态 |
|---|---|
| 静止自动零偏 | ✅ 已实现(1.5s 采样 + 被移动重采, d9bab36) |
| 长按 Home 回正 | ✅ 已实现 |
| 指向场景天然频繁重瞄 | ✅ 设计层成立 |
| **双击触摸板回正** | ☐ 可加: bit1 两次脉冲间隔 <300ms 且触点位移 <20 → `recenter()`(tap 检测素材已有, 约 10 行) |
| 零偏持久化(按温度) | ☐ 可选: 现状每次连接重采 1.5s 已够用; 若冷机首秒不可静置再做 |
| 静止姿态冻结 | ☐ 可选微优化: 静止期跳过积分只留 accel 修正 |

### 13.4 accel 饱和检查法(量程 ±1g 存疑, 对应 §12.6-3)

- **静止判据**: `\|a\|norm ∈ [0.9, 1.1]g`(实测静止 0.87-1.1g ✓)。若常态 >1.15g → `ACCEL_LSB_PER_G=32650` 假设错。
- **削顶判据**: 任一轴 raw ≥ 32700(≈99.95% FS)在快甩段出现 → 已削顶; 用 CAL_LOG 段统计即可。Mahony 侧天然免疫: 互补结构下削顶段自动退化为纯陀螺积分, 只损失倾角修正不发散。
- **翻转判据**: 90° 翻转后重力轴应读 ≈±32650; 若 >33000 说明 FS≠±1g, 需乘系数。
- ⚠️ **陀螺量程**(§12.6): 静止 ∓261/+250 LSB 按 `2000/32768` 换算是 ±16dps(大,但未校准 MEMS datasheet 允许)。★**官方压缩格式强证据**: CV10 眼镜端把 gyro 按 int8 ×2000/127(±2000dps FS)压缩发给 SDK 框架 → 物理量程即 ±2000dps,±245dps 假设基本可排除;90° 滚转标定做最终确认。零偏大不是问题——静止零偏自采(d9bab36)每连接都扣。

### 13.5 CAL_LOG 标定流程(60 秒)

CAL_LOG **已实现**(`VrController.java:359`, 输出 `CalLog ts=<raw> g=<rad/s×3> a=<g×3>`, 注意 g/a 是贴片换轴**前**的传感器系), 无需新代码, 打开开关抓 60s:

```
动作脚本(用户): 静置 10s → 沿桌边 90° 翻转×4(每面停 2s) → 快甩 5s → 静置 10s
```

**动作细化(两档 90°)**:
- 档 A 现有向导(粗): 桌角法——手柄平贴桌面, 前端对齐桌边 A → 原地水平转 90° 对齐相邻边 B(\|Δ−90°\|>40° 拒绝);
- 档 B 离线精标(推荐, 无需夹具): **重力当量角器**——屏幕朝上平放, 沿长轴**缓慢滚转 90°**, 判据 = accel 重力从一根轴完整换到相邻轴(两轴数值互换即精确 90°), 停 2s; 换轴/反方向重复。离线以 accel 确认的起止点为界积分 gyro = 精确 90° LSB 数。

**加测 5s(裁决"9 轴"宣称)**: 磁铁缓慢靠近绕手柄一圈——任何字节大幅摆动 = mag 上帧; 全无反应 = 铁证无线只有 6 轴(20 字节定标已无 mag 位; 老代 CV10 四元数格式才是内部 9 轴融合)。

录完离线计算(我来): ① 真实 LSB/dps(重力滚转段 gyro 积分=90° 反推——**不信 CalLog 绝对值**, 用 ts 差×翻转角反推); ② 零偏温漂趋势(前后静置段对比); ③ accel 削顶统计; ④ 实际帧率(ts 差分布, 含 15bit 回绕 unwrap: 相邻差≈2000, 若 \|diff\|>16384 则 ±32768); ⑤ 磁铁段逐字节响应扫描(mag 有无终判)。


## 14. 标定结果(cal.log 离线分析)

> ⚠️ **前提修正**:本章把 [8..13] 当陀螺分析——§16/§17 已判决其为磁力计,故"零偏/量程"两节作废;帧率(§14.1)与"动态换量程现象"(§14.4)结论仍有效。

> 数据: 8179 行, 有效 8154 帧(剔除 logcat 交错坏行 25 条), 81.9s, 23:00:44-23:02:06。
> 脚本: `apk_work/rev/cal_offline.py`。CalLog 的 g 已按 ±2000dps 假设换算, 本分析全部换回 raw LSB。

### 14.1 帧率 ✓(本项完全钉死)

- **99.8 Hz**, 平均帧间隔 **10.02 ms**;ts 相邻差中位 **998 tick** → **tick = 10.04 µs 实锤**(滑动会话 2002 tick = 20ms/50Hz, 本会话 100Hz——**帧率随连接参数变, dt 必须按 ts 差算**, 现有实现 ✓)
- ts 差 930-2038(≈±5% 抖动), max 2038 = 无整帧丢失

### 14.2 零偏 ✓(以本轮桌面平放为准)

| 窗口 | raw LSB (x,y,z) | @±2000dps | σ (LSB) |
|---|---|---|---|
| 静置前 0-18s (1799帧) | **−131, +162, −461** | −8.0, +9.9, −28.1 dps | 7, 5, 4 |
| 静置后 59-81s (2198帧) | **−111, +99, −429** | −6.8, +6.1, −26.2 dps | 22, 6, 4 |

- Z 轴零偏 −26~−28dps 偏大(未校准 MEMS 正常范围), 被现有静止零偏自采覆盖;上轮(滑动会话)的 ∓261/+250 是**持握态读数(含真实运动成分), 作废**, 以本轮为准
- 一分钟内 Z 漂移 +32 LSB(≈+2dps)→ 零偏温漂存在, 长会话建议周期性重采(现有"被移动重采"机制部分覆盖)

### 14.3 陀螺量程: 无法由本日志独立标定 → 维持 ±2000dps

滚转段积分被 14.4 的异常污染(gyro 含**姿态相关偏移**: 平放零偏 −461 LSB ↔ 侧立 +484 LSB, 而真零偏不随姿态变), 积分值不可信。**量程裁决依据维持 CV10 官方压缩格式(§13.4): gyro 按 int8 ×2000/127 压缩 → FS=±2000dps**。
**明确建议: `VrController.GYRO_DPS_PER_LSB` 维持 `2000f/32768f` 不变。** GlassService 90° 向导(factor=90/Δ)对量程系数误差**自洽补偿**(量程错 K 倍 → 报告角 Δ 偏 K 倍 → factor=90/Δ 正好修回), 保持为主校准手段。

### 14.4 ★意外发现: accel/gyro 疑似动态换量程, 帧内无标志位

- **静止重力范数不守恒**: 平放 |a|=1.000(0-18s) → 侧立姿态 **0.18-0.72**(29-38s, 各窗内稳定不衰减) → 平放 1.004(59-81s)。**39% 帧 |a|<0.9g**。
- 静止重力范数物理上必为 1g;逐轴比例求解矛盾(无固定线性模型可同时解释平放=1.0 与侧立=0.18) ⇒ **IMU 动态换量程/低功耗模式/固件处理, 且 FFB4 帧内未编码当前量程**。
- gyro 同样: "零偏"随姿态在 −461 ↔ +484 LSB 间大幅变化(真零偏不应随姿态)。
- **头号嫌疑: b0 bit6/7(恒 0xC0 的两位)= 量程/模式标志位** —— CalLog 未记录 b0, 无法验证。
- **对指向管线的影响与缓解**: accel 倾角修正在非平放姿态可能欠读 → 建议在 `AttitudeSolver.update()` 里加 accel 门限: `|a|norm ∈ [0.9, 1.1]` 才参与修正, 越界帧自动纯陀螺积分(一行判断;平放姿态 accel 可信, 双窗 norm 1.000/1.004)。

### 14.5 accel 削顶: 未测(数据缺失)

本日志无有效快甩段(19-57s 全为滚转+停顿, 之后静置)。全场单轴 max **0.9958g < 1.0**, 无削顶证据也无定论。补录时把快甩放进去即可。

### 14.6 磁力计终判: 未测(数据缺失)

CalLog 只含 ts/g/a, **不含 b1/b14**, 磁铁响应无法评估。需 LOG_RAW 全帧(或 CalLog 加 b0/b1/b14 三字节)重抓一次。

### 14.7 结论清单

| 项 | 结论 | 动作 |
|---|---|---|
| 帧率/tick | 99.8Hz, tick 10.04µs, 无丢帧 | 无需改动 |
| 零偏 | (−8.0,+9.9,−28.1)dps@2000,Z 偏大正常 | 现有自采已覆盖 |
| 陀螺量程 | 维持 ±2000dps(官方格式证据) | `GYRO_DPS_PER_LSB` 不动;向导为主校准 |
| accel 量程/削顶 | 未测 | 补录快甩段 |
| 磁力计 | 未测 | LOG_RAW 重抓 |
| **动态换量程疑云** | **accel 范数不守恒(39% 帧), 嫌疑 b0 bit6/7** | **LOG_RAW 重抓 + AttitudeSolver 加 norm 门限** |

### 14.8 ★LOG_RAW 终审(raw_cal.log, 3535 帧 / 70.8s, 含快甩+磁铁)

| 项 | 裁决 | 证据 |
|---|---|---|
| b0 bit6/7=量程标志 | **假设死亡** | 全程 3535/3535 帧 = 0xC0(滚转/快甩/磁铁一帧未变);范数塌陷机制不在 b0,帧内确无量程标志 |
| accel 量程/削顶 | **FS=±1g 实锤** | 快甩段单轴 max = **1.0036g = 精确 int16 顶(32767/32650)**,58 帧饱和 —— 挥动时 accel 物理削顶,倾角修正如预期只在静态可信(Mahony 门限必需) |
| accel 范数塌陷 | **未复现,机制仍未定位** | 本会话滚转+快甩全程范数 0.95-1.012(95.4% 帧≈1.0),cal.log 的 39%<0.9g 未再现 → **间歇性状态**(疑 sensor-hub 功耗态),与姿态/b0 均无关;norm 门限缓解仍建议 |
| **b1/b14 = 磁力计** | **实锤(推翻电容基线说)** | 磁铁扫过: b1/b14 双双满量程摆动 [0-255];**磁铁驻留手柄旁: b1 钉死恒值 1、b14 稳在 [202-220]**;而快甩(剧烈运动)几乎不动 b1(246-255)。滚转 90° 摆 ~40 counts ≈ 地磁水平分量 ✓ |
| 帧率 | 本会话 ~100Hz(LOG_RAW 隔帧采样, 49.9 行/s ×2) | 行间隔中位 22ms |

**连锁修正与意义**:
1. **「9 轴」宣称属实** —— 手柄确实上传磁力计(2/3 轴, 8bit, 第三轴帧内无位置)。此前「无线无 mag」结论作废;§6 修正为**手柄可提供 9 轴原始流**。
2. **9 轴融合的可能性重开**: 理论上可用 b1/b14 约束 yaw 漂移;但 `MAG_GAIN=0` 的实测依据(眼镜内磁场 43~61µT 扰动)仍然成立, 且只有 2 轴 + 磁铁近旁会饱和 —— 建议维持 6 轴+recenter 为主案, mag 作辅助观测量(重滤波/门控)留作实验项。
3. 手柄磁力计读数 = 手柄局部磁场: 眼镜整机、桌上其他设备都会扰动, 标定/使用时远离磁体。

## §15 ⚠️ [8..13] 身份改判:磁力计(非陀螺)——2026-10-07 终版
**证据链(8231 帧实验)**:
1. 静止读数恒定偏置向量(±12 计数噪声)——陀螺静止应为纯零偏+噪声,量级不符
2. **90° 往返回到原姿态(accel 三轴与初始一致至 1°内)后 [8..13] 永久漂移(mz −748→−489)**——陀螺无"姿态记忆",磁力计读的是本地磁场(被桌上手机扰动)——决定性证据
3. 拿动/滑动时 [8..13] 变化 = 手柄在磁场梯度中移动 ✓

**修正后的 FFB4 最终字段表(20/20)**:
| 字节 | 含义 |
|---|---|
| [0] | 按键/状态掩码(0xc0|bit0扳机保留 bit1触摸接触 bit2音量- bit3音量+ bit4Home bit5返回) |
| [1] | 未知(疑似电容基线) |
| [2..7] | 加速度 xyz i16 LE(±2g 量程, 32735±111=1g;平放 -Y 朝上) |
| [8..13] | **磁力计 xyz**(受环境磁场扰动) |
| [15]/[16] | 触摸板 Y/X(0,0=离手) |
| [17] | 电量% |
| [18..19] | 计数器 |

**结论**:该手柄 GATT 帧内**无陀螺仪**(accel+mag 六轴)。真 3DoF 指向(含 yaw)在本帧格式下物理不存在——华为的 yaw 融合在眼镜端。App 端指针方案定稿:**触摸板拖动(主)+ 加计倾斜指向(绝对俯仰/横滚,零漂移)**;此前"±2000dps 陀螺"章节作废(那是眼镜端融合后数据的压缩量程,非本帧)。AttitudeSolver 保留供眼镜 IMUReader(真陀螺)使用。


## 15. [8..13] 归属终审: 陀螺 vs 磁力计(重开案)

> 背景: 本文档原判 **[8..13]=陀螺 / b1/b14=磁力计**(§12/§14.8);开发组异见: **[8..13]=磁力计**(依据: "mz" 90° 往返姿态复原后读数 −748→−489 永久漂移)。两个字节组不能同时是 mag。

### 15.1 双方证据与漏洞(矛盾记录)

| 主张 | 证据 | 漏洞 |
|---|---|---|
| 本文: [8..13]=陀螺 | 静止读数=小量偏置;滚转出现速率型瞬态(+549/−519 LSB);官方压缩格式按 ±2000dps 编码陀螺 | cal.log 中静止读数随姿态变(−461↔+484, §14.4 异常)——但该异常同时污染 accel 范数, 更像 sensor-hub 状态问题而非"这些字节是 mag" |
| 开发组: [8..13]=mag | 90° 往返后 mz −748→−489 | ①真 mag 在同场同姿态应复原,"永久漂移"未必 mag 特征(桌上手机/人体都是扰动源);②−489 恰落在本文实测桌面零偏 −429~−461 量级(§14.2);③官方全栈(§15.2)把这些字节当陀螺 |
| 本文: b1/b14=mag | 磁铁扫过满量程摆动;磁铁驻留 b1 钉死 1 达 25s | 开发组反驳: 磁铁也能扰电容触摸感应 → 见 §15.6 封堵(触摸不受调/钉死恒值/地磁量级三反证) |

### 15.2 源码全面搜索: 陀螺线索压倒性(2026-10-07 重开案专项)

| 库/dex | 发现 | 含义 |
|---|---|---|
| libPluginProxy.so | `HVR_Android_GetControllerGyroscope`、`HVR_GetAngularVelocity` | **手柄陀螺官方 API** |
| libvrsdk.so | `Controller::getGyroscope(VrVector3f,i)`、`ScheduleManager::GetControllerGyroscope`、`ControllerTrackImp::getGyroscope` | SDK 层手柄陀螺获取接口 |
| **libctrl3dof.so** | `Sensor_fusion::sf_nine_axis_AGM_init(Float,Gravity*,Sf_magn*,Gyro_Cali*)`(九轴 AGM=Accel+**G**yro+Mag 融合)、`sf_nine_axis_fusion_AGME`、`game_rotation_vector`、`DOEaG::ProcessGyro(float*,int)`、`Gyro_Cali::get_mean_of_axis`(陀螺零偏=取轴均值)、**`sf_gyro_over_range_judgement`(陀螺过量程判定)**、`Magn_anomaly_judge/Magn_ppvalue_judge/Magn_distance_judge`(磁异常判定) | **3DoF 手柄官方融合 = 9 轴 AGM + 陀螺标定 + 陀螺过量程检测**, 与"9 轴宣称"(§14.8)互证 |
| libruntime_service_module.so | `gyroBias`、`gyroBiasSigma`、`gyro2accel`、`XmlOpt::GetGyroScaleMatrix` | 陀螺零偏/量程矩阵(量程可配, 对应 §13.4 校准) |
| libVR6Dof.so | `PushControllerIMU(accData,gyroData)`、`updateBias3Dof(gyrobias)`、`handAccFps/handGyroFps` | 手柄 IMU 推送管线含 gyro |
| libWalleDev.so | `recv from imu accel ... gyro ...` | IMU 流接收 |
| sdkserver/hvrframework 双 dex | `gyro_x/gyro_y/gyro_z` DTO 字段名;`DeviceType.DEVICE_TYPE_CONTROLLER`;`ValueType` 仅 BUTTONS/JOYSTICK | 手柄数据模型含陀螺字段;能力位经 getValue 字符串协议(无"是否支持陀螺"键, 有无陀螺不由能力位声明) |

**全栈零反证**: 没有任何一处官方代码把手柄数据当作"仅磁力计/无陀螺"处理;相反, 陀螺专用 API/标定/过量程检测一应俱全。

### 15.3 老格式 [9..14] 再审视: gyro 来自手柄 BLE, 不是眼镜端代算

- extractRawData(§3.8)把老格式 [9..11] 解为 acc int8 ×16/127(±16g)、[12..14] 解为 **gyro int8 ×2000/127(±2000dps)** —— 框架明示期待**手柄原始 acc+gyro**。
- 物理必然: 手柄在**手**里, 眼镜自身 IMU 只测头显不可能测手柄转动;3DoF 指向跟踪必须有**柄上陀螺**。老格式 [1..8](融合四元数)与 [12..14](原始陀螺)双通道并存, 原始通道只能来自手柄 BLE。
- ⇒ 新 FFB4 的 [8..13] = 同生态陀螺槽位(int16 LE 升级版)。若新手柄真无陀螺, 官方 3DoF 指向无从谈起。

### 15.4 开发组 "mz −748→−489" 再解释

- **−489 恰为桌面零偏量级**: 本文实测平放零偏 −429~−461 LSB(§14.2) —— "漂移后"读数 = 零偏, 不是漂移。
- **−748 = 转动中/刚停止的瞬时角速度残留**(−45dps@2000 假设)。
- **"永久漂移" = 大零偏(−26~−28dps, §14.2)被误读**: 静止期望 0, 实际看到 −460±, 往返前后都非零 ⇒ 观感即"漂了"。现有静止零偏自采(d9bab36)扣除后应消失 → 快速验证: 扣 bias 后看是否归零。
- 保留异常: §14.4 姿态相关读数偏移机制未定位(疑 sensor-hub 状态), T3 实验顺带覆盖。

### 15.5 判决实验(30 秒三连, 快甩/磁铁各就位)

```
T1 速度标度: 静置 3s → 沿长轴慢转 90°(3s) → 停 2s → 同轴快甩回 90°(0.5s) → 停 3s
T2 磁铁逼近: 手柄静止悬空, 磁铁 30cm→5cm→离开(8s)
T3 双姿态静止: 平放 5s → 书垫起固定 ~30° 静 5s → 平放 5s(手全程不扶)
```

### 15.6 预期结果表(现象 → 结论)

| 现象 | [8..13]=陀螺 | [8..13]=磁力计 |
|---|---|---|
| T1 快甩峰值 vs 慢转峰值 | **差 ~10×**(速率∝速度, 快甩应达数千 LSB) | 幅度相同(只取决于角度) |
| T1 快甩停止后读数 | **立即回零偏**(−460 量级) | 缓慢趋向场投影 |
| T2 磁铁逼近 → [8..13] | **不动**(MEMS 陀螺对静磁场不敏感) | 大幅摆动 |
| T2 磁铁逼近 → b1/b14 | 摆动(它们是 mag) | 摆动 |
| T3 平放 vs 垫 30° 静止读数 | **相同**(=零偏, 与姿态无关) | 不同(场投影随姿态) |
| T3 回平放读数 | 回到同一零偏 | 回到原投影(场稳定时) |
| 零偏扣除后"往返漂移" | **消失** | 不消失(场/姿态问题) |

判读: T1 定"速率型 vs 场型"是主判决;T2 定 [8..13] 与 b1/b14 是否同类;T3 定静止读数本质(bias vs 投影)。

### 15.7 b1/b14=磁力计的"电容漏洞"封堵(回应开发组反驳)

1. **钉死不漂移**: 磁铁驻留后 b1 = 恒值 1 保持 25s+(§14.8)—— 电容基线是漂移量, 不会钉死在整数不动;
2. **触摸不受调**: swipe 会话中触摸/滑动全程 b1 恒 246-248 —— 若是电容通道, 手指在板上必然强烈调制;
3. **地磁量级**: 滚转 90° 摆 ~40 counts, 折算 ≈ 地磁水平分量(25-50µT)量级 —— 电容通道无此角度相关性。
⇒ 维持 **b1/b14 = 磁力计两轴**;T2 双通道同测再做终验证。

## §16 [8..13] 身份判决实验(T1/T2/T3, 3981 帧, 2026-10-08)
**实验设计**(区分 gyro=速率型 vs mag=场型 vs 电容):
- T1: 静置→慢转90°(3s)→停→快甩回(0.5s)→停 —— gyro 应速度∝读数(慢转均值≈快甩峰值的 1/6);mag 幅度受场强封顶、与速度无关
- T2: 手柄静止悬空,磁铁 30→5cm 逼近 —— gyro 不动;mag 大摆
- T3: 平放 5s → 垫高 30° 静 5s —— gyro 读数相同(=零偏,姿态无关);mag 场投影必然不同

**实测结果**:
1. T1 幅度比:慢转均值偏离 ~350-460 LSB(≈21-28dps@2000)vs 快甩峰谷 ~1013(≈62dps)——比率 2.2×(速率比 6×),**不满足速度∝读数**,非干净陀螺特征(手速不可控,统计效力有限)
2. **T3 姿态静止对比(关键)**:平放 (−145,+30,−403) vs 后段静置 (−120,−230,−82) —— **同手柄不同姿态静止,均值差 Y+245/Z+303 LSB**。陀螺的零偏是常量、不随姿态变;场投影必然随姿态变 → **偏向磁力计**
3. b1/b14 磁响应再确认 ✓;[15]/[16] 全程 0(未碰触摸板,无污染)✓

**终版结论(工程判定,诚实标注残留不确定)**:
- [8..13] 的行为**不符合陀螺**(姿态相关、速度非线性),符合磁力计/场类传感器;与 §15 的 90° 往返实验互证
- 手柄硬件**内部**大概率有陀螺(MCU 融合需要,SDK 全栈也有 6DoF 手柄的 gyro 通道)——但 **BLE FFB4 帧不含角速度**
- 因此:**gyro 积分 3DoF 指向在本链路上不可用(任何标定都救不了),触摸拖动 + 加计倾斜 = 手机直连的物理上限**(此结论回答"之前的逻辑为什么不行":把非速率量当速率积分,必然漂移灾难)
- 残留不确定:帧内确切传感器身份需眼镜端 ROM 才能最终盖章;不影响任何已上线功能

## §17 积分判别终审(2026-10-08)——[8..13] 非陀螺,盖棺
**方法**:积分判别法(速度无关)。同一 90° 旋转,慢转 21s vs 快甩 3s:若为陀螺,两窗积分必相等(均=90°);若为场型,积分∝时间。
**实测**:慢转窗积分 −315°,快甩窗 −27°(**比值 11.7× ≈ 时长比 7×**)——积分随时间缩放 = 场型传感器。另:静置 5s 窗积分 −38/−74/−77°(静止不可能积分出角度)。
**附**:b[1]/b[14] 同法检验:慢转偏离积分 2476/1218 vs 快甩 104/33(24×∝时间)——同为场型,与地磁量级吻合。
**结案**:FFB4 = accel + mag(场型) + 按键 + 触点 + 电量,**无角速度**。gyro 积分 3DoF 在本链路物理不可用;指针定稿 = 触摸拖动 + 加计倾斜。样本:docs/vrhandle_integral_20261008.log

## §18 眼镜 IMU 60B 帧 · 完整定稿(2026-10-08, imu.bin 11468 帧全字段统计)
| 字节 | 类型 | 内容 |
|---|---|---|
| [0] | u8 | 报告 ID 0x01 |
| [1..7] | — | 头部/状态 |
| [8..15] | u64 LE | **纳秒时间戳**(帧增量 979693ns → 1021Hz) |
| [16..27] | 3×f32 | 归一化重力方向(模长恒 1.0) |
| [28..31] | u32 | 恒 1(有效标志) |
| [32..43] | 3×f32 | **陀螺 XYZ,单位 °/s**(静止噪声 0.1-0.7, 慢转 10-26 实测) |
| [44..47] | u32 | 恒 0 |
| [48..59] | 3×f32 | 磁力计 XYZ µT(模长 45.9=地磁场) |

**结论**: 眼镜 IMU = 9 轴全量(重力+陀螺+磁), 全 float, 1021Hz。**V2 ImuReader 已全量接入** AttitudeSolver(陀螺 D2R 转换正确, 磁力计已喂但 MAG_GAIN=0 — 眼镜内磁场被整机搅乱 43~61µT 实测)。此流是**眼镜自身**(头部)传感器; 手柄角速度走手柄↔眼镜私有链路, 不在此流中。
