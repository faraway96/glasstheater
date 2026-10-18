/*
 * libhvgrab —— 原厂渲染链路「全参数抓取器」（只读取证，不改任何行为）。
 *
 * ══ 目标 ══
 *   把 libvrsdk.so（华为眼镜合成器）在**真实运行中**喂给 GPU 的全部关键参数原样导出，
 *   供之后在自研 app 里逐位复刻 / 编写单元测试 / 做逐点对拍。导出为「机器可读的
 *   定长字段记录」，而不是靠读 logcat 里的人话——避免转录误差。
 *
 * ══ 抓什么（每项都是链路上真正被消费的那一份数据）══
 *   ① getHelmetOffsetInfo 的出参 16B（VRRenderImplCommon @0x67398）
 *   ② VrGlassParams::GetGlassParams 的 48B 光学标定（@0x62bb0）
 *   ③ VrVBO::setDistortion 的 4 个 float 入参 + 执行后存下的 c[4]
 *   ④ VrVBO::updateConstParams 执行前后的全部几何常量（s4/s8/s10/s18/[0x28..0x30]…）
 *   ⑤ VrVBO::getUV 本体（@0x623dc）—— 直接替换成我们自己的实现：
 *        逐顶点导出 (u,v,flag) → 6 个输出 float，同时按反汇编语义自己算一遍，
 *        两条结果一起落盘 ⇒ 畸变网格的**完整 UV 表**可离线复算、可对拍。
 *   ⑥ VrGlassParams 整块结构体（0x80 字节）快照 —— 见 dump_glass_params()。
 *   ⑦ glUniformMatrix4fv 全部上传（uMovMatrix / uMovMatrix2 / 投影…）按帧采样。
 *   ⑧ glUniform1f/1i/4f 全部标量上传（getDispresiveScale 的系数、uB/… 等）。
 *
 * ══ 输出 ══
 *   /data/data/<pkg>/files/grab.bin —— 定长 64 字节记录的二进制流（字段见 REC 注释），
 *   读回后用 tools/hvgrab_decode.py 解析成可读表 / CSV / JSON。
 *
 * ══ 安全 ══
 *   全部钩子「先记录、再原样转发」或「用等价语义重算」；grab_enable=0 时 100% 走原路径。
 *   写文件用独立线程 + 队列，绝不在 GL 线程里做 IO。
 */

typedef int jint;
typedef long long jlong;
typedef unsigned int uint32;

extern void *dlopen(const char *filename, int flags);
extern char *dlerror(void);
extern int __android_log_print(int prio, const char *tag, const char *fmt, ...);
extern int mprotect(void *addr, unsigned long len, int prot);

struct dl_phdr_info {
    uint32 dlpi_addr;
    const char *dlpi_name;
    const void *dlpi_phdr;
    unsigned short dlpi_phnum;
};
extern int dl_iterate_phdr(int (*cb)(struct dl_phdr_info *, unsigned long, void *), void *data);

/* ---- bionic：直接调 open/write 避免依赖 stdio（-nostdlib 产物） ---- */
extern int open(const char *path, int flags, int mode);
extern long read(int fd, void *buf, unsigned long count);
extern long write(int fd, const void *buf, unsigned long count);
extern int close(int fd);
extern int unlink(const char *path);
#define O_WRONLY 1
#define O_CREAT 0100
#define O_APPEND 02000
#define O_TRUNC 01000

#define RTLD_NOW 2
#define LOGI 4
#define LOGE 6
#define TAG "HV32-GRAB"

/* libvrsdk.so 的 GOT 槽（vaddr，来自 .rel.plt 解析；基址由 dl_iterate_phdr 提供） */
/* 实测 .rel.plt（gobjdump -R libvrsdk.so）：
 *   0x0011cfb4 glUniform1i   0x0011cfb8 glUniformMatrix4fv
 *   0x0011cfbc glUniform4fv  0x0011cfd0 glUniform1f   0x0011d320 glUniform3f */
#define GOT_GLUSEPROGRAM       0x0011cf00u
#define GOT_GLDRAWELEMENTS     0x0011cfd4u
#define GOT_GLUNIFORMMATRIX4FV 0x0011cfb8u
#define GOT_GLUNIFORM1I        0x0011cfb4u
#define GOT_GLUNIFORM4FV       0x0011cfbcu
#define GOT_GLUNIFORM1F        0x0011cfd0u
#define GOT_GLUNIFORM3F        0x0011d320u
#define GOT_GLBUFFERDATA       0x0011cf74u
#define GOT_GLBUFFERSUBDATA    0x0011d2c8u
#define GOT_GLVERTEXATTRIBP    0x0011ce3cu
#define GOT_GLVIEWPORT         0x0011d01cu
#define GOT_GLTEXIMAGE2D       0x0011ccd0u
#define GOT_GLBINDFBO          0x0011cd04u
#define GOT_GLFBOTEX2D         0x0011cd08u
#define GOT_GLFBOTEXLAYER      0x0011cd1cu
#define GOT_GLDRAWARRAYS       0x0011ce40u
#define GOT_GLTEXIMAGE3D       0x0011d0e4u
#define GOT_GLACTIVETEX        0x0011ce34u
#define GOT_GLBINDTEX          0x0011ccc8u
#define GOT_HELMET             0x0011d118u
#define GOT_SETDIST            0x0011cf50u
#define GOT_GLASSPARAMS        0x0011cf44u
#define GOT_UPDCONST           0x0011cf58u
#define GOT_GETUV              0x00000000u  /* 运行时由 init 传入 */

/* ───────────────────────── 记录格式 ─────────────────────────
 * 每条记录固定 64 字节：
 *   [0..3]   type   (uint32)
 *   [4..7]   seq    (uint32 递增)
 *   [8..63]  56 字节负载（按 type 各自解释，见下）
 * type:
 *   1 HELMET   payload = 16B HelmOffsetInfo 原样 + 4B 保留
 *   2 GLASS48  payload = 48B 光学标定原样
 *   3 SETDIST  payload = 4×float 入参 + 4×float 存储后 c + 4B B + 4B 次数
 *   4 UPDCONST payload = phase(4) + 9×float（[0x28][0x2c][0x30][0x34][0x38][0x3c]
 *              s18 P0c P14）+ 4B sel
 *   5 GETUV    payload = u(4) v(4) flag(4) + out[0..5](24) + 自算的 ox,oy,oz(12) + 4B 保留
 *   6 MAT4     payload = location(4) count(4) transpose(4) + 16×float 的前 11 个(44)
 *   7 SCALAR   payload = location(4) kind(4) + 3×float(12) + count(4)
 *   8 GPPARAMS payload = 128B VrGlassParams 快照（分 2 条发）
 *   9 MARK     payload = 56 字节 UTF-8 文本（分段标记，便于切片）
 * ──────────────────────────────────────────────────────────── */
#define REC_SIZE 64

static int g_fd = -1;
static volatile int g_enable = 1;
static unsigned g_seq = 0;
static volatile int g_drops = 0;

/* ---- 简单环形缓冲 + 后台写线程 ---- */
#define QCAP 262144
/* 静态数组 16MB —— .bss 里，不占栈；24 万条 × 64B ≈ 15MB，够放 10 秒以上矩阵流 */
static unsigned char g_q[QCAP * REC_SIZE];
static volatile int g_qhead = 0;   /* 写者 */
static volatile int g_qtail = 0;   /* 读者 */
static volatile int g_writer_run = 0;

static char g_path[256];

