# EXP-HVPORT-2 — `hvrInit` 契约核实（结论翻转）

- 日期：2026-10-14
- 组别：探索组（受用户指令「再核实一遍 hvrInit 的处理」驱动）
- 性质：**对 EXP-HVPORT-1 / DEV-HVPORT-1 结论的复核**，结论 **翻转**
- 方法：`readelf` 依赖取证 + 自研 ARM64 调用图工具（`tools/arm64_dis.py`）
  + 华为自有 C# 层 IL 反汇编（`dnfile`/`dncil`，复用 `rea-work/disasm.py` 环境）
- 证据等级：**静态逆向（高）+ 产品代码（高）**；**动态实测未做**（工具链阻塞，见 §6）

---

## 1. 一句话结论

> **`hvrInit` 的契约已解开，且它不依赖华为服务进程。**
> 上一轮"渲染发生在服务进程、App 只提交纹理 ⇒ P4 大概率不可行"的判断 **是错的**。
> 修正为：**P4（用华为渲染库 + CV10 出画面）技术上前提成立**，
> 唯一硬门槛仍是 **21 个畸变参数需为 CV10 重标定**（该成本不变）。

---

## 2. 契约（确定）

```c
// 语义等价于产品路径
int hvrInit(jobject activity);      // 单参数：Android Activity 的 raw jobject
```

**三条独立证据同时指向「单参数 jobject」**：

| # | 证据 | 方法 | 结果 |
|---|---|---|---|
| E1 | `hvrInit` 导出位置 | `readelf --dyn-syms` | 同时导出在 `libvrsdk.so` 与 `libHvrApi.so` |
| E2 | 入口指令 | 原始编码解码 | `libvrsdk` 的 `hvrInit` 入口 `mov x19,x0` 后**无任何对 x1 的保存**；`libHvrApi` 的 wrapper 同样只保存 `x0` ⇒ **arity = 1** |
| E3 | **产品代码** | HVRCORE C# IL 反汇编 | `rendermgr.txt:1661` `InitNative()`：`new AndroidJavaClass("com.unity3d.player.UnityPlayer")` → `GetStatic("currentActivity")` → **`HVR_SetInitVariables(activity.GetRawObject())`** |

**E3 是决定性证据**：`HVR_SetInitVariables` 的调用图与 `hvrInit` **逐条同构**（§3），
故 `hvrInit` 与产品实际入口是同一套初始化的两个门面，参数即 **Activity 的 jobject**。
这同时解释了 `libvrsdk` 内的守卫串 `[%s][%s:%s](%d): activity is null`（源码 `native_src/schedule/src/HvrApi.cpp`）。

---

## 3. `hvrInit` 的真实调用图（修正后，工具已交叉验证）

```
hvrInit:                                              [0x58f6c, 524B]
  pthread_mutex_lock
  __android_log_print("Enter hvrInit")
  HvrFWMessageProc::RegisterExitCallback(void(*)(void))
  HvrFWMessageProc::RegisterPluginCallback(int(*)(const char*,const char*))
  HvrFramework::SetListener(FWEventListener*)
  HvrFramework::SetCurrentActivity(jobject)      ← 参数落点
  HvrFramework::Init()
  operator new  →  NativeIpcCaller::NativeIpcCaller()
  NativeUpdateThread::GetInstance()
  initGLExtFunctionPointer()                     ← 在【调用者进程】初始化 GL 扩展
```

产品路径对照（`libvrunityplugin.so` → C# `HVR_SetInitVariables`）：

```
HVR_SetInitVariables:                                 [0x1cbec, 492B]
  HvrFWMessageProc::RegisterExitCallback(...)
  HvrFramework::SetListener(...)
  HvrFramework::SetCurrentActivity(jobject)      ← 同
  HvrFramework::Init()                           ← 同
  operator new  →  NativeIpcCaller::NativeIpcCaller()   ← 同
  HVR::getHandle()
```

> **工具可信度说明**：`tools/arm64_dis.py` 的 PLT 映射先经 AArch64 布局校正
> （PLT0 = 32B，其后每项 16B；`.plt` = 32 + 16×1368 已核验），
> 并用 **`hvrDeinit` 与 `hvrInit` 的对称性**做交叉验证
> （`hvrDeinit` → `HvrFramework::UnsetCurrentActivity` / `Uninit`，与 `hvrInit` 的
> `SetCurrentActivity` / `Init` 严格对称），排除错位误读。

---

## 4. 「不需服务」的四条独立证据 ⭐

这是本次翻转的核心。上一轮据 `EXH-HVPORT-1` 报告 §1.3（IPC = 共享内存 + 命令字）
推断"渲染在服务进程"，**属于把"存在 IPC 通道"误读成"渲染依赖 IPC"**。

