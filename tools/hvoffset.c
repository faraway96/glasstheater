/* hvoffset — 直接向眼镜读 HelmetOffsetInfo(16B) 与 GlassOpticalInfo(48B)
 *
 * 依据（全部来自本仓库逆向，可复核）：
 *   libWalleDev.so:WalleCommon::ioGetOffsetInfo()      @0x106ac
 *       buf[0]=9 ; ioctl(mHid, 0xc0104807, buf) ; memcpy_s(this+0xe8, 16, buf, 16)
 *   libWalleDev.so:WalleCommon::ioGetGlassOpticalInfo() @0x1055c
 *       buf[0]=9 ; ioctl(mHid, 0xc0304807, buf) ; memcpy_s(this+0xb8, 48, buf, 48)
 *   命令字就是标准 HID feature report：
 *       _IOWR('H',7,len) == HIDIOCGFEATURE(len)   (Linux hidraw.h)
 *       len=16 -> 0xC0104807      len=48 -> 0xC0304807
 *   内核 hid-vr.c 的 hw_hidraw_ioctl 透传 HIDIOCG/SFEATURE 到 hidraw，
 *   所以只要能打开对应的 /dev/hidrawN，就能直接取到这 16 字节。
 *
 * 设备映射（实测）：
 *   hidraw0 <- 12d1:1092 HUAWEI GLASS CV10 (if 1.3)
 *   hidraw1 <- 12d1:107e HUAWEI GLASS HID  (if 1.3)
 *   hidraw2 <- 12d1:107e HUAWEI GLASS HID  (if 1.4)
 *
 * 另有 WalleCommon::ioGetVersionInfo / IoGetHallidayVersionInfo 等，同族命令字。
 *
 * 用法(root): hvoffset [dev...]       默认扫 /dev/hidraw0..3
 */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <unistd.h>
#include <sys/ioctl.h>

#define HIDIOCGFEATURE(len) ((3u<<30)|((len)<<16)|(0x48<<8)|0x07)
#define HIDIOCGFEATURE_L(len) ((3ul<<30)|((unsigned long)(len)<<16)|(0x48ul<<8)|0x07ul)

static const char *hiderr(int e) {
    switch (e) {
        case EPIPE:      return "EPIPE(STALL)";
        case EOPNOTSUPP: return "EOPNOTSUPP";
        case EINVAL:     return "EINVAL";
        case EACCES:     return "EACCES";
        case ENODEV:     return "ENODEV";
        case EAGAIN:     return "EAGAIN";
        case ENOENT:     return "ENOENT";
        default:         return "errno";
    }
}

static void dump(const char *tag, const unsigned char *b, int n) {
    printf("    %-22s[%d]:", tag, n);
    for (int i = 0; i < n; i++) printf(" %02x", b[i]);
    printf("\n");
    /* 同时给 float 解释（本结构体大概率是 4 个 float） */
    if (n % 4 == 0 && n <= 48) {
        printf("    %-22s    f32:", "");
        for (int i = 0; i < n; i += 4) {
            float f;
            memcpy(&f, b + i, 4);
            printf(" [%d]=%.6f", i / 4, f);
        }
        printf("\n");
    }
}

/* 读一个 HID feature report。返回 payload 长度(不含 report id)或 -1 */
static int get_feature(int fd, unsigned char reportId, unsigned char *buf, int len) {
    unsigned char tmp[64];
    if (len > 63) return -1;
    memset(tmp, 0, sizeof(tmp));
    tmp[0] = reportId;
    int r = ioctl(fd, HIDIOCGFEATURE_L(len + 1), tmp);
    if (r < 0) return -r;
    memcpy(buf, tmp + 1, len);   /* 跳过 report id */
    return len;
}

int main(int argc, char **argv) {
    char devs[8][64];
    int nd = 0;
    if (argc > 1) {
        for (int i = 1; i < argc && nd < 8; i++) snprintf(devs[nd++], 64, "%s", argv[i]);
    } else {
        for (int i = 0; i < 8 && nd < 8; i++) {
            char p[64];
            snprintf(p, sizeof(p), "/dev/hidraw%d", i);
            if (access(p, F_OK) == 0) snprintf(devs[nd++], 64, "%s", p);
        }
    }
    printf("=== 候选设备 %d 个 ===\n", nd);
    for (int i = 0; i < nd; i++) printf("   %s\n", devs[i]);
    printf("\n");

    for (int i = 0; i < nd; i++) {
        const char *path = devs[i];
        int fd = open(path, O_RDWR | O_NONBLOCK);
        if (fd < 0) fd = open(path, O_RDONLY | O_NONBLOCK);
        printf("--- %s  open -> %d %s\n", path, fd, fd < 0 ? strerror(errno) : "OK");
        if (fd < 0) continue;

        /* 读 USB 身份，便于判断哪个是眼镜主接口 */
        char linkp[128], uev[512] = {0};
        snprintf(linkp, sizeof(linkp), "/sys/class/hidraw/hidraw%d/device/uevent", i);
        FILE *fp = fopen(linkp, "r");
        if (fp) {
            size_t n = fread(uev, 1, sizeof(uev) - 1, fp);
            uev[n] = 0;
            fclose(fp);
            char *nl = strchr(uev, '\n');
            if (nl) *nl = 0;
            printf("    uevent: %s\n", uev);
        }

        /* report id=9 是 ioGetOffsetInfo / ioGetGlassOpticalInfo 用的（buf[0]=9） */
        unsigned char b16[16], b48[48], b62[62], b80[80];

        int r = get_feature(fd, 9, b16, 16);
        printf("    GET_FEATURE id=9 len=16 (0xC0104807) -> %s\n",
               r == 16 ? "OK" : hiderr(-r));
        if (r == 16) dump("HelmetOffsetInfo", b16, 16);

        r = get_feature(fd, 9, b48, 48);
        printf("    GET_FEATURE id=9 len=48 (0xC0304807) -> %s\n",
               r == 48 ? "OK" : hiderr(-r));
        if (r == 48) dump("GlassOpticalInfo", b48, 48);

        r = get_feature(fd, 9, b62, 62);
        printf("    GET_FEATURE id=9 len=62 (0xC03E4807) -> %s\n",
               r == 62 ? "OK" : hiderr(-r));
        if (r == 62) dump("VersionInfo", b62, 62);

        r = get_feature(fd, 9, b80, 80);
        printf("    GET_FEATURE id=9 len=80 (0xC0504807) -> %s\n",
               r == 80 ? "OK" : hiderr(-r));
        if (r == 80) dump("HallidayVersionInfo", b80, 80);

        /* report id=4 / 0 也试，排除 report id 差异 */
        unsigned char t[48];
        for (int rid = 0; rid <= 4; rid++) {
            int rr = get_feature(fd, (unsigned char) rid, t, 16);
            printf("    probe id=%d len=16 -> %s\n", rid, rr == 16 ? "OK" : hiderr(-rr));
            if (rr == 16) dump("payload", t, 16);
        }

        close(fd);
        printf("\n");
    }
    return 0;
}
