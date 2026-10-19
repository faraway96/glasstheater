/*
 * GlassTheater HV — hvrInit 契约实测胶水（最小 JNI 桥）
 *
 * 背景：libvrsdk 的 hvr* C API 没有 JNI 导出，Java 无法直调；
 *       本文件提供唯一入口，经 dlopen/dlsym 转发。
 *
 * 契约（EXP-HVPORT-2 静态取证结论，待本胶水实测确认）：
 *       int hvrInit(jobject activity);   // 单参数 = Activity 的 raw jobject
 *
 * 设计约束：
 *   1) 本机 bionic 头文件不全（dlfcn.h 缺失）→ 自带声明，不 include 任何头。
 *   2) 分两阶段：先只「解析符号」（安全），再由 UI 显式触发「真调用」（可能崩）。
 *      符合项目 VD3 原则「提示不代操作」。
 *   3) 返回值编码为位掩码，由 Java 侧翻译成文字 —— 避免手写 JNI 函数表
 *      （NewStringUTF 需硬编码表索引 167，脆弱易错，刻意不用）。
 *
 * 编译（设备端，clang target 已是 aarch64-unknown-linux-android24）：
 *   clang -shared -fPIC -nostdlib -o libhvprobe.so hvprobe.c -ldl -llog
 */

typedef void* JNIEnv;
typedef void* jclass;
typedef void* jobject;

/* ---- Android bionic 常量（自声明，无可 include 的头）---- */
#define RTLD_NOW          2
#define RTLD_GLOBAL       0x00100
#define ANDROID_LOG_INFO  4
#define ANDROID_LOG_ERROR 6

extern void* dlopen(const char* filename, int flag);
extern void* dlsym(void* handle, const char* symbol);
extern char* dlerror(void);
extern int __android_log_print(int prio, const char* tag, const char* fmt, ...);
extern int gettid(void);   /* bionic：返回当前线程 tid */

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  "hvprobe", __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "hvprobe", __VA_ARGS__)

/* 定位 chain+0x10 由哪个 API 填充 */
static void dump_chain10(const char* where, void* chain) {
    unsigned int* c = (unsigned int*)chain;
    LOGI("  chain+0x10 @ %s = %08x %08x", where, c[4], c[5]);
}


/* ---- 关心的符号表：顺序即位掩码位序 ---- */
static const char* kSymbols[] = {
    "hvrInit",                    /* bit 0  —— 本次核心 */
    "hvrDeinit",                  /* bit 1 */
    "hvrRenderStart",             /* bit 2 */
    "hvrRenderSubmitFrame",       /* bit 3 */
    "hvrGetHelmetInfo",           /* bit 4 */
    "hvrTrackingStart",           /* bit 5 */
    "hvrTrackingGetPosture",      /* bit 6 */
    "hvrTrackingSetOrientation",  /* bit 7  —— Route D 注入自算姿态 */
    "hvrSetProperty",             /* bit 8 */
    "hvrGetProperty"              /* bit 9 */
};
#define NSYMS ((int)(sizeof(kSymbols) / sizeof(kSymbols[0])))

static void* g_handle      = 0;
static void* g_syms[16]    = {0};
static int   g_resolvedMask = 0;
static void* g_chain       = 0;   /* hvrSwapChainCreate 返回的 VrSwapChain* */

/* ============================================================================
 * 最小 EGL 上下文（pbuffer）
 *
 * 为什么必须有：实测 `hvrSwapChainBeginRenderView` 在**无 GL 上下文**时
 * SIGSEGV（fault read @ heap）。而华为自家 `HVR_InitRenderThread` 的顺序是
 * `AttachCurrentThread → initGLExtFunctionPointer`，即**先有上下文再初始化 GL 扩展**。
 * ⇒ 必须在同一线程先 make current，再走 hvrInit/swapchain 链路。
 *
 * -nostdlib + 无 bionic 头 ⇒ 全部自声明。链接需 `-lEGL -lGLESv2`。
 * ========================================================================== */

typedef void* EGLDisplay;
typedef void* EGLConfig;
typedef void* EGLContext;
typedef void* EGLSurface;

extern EGLDisplay eglGetDisplay(void* native_display);
extern unsigned int eglInitialize(EGLDisplay dpy, int* major, int* minor);
extern unsigned int eglChooseConfig(EGLDisplay dpy, const int* attribs, EGLConfig* configs,
                                    int config_size, int* num_config);
extern EGLContext eglCreateContext(EGLDisplay dpy, EGLConfig cfg, EGLContext share,
                                   const int* attribs);
extern EGLSurface eglCreatePbufferSurface(EGLDisplay dpy, EGLConfig cfg, const int* attribs);
extern EGLSurface eglCreateWindowSurface(EGLDisplay dpy, EGLConfig cfg, void* native_window,
                                         const int* attribs);
extern unsigned int eglMakeCurrent(EGLDisplay dpy, EGLSurface draw, EGLSurface read,
                                   EGLContext ctx);
extern unsigned int eglSwapBuffers(EGLDisplay dpy, EGLSurface surf);
extern const char* eglQueryString(EGLDisplay dpy, int name);

#define EGL_DEFAULT_DISPLAY        ((void*)0)
#define EGL_NO_CONTEXT             ((void*)0)
#define EGL_NO_SURFACE             ((void*)0)
#define EGL_SURFACE_TYPE           0x3033
#define EGL_PBUFFER_BIT            0x0001
#define EGL_WINDOW_BIT             0x0004
#define EGL_RENDERABLE_TYPE        0x3040
#define EGL_OPENGL_ES2_BIT         0x0004
#define EGL_RED_SIZE               0x3024
#define EGL_GREEN_SIZE             0x3023
#define EGL_BLUE_SIZE              0x3022
#define EGL_ALPHA_SIZE             0x3021
#define EGL_WIDTH                  0x3057
#define EGL_HEIGHT                 0x3056
#define EGL_NONE                   0x3038
#define EGL_VENDOR                 0x3053
#define EGL_VERSION                0x3054
#define EGL_CONTEXT_CLIENT_VERSION 0x3098

static EGLDisplay g_dpy = 0;
static EGLContext g_ctx = 0;
static EGLSurface g_surf = 0;

