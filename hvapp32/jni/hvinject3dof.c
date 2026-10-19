/*
 * hvinject3dof.c —— 3DoF 手柄链路注入垫片 (HV32-INJECT3DOF)
 *
 * 依据（全部来自 rsm 接收端反汇编，非推测）：
 *   · 接收线程 IMUPushThread::ThreadLoop @ rsm 0x7c660，同一块缓冲喂三个消费者：
 *       SlamThread::PushHelmetInfo(ptr)              ① 眼镜
 *       ControllerThreeDoFState::PushCtrlInfo(ptr)   ② 3DoF 手柄  ← 本模块目标
 *       VCtrlThread::PushCtrlInfo(ptr)               ③ VCtrl
 *   · 裸帧入口 ControllerThreeDoFState::PushCtrlInfo(uchar*) @ 0xc0774
 *       成员函数：r0=this, r1=raw（c077e mov r4,r0 / c078a mov r5,r1）
 *       开头 ldrb r0,[r0,#28]; cbz -> return
 *         ⇒ this+0x1C 是**对象使能位**，由 Start 的 strb r1,[r5,#28] 置 1
 *           （不是帧内偏移；帧内 0x1C 无门槛）
 *       预热计数器 c084c: cmp r0,#20 / blt → return ⇒ 前 ~20 次调用被静默丢弃
 *       控件 id c0812: ldrb r5,[r5,#48]（= raw[0x30]）→ c0828 传给 CanPushCtrlInfo
 *   · 帧头门槛 CtrlTool::CanPushCtrlInfo @ 0x95498 首条即 cmp r0,#32
 *       ⇒ raw[0x30] 必须 == 32；并比较 L/R 时间戳相等
 *   · RuntimeTool::CreateVControlInfo @ 0x94c9c：cmp r1,#1 / it eq / addeq r0,#36
 *       ⇒ 记录基址 = raw + 0x32；type=1 时再 +0x24
 *       故帧 = 0x32 头 + L(0x24) + R(0x24) = 0x7A
 *       记录内偏移（相对 raw+0x32；端序逐条由反汇编确认）：
 *         +0x00 u32 **大端** 时间戳（ldr r1,[r0,#50]; rev r1,r1）→ /1e6 秒
 *         +0x04 s16×3 LE ×0.004788403864949942  加速度计 (0x94e9c)
 *         +0x0a s16×3 LE ×0.0021305279806256294 陀螺     (0x94ea0)
 *         +0x10 u16×3 LE (v-32767)*1/1024*100   磁力计
 *                 （ldrb r3,[r0,#67]; ldrb r1,[r0,#66]; orr #8 ⇒ 低字节在前）
 *         +0x16 u8 时间戳倍率（≠0 时 out+0 再乘它）
 *         +0x17 u8 位域 bit5/4/1/3 → 按键
 *         +0x18 s16×2 ×25
 *         +0x1c s16 (v+1499)/3046 ; +0x1e s16 (v+1642)/3035
 *         +0x20 u8 位域 → out+0x1c..0x21
 *   · MODULE_TYPE 分派 tbb @ InitModule 0x73fd2 / StartModule 0x742ea（索引 = MT-1）
 *       InitModule(7)  → 0x74072  ControllerThreeDoFState::Init（内含
 *                                  GetControllerThreeDoFInterface() → libctrl3dof.so）
 *       StartModule(7) → 0x7437c  ControllerThreeDoFState::Start（置 this+0x1C=1）
 *     ⇒ MODULE_TYPE_CONTROLLER_THREE_DOF = 7
 *
 * 风格与 hvsync.c/hvpose.c 一致：不 include jni.h，用 Java_ 命名约定 + 本地 typedef；
 * 数组用「索引 setter + 内部缓冲」规避 JNIEnv 函数表。
 * 纪律：只调厂商导出函数，不自造算法、不猜结构。
 */
typedef int jint;
typedef float jfloat;

extern void *dlopen(const char *filename, int flags);
extern void *dlsym(void *handle, const char *symbol);
extern char *dlerror(void);
extern int __android_log_print(int prio, const char *tag, const char *fmt, ...);
extern int mprotect(void *addr, unsigned long len, int prot);

/* ELF32 的 dl_phdr_info 布局（bionic），与 hvpose.c 一致 */
struct dl_phdr_info {
    unsigned int dlpi_addr;
    const char *dlpi_name;
    const void *dlpi_phdr;
    unsigned short dlpi_phnum;
};
extern int dl_iterate_phdr(int (*cb)(struct dl_phdr_info *, unsigned long, void *), void *data);

#define RTLD_NOW 2
#define LOGI 4
#define LOGW 5
#define LOGE 6
#define TAG "HV32-INJECT3DOF"

/* ---- 厂商 rsm 导出符号（mangled，与 .dynsym 核对过） ---- */
#define SYM_GET_INSTANCE   "_ZN24ArvrRuntimeModuleManager11GetInstanceEv"
/* ★ 必须先跑：Init() 里 `ldr r0,[this,#28]; cbnz` 为 0 时 new 出 PostureFusion
 * 并存进 this+0x1C（rsm 0x73a78..0x73a8a）。InitModule(5) 的
 * `ldr.w r8,[r6,#28]` 直接取它 —— 不先 Init 就是 NULL，必然在
 * PostureFusion::FusionInit 崩（实测 SIGSEGV @0x90）。 */
#define SYM_MGR_INIT       "_ZN24ArvrRuntimeModuleManager4InitEv"
#define SYM_INIT_MODULE    "_ZN24ArvrRuntimeModuleManager10InitModuleE11MODULE_TYPE"
#define SYM_START_MODULE   "_ZN24ArvrRuntimeModuleManager11StartModuleE11MODULE_TYPE"
#define SYM_STOP_MODULE    "_ZN24ArvrRuntimeModuleManager10StopModuleE11MODULE_TYPE"
#define SYM_DEINIT_MODULE  "_ZN24ArvrRuntimeModuleManager12DeinitModuleE11MODULE_TYPE"
#define SYM_PUSH_CTRLINFO  "_ZN23ControllerThreeDoFState12PushCtrlInfoEPh"
#define SYM_CTRL_GETINST   "_ZN23ControllerThreeDoFState11GetInstanceEv"
#define SYM_CTRL_INIT      "_ZN23ControllerThreeDoFState4InitEv"
#define SYM_CTRL_START     "_ZN23ControllerThreeDoFState5StartEv"
#define SYM_CTRL_STOP      "_ZN23ControllerThreeDoFState4StopEv"
#define SYM_CTRL_RESETIMU  "_ZN23ControllerThreeDoFState8ResetImuEv"
#define SYM_GET_CTRLPOSE   "_ZN24ArvrRuntimeModuleManager14GetCtrlPostureEidR9VrVector3R12VrQuaternion"
/* ★ DataStorage —— 原厂真正的数据入口（比 PushCtrlInfo 高一层）。
 *   SaveCtrlInfo(uchar* raw) @0x77cb8 内部调 RuntimeTool::CreateVControlInfo 解析 0x7A 帧
 *   并写进 VControlState（this+0x40 左 / +0xb0 右），再 GetVControlState 缓存时间戳。
 *   IMUPushThread 取的就是这个池；PushCtrlInfo 只是它内部推给三个消费者的一环。
 *   走 SaveCtrlInfo = 走官方完整链路，绕开我们手工拼帧/手工换算的偏差。 */
#define SYM_DS_GETINST    "_ZN11DataStorage11GetInstanceEv"
#define SYM_DS_SAVE_CTRL  "_ZN11DataStorage12SaveCtrlInfoEPh"

/* ---- libctrl3dof.so（厂商 3DoF 算法库）导出 ---- */
#define SYM_CTRL3DOF_IFACE "_Z30GetControllerThreeDoFInterfacev"
#define SYM_CTRL3DOF_PUSH  "_ZN8ctrl3Dof14PushSensorDataEP19Ctrl3DofSensorEvent"
#define SYM_CTRL3DOF_CALIB "_ZN8ctrl3Dof16CalibrateImuDataEP19Ctrl3DofSensorEvent"
#define SYM_CTRL3DOF_PROC  "_ZN8ctrl3Dof7ProcessEcf"

/* rsm 里的**数据**符号（.dynsym 中 bind=GLOBAL type=OBJECT，已逐个核对）：
 * dlsym 返回变量自身地址，须再解引用一层才拿到实例/表指针。 */
#define SYM_CTRL_ALGINST   "_ZN23ControllerThreeDoFState12mAlgInstanceE"
#define SYM_CTRL_ALGIFACE  "_ZN23ControllerThreeDoFState13mAlgInterfaceE"

/* 接口表固定偏移 —— rsm 自己就是 `ldr r5,[r0,#84]; blx r5`
 * （ControllerThreeDoFState::Init 的 c0152/c0188 实测） */
#define CTRL3DOF_IFACE_INIT   0x54
#define CTRL3DOF_IFACE_SIZE   0x60

/* MODULE_TYPE（tbb 跳转表，索引 = MT-1；InitModule tbb@0x73fd2 / StartModule tbb@0x742ea）
 *   MT=5 → 0x7403e  VCtrlThread::Init + PostureFusion::FusionInit(VCtrl, Ctrl3DoF)
 *   MT=7 → 0x74072  ControllerThreeDoFState::Init（内含 GetControllerThreeDoFInterface）
 * 姿态融合（GetCtrlPosture 内部调 PostureFusion::Fusion）依赖 MT=5 的实例。 */
#define MODULE_TYPE_VCTRL                 5
#define MODULE_TYPE_CONTROLLER_THREE_DOF  7

