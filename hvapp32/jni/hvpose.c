/*
 * libhvpose —— 把眼镜 IMU 喂回**厂商自己的**运行时（libWalleDev 的眼镜设备链路）。
 *
 * ══ 为什么需要 ══
 *   原厂渲染的跟头链路是：内核 hwvr 薄中继 → /dev/hwvr1 → libWalleDev
 *     WalleCommon::ThreadLoop() → openDev()（sprintf "/dev/%s","hwvr1" → open）
 *       → handleGlassDeviceData()（poll 20ms + read(1024)）
 *         → Wallex::processImuEvent → ProcessDataImu → notifyDataRecv
 *           → 融合/预测 → present 的 ATW 用这个姿态
 *   hwvr 是华为内核里的 HID 子驱动，三星机上不存在 → 这条链在本机从来没跑起来
 *   （现场证据：HxrHelmet::getTrackedPose 刷 6374 次 "tracking not begin"，
 *     进程里也没有任何厂商设备线程，尽管 libWalleDev.so 已被 ImmServer 初始化）。
 *
 *   我们不去重写任何算法，只做两件"补数据"的事：
 *     ① 探测：厂商到底有没有去开 /dev/hwvr1（有 → 缺的只是数据；没有 → 缺的是激活调用）；
 *     ② 注入：把那个 fd 换成我们喂帧的管道，帧就是眼镜的**原始 60B HID 报文**
 *        （帧格式已实证与厂商解析器逐字段一致，见 imu_re/DELIVERY_帧格式与注入.md）。
 *
 * ══ 挂钩方式 ══
 *   只换 libWalleDev.so 自己的 .got.plt 槽（不碰 libc/其它库 → 只影响它的设备 I/O）：
 *     __open_2 0x32ca4   ioctl 0x32cac   close 0x32ce4   poll 0x32cf4   read 0x32cf8
 *   （vaddr 来自 ELF .rel.plt 实证；PLT 桩：openDev 0xdc5c / ThreadLoop 0xddb8 /
 *     activeDev 0xde0c / Walle::onStartGlass 0xde78 / Wallex::onStartGlass 0xded8）
 *   dl_iterate_phdr 取加载基址 → mprotect 页 RW → 换槽，原函数留底透传。
 *
 * ══ 探测态为什么必须透传 ══
 *   只有先看清厂商"开不开、开什么、后续 ioctl 要什么"，才知道该补哪一段；
 *   直接改成管道会把失败原因藏起来。
 */

typedef int jint;
typedef unsigned int uint32;
typedef unsigned long usize;
typedef long ssize;

extern void *dlopen(const char *filename, int flags);
extern void *dlsym(void *handle, const char *symbol);
extern char *dlerror(void);
extern int __android_log_print(int prio, const char *tag, const char *fmt, ...);
extern int mprotect(void *addr, unsigned long len, int prot);
extern int *__errno(void);
extern int fcntl(int fd, int cmd, int arg);
extern int close(int fd);

/* ELF32 的 dl_phdr_info 布局（bionic） */
struct dl_phdr_info {
    uint32 dlpi_addr;
    const char *dlpi_name;
    const void *dlpi_phdr;
    unsigned short dlpi_phnum;
};

extern int dl_iterate_phdr(int (*cb)(struct dl_phdr_info *, unsigned long, void *), void *data);

#define RTLD_NOW 2
#define LOGI 4
#define LOGE 6
#define TAG "HV32-POSE"

/* libWalleDev.so 内 .got.plt 槽的 vaddr（ELF .rel.plt 实证） */
#define GOT_OPEN2 0x00032ca4u
#define GOT_IOCTL 0x00032cacu
#define GOT_CLOSE 0x00032ce4u
#define GOT_POLL  0x00032cf4u
#define GOT_READ  0x00032cf8u
/* 存活探针：libWalleDev 高频调用 memset/memcpy。挂上它用来证明"GOT 换槽对这个库真的生效"，
 * 否则 open 计数为 0 无法区分"厂商没开设备"和"我们的钩子压根没被调用"。 */
#define GOT_MEMSET 0x00032ea8u

/* hidraw ioctl：与 /dev/hwvr1 的集合一致（RE 实证厂商就是这两条） */
#define HIDIOCGRAWINFO   0x80084803u /* 8B: u32 bustype + s16 vendor + s16 product */
#define HIDIOCGFEATURE16 0xC0104807u /* 16B feature report = 眼镜光学偏移 */

/* 眼镜身份：12d1:107e（HUAWEI GLASS HID，IMU 就在这条） */
#define GLASS_VID 0x12d1
#define GLASS_PID 0x107e

