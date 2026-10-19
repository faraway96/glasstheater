# GLASS CV10 真实标定数据完整获取路径 —— 逆向报告

工作目录 `/storage/emulated/0/Aicode/Vrglass`，目标 `hvapp32/libs/armeabi-v7a/`（ELF32 ARM / armeabi-v7a）。

> **一句话结论（颠覆原假设）**
> `/dev/hwvr1` + `ioctl(0xc0304807)` 拿到的 48 字节 `GlassOpticalInfo` **在渲染链路上根本没人读**。
> 渲染真正使用的畸变系数来自 **Android 系统属性 `hvr.distortion.key0..5`**，由
> `libvrsdk.so!VrGlassParams::GetGlassParams()` 用 `GetSystemProperty` + `sscanf_s("%f")` 读出。
> 这也解释了为什么用 Hmd.dll 工厂值 `setprop` 就能出画面 ——**它本来就是正确的注入点**。

---

## 1. 48 字节 `GlassOpticalInfo` 的字段布局

### 1.1 传输侧：`WalleCommon::ioGetGlassOpticalInfo()` @ `0x1055c`（ARM 模式，336 B）

```asm
1055c: e92d48f0  push  {r4,r5,r6,r7,fp,lr}
10568: e1a05000  mov   r5, r0                  ; r5 = this (WalleCommon*)
10570: f2c00050  vmov.i32 q8, #0
10574: e28d2014  add   r2, sp, #20             ; r2 = &ioctl 参数结构
10590: e2821020  add   r1, r2, #32
10594: f4410a0f  vst1.8 {d16-d17}, [r1]         ; 清零 buf[32..47]
10598: e2821011  add   r1, r2, #17
1059c: f4410a0f  vst1.8 {d16-d17}, [r1]         ; 清零 buf[17..32]
105a0: e2821001  add   r1, r2, #1
105a4: f4410a0f  vst1.8 {d16-d17}, [r1]         ; 清零 buf[1..16]
105a8: e3a01009  mov   r1, #9
105ac: e5cd1014  strb  r1, [sp, #20]            ; buf[0] = 9  (子命令/报告ID)
105b0: e3041807  movw  r1, #0x4807
105b4: e34c1030  movt  r1, #0xc030
105b8: ebfff57a  bl    dba8 <ioctl@plt>        ; ioctl(mHid, 0xc0304807, &buf)
105bc: e1a04000  mov   r4, r0                  ; r4 = ret
105c0: e3700001  cmn   r0, #1
105c4: da000014  ble   1061c                   ; ret <= 0 -> 失败分支
105c8: e28500b8  add   r0, r5, #184  @ 0xb8    ; ★ 目标 = this + 0xb8
105cc: e28d2014  add   r2, sp, #20
105d0: e3a01030  mov   r1, #48  @ 0x30         ; destMax = 48
105d4: e3a03030  mov   r3, #48  @ 0x30         ; count   = 48
105d8: ebfff575  bl    dbb4 <memcpy_s@plt>    ; memcpy_s(this+0xb8, 48, buf, 48)
105dc: e3500000  cmp   r0, #0
105e0: 0a00001e  beq   10660                   ; 成功
105e4: ...            ; 失败: log "memcpy_s mGlassOpticalInfo error."
1061c: ...            ; 失败: log "GetGlassOpticalInfo failed, ret(%d)"
```

**关键是这个字段在容器里的偏移**（同库其余 ioctl 家族佐证）：

| 目标偏移 | 大小 | 来源 | 结构体 |
|---|---|---|---|
| `this+0x0b8` | **48** | `ioctl 0xc0304807` | `mGlassOpticalInfo` |
| `this+0x0e8` | 16 | `ioctl 0xc0304810`（`ioGetOffsetInfo` @0x106ac） | 偏移信息 |
| `this+0x34`（=52） | 4 | `ioctl 0xc0044807`（`ioGetVendorInfo` @0xecc0） | `mVendor` |
| `this+0xa1a8` | 62 | `ioctl 0xc03e4807`（`ioGetVersionInfo`） | 版本字符串 |
| `this+0x68`（sp 局部） | 80 | `ioctl 0xc0504807`（`IoGetHallidayVersionInfo`） | Halliday 版本 |

`WalleCommon` 构造函数 @ `0xe740` 按顺序清零这些区域，证实布局：