/* 裸帧布局 */
#define CTRL_FRAME_LEN 0x7A   /* 0x32 头 + 0x24 左 + 0x24 右 */
#define CTRL_REC_OFF   0x32
#define CTRL_REC_LEN   0x24
#define CTRL_HDR_TYPE  0x30   /* raw[0x30] 必须 == 32（控件 id） */
#define CTRL_TYPE_3DOF 32
#define CTRL_WARMUP_FRAMES 25 /* 预热：前 ~20 帧被丢，属正常 */

/* ★★★ 调用约定（决定成败，全部由 rsm 自身调用点证实，非推测）★★★
 *
 * 这些符号全是 C++ **成员函数**：ARM AAPCS 下 this 占 r0，显式参数从 r1 起。
 * rsm 自己的范本：
 *   Java_..._initModuleNative  @0x71654:
 *       7165c blx GetInstance()        ; r0 = this
 *       71660 mov r1, r4               ; r1 = moduleType
 *       71662 blx InitModule(r0, r1)   ; ← 两参
 *   IMUPushThread::ThreadLoop  @0x7c6fa:
 *       7c6fa blx ControllerThreeDoFState::GetInstance()  ; r0 = this
 *       7c6fe ldr r1, [r5, #8]                            ; r1 = raw
 *       7c700 blx PushCtrlInfo(r0, r1)                    ; ← 两参
 *
 * 旧垫片按自由函数声明，等于把「模块号 / 帧指针」塞进了 this —— 这是
 * 注入从未真正生效的根因；"PushCtrlInfo 返回 0 + 帧数在涨"不构成成功证据
 * （该函数所有出口都返回 0）。 */
typedef void *(*fn_get_instance)(void);                     /* 静态，无参 */
typedef int   (*fn_module_type)(void *self, int moduleType);/* 成员 */
typedef void  (*fn_void_self)(void *self);                  /* 成员，无其它参 */
typedef int   (*fn_push_ctrlinfo)(void *self, unsigned char *raw); /* 成员 */
/* DataStorage::SaveCtrlInfo(this, unsigned char* raw) —— 返回 void。 */
typedef void  (*fn_ds_save_ctrl)(void *self, unsigned char *raw);
/* GetCtrlPosture(self, id, double t, VrVector3&, VrQuaternion&)：
 *   r0=this, r1=id, r2/r3=double, [sp]=&pos, [sp+4]=&quat。 */
typedef int   (*fn_get_ctrlpose)(void *self, int id, double t, void *pos, void *quat);

static void  *g_rsm = 0;
static void  *g_runtime = 0;
static void  *g_ctrlSelf = 0;   /* ControllerThreeDoFState::GetInstance() 的 this */
static int    g_inited = 0;
static int    g_started = 0;
static int    g_vctrlInited = 0;
static unsigned int g_framesPushed = 0;

static fn_get_instance  p_getInstance   = 0;
static int (*p_mgrInit)(void *self)     = 0;   /* ArvrRuntimeModuleManager::Init -> int */
static fn_module_type   p_initModule    = 0;
static fn_module_type   p_startModule   = 0;
static fn_module_type   p_stopModule    = 0;
static fn_module_type   p_deinitModule  = 0;
static fn_get_instance  p_ctrlGetInst   = 0;
static fn_void_self     p_ctrlInit      = 0;
static fn_void_self     p_ctrlStart     = 0;
static fn_void_self     p_ctrlStop      = 0;
static fn_void_self     p_ctrlResetImu  = 0;
static fn_push_ctrlinfo p_pushCtrlInfo  = 0;
static fn_get_ctrlpose  p_getCtrlPose   = 0;
static fn_get_instance  p_dsGetInst     = 0;   /* DataStorage::GetInstance */
static fn_ds_save_ctrl  p_dsSaveCtrl    = 0;   /* DataStorage::SaveCtrlInfo(this, uchar*) */

/* ---- libctrl3dof 句柄与入口 ---- */
static void  *g_c3d = 0;
static void  *g_c3dIface = 0;
static void  *g_c3dSelf  = 0;                 /* ctrl3Dof* 实例（= rsm mAlgInstance） */
static void *(*p_c3dIface)(void) = 0;         /* GetControllerThreeDoFInterface */
/* ★修正：厂商签名是成员函数两参 (this, event)。
 * 旧代码写成 int(*)(void*) 单参 —— 这正是"集成成功却从未真正调用过"的原因。 */
static int   (*p_c3dPush)(void *, void *) = 0;      /* ctrl3Dof::PushSensorData */
static int   (*p_c3dCalib)(void *, void *) = 0;     /* ctrl3Dof::CalibrateImuData */
static int   (*p_c3dProc)(void *, int, float) = 0;  /* ctrl3Dof::Process(char,float) */
static void **p_c3dAlgInst = 0;   /* &ControllerThreeDoFState::mAlgInstance */
static void **p_c3dAlgIface = 0;  /* &ControllerThreeDoFState::mAlgInterface */

/* ------------------------------------------------------------------
 * Ctrl3DofSensorEvent 布局 —— 依据厂商**自己的调用点**（接口表 [+0x3c] = VA 0xe428）
 * 与 PushSensorData @0xf790 的实际读法交叉确认：
 *
 *   厂商调用点 e5f4..e620 把源结构整块拷成栈上 event，随后
 *     e624 bl PushSensorData(this, &event)
 *     e628 ldr  r2, [sp, #28]   ; Process 第 2 参 = event+4
 *     e630 ldrb r1, [sp, #25]   ; Process 第 1 参 = event+1（type）
 *
 *   PushSensorData 内部把 event 映射进算法数据缓冲（r0 = [this+0x368]）：
 *     f810 ldmib r5, {r3, r4}   ; r3 = ev+4(dt) , r4 = ev+8(时间戳)
 *     f830 str   r3, [r0, #40]  ; 缓冲+40 <- dt
 *     f83c stm   r3, {r1,r2,r4} ; 缓冲+36 <- ev+8  ★时间戳
 *     f844 stmib r0, {ip, lr}   ; 缓冲+4/+8 <- ev+24/ev+32
 *     f840 str   r7, [r0, #24]  ; 缓冲+24 <- fp-36
 *     f848 vstr  s6, [r0]       ; 缓冲+0  <- -ev+28
 *     f84c/f850/f854            ; 缓冲+12/+16/+20 <- 加速度×3（ay 取反）
 *
 *   SensorProcess @0xca50 侧读同一条缓冲：
 *     ca98 ldm   r1, {ip, lr}   ; 缓冲+0/+4
 *     caa4 ldr   sl,[r1, #8]    ; 缓冲+8
 *     ca94 ldr   r4,[r1, #12]
 *     caa8 ldr   r7,[r1, #16]
 *     cacc ldr   r0,[r1, #32]
 *     cad8 vldr  s16,[r1, #40]  ; 缓冲+40 = dt
 *
 * ★ 教训：ev+8（时间戳）早先**从未写入**（恒 0），导致下游拿到零时间戳。
 * ------------------------------------------------------------------ */
#define C3D_EV_LEN   0x40   /* 64 字节；厂商调用点按 32+16+32 三段拷贝 */
#define C3D_EV_TYPE  0x01   /* u8  0x30 主分支（左手）/ 0x31 镜像分支（右手） */
#define C3D_EV_DT    0x04   /* f32 dt（秒）→ 缓冲+40 */
#define C3D_EV_TS    0x08   /* s32 时间戳 → 缓冲+36 ★必须填 */
#define C3D_EV_ACC   0x0c   /* f32×3 m/s^2（0x30 分支下 ay 取反） */
#define C3D_EV_GYRO  0x18   /* f32×3 rad/s */
#define C3D_EV_MAG   0x24   /* f32×3（CalibrationMagData 原地改写） */
#define C3D_TYPE_MAIN 0x30

/* 接收端换算系数（rsm RuntimeTool::CreateVControlInfo @0x94c9c 的字面量，非自造）：
 *   加速度 0.004788403864949942 = 9.80665/2048 → m/s²（2048 LSB/g, ±16 g）
 *   陀螺   0.0021305279806256294              → rad/s（122.07 mdps/LSB, ±4000 °/s）
 * 作用：把 20B 帧原始计数转成与算法库**同一量纲**，再交给厂商库算。 */
#define C3D_ACC_PER_LSB  0.004788403864949942f
#define C3D_GYRO_PER_LSB 0.0021305279806256294f

static unsigned char g_c3dEv[C3D_EV_LEN];

/* 组帧缓冲（Java 用 nativeSetByte 逐字节写；规避 JNIEnv 数组接口） */
static unsigned char g_frame[CTRL_FRAME_LEN];

static void wr_u32be(unsigned char *p, unsigned int v) {
    p[0] = (unsigned char) ((v >> 24) & 0xFF);
    p[1] = (unsigned char) ((v >> 16) & 0xFF);
    p[2] = (unsigned char) ((v >> 8) & 0xFF);
    p[3] = (unsigned char) (v & 0xFF);
}
static void wr_s16(unsigned char *p, int v) {
    p[0] = (unsigned char) (v & 0xFF);
    p[1] = (unsigned char) ((v >> 8) & 0xFF);
}