/* ── 原函数留底 ── */
static int (*g_open_2)(const char *path, int flags);
static int (*g_ioctl)(int fd, int req, void *arg);
static int (*g_close)(int fd);
static int (*g_poll)(void *fds, unsigned long n, int timeout);
static ssize (*g_read)(int fd, void *buf, usize count);
static void *(*g_memset)(void *s, int c, usize n);

/* ── 状态 ── */
static volatile int g_mode;          /* 0=只探测(全透传) 1=注入(重定向到我们的管道) */
static volatile int g_glass_fd = -1; /* 当前交给厂商的那个 fd（openDev 的返回值） */
static volatile int g_master_fd = -1;/* Java 管道读端（master）：每次 open 从它复制一个新 fd 给厂商 */
static volatile int g_opens, g_hwvr_opens, g_reads, g_polls, g_ioctls, g_frame_in, g_memsets;
static int g_log_open, g_log_ioctl, g_log_read, g_log_feat;
static unsigned char g_ioctl_seen[16];   /* 记下遇到过的 request，便于补伪造 */
static int g_ioctl_seen_n;

/* ── 小工具（-nostdlib，不引 string.h）── */
static int str_has(const char *s, const char *pat) {
    if (!s) {
        return 0;
    }
    for (int i = 0; s[i]; i++) {
        int j = 0;
        while (pat[j] && s[i + j] == pat[j]) {
            j++;
        }
        if (!pat[j]) {
            return 1;
        }
    }
    return 0;
}

static void log_ioctl_new(int req) {
    for (int i = 0; i < g_ioctl_seen_n; i++) {
        if ((int) g_ioctl_seen[i] == req) {
            return;
        }
    }
    if (g_ioctl_seen_n < 16) {
        g_ioctl_seen[g_ioctl_seen_n++] = (unsigned char) req;
        __android_log_print(LOGI, TAG, "ioctl 新 request: 0x%08x（先记下，注入时按厂商期望伪造）", req);
    }
}

/* 从 master 复制一个"高位且无 fdsan 归属标记"的 fd 交给厂商。
 * 为什么必须这样：
 *   ① 厂商的 WalleCommon::stopGlass() 用**裸 close()** 关这个 fd，而 Java 侧的
 *      ParcelFileDescriptor 会给 fd 打上 fdsan 归属标记 → 裸 close 直接触发 fdsan abort
 *      （实测 tombstone：'attempted to close fd 226 … actually owned by unique_fd'）；
 *   ② Java 的 createPipe 可能把管道放到 fd 0/1/2（本进程 stdio 被华为栈腾空过），
 *      而 GPU 驱动之类也会 close(0) → 必须挪到高位。
 * 每次 open 都给新副本，厂商 close 掉也不影响后续重试。 */
static int fresh_glass_fd(void) {
    int master = g_master_fd;
    if (master < 0) {
        return -1;
    }
    int fd = fcntl(master, 0 /*F_DUPFD*/, 200);
    if (fd < 0) {
        return -1;
    }
    static unsigned long long (*get_tag)(int);
    static void (*xchg_tag)(int, unsigned long long, unsigned long long);
    if (!get_tag) {
        get_tag = (unsigned long long (*)(int)) dlsym((void *) 0, "android_fdsan_get_owner_tag");
        xchg_tag = (void (*)(int, unsigned long long, unsigned long long))
                dlsym((void *) 0, "android_fdsan_exchange_owner_tag");
    }
    if (get_tag && xchg_tag) {
        unsigned long long t = get_tag(fd);
        if (t) {
            xchg_tag(fd, t, 0);
        }
    }
    return fd;
}

/* ── open:探测 + 注入重定向 ── */
static int my_open_2(const char *path, int flags) {
    g_opens++;
    if (str_has(path, "hwvr")) {
        g_hwvr_opens++;
        if (g_log_open < 8) {
            g_log_open++;
            __android_log_print(LOGI, TAG, "★ open(\"%s\", 0x%x) mode=%d —— 厂商设备链路真的在尝试打开",
                                path, flags, g_mode);
        }
        if (g_mode == 1) {
            int fd = fresh_glass_fd();
            if (fd >= 0) {
                g_glass_fd = fd;
                __android_log_print(LOGI, TAG,
                                    "   → 注入: 交给厂商我们喂帧的 fd=%d（高位无标记副本，裸 close 合法）", fd);
                return fd;
            }
            __android_log_print(LOGE, TAG, "   → 注入已开但还没有喂帧 master fd，本次仍走真实打开");
        }
    }
    return g_open_2(path, flags);
}

