package com.vrglass.hv32;

import android.util.Log;

/**
 * 3DoF 手柄链路注入 —— Java 侧接入层（HV32-INJECT3DOF）。
 *
 * <h3>为什么要从「接收端」入手</h3>
 * 之前一直试图从 BLE 抓到的 20 字节 notify 反推厂商想要的帧格式，方向是错的：
 * 那 20 字节是手柄端压缩/处理后的产物，<b>不是</b>厂商运行时接收的那一帧。
 * 真机抓帧的判决数据也印证了这点（B 通道角速度代理相关系数仅 +0.009）。
 *
 * 正确做法（本类的依据）：直接看厂商<b>收数据的那段代码</b>要什么，
 * 按它的读法把数据喂进去。全部结论来自 libruntime_service_module.so 反汇编：
 *
 * <pre>
 *   收数据的线程  IMUPushThread::ThreadLoop @ 0x7c660
 *     同一块缓冲喂三个消费者：
 *       SlamThread::PushHelmetInfo(ptr)             ① 眼镜
 *       ControllerThreeDoFState::PushCtrlInfo(ptr)  ② 3DoF 手柄  ← 本类
 *       VCtrlThread::PushCtrlInfo(ptr)              ③ VCtrl
 *
 *   手柄入口 PushCtrlInfo(uchar* raw) @ 0xc0774（成员函数 r0=this, r1=raw）
 *     ldrb r0,[r0,#28]; cbz → return     ; this+0x1C 对象使能位（Start 置 1）
 *     预热计数 &lt; 20 时静默 return          ; 前 ~20 帧会被丢
 *     ldrb r5,[r5,#48] → CanPushCtrlInfo ; raw[0x30] 作控件 id，必须 == 32
 *
 *   拆帧 CreateVControlInfo(raw, type, out) @ 0x94c9c
 *     cmp r1,#1; it eq; addeq r0,#36     ; 记录基址 = raw+0x32，type=1 再 +0x24
 *     ⇒ 帧 = 0x32 头 + L(0x24) + R(0x24) = 0x7A = 122B
 * </pre>
 *
 * <h3>注入三步（全在进程内，rsm 是 hv32 自带库）</h3>
 * <pre>
 *   MODULE_TYPE_CONTROLLER_THREE_DOF = 7    // tbb 跳转表推出
 *   InitModule(7)  → ControllerThreeDoFState::Init   （内含 GetControllerThreeDoFInterface）
 *   StartModule(7) → ControllerThreeDoFState::Start  （置对象使能位）
 *   PushCtrlInfo(&frame7A)
 * </pre>
 *
 * <h3>使用</h3>
 * <pre>
 *   Inject3DofNative.load(dir);          // System.load 垫片
 *   Inject3DofNative.nativeLoad();       // dlopen rsm + dlsym
 *   Inject3DofNative.nativeStart();      // InitModule(7) + StartModule(7)
 *   Inject3DofNative.nativePushSample(ts, ax,ay,az, gx,gy,gz, mx,my,mz, keys, tsScale);
 * </pre>
 * 或回放真机帧：{@code nativeClearFrame()} → 逐字节 {@code nativeSetByte(i,b)} → {@code nativePushBuffered()}。
 */
public final class Inject3DofNative {
    private static final String TAG = "HV32-INJECT3DOF";

    /** MODULE_TYPE_CONTROLLER_THREE_DOF（由 InitModule/StartModule 的 tbb 跳转表推出）。 */
    public static final int MODULE_TYPE_CONTROLLER_THREE_DOF = 7;

    /** 裸帧总长：0x32 头 + 0x24 左 + 0x24 右。 */
    public static final int FRAME_LEN = 0x7A;
    /** 记录起始偏移（L）；R 记录在 +0x24。 */
    public static final int REC_OFF = 0x32;
    public static final int REC_LEN = 0x24;
    /** 帧头控件 id 偏移与取值（CanPushCtrlInfo 首条判据）。 */
    public static final int HDR_TYPE_OFF = 0x30;
    public static final int HDR_TYPE_3DOF = 32;
    /** 接收端预热帧数：前 ~20 次调用会被静默丢弃。 */
    public static final int WARMUP_FRAMES = 25;

    /* 记录内字段偏移（相对 REC_OFF；端序见 native 头注释） */
    public static final int REC_TS = 0x00;    // u32 大端，µs
    public static final int REC_ACC = 0x04;   // s16×3 LE
    public static final int REC_GYRO = 0x0a;  // s16×3 LE
    public static final int REC_MAG = 0x10;   // u16×3 LE
    public static final int REC_TSS = 0x16;   // u8 时间戳倍率
    public static final int REC_KEYS = 0x17;  // u8 按键位域