```asm
e838: e28400b8  add  r0, r4, #184      ; this+0xb8
e83c: e3a01030  mov  r1, #48
e840: e3a02000  mov  r2, #0
e844: e3a03030  mov  r3, #48
e848: ebfffcb8  bl   db30 <memset_s@plt>   ; memset_s(this+0xb8, 48, 0, 48)
e84c: e28400e8  add  r0, r4, #232      ; this+0xe8
e850: e3a01010  mov  r1, #16
e85c: ebfffcb3  bl   db30 <memset_s@plt>   ; memset_s(this+0xe8, 16, 0, 16)
```

### 1.2 `ioctl` 命令字解

`0xc0304807` = `_IOWR('H'(0x48), 7, 48 字节)`

```
python3 tools/arm32_calib_dis.py ioctl 0xc0304807
  _IOC(0xc0304807): dir=3 size=48 type='H'(0x48) nr=7
    语义: READ|WRITE(_IOWR)
```

`dir=3` (READ|WRITE) + `size=48` **完全吻合 48 字节双向控制传输**。
请求结构 `buf[0]=9` 是子命令 ID，驱动器把 48 字节标定数据回填到 `buf`。

### 1.3 结构体内部字段

**走不通。** 我做了穷尽扫描，无法还原 48 字节内部的逐字段语义：

```bash
# 全库唯一读 this+0xb8 的地方是 e838（构造函数里的 memset_s 清零）
grep -nE "#184|0xb8" .work32/calib/walledev.text.asm
#   e838: add r0, r4, #184   <- memset_s 清零
#   105c8: add r0, r5, #184  <- memcpy_s 写入

# 没有任何 [rX, #184..#232] 的读取（vldr/vld1/ldr 都没有）
grep -nE "\[r[0-9]+, #(184|188|192|...|232)\]" .work32/calib/walledev.text.asm
#   -> exit 1，零命中
```

**证据链**：
1. `ioGetGlassOpticalInfo` 是 `libWalleDev.so` 的导出符号，但**全工程没有任何库导入或 `dlsym` 它**：
   ```bash
   for f in hvapp32/libs/armeabi-v7a/*.so; do
     readelf --dyn-syms -W $f | grep ioGetGlassOpticalInfo   # 只有 libWalleDev.so 自身
   done
   ```
2. `bl 1055c`（库内直接调用）**零命中**。
3. 指向 `0x1055c` 的函数指针 **零命中**（只出现在 `.dynsym`，即符号表本身）。
4. `libWalleDev.so` 里没有任何 `WalleCommon` 实例把它交给别人。

**结论**：这是**遗留 / 未接线的代码**。48 字节 blob 被 `memcpy_s` 填进对象后就烂在那里，从不被消费。因此**字段布局无法从消费端反推**——没有消费端。

> 若确要从头文件还原，建议另找华为 HVR SDK 的 `GlassOpticalInfo` 头（`dev_p` 路径提示 `native_src/server/dev_p…`），本任务范围内拿不到。

---

## 2. 数据的实际获取路径 —— 是 `open` + `ioctl`，不是 USB/libusb

### 2.1 `WalleCommon::openDev()` @ `0xeac0`（ARM，512 B）

```asm
eacc: e59f219c  ldr  r2, [pc, #412]  @ ec70   ; r2 = "/dev/%s"
ead8: e08f2002  add  r2, pc, r2               ; r2 = &"/dev/%s"
eaec: e28d0018  add  r0, sp, #24
eae4: e59f318c  ldr  r3, [pc, #396]  @ ec78   ; r3 = "hwvr1"
eaf0: e08f3003  add  r3, pc, r3               ; r3 = &"hwvr1"
eb00: e3a01020  mov  r1, #32
eb04: ebfffc1e  bl   db84 <sprintf_s@plt>     ; sprintf_s(buf, 32, "/dev/%s", "hwvr1")
eb50: e28d5018  add  r5, sp, #24              ; r5 = buf = "/dev/hwvr1"
eb54: e3a01000  mov  r1, #0                   ; flags = 0 (O_RDONLY)
eb58: e1a00005  mov  r0, r5
eb5c: ebfffc0b  bl   db90 <__open_2@plt>      ; ★ open("/dev/hwvr1", 0)
eb60: e1a04000  mov  r4, r0                   ; r4 = fd
eb64: e3700001  cmn  r0, #1
eb68: da000018  ble  ebd0                     ; fd<0 -> 失败分支
eb6c: e59f0134  ldr  r0, [pc, #308] @ eca8
eb70: e79f0000  ldr  r0, [pc, r0]
eb74: e5804000  str  r4, [r0]                 ; ★ 全局 fd 存入 GOT 槽 0x33000
eb78: ebfffc07  bl   db9c <ioGetVendorInfo>   ; 继续读 vendor
```