/** @param nativeWindow 非 NULL ⇒ window surface（渲染目标 = 眼镜 window）；NULL ⇒ pbuffer。
 *  @return 0 成功；负数为失败阶段码。 */
static int egl_setup(void* nativeWindow) {
    int maj = 0, minor = 0, n = 0;
    int cfg_attr[13];
    int ctx_attr[3];
    int pb_attr[5];
    EGLConfig cfg;

    if (g_ctx) return 0;   /* 已建 */

    g_dpy = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    if (!g_dpy) { LOGE("egl: eglGetDisplay 失败"); return -1; }
    if (!eglInitialize(g_dpy, &maj, &minor)) { LOGE("egl: eglInitialize 失败"); return -2; }
    LOGI("egl: initialized %d.%d  vendor=%s  version=%s", maj, minor,
         eglQueryString(g_dpy, EGL_VENDOR), eglQueryString(g_dpy, EGL_VERSION));

    cfg_attr[0]  = EGL_SURFACE_TYPE;
    cfg_attr[1]  = nativeWindow ? EGL_WINDOW_BIT : EGL_PBUFFER_BIT;
    cfg_attr[2]  = EGL_RENDERABLE_TYPE; cfg_attr[3]  = EGL_OPENGL_ES2_BIT;
    cfg_attr[4]  = EGL_RED_SIZE;        cfg_attr[5]  = 8;
    cfg_attr[6]  = EGL_GREEN_SIZE;      cfg_attr[7]  = 8;
    cfg_attr[8]  = EGL_BLUE_SIZE;       cfg_attr[9]  = 8;
    cfg_attr[10] = EGL_ALPHA_SIZE;      cfg_attr[11] = 8;
    cfg_attr[12] = EGL_NONE;

    if (!eglChooseConfig(g_dpy, cfg_attr, &cfg, 1, &n) || n < 1) {
        LOGE("egl: eglChooseConfig 无可用配置 (n=%d)", n);
        return -3;
    }

    /* ⚠️ ES3（不是 ES2）：libvrsdk 的 DT_NEEDED 是 **libGLESv3**，
       且 BeginRenderView 内部报 GL_INVALID_ENUM（1280）—— 典型「ES2 上下文不支持所调枚举」。 */
    ctx_attr[0] = EGL_CONTEXT_CLIENT_VERSION; ctx_attr[1] = 3; ctx_attr[2] = EGL_NONE;
    g_ctx = eglCreateContext(g_dpy, cfg, EGL_NO_CONTEXT, ctx_attr);
    if (!g_ctx) { LOGE("egl: eglCreateContext 失败"); return -4; }

    if (nativeWindow) {
        g_surf = eglCreateWindowSurface(g_dpy, cfg, nativeWindow, 0);
        if (!g_surf) { LOGE("egl: eglCreateWindowSurface 失败"); return -5; }
        LOGI("egl: window surface 已建（渲染目标 = 眼镜 window）");
    } else {
        pb_attr[0] = EGL_WIDTH;  pb_attr[1] = 1080;
        pb_attr[2] = EGL_HEIGHT; pb_attr[3] = 1080;
        pb_attr[4] = EGL_NONE;
        g_surf = eglCreatePbufferSurface(g_dpy, cfg, pb_attr);
        if (!g_surf) { LOGE("egl: eglCreatePbufferSurface 失败"); return -5; }
    }

    if (!eglMakeCurrent(g_dpy, g_surf, g_surf, g_ctx)) {
        LOGE("egl: eglMakeCurrent 失败");
        return -6;
    }
    LOGI("egl: ES3 context 已 make current（%s, 线程 %d）",
         nativeWindow ? "window" : "pbuffer", gettid());
    return 0;
}

/**
 * 阶段 1（安全）：dlopen libvrsdk + 解析全部关心符号。
 * 返回：>=0 → 符号命中位掩码；<0 → 胶水内部错误码。
 */
int Java_com_vrglass_hv_Probe_nativeResolve(JNIEnv* env, jclass cls) {
    (void)env; (void)cls;
    int i;

    if (!g_handle) {
        g_handle = dlopen("libvrsdk.so", RTLD_NOW | RTLD_GLOBAL);
    }
    if (!g_handle) {
        const char* e = dlerror();
        LOGE("dlopen(libvrsdk.so) FAILED: %s", e ? e : "(null)");
        return -1001;
    }
    LOGI("dlopen(libvrsdk.so) OK, handle=%p", g_handle);

    g_resolvedMask = 0;
    for (i = 0; i < NSYMS; i++) {
        g_syms[i] = dlsym(g_handle, kSymbols[i]);
        if (g_syms[i]) {
            g_resolvedMask |= (1 << i);
            LOGI("  dlsym OK  %s -> %p", kSymbols[i], g_syms[i]);
        } else {
            LOGI("  dlsym MISS %s", kSymbols[i]);
        }
    }
    LOGI("resolved mask = 0x%x (%d/%d)", g_resolvedMask, __builtin_popcount(g_resolvedMask), NSYMS);
    return g_resolvedMask;
}

/**
 * 阶段 2（有风险）：真调 hvrInit(activity)。
 * 返回：hvrInit 的原始返回码；<0 → 胶水内部错误码（-1003 未解析 / -1004 无 activity）。
 *
 * ⚠️ 仅由 UI 显式按钮触发。HvrFramework::Init 内部可能访问设备节点/服务，
 *    在非华为机上行为未知 —— 故不在 onCreate 里自动执行。
 */
int Java_com_vrglass_hv_Probe_nativeCallHvrInit(JNIEnv* env, jclass cls, jobject activity) {
    (void)env; (void)cls;
    int r;

    if (!g_syms[0]) {
        LOGE("nativeCallHvrInit: hvrInit 尚未解析（请先 nativeResolve）");
        return -1003;
    }
    if (!activity) {
        LOGE("nativeCallHvrInit: activity == NULL（hvrInit 会报 'activity is null'）");
        return -1004;
    }
    LOGI("calling hvrInit(%p) ...", activity);
    r = ((int (*)(jobject))g_syms[0])(activity);
    LOGI("hvrInit returned %d", r);
    return r;
}

/**
 * 附带能力：把「我们算好的姿态」注入库内（Route D）。
 * 签名取自 EXP-HVPORT-2 的调用图取证：hvrTrackingSetOrientation 为本地轻量写操作。
 * x,y,z,w 为四元数（库输出格式实证为 [x,y,z,w]）。
 */
