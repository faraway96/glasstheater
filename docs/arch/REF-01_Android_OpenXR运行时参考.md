# REF-01 Android 上的 OpenXR 运行时：业界怎么接、开源参考有哪些

> 取证日期：2026-10-19 · 全部结论有源码/官方文档出处
> 素材：本机 `Vrglass_re/monado_study/{monado,phonexr,HuaweiVRGlass-ALVR}`（已克隆的真实上游树）
> 用途：给 ARCH-01 §9 提供"业界标准做法"基线，避免自创机制

---

## 0. 一句话

**Android 上没有任何"厂商特权"，只有一个公开协议：Khronos loader 通过 ContentProvider 问
`org.khronos.openxr.system_runtime_broker` "该加载哪个 runtime"。谁回答得早、回答得对，谁就是 runtime。**
这不是破解，是 Khronos 明确定义的机制，官方文档写在 `openxr_loader_negotiation.h`。

---

## 1. 标准发现机制：两条并存，互为备份

Khronos loader 在 Android 上有**两条**发现 runtime 的路径：

### 1.1 路径 A：ContentProvider broker（**现代主流，Android 11+ 必须**）

loader 查询这个固定 authority：

```
content://org.khronos.openxr.system_runtime_broker/openxr/{major}/abi/{abi}/runtimes/active/0
                                                                          ↑ 可选 /functions
```

返回一张 cursor，列定义**在源码里写死**：

| 列 | 含义 |
|---|---|
| `package_name` | runtime 的 APK 包名 |
| `native_lib_dir` | 该 ABI 下 so 所在目录的**绝对路径** |
| `so_filename` | `libopenxr_monado.so` 之类 |
| `has_functions` | 0/1，是否需要按名字查函数 |

响应示例（取自 phonexr `RuntimeBroker.java`，可直接抄）：

```java
MatrixCursor cursor = new MatrixCursor(
    new String[]{"package_name", "native_lib_dir", "so_filename", "has_functions"});
cursor.addRow(new Object[]{getContext().getPackageName(), libraries, LIBRARY, 0});
return cursor;
```

**关键点**：这个 Provider **声明在 runtime 自己的 APK 里**。也就是说
—— "我是 runtime" 这件事，是 runtime 自己举手回答的，不需要系统预装、不需要 root。

### 1.2 路径 B：`VrListenerService` + Intent（旧路，Daydream 时代）

```xml
<service android:name="...MonadoVrListener"
         android:exported="true"
         android:permission="android.permission.BIND_VR_LISTENER_SERVICE">
    <meta-data android:name="org.khronos.openxr.OpenXRRuntime"
               android:value="libopenxr_monado.so" />
    <intent-filter>
        <action android:name="android.service.vr.VrListenerService" />
    </intent-filter>
</service>
```

这是 Android 的 **VR Mode**（`android.software.vr.mode` feature）路由。新设备上已弱化，
但**保留不冲突**——Monado 上游两个都声明了。

### 1.3 还有第三条：纯 `OpenXRRuntimeService` intent

```xml
<service android:name="...RuntimeService" android:exported="true">
    <meta-data android:name="org.khronos.openxr.OpenXRRuntime.SoFilename"
               android:value="libopenxr_monado.so" />
    <meta-data android:name="org.khronos.openxr.OpenXRRuntime.MajorVersion"
               android:value="1" />
    <intent-filter>
        <action android:name="org.khronos.openxr.OpenXRRuntimeService" />
    </intent-filter>
</service>
```

注意这个 Service **`onBind()` 返回 `null`**（`RuntimeService.kt` 实测）——
它存在的唯一目的是**通过 manifest 暴露 meta-data**，让 loader 能读到 so 名字。
**不是**一个真的要 bind 的服务。

> ⚠️ 这一点很重要：我们项目里壳侧 `XrServiceBinder` bind 的是
> `org.freedesktop.monado.ipc.MonadoService`（**IPC 控制面**，Monado 独有），
> **不是**这个 `OpenXRRuntimeService`（标准发现面）。两者别混。

---