GOT 槽解析（`arm32_calib_dis.py got`）：

```
GOT 0x32bb0: reloc=('_ZN11WalleCommon4mHidE', 21, 208896)
        static value=0x0
        -> sym _ZN11WalleCommon4mHidE (size=4)
```

即 **`WalleCommon::mHid`** 就是那个 fd。

### 2.2 完整调用链

```
WalleCommon::openDev()                        @ 0xeac0
  sprintf_s(buf, 32, "/dev/%s", "hwvr1")
  fd = open("/dev/hwvr1", O_RDONLY)           @ eb5c  (__open_2)
  WalleCommon::mHid = fd                      @ eb74  (GOT 0x33000)

WalleCommon::ioGetGlassOpticalInfo()          @ 0x1055c
  buf[0] = 9
  ret = ioctl(mHid, 0xc0304807, buf)          @ 105b8
  if (ret > 0) memcpy_s(this+0xb8, 48, buf, 48)
  else log "GetGlassOpticalInfo failed, ret(%d)"
```

**其他 6 个 ioctl 全部在 `libWalleDev.so` 里（共 7 处）**，命令字同族：

```
0xc0044807  ioGetVendorInfo   (4 B)
0xc0054806  ioActiveDev / ioDeactiveDev
0xc03e4807  ioGetVersionInfo  (62 B)
0xc0504807  IoGetHallidayVersionInfo (80 B)
0xc0304807  ioGetGlassOpticalInfo (48 B)   ★
0xc0104807  ioGetOffsetInfo   (16 B)
```

### 2.3 是否 USB GET_FEATURE / libusb？

**不是（在这条链路上）。** 证据：

```bash
readelf -d -W libWalleDev.so | grep NEEDED
#  libdl.so  liblog.so  libandroid.so  libc.so  libm.so
#  -> 没有 libusb / libusbhost；也没有 usbfs 的 open("/dev/bus/usb/...")
```

- `NEEDED` 列表里**没有 libusb\***。
- 全库字符串里没有 `/dev/bus/usb`、没有 `usbfs`。
- 数据入口是**内核字符设备的 ioctl**。

真正的 USB → HID → 内核桥接发生在别处（读卡器/内核侧），userspace 只看见 `/dev/hwvr1` 这个字符设备。
**但如上所述，这条路径对渲染没有影响。**

---

## 3. `/dev/hwvr1` 的创建者与失败点

### 3.1 创建者

**内核模块 / 厂商 HID 驱动，不在 userspace。** 证据：

```bash
# 8/11 个 lib 全扫，只有 4 个库提到 hwvr
libHVRSDKServerApp.so      : /dev/hwvr1
libWalleDev.so             : hwvr1
libruntime_service_module.so: /dev/hwvr1, hwvr3
libvrsdk.so                : hwvr1
```

```bash
# 本机（Samsung SM-F7310，Android 16，内核 5.15.189）没有任何 hwvr 驱动残留
grep -i hwvr /proc/kallsyms          # 空
ls /sys/class | grep -i hwvr         # 空
ls /vendor/lib/modules | grep -i vr  # 空
grep -rl hwvr /vendor/etc/init/ /system/etc/init/ /vendor/etc/   # 空
```

注意：本机是**三星手机**，不是华为设备。`/dev/hwvr1` 是华为 Vision Glass 配件在**华为手机**上才有的节点；华为侧由 HID-over-USB 的 vendor 驱动（`hid-huawei-vr` 之类）+ `ueventd` 规则创建。三星 ROM 里自然不存在。

### 3.2 失败点在哪一步

**有两个独立的失败点，且第二个才是致命的：**

**失败点 A —— 遗留路径，失败了也无所谓：**

```
openDev()  ebf8..ec48:
  每 100 次调用打印一次 "open path(%s) failed: fd(%d)"
  然后 r8 = &retry_counter, 清零/累加
  -> 返回 -1
```
`open("/dev/hwvr1")` 直接 `ENOENT`，`ioGetVendorInfo` 等一串 ioctl 全部失败；
`ioGetGlassOpticalInfo` 会在 `105c4 ble 1061c` 走入失败分支，`memcpy_s` **根本不执行**，
`this+0xb8` 保持构造函数 memset 出来的全 0。

**失败点 B —— 真正影响渲染的那条：**