int Java_com_vrglass_hv_Probe_nativeSetOrientation(JNIEnv* env, jclass cls,
                                                   float x, float y, float z, float w) {
    (void)env; (void)cls;
    if (!g_syms[7]) return -1005;
    /* 真实签名待实测（可能是 (float,float,float,float) 或 (const float*)），
       先用四 float 版本试探；若崩溃说明签名不符，改用指针版本。 */
    return ((int (*)(float, float, float, float))g_syms[7])(x, y, z, w);
}

/* ============================================================================
 * 结构体布局探测（P4 续）
 *
 * 已知：几乎所有 hvr* API 都是**单指针参数**（EXP-HVPORT-2 的 arity 分析），
 *       即接受 in/out 结构体。结构体布局未知 → 本次用「零 buffer + dump」反推。
 *
 * 手法：调用 Get 语义的 API（只写不读），把内存内容 hex 打到 logcat，
 *       由「哪些字段被写入 + 值是否像分辨率/FOV/版本」反推字段偏移。
 * ========================================================================== */

#define BUF_SIZE 1024
static unsigned char g_buf[BUF_SIZE];

static void buf_zero(void) {
    int i;
    for (i = 0; i < BUF_SIZE; i++) g_buf[i] = 0;
}

/* 以 16 字节/行 dump 到 logcat（不依赖 snprintf/libc —— 本库是 -nostdlib 编的） */
static void buf_dump(const char* what, int nbytes) {
    int i;
    LOGI("---- dump %s (%d bytes) ----", what, nbytes);
    for (i = 0; i + 16 <= nbytes; i += 16) {
        unsigned int w0 = *(unsigned int*)(g_buf + i);
        unsigned int w1 = *(unsigned int*)(g_buf + i + 4);
        unsigned int w2 = *(unsigned int*)(g_buf + i + 8);
        unsigned int w3 = *(unsigned int*)(g_buf + i + 12);
        LOGI("  [%03d] %08x %08x %08x %08x", i, w0, w1, w2, w3);
    }
}

/**
 * 一条龙：hvrInit(activity) → hvrGetHelmetInfo(&buf) → dump buf。
 * 目的是同时确认「hvrInit 可重复调用」与「眼睛参数结构体布局」。
 *
 * 返回：hvrGetHelmetInfo 的返回码（<0 为胶水错误）。
 */
int Java_com_vrglass_hv_Probe_nativeProbeHelmet(JNIEnv* env, jclass cls, jobject activity) {
    int r;
    (void)env; (void)cls;

    if (!g_syms[0]) return -1003;             /* hvrInit */
    if (!g_syms[4]) return -1006;             /* hvrGetHelmetInfo 未解析 */

    r = ((int (*)(jobject))g_syms[0])(activity);
    LOGI("probeHelmet: hvrInit(activity) -> %d", r);
    if (r != 0) return r;

    buf_zero();
    r = ((int (*)(void*))g_syms[4])(g_buf);
    LOGI("probeHelmet: hvrGetHelmetInfo(buf) -> %d", r);
    buf_dump("hvrGetHelmetInfo", 256);
    return r;
}

/**
 * 探测 hvrSwapChainGetDefaultParams(&buf) —— 交换链参数结构体布局。
 * 需在 hvrInit + hvrRenderStart 之后调用（否则可能返回未初始化错误）。
 */