/* ── ioctl:注入态伪造厂商依赖的应答 ── */
static int my_ioctl(int fd, int req, void *arg) {
    g_ioctls++;
    log_ioctl_new(req);
    if (g_log_ioctl < 10) {
        g_log_ioctl++;
        __android_log_print(LOGI, TAG, "ioctl(fd=%d, req=0x%08x)%s", fd, req,
                            (fd >= 0 && fd == g_glass_fd) ? "  ← 眼镜 fd" : "");
    }
    if (g_mode == 1 && fd >= 0 && fd == g_glass_fd) {
        /* HIDIOCGFEATURE(len) = _IOWR('H',7,len) → dir=3 且 size 在 bits16..29
         *   0xC0044807 = 4B、0xC0104807 = 16B（实测厂商先问 4B 那条）。
         * 管道上没有真 feature → 记下它要的 report id，然后按"成功读了 len 字节"回答，
         * 看它接下来干什么（下一节需求会自己暴露出来）。 */
        if ((req & 0xC000FFFF) == (int) 0xC0004807 && arg) {   /* _IOWR('H',0x07,size)，任意 size */
            int len = (req >> 16) & 0x3FFF;
            unsigned char *p = (unsigned char *) arg;
            if (g_log_feat < 12) {
                g_log_feat++;
                __android_log_print(LOGI, TAG,
                                    "   → HIDIOCGFEATURE(%d): 厂商要的 report id=0x%02x，按成功回 %d 字节",
                                    len, p[0], len);
            }
            if (len == 16) {
                /* 16B = 眼镜光学偏移：真值就是这 4 个 float（华为机上实测的 16 字节原样） */
                float *f = (float *) arg;
                f[0] = 1.0f;
                f[1] = -5.0f;
                f[2] = -1.0f;
                f[3] = 6.0f;
                return len;
            }
            for (int i = 1; i < len; i++) {   /* 其它长度：保留 report id，载荷清零 */
                p[i] = 0;
            }
            return len;
        }
        if ((req & 0xC000FFFF) == (int) 0xC0004806 && arg) {   /* HIDIOCSFEATURE(size)：厂商下发命令 */
            int len = (req >> 16) & 0x3FFF;
            unsigned char *p = (unsigned char *) arg;
            if (g_log_feat < 6) {
                g_log_feat++;
                __android_log_print(LOGI, TAG,
                                    "   → HIDIOCSFEATURE(%d): 厂商写入 %02x %02x %02x %02x %02x …（按成功回 %d）",
                                    len, p[0], p[1], p[2], p[3], p[4], len);
            }
            return len;
        }
        if ((uint32) req == HIDIOCGRAWINFO && arg) {
            /* hidraw_devinfo{bustype u32, vendor s16, product s16} —— 厂商靠它认设备 */
            unsigned char *p = (unsigned char *) arg;
            p[0] = 3; p[1] = 0; p[2] = 0; p[3] = 0;                       /* BUS_USB */
            p[4] = (unsigned char) (GLASS_VID & 0xFF);
            p[5] = (unsigned char) ((GLASS_VID >> 8) & 0xFF);
            p[6] = (unsigned char) (GLASS_PID & 0xFF);
            p[7] = (unsigned char) ((GLASS_PID >> 8) & 0xFF);
            return 0;
        }
        __android_log_print(LOGI, TAG, "   → 未伪造的 ioctl 0x%08x 在管道上必然失败，返回 -1", req);
        return -1;
    }
    return g_ioctl(fd, req, arg);
}

/* ── read:注入态按 60B 一帧对齐返回（厂商解析器就是按 60B 步进）── */
static ssize my_read(int fd, void *buf, usize count) {
    g_reads++;
    if (g_log_read < 6) {
        g_log_read++;
        __android_log_print(LOGI, TAG, "read(fd=%d, n=%u)%s", fd, (unsigned) count,
                            (fd >= 0 && fd == g_glass_fd) ? "  ← 眼镜 fd" : "");
    }
    if (g_mode == 1 && fd >= 0 && fd == g_glass_fd) {
        if (count < 60) {
            return g_read(fd, buf, count);
        }
        unsigned char *p = (unsigned char *) buf;
        usize got = 0;
        while (got < 60) {
            ssize r = g_read(fd, p + got, 60 - got);
            if (r <= 0) {
                return got > 0 ? (ssize) got : r;
            }
            got += (usize) r;
        }
        g_frame_in++;
        return (ssize) got;   /* 一次一帧，边界干净 */
    }
    return g_read(fd, buf, count);
}

static int my_poll(void *fds, unsigned long n, int timeout) {
    g_polls++;
    return g_poll(fds, n, timeout);
}

/* 存活探针：只计数后透传（证明 GOT 换槽在这个库上真的生效） */
static void *my_memset(void *s, int c, usize n) {
    g_memsets++;
    return g_memset(s, c, n);
}

static int my_close(int fd) {
    if (fd >= 0 && fd == g_glass_fd) {
        __android_log_print(LOGI, TAG, "厂商 close(眼镜 fd=%d)（下次 open 再复制一个新的）", fd);
        g_glass_fd = -1;
    }
    return g_close(fd);
}