`hvr.distortion.*` 这些系统属性**没有任何 `.prop` 文件或 `.rc` 脚本在本机设置它们**：

```bash
grep -rl "hvr.distortion" /system /vendor /data     # 空
grep -rl "hvr\." /vendor/etc/init /system/etc/init  # 空
getprop | grep -c hvr                                # 30（但都是 persist/runtime 值）
```

在华为真机上，这些属性由 `libWalleDev.so` 驱动链路或者 `HVRSDKServerApp` 在读到眼镜标定后
`setprop` 写下去。**本机上它们是我们自己在先前的任务里用 `tools/hv32_distort.sh` /
`tools/hv32_factory.sh` 手工 `resetprop` 注入的**（这也证实了工厂值路径已经跑通）。

---

## 4. 有没有落盘缓存？

**有，但缓存的是 IMU/相机标定，不是眼镜光学标定。**

`libruntime_service_module.so` 里有一整套 `GetAndSaveCalibration`：

```
_ZN21GetAndSaveCalibration22getCalibrationFilePathEv   @ 0x8f4a4
_ZN21GetAndSaveCalibration10GetCamParaER10CameraParaRi
_ZN21GetAndSaveCalibration8SaveHelmetEv / SaveHandEv
_ZN21GetAndSaveCalibration7openDevEv
```

字符串证据（XML 缓存）：

```
'/SlamXml/vrglass.xml'
'/SlamXml/vrglassVN1.xml'
"WriteSlamXmlData"
"getcalibration final use xml:%s"
"getcalibration file is not valid, using default xml"
"getcalibration isDefaultXml[0]:%d,isDefaultXml[1]:%d,isDefaultXml[2]:%d"
"getcalibration Cannot find file:%s !"
"getcalibration deviceID:%d HashData:%s"
"getcalibration cameraPara[0].width:%d cameraPara[0].height:%d ..."
```

- 路径通过 `getCalibrationFilePath()` 拼 `/SlamXml/` 下的 XML，**是相机标定 + SLAM**，与 `GlassOpticalInfo` 无关。
- `getCalibrationFilePath` 前几条指令是 `std::string` 拷贝 + `basename` + `android_log_print`，**没有 `getenv`**（`"getEnv failed"` 出现在后面别的分支）。

**`/sdcard/vrsdk2.0/external_libs/dev/` 和 `/alg/`（出现在 `libHVRSDKServerApp.so` 0x4ab88 / `libWalleAlg.so`）**：
我在 `libHVRSDKServerApp.so` 里对这两个字符串做 xref 扫描（`ldr pc-rel` 和 `addw` 两种 PIC 惯用法都试了），**零命中 —— 它们是死字符串**。即使有引用也只是离线标定素材目录，不是运行时缓存。

**没有发现任何 `GlassOpticalInfo` 的落盘缓存。**

---

## 5. ★ 渲染实际会读的最小字段集（重点）

### 5.1 真正的消费端：`libvrsdk.so!VrGlassParams::GetGlassParams(GlassOpticalInfo&)` @ `0x62bb0`（THUMB，3068 B）

调用点：`VrGlassParams::VrGlassParams(ENUM_DEVICE_TYPE, VrPhoneParams*)` @ `0x61a04`

```asm
61a04: b5b0       push  {r4,r5,r7,lr}
61a08: b09c       sub   sp, #112
61a0a: 4604       mov   r4, r0                  ; r4 = this
61a10: e9c4 121d  strd  r1, r2, [r4, #116]      ; this->type = devType; this->phone = phoneParams
61a22: 4628       mov   r0, r5                  ; r5 = sp (112 B 栈上 GlassOpticalInfo)
61a24: f7db eb3c  blx   3d0a0 <memset_s@plt>    ; memset_s(sp, 112, 0, 112)
61a28: 4620       mov   r0, r4                  ; this
61a2a: 4629       mov   r1, r5                  ; &GlassOpticalInfo
61a2c: f7dd eb94  blx   3f158 <GetGlassParams@plt>   ; ★ 调用
61a30: b390       cbz   r0, 61a98               ; 返回 0 就跳过拷贝（保持全 0）
   ...            vld1.32/vst1.32 把 sp[0..111] 拷进 this+4..this+116
61a8a: 682a       ldr   r2, [r5, #0]            ; GlassOpticalInfo+0x00
61a8c: 9818       ldr   r0, [sp, #96]           ; +0x60
61a8e: 991a       ldr   r1, [sp, #104]          ; +0x68
61a90: e9c4 0219  strd  r0, r2, [r4, #100]      ; this->0x64, this->0x68
61a94: e9c4 131b  strd  r1, r3, [r4, #108]      ; this->0x6c, this->0x70
```

