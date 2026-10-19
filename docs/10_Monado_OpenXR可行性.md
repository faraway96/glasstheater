# 10 · CV10 变身安卓通用 OpenXR 头显(Monado 路线)可行性研究

> 研究日期:2026-10-08
> 研究方法:克隆并逐文件精读两个参考仓库 + 抓取上游 Monado 锁定 commit 源码 + 对照本项目已验证事实
> 素材位置:`/storage/emulated/0/Aicode/Vrglass_re/monado_study/`(HuaweiVRGlass-ALVR、phonexr、monado_upstream/ 上游关键文件)
> 证据等级标注:**[实证]**=源码/文档原文可查;**[推测]**=基于实证的推断,未真机验证;**[待验证]**=必须真机/真环境确认
> **修订(2026-10-09,PM 落笔)**:「hidraw root」为 RE 期遗产措辞,与产品现状不符——产品 ImuReader 实走 **USB Host API 免 root**(`UsbManager.openDevice + claimInterface(true) + UsbRequest` 阻塞读,见 `ImuReader.java`;docs/02「工程化首选…免 root」早有定案)。全文相关表述已同步更正;原风险②「hidraw root 进程架构」降级重写为「IMU→runtime 进程通路设计」(壳 app 持 USB claim 经 localhost UDP 喂 runtime,或 in-process 直调——均免 root,不触产品零 root 红线)。
> **修订(2026-10-10,PM 落笔)**:「70Hz」表述定源勘误——CV10 EDID 实报 **90/70 双模式(3200×1600,默认 90Hz)**;「锁 70」实为华为手机内核 DP 驱动行为:EDID 名前缀匹配 "HUAWEIAV02/03"→dptx_vr=true→强制 70Hz 屏蔽 90(`dp_irq.c PREFERRED_FPS_OF_VR_MODE 70`,EXP-09 实证)。**OneUI 等非华为机=标准 DP 仲裁走 90Hz,用户态无换频途径**(SF set-user-preferred 实测无效)。GlassTheater 按 **90Hz 设计为终审基线**;本文各处「70Hz 锁帧/70fps」按「华为机 70/本机 90,帧率配置项双档可配」理解。displayId 为动态枚举(实测 9→10 重插漂移),严禁写死。详见 `docs/pm/reports/探索组_EXP-09_眼镜时序模式选择_20261010.md`。
> **修订(2026-10-15,素材整理)**:本文素材目录已**移出工作区**——由 `apk_work/monado_study/` 迁至 `/storage/emulated/0/Aicode/Vrglass_re/monado_study/`(224M/3064 文件,内容不变;同 f2fs 内原子 rename)。理由:该目录是 git 克隆的**素材**,不是工作区交付物,却使全树遍历类操作(glob/find)在同一 FUSE 卷上白跑 3000+ 文件。文内引用路径已全部同步改写(grep 实测：除本说明自身的引述外，旧路径残留 0)。**交叉引用提示**:本目录与 `Vrglass/` 是并列关系,`docs/pm` 下历史报告若见相对写法 `apk_work/monado_study/`,均指新位置。

---

## 0. 结论速览

**可行性裁决:可行(中高置信度)。** 走路线 B —— 在 Monado 上游 `openxr_android` target 上写 CV10 原生驱动 patch(PhoneXR 已证明该 target 在通用非华为 Android 上全链路可用),复用 GlassTheater 已验证的 hidraw IMU 流 / BLE 手柄 / 外接屏 SBS 渲染三件套。预估 **18~31 人日** 到"头动+显示+手柄+第三方 OpenXR 应用可跑"。最大风险:**Monado 合成器输出到 CV10 外接 DP 屏的 SBS/90° 旋转适配**(上游 display_id 硬编码为 0,需 patch);次要风险:**IMU 数据送入 runtime 进程的通路设计**(产品读流免 root 已实证,UDP 桥/in-process 二选一,见顶部修订注)。

三路线对比一句话:
- **路线 A(移植 HuaweiVRGlass-ALVR)**:❌ 该项目根本没有 CV10 驱动——它跑在**华为手机 + 华为专有闭源 OpenXR runtime**上,整个"驱动"都在华为手机里,非华为的 Z Flip5 上此路不通;只有**标定参数**(1552×1552/眼、70Hz、95°FOV、Y 镜像、摇杆 0.5 中心化)可直接搬。
- **路线 B(Monado 原生驱动)**:✅ 推荐。PhoneXR 用 **473 行 patch** 就在 Monado Android target 上加了两个控制器设备并换皮发布,证明:构建、安装、Khronos loader 发现(broker)、应用加载、UDP 设备数据注入全链路工程上成立。
- **路线 C(自研最小 OpenXR runtime)**:⚠️ 仅作后备。技术自由度最高,但 loader 兼容/broker 注册/重投影/Vulkan 陷阱全部自扛,40~60 人日起,性价比低于 B。