/* ── 装钩子 ── */
static int name_is_walledev(const char *path) {
    return str_has(path, "libWalleDev.so");
}

/* 把 base+vaddr 处的槽改成 fn，原值存 *save */
static int patch_slot(uint32 base, uint32 vaddr, void *fn, void **save) {
    void **slot = (void **) (base + vaddr);
    uint32 page = (uint32) slot & ~0xFFFu;
    if (mprotect((void *) page, 0x1000, 3 /* RW */) != 0) {
        __android_log_print(LOGE, TAG, "mprotect RW 失败 @0x%08x", page);
        return -1;
    }
    *save = *slot;
    *slot = fn;
    return 0;
}

static int phdr_cb(struct dl_phdr_info *info, unsigned long size, void *data) {
    (void) size;
    (void) data;
    if (!info->dlpi_name || !info->dlpi_name[0]) {
        return 0;
    }
    if (!name_is_walledev(info->dlpi_name)) {
        return 0;
    }
    uint32 base = info->dlpi_addr;
    int rc = 0;
    rc |= patch_slot(base, GOT_OPEN2, (void *) my_open_2, (void **) &g_open_2);
    rc |= patch_slot(base, GOT_IOCTL, (void *) my_ioctl, (void **) &g_ioctl);
    rc |= patch_slot(base, GOT_POLL, (void *) my_poll, (void **) &g_poll);
    rc |= patch_slot(base, GOT_READ, (void *) my_read, (void **) &g_read);
    rc |= patch_slot(base, GOT_CLOSE, (void *) my_close, (void **) &g_close);
    rc |= patch_slot(base, GOT_MEMSET, (void *) my_memset, (void **) &g_memset);
    __android_log_print(rc == 0 ? LOGI : LOGE, TAG,
                        "libWalleDev.so@0x%08x 挂钩 %s（open2/ioctl/poll/read/close + memset 存活探针）",
                        base, rc == 0 ? "成功" : "部分失败");
    return 1;
}

/* 前向声明：定义在文件后部（HxrHelmet 构造函数槽挂钩） */
static int hxr_phdr_cb(struct dl_phdr_info *info, unsigned long size, void *data);

/** 安装钩子。返回 0=成功；-1=dlopen 失败；-2=没找到 libWalleDev.so。 */
jint Java_com_vrglass_hv32_HvPose_nativeInstall(void *env, void *clazz) {
    (void) env;
    (void) clazz;
    void *h = dlopen("libWalleDev.so", RTLD_NOW);
    if (!h) {
        __android_log_print(LOGE, TAG, "dlopen libWalleDev.so 失败: %s", dlerror());
        return -1;
    }
    int hit = dl_iterate_phdr(phdr_cb, 0);
    /* 顺带挂 libvrsdk 的 HxrHelmet 构造函数槽（捕获实例用，与设备链路钩子互不影响）。
     * 必须在 XrSystem/Xr 实例创建之前装好 —— 本函数在 NativeLib.init() 之前调用。 */
    int hv = dl_iterate_phdr(hxr_phdr_cb, 0);
    (void) hv;
    return hit ? 0 : -2;
}

/** 0=只探测（透传）1=注入（把 openDev 的 fd 换成我们喂帧的 fd）。 */
jint Java_com_vrglass_hv32_HvPose_nativeSetMode(void *env, void *clazz, jint mode) {
    (void) env;
    (void) clazz;
    g_mode = mode ? 1 : 0;
    __android_log_print(LOGI, TAG, "模式 → %s", g_mode ? "注入（喂帧）" : "探测（透传）");
    return g_mode;
}

/** 把 Java 侧管道的读端交给注入器：openDev 时返回它，帧由 Java 写管道另一端。 */
jint Java_com_vrglass_hv32_HvPose_nativeSetFd(void *env, void *clazz, jint fd) {
    (void) env;
    (void) clazz;
    if (fd >= 0) {
        /* master 挪到高位：Java 的 createPipe 可能把管道放在 0/1/2（本进程 stdio 被腾空过），
         * 而 GPU 驱动等也会 close(0) → master 绝不能落在低位。F_DUPFD=0。 */
        int hi = fcntl(fd, 0, 300);
        if (hi >= 0) {
            close(fd);   /* 原 fd 由 detachFd 交给我们、已无 fdsan 标记，裸 close 合法 */
            __android_log_print(LOGI, TAG, "喂帧 master fd %d → 高位 %d", fd, hi);
            fd = hi;
        }
    }
    g_master_fd = fd;
    g_glass_fd = -1;
    __android_log_print(LOGI, TAG, "喂帧 master fd = %d（每次 open 由它复制副本给厂商）", fd);
    return fd;
}