/* 按厂商读法写一条 0x24 记录。入参是原始计数，换算由接收端做。 */
static void build_record(unsigned char *rec, unsigned int ts_us,
                         const int *accel, const int *gyro,
                         const unsigned short *mag, int keys, int tsScale) {
    int i;
    for (i = 0; i < CTRL_REC_LEN; i++) rec[i] = 0;
    wr_u32be(rec + 0x00, ts_us);              /* 唯一大端字段 */
    wr_s16(rec + 0x04, accel[0]);
    wr_s16(rec + 0x06, accel[1]);
    wr_s16(rec + 0x08, accel[2]);
    wr_s16(rec + 0x0a, gyro[0]);
    wr_s16(rec + 0x0c, gyro[1]);
    wr_s16(rec + 0x0e, gyro[2]);
    wr_s16(rec + 0x10, (int) mag[0]);
    wr_s16(rec + 0x12, (int) mag[1]);
    wr_s16(rec + 0x14, (int) mag[2]);
    rec[0x16] = (unsigned char) tsScale;
    rec[0x17] = (unsigned char) keys;
}

/* 组整帧：0x32 头 + L + R；raw[0x30]=32 是硬门槛。 */
static void build_frame(unsigned int ts_us, const int *accel, const int *gyro,
                        const unsigned short *mag, int keys, int tsScale) {
    int i;
    for (i = 0; i < CTRL_FRAME_LEN; i++) g_frame[i] = 0;
    g_frame[CTRL_HDR_TYPE] = CTRL_TYPE_3DOF;
    build_record(g_frame + CTRL_REC_OFF, ts_us, accel, gyro, mag, keys, tsScale);
    build_record(g_frame + CTRL_REC_OFF + CTRL_REC_LEN, ts_us, accel, gyro, mag, keys, tsScale);
}

/* ==================== 对外 API ==================== */

/** 加载 rsm 并解析全部符号。0=成功；-1=dlopen 失败；-2=符号缺失。 */
jint Java_com_vrglass_hv32_Inject3DofNative_nativeLoad(void *env, void *clazz) {
    (void) env; (void) clazz;
    if (!g_rsm) {
        g_rsm = dlopen("libruntime_service_module.so", RTLD_NOW);
        if (!g_rsm) {
            __android_log_print(LOGE, TAG, "dlopen libruntime_service_module.so 失败: %s",
                                dlerror());
            return -1;
        }
        __android_log_print(LOGI, TAG, "dlopen libruntime_service_module.so OK @ %p", g_rsm);
    }
    p_getInstance  = (fn_get_instance)  dlsym(g_rsm, SYM_GET_INSTANCE);
    p_mgrInit      = (int (*)(void *))  dlsym(g_rsm, SYM_MGR_INIT);
    p_initModule   = (fn_module_type)   dlsym(g_rsm, SYM_INIT_MODULE);
    p_startModule  = (fn_module_type)   dlsym(g_rsm, SYM_START_MODULE);
    p_stopModule   = (fn_module_type)   dlsym(g_rsm, SYM_STOP_MODULE);
    p_deinitModule = (fn_module_type)   dlsym(g_rsm, SYM_DEINIT_MODULE);
    p_ctrlGetInst  = (fn_get_instance)  dlsym(g_rsm, SYM_CTRL_GETINST);
    p_ctrlInit     = (fn_void_self)     dlsym(g_rsm, SYM_CTRL_INIT);
    p_ctrlStart    = (fn_void_self)     dlsym(g_rsm, SYM_CTRL_START);
    p_ctrlStop     = (fn_void_self)     dlsym(g_rsm, SYM_CTRL_STOP);
    p_ctrlResetImu = (fn_void_self)     dlsym(g_rsm, SYM_CTRL_RESETIMU);
    p_pushCtrlInfo = (fn_push_ctrlinfo) dlsym(g_rsm, SYM_PUSH_CTRLINFO);
    p_getCtrlPose  = (fn_get_ctrlpose)  dlsym(g_rsm, SYM_GET_CTRLPOSE);
    p_dsGetInst    = (fn_get_instance)  dlsym(g_rsm, SYM_DS_GETINST);
    p_dsSaveCtrl   = (fn_ds_save_ctrl)  dlsym(g_rsm, SYM_DS_SAVE_CTRL);

    if (!p_getInstance)  { __android_log_print(LOGE,TAG,"缺符号 %s",SYM_GET_INSTANCE);  return -2; }
    if (!p_initModule)   { __android_log_print(LOGE,TAG,"缺符号 %s",SYM_INIT_MODULE);   return -2; }
    if (!p_startModule)  { __android_log_print(LOGE,TAG,"缺符号 %s",SYM_START_MODULE);  return -2; }
    if (!p_pushCtrlInfo) { __android_log_print(LOGE,TAG,"缺符号 %s",SYM_PUSH_CTRLINFO); return -2; }
    if (!p_ctrlGetInst)  { __android_log_print(LOGE,TAG,"缺符号 %s",SYM_CTRL_GETINST);  return -2; }
    __android_log_print(LOGI, TAG,
        "符号解析完成: getInstance=%p initModule=%p startModule=%p pushCtrlInfo=%p",
        p_getInstance, p_initModule, p_startModule, p_pushCtrlInfo);
    return 0;
}

/** 符号是否齐全（1=齐）。 */
/**
 * 加载厂商 3DoF 算法库 libctrl3dof.so 并解析入口。0=成功。
 *
 * 依据：GetControllerThreeDoFInterface() 返回一张函数表指针
 *   cc94: ldr r0,[pc,#4] ; cc98: add r0,pc,r0 ; cc9c: bx lr
 *   字面量 0x29360，ARM PC=cc9c → 表 VA 0x36000
 * 表内 [+0x54] 是 rsm 调用的 Init（c0152: ldr r5,[r0,#84]; c0188: blx r5）。
 * 集成它的意义：换算（加速度 ÷9.8、陀螺 ×0.00122173）由厂商自己完成，
 * 我们不必复刻公式，也不必仲裁两套系数。
 */
jint Java_com_vrglass_hv32_Inject3DofNative_nativeLoadC3d(void *env, void *clazz) {
    (void) env; (void) clazz;
    if (!g_c3d) {
        g_c3d = dlopen("libctrl3dof.so", RTLD_NOW);
        if (!g_c3d) {
            __android_log_print(LOGE, TAG, "dlopen libctrl3dof.so 失败: %s", dlerror());
            return -1;
        }
        __android_log_print(LOGI, TAG, "dlopen libctrl3dof.so OK @ %p", g_c3d);
    }
    p_c3dIface = (void *(*)(void))       dlsym(g_c3d, SYM_CTRL3DOF_IFACE);
    p_c3dPush  = (int (*)(void *, void *))     dlsym(g_c3d, SYM_CTRL3DOF_PUSH);
    p_c3dCalib = (int (*)(void *, void *))     dlsym(g_c3d, SYM_CTRL3DOF_CALIB);
    p_c3dProc  = (int (*)(void *, int, float)) dlsym(g_c3d, SYM_CTRL3DOF_PROC);

    /* 算法实例来自 rsm 的静态数据符号（不是 ctrl3dof 自己导出的）：
     * ControllerThreeDoFState::Init 里 `iface[+0x54]` 创建它并存入 mAlgInstance。 */
    if (!p_c3dAlgInst && g_rsm)
        p_c3dAlgInst = (void **) dlsym(g_rsm, SYM_CTRL_ALGINST);
    if (!p_c3dAlgIface && g_rsm)
        p_c3dAlgIface = (void **) dlsym(g_rsm, SYM_CTRL_ALGIFACE);

    if (!p_c3dIface) {
        __android_log_print(LOGE, TAG, "缺符号 %s", SYM_CTRL3DOF_IFACE);
        return -2;
    }
    g_c3dIface = p_c3dIface();
    __android_log_print(LOGI, TAG,
        "libctrl3dof: iface=%p push=%p calib=%p process=%p | &mAlgInstance=%p &mAlgInterface=%p",
        g_c3dIface, p_c3dPush, p_c3dCalib, p_c3dProc, p_c3dAlgInst, p_c3dAlgIface);
    return g_c3dIface ? 0 : -3;
}

/* ---------------- float ↔ u32（规避 -nostdlib 下的 memcpy/联合体对齐问题） ---------------- */
static unsigned int f2u(float f) { unsigned int u; char *s = (char *) &f, *d = (char *) &u; int i;
                                   for (i = 0; i < 4; i++) d[i] = s[i]; return u; }
static float u2f(unsigned int u) { float f; char *s = (char *) &u, *d = (char *) &f; int i;
                                   for (i = 0; i < 4; i++) d[i] = s[i]; return f; }

static void ev_put_f(unsigned char *ev, int off, float v) {
    unsigned int u = f2u(v); int i;
    for (i = 0; i < 4; i++) ev[off + i] = (unsigned char) ((u >> (8 * i)) & 0xFF);
}
static float ev_get_f(const unsigned char *ev, int off) {
    unsigned int u = 0; int i;
    for (i = 0; i < 4; i++) u |= ((unsigned int) ev[off + i]) << (8 * i);
    return u2f(u);
}
static void ev_put_s32(unsigned char *ev, int off, int v) {
    unsigned int u = (unsigned int) v; int i;
    for (i = 0; i < 4; i++) ev[off + i] = (unsigned char) ((u >> (8 * i)) & 0xFF);
}

/**
 * 解析算法实例。0=拿到实例；-1=rsm 符号缺失；-2=实例尚为 NULL（需先 nativeStart）。
 *
 * 依据：rsm 的 ControllerThreeDoFState::Init（c0148..c01fc）
 *   iface = GetControllerThreeDoFInterface()
 *   h = iface[+0x54](...)             ← 厂商 Init，创建算法实例
 *   mAlgInstance = iface[+0x14](...)  ← 取实例，存回静态成员
 * 所以只要 InitModule(7) 跑过，实例就在 mAlgInstance 里，直接读即可，
 * **不需要我们自己调 Init**（重复 Init 会覆盖 rsm 已建立的实例）。
 */