int Java_com_vrglass_hv_Probe_nativeProbeSwapchain(JNIEnv* env, jclass cls, jobject activity) {
    int r;
    (void)env; (void)cls;

    /* ⚠️ 顺序关键：必须先 make current，再 hvrInit ——
       因为 hvrInit 内部的 initGLExtFunctionPointer 需要在有上下文的线程上解析 GL 扩展。 */
    r = egl_setup(0);
    if (r != 0) {
        LOGE("probeSwapchain: EGL 初始化失败 (stage=%d) —— 中止链路", r);
        return -1100 + r;
    }

    if (!g_syms[0]) return -1003;
    if (!g_syms[2]) return -1007;             /* hvrRenderStart */

    r = ((int (*)(jobject))g_syms[0])(activity);
    LOGI("probeSwapchain: hvrInit -> %d", r);
    if (r != 0) return r;

    /* 华为自带的显示入口：HvrFramework::GetVirtualDisplaySurface(ANativeWindow**)
       —— 若它能自己拿到 Surface，我们就不必搭 Presentation（EXP-HVPORT-2 追踪到的现成 API）。 */
    {
        static void* (*getInst)(void);
        static int (*getVDS)(void*, void**);
        if (!getInst) getInst = (void* (*)(void))dlsym(g_handle, "_ZN12HvrFramework11GetInstanceEv");
        if (!getVDS)  getVDS  = (int (*)(void*, void**))dlsym(
                g_handle, "_ZN12HvrFramework24GetVirtualDisplaySurfaceEPP13ANativeWindow");
        if (getInst && getVDS) {
            void* fw = getInst();
            void* win = 0;
            int rc;
            LOGI("probeSwapchain: HvrFramework::GetInstance() = %p", fw);
            rc = getVDS(fw, &win);
            LOGI("probeSwapchain: GetVirtualDisplaySurface(&win) -> rc=%d  win=%p", rc, win);
        } else {
            LOGE("probeSwapchain: GetInstance(%p) / GetVirtualDisplaySurface(%p) 解析失败",
                 (void*)getInst, (void*)getVDS);
        }
    }

    /* 暂不调 hvrRenderStart（其参数语义未知，贸然调用风险高）；
       GetDefaultParams 顾名思义只取默认值，应无需 render start。 */
    buf_zero();
    /* hvrSwapChainGetDefaultParams 尚未加入 kSymbols，此处用 dlsym 现取 */
    {
        static int (*getDef)(void*);
        if (!getDef) getDef = (int (*)(void*))dlsym(g_handle, "hvrSwapChainGetDefaultParams");
        if (!getDef) { LOGE("hvrSwapChainGetDefaultParams 未找到"); return -1008; }
        r = getDef(g_buf);
        LOGI("probeSwapchain: hvrSwapChainGetDefaultParams(buf) -> %d", r);
        buf_dump("hvrSwapChainGetDefaultParams", 256);
    }

    /* 用「库自己给的默认参数」直接试创建。
       ⚠️ 返回类型是【指针】：反汇编显示末尾为 `mov x0,x20`，x20 = operator new(176)
          的结果 ⇒ `VrSwapChain*`；失败路径返回 6。之前误用 int 声明会截断成负数。 */
    {
        static void* (*createFn)(void*);
        void* chain;
        if (!createFn) createFn = (void* (*)(void*))dlsym(g_handle, "hvrSwapChainCreate");
        if (!createFn) { LOGE("hvrSwapChainCreate 未找到"); return -1009; }
        chain = createFn(g_buf);
        if (chain) dump_chain10("afterCreate", chain);
        LOGI("probeSwapchain: hvrSwapChainCreate(defaultParams) -> %p", chain);
        if ((long)chain == 6L) {
            LOGE("probeSwapchain: create 返回 6 = 参数校验失败（见 VrSwapChain 日志）");
            return -1010;
        }
        LOGI("probeSwapchain: create 返回非错误码 ⇒ 已拿到 VrSwapChain*（未验证是否可渲染）");
        g_chain = chain;

        /* 下一环：取图像。若库要求 GL 上下文，这里会失败/崩 —— 那就是加 EGL 的信号。 */
        {
            static int (*getImg)(void*, void*);
            unsigned char img[128];
            int i, rc;
            for (i = 0; i < 128; i++) img[i] = 0;
            if (!getImg) getImg = (int (*)(void*, void*))dlsym(g_handle, "hvrSwapChainGetImage");
            if (!getImg) { LOGE("hvrSwapChainGetImage 未找到"); return -1011; }
            rc = getImg(chain, img);
            LOGI("probeSwapchain: hvrSwapChainGetImage(chain,&img) -> %d", rc);
            for (i = 0; i + 16 <= 64; i += 16) {
                LOGI("  img[%03d] %08x %08x %08x %08x", i,
                     *(unsigned int*)(img + i),     *(unsigned int*)(img + i + 4),
                     *(unsigned int*)(img + i + 8), *(unsigned int*)(img + i + 12));
            }
        }
        /* 下一环：Begin/EndRenderView —— 很可能要求 GL 上下文；
           若这里崩，就是「必须自建 EGL 上下文」的实证。 */
        {
            /* 反汇编显示内部调用 `VrSwapChain::beginRenderView(int)`：
               ⇒ 本函数很可能还有第 2 个参数（眼睛索引）。此前只传 chain，
                 w1 是垃圾值 → 越界读 → SIGSEGV。AArch64 多传参数无害，补上试。 */
            static int (*beginRV)(void*, int);
            static int (*endRV)(void*, int);
            int rb, re;
            if (!beginRV) beginRV = (int (*)(void*, int))dlsym(g_handle, "hvrSwapChainBeginRenderView");
            if (!endRV)   endRV   = (int (*)(void*, int))dlsym(g_handle, "hvrSwapChainEndRenderView");
            if (beginRV) {
                rb = beginRV(chain, 0);
                LOGI("probeSwapchain: hvrSwapChainBeginRenderView(chain, 0) -> %d", rb);
            } else { LOGE("hvrSwapChainBeginRenderView 未找到"); }
            if (endRV) {
                re = endRV(chain, 0);
                LOGI("probeSwapchain: hvrSwapChainEndRenderView(chain, 0) -> %d", re);
            } else { LOGE("hvrSwapChainEndRenderView 未找到"); }
        }
        return (int)(long)chain;
    }
}

/* ============================================================================
 * 完整链路（P4 正题）：Java Surface → ANativeWindow → hvrRenderStart → swapchain
 *
 * 依据（EXP-HVPORT-2 续）：
 *   · libvrsdk 自带 EGL 全套 + ScreenControl，Surface 必须由 app 提供
 *     （`GetVirtualDisplaySurface` 只说"取"，实测 rc=1/win=NULL）——这是 Android 权限模型决定的。
 *   · `hvrRenderStart(x0)` 三次读 `[x0+0]` ⇒ x0 是对象指针，最可能是 `ANativeWindow*`。
 *   · 必须先有 window 再建 swapchain，否则 `beginRenderView` 解引用 NULL 崩溃。
 * ========================================================================== */

extern void* ANativeWindow_fromSurface(JNIEnv* env, jobject surface);
extern int setenv(const char* name, const char* value, int overwrite);

/* ============================================================================
 * OpenXR loader↔runtime 协商结构（标准协议，见 openxr_loader_negotiation.h）
 *
 * libvrsdk 只导出 `xrNegotiateLoaderRuntimeInterface` + `xrShutdown`，
 * 其余 xr* API（xrCreateInstance 等）都由协商返回的 getInstanceProcAddr 提供
 * ⇒ 这是**合规 OpenXR runtime**，走标准路径就不必逆向任何私有结构体。
 * ========================================================================== */

/* XrLoaderInterfaceStructs: LOADER_INFO=1, RUNTIME_REQUEST=3 */
typedef struct {
    unsigned int structType;          /* 1 */
    unsigned int structVersion;       /* 1 */
    unsigned long long structSize;
    unsigned int minInterfaceVersion;
    unsigned int maxInterfaceVersion;
    unsigned long long minApiVersion; /* XrVersion: major<<48|minor<<32|patch */
    unsigned long long maxApiVersion;
} XrNegotiateLoaderInfo_t;

typedef struct {
    unsigned int structType;          /* 3 */
    unsigned int structVersion;       /* 1 */
    unsigned long long structSize;
    unsigned int runtimeInterfaceVersion;
    unsigned long long runtimeApiVersion;
    void* getInstanceProcAddr;
} XrNegotiateRuntimeRequest_t;

typedef int (*PFN_negotiate)(const XrNegotiateLoaderInfo_t*, XrNegotiateRuntimeRequest_t*);

/* xrGetInstanceProcAddr 是**三参数**（instance, name, out_fn）—— 标准签名 */
typedef int (*PFN_xrGetInstanceProcAddr)(void* instance, const char* name, void** fn);

/* XrInstanceCreateInfoAndroidKHR —— 带 applicationVM/Activity，非华为机必需 */
typedef struct {
    int type;                 /* 1000009001 */
    const void* next;
    void* applicationVM;
    void* applicationActivity;
} XrInstanceCreateInfoAndroidKHR_t;

