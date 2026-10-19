/* hwvr_probe.c —— 无 libc 的 aarch64 探针：直接对华为内核字符设备 /dev/hwvr1 发 ioctl
 *
 * 背景（来自 libWalleDev.so 逆向）：
 *   WalleCommon::ioGetGlassOpticalInfo(): buf[0]=9; ioctl(fd, 0xC0304807, buf)
 *       → 0xC0304807 = _IOC(READ|WRITE,'H',0x07,48) = HIDIOCGFEATURE(48)
 *   WalleCommon::ioGetOffsetInfo()      : 16 字节 HelmetOffsetInfo（同样 report 9 家族）
 *   WalleCommon::ioActiveDev(DEVICE_TYPE): ioctl(fd, 0xC0054806, buf)
 *       → 0xC0054806 = HIDIOCSFEATURE(5)，buf[0]=5, buf[1..4]=DEVICE_TYPE & 0x7E
 *   fd 来源：sprintf("/dev/%s","hwvr1") + open()
 *
 * 这个程序把上面几个调用全部试一遍，并把每种 (report id, size) 组合的返回值和
 * 数据原样打出来 —— 目的是在**华为手机上**（驱动存在）拿到真实的 48 字节光学标定，
 * 或至少确认 shell 用户能不能打开这个节点。
 *
 * 编译：clang --target=aarch64-linux-android21 -nostdlib -static -fuse-ld=lld \
 *              -Wl,-e,_start -O1 -o hwvr_probe hwvr_probe.c
 */
typedef unsigned long u64;
typedef long i64;
typedef unsigned int u32;
typedef unsigned char u8;

static long sys6(long n, long a, long b, long c, long d, long e, long f) {
    register long x8 __asm__("x8") = n;
    register long x0 __asm__("x0") = a;
    register long x1 __asm__("x1") = b;
    register long x2 __asm__("x2") = c;
    register long x3 __asm__("x3") = d;
    register long x4 __asm__("x4") = e;
    register long x5 __asm__("x5") = f;
    __asm__ volatile("svc #0" : "+r"(x0)
                     : "r"(x8), "r"(x1), "r"(x2), "r"(x3), "r"(x4), "r"(x5)
                     : "memory");
    return x0;
}
#define SYS_write 64
#define SYS_openat 56
#define SYS_ioctl 29
#define SYS_close 57
#define SYS_exit 93
#define AT_FDCWD (-100)

static int slen(const char *s) { int n = 0; while (s[n]) n++; return n; }

static void puts_(const char *s) { sys6(SYS_write, 1, (long) s, slen(s), 0, 0, 0); }

static void puthex(u32 v) {
    char b[11]; b[0] = '0'; b[1] = 'x';
    for (int i = 0; i < 8; i++) {
        int nib = (v >> ((7 - i) * 4)) & 0xF;
        b[2 + i] = (char) (nib < 10 ? '0' + nib : 'a' + nib - 10);
    }
    b[10] = 0;
    puts_(b);
}

static void putdec(long v) {
    char b[24]; int i = 23; b[i] = 0;
    int neg = 0;
    if (v < 0) { neg = 1; v = -v; }
    if (v == 0) b[--i] = '0';
    while (v > 0) { b[--i] = (char) ('0' + (v % 10)); v /= 10; }
    if (neg) b[--i] = '-';
    puts_(&b[i]);
}

static void putbytes(const u8 *p, int n) {
    for (int i = 0; i < n; i++) {
        u8 v = p[i];
        char t[3];
        t[0] = (char) ((v >> 4) < 10 ? '0' + (v >> 4) : 'a' + (v >> 4) - 10);
        t[1] = (char) ((v & 15) < 10 ? '0' + (v & 15) : 'a' + (v & 15) - 10);
        t[2] = 0;
        puts_(t);
        if ((i & 15) == 15) puts_(" ");
    }
}

#define HIDIOCGFEATURE(len) (0xC0000000u | ((u32) (len) << 16) | ('H' << 8) | 0x07u)
#define HIDIOCSFEATURE(len) (0xC0000000u | ((u32) (len) << 16) | ('H' << 8) | 0x06u)

static u8 buf[512];

static void try_get(int fd, int rid, int size) {
    for (int i = 0; i < 512; i++) buf[i] = 0;
    buf[0] = (u8) rid;
    u32 cmd = HIDIOCGFEATURE(size);
    long r = sys6(SYS_ioctl, fd, cmd, (long) buf, 0, 0, 0);
    puts_("  GETFEATURE rid=");
    putdec(rid);
    puts_(" size=");
    putdec(size);
    puts_(" cmd=");
    puthex(cmd);
    puts_(" ret=");
    putdec(r);
    if (r >= 0) {
        puts_(" data=");
        putbytes(buf, size < 64 ? size : 64);
    }
    puts_("\n");
}

void _start(void) {
    puts_("=== hwvr_probe (aarch64, no-libc) ===\n");

    const char *paths[3];
    paths[0] = "/dev/hwvr1";
    paths[1] = "/dev/hwvr0";
    paths[2] = "/dev/hwvr2";

    for (int p = 0; p < 3; p++) {
        puts_("open ");
        puts_(paths[p]);
        long fd = sys6(SYS_openat, AT_FDCWD, (long) paths[p], 0 /*O_RDONLY*/, 0, 0, 0);
        if (fd < 0) { puts_("  (O_RDONLY 失败, errno="); putdec(-fd); puts_(") 改试 O_RDWR\n"); fd = sys6(SYS_openat, AT_FDCWD, (long) paths[p], 2 /*O_RDWR*/, 0, 0, 0); }
        puts_(" -> fd=");
        putdec(fd);
        puts_("\n");
        if (fd < 0) continue;

        /* 1) 厂商原始调用：report 9，请求 48 字节 */
        try_get((int) fd, 9, 48);
        /* 2) 同一 report 只请求 16 字节（我们在三星机上唯一能拿到的那份） */
        try_get((int) fd, 9, 16);
        /* 3) 全 report 扫描：找真正的 48 字节来源 */
        for (int rid = 0; rid <= 16; rid++) {
            try_get((int) fd, rid, 48);
        }
        /* 4) 激活设备：ioActiveDev 的 SET_FEATURE(5) */
        for (int i = 0; i < 512; i++) buf[i] = 0;
        buf[0] = 5;
        u32 dt = 1;                      /* 我们的机型实测 deviceType==1 (WalleX) */
        buf[1] = (u8) (dt & 0x7E); buf[2] = 0; buf[3] = 0; buf[4] = 0;
        long r = sys6(SYS_ioctl, (int) fd, (long) HIDIOCSFEATURE(5), (long) buf, 0, 0, 0);
        puts_("SETFEATURE(5) ret=");
        putdec(r);
        puts_("\n");
        /* 激活后再试一次 48 */
        try_get((int) fd, 9, 48);

        sys6(SYS_close, (int) fd, 0, 0, 0, 0, 0);
    }
    puts_("=== done ===\n");
    sys6(SYS_exit, 0, 0, 0, 0, 0, 0);
}