## 2. 第三方应用怎么"看见"runtime（Android 11+ 包可见性）

这是新手最容易踩的坑：**Android 11 起应用默认看不见别的包**。
一个商店下载的 OpenXR 游戏，它的 manifest 里**不会**写 `<queries>` 指向某个 runtime
（它不知道用户装了谁）。于是 loader 查 broker 时**被系统挡住**，说"没找到 runtime"。

标准解法（phonexr `GameLauncher.java` 实测）：

> Android 会让一个包**对某个给它授予了 Content URI 的应用可见**。
> 于是 runtime 自己写一个空 Provider，启动游戏时把它的 URI 塞进 `ClipData` 并带
> `FLAG_GRANT_READ_URI_PERMISSION`。

```java
Uri uri = Uri.parse("content://" + VisibilityProvider.AUTHORITY + "/" + component.getPackageName());
Intent game = new Intent(Intent.ACTION_MAIN)
    .setComponent(component)
    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION);
game.setClipData(ClipData.newRawUri("PhoneXR", uri));
startActivity(game);
```

配合三个 manifest 件：

| 件 | 作用 |
|---|---|
| `VisibilityProvider`（空 ContentProvider） | 被授权的 URI 载体，本身不返回数据 |
| `GameLauncher`（透明 Activity） | 唯一入口：runtime 用它拉起游戏 |
| `QUERY_ALL_PACKAGES` 权限 | **runtime 侧**需要（它要看到游戏才能拉起）；游戏侧不需要 |

**所以"商店游戏零改运行"不是魔法**，是三件事：broker 回答 + launcher 授权 + 用户从 launcher 进。

---

## 3. 开源参考仓库（按可用度排序）