---

## 1. HuaweiVRGlass-ALVR 架构解析

> 仓库:`/storage/emulated/0/Aicode/Vrglass_re/monado_study/HuaweiVRGlass-ALVR`(单 commit:`a4e7576 feat(huawei): normalize thumbsticks and scale video defaults`,基于 ALVR v20.14.1)
> 规模:alvr 全 Rust 代码约 **38,400 行**;`client_openxr` 约 **5,500 行**,其中华为专版自增代码约 **350 行 Rust**(huawei_runtime.rs 56 行 + huawei_input.rs 68 行 + huawei_activity.rs 99 行 + lib.rs/interaction.rs/stream.rs 中的华为分支)+ 约 700 行 PowerShell 构建脚本 + Java Activity 2 个。

### 1.1 它是什么【实证】

ALVR(PC→安卓串流客户端)的华为专版 fork。README 明确写"目标设备是**连接 Huawei VR Glass 的华为手机**";真机为 HUAWEI LYA-AL00 + HarmonyOS 4.2(Android 10/API 29)+ **Huawei VR SDK Service 3.5.0.82** + **Huawei 6DoF Gaming Kit**(SLAM 摄像头 + 双手柄)。

### 1.2 运行时栈与数据流【实证】

```
┌─ 手机 APK: com.lht.huaweivr.alvr (armeabi-v7a, cargo-apk 构建) ─────────────┐
│  HuaweiVrLauncherActivity(2D 手机端入口)                                    │
│    → com.huawei.android.vr.PROMPT 官方 2D 提示页(hvrprompt.aar)             │
│    → 插眼镜后由 Huawei VR Launcher 进入 HuaweiVrActivity(VR 专用 Activity)  │
│  Rust 客户端(libalvr_client_openxr.so):                                    │
│    huawei_runtime.rs: JNI 调 com.huawei.hvr.LibUpdateClient.runUpdate()     │
│        └─→ 触发手机上已装的 HUAWEI VR SDK Service 加载配套 Runtime/IPC  ★    │
│    OpenXR 入口:fork 版 openxr crate(deps/openxrs-huawei),                  │
│      feature = huawei-loader-linked + huawei-openxr-1-0-3                   │
│      → xr::Entry::linked() 静态链 libopenxr_loader_huawei.so(华为官方       │
│        HVRSDK OpenXR 3.5.0.79 Demo 的 libxr_loader.so,SHA256 校验后打包)   │
│    huawei_activity.rs: Java Surface → ANativeWindow → 渲染线程              │
│    视频解码: MediaCodec H.264 优先 OMX.hisi.video.decoder.avc(海思硬解)    │
│      → Surface → ImageReader/AHardwareBuffer → GLES → XR swapchain          │
│    手柄: 6DoF Gaming Kit 手柄(带摇杆),摇杆归一化 + 圆形死区                 │
└──────────────────────────────────────────────────────────────────────────────┘
        ↓ OpenXR API
华为专有闭源 Runtime(SDK Service 进程,IPC):
  头显 6DoF 姿态 = 眼镜 SLAM 摄像头 + IMU(融合全在里面,应用层拿不到原始 IMU)
  显示 = acquire-bound 帧缓冲(每眼物理方向 90°,视频 Y 轴镜像由专版单独修)
        → CV10 面板 3200×1600 @70Hz,SBS
```

★ = 本项目最关键的一条实证:**应用层从不接触 CV10 的 IMU/显示硬件**。CV10 的全部"驱动"工作(SLAM、IMU 融合、显示扫描、畸变)都在华为手机内的专有闭源 runtime 里完成;客户端 APK 只是 OpenXR 的使用方。

### 1.3 依赖环境清单【实证】

| 依赖 | 来源 | Z Flip5 上可得性 |
| --- | --- | --- |
| `libopenxr_loader_huawei.so` | HVRSDK OpenXR 3.5.0.79 官方 Demo(SDK 目录,SHA256 固定校验) | loader .so 本身可拷,见下 |
| `hvrbridge.jar`(编译为 DEX) | 华为官方 SDK | 同上 |
| `hvrprompt.aar` | 华为官方 SDK 3.5 | 同上 |
| **HUAWEI VR SDK Service(手机上预装的系统级服务)** | 华为手机出厂 | **非华为机没有**【实证:文档写明目标为华为机;推断服务含系统权限/框架依赖,侧装不可行概率高——待验证】 |
| Huawei 6DoF Gaming Kit(SLAM) | 华为生态 | 同上 |
| `OMX.hisi.video.decoder.avc` | 麒麟 SoC 硬件编解码器 | SD 8 Gen 2 无此组件(有对应高通组件,ALVR 通用路径本就支持) |