| # | 证据 | 方法 | 结论 |
|---|---|---|---|
| **S1** | `libvrsdk.so` 的 `DT_NEEDED` | `readelf -d` | **只有** `libipcclient` + `liblog/libGLESv3/libEGL/libjnigraphics/libandroid/libc/libm/libdl`。**无 `libipcserver`、无 `libHVRSDKServerApp`、无 `libhiai`、无 `libhivrar_fd`** ⇒ 渲染库是**客户端库**，GL/EGL 上下文在**调用者进程** |
| **S2** | 全库 `initClient` 调用点 | 全 `.text` 扫描 `bl→PLT` | **全局仅 1 处**：`ImmApi::initial()`（`native_src/device/src/ImmApi.cpp`） |
| **S3** | `ImmApi::initial` 的调用者 | 同法扫 `libvrsdk` | **零调用者**（该符号为导出，供**服务侧**使用）⇒ `hvrInit` 路径上**不存在**服务连接 |
| **S4** | `hvrRenderSubmitFrame` 调用图 | 反汇编 | 纯本地：`memset_s` / `VrMatrix4::getIdentityMatrix` / `getAngleMatrix` / `memcpy_s` / `HVR::getHandle` / `NativeUpdateThread::NotifyUpdate` / `pthread_mutex_*` —— **无任何 IPC 调用** |

**佐证（本地渲染路径客观存在，非推测）**：
- 字符串 `EnableLocalRender!`、`before localRender->start`、`in ~LocalRenderer`
- 类符号 `LocalRenderer::ThreadLoop / drawFenceUI / getShowTexId / processEvent / setTouchDown / removeRoll(VrQuaternion)`、`AVRLocalRender`
- 源文件 `native_src/localrender/src/VrLocalRenderer.cpp`
- 系统属性 **`hvr.render.apprender`**（"app render" 开关）
- `hvrRenderStart` 调用图同样纯本地（`gettid` / `HVR::getHandle` / 日志）

---

## 5. 顺带修正的既有错误

| 位置 | 原描述 | 实际（本次取证） |
|---|---|---|
| `hvapp/.../MainActivity.java:115` 注释 | "**libHvrApi 的 `JNI_OnLoad`** 找 `LibUpdateClient.getVrSdkLibPath(Context)` → dlopen → 转发 55 个 hvr\* API" | **`JNI_OnLoad` 只打日志**（220B，仅 2 处 `__android_log_print`，**无 dlopen、无 GetStaticMethodID**）。`LibUpdateClient` 的查找与 `libvrsdk` 的 dlopen 发生在**首次调用某个 `hvr*` wrapper 时**（懒加载）。`libHvrApi` 的 `hvrInit` wrapper 有 1484B 正说明内含**首次解析**逻辑 |
| EXP-HVPORT-1 转述 | "渲染在服务进程，App 只提交纹理" | 见 §4：渲染在**调用者进程**；服务侧复用 `libvrsdk`（`libruntime_service_module` 的 `DT_NEEDED` 含 `libvrsdk`）才造成"服务也渲染"的外观 |

**另附**：`libvrsdk.so` 内嵌 **完整 OpenXR 实现** —— `native_src/openxr/src/` 下 14 个文件
（`HxrInstance/Session/Swapchain/Compositor/Space/Input/Event/Binding/Path/System/Helmet/Controller/Functions/Negotiate`），
与 EXP-HVPORT-1 §1.7 发现的 `xrNegotiateLoaderRuntimeInterface` 自洽。

---

## 6. ✅ 动态实测——**已完成并通过**（2026-10-14 19:46）

**结论：`hvrInit(activity)` 在三星 Z Flip5（非华为机）上返回 `0`（成功），进程未崩溃。**

```
I hvprobe : calling hvrInit(0x6f9039ce58) ...
I hvprobe : hvrInit returned 0
I GT-HV   : ✓ hvrInit 返回 0（0 = 成功）
```

**这一步的意义**：它是本报告 §2/§3/§4 全部静态结论的**物理确证** ——
契约猜对了（否则会崩或返回错误码）、且**确实不需要华为服务**（非华为机上返回成功）。

### 6.1 实测方法（工具链问题已就地解决）

**卡点**：hvapp 构建链（`aapt`/`ecj`/`d8`）不含原生编译，需链接器；而 termux
`ld.lld` 是**坏符号链接**（`ld.lld → lld`，`lld` 本体缺失）。

**解法（无需用户介入）**：
1. `apt-get download lld` **可用**（只有 `install` 阶段因 dpkg 的 PATH 检查失败）
   → 取到 `lld_21.1.8-3_aarch64.deb`；
2. 用 **Python 手写 ar 解析 + tarfile** 解包（绕过坏掉的 dpkg），取 `usr/bin/lld`；
3. 安装后 `clang -shared -fPIC -nostdlib` **成功产出 arm64 .so**
   （`-nostdlib` 一举绕过缺失的 `libclang_rt.builtins.a`）。