static void put_rec(uint32 type, const unsigned char *payload) {
    if (!g_enable) {
        return;
    }
    int h = g_qhead;
    int n = (h + 1) % QCAP;
    if (n == g_qtail) {          /* 满：丢最老的一条，绝不阻塞渲染线程 */
        g_drops++;
        g_qtail = (g_qtail + 1) % QCAP;
    }
    unsigned char *r = g_q + (unsigned long) h * REC_SIZE;
    unsigned s = g_seq++;
    unsigned char *rr = (unsigned char *) &r[0];
    rr[0] = (unsigned char) (type);
    rr[1] = (unsigned char) (type >> 8);
    rr[2] = 0; rr[3] = 0;
    rr[4] = (unsigned char) (s);
    rr[5] = (unsigned char) (s >> 8);
    rr[6] = (unsigned char) (s >> 16);
    rr[7] = (unsigned char) (s >> 24);
    for (int i = 0; i < 56; i++) {
        r[8 + i] = payload ? payload[i] : 0;
    }
    g_qhead = n;
}

static void copyf(unsigned char *dst, float f) {
    union { float f; unsigned u; } x;
    x.f = f;
    dst[0] = (unsigned char) (x.u);
    dst[1] = (unsigned char) (x.u >> 8);
    dst[2] = (unsigned char) (x.u >> 16);
    dst[3] = (unsigned char) (x.u >> 24);
}

static void copyu(unsigned char *dst, unsigned u) {
    dst[0] = (unsigned char) (u);
    dst[1] = (unsigned char) (u >> 8);
    dst[2] = (unsigned char) (u >> 16);
    dst[3] = (unsigned char) (u >> 24);
}

static int writer_main(void *arg) {
    (void) arg;
    while (g_writer_run) {
        if (g_qtail == g_qhead) {
            /* 没有 sleep 可用（-nostdlib）：靠 sched_yield 让出 */
            extern int sched_yield(void);
            for (int i = 0; i < 2000; i++) {
                sched_yield();
            }
            continue;
        }
        int t = g_qtail;
        if (g_fd >= 0) {
            write(g_fd, g_q + (unsigned long) t * REC_SIZE, REC_SIZE);
        }
        g_qtail = (t + 1) % QCAP;
    }
    return 0;
}

typedef int (*threadfn)(void *);
extern int pthread_create(unsigned long *th, const void *attr, threadfn fn, void *arg);

/* ─────────────────── dump：VrGlassParams 整块 ───────────────────
 * ★ 关键修正：VrVBO 自身不是 VrGlassParams。VrVBO 里有两个指针：
 *     [this+0x10] → P（glass 参数，getUV 里读 P[4]）
 *     [this+0x14] → Q（运行时参数，getUV 里读 Q[0x5c] 当 B）
 *   以前直接 dump self，取到的是 **VrVBO 自己**，所以偏移全错位。
 *   现在两个指针都按字节原样导出 0x80 字节，便于离线逐字段对位。 */
#define GPP_SEGS 8          /* 每段 28 字节有效；0x80 = 128 字节 → 5 段足够，给 8 段冗余 */
static void dump_obj(const char *why, void *p) {
    if (!p) {
        return;
    }
    unsigned char *b = (unsigned char *) p;
    unsigned char pay[56];
    int once = 0;
    for (int k = 0; k < GPP_SEGS; k++) {
        for (int i = 0; i < 56; i++) {
            pay[i] = 0;
        }
        /* 首段把 why 的第一个字节塞进去当标记（P/Q），其余是原始字节 */
        pay[0] = (unsigned char) (why[0] ? why[0] : '?');
        pay[1] = (unsigned char) k;
        for (int i = 0; i < 28; i++) {
            pay[2 + i] = b[k * 28 + i];
        }
        put_rec(8, pay);
        once++;
    }
    (void) once;
}

/* 兼容旧调用：dump self 内部的两个指针对象 */
static void dump_glass_params(const char *why, void *self) {
    if (!self) {
        return;
    }
    void *P = *(void **) ((char *) self + 0x10);
    void *Q = *(void **) ((char *) self + 0x14);
    dump_obj("P", P);
    dump_obj("Q", Q);
}

/* ─────────────────── ① getHelmetOffsetInfo ─────────────────── */
static int (*g_real_helmet)(void *self, void *out);
static volatile int g_helmet_calls = 0;

static int my_helmet(void *self, void *out) {
    g_helmet_calls++;
    int rc = g_real_helmet ? g_real_helmet(self, out) : -1;
    if (out) {
        unsigned char pay[56];
        unsigned char *o = (unsigned char *) out;
        for (int i = 0; i < 16; i++) {
            pay[i] = o[i];
        }
        put_rec(1, pay);
    }
    return rc;
}

/* ─────────────────── ② GetGlassParams（48B） ─────────────────── */
static int (*g_real_gp)(void *self, void *info);
static volatile int g_gp_calls = 0;

static int my_gp(void *self, void *info) {
    g_gp_calls++;
    int rc = g_real_gp ? g_real_gp(self, info) : -1;
    if (info) {
        unsigned char pay[56];
        unsigned char *o = (unsigned char *) info;
        for (int i = 0; i < 48; i++) {
            pay[i] = o[i];
        }
        put_rec(2, pay);
    }
    /* gp 的 this 就是 VrGlassParams 本体 → 直接 dump 它自己的 0x80 */
    dump_obj("V", self);
    return rc;
}

/* ─────────────────── ③ setDistortion ─────────────────── */
static void (*g_real_setdist)(void *, unsigned, unsigned, unsigned, unsigned);
static volatile int g_setdist_calls = 0;

static void my_setdist(void *self, unsigned w0, unsigned w1, unsigned w2, unsigned w3) {
    g_setdist_calls++;
    if (g_real_setdist) {
        g_real_setdist(self, w0, w1, w2, w3);
    }
    unsigned char pay[56];
    unsigned gp = 0;
    float B = -1.0f;
    if (self) {
        gp = *(unsigned *) ((char *) self + 20);
        if (gp) {
            B = *(float *) ((char *) gp + 92);
        }
    }
    union { unsigned u; float f; } a, b, c, d;
    a.u = w0; b.u = w1; c.u = w2; d.u = w3;
    copyf(pay + 0, a.f);
    copyf(pay + 4, b.f);
    copyf(pay + 8, c.f);
    copyf(pay + 12, d.f);
    if (self) {
        const float *cc = (const float *) ((char *) self + 0x4c);
        copyf(pay + 16, cc[0]);
        copyf(pay + 20, cc[1]);
        copyf(pay + 24, cc[2]);
        copyf(pay + 28, cc[3]);
    }
    copyf(pay + 32, B);
    copyu(pay + 36, (unsigned) g_setdist_calls);
    put_rec(3, pay);
    dump_glass_params("setdist", self);   /* self = VrVBO，取其 +0x10/+0x14 两个指针 */
}

/* ─────────────────── ④ updateConstParams ─────────────────── */
static void (*g_real_upd)(void *self);
static volatile int g_upd_calls = 0;