### 1.4 可复用度评级

| 资产 | 评级 | 说明 |
| --- | --- | --- |
| 显示/光学标定参数 | **A(直接复用)** | 1552×1552/眼推荐交换链、70Hz、95°×95° 对称 FOV、IPD 63mm(±31.5mm)、每眼物理方向 90°、视频 Y 镜像、"FOV 不可被通用正交化算法扩到 102.8°"的教训 |
| 摇杆归一化算法 | **A(有条件)** | `X=clamp((raw-0.5)*2)`, `Y=clamp(-(raw-0.5)*2)` + r=0.12 圆形死区 + 外圈重映射,带单元测试;**适用于 6DoF 套装手柄的摇杆**。GlassTheater 的 BLE 3DoF 手柄帧是触摸板触点+五键(无摇杆字段),仅当后续确认 BLE 帧含摇杆类字段时才适用【待验证:与 `docs/vrhandle_协议逆向.md` 帧格式对照】。其"华为生态 0.5 中心"结论与我们逆向文档的生态定性互洽 |
| HiSilicon 解码时序经验 | **B(方法论)** | 立即渲染后 PTS 与 `head_pose_queue` 错位问题 + 从 Surface 时间戳反推 PTS 精确匹配——高通解码器上问题形态不同但方法论可借鉴 |
| ALVR 客户端本体 | **B(按需)** | 若 GlassTheater 未来要做 PC 串流(PC 端 ALVR server 开箱可用),fork 此仓库改 runtime 后端为路线 B 的 Monado 即可 |
| **Runtime 依赖链本身** | **C(不可复用)** | 华为 SDK Service/6DoF Kit 在非华为机不可得,这是本路线的死因 |

---

## 2. PhoneXR 架构解析(Monado-on-Android)

> 仓库:`/storage/emulated/0/Aicode/Vrglass_re/monado_study/phonexr`(commit `2026-09-27`);Monado 锁定 commit `a6d31c6c1ce5ab54c6a897328f963571a757e4e7`(见 `openxr-runtime/MONADO_COMMIT`)
> 规模:主 app ~110 个 Kotlin 文件 ≈ 25,000 行(Cardboard Hands:相机手部追踪/Joy-Con/播放器);**Monado 集成 patch 仅 473 行(新增约 375 行)**;另有 gearvr-shim(VrApi→OpenXR 兼容层)约 2,725 行 C++。

### 2.1 总体架构【实证】

```
┌─ "PhoneXR Runtime" APK ── Monado 上游 openxr_android target 换皮 ──────────┐
│  libopenxr_monado.so(arm64 + arm,multiArch,strip 后 ~25MB)              │
│  构建: gradle + externalNativeBuild cmake(XRT_FEATURE_SERVICE=ON 的      │
│        outOfProcess flavor + inProcess debug flavor),NDK 27               │
│  patch 内容(monado-phonexr.patch, 473 行):                               │
│   · android_prober.c: 自动探测时追加 2 个 android_hand_controller_create  │
│   · android_sensors.c: +375 行 phone_hand_controller(xrt_device):        │
│       localhost UDP :42424 收 "PH5 ..." 文本行(手部/Joy-Con 状态)         │
│       → 填充 XRT_DEVICE_TOUCH_PROFILE 的 19 个 input + grip/aim pose      │
│   · build.gradle/manifest: multiArch、extractNativeLibs、改名              │
│  broker(RuntimeBroker.java, 由 build_runtime_apk.py apktool 注入):       │
│   ContentProvider authority = "org.khronos.openxr.system_runtime_broker"  │
│   → Khronos OpenXR loader 查询 active runtime 时返回                       │
│     {package_name, native_lib_dir, libopenxr_monado.so}                   │
│   → 商店游戏零 patch 自动发现并加载 runtime  ★                             │
└────────────────────────────────────────────────────────────────────────────┘
        ↑ localhost UDP(:42424)                    ↑ Khronos loader 进程内加载
┌─ 主 app(Cardboard Hands)──────────────────┐   ┌─ 任意 OpenXR Android 应用 ─┐
│ MediaPipe 手部追踪 / 相机 AR / Joy-Con BLE  │   │ 普通安卓 APK,不需修改      │
│ HandTrackingService.kt 发姿态+按键文本包    │   │ (Android XR/Pico/Quest 新  │
└─────────────────────────────────────────────┘   │  游戏用 Khronos loader)    │
                                                  └────────────────────────────┘
另有 gearvr-shim: 伪 com.oculus.systemdriver(DriverLoader.load64/load32)
  → 自研 libvrapi.so(104 个符号对照原版 1.50 齐全)把 Gear VR/Quest 老
    游戏的 VrApi 调用翻译成 OpenXR → 老应用零改跑在 Monado 上
```

