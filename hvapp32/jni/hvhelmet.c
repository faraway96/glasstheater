/*
 * libhvhelmet —— 给 VRRenderImplCommon::getHelmetOffsetInfo 喂眼镜的真实光学偏移。
 *
 * ══ 为什么需要（全链反汇编证据，libvrsdk.so）══
 *   VRRenderWalleImpl::createTextureAndGeometry()            @0x687fc
 *     memset_s(sp+88, 16, 0, 16)
 *     getHelmetOffsetInfo(sp+88)                             @0x67398  ← 本钩子替换的就是它
 *     new(56) → VrDistortionRender::VrDistortionRender(
 *                   ENUM_DEVICE_TYPE, RenderCallBackSet, HelmetOffsetInfo=那16字节按值) @0x5f508
 *         → VrVBO::Init(HelmetOffsetInfo)                    @0x61b80
 *             → VrVBO::setDistortion(HelmetOffsetInfo)       @0x61bc0
 *                 c_i = 0.024f(字面池@0x61e18) × 0.001(double@0x61e10) × f_i
 *                 → 以 double 写进 VrDistortion+0x4c/0x50/0x54/0x58（参与建畸变网格）
 *
 *   结论：这 16 字节**确实进入计算**，合成系数 2.4e-5。
 *   按眼镜实测值 (1.0, -5.0, -1.0, 6.0) 得到
 *       c = (2.4e-5, -1.2e-4, -2.4e-5, 1.44e-4)
 *   折算到 2048² 眼睛纹理约 0.05 ~ 0.30 texel —— 亚像素量级，但它是**正确值**，
 *   缺了它等于眼睛光学中心偏了三分之一像素以内。
 *
 * ══ 为什么必须由我们注入 ══
 *   厂商的 VRRenderImplCommon::getHelmetOffsetInfo @0x67398 本身就是
 *     memset_s(局部16B,0) → Mediator::SendMessage(AMessage*) → 把该局部缓冲原样拷到出参
 *   —— 真值要靠消息对端**同步回填**。平台上没有 /dev/hwvr1（hwvr 是华为内核里的 HID
 *   子驱动，三星机不存在），对端不应答 → 我们这里恒为全零。
 *   真值只能在华为机上从眼镜的 HID feature report 读到（12d1:107e，id=9，size=16）：
 *       00 00 80 3f | 00 00 a0 c0 | 00 00 80 bf | 00 00 c0 40  =  1.0, -5.0, -1.0, 6.0
 *   所以把该真值作为**默认行为**注入。
 *
 * ══ 挂钩方式 ══
 *   libvrsdk.so 不定义该符号，内部调用走自己的 .got.plt 槽（vaddr 0x0011d118，
 *   ELF .rel.plt 实证）。dl_iterate_phdr 取加载基址 → mprotect 所在页为 RW → 换槽。
 *   该函数是纯填充语义（(this, out) 只写 out 的 16 字节并返回 0），替换无副作用。
 *   出参若为 NULL 则退回原逻辑。
 */

typedef int jint;
typedef unsigned int uint32;

extern void *dlopen(const char *filename, int flags);
extern char *dlerror(void);
extern int __android_log_print(int prio, const char *tag, const char *fmt, ...);
extern int mprotect(void *addr, unsigned long len, int prot);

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
#define TAG "HV32-HELMET"

/* VRRenderImplCommon::getHelmetOffsetInfo(HelmetOffsetInfo*) 的 .got.plt 槽 */
#define GOT_VADDR_OFFSET 0x0011d118u

static int (*g_real_offset)(void *self, void *out);
static void **g_slot_offset;

/* 眼镜实测真值（华为机上 HID 读得），默认启用 */
static float g_helmet[4] = {1.0f, -5.0f, -1.0f, 6.0f};
static volatile int g_helmet_enable = 1;
static volatile int g_offset_calls = 0;
static int g_offset_logged = 0;

/**
 * 替换 VRRenderImplCommon::getHelmetOffsetInfo。
 * 只写 out 的 16 字节，不碰 this，返回 0（与原函数契约一致）。
 */
static int my_getHelmetOffsetInfo(void *self, void *out) {
    g_offset_calls++;
    if (!g_helmet_enable || out == 0) {
        /* 关闭注入或出参无效 → 完全走原逻辑，保证基线行为不被我们改变 */
        if (g_real_offset) {
            return g_real_offset(self, out);
        }
        return -1;
    }
    float *f = (float *) out;
    f[0] = g_helmet[0];
    f[1] = g_helmet[1];
    f[2] = g_helmet[2];
    f[3] = g_helmet[3];
    if (g_offset_logged < 4) {
        g_offset_logged++;
        __android_log_print(LOGI, TAG,
                            "★ HelmetOffsetInfo 注入(第%d次): %.5f %.5f %.5f %.5f"
                            " → c_i≈%.2e (2048² 上约 %.2f texel)",
                            g_offset_logged, f[0], f[1], f[2], f[3],
                            (double) (0.024f * 0.001f * f[3]), (double) (0.024f * 0.001f * f[3] * 2048));
    }
    return 0;
}