/* XrLoaderInitInfoAndroidKHR —— Android 上 xrInitializeLoaderKHR 的入参（loader 层，instance=NULL 时调用） */
typedef struct {
    int type;                 /* 1000009000 */
    const void* next;
    void* applicationVM;
    void* applicationContext;
} XrLoaderInitInfoAndroidKHR_t;

/* XrInstanceCreateInfo（按 Khronos 标准字段顺序/宽度展开 applicationInfo）
   ⚠️ 两处此前写错：createFlags 是 XrFlags64(8字节) 而非 4；
      且 enabledApiLayerNames 在 enabledExtensionNames【之前】。 */
typedef struct {
    int type;                                 /* 35 */
    const void* next;
    unsigned long long createFlags;            /* XrInstanceCreateFlags = uint64 */
    const char* const* enabledApiLayerNames;
    unsigned int enabledApiLayerCount;
    const char** enabledExtensionNames;
    unsigned int enabledExtensionCount;
    char applicationName[128];
    unsigned int applicationVersion;
    unsigned long long apiVersion;
} XrInstanceCreateInfo_t;

/* JNIEnv 函数表：索引 219 = GetJavaVM（JNI 规范固定顺序） */
typedef struct { void* f[256]; } JNITable_t;

static void* jni_get_java_vm(JNIEnv* env) {
    JNITable_t* t;
    int (*GetJavaVM)(JNIEnv*, void**);
    void* vm = 0;
    if (!env) return 0;
    t = *(JNITable_t**)env;
    if (!t) return 0;
    GetJavaVM = (int (*)(JNIEnv*, void**))t->f[219];
    if (!GetJavaVM) { LOGE("jni: 函数表[219] 为空"); return 0; }
    GetJavaVM(env, &vm);
    return vm;
}

/* 最小 GL 调用（验证「渲染目标是否就是库正在用的上下文」） */
extern void glViewport(int x, int y, int w, int h);
extern void glClearColor(float r, float g, float b, float a);
extern void glClear(unsigned int mask);
extern unsigned int glGetError(void);
extern const unsigned char* glGetString(unsigned int name);
#define GL_VENDOR_GL     0x1F00
#define GL_RENDERER_GL   0x1F01
#define GL_VERSION_GL    0x1F02
#define GL_EXTENSIONS_GL 0x1F03
extern void* eglGetCurrentContext(void);
extern void* eglGetCurrentSurface(int readdraw);
#define GL_COLOR_BUFFER_BIT 0x00004000u
#define EGL_DRAW 0x3059
#define EGL_READ 0x305A