jint Java_com_vrglass_hv32_Inject3DofNative_nativeC3dInstance(void *e, void *c) {
    (void) e; (void) c;
    if (!p_c3dAlgInst) return -1;
    g_c3dSelf = *p_c3dAlgInst;
    return g_c3dSelf ? 0 : -2;
}
jint Java_com_vrglass_hv32_Inject3DofNative_nativeC3dSelf(void *e, void *c) {
    (void) e; (void) c;
    return (jint) (unsigned long) g_c3dSelf;
}

/**
 * 路径 B 主入口：把**物理量**直接喂给厂商算法库。
 *
 * 与走 rsm 的 0x7A 帧（PushCtrlInfo）的区别：
 *   帧路径要先组 0x7A 裸帧、过 CanPushCtrlInfo 的 raw[0x30]==32 门槛与预热计数；
 *   本路径直接构造 Ctrl3DofSensorEvent 调 ctrl3Dof::PushSensorData，
 *   换算与融合 100% 由厂商库完成，我们只提供量纲正确的 acc/gyro/mag。
 *
 * 传参量纲：acc = m/s²，gyro = rad/s，mag = 任意单位（库内只做标定旋转）。
 * mode: 0x30 = 主分支（右手），0x31 = 镜像分支。
 */
/**
 * 单独设置 event+0x08 的时间戳（**必须**在 nativeC3dPush 之前调）。
 *
 * 依据 PushSensorData @0xf810：`ldmib r5, {r3, r4}` 读 ev+4 与 ev+8，
 * f83c `stm r3, {r1,r2,r4}` 把 ev+8 写进算法缓冲 +0x24(36)。
 * 早先此字段恒为 0，是「输出不随输入变化」的首要嫌疑。
 */
void Java_com_vrglass_hv32_Inject3DofNative_nativeC3dSetTs(void *e, void *c, jint ts) {
    (void) e; (void) c;
    ev_put_s32(g_c3dEv, C3D_EV_TS, (int) ts);
}
/** 读回 event 缓冲里某偏移的原始 32 位（诊断，含整数时间戳）。 */
jint Java_com_vrglass_hv32_Inject3DofNative_nativeC3dEventI(void *e, void *c, jint off) {
    (void) e; (void) c;
    if (off < 0 || off > C3D_EV_LEN - 4) return 0;
    return (jint) (((unsigned int) g_c3dEv[off])
                 | ((unsigned int) g_c3dEv[off+1] << 8)
                 | ((unsigned int) g_c3dEv[off+2] << 16)
                 | ((unsigned int) g_c3dEv[off+3] << 24));
}

jint Java_com_vrglass_hv32_Inject3DofNative_nativeC3dPush(
        void *e, void *c, jint mode, jfloat dt,
        jfloat ax, jfloat ay, jfloat az,
        jfloat gx, jfloat gy, jfloat gz,
        jfloat mx, jfloat my, jfloat mz) {
    (void) e; (void) c;
    int i;
    if (!p_c3dPush)   return -1;
    if (!g_c3dSelf) {
        if (Java_com_vrglass_hv32_Inject3DofNative_nativeC3dInstance(e, c) != 0) {
            __android_log_print(LOGW, TAG, "nativeC3dPush: 无算法实例（先 nativeStart 走 InitModule(7)）");
            return -2;
        }
    }
    /* 只清「本次要写」的区段，保留 nativeC3dSetTs 已写入的 ev+0x08 */
    for (i = 0; i < C3D_EV_LEN; i++) {
        if (i >= C3D_EV_TS && i < C3D_EV_TS + 4) continue;   /* ★ 保住时间戳 */
        g_c3dEv[i] = 0;
    }
    g_c3dEv[C3D_EV_TYPE] = (unsigned char) ((mode == 0x31) ? 0x31 : C3D_TYPE_MAIN);
    ev_put_f(g_c3dEv, C3D_EV_DT, dt);
    ev_put_f(g_c3dEv, C3D_EV_ACC + 0,  ax);
    ev_put_f(g_c3dEv, C3D_EV_ACC + 4,  ay);
    ev_put_f(g_c3dEv, C3D_EV_ACC + 8,  az);
    ev_put_f(g_c3dEv, C3D_EV_GYRO + 0, gx);
    ev_put_f(g_c3dEv, C3D_EV_GYRO + 4, gy);
    ev_put_f(g_c3dEv, C3D_EV_GYRO + 8, gz);
    ev_put_f(g_c3dEv, C3D_EV_MAG + 0,  mx);
    ev_put_f(g_c3dEv, C3D_EV_MAG + 4,  my);
    ev_put_f(g_c3dEv, C3D_EV_MAG + 8,  mz);
    return p_c3dPush(g_c3dSelf, g_c3dEv);
}

/** 跑一次 ctrl3Dof::Process(type, dt) —— 厂商的融合/解算步进。 */
jint Java_com_vrglass_hv32_Inject3DofNative_nativeC3dProcess(void *e, void *c, jint type, jfloat dt) {
    (void) e; (void) c;
    if (!p_c3dProc) return -1;
    if (!g_c3dSelf) {
        if (Java_com_vrglass_hv32_Inject3DofNative_nativeC3dInstance(e, c) != 0) return -2;
    }
    return p_c3dProc(g_c3dSelf, (int) type, dt);
}

/** 读回算法库内部结果（诊断：CalibrateImuData 改写后的 event 副本）。 */
jfloat Java_com_vrglass_hv32_Inject3DofNative_nativeC3dEventAt(void *e, void *c, jint off) {
    (void) e; (void) c;
    if (off < 0 || off > C3D_EV_LEN - 4) return 0.0f;
    return ev_get_f(g_c3dEv, (int) off);
}

/* ------------------------------------------------------------------
 * 直接读**算法库自己的输出缓冲**，绕开 rsm 的 PostureFusion 回读路径。
 *
 * 依据 ctrl3Dof::Process @0xfa74..：
 *   ldr r0,[r4,#0x38C]   ; 输出缓冲 begin
 *   ldr r1,[r4,#0x394]   ; end
 *   strb #0x30,[r0]      ; [0] = 0x30
 *   str  #2,   [r0,#4]   ; [4] = 2
 * 即每次 Process 都往这条缓冲写记录 —— 用它判断「算法有没有真算」，
 * 与 GetCtrlPosture（走 rsm 融合器）互为独立证据。
 * ------------------------------------------------------------------ */
static unsigned char *c3d_out_buf(void) {
    if (!g_c3dSelf) return 0;
    return *(unsigned char **) ((unsigned char *) g_c3dSelf + 0x38C);
}
jint Java_com_vrglass_hv32_Inject3DofNative_nativeC3dOutPtr(void *e, void *c) {
    (void) e; (void) c;
    return (jint) (unsigned long) c3d_out_buf();
}
jfloat Java_com_vrglass_hv32_Inject3DofNative_nativeC3dOutF(void *e, void *c, jint i) {
    (void) e; (void) c;
    unsigned char *p = c3d_out_buf();
    if (!p || i < 0 || i > 31) return 0.0f;
    return ev_get_f(p, (int) i * 4);
}
/** 输出缓冲第 i 字节（看记录头是否被写过）。 */
jint Java_com_vrglass_hv32_Inject3DofNative_nativeC3dOutB(void *e, void *c, jint i) {
    (void) e; (void) c;
    unsigned char *p = c3d_out_buf();
    if (!p || i < 0 || i > 127) return -1;
    return (jint) p[i];
}
/**
 * 读算法库内已存的时间戳（self+0x384）。
 *
 * 依据 ctrl3Dof::Process @0xfa28：
 *   vldr  s0, [r4, #900]   ; +0x384 = 上次时间戳
 *   vcmpe.f32 s0, s16      ; 与本次比较
 *   bge   fba8             ; 上次 >= 本次 ⇒ 报错跳过（不积分！）
 * 所以外部喂帧前**必须**先取此值做基准，否则时间戳一旦小于它，
 * Process 会永远走跳过分支（这正是"输出冻结"的根因）。
 */
jfloat Java_com_vrglass_hv32_Inject3DofNative_nativeC3dGetTs(void *e, void *c) {
    (void) e; (void) c;
    if (!g_c3dSelf) return 0.0f;
    return ev_get_f((unsigned char *) g_c3dSelf, 0x384);
}

/** 输出缓冲容量（end - begin）。 */
jint Java_com_vrglass_hv32_Inject3DofNative_nativeC3dOutCap(void *e, void *c) {
    (void) e; (void) c;
    if (!g_c3dSelf) return -1;
    unsigned char **b = (unsigned char **) ((unsigned char *) g_c3dSelf + 0x38C);
    unsigned char **e2 = (unsigned char **) ((unsigned char *) g_c3dSelf + 0x394);
    if (!*b || !*e2) return -1;
    return (jint) (*e2 - *b);
}

/** 调 ctrl3Dof::CalibrateImuData 单独验证标定矩阵是否已就绪。 */
jint Java_com_vrglass_hv32_Inject3DofNative_nativeC3dCalib(void *e, void *c) {
    (void) e; (void) c;
    if (!p_c3dCalib) return -1;
    if (!g_c3dSelf) {
        if (Java_com_vrglass_hv32_Inject3DofNative_nativeC3dInstance(e, c) != 0) return -2;
    }
    p_c3dCalib(g_c3dSelf, g_c3dEv);
    return 0;
}

/** 一步到位：用接收端系数把 20B 帧的原始计数转成物理量后喂算法库。
 *  这就是"遥控器手柄数据接入"的完整 B 路径（原始计数 → 物理量 → 厂商算法）。 */