static void dump_vbo(const char *why, void *self, int phase) {
    if (!self) {
        return;
    }
    const float *f = (const float *) self;
    void *P = *(void **) ((char *) self + 0x10);
    void *Q = *(void **) ((char *) self + 0x14);
    float p0c = P ? *(float *) ((char *) P + 0x0c) : 0.0f;
    float p14 = P ? *(float *) ((char *) P + 0x14) : 0.0f;
    int sel = *(int *) ((char *) self + 0x40);
    unsigned char pay[56];
    copyu(pay + 0, (unsigned) phase);
    copyf(pay + 4, f[0x28 / 4]);
    copyf(pay + 8, f[0x2c / 4]);
    copyf(pay + 12, f[0x30 / 4]);
    copyf(pay + 16, f[0x34 / 4]);
    copyf(pay + 20, f[0x38 / 4]);
    copyf(pay + 24, f[0x3c / 4]);
    copyf(pay + 28, (p14 < 0 ? -p14 : p14) - 0.5f * p0c);
    copyf(pay + 32, p0c);
    copyf(pay + 36, p14);
    copyu(pay + 40, (unsigned) sel);
    copyu(pay + 44, (unsigned) (Q ? *(int *) ((char *) Q + 0x74) : -1));
    copyf(pay + 48, Q ? *(float *) ((char *) Q + 0x5c) : 0.0f);
    copyf(pay + 52, Q ? *(float *) ((char *) Q + 0x68) : 0.0f);
    put_rec(4, pay);
    (void) why;
}

static void my_upd(void *self) {
    g_upd_calls++;
    /* 精确 dump VrVBO 自身字段 [0x28][0x2c][0x30] 原始字节 —— 判 getUV 除法真实基准 */
    if (self && g_upd_calls <= 2) {
        const float *fv = (const float *) self;
        __android_log_print(LOGI, TAG,
            "◎ VrVBO this=%p [0x28]=%.8g [0x2c]=%.8g [0x30]=%.8g [0x34]=%.8g [0x38]=%.8g [0x3c]=%.8g",
            self, fv[0x28/4], fv[0x2c/4], fv[0x30/4], fv[0x34/4], fv[0x38/4], fv[0x3c/4]);
        /* getUV 直接读的 4 个系数：flag=1 用 [0x4c]/[0x50]，flag=0 用 [0x54]/[0x58] */
        __android_log_print(LOGI, TAG,
            "◎ VrVBO c[0x4c]=%.8g [0x50]=%.8g [0x54]=%.8g [0x58]=%.8g",
            fv[0x4c/4], fv[0x50/4], fv[0x54/4], fv[0x58/4]);
        /* ★ 2026-10-18：GenerateVertexBufForWalleX @0x62234 里
         *     ldrd r1, r0, [this+0x18]  → r1=[0x18], r0=[0x1c]
         *     s16 = 2.0 / (float)r0     ← 位置 x 步长
         *     s18 = 1.0 / (float)r1     ← 位置 y 步长
         *   实测 posx 只到 0.0（不是 +1.0），说明 cols 与假设不符 —— 直接读真实值。 */
        {
            const int *iv = (const int *) self;
            __android_log_print(LOGI, TAG,
                "◎ VrVBO dims: [0x18]=%d [0x1c]=%d [0x24]=%d  → xstep=2/%d=%.6f ystep=1/%d=%.6f",
                iv[0x18/4], iv[0x1c/4], iv[0x24/4],
                iv[0x1c/4], iv[0x1c/4] ? 2.0 / iv[0x1c/4] : 0.0,
                iv[0x18/4], iv[0x18/4] ? 1.0 / iv[0x18/4] : 0.0);
        }
    }
    dump_vbo("before", self, 0);
    if (g_real_upd) {
        g_real_upd(self);
    }
    dump_vbo("after", self, 1);
}

/* ─────────────────── ⑤ getUV：导出整个畸变网格 UV 表 ───────────────────
 * 原实现 @0x623dc（arm32, Thumb）：
 *     y = v / rows ; x = u / cols
 *     cA = flag ? [0x4c] : [0x54]      (c1 / c3)
 *     cB = flag ? [0x50] : [0x58]      (c2 / c4)
 *     s20 = (cB) - P04*0.5 - P04*x
 *     s22 = (shift + cA) - |s18| * y
 *     n.x = s20 / B ;  n.y = s22 / B      (B = Q[0x5c])
 *     s = getDispresiveScale(n.x^2 + n.y^2) （三通道各一次）
 *     out[0,1] = n.x * s / [0x28]  …
 *     out[8..13] = out[0..5] / 0.4
 * 这里我们「转发后记录」，所以网格是完全原厂的；同时把重算结果也存一份用于自检。
 * 由于 getUV 是库内直接调用（可能不走 GOT），install 时会尝试两种入口：
 *   · 若 .rel.plt 中存在该符号 → 挂钩
 *   · 否则退回「只记录参数」模式（getUV 表由 ⑥ 的常量 + 离线复算得到）
 */
typedef double (*getuvfn)(void *self, double *out, int u, int v, int flag);
static getuvfn g_real_getuv;
static volatile int g_getuv_calls = 0;

/* 我们自己按反汇编语义重算（只用于自检与离线复算基准） */
static void recheck_getuv(void *self, int u, int v, int flag, double *o) {
    const float *f = (const float *) self;
    float *P = (float *) *(void **) ((char *) self + 0x10);
    float *Q = (float *) *(void **) ((char *) self + 0x14);
    if (!P || !Q) {
        return;
    }
    float cols = *(float *) ((char *) self + 8);
    float rows = *(float *) ((char *) self + 12);
    if (cols < 1.0f) cols = 32.0f;
    if (rows < 1.0f) rows = 32.0f;
    float x = (float) u / cols;
    float y = (float) v / rows;
    float cA = flag ? f[0x4c / 4] : f[0x54 / 4];
    float cB = flag ? f[0x50 / 4] : f[0x58 / 4];
    float p04 = P[1];
    float p14 = P[5];
    float B = Q[0x5c / 4];
    float s18 = (p14 < 0 ? -p14 : p14) - 0.5f * P[3];
    float s20 = cB - p04 * 0.5f - p04 * x;
    float s22 = f[0x38 / 4] + cA - (s18 < 0 ? -s18 : s18) * y;
    float nx = (B != 0) ? s20 / B : s20;
    float ny = (B != 0) ? s22 / B : s22;
    /* s = getDispresiveScale(nx^2+ny^2) —— 由 ⑧ 抓到的系数离线复算；
     * 这里不重算多项式，只把 n 存出来（多项式在 Python 侧用实抓系数算）。 */
    o[0] = nx;
    o[1] = ny;
    o[2] = (double) (nx * nx + ny * ny);
}

static double my_getuv(void *self, double *out, int u, int v, int flag) {
    g_getuv_calls++;
    if (g_getuv_calls > 4096) {          /* 只留第一张网格，避免刷爆 */
        return g_real_getuv ? g_real_getuv(self, out, u, v, flag) : 0.0;
    }
    double rc = g_real_getuv ? g_real_getuv(self, out, u, v, flag) : 0.0;
    unsigned char pay[56];
    unsigned char *o = (unsigned char *) out;
    for (int i = 0; i < 48; i++) {
        pay[i] = o ? o[i] : 0;
    }
    copyu(pay + 48, (unsigned) u);
    copyu(pay + 52, (unsigned) v);
    put_rec(5, pay);
    (void) rc;
    (void) flag;
    return rc;
}

/* ─────────────────── ⑦ glUniformMatrix4fv ─────────────────── */
/* ★★ 关键修正(2026-10-18): 原实现只按 location 记，但 **location 是 per-program 的** ——
 *   同一个 loc=1 在不同 program 里含义完全不同（畸变 program 的 uMovMatrix vs 别的 program
 *   的 MVP）。历史证据：抓到的 loc=1/2 矩阵代入畸变着色器得 oTexCoord=-0.78（负值出界），
 *   与"原厂画面正常"矛盾 —— 就是因为抓错了 program 的 uniform。
 *   现在改为按 (program, location) 关联：hook glUseProgram 记当前 program，
 *   矩阵记录里带上 program id，解码时就能唯一定位"畸变 program 的 uMovMatrix"。
 *   同时 hook glGetUniformLocation，记录 name → (program, location) 映射，
 *   这样能直接查出 "uMovMatrix" 这个名字绑到哪个 program 的哪个 location。 */
