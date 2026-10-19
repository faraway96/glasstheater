/*
 * libhvsync —— A+ 方案的 native 垫片（armv7a）
 *
 * 目的：给华为运行时喂 vsync 心跳，解开 VRRenderWalleImpl 的帧循环死锁。
 *
 * 链路（全部用 gobjdump 逐层核实，见 docs 报告）：
 *   HVR::setVsync(int64,int64)                 ← 导出符号，本垫片调它
 *    └ ScheduleManager::SetVsync(int64,int64)  (scvtf，不缩放)
 *      └ RenderModule::SetVsync(double,double)
 *        └ VRRenderVsync::setVsync(double,double)
 *             |arg1| <= 1e-06 → this->[0] = 0                  （重置：isVsyncWorking()=false）
 *             否则            → this->[0] = ClockTime::GetSeconds()（isVsyncWorking()=true）
 *           isVsyncWorking() = (ClockTime::GetSeconds() - this->[0]) <= 0.1
 *
 *   VRRenderWalleImpl::ThreadLoop() 只有 isVsyncWorking() 为真才 renderFrameProcess()，
 *   否则只 ClockTime::SleepInMs()；而 renderFrameProcess → CreatTargetDisplayFrame 是
 *   VRRenderWalleImpl::SleepUntilSignalCome() 里那个 pthread_cond_wait 的唯一 signal 者。
 *
 * ⚠️ 32 位 ABI 下 int64_t 的 mangling 是 x（long long），不是 l（long 在 ILP32 只有 32 位）。
 *    所以必须先找 _ZN3HVR8setVsyncExx，Ell 只作为兜底。
 *
 * 无 libc 依赖：dlopen/dlsym 在加载期由应用命名空间的 libdl 解析，因此不链 -ldl -llog
 * （termux 只有 64 位的这两条库，链上去反而会把 32 位目标搞坏）。
 */
typedef int jint;
typedef long long jlong;
typedef float jfloat;

extern void *dlopen(const char *filename, int flags);
extern void *dlsym(void *handle, const char *symbol);
extern char *dlerror(void);
extern int __android_log_print(int prio, const char *tag, const char *fmt, ...);

#define RTLD_NOW 2
#define LOGI 4
#define LOGE 6
#define TAG "HV32-SYNC"

static void (*g_setVsync)(jlong, jlong);
static void *g_handle;
static int g_state; /* 0=未尝试 1=OK -1=失败 */

static int hv_sync_init(void) {
    if (g_state != 0) {
        return g_state == 1 ? 0 : -1;
    }
    static const char *names[] = {
            "_ZN3HVR8setVsyncExx", /* ILP32: int64_t == long long */
            "_ZN3HVR8setVsyncEll", /* LP64 : int64_t == long      */
            0};

    g_handle = dlopen("libvrsdk.so", RTLD_NOW);
    if (!g_handle) {
        __android_log_print(LOGE, TAG, "dlopen libvrsdk.so 失败: %s", dlerror());
        g_state = -1;
        return -2;
    }
    for (int i = 0; names[i]; i++) {
        void *p = dlsym(g_handle, names[i]);
        if (p) {
            g_setVsync = (void (*)(jlong, jlong)) p;
            __android_log_print(LOGI, TAG, "dlsym 命中 %s", names[i]);
            g_state = 1;
            return 0;
        }
    }
    __android_log_print(LOGE, TAG, "两种 mangling 都没找到 HVR::setVsync");
    g_state = -1;
    return -3;
}