jint Java_com_vrglass_hv32_Inject3DofNative_nativeC3dPushRaw(
        void *e, void *c, jint mode, jfloat dt,
        jint ax, jint ay, jint az,
        jint gx, jint gy, jint gz,
        jint mx, jint my, jint mz) {
    (void) e; (void) c;
    (void) mx; (void) my; (void) mz;   /* 20B 帧是否含磁力计见外部分析，这里不臆造 */
    return Java_com_vrglass_hv32_Inject3DofNative_nativeC3dPush(
        e, c, mode, dt,
        (jfloat) ax * C3D_ACC_PER_LSB, (jfloat) ay * C3D_ACC_PER_LSB,
        (jfloat) az * C3D_ACC_PER_LSB,
        (jfloat) gx * C3D_GYRO_PER_LSB, (jfloat) gy * C3D_GYRO_PER_LSB,
        (jfloat) gz * C3D_GYRO_PER_LSB,
        0.0f, 0.0f, 0.0f);
}

/** 接口表内容快照（诊断：Java 用 nativeC3dSlot(i) 逐项取）。 */
static unsigned int g_c3dSlots[CTRL3DOF_IFACE_SIZE / 4];
static int g_c3dSlotN = 0;

jint Java_com_vrglass_hv32_Inject3DofNative_nativeC3dDump(void *e, void *c) {
    (void) e; (void) c;
    if (!g_c3dIface) return -1;
    g_c3dSlotN = CTRL3DOF_IFACE_SIZE / 4;
    int i;
    for (i = 0; i < g_c3dSlotN; i++)
        g_c3dSlots[i] = ((const unsigned int *) g_c3dIface)[i];
    __android_log_print(LOGI, TAG, "libctrl3dof 接口表 @%p:", g_c3dIface);
    for (i = 0; i < g_c3dSlotN; i++)
        __android_log_print(LOGI, TAG, "   [+0x%02x] 0x%08x%s",
                            i * 4, g_c3dSlots[i],
                            (i * 4 == CTRL3DOF_IFACE_INIT) ? "   <- rsm 调用的 Init" : "");
    return g_c3dSlotN;
}
jint Java_com_vrglass_hv32_Inject3DofNative_nativeC3dSlot(void *e, void *c, jint i) {
    (void) e; (void) c;
    if (i < 0 || i >= g_c3dSlotN) return 0;
    return (jint) g_c3dSlots[i];
}
jint Java_com_vrglass_hv32_Inject3DofNative_nativeC3dIface(void *e, void *c) {
    (void) e; (void) c;
    return (jint) (unsigned long) g_c3dIface;
}
/** 表内 [+0x54] 的函数指针（厂商 Init）。 */
jint Java_com_vrglass_hv32_Inject3DofNative_nativeC3dInitFn(void *e, void *c) {
    (void) e; (void) c;
    if (!g_c3dIface) return 0;
    return (jint) (unsigned int) ((const unsigned int *) g_c3dIface)[CTRL3DOF_IFACE_INIT / 4];
}

/* ==================================================================
 * 标定文件重定向（GOT 换槽，与 hvpose.c 对 libWalleDev 同一套路）
 *
 * 事实链（全部反汇编实证）：
 *   · rsm VrConfiguration::InitPara @0x900dc 用
 *       GetPackageExternelPath()（反射调 Java getPackageExternalPath）
 *       拼出标定路径，失败时退化成绝对路径 "/SlamXml/vrglass.xml"（字符串 @0x1401cb）
 *   · 本机实测日志：
 *       GetPackageExternelPath return null!
 *       isDefaultXml[0]:1,[1]:1,[2]:1
 *       getcalibration final use xml:/SlamXml/vrglass.xml
 *       Read Slam Xml error            ← 读失败 ⇒ caliPara 全零
 *   · "/" 是 erofs 只读，无法落盘到 /SlamXml/
 *   · 厂商真正读文件的落点：tinyxml2::XMLDocument::LoadFile(const char*) @0x80730
 *       8074c: blx fopen@plt          ← 就是这个
 *     其 GOT 槽 = 0x15d9cc（.rel.plt 实测，落在 PT_LOAD fl=6 可写段）
 *
 * 做法：把厂商**原版**标定 XML 放进 assets，Java 解到私有可写目录后传路径进来；
 * 本 hook 只把请求 "/SlamXml/vrglass.xml" 的那次 fopen 改指向该副本，其余一律透传。
 * 我们只补文件位置，不改任何标定数值。
 * ================================================================== */
#define GOT_RSM_FOPEN  0x0015d9ccu

static void *(*g_realFopen)(const char *, const char *) = 0;
static char  g_caliPath[512] = {0};      /* 真正的标定 XML 绝对路径 */
static int   g_caliHits = 0;             /* 被重定向的次数 */
static int   g_hookDone = 0;

/* 极简字符串工具（-nostdlib 下不依赖 libc） */
static int s_len(const char *s) { int n = 0; while (s && s[n]) n++; return n; }
static int s_eq(const char *a, const char *b) {
    int i = 0;
    if (!a || !b) return 0;
    while (a[i] && b[i]) { if (a[i] != b[i]) return 0; i++; }
    return a[i] == b[i];
}
static int s_has(const char *s, const char *pat) {
    if (!s || !pat) return 0;
    for (int i = 0; s[i]; i++) {
        int j = 0;
        while (pat[j] && s[i + j] == pat[j]) j++;
        if (!pat[j]) return 1;
    }
    return 0;
}

/** fopen 替身：只拦标定 XML 那一次，其余原样透传。 */
static void *my_fopen(const char *path, const char *mode) {
    if (path && g_caliPath[0] && s_has(path, "vrglass") && s_has(path, ".xml")) {
        g_caliHits++;
        __android_log_print(LOGI, TAG,
            "标定 fopen 重定向 #%d: \"%s\" -> \"%s\"", g_caliHits, path, g_caliPath);
        return g_realFopen(g_caliPath, mode);
    }
    return g_realFopen(path, mode);
}

static int patch_got(unsigned int base, unsigned int vaddr, void *fn, void **save) {
    void **slot = (void **) (base + vaddr);
    unsigned int page = (unsigned int) slot & ~0xFFFu;
    if (mprotect((void *) page, 0x1000, 3 /* RW */) != 0) {
        __android_log_print(LOGE, TAG, "mprotect RW 失败 @0x%08x", page);
        return -1;
    }
    *save = *slot;
    *slot = fn;
    return 0;
}

static int rsm_phdr_cb(struct dl_phdr_info *info, unsigned long size, void *data) {
    (void) size; (void) data;
    if (!info->dlpi_name || !info->dlpi_name[0]) return 0;
    if (!s_has(info->dlpi_name, "libruntime_service_module.so")) return 0;
    if (patch_got(info->dlpi_addr, GOT_RSM_FOPEN, (void *) my_fopen,
                  (void **) &g_realFopen) != 0) {
        __android_log_print(LOGE, TAG, "rsm fopen GOT 换槽失败");
        return 1;
    }
    g_hookDone = 1;
    __android_log_print(LOGI, TAG,
        "rsm@0x%08x fopen GOT 换槽成功（槽 +0x%x，原函数 %p）",
        info->dlpi_addr, GOT_RSM_FOPEN, g_realFopen);
    return 1;
}

/**
 * 安装标定重定向。path = Java 解出的厂商标定 XML 绝对路径。
 * 0=成功；-1=路径没传；-2=没找到 rsm（需先 nativeLoad）。
 */
jint Java_com_vrglass_hv32_Inject3DofNative_nativeInstallCaliHook(void *e, void *c, void *jpath) {
    (void) e; (void) c;
    /* jpath 是 java/lang/String；此处用 JNIEnv 取字符串需要函数表，
     * 按本文件一贯做法改为「Java 侧先写文件、这里只收常量路径」的替代：
     * 见 nativeSetCaliPath(const char* 由 Java 通过 setByte 逐字节送)。 */
    (void) jpath;
    if (!g_rsm) return -2;
    if (g_hookDone) return 0;
    dl_iterate_phdr(rsm_phdr_cb, 0);
    return g_hookDone ? 0 : -3;
}

/** 逐字节设置标定路径（规避 JNIEnv 字符串接口，与本文件其它 setter 一致）。 */
void Java_com_vrglass_hv32_Inject3DofNative_nativeSetCaliPathByte(void *e, void *c,
                                                                 jint idx, jint val) {
    (void) e; (void) c;
    if (idx >= 0 && idx < (jint) sizeof(g_caliPath) - 1) {
        g_caliPath[idx] = (char) (val & 0xFF);
        if (val == 0) {
            __android_log_print(LOGI, TAG, "标定路径已设: %s", g_caliPath);
        }
    }
}
jint Java_com_vrglass_hv32_Inject3DofNative_nativeCaliHits(void *e, void *c) {
    (void) e; (void) c;
    return g_caliHits;
}
/* 供 Java 侧拼状态串（native 字符串返回要 JNIEnv 接口，这里改成逐字节取） */
jint Java_com_vrglass_hv32_Inject3DofNative_nativeCaliPathAt(void *e, void *c, jint i) {
    (void) e; (void) c;
    if (i < 0 || i >= (jint) sizeof(g_caliPath)) return 0;
    return (jint) (unsigned char) g_caliPath[i];
}

