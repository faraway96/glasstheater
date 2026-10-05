/* hidprobe3 — 多 hidraw 候选逐个试激活, bulk EP81/82/83 + HID 中断 IN 并发监听
 * 依据: hid-vr.c(SET/GET_FEATURE), Hmd.dll(0x04{02 0E 01} PC模式), libWalleDev(0x05×type) */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <unistd.h>
#include <pthread.h>
#include <sys/ioctl.h>
#include <sys/select.h>
#include <sys/time.h>

#define HIDIOCSFEATURE(len) ((3u<<30)|((len)<<16)|(0x48<<8)|0x06)
#define HIDIOCGFEATURE(len) ((3u<<30)|((len)<<16)|(0x48<<8)|0x07)
#define USBDEVFS_CLAIMINTERFACE 0x8004550F
#define USBDEVFS_BULK          0xC0185504

static volatile int g_stop = 0;
static volatile long g_pkts = 0, g_bulkpkts = 0;
static int g_ufd = -1;
static int g_hn = 0;
static char g_hp[8][64];
static int g_hfd[8];

struct bulkreq { unsigned ep; int len; int timeout; void *data; };

static void *bulk_reader(void *arg) {
    long ep = (long) arg;
    static char buf[512];
    while (!g_stop) {
        struct bulkreq req = { (unsigned) ep, 512, 300, buf };
        int r = ioctl(g_ufd, USBDEVFS_BULK, &req);
        if (r < 0) { usleep(30000); continue; }
        if (req.len > 0) {
            g_bulkpkts++;
            printf("[EP%lx] %dB:", ep, req.len);
            for (int i = 0; i < req.len && i < 40; i++) printf(" %02x", (unsigned char) buf[i]);
            printf("\n"); fflush(stdout);
        }
    }
    return NULL;
}

static void *hid_reader(void *arg) {
    (void) arg;
    static unsigned char b[512];
    while (!g_stop) {
        fd_set rf;
        FD_ZERO(&rf);
        int mx = -1;
        for (int i = 0; i < g_hn; i++)
            if (g_hfd[i] > 0) { FD_SET(g_hfd[i], &rf); if (g_hfd[i] > mx) mx = g_hfd[i]; }
        if (mx < 0) { usleep(50000); continue; }
        struct timeval tv = {0, 50000};
        if (select(mx + 1, &rf, NULL, NULL, &tv) <= 0) continue;
        for (int i = 0; i < g_hn; i++) {
            if (g_hfd[i] > 0 && FD_ISSET(g_hfd[i], &rf)) {
                int n = read(g_hfd[i], b, sizeof(b));
                if (n > 0) {
                    g_pkts++;
                    printf("[HID%s] %dB:", g_hp[i] + 5, n);
                    for (int k = 0; k < n && k < 40; k++) printf(" %02x", b[k]);
                    printf("\n"); fflush(stdout);
                }
            }
        }
    }
    return NULL;
}

static int hexline(const char *path, char *out, size_t n) {
    int f = open(path, O_RDONLY);
    if (f < 0) return -1;
    ssize_t r = read(f, out, n - 1);
    close(f);
    if (r < 0) return -1;
    out[r] = 0;
    while (r > 0 && (out[r-1] == '\n' || out[r-1] == '\r')) out[--r] = 0;
    return 0;
}

static void wait_ms(int ms) { usleep(ms * 1000); }

static int try_set(int hfd, const unsigned char *b, int n, const char *tag) {
    int r = ioctl(hfd, HIDIOCSFEATURE(n), (void *) b);
    printf("SET %s: %s\n", tag, r >= 0 ? "OK" : strerror(errno));
    fflush(stdout);
    return r;
}