### 2.2 头显(HMD)设备与 IMU 通路【实证,读上游锁定 commit 源码】

- PhoneXR **没有写自定义 HMD 驱动**。头显 = Monado 上游 `src/xrt/drivers/android/android_sensors.c` 的 `android_device`:
  - NDK `ASensorManager` 订阅手机自带 **accelerometer + gyroscope**(没有用 rotation vector);
  - 融合器 = `m_imu_3dof_init(..., M_IMU_3DOF_USE_GRAVITY_DUR_20MS)`(重力 20ms 恢复的 3DoF IMU 融合),**仅姿态(3DoF)**,`get_view_poses` 用上游默认实现;
  - FOV/透镜参数来自 **Cardboard V1 校准 profile**(`u_cardboard_distortion_arguments`,支持从 cardboard QR profile 读 FOV/镜距,默认对称角)。
- 对照:CV10 眼镜自带 9 轴 1021Hz 完整定标 IMU(本项目已实证 USB Host API 免 root 可读),数据质量**优于** PhoneXR 依赖的手机传感器通路;且含磁力计 → yaw 有绝对参考(上游 3DoF 融合无 mag,yaw 漂移靠重力约束)。

### 2.3 显示通路【实证,读上游锁定 commit 源码】

关键发现(对本项目价值最大):

- `comp_window_android.c`(Monado 主合成器的 Android 窗口后端)调用
  `android_custom_surface_async_start(vm, context, **display_id=0**, title, preferred_display_mode_id=0)`
  —— **上游此版本把 display_id 硬编码为 0**,但底层机制支持任意 display。
- `android_custom_surface.cpp`(src/xrt/auxiliary/android/):
  - in-process 模式:`MonadoView.attachToActivity()` —— SurfaceView 注入客户端 Activity(`TYPE_APPLICATION`);
  - **out-of-process 模式:`DisplayManager.getDisplay(display_id)` → `createDisplayContext(display)` → `MonadoView` 以 `TYPE_APPLICATION_OVERLAY`(系统悬浮窗)加到指定 display 上** ★
- `MonadoView.java` = 普通 `SurfaceView` + SurfaceHolder 回调 → native 侧拿 ANativeWindow → `vkCreateAndroidSurfaceKHR` → 合成器在此窗口上做 Vulkan 渲染(eyezoom/层合成/distortion 走 comp_render 全套)。

★ 对 CV10 的含义:**Monado 合成器"渲染到指定 display_id 的悬浮窗"是现成能力**。CV10 在 DP-alt-mode 下就是 Android 的第二块 display(GlassTheater 已验证其存在并可 Presentation 渲染),理论上只需:①把 display_id 从 0 改为 CV10 的 displayId(上游一行 + 探测逻辑);②悬浮窗尺寸设为 3200×1600 SBS;③处理 90° 物理方向与 Y 镜像(GlassTheater 已掌握其规律)。风险点是悬浮窗布局在"镜像型外接屏 vs 独立 display"两种形态下的行为差异【待验证】。

- 权限代价:`TYPE_APPLICATION_OVERLAY` 需要 `SYSTEM_ALERT_WINDOW`(设置里手动开"显示在其他应用上层"或 `adb shell appops set ... SYSTEM_ALERT_WINDOW allow`)【实证机制,具体授权路径待真机验证】。

### 2.4 OpenXR loader 如何接入应用【实证】

三层发现机制,全部零修改适配普通应用:
1. **Khronos 系统级 loader + system_runtime_broker**:Android XR/Pico/新 Quest 游戏内置的 Khronos OpenXR loader 查询 `org.khronos.openxr.system_runtime_broker` ContentProvider → RuntimeBroker 返回 runtime 包名/so 路径(loader 查询协议:`openxr/{major}/abi/{abi}/runtimes/active/0`)。
2. **GameLauncher + VisibilityProvider**:解决 Android 11+ package visibility,商店游戏经 runtime 的 launcher 启动并获得 URI grant。
3. **gearvr-shim(VrApi 兼容层)**:伪 `com.oculus.systemdriver` APK + 自研 `libphonexr_vrapi.so`,劫持 Gear VR/老 Quest 游戏的 VrApi 加载,翻译为 OpenXR;`glBlitFramebuffer` 把游戏 GL 纹理拷进 OpenXR swapchain;`setprop debug.phonexr.vrapi.product` 切换 gearvr/go/quest 设备身份。
4. 另有 `android:multiArch` + `extractNativeLibs=true`,让 32 位老游戏(armeabi-v7a)也能加载 32 位 runtime 库。