jint Java_com_vrglass_hv32_Inject3DofNative_nativeSymOk(void *e, void *c) {
    (void) e; (void) c;
    return (p_getInstance && p_initModule && p_startModule && p_pushCtrlInfo
            && p_ctrlGetInst) ? 1 : 0;
}
jint Java_com_vrglass_hv32_Inject3DofNative_nativeInited(void *e, void *c) {
    (void) e; (void) c; return g_inited;
}
jint Java_com_vrglass_hv32_Inject3DofNative_nativeStarted(void *e, void *c) {
    (void) e; (void) c; return g_started;
}
jint Java_com_vrglass_hv32_Inject3DofNative_nativeFramesPushed(void *e, void *c) {
    (void) e; (void) c; return (jint) g_framesPushed;
}
/** 已解析符号地址低 32 位（诊断打印用）。 */
jint Java_com_vrglass_hv32_Inject3DofNative_nativeSymAddr(void *e, void *c, jint idx) {
    (void) e; (void) c;
    switch (idx) {
        case 0: return (jint) (unsigned long) p_getInstance;
        case 1: return (jint) (unsigned long) p_initModule;
        case 2: return (jint) (unsigned long) p_startModule;
        case 3: return (jint) (unsigned long) p_pushCtrlInfo;
        case 4: return (jint) (unsigned long) p_ctrlGetInst;
        case 5: return (jint) (unsigned long) p_ctrlInit;
        case 6: return (jint) (unsigned long) p_ctrlStart;
        case 7: return (jint) (unsigned long) p_ctrlStop;
        case 8: return (jint) (unsigned long) p_ctrlResetImu;
        case 9: return (jint) (unsigned long) p_stopModule;
        default: return 0;
    }
}

/** 走厂商 InitModule/StartModule(7)。0=成功。 */
jint Java_com_vrglass_hv32_Inject3DofNative_nativeStart(void *env, void *clazz) {
    if (!g_rsm) {
        jint r = Java_com_vrglass_hv32_Inject3DofNative_nativeLoad(env, clazz);
        if (r) return r;
    }
    g_runtime = p_getInstance();
    if (!g_runtime) {
        __android_log_print(LOGE, TAG, "ArvrRuntimeModuleManager::GetInstance() = NULL");
        return -3;
    }
    __android_log_print(LOGI, TAG, "GetInstance() = %p", g_runtime);
    /* ★ 幂等：Init() 内部 `cbnz r0` 判空，重复调不会重建 PostureFusion。
     * 不调则 this+0x1C 为 NULL，InitModule(5) 会在 FusionInit 里 SIGSEGV。 */
    if (p_mgrInit) {
        int mr = p_mgrInit(g_runtime);
        __android_log_print(LOGI, TAG,
            "ArvrRuntimeModuleManager::Init() -> %d（PostureFusion 单例就绪）", mr);
    } else {
        __android_log_print(LOGE, TAG, "缺符号 %s，InitModule(5) 会崩", SYM_MGR_INIT);
        return -5;
    }
    /* ControllerThreeDoFState 单例 —— PushCtrlInfo/ResetImu 等成员函数都要它作 this。
     * 依据 rsm IMUPushThread::ThreadLoop @0x7c6fa：先 GetInstance() 再 PushCtrlInfo(r0,r1)。 */
    g_ctrlSelf = p_ctrlGetInst();
    __android_log_print(LOGI, TAG, "ControllerThreeDoFState::GetInstance() = %p", g_ctrlSelf);
    if (!g_ctrlSelf) return -4;
    /* MT=5 先起：PostureFusion::FusionInit(VCtrlThread, ControllerThreeDoFState) 挂在这里，
     * 而 GetCtrlPosture 内部的 Fusion() 依赖它。顺序：5 → 7。 */
    if (!g_vctrlInited) {
        int r = p_initModule(g_runtime, MODULE_TYPE_VCTRL);
        __android_log_print(LOGI, TAG, "InitModule(%d) [VCTRL/PostureFusion] -> %d",
                            MODULE_TYPE_VCTRL, r);
        g_vctrlInited = 1;
    }
    if (!g_inited) {
        int r = p_initModule(g_runtime, MODULE_TYPE_CONTROLLER_THREE_DOF);
        __android_log_print(LOGI, TAG, "InitModule(%d) [Controller3DoF] -> %d",
                            MODULE_TYPE_CONTROLLER_THREE_DOF, r);
        g_inited = 1;
    }
    if (!g_started) {
        int r = p_startModule(g_runtime, MODULE_TYPE_CONTROLLER_THREE_DOF);
        __android_log_print(LOGI, TAG, "StartModule(%d) -> %d",
                            MODULE_TYPE_CONTROLLER_THREE_DOF, r);
        g_started = 1;
    }
    return 0;
}

/**
 * 读回厂商融合后的手柄姿态 —— 这才是「注入是否被接受」的**唯一可信判据**。
 *
 * 依据 GetCtrlPosture @ 0x75f4c：
 *   ldr r0,[r6,#28] ; blx PostureFusion::Fusion(vec)    ; 融合
 *   subs r1, r4, #1 ; movs r2,#84 ; mla r1,r1,r2,r0     ; 记录 stride = 84 = 0x54
 *   ldr r2,[r1,#4]  ; cmp r2,#255                        ; ★ +4 == 0xFF ⇒ 无效
 *   → 返回 -1
 * 故返回值 0 = 有有效姿态，-1 = 无效（正是 HxrController "not connected" 的来源）。
 * out8[0..3] = 位置(x,y,z,w?) / out8[4..7] = 四元数(x,y,z,w)，单位 float。
 *
 * @return 0=有效；-1=厂商报无效；<0 其它错误
 */
/* 最近一次 GetPosture 的结果缓存（nativePostureAt 读取） */
static float g_lastPose[8];

jint Java_com_vrglass_hv32_Inject3DofNative_nativeReadPosture(void *e, void *c, jint id) {
    (void) e; (void) c;
    float pos[4], quat[4];
    int r;
    if (!p_getCtrlPose || !g_runtime) return -2;
    pos[0] = pos[1] = pos[2] = pos[3] = 0.0f;
    quat[0] = quat[1] = quat[2] = quat[3] = 0.0f;
    r = p_getCtrlPose(g_runtime, (int) id, 0.0, pos, quat);
    g_lastPose[0] = pos[0]; g_lastPose[1] = pos[1];
    g_lastPose[2] = pos[2]; g_lastPose[3] = pos[3];
    g_lastPose[4] = quat[0]; g_lastPose[5] = quat[1];
    g_lastPose[6] = quat[2]; g_lastPose[7] = quat[3];
    if (g_framesPushed <= 3 || (g_framesPushed % 600) == 0)
        __android_log_print(LOGI, TAG,
            "GetCtrlPosture(id=%d) -> %d  pos=(%.4f,%.4f,%.4f) quat=(%.4f,%.4f,%.4f,%.4f)",
            (int) id, r, pos[0], pos[1], pos[2], quat[0], quat[1], quat[2], quat[3]);
    return r;
}
jfloat Java_com_vrglass_hv32_Inject3DofNative_nativePostureAt(void *e, void *c, jint i) {
    (void) e; (void) c;
    return (i >= 0 && i < 8) ? g_lastPose[i] : 0.0f;
}

/** 别名，语义同 nativeReadPosture。 */
jint Java_com_vrglass_hv32_Inject3DofNative_nativeGetPosture(void *e, void *c, jint id) {
    (void) c;
    return Java_com_vrglass_hv32_Inject3DofNative_nativeReadPosture(e, c, id);
}

/** 清空组帧缓冲。 */
void Java_com_vrglass_hv32_Inject3DofNative_nativeClearFrame(void *e, void *c) {
    (void) e; (void) c;
    int i; for (i = 0; i < CTRL_FRAME_LEN; i++) g_frame[i] = 0;
}

/** 逐字节写组帧缓冲（回放真机原始帧用）。 */
void Java_com_vrglass_hv32_Inject3DofNative_nativeSetByte(void *e, void *c,
                                                          jint idx, jint val) {
    (void) e; (void) c;
    if (idx >= 0 && idx < CTRL_FRAME_LEN) g_frame[idx] = (unsigned char) (val & 0xFF);
}

/**
 * 把当前组帧缓冲推进链路。0=成功；-1=未 Start；-2=头部门槛不满足。
 * 预热：前 ~20 次调用会被接收端静默丢弃，属正常。
 */
jint Java_com_vrglass_hv32_Inject3DofNative_nativePushBuffered(void *e, void *c) {
    (void) e; (void) c;
    int r;
    if (!g_started) { __android_log_print(LOGW, TAG, "未 Start，先 nativeStart"); return -1; }
    if (g_frame[CTRL_HDR_TYPE] != CTRL_TYPE_3DOF) {
        __android_log_print(LOGE, TAG, "raw[0x30]=%d != 32，CanPushCtrlInfo 会拒",
                            g_frame[CTRL_HDR_TYPE]);
        return -2;
    }
    r = p_pushCtrlInfo(g_ctrlSelf, g_frame);
    g_framesPushed++;
    if (g_framesPushed <= 3 || (g_framesPushed % 300) == 0)
        __android_log_print(LOGI, TAG,
            "PushCtrlInfo -> %d (第 %u 帧%s) hdr30=%d tsBE=%02x%02x%02x%02x",
            r, g_framesPushed,
            g_framesPushed <= CTRL_WARMUP_FRAMES ? ", 预热中" : "",
            g_frame[CTRL_HDR_TYPE],
            g_frame[CTRL_REC_OFF], g_frame[CTRL_REC_OFF+1],
            g_frame[CTRL_REC_OFF+2], g_frame[CTRL_REC_OFF+3]);
    return r;
}