int main(void) {
    DIR *d = opendir("/sys/class/hidraw");
    struct dirent *e;
    while (d && (e = readdir(d)) && g_hn < 8) {
        char p[256], v[256];
        if (strncmp(e->d_name, "hidraw", 6)) continue;
        snprintf(p, sizeof(p), "/sys/class/hidraw/%s/device/uevent", e->d_name);
        if (hexline(p, v, sizeof(v)) < 0) continue;
        if (strstr(v, "12D1") && strstr(v, "107E"))
            snprintf(g_hp[g_hn++], 64, "/dev/%s", e->d_name);
    }
    if (d) closedir(d);
    printf("hidraw 候选 %d 个:", g_hn);
    for (int i = 0; i < g_hn; i++) printf(" %s", g_hp[i]);
    printf("\n");
    if (g_hn == 0) { printf("眼镜 HID 未连接(重插一下线?)\n"); return 1; }

    char usb[64] = "";
    d = opendir("/sys/bus/usb/devices");
    while (d && (e = readdir(d))) {
        char p[256], v[128];
        if (strchr(e->d_name, ':')) continue;
        snprintf(p, sizeof(p), "/sys/bus/usb/devices/%s/idVendor", e->d_name);
        if (hexline(p, v, sizeof(v)) < 0 || strcasecmp(v, "12d1")) continue;
        snprintf(p, sizeof(p), "/sys/bus/usb/devices/%s/idProduct", e->d_name);
        if (hexline(p, v, sizeof(v)) < 0 || strcasecmp(v, "107e")) continue;
        snprintf(usb, sizeof(usb), "/dev/bus/usb/%s", e->d_name);
    }
    if (d) closedir(d);
    printf("usb 节点: %s\n", usb[0] ? usb : "-");

    for (int i = 0; i < g_hn; i++) g_hfd[i] = open(g_hp[i], O_RDWR | O_NONBLOCK);
    pthread_t hth;
    pthread_create(&hth, NULL, hid_reader, NULL);

    if (usb[0]) {
        g_ufd = open(usb, O_RDWR);
        if (g_ufd >= 0) {
            for (unsigned i = 0; i < 3; i++) {
                int r = ioctl(g_ufd, USBDEVFS_CLAIMINTERFACE, &i);
                printf("claim 接口%u: %s\n", i, r == 0 ? "OK" : strerror(errno));
            }
            pthread_t th[3];
            long eps[3] = {0x81, 0x82, 0x83};
            for (int i = 0; i < 3; i++) pthread_create(&th[i], NULL, bulk_reader, (void *) eps[i]);
        } else printf("open usb 失败: %s\n", strerror(errno));
    }
    fflush(stdout);

    /* GET 信息(每个候选都试) */
    for (int i = 0; i < g_hn; i++) {
        if (g_hfd[i] < 0) continue;
        unsigned char b[128];
        int lens[] = {4, 62, 48, 16, 80};
        const char *nm[] = {"vendor", "version", "optical", "offset", "halliday"};
        for (int k = 0; k < 5; k++) {
            memset(b, 0, sizeof(b));
            int r = ioctl(g_hfd[i], HIDIOCGFEATURE(lens[k]), b);
            if (r >= 0) {
                printf("[%s] GET %s:", g_hp[i] + 5, nm[k]);
                for (int j = 0; j < lens[k] && j < 24; j++) printf(" %02x", b[j]);
                printf("\n");
            }
        }
    }
    fflush(stdout);

    printf("\n== 基线 3s ==\n"); fflush(stdout);
    long p0 = g_pkts + g_bulkpkts;
    wait_ms(3000);
    if (g_pkts + g_bulkpkts - p0 > 5) printf("★ 基线就有流!\n");

    /* 阶段1: PC 模式逐候选 */
    int winner = -1;
    unsigned char pc[4] = {0x04, 0x02, 0x0E, 0x01};
    for (int i = 0; i < g_hn && winner < 0; i++) {
        if (g_hfd[i] < 0) continue;
        printf("\n== 候选 %s × PC模式 ==\n", g_hp[i] + 5); fflush(stdout);
        long p1 = g_pkts + g_bulkpkts;
        try_set(g_hfd[i], pc, 4, "PC 0x04{04 02 0E 01}");
        wait_ms(3000);
        if (g_pkts + g_bulkpkts - p1 > 5) winner = i;
    }

    /* 阶段2: 若无果, 0x05×type 矩阵在全部候选上跑 */
    int types[] = {0x02, 0x04, 0x06, 0x08, 0x0A, 0x0C, 0x0E, 0x22, 0x24, 0x26};
    for (int i = 0; i < g_hn && winner < 0; i++) {
        if (g_hfd[i] < 0) continue;
        for (unsigned k = 0; k < sizeof(types) / sizeof(types[0]) && winner < 0; k++) {
            unsigned char mb[5] = {0x05, (unsigned char) types[k], 0, 0, 0};
            printf("\n== 候选 %s × 0x05 type=0x%02x ==\n", g_hp[i] + 5, types[k]); fflush(stdout);
            long p1 = g_pkts + g_bulkpkts;
            try_set(g_hfd[i], mb, 5, "mobile");
            wait_ms(2500);
            if (g_pkts + g_bulkpkts - p1 > 5) winner = i;
        }
    }

    if (winner >= 0)
        printf("\n✅ 激活成功!正主=%s (HID包=%ld bulk包=%ld)\n",
               g_hp[winner] + 5, g_pkts, g_bulkpkts);
    else
        printf("\n❌ 全部候选×全部命令无流 (HID包=%ld bulk包=%ld)\n", g_pkts, g_bulkpkts);
    printf("下一步: USBPcap 抓 PC 驱动 / 反汇编 driver_huaweiVR.dll WriteFile 调用点\n");
    g_stop = 1;
    usleep(300000);
    return winner >= 0 ? 0 : 3;
}