### 2.5 可复用度评级

| 资产 | 评级 | 说明 |
| --- | --- | --- |
| Monado openxr_android 构建链(gradle+cmake、NDK27、Eigen/CJSON 预取) | **A** | 照抄即可;PhoneXR 证明上游 commit a6d31c6 可在通用 Android 构建 |
| RuntimeBroker + GameLauncher + VisibilityProvider 注入方案 | **A** | 直接搬 `build_runtime_apk.py` 思路(apktool 注 dex + provider) |
| UDP 设备桥模式(prober 追加 xrt_device + localhost UDP 文本协议) | **A** | 手柄 BLE→姿态融合放 app 进程、UDP 注入 runtime,与本团队 Kotlin 现状最匹配 |
| `android_custom_surface` 外接 display 渲染机制 | **A(需 patch)** | display_id 改为可配置 + CV10 SBS/旋转适配 |
| gearvr-shim 思路 | **B(远期)** | 若要跑存量 Gear VR 手游可参考;非首期目标 |
| 主 app 的 Cardboard/手部追踪部分 | **C** | 与本项目无关 |

---

## 3. CV10-on-Monado 可行性裁决:三路线对比

共同前提(本项目已验证事实,引用自任务背景与既有文档):
- CV10 = DP-alt-mode 外接屏(3200×1600@70Hz, SBS,每眼物理方向 90°,Y 镜像)+ HID 60B@1021Hz 9 轴 IMU(float、完整定标、USB Host API 免 root 可读)+ BLE 手柄(20B@50-100Hz,加计+磁计+五键+触摸板+电量,**帧内无角速度**)。
- Z Flip5:SD 8 Gen 2、KernelSU root、LSPosed、**非华为**(华为官方栈整体不可用)。

| 维度 | A:移植 ALVR 项目"CV10 驱动" | **B:写 Monado 原生驱动(推荐)** | C:自研最小 OpenXR runtime |
| --- | --- | --- | --- |
| 本质 | 在华为手机+华为闭源 runtime 上跑 ALVR 客户端 | 在上游 openxr_android target 上加 cv10 driver + 显示 patch + broker | 从 OpenXR loader/instance/session/swapchain/compositor 全部自写 |
| CV10 驱动可移植性 | **不存在驱动可移植**(驱动在华为闭源 runtime 内)【实证】 | 写真驱动:hidraw IMU→融合→xrt_device;BLE 手柄同模式 | 同 B,但融合/合成器也自己写 |
| Z Flip5 兼容 | ❌ 死路(依赖 HUAWEI VR SDK Service/6DoF Kit)【实证+高置信推测】 | ✅ PhoneXR 证明非华为通用 Android 全链路可行 | ✅(理论) |
| 显示通路 | 华为 runtime 内部处理,不可控 | `comp_window_android` + `android_custom_surface` 现成支持指定 display_id【实证】,改一行+适配 | 自写 overlay/Presentation 输出 |
| 手柄通路 | 6DoF Kit 手柄摇杆代码不适用我们的 BLE 3DoF 手柄 | UDP 桥模式照抄 PhoneXR;3DoF accel+mag 融合已在 GlassTheater 实现 | 自写 |
| 应用兼容 | 只支持 ALVR 串流场景 | Khronos loader broker 自动发现(商店 OpenXR 应用)+ 可扩展 VrApi shim | 全靠自实现 loader 兼容性 |
| 工作量(人日) | N/A(路线不可达;仅参数搬运 ~0.5 天) | **P1~P5 合计 18~31**(见 §4) | **40~60+**(loader 1.1 全量入口、broker、swapchain 三后端 GLES/Vulkan、重投影) |
| 最大风险 | — | ①SBS/90° 在悬浮窗通路上的适配 ②IMU→runtime 进程通路(免 root;UDP 桥/in-process) ③性能(合成器全量渲两眼+畸变) | 应用兼容长尾、重投影质量、单人维护面过大 |
| 适用场景 | 仅当你手里同时有华为手机 | **本项目** | B 失败后的技术储备/特殊需求 |

**裁决:选 B。** A 的价值降级为"参数表 + 串流备选";C 列为后备,不在 P1~P5 内实施。

### 3.1 路线 B 的风险登记册