jint Java_com_vrglass_hv32_HvPose_nativeOpens(void *e, void *c) { (void) e; (void) c; return g_opens; }
jint Java_com_vrglass_hv32_HvPose_nativeHwvrOpens(void *e, void *c) { (void) e; (void) c; return g_hwvr_opens; }
jint Java_com_vrglass_hv32_HvPose_nativeReads(void *e, void *c) { (void) e; (void) c; return g_reads; }
jint Java_com_vrglass_hv32_HvPose_nativePolls(void *e, void *c) { (void) e; (void) c; return g_polls; }
jint Java_com_vrglass_hv32_HvPose_nativeIoctls(void *e, void *c) { (void) e; (void) c; return g_ioctls; }
jint Java_com_vrglass_hv32_HvPose_nativeFrames(void *e, void *c) { (void) e; (void) c; return g_frame_in; }
jint Java_com_vrglass_hv32_HvPose_nativeMemsets(void *e, void *c) { (void) e; (void) c; return g_memsets; }
jint Java_com_vrglass_hv32_HvPose_nativeMode(void *e, void *c) { (void) e; (void) c; return g_mode; }
jint Java_com_vrglass_hv32_HvPose_nativeGlassFd(void *e, void *c) { (void) e; (void) c; return g_glass_fd; }

/* ══════════════════════════════════════════════════════════════════════════
 * 第二步：补上"激活设备"这一步。
 *
 * 现场证据：厂商的 WalleDev 插件被 ImmServer 正常加载，但**从未被激活** ——
 *   - 进程里没有任何厂商设备线程（WalleCommon::ThreadLoop 未运行）；
 *   - 挂钩 libWalleDev 的 open 后，一条 open("/dev/hwvr1") 都没有（存活探针 memset>0
 *     证明换槽对该库确实生效，所以这是可靠的否证）。
 * 反汇编确认唯一的激活入口是 WalleCommon::activeDev(DEVICE_TYPE)，而它全库只有两个调用者：
 *   Walle::onStartGlass / Wallex::onStartGlass —— 库内没有直接 bl 调用点，
 *   说明是**插件宿主**（ImmServer/IDev，由华为框架驱动）通过虚表调的；我们跑的是进程内
 *   自建服务端，没人发这条指令，于是整条链停在原地。
 *
 * 虚表布局（ELF .rel.dyn 实证，两个类一致）：
 *   槽[2]=D2 槽[3]=D0 槽[4]=onThreadReady 槽[5]=onThreadExit
 *   槽[6]=ThreadLoop 槽[7]=onGlassSensorEvent 槽[8]=onStartGlass  ← vptr+0x20
 * 两个 vtable 都是导出符号（可 dlsym），所以：
 *   ① 在进程可读写内存里按"首字 == 厂商 vtable 地址"反查宿主持有的插件实例；
 *   ② 调 ((void(*)(void*))vptr[8])(inst) —— 用**厂商自己的**函数激活，不是我们造算法。
 * 扫描与调用分离：先只扫描（零风险，确认唯一的实例），确认后再调。
 * ══════════════════════════════════════════════════════════════════════════ */

extern int open(const char *path, int flags, int mode);
extern ssize read(int fd, void *buf, usize count);

static unsigned int g_vt[2];        /* [0]=Wallex 的 vtable [1]=Walle 的 vtable（加载后真实地址） */
static unsigned int g_inst[4];      /* 扫描命中的实例地址 */
static volatile int g_inst_n;       /* 命中数 */
static volatile int g_act_calls;    /* 已调用 onStartGlass 次数 */
static volatile int g_act_scans;

static int hexv(char c) {
    if (c >= '0' && c <= '9') return c - '0';
    if (c >= 'a' && c <= 'f') return c - 'a' + 10;
    if (c >= 'A' && c <= 'F') return c - 'A' + 10;
    return -1;
}

/* 在 [from,to) 里找值等于 needle 的 4 字节字，命中地址写进 out（最多 max 个） */
static int scan_words(const unsigned char *from, const unsigned char *to,
                      unsigned int needle, unsigned int *out, int max) {
    int n = 0;
    for (const unsigned char *p = from; p + 4 <= to; p += 4) {
        if (*(const unsigned int *) p == needle) {
            if (n < max) {
                out[n] = (unsigned int) p;   /* 对象首字就是 vptr ⇒ 对象地址 = 该字地址 */
            }
            n++;
        }
    }
    return n;
}

/**
 * 扫 /proc/self/maps 的**可读写**区间找厂商插件实例（首字 == 厂商 vtable）。
 * 返回命中数；命中地址写在 g_inst（最多 4 个）。total 上限 512MB，单区间上限 64MB，
 * 避免在大堆上长时间卡住渲染线程。
 */