→ **`GlassOpticalInfo` 的实际大小是 112 字节**（`memset_s(sp, 112, ...)`），我们只关心前 0x70。

### 5.2 数据来源：4 个属性表循环

`GetGlassParams` 里 4 个几乎一模一样的循环：

```asm
; 循环 1（属性表 .data.rel.ro 0x119d0a = hvr.distortion.key0..5），6 次迭代
62d64: 48cc      ldr   r0, [pc, #816]  @ 62ea0    ; r0 = 0xb6f9e (PIC delta)
62d6a: 4478      add   r0, pc                       ; r0 = 0x119d0a  <- 属性名指针表
62d6c: 900b      str   r0, [sp, #44]
62d6e: 48cb      ldr   r0, [pc, #812]  @ 62ea4    ; "%f"?
62d70: 4478      add   r0, pc
62d72: 900a      str   r0, [sp, #40]
62d8a: 4620      mov   r0, r4                       ; r4 = sp+80 (92 B 数字缓冲)
62d8c: 215c      movs  r1, #92
62d8e: 2200      movs  r2, #0
62d90: 235c      movs  r3, #92
62d94: f7da e984 blx   3d0a0 <memset_s@plt>
62d98: 980b      ldr   r0, [sp, #44]
62d9a: f850 802b ldr.w r8, [r0, fp, lsl #2]         ; r8 = table[fp] = 属性名
62da0: f7da e9d8 blx   3d154 <strlen@plt>
62da8: 4622      mov   r2, r4                       ; r2 = 输出缓冲
62dac: f7da eba6 blx   3d4fc <GetSystemProperty@plt> ; ★ GetSystemProperty(name,len,buf,92)
62dca: 2004      movs  r0, #4
62dd6: 4621      mov   r1, r4
62dd8: f7da e9b0 blx   3d13c <...basic_string...C2>
62df2: f7db ec0c blx   3e60c <sscanf_s@plt>          ; sscanf_s(buf, "%f", &val)
62e16: 9810      ldr   r0, [sp, #64]                 ; val
62e18: f845 002b str.w r0, [r5, fp, lsl #2]          ; ★ out[fp] = val   (r5 = &GlassOpticalInfo)
62e56: f10b 0b01 add.w fp, fp, #1
62e5a: f1bb 0f06 cmp.w fp, #6
62e5e: d194      bne.n 62d8a
```

后 3 个循环结构相同，只是写入基址和迭代次数不同：

```asm
62f02: f105 0b18 add.w fp, r5, #24     ; 循环2  base = out+0x18, 6 次
63054: f100 0b30 add.w fp, r0, #48     ; 循环3  base = out+0x30, 6 次
6319e: f100 0b48 add.w fp, r0, #72     ; 循环4  base = out+0x48, 4 次
62fb6: f84b 002a str.w r0, [fp, sl, lsl #2]
63102: f84b 002a str.w r0, [fp, sl, lsl #2]
6324a: f84b 002a str.w r0, [fp, sl, lsl #2]
   62ffa: f1ba 0f06 cmp.w sl, #6
   63146: f1ba 0f06 cmp.w sl, #6
   6328e: f1ba 0f04 cmp.w sl, #4
```

日志字符串佐证（每次循环前打印）：

```
"setDistortionValue"      (循环 1)
"setDistortionValueB"     (循环 3)
"SetDispresiveValue"      (循环 4)
```

### 5.3 ★ 最终字段表（全部有 `.data.rel.ro` 指针表为证）

| 循环 | 写入基址 | 次数 | 属性名指针表 | 属性名 | 物理含义 |
|---|---|---|---|---|---|
| 1 | `out+0x00` | 6 | `.data.rel.ro 0x119d0a` | `hvr.distortion.key0..5` | 主畸变系数（G/左眼） |
| 2 | `out+0x18` | 6 | `.data.rel.ro 0x119d24` | `hvr.distortionR.key0..5` | 右眼畸变系数 |
| 3 | `out+0x30` | 6 | `.data.rel.ro 0x119d3a` | `hvr.distortionB.key0..5` | 蓝通道畸变系数 |
| 4 | `out+0x48` | 4 | `.data.rel.ro 0x119d54` | `hvr.dispresive.key0..3` | 色散（横向色差） |