/*
 * ★ fdsan 降级 —— 这是「渲染线程在 Adreno 驱动里 close(fd 0) 自杀」的解药。
 *
 * 现场（tombstone fd 表 + 寄存器）：
 *   fd 0: anon_inode:sync_file (owned by unique_fd 0x...)   ← 华为栈的 EGL 原生围栏
 *   r0 = 0，调用者 libgsl.so，栈顶 frame 是 bionic close()
 *   Abort message: 'fdsan: attempted to close file descriptor 0, expected to be unowned'
 *
 * 即：华为栈用 EGL_ANDROID_native_fence_sync 拿到的 sync_file 落到了 fd 0 上，
 * Adreno 驱动随后 close() 它；bionic 的 fdsan 认定 fd 0「必须无主」→ 当场 SIGABRT。
 * 这不是我们的 bug，也不是 A+ 垫片引入的（novsync 照样崩）。
 *
 * 官方解法就是 android_fdsan_set_error_level()（API 30+ 公开 NDK API），
 * 把这类第三方库违规从 FATAL 降为 WARN。级别枚举：
 *   0=DISABLED 1=WARN_ONCE 2=WARN_ALWAYS 3=FATAL
 * 通过 dlopen("libc.so") + dlsym 取，避免为 -nostdlib 的垫片再造一个 libc 桩。
 */
static int hv_relax_fdsan(void) {
    void *libc = dlopen("libc.so", RTLD_NOW);
    if (!libc) {
        __android_log_print(LOGE, TAG, "dlopen libc.so 失败: %s", dlerror());
        return -1;
    }
    typedef int (*set_level_fn)(int);
    set_level_fn set_level =
            (set_level_fn) dlsym(libc, "android_fdsan_set_error_level");
    if (!set_level) {
        __android_log_print(LOGE, TAG, "libc 无 android_fdsan_set_error_level");
        return -2;
    }
    /*
     * ⚠️ 用 WARN_ONCE(1) 而不是 WARN_ALWAYS(2)：每次违规都会 fork+exec 一个
     *    crash_dump32 进程去记 tombstone，逐帧触发会白烧 CPU 拖低帧率。
     */
    int prev = set_level(1 /* WARN_ONCE */);
    __android_log_print(LOGI, TAG,
                        "fdsan 级别 %d -> 1 (WARN_ONCE)：华为栈 close(fd 0) 不再致命", prev);
    return 0;
}

jint Java_com_vrglass_hv32_HvSyncNative_nativeInit(void *env, void *clazz) {
    (void) env;
    (void) clazz;
    hv_relax_fdsan();
    return hv_sync_init();
}

jint Java_com_vrglass_hv32_HvSyncNative_nativeRelaxFdsan(void *env, void *clazz) {
    (void) env;
    (void) clazz;
    return hv_relax_fdsan();
}

void Java_com_vrglass_hv32_HvSyncNative_nativePushVsync(void *env, void *clazz, jlong ts, jlong period) {
    (void) env;
    (void) clazz;
    if (g_setVsync) {
        g_setVsync(ts, period);
    }
}

/* ══════════════════════════════════════════════════════════════════════════
 *  姿态注入：厂商自带的 hvrTracking* C API（libvrsdk.so 导出）
 *
 *  为什么用它而不是钩子：原厂 app 自己也不产生姿态（vscreen 的 libxr_renderer 只走
 *  OpenXR/EGL，没有任何 hvr* 引用），姿态由运行时产生、app 通过 API **读**。
 *  要让"缺失的 IMU 数据"重新进链路，最贴近原厂的做法就是把姿态交回运行时的 tracking 对象：
 *
 *      hvrTrackingSetOrientation(float *q)   libvrsdk 0x442d4
 *          pthread_mutex_lock → HVR::getHandle() → vtbl[0x48]() 拿 tracking 对象
 *          → tracking->vtbl[12](q)            ← 我们的指针原样送进运行时
 *      hvrTrackingStart()                    libvrsdk 0x43d6c  → vtbl[0x10]()
 *      hvrTrackingIsAvailable / Stop / GetPosture / SetPosition 同理
 *
 *  下游（预测/ATW/合成）全部是厂商代码，我们只补"姿态"这一个数据。
 * ══════════════════════════════════════════════════════════════════════════ */
static float g_trk_out[8];
static void *g_trk_handle;
static int (*g_trk_avail)(void);
static int (*g_trk_start)(void);
static int (*g_trk_stop)(void);
static int (*g_trk_set_ori)(float *);
static int (*g_trk_set_pos)(float *);
static int (*g_trk_get_posture)(float *);
static int g_trk_state; /* 0=未尝试 1=OK -1=失败 */