| 仓库 | 是什么 | 对本项目的价值 |
|---|---|---|
| **[Monado](https://gitlab.freedesktop.org/monado/monado)** `src/xrt/targets/openxr_android/` | 上游 Android target，**我们已在用** | ⭐⭐⭐⭐⭐ 发现机制、manifest、`RuntimeService`/`VrListener` 三件套的**权威来源** |
| **[phonexr](https://github.com/samrat1games/phonexr)** | Monado on Android 的**最小可行 patch**（473 行） | ⭐⭐⭐⭐⭐ 本项目已参考；`RuntimeBroker`/`GameLauncher`/`VisibilityProvider` 三件 Java 可直接抄 |
| **[Collabora 的 OpenXR on Android 演讲](https://indico.freedesktop.org/event/3/contributions/130/attachments/46/126/android-slides.pdf)** | 官方讲解"Android 上跑 OpenXR" | ⭐⭐⭐⭐ 机制权威解释（含源码） |
| **[OpenXR-SDK-Source](https://github.com/KhronosGroup/OpenXR-SDK-Source)** `src/loader/android_utilities.cpp` | **loader 侧真身**，broker 查询实现在这 | ⭐⭐⭐⭐ 想搞清"loader 到底问什么/期待什么"读这里 |
| **[OpenXR-SDK-Source](https://github.com/KhronosGroup/OpenXR-SDK-Source)** `openxr_loader_negotiation.h` | 协商协议定义 | ⭐⭐⭐ 协议条文 |
| **[HuaweiVRGlass-ALVR](https://github.com/LHT02/HuaweiVRGlass-ALVR)** | 华为手机 + 华为闭源 runtime 的 ALVR 客户端 | ⭐ 只可搬标定参数（**驱动不可搬**，见 §5） |
| **[ALVR](https://github.com/alvr-org/ALVR)** | PC→Android 串流，自带 OpenXR client | ⭐⭐ 串流场景参考，非 runtime 实现 |

> 本机已有 Monado / phonexr / HuaweiVRGlass-ALVR 三份完整树，**不用再下载**。

---

## 4. 各家真机是怎么做的（分类）

| 类型 | 代表 | 做法 |
|---|---|---|
| **系统级预装 runtime** | Meta Quest、Pico、Samsung Galaxy XR（Android XR） | runtime 是**系统镜像的一部分**，broker 由系统组件回答，应用商店分发时自动可见（系统给 `<queries>` 白名单） |
| **可侧装 runtime** | **Monado on 普通 Android**、phonexr | 就是本篇 §1~§2 的公开机制：自己声明 broker + launcher 授权。**不需要系统改** |
| **厂商闭源 runtime** | 华为（HVRSDK）、部分国产 | SDK Service 进程 + 专有 IPC，**第三方无法复用**（ALVR 项目就是死在这） |
| **Android XR（Google 官方）** | Galaxy XR、未来设备 | Google 提供 **OpenXR 官方支持**，runtime 内建；开发者用 OpenXR API 即可，无需关心底层 |

**对我们这条线最有参考价值的是第二类**——因为 CV10 + 三星手机就是"普通 Android + 可侧装 runtime"。

---

## 5. 一个必须说清的坑：华为路线为什么不可复制

`HuaweiVRGlass-ALVR` 看起来最像（正好是 CV10 眼镜！），但**它的"驱动"根本不在 APK 里**：

```
华为手机（LYA-AL00, HarmonyOS 4.2）
  └─ APK: com.lht.huaweivr.alvr（只是 OpenXR 的使用方）
       └─ JNI → com.huawei.hvr.LibUpdateClient.runUpdate()
            └─→ 触发手机上预装的 HUAWEI VR SDK Service（系统级）加载
                 └─→ 华为专有 runtime：SLAM/IMU 融合/显示扫描/畸变 全在里面
```

**在非华为机上，那一环不存在，整条链断。** 所以：

| 资产 | 可搬性 |
|---|---|
| 显示标定参数（1552²/眼、70Hz、95° FOV、Y 镜像） | ✅ 可搬（当参考值） |
| 摇杆归一化算法 | ✅ 可搬（若手柄帧有摇杆字段，实测**没有**） |
| **运行时/驱动本体** | ❌ **不存在可搬的东西** |

---

## 6. 对 ARCH-01 的直接结论

| 结论 | 影响 |
|---|---|
| **发现机制不需要自创** | 我们的 `xr/patch/monado-glasstheater-p1a.patch` 已经注入了 broker/launcher/visibility 三件套，**方向是对的**，与上游 Monado/phonexr 完全一致 |
| **`RuntimeService` 不是 IPC 面** | 它是 manifest meta-data 载体，`onBind` 返回 null。我们 bind 的 `MonadoService` 是 Monado 自己的 IPC，两者要分清 |
| **第三方应用必须从 launcher 进** | 这是 Android 11+ 的**通用约束**，不是我们的缺陷。产品文案应体现"从本应用启动 OpenXR 应用" |
| **不需要系统权限、不需要 root** | 全链路公开机制。与我们的"零 root 红线"完全兼容 |
| **`QUERY_ALL_PACKAGES` 只给 runtime** | 壳 App 不需要；runtime APK 需要（要看到游戏）。⚠️ 上架合规需说明 |
| **Android XR 的官方路线不必追**（详见 §7） | 它是系统级内建、**不能装到普通手机**；但 **API 面向 OpenXR 一致**，将来换 XR 设备成本低 |

---

## 7. Android XR 是什么？我们能直接用吗？

这是**最容易混淆**的一点，必须把三件东西分清楚——它们名字像，实质完全不同：

| 名字 | 是什么 | 能用吗 |
|---|---|---|
| **Android XR（平台）** | Google 的新 XR **操作系统**（基于 Android，但**不是 AOSP**）。系统级集成：runtime、合成器、追踪、输入全部由系统提供 | ❌ **不能**。它不是能装的 SDK，是**设备出厂就带**的系统 |
| **Android XR SDK**（Jetpack XR） | 给 XR 设备做应用的开发工具包（Jetpack Compose for XR、SceneCore 等） | ⚠️ 能编译，但**跑不起来**（见下） |
| **OpenXR（标准 API）** | Khronos 的跨厂商 API，Android XR **也是用 OpenXR** | ✅ **能用，而且我们已经在用** |

### 7.1 为什么"不能直接跑在普通手机上"

Android XR 的 runtime 是**系统镜像的一部分**，和 Quest/Pico 一样的形态：

```
普通 Android 手机（如我们的 Z Flip5）
   └─ 没有 Android XR 系统组件
        └─ 没有系统级 OpenXR runtime
             └─ Android XR SDK 应用装不上/跑不起来
```

官方给的替代方案只有**模拟器 / AVD**（Android Studio 里的 XR 虚拟设备），
那是给"开发调试"用的，**不是给真机跑的**。

**直接证据（来自我们的项目本身）**：我们已经在用**侧装 Monado runtime** 在普通 Android 上跑通了 OpenXR——
如果 Android XR 能在普通手机上用，这个项目根本不需要存在。

### 7.2 那 Android XR 对我们意味着什么？

**三个判断**：

| 判断 | 依据 |
|---|---|
| **不能替代 Monado 路线** | Android XR 要求设备出厂内建；我们的 Z Flip5 不是 XR 设备 |
| **但 API 层是同一套** | 两者都用 OpenXR。我们的 runtime 实现（Monado）与 Android XR 在**应用侧完全兼容** |
| **是长期利好，不是短期选项** | 将来若换到 Android XR 设备（Galaxy XR 等），OpenXR 应用**零改**即可跑；反过来说，我们为 OpenXR 做的适配不会白费 |

### 7.3 一个可能被误解的点

有人在 Galaxy XR 上侧载 APK、解锁 bootloader，就以为"Android XR 很开放"。
**那是"在 XR 设备上装普通 APK"，不是"在普通手机上装 Android XR"。** 方向相反，别搞混。

### 7.4 和 Monado 路线的对比（决策用）

| 维度 | Monado（我们现在走） | Android XR（官方） |
|---|---|---|
| 能否用在 Z Flip5 + CV10 | ✅ 已验证可行 | ❌ 不可能 |
| 是否需要专用设备 | ❌ 普通 Android 即可 | ✅ 必须 Android XR 设备（Galaxy XR 等） |
| 谁提供 runtime | **我们自己**（Monado + patch） | 系统预装（Google） |
| 畸变/硬件适配 | **我们要自己做**（这就是本项目的核心工作） | 系统已适配该设备的光学 |
| 应用兼容性 | 标准 OpenXR 应用可跑 | 标准 OpenXR 应用可跑 |
| 自由度 | 高（能改到驱动层） | 低（只做应用） |
| 成本 | 高（自维护 runtime） | 低（但要有设备） |

**一句话**：**Android XR 是"买现成设备"的路线，Monado 是"自己造 runtime"的路线。**
你手里的 CV10 + Z Flip5 决定了只能走后者——而这恰好也是本项目存在的意义。

---

## 8. 参考出处清单

- Khronos loader 的 Android 实现：[OpenXR-SDK-Source `src/loader/android_utilities.cpp`](https://github.com/KhronosGroup/OpenXR-SDK-Source/blob/main/src/loader/android_utilities.cpp)
- 协商协议头：[`openxr_loader_negotiation.h`](https://github.com/KhronosGroup/OpenXR-SDK-Source/blob/main/include/openxr/openxr_loader_negotiation.h)
- Monado Android target manifest（三服务并存的实例）：`monado/src/xrt/targets/openxr_android/src/main/AndroidManifest.xml`
- Monado `RuntimeService.kt` / `MonadoVrListener.kt`：`monado/src/xrt/targets/android_common/`
- phonexr `RuntimeBroker.java` / `GameLauncher.java` / `VisibilityProvider.java`：`phonexr/openxr-runtime/broker/`
- Collabora 官方演讲：[OpenXR on Android — Source Included](https://indico.freedesktop.org/event/3/contributions/130/attachments/46/126/android-slides.pdf)
- Android XR 官方文档：[OpenXR on Android XR](https://developer.android.com/develop/xr/openxr/get-started)
- Monado 项目与 v25 发布：[How Monado became the foundation for OpenXR runtimes](https://www.collabora.com/news-and-blog/news-and-events/how-monado-became-the-foundation-for-openxr-runtimes.html)
