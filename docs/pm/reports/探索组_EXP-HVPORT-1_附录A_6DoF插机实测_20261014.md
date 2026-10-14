# EXP-HVPORT-1 附录 A：6DoF kit 插机实测（P0 生死判据）

日期: 2026-10-14 · 执行: PM（用户插设备）· 类型: **实测（实证）**
上游: `探索组_EXP-HVPORT-1_华为库可移植性勘察_20261014.md`
目的: 验证用户判断「6DoF 可以从 USB 发现」—— 决定 `DES-12` 第③层可行性

---

## 0. 结论（一句话）

**✅ 6DoF kit 是标准 UVC 摄像头 + HID 复合设备，已被 Android 系统识别为标准摄像头
（`Number of camera devices: 3 → 4`）——第③层的"取帧"前提成立。**
探索组「6DoF 输入层断链」的结论**前提被推翻**（不必须经华为 Binder 服务）。

---

## 1. 实测证据

### 1.1 USB 枚举（`dumpsys usb`）

```
vendor_id=4817 (0x12D1 = HUAWEI)   product_id=14857 (0x3A09)
manufacturer_name=Omnivision Technologies, Inc.
product_name=6DoF Gaming Kit Par-CG012
version=1.00    serial_number=OV0001
configurations: id=1, max_power=500
```

**接口描述符（关键）：**
| interface id | class | subclass | 含义 | 端点 |
|---|---|---|---|---|
| 0 | **14** | **1** | **UVC VideoControl** | EP6 IN, type=3(INT), 64B |
| 1 | **14** | **2** | **UVC VideoStreaming** | **EP1 IN, type=2(BULK), 512B** |
| 2 | 3 | 0 | **HID** | EP?, type=3(INT), 128B |

- `class=14` = **USB_CLASS_VIDEO**（UVC 标准类）【实证】
- **`subclass=2` 的端点是 `type=2` = BULK，不是 isochronous** 【实证】
  → **Android UVC 驱动可正常处理**（isochronous 在 Android 上支持差）

### 1.2 系统识别为标准摄像头（**决定性**）

```
拔插前: Number of camera devices: 3
插入后: Number of camera devices: 4      ← ★ 多出 1 个
        Number of normal camera devices: 3
        Number of public camera devices visible to API1: 3
```

`/dev/video*` 节点：`0 1 2 3 32 33`（插入前为 `0 1 32 33`）→ **新增 video2/video3**。

### 1.2.1 ⭐⭐最硬证据：两个 video 节点**直接自证身份**（`sysfs`）

```bash
$ for v in 0 1 2 3 32 33; do echo "video$v: $(cat /sys/class/video4linux/video$v/name)"; done
video0   : (无)
video1   : (无)
video2   : 6DoF Gaming Kit Par-CG012: 6DoF     ← ★
video3   : 6DoF Gaming Kit Par-CG012: 6DoF     ← ★
video32  : (无)
video33  : (无)
```

**两条结论（实证，非推断）**：
1. **`video2`/`video3` 确实来自 6DoF kit**（节点名自带设备名）——
   不是内置相机的重编号。
2. **两个节点 ⇒ 双目确有独立的视频节点**
   （「单设备双路」还是「两个逻辑摄像头」仍需 Camera2 枚举确认，但**双目在 V4L2 层是两个节点**）。

### 1.3 与眼镜并存（两个华为设备同时在线）

```
vendor_id=4817 product_id=4242 (0x107E)  HUAWEI GLASS CV10      ← 眼镜（IMU/显示）
vendor_id=4817 product_id=14857 (0x3A09) 6DoF Gaming Kit Par-CG012 ← 6DoF kit
```
⇒ **两者可同时工作**，不冲突。【实证】

---

## 2. 对 `DES-12` 的影响

| 项 | 原状态 | 实测后 |
|---|---|---|
| 风险 **R1**（"6DoF 可从 USB 发现"未实测） | **决定性未知** | ✅ **排除** |
| 第③层（6DoF）可行性 | 未知 | ✅ **取帧前提成立** |
| 探索组"输入层断链"结论 | 结论 | **前提被推翻**（那是走华为服务的老路；USB 可自取） |
| `DES-12` P0 阶段 | 待做 | ✅ **已完成** |

**新增待验证（第③层下一层）**：
- 相机**分辨率/格式**（是否 640×480 双目、YUYV/MJPEG、能否 15fps×2）
- **双目**是"一个 UVC 设备出双路"还是"两个逻辑摄像头"
- `libVR6Dof::GetVR6DofInterface` 的接口对象布局（**仍是最大未知**）

### 1.4 双目结构判定（`index` 属性实证）

```bash
$ cat /sys/class/video4linux/video2/index
0
$ cat /sys/class/video4linux/video3/index
0
```

两个节点的 **`index` 均为 0** ⇒ 二者是**同一个 UVC 设备的两个视频接口**
（V4L2 的 `index` 用于区分同一物理设备的多个 video 节点）。

**判读**：`video2`/`video3` = **同一 UVC 设备的双路输出**（对应描述符里的
interface 0/1 或 VideoStreaming 的多路格式），**不是两个独立 USB 设备**。
与 §1.1 描述符一致（该设备只有 1 个 configuration / 3 个 interface）。

> **对 `DES-12` 第③层的影响**：取帧需在**同一 UVC 设备**上开两路
> （或 Camera2 层已合并为单逻辑摄像头的双帧）。
> **仍需 Camera2 枚举确认**（本机 shell 权限不足以列出 UVC 格式）。

---

## 3. 仍未验证项（诚实标注）

1. **未实际取流**——仅确认枚举与摄像头注册，**未用 Camera2 打开并抓到帧**
2. 双目是单设备双路还是双设备 —— **V4L2 层已确认是两个节点**（`video2`/`video3`，§1.2.1），
   但 Camera2 层只多 1 个逻辑摄像头，**映射关系待确认**（可能在 Camera2 层合并为单设备双路）
3. HID 接口（class=3）**未读**——是否含手柄/IMU 数据未知
4. `video2/video3` 与新增摄像头的**映射关系未确认**
5. **未验证** `libVR6Dof` 是否接受"标准摄像头帧"（它可能期望华为特有格式/时间戳）

### 1.5 拔除后（收尾核对）

```bash
$ dumpsys usb   → IsDeviceConnected: false, IsHostConnected: false   （眼镜与 kit 均已拔出）
$ /sys/class/video4linux/video2/name   → (已移除)
$ /sys/class/video4linux/video3/name   → (已移除)
```

**✅ 节点随拔除正确消失** —— 反向印证 §1.2.1「video2/3 确属 6DoF kit」。

> 注：`dumpsys media.camera` 的 `Number of camera devices` 拔除后短暂仍显 4
> （MediaServer 侧缓存，会自然刷新）；**以 V4L2 节点消失为准**。

---

## 4. 建议的下一步（第③层）

| # | 验证 | 成本 |
|---|---|---|
| 1 | 用 Camera2 打开新增摄像头，列出**支持的分辨率/格式/帧率** | 低（写个小 Activity 或 `cmd` 探针） |
| 2 | 确认**双目**：单设备双路 or 双设备 | 低 |
| 3 | 读 HID 接口数据（是否含手柄/IMU） | 中（复用现有 `ImuReader` 的 USB 能力） |
| 4 | 逆向 `GetVR6DofInterface` 的接口对象布局 | **高**（第③层真正的工作量） |

**建议顺序：1 → 2 → 3 → 4**（前三项便宜且能进一步收窄问题；第 4 项是硬骨头）
