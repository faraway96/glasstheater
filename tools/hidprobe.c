/* hidprobe — 华为 VR Glass IMU 激活探测 (12d1:107E hidraw vendor FF00 接口)
 * 协议依据:
 *  - 内核 hid-vr.c: ioctl nr6=SET_FEATURE(HIDIOCSFEATURE), nr7=GET_FEATURE
 *  - PC 驱动 Hmd.dll: SET_FEATURE report 0x04 payload {02 0E 01} → PC 模式
 *  - libWalleDev.so: ActiveDev = HIDIOCSFEATURE(5) {0x05, type&0x7E, 0,0,0}
 *  - IMU 流 = interrupt IN report id 1, 59B payload (hidraw read 60B)
 * 用法(需 root): su -c hidprobe
 */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <unistd.h>
#include <sys/ioctl.h>
#include <sys/select.h>
#include <sys/time.h>

#define HIDIOCSFEATURE(len) ((3u<<30)|((len)<<16)|(0x48<<8)|0x06)
#define HIDIOCGFEATURE(len) ((3u<<30)|((len)<<16)|(0x48<<8)|0x07)

static const char *hiderr(int e) {
    switch (e) {
        case EPIPE: return "EPIPE(STALL)";
        case EOPNOTSUPP: return "EOPNOTSUPP";
        case EINVAL: return "EINVAL";
        case EACCES: return "EACCES";
        case ENODEV: return "ENODEV";
        case EAGAIN: return "EAGAIN";
        default: return "errno";
    }
}

static void hexdump(const char *tag, const unsigned char *b, int n) {
    printf("  %s[%d]:", tag, n);
    for (int i = 0; i < n && i < 64; i++) printf(" %02x", b[i]);
    if (n > 64) printf(" ...(%d)", n);
    printf("\n");
    fflush(stdout);
}

/* 找 12d1:107E 的 hidraw 节点, 失败返回 -1 */
static int find_glass_hidraw(char *out, size_t outsz, int want_pid) {
    DIR *d = opendir("/sys/class/hidraw");
    if (!d) { printf("opendir /sys/class/hidraw: %s\n", strerror(errno)); return -1; }
    struct dirent *e;
    int found = -1;
    while ((e = readdir(d))) {
        if (strncmp(e->d_name, "hidraw", 6)) continue;
        char path[256], uev[512];
        snprintf(path, sizeof(path), "/sys/class/hidraw/%s/device/uevent", e->d_name);
        int f = open(path, O_RDONLY);
        if (f < 0) continue;
        int n = read(f, uev, sizeof(uev) - 1);
        close(f);
        if (n <= 0) continue;
        uev[n] = 0;
        unsigned vid = 0, pid = 0;
        char *id = strstr(uev, "HID_ID=");
        if (id && sscanf(id, "HID_ID=%*x:%x:%x", &vid, &pid) == 2) {
            printf("%s -> %04x:%04x\n", e->d_name, vid, pid);
            if (vid == 0x12d1 && pid == want_pid && found < 0) {
                snprintf(out, outsz, "/dev/%s", e->d_name);
                found = 0;
            }
        }
    }
    closedir(d);
    return found;
}

/* 监听 ms 毫秒, 按包长统计, 命中时打印前几个样本; 返回收到的包数 */
static long monitor(int fd, int ms, const char *phase) {
    long total = 0, per[256] = {0};
    unsigned char sample[256][64];
    int sample_len[256] = {0};
    struct timeval t0, now;
    gettimeofday(&t0, NULL);
    printf("[%s] 监听 %dms ...\n", phase, ms);
    fflush(stdout);
    for (;;) {
        gettimeofday(&now, NULL);
        int el = (now.tv_sec - t0.tv_sec) * 1000 + (now.tv_usec - t0.tv_usec) / 1000;
        if (el >= ms) break;
        fd_set rf;
        FD_ZERO(&rf);
        FD_SET(fd, &rf);
        struct timeval tv = {0, 50000};
        int r = select(fd + 1, &rf, NULL, NULL, &tv);
        if (r <= 0) continue;
        unsigned char buf[512];
        int n = read(fd, buf, sizeof(buf));
        if (n <= 0) {
            if (n < 0 && errno != EAGAIN && errno != EINTR)
                printf("  read err: %s\n", hiderr(errno));
            continue;
        }
        total++;
        if (n < 256) {
            per[n]++;
            if (sample_len[n] < 3) {
                memcpy(sample[n] + sample_len[n] * 64, buf, n < 64 ? n : 64);
                sample_len[n]++;
            }
        }
    }
    for (int i = 0; i < 256; i++) {
        if (!per[i]) continue;
        printf("  长度=%d: %ld 包\n", i, per[i]);
        unsigned char *p = sample[i];
        for (int k = 0; k < sample_len[i]; k++)
            hexdump("    样本", p + k * 64, i < 64 ? i : 64);
    }
    printf("  [%s] 共 %ld 包\n", phase, total);
    fflush(stdout);
    return total;
}