static int trk_init(void) {
    if (g_trk_state != 0) {
        return g_trk_state == 1 ? 0 : -1;
    }
    g_trk_handle = dlopen("libvrsdk.so", RTLD_NOW);
    if (!g_trk_handle) {
        __android_log_print(LOGE, TAG, "trk: dlopen libvrsdk 失败: %s", dlerror());
        g_trk_state = -1;
        return -2;
    }
    g_trk_avail = (int (*)(void)) dlsym(g_trk_handle, "hvrTrackingIsAvailable");
    g_trk_start = (int (*)(void)) dlsym(g_trk_handle, "hvrTrackingStart");
    g_trk_stop = (int (*)(void)) dlsym(g_trk_handle, "hvrTrackingStop");
    g_trk_set_ori = (int (*)(float *)) dlsym(g_trk_handle, "hvrTrackingSetOrientation");
    g_trk_set_pos = (int (*)(float *)) dlsym(g_trk_handle, "hvrTrackingSetPosition");
    g_trk_get_posture = (int (*)(float *)) dlsym(g_trk_handle, "hvrTrackingGetPosture");
    if (!g_trk_set_ori || !g_trk_start) {
        __android_log_print(LOGE, TAG, "trk: dlsym 失败 setOri=%p start=%p",
                            (void *) g_trk_set_ori, (void *) g_trk_start);
        g_trk_state = -1;
        return -3;
    }
    __android_log_print(LOGI, TAG,
                        "trk: 已解析 hvrTracking* avail=%p start=%p setOri=%p setPos=%p getPosture=%p",
                        (void *) g_trk_avail, (void *) g_trk_start, (void *) g_trk_set_ori,
                        (void *) g_trk_set_pos, (void *) g_trk_get_posture);
    g_trk_state = 1;
    return 0;
}

jint Java_com_vrglass_hv32_HvSyncNative_nativeTrackAvailable(void *env, void *clazz) {
    (void) env; (void) clazz;
    if (trk_init() != 0) return -1;
    return g_trk_avail ? g_trk_avail() : -2;
}

jint Java_com_vrglass_hv32_HvSyncNative_nativeTrackStart(void *env, void *clazz) {
    (void) env; (void) clazz;
    int rc = trk_init();
    if (rc != 0) return rc;
    int r = g_trk_start();
    __android_log_print(LOGI, TAG, "trk: hvrTrackingStart -> %d", r);
    return r;
}

jint Java_com_vrglass_hv32_HvSyncNative_nativeTrackStop(void *env, void *clazz) {
    (void) env; (void) clazz;
    if (trk_init() != 0) return -1;
    return g_trk_stop ? g_trk_stop() : -2;
}

/** 送一个四元数 (x,y,z,w) 进运行时 tracking 对象。 */
/**
 * hvrTrackingResetYaw()：厂商自己的"回正"入口（libvrsdk 导出，无参）。
 * 现场：厂商姿态模式下这台机器唯一有效的回正就是它（我们自己的 recenter 只改我们自算的四元数）。
 */
jint Java_com_vrglass_hv32_HvSyncNative_nativeTrackResetYaw(void *env, void *clazz) {
    (void) env; (void) clazz;
    if (trk_init() != 0) return -1;
    int (*fn)(void) = (int (*)(void)) dlsym(g_trk_handle, "hvrTrackingResetYaw");
    if (!fn) {
        __android_log_print(LOGE, TAG, "trk: dlsym hvrTrackingResetYaw 失败");
        return -2;
    }
    int r = fn();
    __android_log_print(LOGI, TAG, "trk: hvrTrackingResetYaw -> %d", r);
    return r;
}

jint Java_com_vrglass_hv32_HvSyncNative_nativeTrackSetOrientation(void *env, void *clazz,
                                                                  jfloat x, jfloat y, jfloat z,
                                                                  jfloat w) {
    (void) env; (void) clazz;
    if (trk_init() != 0) return -1;
    float q[4];
    q[0] = x; q[1] = y; q[2] = z; q[3] = w;
    return g_trk_set_ori(q);
}