static void (*g_real_mat4)(int, int, unsigned char, const float *);
static volatile int g_mat_calls = 0;
static int g_mat_stride = 0;      /* 0=只记变化模式；>0=每 N 次记一条 */
static volatile int g_mat_seen[64];  /* 每个 location 已见次数（诊断用） */
/* 每个 (program,location) 上一次记录的 16 个 float —— 值不变就不写 */
/* ★ 槽位 = (program & 7) * 64 + location，容量 8 program × 64 location */
#define MAT_SLOTS 512
static float g_mat_last[MAT_SLOTS][16];
static volatile signed char g_mat_have[MAT_SLOTS];
/* ★ 当前绑定的 program（glUseProgram 钩子维护） */
static volatile unsigned g_cur_prog = 0;

/* ★ attrib 状态（由 glVertexAttribPointer 钩子维护）—— 供 glDrawElements 时刻快照用。
 *   声明放这里是因为 snap_draw() 与 my_vap() 都要用它。 */
static volatile int g_va_size[16];
static volatile int g_va_type[16];
static volatile int g_va_stride[16];
static volatile unsigned g_va_ptr[16];
static volatile int g_va_enabled = 0;
/* ★ 按 program 统计 glUniformMatrix4fv 调用次数（诊断：找"每帧都变"的 program） */
#define PROG_SLOTS 32
static volatile unsigned g_prog_id[PROG_SLOTS];
static volatile int g_prog_calls[PROG_SLOTS];
static volatile int g_prog_n = 0;

static void bump_prog(unsigned p) {
    int n = g_prog_n;
    for (int i = 0; i < n; i++) {
        if (g_prog_id[i] == p) {
            g_prog_calls[i]++;
            return;
        }
    }
    if (n < PROG_SLOTS) {
        g_prog_id[n] = p;
        g_prog_calls[n] = 1;
        g_prog_n = n + 1;
    }
}

static void (*g_real_useprog)(unsigned);

static void my_useprog(unsigned p) {
    g_cur_prog = p;
    if (g_real_useprog) g_real_useprog(p);
}

static void my_mat4(int location, int count, unsigned char transpose, const float *value) {
    g_mat_calls++;
    if (location >= 0 && location < 64) {
        g_mat_seen[location]++;
    }
    unsigned prog = g_cur_prog;
    bump_prog(prog);
    int slot = (int) ((prog & 7u) * 64u) + location;
    if (slot < 0 || slot >= MAT_SLOTS) slot = 0;
    /* ★ 限流（关键）：(program,location) 的值不变就不写。以前每帧上千次全记，3.5 亿条拖死过。 */
    int changed = 0;
    if (value && location >= 0 && location < 64) {
        if (!g_mat_have[slot]) {
            changed = 1;
        } else {
            for (int i = 0; i < 16; i++) {
                if (g_mat_last[slot][i] != value[i]) {
                    changed = 1;
                    break;
                }
            }
        }
        if (changed) {
            for (int i = 0; i < 16; i++) {
                g_mat_last[slot][i] = value[i];
            }
            g_mat_have[slot] = 1;
        }
    }
    if (value && (changed || (g_mat_stride > 0 && (g_mat_calls % g_mat_stride) == 0))) {
        /* ★ 载荷布局(56B)：
         *   [0]  location
         *   [4]  count
         *   [8]  段标记  0 = 第一段(含 program)、0xA5A5 = 第二段
         *   [12] program id            ← 新增(2026-10-18)，用于区分 per-program 的 location
         *   [16..] float                     第一段放 index 0..9；第二段放 10..15
         * 因为要留 4B 给 program，每段少放 1 个 float。 */
        unsigned char pay[56];
        copyu(pay + 0, (unsigned) location);
        copyu(pay + 4, (unsigned) count);
        copyu(pay + 8, 0u);                 /* 段标记：第一段 */
        copyu(pay + 12, prog);              /* ★ program id */
        int n = count > 0 ? count : 1;
        int k = 0;
        for (int m = 0; m < n && k < 10; m++) {
            for (int i = 0; i < 16 && k < 10; i++, k++) {
                copyf(pay + 16 + k * 4, value[m * 16 + i]);
            }
        }
        put_rec(6, pay);
        /* 第二段：index 10..15（6 个 float） */
        unsigned char pay2[56];
        for (int i = 0; i < 56; i++) {
            pay2[i] = 0;
        }
        copyu(pay2 + 0, (unsigned) location);
        copyu(pay2 + 4, (unsigned) count);
        copyu(pay2 + 8, 0xA5A5u);           /* 段标记：第二段 */
        copyu(pay2 + 12, prog);             /* ★ 同一个 program id */
        for (int m = 0; m < n; m++) {
            for (int i = 10; i < 16; i++) {
                copyf(pay2 + 16 + (i - 10) * 4, value[m * 16 + i]);
            }
        }
        put_rec(6, pay2);
    }
    if (g_real_mat4) {
        g_real_mat4(location, count, transpose, value);
    }
}

/* ─────────────────── ⑫ glDrawElements：绘制时刻的完整状态快照 ───────────────────
 * ★ 目的(2026-10-18)：畸变网格的 uMovMatrix 在 uniform 上传阶段抓不准 ——
 *   实测 program=0x1b loc=1/2 只上传一次且代入着色器得负 UV，与"原厂画面正常"矛盾；
 *   而真正在用的是 chooseProgram 选出的另一个 program。
 *   唯一确定性办法：在**画畸形网格那一刻**把 GL 状态整体快照下来。
 *
 * 记录 type=12，负载 56B：
 *   [0]  mode       (4)  glDrawElements
 *   [4]  count      (4)  索引数
 *   [8]  type       (4)  索引类型
 *   [12] program    (4)  当前 program（glUseProgram 钩子维护）
 *   [16] enabledMask(4)  前 8 个 attrib 的启用位
 *   [20] size[8]    (8B) 每个 attrib 的 size
 *   [28] typeA[8]   (8B) 每个 attrib 的 type
 *   [36] stride[8]  (8B) 每个 attrib 的 stride
 *   [44] ptr[3]     (12B) 前 3 个 attrib 的 ptr 低 32 位
 */
static void (*g_real_drawelems)(unsigned, int, unsigned, const void *);
static volatile int g_draw_calls = 0;
static volatile int g_draw_captured = 0;
/* ★ 绘制时刻 VBO 快照（2026-10-18 新增）
 * 动机：aTexCoordG 实测 -3.4，代入 uMovMatrix 得负 UV，与"画面正常"矛盾。
 * 三种可能(CPU 改写 / 属性绑错 / REPEAT 环绕)只能靠"绘制那一刻 GPU 真正读到的字节"区分。
 * 做法：glBufferData 时把顶点数组原样留一份（最多 64KB），
 *       glDrawElements 时按当前 attrib 的 ptr/stride 把**前几个顶点**按属性拆出来落盘。
 * 记录 type=13，负载 56B：
 *   [0]  vtxIdx(4)  [4] attribId(4)  [8] stride(4)  [12] ptr(4)
 *   [16] basePtr(4) ← 该 attrib 所属 buffer 的首地址(用于核对是否同一 buffer)
 *   [20] count(4)   [24..55] 该顶点该属性的 vec4 原样(16B) + 保留 */
static unsigned char g_vbo_copy[65536];
static void snap_vbo_at_draw(void);   /* 前置声明：snap_draw 会调用它 */
static volatile int g_vbo_len = 0;
static volatile unsigned g_vbo_base = 0;
static volatile int g_draw_dumped = 0;