`.data.rel.ro` 里 22 个连续指针（实测）：

```
0x00119d0c -> 0x00101817  hvr.distortion.key0    0x00119d24 -> 0x0010198f  hvr.distortionR.key0
0x00119d10 -> 0x0010182b  hvr.distortion.key1    0x00119d28 -> 0x001019a4  hvr.distortionR.key1
0x00119d14 -> 0x0010183f  hvr.distortion.key2    0x00119d2c -> 0x001019b9  hvr.distortionR.key2
0x00119d18 -> 0x00101853  hvr.distortion.key3    0x00119d30 -> 0x001019ce  hvr.distortionR.key3
0x00119d1c -> 0x00101867  hvr.distortion.key4    0x00119d34 -> 0x001019e3  hvr.distortionR.key4
0x00119d20 -> 0x0010187b  hvr.distortion.key5    0x00119d38 -> 0x001019f8  hvr.distortionR.key5
0x00119d3c -> 0x00101a7b  hvr.distortionB.key0   0x00119d54 -> 0x00101b65  hvr.dispresive.key0
0x00119d40 -> 0x00101a90  hvr.distortionB.key1   0x00119d58 -> 0x00101b79  hvr.dispresive.key1
0x00119d44 -> 0x00101aa5  hvr.distortionB.key2   0x00119d5c -> 0x00101b8d  hvr.dispresive.key2
0x00119d48 -> 0x00101aba  hvr.distortionB.key3   0x00119d60 -> 0x00101ba1  hvr.dispresive.key3
0x00119d4c -> 0x00101acf  hvr.distortionB.key4
0x00119d50 -> 0x00101ae4  hvr.distortionB.key5
```

其余填充字段：

| 偏移 | 大小 | 来源 |
|---|---|---|
| `out+0x58` | 4 | `vstr s0, [r5, #88]` @`62d1a` —— 由 `distortion`/`dispresive` 与视场比算出 |
| `out+0x64` | 4 | `str r0, [r5, #100]` @`62ce4` —— `= hvr.distortionB.key0` |
| `out+0x68` | 4 | `str r6, [r5, #104]` @`62ca8` —— `= hvr.distortionB.key1` |
| `out+0x6C` | 4 | 硬编码常量 |

**`hvr.radius` / `hvr.radiusR` / `hvr.radiusB` 不进这个结构体** —— 它们由
`VrGlassParams::setRadius` / `setRadiusR` / `setRadiusB` 读入到 `VrGlassParams` 自己的成员。
`GetGlassParams` 里对 `"f"` / `"P"` / `"BLA"` 之类字符串的引用是 `strstr` 参数（分辨视场/机型），不是属性名。

### 5.4 渲染侧怎么用：`VrDistortion::getDispresiveScale(float)`

`libvrsdk.so` @ `0x62088`（THUMB）—— 用 4 个系数做四次多项式（原文如此）：

```asm
62094: 684c      ldr   r4, [r1, #4]       ; r4 = 镜片参数对象
620a0: 6f20      ldr   r0, [r4, #112]     ; mode
620a2: 2802      cmp   r0, #2
620a4: d031      beq.n 6210a
620a6: 2801      cmp   r0, #1
620a8: d14c      bne.n 62144            ; 非 1/2 -> 走默认
620aa: ed94 0a02 vldr  s0, [r4, #8]      ; c1
620ae: ee29 2a09 vmul.f32 s4, s18, s18   ; d*d
620b2: ed94 8a01 vldr  s16, [r4, #4]     ; c0
620b8: ed94 1a03 vldr  s2, [r4, #12]     ; c2
620bc: ee00 8a09 vmla.f32 s16, s0, s18   ; s16 = c0 + c1*d
620c6: ed94 aa04 vldr  s20, [r4, #16]    ; c3
620ca: ee02 8a01 vmla.f32 s16, s4, s2    ; s16 += c2*d^2
620ce: f7dd e868 blx   3f1a0 <powf@plt>  ; powf(d, 3.0)
620dc: ee00 8a0a vmla.f32 s16, s0, s20   ; s16 += c3*d^3
620e0: f7dd e85e blx   3f1a0 <powf@plt>  ; powf(d, 4.0)
620fc: ed94 0a06 vldr  s0, [r4, #24]     ; c4
62104: ee01 8a00 vmla.f32 s16, s2, s0    ; s16 += c4*d^4
```