/* 后缀匹配 "libvrsdk.so"（不引 string.h） */
static int name_is_vrsdk(const char *path) {
    const char *pat = "libvrsdk.so";
    uint32 lp = 0, lq = 0;
    if (!path) {
        return 0;
    }
    while (path[lp]) lp++;
    while (pat[lq]) lq++;
    if (lp < lq) {
        return 0;
    }
    for (uint32 i = 0; i < lq; i++) {
        if (path[lp - lq + i] != pat[i]) {
            return 0;
        }
    }
    return 1;
}

static int phdr_cb(struct dl_phdr_info *info, unsigned long size, void *data) {
    (void) size;
    (void) data;
    if (!info->dlpi_name || !info->dlpi_name[0]) {
        return 0;   /* 主程序 */
    }
    if (!name_is_vrsdk(info->dlpi_name)) {
        return 0;
    }

    unsigned int target = info->dlpi_addr + GOT_VADDR_OFFSET;
    unsigned int page = target & ~0xFFFu;   /* 4K 页 */
    /* .got.plt 落在 GNU_RELRO 区间（实测 0x119660..0x11e000），只读 → 先放开写权限。
     * 写完保持 RW：运行时若再重定位会二次写入，RW 最稳。 */
    if (mprotect((void *) page, 0x1000, 3 /* RW */) != 0) {
        __android_log_print(LOGE, TAG, "mprotect RW 失败 @0x%08x", page);
        return 0;
    }
    g_slot_offset = (void **) target;
    g_real_offset = (int (*)(void *, void *)) *g_slot_offset;
    *g_slot_offset = (void *) my_getHelmetOffsetInfo;
    __android_log_print(LOGI, TAG,
                        "已挂钩 libvrsdk.so@0x%08x  getHelmetOffsetInfo GOT=0x%08x 原函数=%p",
                        (unsigned) info->dlpi_addr, target, (void *) g_real_offset);
    return 1;   /* 找到就停 */
}

/** 安装钩子。返回 0 = 成功；-1 = dlopen 失败；-2 = 未找到 libvrsdk.so 或 GOT 槽。 */
jint Java_com_vrglass_hv32_HvHelmet_nativeInstall(void *env, void *clazz) {
    (void) env;
    (void) clazz;
    void *h = dlopen("libvrsdk.so", RTLD_NOW);
    if (!h) {
        __android_log_print(LOGE, TAG, "dlopen libvrsdk.so 失败: %s", dlerror());
        return -1;
    }
    dl_iterate_phdr(phdr_cb, 0);
    if (!g_slot_offset) {
        __android_log_print(LOGE, TAG, "未找到 libvrsdk.so 或 getHelmetOffsetInfo 的 GOT 槽");
        return -2;
    }
    return 0;
}

/**
 * 设定注入的 4 个分量并开关注入（a,b,c,d = 眼镜实测值；enable 0=回原逻辑）。
 * 注意：该值在 createTextureAndGeometry() 时消费，改完需重启 app 才生效。
 * @return 0 = 槽已挂钩；-1 = 槽未挂钩
 */
jint Java_com_vrglass_hv32_HvHelmet_nativeSetHelmetOffset(void *env, void *clazz,
                                                          float a, float b, float c, float d,
                                                          jint enable) {
    (void) env;
    (void) clazz;
    g_helmet[0] = a;
    g_helmet[1] = b;
    g_helmet[2] = c;
    g_helmet[3] = d;
    g_helmet_enable = enable ? 1 : 0;
    g_offset_logged = 0;
    __android_log_print(LOGI, TAG,
                        "HelmetOffsetInfo 设定: %.5f %.5f %.5f %.5f enable=%d 槽=%p",
                        a, b, c, d, (int) g_helmet_enable, (void *) g_slot_offset);
    return g_slot_offset ? 0 : -1;
}

/** getHelmetOffsetInfo 被调用次数（>0 才算挂对、且厂商确实走了这条链路）。 */
jint Java_com_vrglass_hv32_HvHelmet_nativeOffsetCalls(void *env, void *clazz) {
    (void) env;
    (void) clazz;
    return g_offset_calls;
}

/** 当前是否启用注入（1/0）。 */
jint Java_com_vrglass_hv32_HvHelmet_nativeEnabled(void *env, void *clazz) {
    (void) env;
    (void) clazz;
    return g_helmet_enable;
}