/** 一步到位：给原始计数，组帧并推送。mag 为 u16（中性 32767）。 */
jint Java_com_vrglass_hv32_Inject3DofNative_nativePushSample(
        void *e, void *c,
        jint tsUs,
        jint ax, jint ay, jint az,
        jint gx, jint gy, jint gz,
        jint mx, jint my, jint mz,
        jint keys, jint tsScale) {
    (void) e; (void) c;
    int a[3], g[3], r;
    unsigned short m[3];
    if (!g_started) { __android_log_print(LOGW, TAG, "未 Start，先 nativeStart"); return -1; }
    a[0] = ax; a[1] = ay; a[2] = az;
    g[0] = gx; g[1] = gy; g[2] = gz;
    m[0] = (unsigned short) (mx & 0xFFFF);
    m[1] = (unsigned short) (my & 0xFFFF);
    m[2] = (unsigned short) (mz & 0xFFFF);
    build_frame((unsigned int) tsUs, a, g, m, (int) keys, (int) tsScale);
    r = p_pushCtrlInfo(g_ctrlSelf, g_frame);
    g_framesPushed++;
    if (g_framesPushed <= 3 || (g_framesPushed % 300) == 0)
        __android_log_print(LOGI, TAG,
            "pushSample ts=%d -> %d (第 %u 帧%s) a=(%d,%d,%d) g=(%d,%d,%d)",
            (int) tsUs, r, g_framesPushed,
            g_framesPushed <= CTRL_WARMUP_FRAMES ? ", 预热中" : "",
            ax, ay, az, gx, gy, gz);
    return r;
}

/**
 * ★ 走官方 DataStorage::SaveCtrlInfo 通道喂帧（原厂真正数据入口）。
 *
 * 与 nativePushSample（直调 ControllerThreeDoFState::PushCtrlInfo）的区别：
 *   SaveCtrlInfo @0x77cb8 内部调 RuntimeTool::CreateVControlInfo 解析 0x7A 帧，
 *   把解析出的 HW_CTRL_INFO 写进 DataStorage 的 VControlState（this+0x40 左 / +0xb0 右），
 *   并做时间戳 µs→s 换算缓存；IMUPushThread 从 GetImuPushPool 取的就是这条池。
 *   PushCtrlInfo 只是 IMUPushThread 内部推给三个消费者的一环，绕过它会缺掉
 *   DataStorage 这层官方预处理（这正是「位移/跟手不如原厂」的根因之一）。
 *
 * 入参与 nativePushSample 完全一致（原始计数），返回 0=成功 -1=未就绪 -2=无符号。
 */
jint Java_com_vrglass_hv32_Inject3DofNative_nativeSaveCtrlInfo(
        void *e, void *c,
        jint tsUs,
        jint ax, jint ay, jint az,
        jint gx, jint gy, jint gz,
        jint mx, jint my, jint mz,
        jint keys, jint tsScale) {
    (void) e; (void) c;
    int a[3], g[3];
    unsigned short m[3];
    void *ds;
    if (!p_dsSaveCtrl) {
        __android_log_print(LOGE, TAG, "缺符号 DataStorage::SaveCtrlInfo");
        return -2;
    }
    if (!p_dsGetInst) {
        __android_log_print(LOGE, TAG, "缺符号 DataStorage::GetInstance");
        return -2;
    }
    ds = p_dsGetInst();
    if (!ds) {
        __android_log_print(LOGE, TAG, "DataStorage::GetInstance() = NULL");
        return -1;
    }
    a[0] = ax; a[1] = ay; a[2] = az;
    g[0] = gx; g[1] = gy; g[2] = gz;
    m[0] = (unsigned short) (mx & 0xFFFF);
    m[1] = (unsigned short) (my & 0xFFFF);
    m[2] = (unsigned short) (mz & 0xFFFF);
    build_frame((unsigned int) tsUs, a, g, m, (int) keys, (int) tsScale);
    p_dsSaveCtrl(ds, g_frame);
    g_framesPushed++;
    if (g_framesPushed <= 3 || (g_framesPushed % 300) == 0)
        __android_log_print(LOGI, TAG,
            "saveCtrlInfo(ds=%p) ts=%d (第 %u 帧) a=(%d,%d,%d) g=(%d,%d,%d)",
            ds, (int) tsUs, g_framesPushed, ax, ay, az, gx, gy, gz);
    return 0;
}

/** DataStorage 官方通道符号是否就绪（1=就绪）。 */
jint Java_com_vrglass_hv32_Inject3DofNative_nativeDataStorageOk(void *e, void *c) {
    (void) e; (void) c;
    return (p_dsGetInst && p_dsSaveCtrl) ? 1 : 0;
}


jint Java_com_vrglass_hv32_Inject3DofNative_nativeStop(void *e, void *c) {
    (void) e; (void) c;
    if (!g_rsm) return 0;
    if (g_started && p_stopModule) {
        int r = p_stopModule(g_runtime, MODULE_TYPE_CONTROLLER_THREE_DOF);
        __android_log_print(LOGI, TAG, "StopModule(%d) -> %d",
                            MODULE_TYPE_CONTROLLER_THREE_DOF, r);
        g_started = 0;
    }
    if (g_inited && p_deinitModule) {
        int r = p_deinitModule(g_runtime, MODULE_TYPE_CONTROLLER_THREE_DOF);
        __android_log_print(LOGI, TAG, "DeinitModule(%d) -> %d",
                            MODULE_TYPE_CONTROLLER_THREE_DOF, r);
        g_inited = 0;
    }
    return 0;
}

/** 复位 IMU（厂商 ControllerThreeDoFState::ResetImu）。 */
jint Java_com_vrglass_hv32_Inject3DofNative_nativeResetImu(void *e, void *c) {
    (void) e; (void) c;
    if (!p_ctrlResetImu) return -1;
    p_ctrlResetImu(g_ctrlSelf);
    __android_log_print(LOGI, TAG, "ControllerThreeDoFState::ResetImu() 已调");
    return 0;
}


/* ==================================================================
 * 原厂手柄 API 探针（见 docs/原厂手柄API-可调用性取证.md）
 * 目的：验证 HVR_Android_GetController* 能否在本机真实调用。
 * 全部接口是虚表转发、零初始化，可直接 dlsym 后调用。
 * ================================================================== */
#ifndef NULL
#define NULL ((void*)0)
#endif
extern void *memset(void *s, int c, unsigned long n);

#define PROBE_LOGI(...) __android_log_print(LOGI, "HV32-PROBE-API", __VA_ARGS__)
#define PROBE_LOGW(...) __android_log_print(LOGW, "HV32-PROBE-API", __VA_ARGS__)
typedef void *(*fn_getHandle)(void);
typedef int   (*fn_getIndices)(void *h, int *out16);
typedef void *(*fn_byIndex)(void *h, int idx);
typedef int   (*fn_posture)(void *obj, float *out3);
typedef int   (*fn_gyro)(void *obj, float *out3);
typedef int   (*fn_accel)(void *obj, float *out3);
typedef int   (*fn_reset)(void *obj);
typedef int   (*fn_update)(void *h);

static void *g_lib;
static fn_getHandle p_getHandle;
static fn_getIndices p_getIndices;
static fn_byIndex   p_byIndex;
static fn_posture   p_posture;
static fn_gyro      p_gyro;
static fn_accel     p_accel;
static fn_reset     p_reset;
static fn_update    p_update;

static int loadAll(void) {
    if (g_lib) return 1;
    const char *names[] = {
        "libvrunityplugin.so", "libPluginProxy.so", "libremotevr.so", NULL
    };
    for (int i = 0; names[i]; i++) {
        g_lib = dlopen(names[i], RTLD_NOW);
        if (g_lib) {
            PROBE_LOGI("dlopen 成功: %s", names[i]);
            break;
        }
        PROBE_LOGW("dlopen 失败 %s: %s", names[i], dlerror());
    }
    if (!g_lib) return 0;
    p_getHandle = (fn_getHandle) dlsym(g_lib, "HVR_Android_GetControllerHandle");
    p_getIndices= (fn_getIndices)dlsym(g_lib, "HVR_Android_GetValidControllerIndices");
    p_byIndex  = (fn_byIndex)  dlsym(g_lib, "HVR_Android_GetControllerByIndex");
    p_posture  = (fn_posture)  dlsym(g_lib, "HVR_Android_GetControllerPosture");
    p_gyro     = (fn_gyro)     dlsym(g_lib, "HVR_Android_GetControllerGyroscope");
    p_accel    = (fn_accel)    dlsym(g_lib, "HVR_Android_GetControllerAccelerometer");
    p_reset    = (fn_reset)    dlsym(g_lib, "HVR_Android_ResetControllerCenter");
    p_update   = (fn_update)   dlsym(g_lib, "HVR_Android_UpdateControllerData");
    PROBE_LOGI("dlsym: handle=%p indices=%p byIndex=%p posture=%p gyro=%p accel=%p reset=%p update=%p",
         p_getHandle, p_getIndices, p_byIndex, p_posture, p_gyro, p_accel, p_reset, p_update);
    return (p_getHandle && p_getIndices && p_byIndex && p_posture);
}