jint Java_com_vrglass_hv32_HvSyncNative_nativeTrackSetPosition(void *env, void *clazz,
                                                               jfloat x, jfloat y, jfloat z) {
    (void) env; (void) clazz;
    if (trk_init() != 0) return -1;
    if (!g_trk_set_pos) return -2;
    float p[3];
    p[0] = x; p[1] = y; p[2] = z;
    return g_trk_set_pos(p);
}

/** 读回运行时 tracking 的姿态（用于验证注入是否被消费）：out[0..3] = x,y,z,w。 */
jint Java_com_vrglass_hv32_HvSyncNative_nativeTrackGetPosture(void *env, void *clazz) {
    (void) env; (void) clazz;
    if (trk_init() != 0) return -1;
    if (!g_trk_get_posture) return -2;
    float buf[8];
    int i;
    for (i = 0; i < 8; i++) buf[i] = 0.0f;
    int r = g_trk_get_posture(buf);
    /* JNI 环境取不到 java 侧数组时用 SetFloatArrayRegion 需要 env 类型，这里用简化方式：
     * 直接把结果写进静态缓冲，由 java 侧分次读取。 */
    g_trk_out[0] = buf[0]; g_trk_out[1] = buf[1];
    g_trk_out[2] = buf[2]; g_trk_out[3] = buf[3];
    g_trk_out[4] = buf[4]; g_trk_out[5] = buf[5];
    g_trk_out[6] = buf[6]; g_trk_out[7] = buf[7];
    return r;
}

jfloat Java_com_vrglass_hv32_HvSyncNative_nativeTrackOut(void *env, void *clazz, jint i) {
    (void) env; (void) clazz;
    if (i < 0 || i > 7) return 0.0f;
    return g_trk_out[i];
}

/* ══════════════════════════════════════════════════════════════════════════
 *  补最后一步：厂商 feature-framework 初始化 hvrInit(Activity)
 *
 *  现场实测的因果链（libvrsdk.so armeabi-v7a，逐条反汇编核实）：
 *
 *    hvrTrackingStart  0x43d6c:
 *        43d7e  ldr r0,[pc] → 池字 0xdb89c
 *        43d80  add r0, pc            ⇒ r0 = 0x11f620（libvrsdk 内 .bss 的一个 bool）
 *        43d82  ldrb r0,[r0]          ← 读的就是它
 *        43d84  cbz  r0, 43dba        ⇒ 为 0 就跳去日志 "Not initialized"（HvrApi.cpp:432）并返回 -1
 *
 *    谁把它置 1：hvrInit 0x4354c 的尾部
 *        4361e  ldr r0,[pc] ; 43620 movs r1,#1 ; 43622 strb r1,[r6,#0]   （r6 = 0x11f620）
 *        另三处引用：hvrDeinit 清 0、hvrTrackingStart 读、0x45c66 读
 *
 *  ⇒ **唯一入口就是 hvrInit(activity)**（EXP-HVPORT-2 已解出契约：单参数 Activity jobject，
 *    内部 = RegisterExitCallback/RegisterPluginCallback/SetListener/SetCurrentActivity/
 *    HvrFramework::Init/NativeIpcCaller/NativeUpdateThread/initGLExtFunctionPointer）。
 *
 *  为什么本机是 0：我们的 app 走的是 `NativeLib.init() → libxr_renderer` 那条 Xr 通道，
 *  `hvrInit` 这个 C 门面从来没被调过 ⇒ 门恒关 ⇒ hvrTrackingStart 恒 -1
 *  ⇒ `NativeUpdateThread::EnableModule()` 从未执行 ⇒ 厂商 `HxrHelmet` 一直 "tracking not begin"。
 *
 *  注意（重要，别搞混）：`hvrTrackingSetOrientation` **没有**这个门（0x442d4 只查 getHandle 的
 *  跟踪对象是否为 null）—— 所以我们的姿态其实一直在写进厂商跟踪对象，缺的只是"启动更新模块"。
 * ══════════════════════════════════════════════════════════════════════════ */

typedef struct {
    const char *dli_fname;
    void *dli_fbase;
    const char *dli_sname;
    void *dli_saddr;
} HvDlInfo;

extern int dladdr(const void *addr, HvDlInfo *info);