**这是非标准写法**：`c2 * d^2` 用 `vmul` 算，而 `c3`/`c4` 用 `powf(d,3)` / `powf(d,4)`。
标准 Brown-Conrady 是 `1 + k1 r² + k2 r⁴ + k3 r⁶`。

结合 `tools/hv32_distort.sh` 里的观察记录：

> `hvr.distortion.key0..5 全空 → VrVBO::setDistortion 烘出的 UV 缩放恒 0
>  → 畸变网格顶点 UV 塌缩到 (0,0) → 合成器把纹理 (0,0) 一个像素拉满全屏。`

完全吻合：`key0` 是二次项(k1)，`key1` 是四次项(k2)，`key2` 是六次项(k3)，`key3` 是八次项(k4)，
`key4/key5` 未用（0）。

### 5.5 ★ 手工构造最小假数据的方案

**不需要碰 `/dev/hwvr1`，不需要造 48 字节 blob，不需要 ioctl hook。** 只要 14 个属性：

```sh
# 最小可用集合（已被 tools/hv32_factory.sh 实践验证）
hvr.distortion.key0..5    # 主畸变 6 个，key4/key5 可留 0
hvr.distortionR.key0..5   # 右眼 6 个（单眼渲染时可与主通道相同）
hvr.distortionB.key0..5   # 蓝通道 6 个（可省，但缺省时 out+0x30/0x64/0x68 为 0）
hvr.dispresive.key0..3    # 色散 4 个（可留 0）
hvr.radius / radiusR / radiusB   # 半径，1.0
```

当前设备实测（已注入的工厂值）：

```
hvr.distortion.key0 = 0.9857    hvr.distortionR.key0 = 0.9857   hvr.distortionB.key0 = 0.9857
hvr.distortion.key1 = 0.3807    hvr.distortionR.key1 = 0.3807   hvr.distortionB.key1 = 0.3807
hvr.distortion.key2 = -0.5079   hvr.distortionR.key2 = -0.5079  hvr.distortionB.key2 = -0.5079
hvr.distortion.key3 = 0.5304    hvr.distortionR.key3 = 0.5304   hvr.distortionB.key3 = 0.5304
hvr.distortion.key4 = 0         hvr.distortionR.key4 = 0        hvr.distortionB.key4 = 0
hvr.distortion.key5 = 0         hvr.distortionR.key5 = 0        hvr.distortionB.key5 = 0
hvr.dispresive.key0 = -0.003    hvr.dispresive.key1 = -0.0079
hvr.dispresive.key2 = 0.0056    hvr.dispresive.key3 = 0.0078
hvr.radius = 1.0   hvr.radiusR = 1.0   hvr.radiusB = 1.0
```

**为什么这是"最小"**：`GetGlassParams` 的返回值和 `VrVParams` 构造函数里的 `cbz r0, 61a98`
决定 —— 只要 4 个循环都能把值读出来（哪怕是 0），结构体就被完整填入并被渲染消费；
**真正必需的只有 `hvr.distortion.key0..3` 这 4 个数**，其余都能给 0 或跟主通道一致。

---

## 6. 其他库是否也在读标定

| 库 | 是否读眼镜标定 | 证据 |
|---|---|---|
| **`libvrsdk.so`** | ✅ **唯一真正的消费者** | `VrGlassParams::GetGlassParams(GlassOpticalInfo&)` @`0x62bb0` + `hvr.distortion*` 18 条字符串 |
| `libWalleDev.so` | ⚠️ 只有遗留的 `ioGetGlassOpticalInfo` @`0x1055c`，**无人调用、无人消费** | 7 个 ioctl 家族；`bl 1055c` 零命中 |
| `libHVRSDKServerApp.so` | ❌ **不读** | 只导入 `access`/`fopen`，**没有 `open`/`ioctl`**；`/dev/hwvr1` 和 `/sdcard/vrsdk2.0/external_libs/dev/` 是死字符串（xref 零命中） |
| `libMobileSensor.so` | ❌ **完全无关** | `strings \| grep -i "calib\|distort\|optical\|glass"` **零命中** |
| `libruntime_service_module.so` | ⚠️ 有标定，但是 **IMU/相机 + SLAM**，不是眼镜光学 | `GetAndSaveCalibration` 类，`/SlamXml/vrglass.xml`，`/dev/hwvr3`（另一台设备） |

**依赖图（谁 NEEDED 谁）**：