| 风险 | 等级 | 依据 | 缓解 |
| --- | --- | --- | --- |
| 悬浮窗(TYPE_APPLICATION_OVERLAY)投到 CV10 外接 display 的 SBS 尺寸/方向行为未知 | 高 | 机制实证、行为未测【待验证】 | 先 P1 在现有 GlassTheater 壳里用 dumpsys display + overlay 实验窗口验证;不行则退回"comp 输出到 in-process Activity Surface → 该 Activity 用 Presentation 渲到眼镜屏"(GlassTheater 已验证通路) |
| IMU 数据送入 runtime 进程的通路与桥接延迟(原「hidraw root」已修正:产品读流走 USB Host API 免 root) | 低 | `ImuReader.java` usbfs 免 root 读流【实证】;UDP 桥延迟/长时读流功耗未测 | 方案 i:壳 app 持 USB claim 读流 → localhost UDP 喂 runtime(与手柄 UDP 桥同构,PhoneXR 同款);方案 ii:in-process flavor 同进程直调;P1 定案 |
| CV10 只有 70Hz、无低持久性模式控制,合成器帧率锁定 70 | 低 | ALVR 文档实证 70Hz | comp 帧率配置项对齐 70 |
| 融合 yaw 漂移:m_imu_3dof 无 mag | 中 | 上游融合器源码实证【实证】 | CV10 IMU 含磁力计 → 在驱动内做 Mahony/complementary 加 mag 约束,或复用 GlassTheater 手柄融合算法移植为 C |
| 性能:8 Gen 2 跑全量 Vulkan 合成器(两眼 1552² + 畸变) | 中 | 无实测【待验证】 | 首期可关闭高开销 pass、用 comp_render_gfx 基础路径;P5 实测 |
| 上游 commit 追踪:monado 迭代快,patch 冲突 | 低 | PhoneXR 锁 commit 的做法【实证】 | 同样锁 commit a6d31c6,定期 rebase |
| 非 OpenXR 应用(华为 VR 桌面生态、普通播放器)不认 OpenXR | 固有 | — | 不属于本路线目标;GlassTheater 自有壳继续覆盖 |

### 3.2 增量登记(2026-10-09,EXP-08 后,PM 落笔)

| # | 更新 | 等级 | 依据 |
| --- | --- | --- | --- |
| 1 | 上游 commit 追踪:锁 commit 已落地为 CI 常量 + 242 行 patch(干净 a6d31c6 树 `git apply --check` 过);且素材树 `/storage/emulated/0/Aicode/Vrglass_re/monado_study/monado/` 即该 commit,未来 rebase 有本地基准 | 低→更低 | `xr/patch/monado-glasstheater-p1a.patch`;EXP-08 报告 §5 |
| 2 | 显示适配:P1 阶段**显示零 patch 成立**——上游 comp_window_android.c 硬编码 display_id=0 恰=P1「手机屏预览」形态;改 display_id 工作纯推至 P3 | 高(不变,P1 面收窄) | monado_upstream/comp_window_android.c L95 |
| 3 | 新增:CI 单点依赖 gitlab.freedesktop.org(全量 clone 含 tags,数百 MB);workflow 已带 checkout/gradle cache,失败显式报错可换镜像 | 新·低 | xr/workflows/glasstheater-runtime-build.yml |
| 4 | 新增:hello_xr Android gradle task 名未经实跑 | 新·低 | workflow 该 job `continue-on-error`,不影响主产物 |
| 5 | 新增:本机 Termux 工具链受限(可用内存 1.6GB vs 需 6GB+;无官方 linux-aarch64 NDK;apt https 挂起怪癖)——native 构建确定性走 CI;APK 手术工具链(aapt/d8/zipalign/apksigner/JDK17)本机完整实证 | 新·低 | EXP-08 报告 §1 |
| 6 | 新增:release 正式签名流程未定(P1a 产 debug 签名包+未签名 release;上架前须定 keystore 管理) | 新·低 | EXP-08 报告 §5-6 |

---

## 4. 推荐架构 + 分期计划

### 4.1 推荐架构图

```
Z Flip5 (SD 8 Gen 2, KernelSU, LSPosed)
│
├─ GlassTheater 壳 app(现有 Kotlin 资产)
│   · BLE GATT 手柄服务(已验证)→ accel+mag 3DoF 融合(mag 约束 yaw,已实现)
│   · 手柄 UDP 发送端(仿 HandTrackingService.kt 的 PHx 文本协议)
│   · usbfs 免 root reader(已验证的 60B@1021Hz 解析,ImuReader)→ UDP 喂 IMU 原始帧
│   · 应用 launcher / 状态页 / 权限引导(overlay 授权、连接眼镜)
│
├─ "GlassTheater Runtime" APK = Monado openxr_android(target commit a6d31c6)+ patch:
│   ① cv10_hmd.c(xrt_device):UDP 收 IMU 帧 → 9 轴融合(带 mag yaw 约束)
│      → orientation(+ angular velocity)+ 预测;FOV/IPD 用 ALVR 实测标定硬编码
│   ② cv10_controller.c(xrt_device):UDP 收手柄姿态+按键+触摸板 → TOUCH 类 profile
│      (五键/触摸板映射,摇杆仅当 BLE 帧确认有摇杆字段时按 ALVR 归一化处理)
│   ③ 显示:android_prober 注册上述设备;comp_window_android display_id 改为
│      CV10 displayId(运行时探测),悬浮窗 3200×1600 SBS + 90°/Y 镜像适配
│   ④ RuntimeBroker(GameLauncher/VisibilityProvider)照搬 PhoneXR
│
└─ CV10 眼镜(DP 3200×1600@70 SBS)+ BLE 手柄(物理硬件)
        ↑ Khronos loader broker 发现 → 任意 OpenXR Android 应用零改运行
```