static void snap_vbo_at_draw(void) {
    if (g_draw_dumped >= 2 || g_vbo_len <= 0) return;
    g_draw_dumped++;
    /* 按 attrib 0..4 各取前 3 个顶点的 vec4 */
    for (int ai = 0; ai < 5; ai++) {
        int stride = g_va_stride[ai];
        if (stride <= 0) continue;
        unsigned off = g_va_ptr[ai];
        for (int v = 0; v < 3; v++) {
            int o = (int) off + v * stride;
            if (o < 0 || o + 16 > g_vbo_len) continue;
            unsigned char pay[56];
            for (int i = 0; i < 56; i++) pay[i] = 0;
            copyu(pay + 0, (unsigned) v);
            copyu(pay + 4, (unsigned) ai);
            copyu(pay + 8, (unsigned) stride);
            copyu(pay + 12, off);
            copyu(pay + 16, g_vbo_base);
            copyu(pay + 20, (unsigned) g_vbo_len);
            for (int i = 0; i < 16; i++) {
                pay[24 + i] = g_vbo_copy[o + i];
            }
            put_rec(13, pay);
        }
    }
}

static void snap_draw(int count, unsigned type) {
    unsigned char pay[56];
    for (int i = 0; i < 56; i++) pay[i] = 0;
    copyu(pay + 0, 1u);
    copyu(pay + 4, (unsigned) count);
    copyu(pay + 8, type);
    copyu(pay + 12, g_cur_prog);
    copyu(pay + 16, (unsigned) g_va_enabled);
    unsigned char *sz  = pay + 20;
    unsigned char *ty  = pay + 28;
    unsigned char *st  = pay + 36;
    unsigned char *pt  = pay + 44;
    for (int i = 0; i < 8; i++) {
        sz[i] = (unsigned char) (g_va_size[i] & 0xFF);
        ty[i] = (unsigned char) (g_va_type[i] & 0xFF);
        st[i] = (unsigned char) (g_va_stride[i] & 0xFF);
    }
    for (int i = 0; i < 3; i++) {
        unsigned p = g_va_ptr[i];
        pt[i*4+0] = (unsigned char)(p);
        pt[i*4+1] = (unsigned char)(p >> 8);
        pt[i*4+2] = (unsigned char)(p >> 16);
        pt[i*4+3] = (unsigned char)(p >> 24);
    }
    put_rec(12, pay);
}

static void my_drawelems(unsigned mode, int count, unsigned type, const void *indices) {
    g_draw_calls++;
    /* 只在"像畸变网格"的绘制上抓：索引数 >= 32*32*6/2 = 3072（32x32 两三角形/格）
     * 或 count 恰为 1089 的整数倍；其余每帧几十上百次的普通绘制不抓。 */
    if (count >= 3000) {
        g_draw_captured++;
        snap_draw(count, type);
        snap_vbo_at_draw();     /* ★ 同一时刻的 VBO 实际内容 */
    }
    if (g_real_drawelems) g_real_drawelems(mode, count, type, indices);
}

/* ─────────────────── ⑧ 标量 uniform ─────────────────── */
/* 统一为 kind: 1=glUniform1f 2=glUniform1i 3=glUniform4fv 4=glUniform1fv */
static void (*g_real_u1f)(int, float);
static void (*g_real_u1i)(int, int);
static void (*g_real_u4f)(int, int, const float *);
static void (*g_real_u1fv)(int, int, const float *);
static void (*g_real_u3f)(int, float, float, float);
static volatile int g_u_calls = 0;

static void log_scalar(int location, int kind, int count, const float *v) {
    g_u_calls++;
    unsigned char pay[56];
    copyu(pay + 0, (unsigned) location);
    copyu(pay + 4, (unsigned) kind);
    for (int i = 0; i < 3; i++) {
        copyf(pay + 8 + i * 4, (i < count && v) ? v[i] : 0.0f);
    }
    copyu(pay + 20, (unsigned) count);
    put_rec(7, pay);
}

static void my_u1f(int loc, float a) {
    float v[1];
    v[0] = a;
    log_scalar(loc, 1, 1, v);
    if (g_real_u1f) g_real_u1f(loc, a);
}

static void my_u1i(int loc, int a) {
    float v[1];
    v[0] = (float) a;
    log_scalar(loc, 2, 1, v);
    if (g_real_u1i) g_real_u1i(loc, a);
}

static void my_u4f(int loc, int count, const float *v) {
    log_scalar(loc, 3, count < 3 ? count : 3, v);
    if (g_real_u4f) g_real_u4f(loc, count, v);
}

static void my_u3f(int loc, float a, float b, float c) {
    float v[3];
    v[0] = a;
    v[1] = b;
    v[2] = c;
    log_scalar(loc, 5, 3, v);
    if (g_real_u3f) g_real_u3f(loc, a, b, c);
}

static void my_u1fv(int loc, int count, const float *v) {
    log_scalar(loc, 4, count < 3 ? count : 3, v);
    if (g_real_u1fv) g_real_u1fv(loc, count, v);
}

/* ─────────────────── ⑨ 顶点缓冲：原厂真实 UV 表 ───────────────────
 * ★ 这是关键一刀：getUV 不走 GOT（库内直调），钩不上；但它的产物最终会经
 *   glBufferData 传进 GPU。把第一次上传的顶点数组原样 dump 下来，
 *   就等于拿到了「原厂真实使用的 UV」——不必再靠公式反推。 */
static void (*g_real_bufdata)(int target, int size, const void *data, int usage);
static volatile int g_buf_calls = 0;
static volatile int g_buf_total = 0;
static volatile int g_buf_dumped = 0;
/* 每条记录只能放 11 个 float（56B 载荷 - 12B 头 = 44B）。
 * 顶点 stride=64B=16 float，所以拆成 2 条：
 *   第 1 条：float[0..10]（tag。high=0）
 *   第 2 条：float[11..15] + 上一行的前几个，以便看出跨顶点规律 */
#define BUF_VERT_FLOATS 16         /* 一个顶点 = 16 float */
/* ★ 2026-10-18 改：从"前 8 个顶点"扩到**全网格**。
 *   动机：getUV 的 d 口径只在 row=0 的 8 个锚点上验证过，row>0 完全没数据，
 *   导致多项式过冲无法校准。必须拿到 33×33 全网格才能闭合。
 *
 *   记录格式（type=14，每顶点一条，56B 负载）：
 *     [0] vtxIndex(4)  [4] col(4)  [8] row(4)  [12] size(4)
 *     [16..35] 5 个 float：pos.x pos.y  G.x G.y  grid
 *     [36..55] 4 个 float：B.x B.y  R.x R.y   （R 通常与 G 相同）
 *   1089 顶点 × 24B ≈ 26KB，比逐顶点 16 float 的 70KB 省 2/3。 */