```
libWalleDev      <- libremotevr, libvrpose, (自身)
libvrsdk         <- libGuardianArea, libremotevr, libruntime_service_module,
                    libvrunityplugin, libvrunitypluginExt, (自身)
libHVRSDKServerApp <- libremotevr, (自身)
libMobileSensor  <- libremotevr, libvrpose, (自身)
libruntime_service_module <- libGuardianArea, (自身)
```

`libvrsdk.so` 是渲染栈的公共底层（3 个上层库依赖它），所以 `hvr.distortion.*` 的注入
对所有渲染路径都生效 —— 这也是为什么属性注入方案是完备的。

---

## 7. 交付脚本

| 脚本 | 用途 |
|---|---|
| `tools/arm32_calib_dis.py` | **ARM32（ARM + Thumb-2）ELF 分析器**。子命令：`sec` / `sym` / `str` / `dis` / `at` / `xref` / `ioctl` / `got`。自动从符号 `st_value` 低位判 ARM/Thumb；注解 `ldr pc-rel`、`addw pc`、`adr` 三种 PIC 惯用法。 |
| `tools/arm32_calib_map.py` | 自动化还原 `GetGlassParams` 的「属性名 → 输出偏移」映射，并对照设备真实 `getprop` 值。 |

### 使用示例

```bash
# 解 ioctl 命令字
python3 tools/arm32_calib_dis.py ioctl 0xc0304807
#   _IOC(0xc0304807): dir=3 size=48 type='H'(0x48) nr=7

# 反汇编 + 注解 PIC 引用
python3 tools/arm32_calib_dis.py dis hvapp32/libs/armeabi-v7a/libWalleDev.so 0x1055c 0x106b0

# 查 GOT 槽 -> 符号
python3 tools/arm32_calib_dis.py got hvapp32/libs/armeabi-v7a/libWalleDev.so 0x32bb0
#   GOT 0x32bb0: reloc=('_ZN11WalleCommon4mHidE', 21, 208896)

# 查浮点常量
python3 tools/arm32_calib_dis.py at hvapp32/libs/armeabi-v7a/libvrsdk.so 0x636c0 16
#   0x636c0: ...  +0 0x3f7c56d6 f32=0.98570001 ...

# 一键还原字段映射
python3 tools/arm32_calib_map.py
```

### 已存的中间产物

- `.work32/calib/walledev.text.asm`（libWalleDev 全 `.text` 反汇编，35790 行）
- `.work32/calib/vrsdk.text.asm`（libvrsdk 全 `.text`，223502 行）
- `.work32/calib/hvrserver.text.asm`（libHVRSDKServerApp 全 `.text`）
- `.work32/calib/vrsdk_GetGlassParams.asm`（`GetGlassParams` 完整，1041 行）

> **对 `tools/arm32_pool.py` 的提醒**：该脚本假定 Thumb 且只处理 `ldr + add` 两段式；
> 对 `libWalleDev.so`（**ARM 模式**）会给出错误结果，且 `--findstr` 目前有 bug
> （`ValueError: too many values to unpack`）。本次分析用新写的 `arm32_calib_dis.py` 绕开了。

---

## 8. 走不通的路（明确记录）

1. **48 字节 `GlassOpticalInfo` 的内部字段语义** —— 走不通。没有任何代码读取 `this+0xb8`；
   全库唯一两处引用是构造函数 memset 和本函数的 memcpy_s。没有消费端就无从反推字段含义。
   需要华为 HVR SDK 的 `GlassOpticalInfo` 头文件。

2. **在本机验证 `/dev/hwvr1` 的创建者** —— 走不通。本机是三星 SM-F7310（Android 16），
   内核 5.15.189 中无 hwvr 驱动（`/proc/kallsyms` 零命中、`/sys/class` 无节点）；
   `/dev/hwvr1` 是华为手机侧 HID-over-USB vendor 驱动 + ueventd 创建的节点。
   要验证需在华为真机上 `dmesg | grep -i hwvr` + `ls -lZ /dev/hwvr1` 看 selinux 标签。

3. **`libHVRSDKServerApp.so` 里 `/sdcard/vrsdk2.0/external_libs/dev/` 的用法** —— 走不通。
   `ldr pc-rel` 与 `addw pc` 两种 PIC 惯用法 xref 扫描均零命中，是未被引用的死字符串。

4. **USB GET_FEATURE 的直接证据** —— 走不通（在 userspace 侧）。
   `libWalleDev.so` 的 `NEEDED` 只有 `libdl/liblog/libandroid/libc/libm`，无 `libusb*`。
   HID 报告/GET_FEATURE 发生在内核驱动内部，userspace 只能看到字符设备 ioctl。