static void try_get(int fd, int len, const char *name) {
    unsigned char buf[128] = {0};
    int r = ioctl(fd, HIDIOCGFEATURE(len), buf);
    if (r >= 0) {
        printf("GET %s(%dB) OK r=%d\n", name, len, r);
        hexdump("  ", buf, r > 0 ? r : len);
    } else {
        printf("GET %s(%dB) 失败: %s\n", name, len, hiderr(errno));
    }
    fflush(stdout);
}

static int try_set(int fd, const unsigned char *b, int len, const char *name) {
    int r = ioctl(fd, HIDIOCSFEATURE(len), (void *)b);
    if (r >= 0) printf("SET %s OK (r=%d)\n", name, r);
    else printf("SET %s 失败: %s\n", name, hiderr(errno));
    fflush(stdout);
    return r;
}

int main(void) {
    char dev[64];
    printf("== hidraw 枚举 ==\n");
    if (find_glass_hidraw(dev, sizeof(dev), 0x107E) < 0) {
        printf("未找到 12d1:107E (GLASS HID), 眼镜未连接?\n");
        /* 1092 CV10 也列一下 */
        char d2[64];
        if (find_glass_hidraw(d2, sizeof(d2), 0x1092) == 0)
            printf("(找到 CV10: %s)\n", d2);
        return 1;
    }
    printf("目标: %s\n", dev);
    int fd = open(dev, O_RDWR | O_NONBLOCK);
    if (fd < 0) {
        printf("open RDWR 失败: %s, 改 RDONLY\n", strerror(errno));
        fd = open(dev, O_RDONLY | O_NONBLOCK);
        if (fd < 0) { printf("open RDONLY 也失败: %s\n", strerror(errno)); return 2; }
        printf("(只读模式: 激活将不可用)\n");
    }

    printf("\n== 信息读取 ==\n");
    try_get(fd, 4, "vendor");
    try_get(fd, 62, "version");
    try_get(fd, 48, "optical");
    try_get(fd, 16, "offset");
    try_get(fd, 80, "halliday");

    printf("\n== 基线监听(未激活) ==\n");
    long base = monitor(fd, 2000, "baseline");
    if (base >= 20) {
        printf("\n流已存在, 无需激活!\n");
        return 0;
    }

    printf("\n== 激活尝试 1: PC 模式 SET_FEATURE 0x04 {04 02 0E 01} ==\n");
    const unsigned char pc[4] = {0x04, 0x02, 0x0E, 0x01};
    if (try_set(fd, pc, 4, "PC-mode")) {
        if (monitor(fd, 5000, "pc-mode") >= 10) {
            printf("\n✅ PC 模式激活成功, IMU 流已出现!\n");
            monitor(fd, 2000, "确认");
            return 0;
        }
    }

    printf("\n== 激活尝试 2: 移动模式 0x05 × type 枚举 ==\n");
    const int types[] = {0x02, 0x04, 0x06, 0x08, 0x0A, 0x0C, 0x0E, 0x22, 0x24, 0x26};
    for (unsigned i = 0; i < sizeof(types) / sizeof(types[0]); i++) {
        unsigned char mb[5] = {0x05, (unsigned char) types[i], 0, 0, 0};
        char name[32];
        snprintf(name, sizeof(name), "mobile type=0x%02x", types[i]);
        printf("\n-- type 0x%02x --\n", types[i]);
        if (try_set(fd, mb, 5, name) < 0) continue;
        if (monitor(fd, 2500, name) >= 10) {
            printf("\n✅ 激活成功: 0x05 type=0x%02x!\n", types[i]);
            monitor(fd, 2000, "确认");
            return 0;
        }
    }

    printf("\n❌ 所有激活路径均未产生 IMU 流\n");
    printf("后续: USBPcap 抓 PC 驱动 / 反汇编 driver_huaweiVR.dll WriteFile 调用点\n");
    return 3;
}