/** 探针主入口：返回 0 成功，其它失败；详细结果打印到 logcat。 */
int Java_com_vrglass_hv32_Inject3DofNative_nativeProbeVendorApi(void *e, void *c) {
    (void) e; (void) c;
    if (!loadAll()) {
        PROBE_LOGW("★ 原厂 API 不可用：库没加载或符号缺失");
        return -1;
    }
    void *root = p_getHandle();
    PROBE_LOGI("GetControllerHandle() = %p", root);
    if (!root) {
        PROBE_LOGW("★ 根句柄为空 ⇒ 依赖华为系统服务，此路不通");
        return -2;
    }
    int idx[16];
    memset(idx, 0, sizeof(idx));
    int r = p_getIndices(root, idx);
    PROBE_LOGI("GetValidControllerIndices -> %d, 索引: %d,%d,%d,%d",
         r, idx[0], idx[1], idx[2], idx[3]);
    int found = 0;
    for (int i = 0; i < 4; i++) {
        if (idx[i] < 0 || idx[i] > 8) continue;
        if (p_update) p_update(root);
        void *obj = p_byIndex(root, idx[i]);
        PROBE_LOGI("  GetControllerByIndex(%d) = %p", idx[i], obj);
        if (!obj) continue;
        found++;
        float pose[4] = {0, 0, 0, 0};
        float gyro[4] = {0, 0, 0, 0};
        float acc[4]  = {0, 0, 0, 0};
        int rp = p_posture(obj, pose);
        int rg = p_gyro ? p_gyro(obj, gyro) : -99;
        int ra = p_accel ? p_accel(obj, acc) : -99;
        PROBE_LOGI("   idx=%d posture(%d)= (%.4f,%.4f,%.4f)", idx[i], rp, pose[0], pose[1], pose[2]);
        PROBE_LOGI("   idx=%d gyro(%d)  = (%.4f,%.4f,%.4f)", idx[i], rg, gyro[0], gyro[1], gyro[2]);
        PROBE_LOGI("   idx=%d accel(%d) = (%.4f,%.4f,%.4f)", idx[i], ra, acc[0], acc[1], acc[2]);
    }
    PROBE_LOGI("★ 探针结束：找到 %d 个有效 controller", found);
    return found > 0 ? 0 : -3;
}


/* ==================================================================
 * 路 A：尝试走原厂初始化链，让 GetControllerHandle 不再返回 NULL。
 *
 * 依据 docs/原厂手柄API-可调用性取证.md：
 *   HvrApiImp::getControllerHandle: ldrb r0,[this,#136]; cbz → 返回 NULL
 *   HvrApiImp::initInteractive @0x48e25:
 *       ScheduleManager::CreateInteractive(); if(==0) this+0x88 = 1
 *   HVR::getHandle @0x47a25 (libvrsdk.so) = 导出函数，懒建 HvrApiImp 单例
 * 故路径：dlsym(HVR::getHandle) → 取 vtable → 调 initInteractive → 再试 GetControllerHandle
 * ================================================================== */
typedef void *(*fn_hvrGetHandle)(void);
typedef void (*fn_vfunc0)(void *);

/* HvrApiImp vtable 槽位：从 .data.rel.ro(0x119680) 里按符号地址反查 */
static int find_vtable_slot(void *vt, void *fn) {
    void **p = (void **) vt;
    for (int i = 0; i < 40; i++) {
        if (p[i] == fn) return i;
    }
    return -1;
}

int Java_com_vrglass_hv32_Inject3DofNative_nativeProbeInitChain(void *e, void *c) {
    (void) e; (void) c;
    void *lib = dlopen("libvrsdk.so", RTLD_NOW);
    if (!lib) {
        PROBE_LOGW("dlopen libvrsdk.so 失败: %s", dlerror());
        return -1;
    }
    PROBE_LOGI("dlopen libvrsdk.so OK @ %p", lib);
    fn_hvrGetHandle getHandle =
            (fn_hvrGetHandle) dlsym(lib, "_ZN3HVR9getHandleEv");
    void *initInteractive =
            dlsym(lib, "_ZN9HvrApiImp15initInteractiveEv");
    void *getCtrlHandle =
            dlsym(lib, "_ZN9HvrApiImp19getControllerHandleEP17ControllerOptions");
    PROBE_LOGI("getHandle=%p initInteractive=%p getControllerHandle=%p",
               getHandle, initInteractive, getCtrlHandle);
    if (!getHandle) return -2;

    void *hvr = getHandle();          /* 懒建 HvrApiImp 单例 */
    PROBE_LOGI("HVR::getHandle() = %p", hvr);
    if (!hvr) {
        PROBE_LOGW("★ HvrApiImp 单例创建失败");
        return -3;
    }
    void *vt = *(void **) hvr;
    PROBE_LOGI("HvrApiImp vtable = %p", vt);

    /* 先看初始化标志初值 */
    unsigned char *b = (unsigned char *) hvr;
    PROBE_LOGI("探针：this+0x88(initFlag) = %d", (int) b[0x88]);

    /* 调 initInteractive（vtable 里找槽位，找不到就用导出地址直接调） */
    int slot = vt ? find_vtable_slot(vt, initInteractive) : -1;
    PROBE_LOGI("initInteractive 在 vtable 的槽位 = %d", slot);
    if (initInteractive) {
        ((fn_vfunc0) initInteractive)(hvr);
        PROBE_LOGI("已调用 initInteractive，this+0x88 现在 = %d", (int) b[0x88]);
    }

    /* 再试 getControllerHandle */
    if (getCtrlHandle) {
        void *root = ((void *(*)(void *, void *)) getCtrlHandle)(hvr, NULL);
        PROBE_LOGI("★ HvrApiImp::getControllerHandle(NULL) = %p", root);
        if (root) return 0;
    }
    PROBE_LOGW("★ 初始化链尝试后仍拿不到句柄");
    return -4;
}


/* ==================================================================
 * 用 HvrApiImp 句柄真正读手柄姿态/陀螺/加速度。
 *
 * 上一步已证：HVR::getHandle() → HvrApiImp 单例，this+0x88 == 1，
 *   getControllerHandle(NULL) 返回非空句柄（0xe9032470）。
 * 本步：拿该句柄 → GetValidControllerIndices → GetControllerByIndex
 *      → GetControllerPosture / Gyroscope / Accelerometer
 *
 * 依据 libvrunityplugin.so：
 *   GetValidControllerIndices(handle, out16)   vtable[+0x00]
 *   GetControllerByIndex(handle, idx)          vtable[+0x04]
 *   ResetControllerCenter(obj)                 vtable[+0x0c]
 *   GetControllerPosture(obj, out3)            vtable[+0x18]（xyz 取负）
 *   GetControllerGyroscope(obj, out3)          vtable[+0x2c]
 * ================================================================== */
int Java_com_vrglass_hv32_Inject3DofNative_nativeProbeReadPose(void *e, void *c) {
    (void) e; (void) c;
    void *lib = dlopen("libvrsdk.so", RTLD_NOW);
    if (!lib) { PROBE_LOGW("dlopen libvrsdk.so 失败"); return -1; }
    fn_hvrGetHandle getHandle = (fn_hvrGetHandle) dlsym(lib, "_ZN3HVR9getHandleEv");
    void *getCtrlHandle = dlsym(lib, "_ZN9HvrApiImp19getControllerHandleEP17ControllerOptions");
    if (!getHandle || !getCtrlHandle) { PROBE_LOGW("libvrsdk 符号缺失"); return -2; }

    void *hvr = getHandle();
    if (!hvr) { PROBE_LOGW("HvrApiImp 单例为空"); return -3; }
    void *root = ((void *(*)(void *, void *)) getCtrlHandle)(hvr, NULL);
    PROBE_LOGI("controller 根句柄 = %p", root);
    if (!root) { PROBE_LOGW("★ 根句柄仍为空"); return -4; }

    /* 根句柄本身带虚表，直接按 vtable 槽位调 */
    void **vt = *(void ***) root;
    if (!vt) { PROBE_LOGW("根句柄无虚表"); return -5; }
    PROBE_LOGI("根句柄 vtable = %p", vt);

    /* ★ 修正：根句柄 vtable 语义（libvrsdk.so 符号核对）
     *   vtable[0] = ControllerHandleImp::getValidIndices(int* out, int n)  ← 有输出参数
     *   vtable[1] = ControllerHandleImp::getControllerByIndex(int)
     *   vtable[2] = ControllerHandleImp::registControllerStatusCallback(...)
     * 先前误以为 vtable[0] 是无参的 GetValidControllerIndices，导致全 -1。 */
    typedef int (*fn_valid)(void *, int *, int);
    int idx[16];
    for (int i = 0; i < 16; i++) idx[i] = -1;
    int nvalid = ((fn_valid) vt[0])(root, idx, 8);
    PROBE_LOGI("getValidIndices -> %d, idx = %d,%d,%d,%d",
               nvalid, idx[0], idx[1], idx[2], idx[3]);

    int found = 0;
    for (int i = 0; i < 8 && found < 4; i++) {
        int id = idx[i];
        if (id < 0 || id > 8) continue;
        typedef void *(*fn_obj)(void *, int);
        void *obj = ((fn_obj) vt[1])(root, id);   /* GetControllerByIndex */
        PROBE_LOGI("  GetControllerByIndex(%d) = %p", id, obj);
        if (!obj) continue;
        found++;
        void **ovt = *(void ***) obj;
        PROBE_LOGI("   obj vtable = %p", ovt);
        if (ovt) {
            float pose[4] = {0,0,0,0}, gyro[4] = {0,0,0,0}, acc[4] = {0,0,0,0};
            typedef int (*fn_vf)(void *, float *);
            int rp = ((fn_vf) ovt[0x18/4])(obj, pose);
            int rg = ((fn_vf) ovt[0x2c/4])(obj, gyro);
            PROBE_LOGI("   idx=%d posture(%d) = (%.4f, %.4f, %.4f)",
                       id, rp, pose[0], pose[1], pose[2]);
            PROBE_LOGI("   idx=%d gyro(%d)    = (%.4f, %.4f, %.4f)",
                       id, rg, gyro[0], gyro[1], gyro[2]);
            PROBE_LOGI("   idx=%d accel out   = (%.4f, %.4f, %.4f)",
                       id, acc[0], acc[1], acc[2]);
        }
    }
    PROBE_LOGI("★ 读到 %d 个 controller", found);
    return found > 0 ? 0 : -6;
}