static void my_bufdata(int target, int size, const void *data, int usage) {
    g_buf_calls++;
    /* ★ 留一份完整顶点数组（最多 64KB），供 glDrawElements 时刻按属性拆解 */
    if (data && target == 0x8892 && size > 0) {
        int n = size > (int) sizeof(g_vbo_copy) ? (int) sizeof(g_vbo_copy) : size;
        const unsigned char *src = (const unsigned char *) data;
        for (int i = 0; i < n; i++) g_vbo_copy[i] = src[i];
        g_vbo_len = n;
        g_vbo_base = (unsigned) (long) data;
        g_draw_dumped = 0;          /* 新 buffer 到了，允许再快照一次 */
    }
    /* 只抓 ARRAY_BUFFER(target=0x8892) 且大小像顶点数组的那次 */
    if (data && target == 0x8892 && g_buf_dumped < 4) {   /* 左右眼各一份 VBO → 要 4 次 */
        g_buf_dumped++;
        const float *fv = (const float *) data;
        int total = size / 4;
        if (total < BUF_VERT_FLOATS) {
            return;
        }
        /* ★ 全网格导出（type=14）：33×33=1089 顶点，每顶点一条记录。
         *   vtxCount = total / 16；col/row 由 vtx 反推（row-major，33 列）。 */
        /* 2026-10-18 修：原以为缓冲区是 1089 顶点，实测 size=139392/64=2178
         *   = 2 x 33 x 33 —— 左右眼各一份网格被放在同一个 VBO 里。
         *   旧代码在这里截到 1089，等于只看了一半（左眼）。去掉截断。 */
        int vtxCount = total / BUF_VERT_FLOATS;
        g_buf_total = vtxCount;
        for (int vtx = 0; vtx < vtxCount; vtx++) {
            const float *b = fv + vtx * BUF_VERT_FLOATS;
            unsigned char pay[56];
            for (int i = 0; i < 56; i++) pay[i] = 0;
            copyu(pay + 0, (unsigned) vtx);
            copyu(pay + 4, (unsigned) (vtx % 33));   /* col */
            copyu(pay + 8, (unsigned) (vtx / 33));   /* row */
            copyu(pay + 12, (unsigned) size);
            /* pos x,y ; G x,y ; grid */
            copyf(pay + 16, b[0]);
            copyf(pay + 20, b[1]);
            copyf(pay + 24, b[4]);
            copyf(pay + 28, b[5]);
            copyf(pay + 32, b[8]);
            /* B x,y ; R x,y */
            copyf(pay + 36, b[6]);
            copyf(pay + 40, b[7]);
            copyf(pay + 44, b[2]);
            copyf(pay + 48, b[3]);
            put_rec(14, pay);
        }
    }
    if (g_real_bufdata) {
        g_real_bufdata(target, size, data, usage);
    }
}

/* ---- 10. 视口：UV 要铺到多大的靶子 ----
 * 畸变 pass 的 UV 是否"铺满"，取决于它画进多大的视口。
 * 把每次 glViewport 记下来（type=15），就能知道原厂每眼的实际像素尺寸。 */
static void (*g_real_viewport)(int x, int y, int w, int h);

static void my_viewport(int x, int y, int w, int h) {
    unsigned char pay[56];
    int i;
    for (i = 0; i < 56; i++) pay[i] = 0;
    copyu(pay + 0, (unsigned) x);
    copyu(pay + 4, (unsigned) y);
    copyu(pay + 8, (unsigned) w);
    copyu(pay + 12, (unsigned) h);
    put_rec(15, pay);
    if (g_real_viewport) g_real_viewport(x, y, w, h);
}

/* ---- 11. 纹理分配：眼睛缓冲到底多大（决定 UV 的靶子尺寸） ---- */
static void (*g_real_teximage)(unsigned target, int level, int ifmt,
                               int w, int h, int border, unsigned fmt,
                               unsigned type, const void *pixels);

static void my_teximage(unsigned target, int level, int ifmt, int w, int h,
                        int border, unsigned fmt, unsigned type, const void *pixels) {
    unsigned char pay[56];
    int i;
    for (i = 0; i < 56; i++) pay[i] = 0;
    copyu(pay + 0, (unsigned) target);
    copyu(pay + 4, (unsigned) level);
    copyu(pay + 8, (unsigned) w);
    copyu(pay + 12, (unsigned) h);
    copyu(pay + 16, (unsigned) ifmt);
    put_rec(16, pay);
    if (g_real_teximage) g_real_teximage(target, level, ifmt, w, h, border, fmt, type, pixels);
}

/* ---- 12. FBO 绑定：谁画到哪里（type=17） ---- */
static void (*g_real_bindfbo)(unsigned target, unsigned fb);
static void my_bindfbo(unsigned target, unsigned fb) {
    unsigned char pay[56];
    int i;
    for (i = 0; i < 56; i++) pay[i] = 0;
    copyu(pay + 0, (unsigned) target);
    copyu(pay + 4, (unsigned) fb);
    put_rec(17, pay);
    if (g_real_bindfbo) g_real_bindfbo(target, fb);
}

/* ---- 13. FBO 挂纹理：2D 或 layer（type=18） ---- */
static void (*g_real_fbotex2d)(unsigned target, unsigned att, unsigned textarget,
                               unsigned tex, int level);
static void (*g_real_fbotexlayer)(unsigned target, unsigned att, unsigned tex,
                                  int level, int layer);

static void log_fbotex(int isLayer, unsigned target, unsigned att, unsigned tex,
                       int level, int layer) {
    unsigned char pay[56];
    int i;
    for (i = 0; i < 56; i++) pay[i] = 0;
    copyu(pay + 0, (unsigned) isLayer);
    copyu(pay + 4, (unsigned) target);
    copyu(pay + 8, (unsigned) att);
    copyu(pay + 12, (unsigned) tex);
    copyu(pay + 16, (unsigned) level);
    copyu(pay + 20, (unsigned) layer);
    put_rec(18, pay);
}

static void my_fbotex2d(unsigned target, unsigned att, unsigned textarget,
                        unsigned tex, int level) {
    log_fbotex(0, target, att, tex, level, -1);
    if (g_real_fbotex2d) g_real_fbotex2d(target, att, textarget, tex, level);
}

static void my_fbotexlayer(unsigned target, unsigned att, unsigned tex,
                           int level, int layer) {
    log_fbotex(1, target, att, tex, level, layer);
    if (g_real_fbotexlayer) g_real_fbotexlayer(target, att, tex, level, layer);
}

/* ---- 14. glDrawArrays 快照（type=19） ---- */
static void (*g_real_drawarrays)(unsigned mode, int first, int count);
static void my_drawarrays(unsigned mode, int first, int count) {
    unsigned char pay[56];
    int i;
    for (i = 0; i < 56; i++) pay[i] = 0;
    copyu(pay + 0, (unsigned) mode);
    copyu(pay + 4, (unsigned) first);
    copyu(pay + 8, (unsigned) count);
    copyu(pay + 12, (unsigned) g_cur_prog);
    put_rec(19, pay);
    if (g_real_drawarrays) g_real_drawarrays(mode, first, count);
}

/* ---- 15. glTexImage3D：texture array 的层数（type=20） ---- */
static void (*g_real_teximage3d)(unsigned target, int level, int ifmt,
                                 int w, int h, int depth, int border,
                                 unsigned fmt, unsigned type, const void *px);
static void my_teximage3d(unsigned target, int level, int ifmt, int w, int h,
                          int depth, int border, unsigned fmt, unsigned type,
                          const void *px) {
    unsigned char pay[56];
    int i;
    for (i = 0; i < 56; i++) pay[i] = 0;
    copyu(pay + 0, (unsigned) target);
    copyu(pay + 4, (unsigned) level);
    copyu(pay + 8, (unsigned) w);
    copyu(pay + 12, (unsigned) h);
    copyu(pay + 16, (unsigned) depth);
    copyu(pay + 20, (unsigned) ifmt);
    put_rec(20, pay);
    if (g_real_teximage3d) g_real_teximage3d(target, level, ifmt, w, h, depth,
                                             border, fmt, type, px);
}

/* ---- 17. glBindTexture：哪张纹理被绑到哪个 target/unit（type=22） ---- */
static void (*g_real_bindtex)(unsigned target, unsigned tex);
static volatile unsigned g_cur_unit = 0;
static void my_bindtex(unsigned target, unsigned tex) {
    unsigned char pay[56];
    int i;
    for (i = 0; i < 56; i++) pay[i] = 0;
    copyu(pay + 0, (unsigned) target);
    copyu(pay + 4, (unsigned) tex);
    copyu(pay + 8, (unsigned) g_cur_unit);
    put_rec(22, pay);
    if (g_real_bindtex) g_real_bindtex(target, tex);
}