> 📌 **可复用经验**：termux 上「包已安装但可执行文件缺失」的坏符号链接，
> 可用 `apt-get download <pkg>` + Python 解包直接取二进制，无需修 apt/dpkg。

### 6.2 交付物（均已入库）

| 文件 | 作用 |
|---|---|
| `hvapp/jni/hvprobe.c` | JNI 胶水（6.0KB）：`dlopen(libvrsdk.so)` + `dlsym` 10 个关键符号；**无头文件依赖**（本机 bionic 无 `dlfcn.h`，故自声明系统函数） |
| `hvapp/src/com/vrglass/hv/Probe.java` | Java 侧：位掩码 → 文字翻译（**刻意不用 `NewStringUTF`**，避免手写 JNI 函数表索引） |
| `hvapp/libs/arm64-v8a/libhvprobe.so` | 编译产物（6.0KB，仅依赖 `libdl`/`liblog`） |
| `hvapp/.../MainActivity.java` | 两阶段 UI：阶段①自动（安全）、阶段②**按钮显式触发**（VD3「提示不代操作」）；另支持 `--ez autoprobe true` 供无法点屏的场景 |

**阶段① 实测输出**：`resolved mask = 0x3ff` → **10/10 符号全部解析成功**
（`hvrInit` / `hvrDeinit` / `hvrRenderStart` / `hvrRenderSubmitFrame` /
`hvrGetHelmetInfo` / `hvrTrackingStart` / `hvrTrackingGetPosture` /
`hvrTrackingSetOrientation` / `hvrSetProperty` / `hvrGetProperty`）。

### 6.3 实测中的两个附带发现

1. **手机位姿链真的在工作**（此前只观察过恒为单位四元数）：
   ```
   #1 phone: pose=0.3866, 0.0998, -0.2335, 0.8866  yaw=-0.0053 rad
   ```
   即 `getPhonePose()` 返回**非平凡四元数** —— P3「手机位姿路线」有实据了。
   （`getHelmetPose()` 仍为 `[0,0,0,1]`，符合预期：它需要 `/dev/hwvr1`，本机无此节点。）
2. **`hvrInit` 后续可用**：返回值 0 说明库内部（`HvrFramework::Init` + `NativeIpcCaller`
   + `initGLExtFunctionPointer`）在**没有华为服务、没有 `/dev/hwvr1`** 的环境下也走完了初始化。

**遗留**：验证返回码语义（`mov w0,#4/#6/#8` 各对应哪个守卫）需构造负例（如传 null activity）；低优先级。

**下一步（P4 续）**：`hvrGetHelmetInfo`（读眼镜参数）→ `hvrSwapChain*` → `hvrRenderStart`
→ 提交帧到 CV10。⚠️ 交换链需要**带 EGL 上下文的 GL 线程**，这是 P4 真正的工作量所在。

---

## 7. 对架构的影响

| 项 | 修正前 | 修正后 |
|---|---|---|
| **P4（华为渲染 → CV10）** | 大概率不可行 | **可行**（前提：Activity + GL 线程） |
| 华为库可移植集合 | 收窄为 `libctrl3dof` 一个 | **`libvrsdk`（渲染/畸变/ATW）+ `libctrl3dof`（3DoF）** |
| 产品主线（monado + 自研渲染 + 自研融合） | —— | **不变，仍为主线**（DES-11 §8 定案不因此动摇） |
| **21 参数畸变标定** | 主要成本 | **仍是主要成本（未变）** |
| Route D（注入自算姿态 + 用华为做畸变/ATW） | 标"只差 hvrInit 契约" | **契约已差解** → 技术通路完整（`hvrTrackingSetOrientation/SetPosition/SetPoseLock` 全部存在且为本地轻量操作） |

> **净判断**：本轮的收益不是"改用华为库"，而是**把一条被误判为"死路"的可选路径重新标为"活路"**，
> 使 P4/P5 与 P6 可以被**独立、诚实地**评估（P6 的 6DoF 仍受"取帧来自华为私有 Binder 服务"限制，未变）。

---

## 8. 证据复现命令（供复核）

```bash
F=apk_work/_hvrsdk_arm64/assets/arm64-v8a/libvrsdk.so
/system/bin/readelf -d $F | grep NEEDED          # S1
python3 tools/arm64_dis.py $F callers initClient # S2
python3 tools/arm64_dis.py $F callgraph _ZN6ImmApi7initialEv   # S3
python3 tools/arm64_dis.py $F callgraph hvrRenderSubmitFrame   # S4
python3 tools/arm64_dis.py $F callgraph hvrInit                # §3
python3 tools/arm64_dis.py apk_work/_hvrsdk_arm64/assets/arm64-v8a/libHvrApi.so callgraph JNI_OnLoad  # §5
# 产品代码证据：
grep -n "HVR_SetInitVariables" /data/data/com.dsharnessmobile.shell/files/home/rea-work/rendermgr.txt
```