/* hvrInit 与其内部那个 bool 的库内偏移（同一份 armeabi-v7a libvrsdk.so）。
 * 运行时地址 = dladdr(hvrInit).dli_fbase + 偏移（.bss 也走同一条：
 * LOAD1 vaddr 0/RX、LOAD2 vaddr 0x119660/vaddr-off = 0x1000，但 bias 对整个 DSO 唯一）。
 * 现场用 /proc/pid/mem 复核过：bias 0xdecc1000 + 0x11f620 = 0xdede0620，该字节当时为 0。 */
#define HV_OFF_INITED 0x11f620u

static int (*g_hvr_init)(void *activity);
static volatile unsigned char *g_hvr_inited;
static int g_hi_state; /* 0=未尝试 1=OK -1=失败 */

static int hv_init_glue(void) {
    if (g_hi_state != 0) {
        return g_hi_state == 1 ? 0 : -1;
    }
    void *h = dlopen("libvrsdk.so", RTLD_NOW);
    if (!h) {
        __android_log_print(LOGE, TAG, "hvinit: dlopen libvrsdk 失败: %s", dlerror());
        g_hi_state = -1;
        return -2;
    }
    void *p = dlsym(h, "hvrInit");
    if (!p) {
        __android_log_print(LOGE, TAG, "hvinit: dlsym hvrInit 失败: %s", dlerror());
        g_hi_state = -1;
        return -3;
    }
    g_hvr_init = (int (*)(void *)) p;
    /* 顺带把"门"的地址算出来（只读，用于诊断）：base = dladdr(hvrInit).dli_fbase */
    HvDlInfo di;
    di.dli_fname = 0; di.dli_fbase = 0; di.dli_sname = 0; di.dli_saddr = 0;
    if (dladdr((void *) g_hvr_init, &di) && di.dli_fbase) {
        g_hvr_inited = (volatile unsigned char *) ((unsigned long) di.dli_fbase + HV_OFF_INITED);
    }
    __android_log_print(LOGI, TAG, "hvinit: hvrInit=%p base=%p 门=%p",
                        (void *) g_hvr_init, di.dli_fbase, (void *) g_hvr_inited);
    g_hi_state = 1;
    return 0;
}

/** 读 hvrTrackingStart 的门（0=未初始化 1=已初始化；<0 = 取不到）。 */
jint Java_com_vrglass_hv32_HvSyncNative_nativeHvrInitFlag(void *env, void *clazz) {
    (void) env; (void) clazz;
    if (hv_init_glue() != 0) return -1;
    if (!g_hvr_inited) return -2;
    return (jint) (*g_hvr_inited);
}

/**
 * 调**厂商自己的** hvrInit(activity)：补齐那条从未被走过的初始化，
 * 让 hvrTrackingStart 的门打开。activity 原样转交（厂商签名就是 jobject）。
 */
jint Java_com_vrglass_hv32_HvSyncNative_nativeHvrInit(void *env, void *clazz, void *activity) {
    (void) env; (void) clazz;
    if (hv_init_glue() != 0) return -1;
    if (!activity) {
        __android_log_print(LOGE, TAG, "hvinit: activity 为 null，拒绝调用");
        return -2;
    }
    int before = g_hvr_inited ? (int) (*g_hvr_inited) : -1;
    __android_log_print(LOGI, TAG, "hvinit: 调用 hvrInit(%p) 前门=%d", activity, before);
    int rc = g_hvr_init(activity);
    int after = g_hvr_inited ? (int) (*g_hvr_inited) : -1;
    __android_log_print(LOGI, TAG, "hvinit: hvrInit -> rc=%d 门 %d→%d", rc, before, after);
    return rc;
}

/* 运行时 hvrInit 内部改的门（不走 dladdr 也能查，用于交叉验证）返回门值。 */
jint Java_com_vrglass_hv32_HvSyncNative_nativeHvrInited(void *env, void *clazz) {
    (void) env; (void) clazz;
    if (hv_init_glue() != 0) return -1;
    return g_hvr_inited ? (jint) (*g_hvr_inited) : -2;
}