/* ---- 16. glActiveTexture（type=21） ---- */
static void (*g_real_activetex)(unsigned unit);
static void my_activetex(unsigned unit) {
    unsigned char pay[56];
    int i;
    g_cur_unit = unit;
    for (i = 0; i < 56; i++) pay[i] = 0;
    copyu(pay + 0, (unsigned) unit);
    put_rec(21, pay);
    if (g_real_activetex) g_real_activetex(unit);
}

static void (*g_real_vap)(unsigned index, int size, unsigned type,
                          unsigned char norm, int stride, const void *ptr);
static volatile int g_vap_calls = 0;

static void my_vap(unsigned index, int size, unsigned type,
                   unsigned char norm, int stride, const void *ptr) {
    g_vap_calls++;
    /* ★ 维护 attrib 状态，供 glDrawElements 时刻快照 */
    if (index < 16) {
        g_va_size[index] = size;
        g_va_type[index] = (int) type;
        g_va_stride[index] = stride;
        g_va_ptr[index] = (unsigned) (long) ptr;
        g_va_enabled |= (1 << index);
    }
    if (g_vap_calls <= 24) {
        unsigned char pay[56];
        copyu(pay + 0, index);
        copyu(pay + 4, (unsigned) size);
        copyu(pay + 8, type);
        copyu(pay + 12, norm);
        copyu(pay + 16, (unsigned) stride);
        copyu(pay + 20, (unsigned) (long) ptr);
        put_rec(11, pay);
    }
    if (g_real_vap) {
        g_real_vap(index, size, type, norm, stride, ptr);
    }
}

/* ─────────────────── 安装 ─────────────────── */
static void **slot_at(unsigned base, unsigned va) {
    unsigned t = base + va;
    unsigned page = t & ~0xFFFu;
    if (mprotect((void *) page, 0x1000, 3) != 0) {
        return 0;
    }
    return (void **) t;
}

static int g_found = 0;

static int phdr_cb(struct dl_phdr_info *info, unsigned long size, void *data) {
    (void) size;
    (void) data;
    if (!info->dlpi_name || !info->dlpi_name[0]) {
        return 0;
    }
    const char *a = info->dlpi_name;
    unsigned la = 0;
    while (a[la]) la++;
    const char pat[] = "libvrsdk.so";
    if (la < 11) {
        return 0;
    }
    for (int i = 0; i < 11; i++) {
        if (a[la - 11 + i] != pat[i]) {
            return 0;
        }
    }
    unsigned base = info->dlpi_addr;
    void **s;
    s = slot_at(base, GOT_HELMET);
    if (s) {
        g_real_helmet = (int (*)(void *, void *)) *s;
        *s = (void *) my_helmet;
        g_found++;
    } else {
        __android_log_print(LOGE, TAG, "helmet 槽 mprotect 失败");
    }
    s = slot_at(base, GOT_GLASSPARAMS);
    if (s) {
        g_real_gp = (int (*)(void *, void *)) *s;
        *s = (void *) my_gp;
        g_found++;
    }
    s = slot_at(base, GOT_SETDIST);
    if (s) {
        g_real_setdist = (void (*)(void *, unsigned, unsigned, unsigned, unsigned)) *s;
        *s = (void *) my_setdist;
        g_found++;
    }
    s = slot_at(base, GOT_UPDCONST);
    if (s) {
        g_real_upd = (void (*)(void *)) *s;
        *s = (void *) my_upd;
        g_found++;
    }
    s = slot_at(base, GOT_GLUNIFORMMATRIX4FV);
    if (s) {
        g_real_mat4 = (void (*)(int, int, unsigned char, const float *)) *s;
        *s = (void *) my_mat4;
        g_found++;
    }
    s = slot_at(base, GOT_GLUNIFORM1F);
    if (s) {
        g_real_u1f = (void (*)(int, float)) *s;
        *s = (void *) my_u1f;
        g_found++;
    }
    s = slot_at(base, GOT_GLUNIFORM1I);
    if (s) {
        g_real_u1i = (void (*)(int, int)) *s;
        *s = (void *) my_u1i;
        g_found++;
    }
    s = slot_at(base, GOT_GLUNIFORM4FV);
    if (s) {
        g_real_u4f = (void (*)(int, int, const float *)) *s;
        *s = (void *) my_u4f;
        g_found++;
    }
    /* ★ glDrawElements：绘制时刻完整状态快照（定位畸变网格真正用的 program/uniform） */
    s = slot_at(base, GOT_GLDRAWELEMENTS);
    if (s) {
        g_real_drawelems = (void (*)(unsigned, int, unsigned, const void *)) *s;
        *s = (void *) my_drawelems;
        g_found++;
    }
    /* ★ glUseProgram：维护当前 program（解决 per-program location 歧义） */
    s = slot_at(base, GOT_GLUSEPROGRAM);
    if (s) {
        g_real_useprog = (void (*)(unsigned)) *s;
        *s = (void *) my_useprog;
        g_found++;
    }
    s = slot_at(base, GOT_GLUNIFORM3F);
    if (s) {
        g_real_u3f = (void (*)(int, float, float, float)) *s;
        *s = (void *) my_u3f;
        g_found++;
    }
    /* ★ 顶点缓冲：拿原厂真实 UV 表 */
    s = slot_at(base, GOT_GLBUFFERDATA);
    if (s) {
        g_real_bufdata = (void (*)(int, int, const void *, int)) *s;
        *s = (void *) my_bufdata;
        g_found++;
    }
    s = slot_at(base, GOT_GLVERTEXATTRIBP);
    if (s) {
        g_real_vap = (void (*)(unsigned, int, unsigned, unsigned char, int, const void *)) *s;
        *s = (void *) my_vap;
        g_found++;
    }
    /* 视口: 畸变 pass 的 UV 要铺到多大的靶子 */
    s = slot_at(base, GOT_GLVIEWPORT);
    if (s) {
        g_real_viewport = (void (*)(int, int, int, int)) *s;
        *s = (void *) my_viewport;
        g_found++;
    }
    /* 纹理分配: 眼睛缓冲尺寸 */
    s = slot_at(base, GOT_GLTEXIMAGE2D);
    if (s) {
        g_real_teximage = (void (*)(unsigned, int, int, int, int, int, unsigned, unsigned, const void *)) *s;
        *s = (void *) my_teximage;
        g_found++;
    }
    s = slot_at(base, GOT_GLTEXIMAGE3D);
    if (s) {
        g_real_teximage3d = (void (*)(unsigned, int, int, int, int, int, int, unsigned, unsigned, const void *)) *s;
        *s = (void *) my_teximage3d;
        g_found++;
    }
    s = slot_at(base, GOT_GLBINDFBO);
    if (s) {
        g_real_bindfbo = (void (*)(unsigned, unsigned)) *s;
        *s = (void *) my_bindfbo;
        g_found++;
    }
    s = slot_at(base, GOT_GLFBOTEX2D);
    if (s) {
        g_real_fbotex2d = (void (*)(unsigned, unsigned, unsigned, unsigned, int)) *s;
        *s = (void *) my_fbotex2d;
        g_found++;
    }
    s = slot_at(base, GOT_GLFBOTEXLAYER);
    if (s) {
        g_real_fbotexlayer = (void (*)(unsigned, unsigned, unsigned, int, int)) *s;
        *s = (void *) my_fbotexlayer;
        g_found++;
    }
    s = slot_at(base, GOT_GLDRAWARRAYS);
    if (s) {
        g_real_drawarrays = (void (*)(unsigned, int, int)) *s;
        *s = (void *) my_drawarrays;
        g_found++;
    }
    s = slot_at(base, GOT_GLACTIVETEX);
    if (s) {
        g_real_activetex = (void (*)(unsigned)) *s;
        *s = (void *) my_activetex;
        g_found++;
    }
    s = slot_at(base, GOT_GLBINDTEX);
    if (s) {
        g_real_bindtex = (void (*)(unsigned, unsigned)) *s;
        *s = (void *) my_bindtex;
        g_found++;
    }
    return 1;
}