int Java_com_vrglass_hv_Probe_nativeFullChain(JNIEnv* env, jclass cls,
                                              jobject activity, jobject surface) {
    void* win;
    void* chain;
    int rc;
    (void)cls;

    /* 华为 OpenXR loader 靠 openxr/android_runtime_manifest.json 找 runtime，
       本机无此文件 ==> 统一报 -4。用标准环境变量把 manifest 位置告诉它。 */
    setenv("XR_RUNTIME_JSON",
           "/data/data/com.vrglass.hv/files/android_runtime_manifest.json", 1);
    LOGI("fullchain: XR_RUNTIME_JSON -> app files dir");

    /* 结论（20:15 对照实验）：**库不自管 EGL** ——
       不建自建上下文时 `BeginRenderView` 立刻 SIGSEGV(@NULL)。
       ⇒ 渲染线程必须自带 GL 上下文；恢复自建。 */
    /* 顺序关键：**先拿 window，再用该 window 建 EGL 上下文** ——
       库要往这块 window 上渲染；用离屏 pbuffer 时它内部 GL 调用会报 GL_INVALID_ENUM(1280)。 */
    win = ANativeWindow_fromSurface(env, surface);
    LOGI("fullchain: ANativeWindow_fromSurface -> %p", win);
    if (!win) { LOGE("fullchain: Surface 转 ANativeWindow 失败"); return -1020; }

    if (egl_setup(win) != 0) LOGE("fullchain: EGL(window surface) 未就绪");

    /* 诊断：库的 initGLExtFunctionPointer 靠 glGetString+strstr+eglGetProcAddress 取指针，
       所以先确认我们给的上下文对它而言是否「健康」。 */
    {
        const char* gv = (const char*)glGetString(GL_VERSION_GL);
        const char* gr = (const char*)glGetString(GL_RENDERER_GL);
        const char* ge = (const char*)glGetString(GL_EXTENSIONS_GL);
        int n = 0;
        if (ge) { while (ge[n]) n++; }
        LOGI("fullchain: GL_VERSION=%s", gv ? gv : "(null)");
        LOGI("fullchain: GL_RENDERER=%s", gr ? gr : "(null)");
        LOGI("fullchain: GL_EXTENSIONS len=%d", n);
    }

    if (!g_syms[0]) return -1003;
    rc = ((int (*)(jobject))g_syms[0])(activity);
    LOGI("fullchain: hvrInit -> %d", rc);
    if (rc != 0) return rc;

    /* ★ 华为自带 loader 矩阵测试：3 个 apiVersion × 有无 android next 结构，
       一次运行收敛可能性（-4 到底是版本还是结构）。 */
    {
        void* lh = dlopen("libxr_loader.so", RTLD_NOW | RTLD_GLOBAL);
        LOGI("fullchain: dlopen(libxr_loader.so) -> %p %s", lh, lh ? "" : dlerror());
        if (lh) {
            typedef int (*PFN_ci)(const XrInstanceCreateInfo_t*, void**);
            PFN_ci ci2 = (PFN_ci)dlsym(lh, "xrCreateInstance");
            LOGI("fullchain: [LOADER] xrCreateInstance fn = %p", (void*)ci2);
            /* ⚠️ Android loader 必须先把「runtime 在哪 + Context」告诉它，
               否则 xrCreateInstance 只会统一报 -4。这一步问的是【loader】的入口。 */
            {
                typedef int (*PFN_initLoader)(const XrLoaderInitInfoAndroidKHR_t*);
                PFN_initLoader il = (PFN_initLoader)dlsym(lh, "xrInitializeLoaderKHR");
                LOGI("fullchain: [LOADER] xrInitializeLoaderKHR fn = %p", (void*)il);
                if (il) {
                    XrLoaderInitInfoAndroidKHR_t lii;
                    int k, lr;
                    for (k = 0; k < (int)sizeof(lii); k++) ((unsigned char*)&lii)[k] = 0;
                    lii.type = 1000009000;
                    lii.applicationVM = jni_get_java_vm(env);
                    lii.applicationContext = (void*)activity;
                    lr = il(&lii);
                    LOGI("fullchain: [LOADER] xrInitializeLoaderKHR -> %d", lr);
                }
            }
            if (ci2) {
                static const char* exts[2];
                unsigned long long vers[3];
                void* vm = jni_get_java_vm(env);
                int vi, un;
                exts[0] = "XR_KHR_android_create_instance";
                exts[1] = "XR_KHR_opengl_es_enable";
                vers[0] = ((unsigned long long)1 << 48) | 26ULL;   /* 1.0.26 = XR_CURRENT_API_VERSION */
                vers[1] = ((unsigned long long)1 << 48) | 3ULL;    /* 1.0.3  */
                vers[2] = ((unsigned long long)1 << 48);           /* 1.0.0  */

                for (un = 1; un >= 0; un--) {
                    for (vi = 0; vi < 3; vi++) {
                        XrInstanceCreateInfoAndroidKHR_t aci;
                        XrInstanceCreateInfo_t ci;
                        int k;
                        void* inst = 0;
                        int cr;
                        for (k = 0; k < (int)sizeof(aci); k++) ((unsigned char*)&aci)[k] = 0;
                        aci.type = 1000009001;
                        aci.applicationVM = vm;
                        aci.applicationActivity = (void*)activity;
                        for (k = 0; k < (int)sizeof(ci); k++) ((unsigned char*)&ci)[k] = 0;
                        {
                            const char* nm = "GlassTheaterHV";
                            int k2 = 0;
                            while (nm[k2] != 0 && k2 < 127) { ci.applicationName[k2] = nm[k2]; k2++; }
                        }
                        ci.type = 35;
                        ci.next = un ? &aci : 0;
                        ci.enabledExtensionNames = exts;
                        ci.enabledExtensionCount = 2;
                        ci.applicationVersion = 1;
                        ci.apiVersion = vers[vi];
                        cr = ci2(&ci, &inst);
                        LOGI("fullchain: [LOADER] ver=0x%llx next=%d -> %d inst=%p",
                             vers[vi], un, cr, inst);
                        if (cr == 0) { un = -1; break; }   /* 成功就跳出两层 */
                    }
                }
            }
        }
    }

    /* ---- OpenXR runtime 探测：标准协商协议（不依赖任何逆向结论） ---- */
    {
        static PFN_negotiate neg;
        XrNegotiateLoaderInfo_t li;
        XrNegotiateRuntimeRequest_t rr;
        int i, nrc = -999;

        if (!neg) neg = (PFN_negotiate)dlsym(g_handle, "xrNegotiateLoaderRuntimeInterface");
        if (!neg) {
            LOGE("fullchain: xrNegotiateLoaderRuntimeInterface 未解析");
        } else {
            li.structType = 1;
            li.structVersion = 1;
            li.structSize = sizeof(li);
            li.minInterfaceVersion = 1;
            li.maxInterfaceVersion = 1;
            li.minApiVersion = (unsigned long long)1 << 48;                     /* 1.0.0 */
            li.maxApiVersion = ((unsigned long long)1 << 48) | (26ULL << 32);   /* 1.26.0 */
            for (i = 0; i < (int)sizeof(rr); i++) ((unsigned char*)&rr)[i] = 0;
            rr.structType = 3;                /* RUNTIME_REQUEST */
            rr.structVersion = 1;
            rr.structSize = sizeof(rr);
            nrc = neg(&li, &rr);
            LOGI("fullchain: xrNegotiate -> %d  runtimeInterfaceVersion=%u  apiVersion=0x%llx  gipa=%p",
                 nrc, rr.runtimeInterfaceVersion, rr.runtimeApiVersion, rr.getInstanceProcAddr);

            /* 拿到 gipa 就试着创建 instance（标准 OpenXR，非华为机需 android 扩展带 VM+Activity） */
            if (nrc == 0 && rr.getInstanceProcAddr) {
                PFN_xrGetInstanceProcAddr gipa = (PFN_xrGetInstanceProcAddr)rr.getInstanceProcAddr;
                typedef int (*PFN_xrCreateInstance)(const XrInstanceCreateInfo_t*, void**);
                PFN_xrCreateInstance createInstance = 0;
                XrInstanceCreateInfoAndroidKHR_t aci;
                XrInstanceCreateInfo_t ci;
                void* vm = jni_get_java_vm(env);
                static const char* exts[2];
                int xrc;

                /* 先问 runtime：支持哪些实例扩展？（决定用 android_create_instance 还是别的路径） */
                {
                    typedef int (*PFN_xrEnumExt)(const char*, unsigned int, unsigned int*, void*);
                    PFN_xrEnumExt enumExt = 0;
                    int gr = gipa(0, "xrEnumerateInstanceExtensionProperties", (void**)&enumExt);
                    LOGI("fullchain: gipa(xrEnumerateInstanceExtensionProperties) -> %d fn=%p",
                         gr, (void*)enumExt);
                    if (enumExt) {
                        unsigned int cnt = 0;
                        int er = enumExt(0, 0, &cnt, 0);
                        LOGI("fullchain: ext count -> %d cnt=%u", er, cnt);
                        if (er == 0 && cnt > 0 && cnt <= 32) {
                            static unsigned char ebuf[32 * 152];   /* XrExtensionProperties = 152B */
                            unsigned int j;
                            for (j = 0; j < cnt * 152u; j++) ebuf[j] = 0;
                            for (j = 0; j < cnt; j++) {
                                *(int*)(ebuf + j * 152) = 2;       /* XR_TYPE_EXTENSION_PROPERTIES */
                            }
                            er = enumExt(0, cnt, &cnt, ebuf);
                            LOGI("fullchain: ext enumerate -> %d", er);
                            for (j = 0; j < cnt; j++) {
                                LOGI("fullchain:   ext[%u] = %s (v%u)", j,
                                     (const char*)(ebuf + j * 152 + 16),
                                     *(unsigned int*)(ebuf + j * 152 + 144));
                            }
                        }
                    }
                }

                xrc = gipa(0, "xrCreateInstance", (void**)&createInstance);
                LOGI("fullchain: gipa(xrCreateInstance) -> %d  fn=%p  javaVM=%p  activity=%p",
                     xrc, (void*)createInstance, vm, (void*)activity);

                /* ⚠️ Android 上必须先初始化 loader（XR_KHR_loader_init_android），
                   否则 xrCreateInstance 直接 XR_ERROR_INITIALIZATION_FAILED(-1)。 */
                {
                    typedef int (*PFN_xrInitializeLoaderKHR)(const XrLoaderInitInfoAndroidKHR_t*);
                    PFN_xrInitializeLoaderKHR initLoader = 0;
                    int gr = gipa(0, "xrInitializeLoaderKHR", (void**)&initLoader);
                    LOGI("fullchain: gipa(xrInitializeLoaderKHR) -> %d  fn=%p", gr, (void*)initLoader);
                    if (initLoader) {
                        XrLoaderInitInfoAndroidKHR_t lii;
                        int k, lr;
                        for (k = 0; k < (int)sizeof(lii); k++) ((unsigned char*)&lii)[k] = 0;
                        lii.type = 1000009000;   /* XR_TYPE_LOADER_INIT_INFO_ANDROID_KHR */
                        lii.applicationVM = vm;
                        lii.applicationContext = (void*)activity;
                        lr = initLoader(&lii);
                        LOGI("fullchain: xrInitializeLoaderKHR -> %d", lr);
                    }
                }

                if (xrc == 0 && createInstance) {
                    int k;
                    exts[0] = "XR_KHR_android_create_instance";
                    exts[1] = "XR_KHR_opengl_es_enable";

                    for (k = 0; k < (int)sizeof(aci); k++) ((unsigned char*)&aci)[k] = 0;
                    aci.type = 1000009001;      /* XR_TYPE_INSTANCE_CREATE_INFO_ANDROID_KHR */
                    aci.applicationVM = vm;
                    aci.applicationActivity = (void*)activity;

                    for (k = 0; k < (int)sizeof(ci); k++) ((unsigned char*)&ci)[k] = 0;
                    {   /* applicationName 不能为空（标准要求非空） */
                        const char* nm = "GlassTheaterHV";
                        int k2 = 0;
                        while (nm[k2] != 0 && k2 < 127) { ci.applicationName[k2] = nm[k2]; k2++; }
                    }
                    ci.type = 35;               /* XR_TYPE_INSTANCE_CREATE_INFO */
                    ci.next = &aci;
                    ci.enabledExtensionNames = exts;
                    ci.enabledExtensionCount = 2;
                    ci.applicationVersion = 1;
                    ci.apiVersion = ((unsigned long long)1 << 48) | 3ULL;   /* 1.0.3 = (1<<48)|3，patch 在低位 */  /* 1.0.3：negotiate 报告的支持版本 */   /* 1.0.0 */

                    {
                        void* inst = 0;
                        int cr = createInstance(&ci, &inst);
                        LOGI("fullchain: xrCreateInstance -> %d  instance=%p", cr, inst);
                    }
                }
            }
        }
    }

    {
        static int (*rs)(void*);
        if (!rs) rs = (int (*)(void*))dlsym(g_handle, "hvrRenderStart");
        if (!rs) { LOGE("fullchain: hvrRenderStart 未解析"); return -1007; }
        LOGI("fullchain: hvrRenderStart(%p) ...", win);
        rc = rs(win);
        LOGI("fullchain: hvrRenderStart -> %d", rc);
    }

    /* 此时窗口已交给库，重建 swapchain 再试 beginRenderView */
    {
        void* (*getDef)(void*) = (void* (*)(void*))dlsym(g_handle, "hvrSwapChainGetDefaultParams");
        void* (*createFn)(void*) = (void* (*)(void*))dlsym(g_handle, "hvrSwapChainCreate");
        static int (*getImg)(void*, void*);
        static int (*beginRV)(void*, int);
        static int (*endRV)(void*, int);
        unsigned char img[128];
        int i;

        if (!getDef || !createFn) { LOGE("fullchain: swapchain 符号缺失"); return -1009; }

        for (i = 0; i < 1024; i++) g_buf[i] = 0;
        LOGI("fullchain: GetDefaultParams -> %p", getDef(g_buf));
        chain = createFn(g_buf);
        LOGI("fullchain: Create -> %p", chain);
        if ((long)chain == 6L) return -1010;

        if (!getImg)  getImg  = (int (*)(void*, void*))dlsym(g_handle, "hvrSwapChainGetImage");
        if (!beginRV) beginRV = (int (*)(void*, int))dlsym(g_handle, "hvrSwapChainBeginRenderView");
        if (!endRV)   endRV   = (int (*)(void*, int))dlsym(g_handle, "hvrSwapChainEndRenderView");

        /* 清空遗留 GL 错误，才能精确归因（1280 到底是谁产生的） */
        while (glGetError() != 0) { }

        if (beginRV) {
            LOGI("fullchain: BeginRenderView(chain,0) ...");
            rc = beginRV(chain, 0);
        if (chain) dump_chain10("afterBegin", chain);
            LOGI("fullchain: BeginRenderView -> %d, glErr=%u", rc, glGetError());

            /* 假设：绑定之后才分配/暴露 buffer ⇒ GetImage 放到 Begin 之后 */
            if (getImg) {
                for (i = 0; i < 128; i++) img[i] = 0;
                LOGI("fullchain: GetImage(Begin 之后) -> %d", getImg(chain, img));
                LOGI("  img[000] %08x %08x %08x %08x",
                     *(unsigned int*)(img), *(unsigned int*)(img + 4),
                     *(unsigned int*)(img + 8), *(unsigned int*)(img + 12));
            }

            LOGI("fullchain: 当前 EGL ctx=%p draw=%p（自建的是 %p）",
                 eglGetCurrentContext(), eglGetCurrentSurface(EGL_DRAW), g_ctx);

            glViewport(0, 0, 3200, 1600);   /* 用眼镜真实尺寸，别被 1080 误导 */
            glClearColor(0.0f, 1.0f, 0.0f, 1.0f);   /* 换绿色（用户建议：更醒目） */
            glClear(GL_COLOR_BUFFER_BIT);
            LOGI("fullchain: glClear(绿) 完成, glErr=%u", glGetError());

            /* ⚠️ 关键补充：window surface 渲染后**必须 swap 才上屏** —— 之前漏了这一步。 */
            if (eglSwapBuffers(g_dpy, g_surf)) {
                LOGI("fullchain: eglSwapBuffers OK（应已在眼镜上看到绿色）");
            } else {
                LOGE("fullchain: eglSwapBuffers 失败, glErr=%u", glGetError());
            }
        }
        if (endRV) LOGI("fullchain: EndRenderView -> %d", endRV(chain, 0));
        if (chain) dump_chain10("afterEnd", chain);

        /* 可能漏掉的一环：符号表里有 `VrSwapChain::switchViewBuffer()`，
           对应导出 API `hvrSwapChainSwitch` —— 大概是「把刚画好的 buffer 切成前台」。 */
        {
            static int (*sw)(void*);
            if (!sw) sw = (int (*)(void*))dlsym(g_handle, "hvrSwapChainSwitch");
            if (!sw) { LOGE("fullchain: hvrSwapChainSwitch 未解析"); }
            else {
                LOGI("fullchain: hvrSwapChainSwitch(chain) ...");
                LOGI("fullchain: hvrSwapChainSwitch -> %d", sw(chain));
        if (chain) dump_chain10("afterSwitch", chain);
                /* timing C: Switch 之后 GetImage */
                { static int (*gi2)(void*,void*); unsigned char ic[128]; int q;
                  if(!gi2) gi2=(int(*)(void*,void*))dlsym(g_handle,"hvrSwapChainGetImage");
                  for(q=0;q<128;q++) ic[q]=0;
                  if(gi2){ LOGI("timing C (after switch): -> %d", gi2(chain, ic));
                           LOGI("  C img: %08x %08x %08x %08x",
                                *(unsigned int*)ic, *(unsigned int*)(ic+4), *(unsigned int*)(ic+8), *(unsigned int*)(ic+12)); } }
            }
        }

        /* 提交帧：反汇编显示失败返回 6，成功走 `mov x0,x19`（**指针**）——
           与 hvrSwapChainCreate 同一个坑：用 int 声明会把指针截断成负数。 */
        {
            static void* (*submit)(void*);
            void* rv;
            if (!submit) submit = (void* (*)(void*))dlsym(g_handle, "hvrRenderSubmitFrame");
            if (!submit) { LOGE("fullchain: hvrRenderSubmitFrame 未解析"); return -1012; }
            {
                static int (*getParams)(void*, void*);
                unsigned char pb[256];
                if (!getParams) getParams = (int (*)(void*, void*))dlsym(g_handle, "hvrSwapChainGetParams");
                if (getParams) {
                    for (i = 0; i < 256; i++) pb[i] = 0;
                    LOGI("fullchain: hvrSwapChainGetParams -> %d", getParams(chain, pb));
                    for (i = 0; i + 16 <= 64; i += 16) {
                        LOGI("  params[%03d] %08x %08x %08x %08x", i,
                             *(unsigned int*)(pb + i),     *(unsigned int*)(pb + i + 4),
                             *(unsigned int*)(pb + i + 8), *(unsigned int*)(pb + i + 12));
                    }
                }
            }
            /* timing D: 正确顺序 —— Switch 之后再取一次 image，看 chain 字段是否被填 */
            {
                static int (*gi3)(void*, void*);
                unsigned char idd[128];
                int q;
                if (!gi3) gi3 = (int (*)(void*, void*))dlsym(g_handle, "hvrSwapChainGetImage");
                for (q = 0; q < 128; q++) idd[q] = 0;
                if (gi3) {
                    LOGI("timing D (switch->getImage) -> %d", gi3(chain, idd));
                    LOGI("  D img: %08x %08x %08x %08x",
                         *(unsigned int*)idd, *(unsigned int*)(idd+4),
                         *(unsigned int*)(idd+8), *(unsigned int*)(idd+12));
                }
                {
                    unsigned int* c = (unsigned int*)chain;
                    LOGI("  chain after getImage: +0x10=%08x %08x  +0x90=%08x %08x",
                         c[4], c[5], c[0x24], c[0x25]);
                }
            }
            /* 实测：chain+0x10 没有任何 API 会填 => SubmitFrame 的参数不是 chain。
               按内部同样调 HVR::getHandle() 的线索，试候选对象。 */
            {
                static void* (*gh)(void);
                static void* (*gi)(void);
                void* cand[3];
                const char* nm[3];
                int ci;
                if (!gh) gh = (void* (*)(void))dlsym(g_handle, "_ZN3HVR9getHandleEv");
                if (!gi) gi = (void* (*)(void))dlsym(g_handle, "_ZN12HvrFramework11GetInstanceEv");
                cand[0] = chain;              nm[0] = "chain";
                cand[1] = gh ? gh() : 0;      nm[1] = "HVR::getHandle()";
                cand[2] = gi ? gi() : 0;      nm[2] = "HvrFramework::GetInstance()";
                for (ci = 0; ci < 3; ci++) {
                    static void* (*sub)(void*);
                    void* rv;
                    if (!cand[ci]) { LOGI("submit cand %s = NULL, skip", nm[ci]); continue; }
                    if (!sub) sub = (void* (*)(void*))dlsym(g_handle, "hvrRenderSubmitFrame");
                    rv = sub(cand[ci]);
                    LOGI("submit cand %s (%p) -> %p", nm[ci], cand[ci], rv);
                }
            }
            LOGI("fullchain: hvrRenderSubmitFrame(chain=%p) ...", chain);
            {
                unsigned int* c = (unsigned int*)chain;
                LOGI("fullchain: chain dwords (0x00..0x1F): %08x %08x %08x %08x | %08x %08x %08x %08x",
                     c[0], c[1], c[2], c[3], c[4], c[5], c[6], c[7]);
                LOGI("fullchain: chain dwords (0x90..0x9F): %08x %08x %08x %08x",
                     c[0x24], c[0x25], c[0x26], c[0x27]);
            }
            rv = submit(chain);
            LOGI("fullchain: hvrRenderSubmitFrame -> %p %s", rv,
                 ((long)rv == 6L) ? "(==6 失败)" : "(非 6 ⇒ 提交成功)");
        }
    }
    return 0;
}