### 4.2 分期计划(工作量单位:人日;合计 18~31)

| 期 | 内容 | 产出 | 验收标准 | 估时 |
| --- | --- | --- | --- | --- |
| **P1 研究/骨架** | 用 PhoneXR 锁定 commit 构建 openxr_android runtime APK 并安装 Z Flip5;broker 注入;手机自带传感器跑通一个 OpenXR hello-world(cube);dumpsys 确认 CV10 displayId;验证 IMU 经 UDP 桥喂 runtime 的延迟与长时稳定性;裁决悬浮窗 vs Activity-Surface 显示方案 | 可安装的 runtime APK + hello-world 截图/录屏 + 风险登记册更新 | hello-world 以手机传感器姿态渲染;CV10 displayId/overlay 或 Presentation 通路二选一定案 | 2~3 |
| **P2 头动** | cv10_hmd.c:UDP IMU 帧接入 + 9 轴融合(mag 约束 yaw)+ 预测;标定硬编码(95° FOV/±31.5mm/70Hz) | hello-world 由 CV10 IMU 驱动视角 | 转头延迟体感 <30ms(含显示通路);yaw 无可见漂移(1 分钟静置 <2°);低头/仰头不翻滚 | 5~8 |
| **P3 显示** | comp_window_android display_id patch + MonadoView 尺寸/SBS/90°/Y 镜像适配;70Hz 锁帧 | 画面完整投到 CV10 双眼 | 双眼 SBS 无翻转/镜像;畸变可接受(先无畸变校正,直线即可);稳定 70fps 半小时不掉帧发热可控 | 5~10 |
| **P4 手柄** | cv10_controller.c + 壳 app UDP 桥:五键/触摸板/电量;3DoF 姿态(mag 约束 yaw 的既有 Kotlin 融合移植/复用);指针射线(可参考 docs/09 官方指针算法) | OpenXR 应用内手柄可见可用 | 按键延迟 <50ms;指针指向误差可玩;触摸板滑动映射滚轮/摇杆 | 3~5 |
| **P5 应用实测** | Khronos loader broker 实测 2~3 个真实 OpenXR 应用;性能调优(comp pass 裁剪、分辨率档位 1536²/896² 两档);长稳测试 | 兼容性报告 + 调优后的发布配置 | 至少 1 个第三方 OpenXR 应用完整可玩;30 分钟无崩溃;记录不支持名单及原因 | 3~5 |

里程碑决策点:P1 结束时若 overlay 到外接 display 不可行 → 启用备选显示方案(comp in-process Activity Surface → Presentation),工期 +3~5 人日,总估时上限变为 ~36 人日。

---

## 5. 硬约束提醒(设计时不可违背)

1. **手柄无角速度**:BLE 20B 帧只有加计+磁计 → 3DoF 姿态只能 accel+mag 融合,yaw 依赖 mag 约束,上限就是"指方向"级:快速甩动会失锁、磁环境差会偏航。xrt_device 报 orientation 时**不要**伪造 angular velocity,预测只做 1 帧内插。指针类交互必须容忍此精度(参考 docs/09 官方算法的阻尼思路)。
2. **Z Flip5 非华为**:官方栈(HUAWEI VR SDK Service、6DoF Gaming Kit、HiSilicon 解码器、华为 OpenXR runtime)全部不可用;任何方案不得引入对它们的运行时依赖。ALVR 专版仓库只当"参数表 + 串流备选"用。
   > **范围澄清(2026-10-14,用户决策)**:本条**只约束产品主线**。华为库移植走**独立 app**(`hvapp/`,零耦合、可单独删除)属**例外**——允许上 CI 私有仓,**不进公开仓、不进对外发布产物**。见 `STATE.md §10.8` 与 `DES-12`。
   > 另:`libvrsdk` 经取证**不依赖华为服务进程**(渲染在**调用者进程**,`DT_NEEDED` 仅 `libipcclient`+系统 GL 栈),故它不是"官方栈运行时依赖",而是可独立加载的客户端渲染库(见 `EXP-HVPORT-2`)。