static int scan_instances(void) {
    g_inst_n = 0;
    int fd = open("/proc/self/maps", 0 /*O_RDONLY*/, 0);
    if (fd < 0) {
        __android_log_print(LOGE, TAG, "打开 /proc/self/maps 失败");
        return -1;
    }
    static char buf[262144];
    ssize n = read(fd, buf, sizeof(buf) - 1);
    close(fd);
    if (n <= 0) {
        return -1;
    }
    buf[n] = 0;

    unsigned long long scanned = 0;
    char *p = buf;
    while (*p) {
        char *e = p;
        while (*e && *e != '\n') e++;
        char save = *e;
        *e = 0;
        /* 解析 "start-end perms ..." */
        unsigned int a = 0, b = 0;
        char *q = p;
        int hv;
        while ((hv = hexv(*q)) >= 0) { a = (a << 4) | (unsigned) hv; q++; }
        if (*q == '-') {
            q++;
            while ((hv = hexv(*q)) >= 0) { b = (b << 4) | (unsigned) hv; q++; }
            while (*q == ' ') q++;
            if (q[0] == 'r' && q[1] == 'w') {          /* 可读可写才可能放对象 */
                unsigned long long len = (unsigned long long) b - a;
                if (len > 0 && len <= (64ull << 20)
                        && scanned + len <= (512ull << 20)) {
                    scanned += len;
                    int hit = scan_words((const unsigned char *) (unsigned long) a,
                                         (const unsigned char *) (unsigned long) b,
                                         g_vt[0], g_inst, 4);
                    if (hit == 0 && g_vt[1]) {
                        hit = scan_words((const unsigned char *) (unsigned long) a,
                                         (const unsigned char *) (unsigned long) b,
                                         g_vt[1], g_inst, 4);
                    }
                    if (hit > 0) {
                        g_inst_n += hit;
                        __android_log_print(LOGI, TAG,
                                            "★ 命中厂商插件实例 %d 个，本区间 0x%08x..0x%08x 首个=%08x",
                                            hit, a, b, g_inst[0]);
                    }
                }
            }
        }
        *e = save;
        if (!*e) break;
        p = e + 1;
    }
    return g_inst_n;
}

/** 只扫描不调用（零风险）：返回命中的实例个数。 */
jint Java_com_vrglass_hv32_HvPose_nativeCandidates(void *e, void *c) {
    (void) e;
    (void) c;
    g_act_scans++;
    return scan_instances();
}

jint Java_com_vrglass_hv32_HvPose_nativeCandidateAt(void *e, void *c, jint i) {
    (void) e;
    (void) c;
    if (i < 0 || i >= 4) {
        return 0;
    }
    return (jint) g_inst[i];
}

/**
 * 调厂商自己的 Wallex::onStartGlass（虚表槽 8）激活设备链路。
 * 只对扫描命中的实例调用，最多 2 个；每次调用前打日志，便于崩溃后定位。
 * @return 已调用次数（<0 = 还没扫描 / 没命中）
 */
jint Java_com_vrglass_hv32_HvPose_nativeActivate(void *e, void *c) {
    (void) e;
    (void) c;
    if (g_inst_n == 0) {
        if (scan_instances() <= 0) {
            __android_log_print(LOGE, TAG, "激活失败：没在堆里找到厂商插件实例（vtable 命中 0）");
            return -1;
        }
    }
    int done = 0;
    for (int i = 0; i < 4 && done < 2; i++) {
        unsigned int inst = g_inst[i];
        if (!inst) {
            continue;
        }
        void **vptr = *(void ***) inst;
        if (!vptr) {
            continue;
        }
        void (*on_start_glass)(void *) = (void (*)(void *)) vptr[8];
        if (!on_start_glass) {
            continue;
        }
        unsigned int fn = (unsigned int) on_start_glass;
        __android_log_print(LOGI, TAG,
                            "→ 调厂商 Wallex::onStartGlass(inst=0x%08x, fn=0x%08x) 激活眼镜设备链路",
                            inst, fn);
        g_act_calls++;
        done++;
        on_start_glass((void *) inst);
        __android_log_print(LOGI, TAG, "← onStartGlass 返回（inst=0x%08x）", inst);
    }
    return done;
}

jint Java_com_vrglass_hv32_HvPose_nativeCalled(void *e, void *c) { (void) e; (void) c; return g_act_calls; }