    private static volatile boolean sLoaded;

    private Inject3DofNative() {
    }

    /** 加载注入垫片（须在厂商库已就位之后；dlopen 自身也能解析依赖）。 */
    public static boolean load(String nativeLibraryDir) {
        if (sLoaded) {
            return true;
        }
        try {
            System.load(nativeLibraryDir + "/libhvinject3dof.so");
            sLoaded = true;
            Log.i(TAG, "libhvinject3dof.so 已加载");
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "加载 libhvinject3dof.so 失败: " + t);
            return false;
        }
    }

    public static boolean isLoaded() {
        return sLoaded;
    }

    /* ---------------- native 绑定 ---------------- */

    /** dlopen libruntime_service_module.so 并解析所需符号。0=成功。 */
    public static native int nativeLoad();

    /** InitModule(7) + StartModule(7)。0=成功。 */
    public static native int nativeStart();

    /** StopModule(7) + DeinitModule(7)。 */
    public static native int nativeStop();

    /** 推当前组帧缓冲。0=成功；-1 未 Start；-2 头门槛不满足。 */
    public static native int nativePushBuffered();

    /** 一步到位推一帧（原始计数）。 */
    public static native int nativePushSample(int tsUs,
            int ax, int ay, int az,
            int gx, int gy, int gz,
            int mx, int my, int mz,
            int keys, int tsScale);

    /**
     * ★ 走官方 DataStorage::SaveCtrlInfo 通道喂帧（原厂真正数据入口）。
     * 与 nativePushSample 入参一致（原始计数），内部多走一层 DataStorage 官方预处理
     * （CreateVControlInfo 解析 + VControlState 缓存 + 时间戳换算）。
     */
    public static native int nativeSaveCtrlInfo(int tsUs,
            int ax, int ay, int az,
            int gx, int gy, int gz,
            int mx, int my, int mz,
            int keys, int tsScale);

    /** DataStorage 官方通道符号是否就绪（1=就绪，0=未加载或缺符号）。 */
    public static native int nativeDataStorageOk();

    public static native void nativeClearFrame();

    public static native void nativeSetByte(int idx, int val);

    public static native int nativeResetImu();

    /* 状态查询（诊断） */
    public static native int nativeSymOk();

    /* ---------------- libctrl3dof.so（厂商 3DoF 算法库） ---------------- */

    /**
     * 加载 libctrl3dof.so 并解析入口。0=成功。
     *
     * <p>集成的意义：<b>换算交给厂商自己</b>。该库内部已完成
     * <pre>
     *   ctrl3Dof::PushSensorData  加速度 ÷ 9.800000190734863  → g
     *   DOEaG::ProcessGyro        陀螺  × 0.0012217300245538354 → rad/s
     * </pre>
     * 我们不必复刻公式，也不必仲裁「接收端系数 vs 算法库系数」两套量程。
     */
    public static native int nativeLoadC3d();

    /** 接口表指针（GetControllerThreeDoFInterface 的返回值）。 */
    public static native int nativeC3dIface();

    /** 表内 [+0x54] 的函数指针（rsm 调的就是它，厂商 Init）。 */
    public static native int nativeC3dInitFn();

    /** dump 接口表到 logcat，返回项数。 */
    public static native int nativeC3dDump();

    /** 取接口表第 i 项（4 字节）。 */
    public static native int nativeC3dSlot(int i);

    /* ---- 路径 B：直接调厂商算法库（不经 0x7A 帧） ---- */

    /** 从 rsm 的 mAlgInstance 取算法实例。0=成功；-2=实例为空（需先 nativeStart）。 */
    public static native int nativeC3dInstance();

    /** 算法实例指针。 */
    public static native int nativeC3dSelf();

    /**
     * 把物理量直接喂给 ctrl3Dof::PushSensorData。
     *
     * @param mode 0x30 = 主分支（右手）；0x31 = 镜像分支
     * @param dt   采样间隔（秒）
     * @param ax..az 加速度 m/s²
     * @param gx..gz 陀螺 rad/s
     * @param mx..mz 磁力计
     */
    public static native int nativeC3dPush(int mode, float dt,
            float ax, float ay, float az,
            float gx, float gy, float gz,
            float mx, float my, float mz);

    /** 用接收端系数把原始计数转物理量后喂算法库（20B 帧接入的完整 B 路径）。 */
    public static native int nativeC3dPushRaw(int mode, float dt,
            int ax, int ay, int az,
            int gx, int gy, int gz,
            int mx, int my, int mz);

    /** 跑一次 ctrl3Dof::Process(type, dt)。 */
    public static native int nativeC3dProcess(int type, float dt);

    /** 单独调 ctrl3Dof::CalibrateImuData。 */
    public static native int nativeC3dCalib();

    /** 读回 event 缓冲里某偏移的 float（诊断标定结果）。 */
    public static native float nativeC3dEventAt(int off);

    /**
     * 单独设置 event+0x08 的时间戳（**必须**在 {@link #nativeC3dPush} 之前调）。
     *
     * <p>依据 {@code PushSensorData @0xf810}：{@code ldmib r5,{r3,r4}} 读 ev+4 与 ev+8，
     * {@code f83c stm r3,{r1,r2,r4}} 把 ev+8 写进算法缓冲 +0x24。该字段早先恒为 0。
     */
    public static native void nativeC3dSetTs(int ts);

    /** 读回 event 缓冲里某偏移的原始 32 位（含整数时间戳）。 */
    public static native int nativeC3dEventI(int off);

    /**
     * 读算法库内**已存的时间戳**（{@code self+0x384}）。
     *
     * <p>依据 {@code Process @0xfa28}：{@code vldr s0,[r4,#900]; vcmpe; bge} ——
     * 新时间戳必须**大于**此值，否则 Process 走跳过分支、根本不积分。
     * 外部喂帧前必须用它做基准（这是「输出冻结」的根因）。
     */
    public static native float nativeC3dGetTs();

    /* ---- 算法库自己的输出缓冲（绕开 rsm 回读路径的独立证据） ---- */

    /** 输出缓冲起始指针（self+0x38C）。 */
    public static native int nativeC3dOutPtr();

    /** 输出缓冲容量 = end - begin（self+0x394 - self+0x38C）。 */
    public static native int nativeC3dOutCap();

    /** 输出缓冲里第 i 个 float（i 从 0 起，按 4 字节步进）。 */
    public static native float nativeC3dOutF(int i);

    /** 输出缓冲里第 i 个字节。 */
    public static native int nativeC3dOutB(int i);

    /* ---------------- 姿态回读（唯一的接受判据） ---------------- */

    /**
     * 读回厂商融合后的手柄姿态。
     *
     * <p><b>这才是「注入是否被接受」的唯一可信判据</b>——`PushCtrlInfo` 所有出口都返回 0，
     * 返回 0 什么都证明不了。本函数内部调 `PostureFusion::Fusion`，厂商以
     * `记录[+4] == 255` 标无效。
     *
     * @return 0 = 有有效姿态；-1 = 厂商报无效（即 HxrController "not connected" 的来源）
     */
    public static native int nativeReadPosture(int id);

    /** 读回最近一次 nativeReadPosture 的结果：0..3 = 位置，4..7 = 四元数。 */
    public static native float nativePostureAt(int i);

    /** 别名，语义同 nativeReadPosture。 */
    public static native int nativeGetPosture(int id);

    /* ---------------- 标定文件重定向（caliPara 补齐） ---------------- */

    /**
     * 逐字节写入标定 XML 的绝对路径（规避 JNIEnv 字符串接口，与本类其它 setter 一致）。
     * 传 0 字节即终止并生效。
     */
    public static native void nativeSetCaliPathByte(int idx, int val);

    /**
     * 安装 rsm 的 fopen GOT 换槽：把 {@code /SlamXml/vrglass.xml} 的打开请求
     * 重定向到我们提供的厂商原版 XML。
     *
     * @return 0=成功；-2=rsm 未加载；-3=没找到 libruntime_service_module.so
     */
    public static native int nativeInstallCaliHook();

    /** 标定文件被重定向命中的次数。 */
    public static native int nativeCaliHits();

    /** 逐字节读回当前标定路径（native 侧不做字符串返回，规避 JNIEnv 接口）。 */
    public static native int nativeCaliPathAt(int i);

    /** 读回当前标定路径。 */
    public static String nativeCaliPath() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 512; i++) {
            int c = nativeCaliPathAt(i);
            if (c == 0) {
                break;
            }
            sb.append((char) c);
        }
        return sb.toString();
    }

    /**
     * 把绝对路径逐字节送进 native。
     *
     * @return 实际写入的字节数（含结尾 0）
     */
    public static int nativeSetCaliPath(String path) {
        if (path == null) {
            return 0;
        }
        byte[] b = path.getBytes(java.nio.charset.Charset.forName("UTF-8"));
        int i = 0;
        for (; i < b.length; i++) {
            nativeSetCaliPathByte(i, b[i] & 0xFF);
        }
        nativeSetCaliPathByte(i, 0);
        return i + 1;
    }

    public static native int nativeInited();

    public static native int nativeStarted();

    public static native int nativeFramesPushed();

    public static native int nativeSymAddr(int idx);

    /**
     * 探针：验证**原厂手柄 API**（{@code HVR_Android_GetController*}）能否在本机调用。
     *
     * <p>链路（见 {@code docs/原厂手柄API-可调用性取证.md}）：
     * {@code GetControllerHandle → GetValidControllerIndices →
     * GetControllerByIndex → GetControllerPosture / Gyroscope}。
     * 全部为虚表转发、零初始化，故可直接 dlsym 后调用。
     *
     * @return 0 = 找到有效 controller；-1 库/符号缺失；
     *         -2 根句柄为空（依赖华为系统服务）；-3 无有效 controller
     */
    public static native int nativeProbeVendorApi();

    /**
     * 路 A：尝试走原厂初始化链（{@code HVR::getHandle → HvrApiImp::initInteractive}），
     * 让 {@code getControllerHandle} 不再返回 NULL。
     *
     * @return 0 = 成功拿到句柄；-1 dlopen 失败；-2 符号缺失；
     *         -3 单例创建失败；-4 初始化后仍为空
     */
    public static native int nativeProbeInitChain();

    /**
     * 用 {@code HvrApiImp} 句柄真正读手柄姿态/陀螺。
     *
     * @return 0 = 读到 controller；-1 dlopen 失败；-3 单例空；-4 根句柄空；-6 无 controller
     */
    public static native int nativeProbeReadPose();

    /* ---------------- 诊断 ---------------- */

    private static final String[] SYM_NAMES = {
            "ArvrRuntimeModuleManager::GetInstance",
            "ArvrRuntimeModuleManager::InitModule",
            "ArvrRuntimeModuleManager::StartModule",
            "ControllerThreeDoFState::PushCtrlInfo",
            "ControllerThreeDoFState::GetInstance",
            "ControllerThreeDoFState::Init",
            "ControllerThreeDoFState::Start",
            "ControllerThreeDoFState::Stop",
            "ControllerThreeDoFState::ResetImu",
            "ArvrRuntimeModuleManager::StopModule",
    };

    /** 打印解析状态与符号地址（与 HvPose/HvSync 的 dump 同风格）。 */
    public static String dump() {
        StringBuilder sb = new StringBuilder("Inject3Dof: loaded=").append(sLoaded);
        if (!sLoaded) {
            return sb.toString();
        }
        sb.append(" symOk=").append(nativeSymOk())
          .append(" inited=").append(nativeInited())
          .append(" started=").append(nativeStarted())
          .append(" frames=").append(nativeFramesPushed());
        for (int i = 0; i < SYM_NAMES.length; i++) {
            int a = nativeSymAddr(i);
            sb.append("\n  [").append(i).append("] ")
              .append(SYM_NAMES[i]).append(" = 0x")
              .append(Integer.toHexString(a));
        }
        String s = sb.toString();
        Log.i(TAG, s);
        return s;
    }

    /* ---------------- 便捷：把真机 20B notify 记录塞进 0x7A 帧 ---------------- */

    /**
     * 用一条 20 字节 BLE 记录填充帧内某条 0x24 记录。
     *
     * <p><b>注意</b>：这只是一个搬运工具，不做格式转换 —— 因为 20B notify 与
     * 厂商 0x24 记录<b>并非同构</b>（真机判决显示 notify 的 [8..13] 既非干净陀螺
     * 也非干净磁力计）。要用它做实验，必须自己明确哪些字节对应 accel/gyro/mag。
     *
     * @param side 0=左记录（REC_OFF），1=右记录（REC_OFF+0x24）
     * @param rec  20 字节原始记录（可为 null 表示清零）
     */
    public static void fillSideFromRaw(int side, byte[] rec) {
        int base = REC_OFF + (side == 1 ? REC_LEN : 0);
        nativeClearFrame();
        // 保留头部门槛
        nativeSetByte(HDR_TYPE_OFF, HDR_TYPE_3DOF);
        if (rec == null) {
            return;
        }
        int n = Math.min(rec.length, REC_LEN);
        for (int i = 0; i < n; i++) {
            nativeSetByte(base + i, rec[i] & 0xFF);
        }
    }
}