3. **眼镜 IMU 数据质量极佳**(1021Hz、9 轴、float、完整定标、重力归一化):这是相对 PhoneXR 手机传感器(典型 60~200Hz,且上游只订阅 accel+gyro)的代差优势——头动质量不应劣于任何手机方案;融合器值得投入(含 mag 的 9 轴融合 + 预测),不必沿用 m_imu_3dof 的无 mag 3DoF。
4. **显示通路已验证**:Presentation/Surface → CV10 SBS 双眼已实测可用;每眼 90° 物理方向 + Y 镜像规律已掌握(ALVR 侧也独立印证了同一组现象)。Monado 显示 patch 的不确定性仅在于"合成器悬浮窗通路"而非"CV10 屏本身"。
5. **root 边界(2026-10-09 修正)**:产品 IMU 读流经 USB Host API,**免 root**——产品零 root 红线不受影响;runtime 与壳 app 间的数据通道(UDP 桥)要设计成可降级(桥断开 → 头显报 lost 追踪而不是崩溃)。
6. **锁 commit**:Monado 上游演进快,整条链锁 a6d31c6(与 PhoneXR 相同),升级是独立工程行为。

---

## 6. 诚实标注:实证 / 推测 / 待验证

### 源码实证(本仓库内可复核)
- ALVR 项目为华为手机 + 华为专有 runtime 路线,无任何 Monado 驱动代码:`HUAWEI_VR_GLASS.md` 全文、`huawei_runtime.rs`(LibUpdateClient.runUpdate)、`prepare-huawei-openxr.ps1`(HVRSDK libxr_loader.so SHA256 校验)、`Cargo.toml`(openxrs-huawei fork,huawei-loader-linked)。
- PhoneXR 为 Monado 路线:`openxr-runtime/monado-phonexr.patch` 全文(473 行)、`MONADO_COMMIT=a6d31c6`、`build_runtime_apk.py`(apktool 换皮+broker 注入+签名)、`broker/.../RuntimeBroker.java`(org.khronos.openxr.system_runtime_broker 协议)、`vrapi-driver/.../DriverLoader.java` + `gearvr-shim/STATUS.txt`(VrApi 兼容层、104 符号)。
- 上游 Monado(commit a6d31c6)机制:`android_sensors.c`(ASensor accel+gyro → m_imu_3dof 3DoF + Cardboard profile FOV)、`comp_window_android.c`(display_id=0 硬编码)、`android_custom_surface.cpp`(out-of-process 经 DisplayManager+TYPE_APPLICATION_OVERLAY 支持任意 display_id)、`openxr_target_CMakeLists.txt`(in-process 链接 comp_main;out-of-process 链 ipc_client)、`openxr_android/build.gradle`(gradle+cmake 双 flavor)。文件均存 `/storage/emulated/0/Aicode/Vrglass_re/monado_study/monado_upstream/`。
- 华为桌面解包资产:`apk_work/extract/assets/bin/Data/Managed/HVRCORE.dll` 存在,与 ALVR 文档"华为 Unity SDK 以 0.5 为摇杆中心"的表述方向一致(未做 IL 反编译逐句核对)。

### 推测(有依据,未实测)
- HUAWEI VR SDK Service 无法在 Z Flip5 侧装运行(依据:ALVR 文档明确目标华为机、服务为系统级 IPC 组件;未实测侧装)。
- 工作量数字(P1~P5 各期)为基于代码规模与改动面的估计。
- comp_render 全量合成在 8 Gen 2 上的性能余量。

### 需真机/真环境验证
- TYPE_APPLICATION_OVERLAY 悬浮窗投到 CV10 外接 display 的实际尺寸/方向/SBS 行为(P1 首要实验)。
- IMU 免 root 读流(壳 app 进程)经 UDP 桥喂 runtime 的长时稳定性、功耗与桥延迟。
- CV10 displayId 的枚举形态(dumpsys display)、70Hz 模式切换。
- BLE 手柄→UDP 桥→xrt_device 的端到端延迟。
- 第三方 OpenXR 应用(商店来源)经 broker 的实际发现/加载成功率。

---

## 附:本研究的素材与命令痕迹

- 克隆:`git clone --depth 1 https://github.com/LHT02/HuaweiVRGlass-ALVR.git` / `https://github.com/samrat1games/phonexr.git`(均成功)
- 上游抓取:`https://gitlab.freedesktop.org/api/v4/projects/monado%2Fmonado/repository/tree?ref=a6d31c6...` 与 `-/raw/a6d31c6.../<path>`
- 关键文件本地副本:`/storage/emulated/0/Aicode/Vrglass_re/monado_study/monado_upstream/`(android_sensors.c、comp_window_android.c、android_custom_surface.cpp、MonadoView.java、openxr_android build.gradle、openxr target CMakeLists)