/** 记录两个 vtable 的真实地址（dlsym 得到，加载期填的）。返回 0=都拿到。 */
jint Java_com_vrglass_hv32_HvPose_nativeResolveVtables(void *env, void *clazz) {
    (void) env;
    (void) clazz;
    void *h = dlopen("libWalleDev.so", RTLD_NOW);
    if (!h) {
        return -1;
    }
    g_vt[0] = (unsigned int) dlsym(h, "_ZTV6Wallex");
    g_vt[1] = (unsigned int) dlsym(h, "_ZTV5Walle");
    __android_log_print(LOGI, TAG, "vtable: Wallex=0x%08x Walle=0x%08x", g_vt[0], g_vt[1]);
    return (g_vt[0] || g_vt[1]) ? 0 : -2;
}

/* ══════════════════════════════════════════════════════════════════════════
 *  补最后一道门：厂商 HxrHelmet::beginTracking()
 *
 *  现场取证（libvrsdk.so armeabi-v7a，反汇编 + PLT/GOT 定位）：
 *    · 唯一调用者是 HxrSession::beginSession（0xaad74 → 0xaadf2）；该调用发生在
 *      **Xr 会话建立时**，那时本机的"眼镜设备"还没被我们做成在场 ⇒ 它卡在第三道门：
 *        HxrHelmet::beginTracking 0xa6f78
 *          getHandle()->vtbl[4]()   非 0 → "beginTracking(37): initInteractive error!"（hvrInit 已解决）
 *          getHandle()->vtbl[18]()  ==0  → "beginTracking(42): NULL == m_helmet_handle"
 *          该对象 ->vtbl[0]()       ==0  → "beginTracking(46): helmet not available!"  ← 现场卡这
 *          成功 → *(this+0x100)=1（getTrackedPose 就是查这个字节，为 0 就每帧刷 "tracking not begin"）
 *    · 它不再重试 ⇒ 只要会话建立那一刻"不在场"，就永久 tracking not begin。
 *  ⇒ 我们**在注入打开之后**（设备已在场）自己调厂商这个函数补上这一步。
 *
 *  实例定位：HxrHelmet 非多态（构造函数不写 vptr），是全局单例；但它的 +0x198 存着
 *  getHandle()->vtbl[18]() 得到的同一个 tracking 对象指针 ⇒ 用该指针当锚点在 rw 内存里
 *  反查候选，再用 +0x104==4 校验（构造函数写的常量）。
 * ══════════════════════════════════════════════════════════════════════════ */
static unsigned int g_hxr_inst[4];
static volatile int g_hxr_n;
static volatile int g_hxr_calls;
static int (*g_hxr_begin)(void *);

/* ── 实例捕获：钩厂商 HxrHelmet 的构造函数（GOT 换槽，不扫内存、零竞态）──
 *
 * 现场取证（libvrsdk.so armeabi-v7a）：
 *   · HxrHelmet 是 HxrSystem 的成员，构造点在 HxrSystem::HxrSystem() 0xa804c；
 *   · 该调用走 PLT 桩 0x41204 → GOT 槽 0x11da28（.rel.plt 里
 *     R_ARM_JUMP_SLOT _ZN9HxrHelmetC1Ev@0x11da28，实证）；
 *   · 构造函数签名只有一个 this（r0），ABI 极简，原样透传即可。
 *
 * 为什么不用扫内存找实例：手工扫 rw 区间会踩到"maps 写着 rw 但已被 unmap 的页"
 * （现场 SIGSEGV @0xb3117000，tombstone_05），且实例在 HxrSystem 的堆块里。
 * 构造期捕获是确定性的：只要在 XrSystem 创建前装好钩子，就一定抓得到。
 *
 *   · 拿不到实例时，唯一能用 beginTracking 的时机是会话建立那一刻
 *     （HxrSession::beginSession 0xaad74 → 0xaadf2），而那时本机设备还没在场 ⇒ 卡在
 *     "beginTracking(46): helmet not available!" 且不再重试；拿到实例后我们可以在
 *     注入打开（设备在场）之后自己补调它。
 */
#define GOT_HXRHELMET_CTOR 0x0011da28u
#define GOT_HXRHELMET_BEGIN 0x0011daccu

static void *(*g_hxr_real_ctor)(void *);
static volatile unsigned int g_hxr_self;
static volatile int g_hxr_ctor_calls;

static void *my_hxr_ctor(void *self) {
    g_hxr_self = (unsigned int) self;
    g_hxr_ctor_calls++;
    __android_log_print(LOGI, TAG, "★ 抓到厂商 HxrHelmet 实例 this=0x%08x（第 %d 次构造）",
                        (unsigned int) self, g_hxr_ctor_calls);
    if (g_hxr_real_ctor) {
        return g_hxr_real_ctor(self);
    }
    return self;
}