static volatile int g_installed = 0;

jint Java_com_vrglass_hv32_HvGrab_nativeInstall(void *env, void *clazz, void *path) {
    (void) env;
    (void) clazz;
    if (!path) {
        return -3;
    }
    /* ★ GOT 换槽不可逆：重复安装会把真函数指针读成我们自己的包装，
     *   套成自递归/断链（历史现场 install=12/24/36/48，mat4 冻结在 20780）。
     *   这里做硬幂等：已装就直接返回，不再重装。 */
    if (g_installed) {
        __android_log_print(LOGI, TAG, "已安装过，跳过重复安装(hooks=%d)", g_found);
        return g_found > 0 ? g_found : 1;
    }
    /* JNI 的 jstring 是 VM 内部句柄，不是 char*：必须走 GetStringUTFChars */
    typedef const char *(*getstrfn)(void *env, void *str, unsigned char *isCopy);
    typedef void (*relstrfn)(void *env, void *str, const char *chars);
    void **vt = *(void ***) env;
    getstrfn gs = (getstrfn) vt[169];   /* JNIEnv 虚表索引 169 = GetStringUTFChars */
    relstrfn rs = (relstrfn) vt[170];   /* 170 = ReleaseStringUTFChars */
    unsigned char isCopy = 0;
    const char *p = gs ? gs(env, path, &isCopy) : 0;
    if (!p) {
        return -3;
    }
    int i = 0;
    for (; i < 255 && p[i]; i++) {
        g_path[i] = p[i];
    }
    g_path[i] = 0;
    unlink(g_path);
    if (rs) {
        rs(env, path, p);
    }
    g_fd = open(g_path, O_WRONLY | O_CREAT | O_TRUNC, 0644);
    if (g_fd < 0) {
        __android_log_print(LOGE, TAG, "open 失败(%d): %s", g_fd, g_path);
        return -1;
    }
    g_writer_run = 1;
    unsigned long th;
    pthread_create(&th, 0, writer_main, 0);
    void *h = dlopen("libvrsdk.so", RTLD_NOW);
    if (!h) {
        __android_log_print(LOGE, TAG, "dlopen libvrsdk.so 失败: %s", dlerror());
        return -2;
    }
    dl_iterate_phdr(phdr_cb, 0);
    g_installed = (g_found > 0);
    __android_log_print(LOGI, TAG, "安装完成 hooks=%d path=%s", g_found, g_path);
    return g_found;
}

jint Java_com_vrglass_hv32_HvGrab_nativeStats(void *env, void *clazz, jint which) {
    (void) env;
    (void) clazz;
    switch (which) {
        case 0: return g_helmet_calls;
        case 1: return g_gp_calls;
        case 2: return g_setdist_calls;
        case 3: return g_upd_calls;
        case 4: return g_getuv_calls;
        case 5: return g_mat_calls;
        case 6: return g_u_calls;
        case 7: return g_drops;
        case 10: return g_mat_seen[0];
        case 11: return g_mat_seen[1];
        case 12: return g_mat_seen[2];
        case 13: return g_mat_seen[3];
        case 14: return g_mat_seen[4];
        case 15: return g_mat_seen[5];
        case 16: return g_mat_seen[6];
        case 17: return g_mat_seen[7];
        case 40: return g_draw_calls;
        case 41: return g_draw_captured;
        case 42: return g_vbo_len;
        case 43: return g_draw_dumped;
        case 20: return g_prog_n;
        case 21: case 22: case 23: case 24: case 25: case 26: case 27: case 28:
        case 29: case 30: case 31: case 32: case 33: case 34: case 35: case 36: {
            int i = which - 21;
            return i < g_prog_n ? g_prog_calls[i] : 0;
        }
        case 18: return g_buf_calls;
        case 19: return g_vap_calls;
        default: return (jint) g_seq;
    }
}

jint Java_com_vrglass_hv32_HvGrab_nativeSetEnable(void *env, void *clazz, jint on) {
    (void) env;
    (void) clazz;
    if (on) {
        for (int i = 0; i < 64; i++) {
            g_mat_have[i] = 0;
        }
        g_getuv_calls = 0;
    }
    g_enable = on ? 1 : 0;
    return g_enable;
}

jint Java_com_vrglass_hv32_HvGrab_nativeSetMatStride(void *env, void *clazz, jint n) {
    (void) env;
    (void) clazz;
    g_mat_stride = n < 1 ? 1 : n;
    return g_mat_stride;
}

jint Java_com_vrglass_hv32_HvGrab_nativeFlush(void *env, void *clazz) {
    (void) env;
    (void) clazz;
    /* 等队列清空（渲染线程仍会写，最多等 2 秒） */
    extern int sched_yield(void);
    for (int i = 0; i < 200000; i++) {
        if (g_qtail == g_qhead) {
            break;
        }
        sched_yield();
    }
    return g_qhead;
}

/* 把记录文件复制到指定路径（app 自己的外部目录，shell 可读） */
jint Java_com_vrglass_hv32_HvGrab_nativeDumpTo(void *env, void *clazz, void *jpath) {
    typedef const char *(*getstrfn)(void *env, void *str, unsigned char *isCopy);
    typedef void (*relstrfn)(void *env, void *str, const char *chars);
    void **vt = *(void ***) env;
    getstrfn gs = (getstrfn) vt[169];
    relstrfn rs = (relstrfn) vt[170];
    if (!jpath) {
        return -3;
    }
    unsigned char isCopy = 0;
    const char *p = gs(env, jpath, &isCopy);
    if (!p) {
        return -3;
    }
    char dst[256];
    int i = 0;
    for (; i < 255 && p[i]; i++) {
        dst[i] = p[i];
    }
    dst[i] = 0;
    if (rs) {
        rs(env, jpath, p);
    }
    Java_com_vrglass_hv32_HvGrab_nativeFlush(0, 0);
    if (g_fd >= 0) {
        close(g_fd);         /* 先关，保证缓冲全部落盘 */
        g_fd = -1;
    }
    int in = open(g_path, 0 /* O_RDONLY */, 0);
    if (in < 0) {
        return -1;
    }
    int out = open(dst, O_WRONLY | O_CREAT | O_TRUNC, 0666);
    if (out < 0) {
        close(in);
        return -2;
    }
    unsigned char buf[4096];
    long total = 0;
    for (;;) {
        long n = read(in, buf, 4096);
        if (n <= 0) {
            break;
        }
        write(out, buf, (unsigned long) n);
        total += n;
    }
    close(in);
    close(out);
    return (jint) total;
}

jint Java_com_vrglass_hv32_HvGrab_nativeClose(void *env, void *clazz) {
    (void) env;
    (void) clazz;
    g_enable = 0;
    Java_com_vrglass_hv32_HvGrab_nativeFlush(0, 0);
    if (g_fd >= 0) {
        close(g_fd);
        g_fd = -1;
    }
    return 0;
}