static int hxr_phdr_cb(struct dl_phdr_info *info, unsigned long size, void *data) {
    (void) size;
    (void) data;
    if (!info->dlpi_name || !info->dlpi_name[0]) {
        return 0;
    }
    if (!str_has(info->dlpi_name, "libvrsdk.so")) {
        return 0;
    }
    unsigned int base = info->dlpi_addr;
    /* 构造函数槽：换槽后，厂商自己 new/构造 HxrHelmet 时就会经过我们 */
    int rc = patch_slot(base, GOT_HXRHELMET_CTOR, (void *) my_hxr_ctor,
                        (void **) &g_hxr_real_ctor);
    __android_log_print(rc == 0 ? LOGI : LOGE, TAG,
                        "libvrsdk.so@0x%08x HxrHelmet 构造函数挂钩%s（ctor@+0x%x, real=%p）",
                        base, rc == 0 ? "成功" : "失败", GOT_HXRHELMET_CTOR,
                        (void *) g_hxr_real_ctor);
    return 1;
}

/**
 * 报告捕获到的 HxrHelmet 实例（构造期抓的，不扫内存）。
 * @return 命中数（0=还没构造出来）
 */
jint Java_com_vrglass_hv32_HvPose_nativeHelmetFind(void *e, void *c) {
    (void) e;
    (void) c;
    void *h = dlopen("libvrsdk.so", RTLD_NOW);
    if (h && !g_hxr_begin) {
        g_hxr_begin = (int (*)(void *)) dlsym(h, "_ZN9HxrHelmet13beginTrackingEv");
    }
    if (!g_hxr_self) {
        g_hxr_n = 0;
        __android_log_print(LOGI, TAG, "hxr: 还没抓到实例（ctor 调用 %d 次）", g_hxr_ctor_calls);
        return 0;
    }
    g_hxr_inst[0] = g_hxr_self;
    g_hxr_n = 1;
    __android_log_print(LOGI, TAG, "hxr: 实例=0x%08x（ctor 调用 %d 次）flag=%d trkObj@+0x198=0x%08x",
                        g_hxr_self, g_hxr_ctor_calls,
                        (int) (*(const unsigned char *) (unsigned long) (g_hxr_self + 0x100)),
                        *(const unsigned int *) (unsigned long) (g_hxr_self + 0x198));
    return 1;
}

jint Java_com_vrglass_hv32_HvPose_nativeHelmetAt(void *e, void *c, jint i) {
    (void) e;
    (void) c;
    if (i < 0 || i >= 4) {
        return 0;
    }
    return (jint) g_hxr_inst[i];
}

/**
 * 对捕获到的实例调厂商 HxrHelmet::beginTracking()（成员函数，this 走 r0）。
 * ⚠️ 必须在**厂商自己的线程**上调（Java 侧安排到渲染线程）：
 *    beginTracking 内部走 getHandle()/getHelmetHandle()，从别的线程调会抢锁死锁
 *    （debuggerd 取证：NonPI::MutexLockWithTimeout ← HvrApiImp::getHelmetHandle）。
 * @return 调用次数（<0 = 没实例/失败）
 */
jint Java_com_vrglass_hv32_HvPose_nativeHelmetBegin(void *e, void *c) {
    (void) e;
    (void) c;
    if (g_hxr_n == 0) {
        if (Java_com_vrglass_hv32_HvPose_nativeHelmetFind(e, c) <= 0) {
            __android_log_print(LOGE, TAG, "hxr: 还没有 HxrHelmet 实例，无法 beginTracking");
            return -1;
        }
    }
    if (!g_hxr_begin) {
        __android_log_print(LOGE, TAG, "hxr: beginTracking 符号未解析");
        return -2;
    }
    unsigned int inst = g_hxr_inst[0];
    __android_log_print(LOGI, TAG, "→ 调厂商 HxrHelmet::beginTracking(inst=0x%08x fn=0x%08x)",
                        inst, (unsigned int) g_hxr_begin);
    g_hxr_calls++;
    int rc = g_hxr_begin((void *) inst);
    __android_log_print(LOGI, TAG, "← HxrHelmet::beginTracking -> %d（this+0x100 现在=%d）",
                        rc, (int) (*(const unsigned char *) (unsigned long) (inst + 0x100)));
    return 1;
}

/**
 * 读实例里的 "tracking 已开始" 标志（this+0x100，只有 beginTracking 成功才置 1）。
 * @return 1=已 begin 0=未 begin -1=还没实例
 */
jint Java_com_vrglass_hv32_HvPose_nativeHelmetFlag(void *e, void *c) {
    (void) e;
    (void) c;
    if (!g_hxr_self) {
        return -1;
    }
    return (jint) (*(const unsigned char *) (unsigned long) (g_hxr_self + 0x100));
}

jint Java_com_vrglass_hv32_HvPose_nativeHelmetCalled(void *e, void *c) {
    (void) e;
    (void) c;
    return g_hxr_calls;
}
