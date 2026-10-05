/* hidprobe2 — hidraw SET_FEATURE 激活 + usbfs bulk EP81/82/83 并发监听 */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <unistd.h>
#include <pthread.h>
#include <sys/ioctl.h>

#define HIDIOCSFEATURE(len) ((3u<<30)|((len)<<16)|(0x48<<8)|0x06)
#define HIDIOCGFEATURE(len) ((3u<<30)|((len)<<16)|(0x48<<8)|0x07)
#define USBDEVFS_CLAIMINTERFACE 0x8004550F
#define USBDEVFS_BULK          0xC0185504

static volatile int g_stop = 0;
static int g_ufd = -1;
static int g_hfd = -1;

static void *hidraw_reader(void *arg) {
    (void) arg;
    static unsigned char b[512];
    while (!g_stop) {
        fd_set rf;
        FD_ZERO(&rf);
        FD_SET(g_hfd, &rf);
        struct timeval tv = {0, 50000};
        if (select(g_hfd + 1, &rf, NULL, NULL, &tv) <= 0) continue;
        int n = read(g_hfd, b, sizeof(b));
        if (n > 0) {
            printf("[HID] %dB:", n);
            for (int i = 0; i < n && i < 48; i++) printf(" %02x", b[i]);
            printf("\n");
            fflush(stdout);
        }
    }
    return NULL;
}

struct bulkreq { unsigned ep; int len; int timeout; void *data; };

static void *bulk_reader(void *arg) {
    long ep = (long) arg;
    char tag = (ep == 0x81) ? '1' : (ep == 0x82) ? '2' : '3';
    static char buf[512];
    while (!g_stop) {
        struct bulkreq req = { (unsigned) ep, 512, 300, buf };
        int r = ioctl(g_ufd, USBDEVFS_BULK, &req);
        if (r < 0) { usleep(30000); continue; }
        if (req.len > 0) {
            printf("[EP%lx] %dB:", ep, req.len);
            for (int i = 0; i < req.len && i < 48; i++) printf(" %02x", (unsigned char) buf[i]);
            printf("\n");
            fflush(stdout);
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
    for (ssize_t i = 0; i < r; i++)
        if (out[i] == '\n' || out[i] == '\r') { out[i] = 0; break; }
    return 0;
}

static int g_hid_n = 0;
static char g_hids[8][64];

static int find_all_hids(void) {
    DIR *d = opendir("/sys/class/hidraw");
    if (!d) return -1;
    struct dirent *e;
    while ((e = readdir(d)) && g_hid_n < 8) {
        char p[256], v[256];
        if (strncmp(e->d_name, "hidraw", 6)) continue;
        snprintf(p, sizeof(p), "/sys/class/hidraw/%s/device/uevent", e->d_name);
        if (hexline(p, v, sizeof(v)) < 0) continue;
        if (strstr(v, "12D1") && strstr(v, "107E")) {
            snprintf(g_hids[g_hid_n++], 64, "/dev/%s", e->d_name);
        }
    }
    closedir(d);
    return g_hid_n;
}

static volatile long g_pkts = 0;

static void *hid_reader_multi(void *arg) {
    (void) arg;
    static unsigned char b[512];
    fd_set rf;
    int maxfd = -1;
    while (!g_stop) {
        FD_ZERO(&rf);
        maxfd = -1;
        for (int i = 0; i < g_hid_n; i++) {
            int fd = *(int *) &g_hids[i][56];
            if (fd > 0) { FD_SET(fd, &rf); if (fd > maxfd) maxfd = fd; }
        }
        if (maxfd < 0) { usleep(50000); continue; }
        struct timeval tv = {0, 50000};
        if (select(maxfd + 1, &rf, NULL, NULL, &tv) <= 0) continue;
        for (int i = 0; i < g_hid_n; i++) {
            int fd = *(int *) &g_hids[i][56];
            if (fd > 0 && FD_ISSET(fd, &rf)) {
                int n = read(fd, b, sizeof(b));
                if (n > 0) {
                    g_pkts++;
                    printf("[HID%d] %dB:", i, n);
                    for (int k = 0; k < n && k < 48; k++) printf(" %02x", b[k]);
                    printf("\n");
                    fflush(stdout);
                }
            }
        }
    }
    return NULL;
}

static int find_str(const char *needle, char *out, size_t n, int is_usb) {
    DIR *d = opendir(is_usb ? "/sys/bus/usb/devices" : "/sys/class/hidraw");
    if (!d) return -1;
    struct dirent *e;
    while ((e = readdir(d))) {
        char p[256], v[256];
        if (is_usb && strchr(e->d_name, ':')) continue;
        if (is_usb) {
            snprintf(p, sizeof(p), "/sys/bus/usb/devices/%s/idVendor", e->d_name);
            if (hexline(p, v, sizeof(v)) < 0) continue;
            if (strcasecmp(v, "12d1")) continue;
            snprintf(p, sizeof(p), "/sys/bus/usb/devices/%s/idProduct", e->d_name);
            if (hexline(p, v, sizeof(v)) < 0) continue;
            if (strcasecmp(v, "107e")) continue;
            snprintf(out, n, "/dev/bus/usb/%s", e->d_name);
            closedir(d);
            return 0;
        } else {
            snprintf(p, sizeof(p), "/sys/class/hidraw/%s/device/uevent", e->d_name);
            if (hexline(p, v, sizeof(v)) < 0) continue;
            if (strstr(v, "12D1") && strstr(v, "107E")) {
                snprintf(out, n, "/dev/%s", e->d_name);
                closedir(d);
                return 0;
            }
        }
    }
    closedir(d);
    return -1;
}

static void monitor(int hfd, int ms, const char *phase) {
    printf("[%s] %dms ...\n", phase, ms);
    fflush(stdout);
    usleep(ms * 1000);
}

int main(void) {
    char hid[64], usb[64];
    int have_hid = find_str(NULL, hid, sizeof(hid), 0) == 0;
    int have_usb = find_str(NULL, usb, sizeof(usb), 1) == 0;
    printf("hidraw: %s   usb: %s\n", have_hid ? hid : "-", have_usb ? usb : "-");
    if (!have_hid) { printf("眼镜未连接\n"); return 1; }

    int hfd = open(hid, O_RDWR | O_NONBLOCK);
    if (hfd < 0) { printf("open hidraw: %s\n", strerror(errno)); return 2; }
    g_hfd = hfd;
    pthread_t hth;
    pthread_create(&hth, NULL, hidraw_reader, NULL);

    unsigned char b[128];
    int lens[] = {4, 62, 48, 16, 80};
    const char *names[] = {"vendor", "version", "optical", "offset", "halliday"};
    for (int i = 0; i < 5; i++) {
        memset(b, 0, sizeof(b));
        int r = ioctl(hfd, HIDIOCGFEATURE(lens[i]), b);
        if (r >= 0) {
            printf("GET %s(%d):", names[i], lens[i]);
            for (int k = 0; k < lens[i] && k < 40; k++) printf(" %02x", b[k]);
            printf("\n");
        } else printf("GET %s: errno=%d\n", names[i], errno);
    }
    fflush(stdout);

    if (have_usb) {
        g_ufd = open(usb, O_RDWR);
        if (g_ufd >= 0) {
            for (unsigned i = 0; i < 3; i++) {
                int r = ioctl(g_ufd, USBDEVFS_CLAIMINTERFACE, &i);
                printf("claim 接口%u: %s\n", i, r == 0 ? "OK" : strerror(errno));
            }
            pthread_t th[3];
            long eps[3] = {0x81, 0x82, 0x83};
            for (int i = 0; i < 3; i++) pthread_create(&th[i], NULL, bulk_reader, (void *) eps[i]);
        } else printf("open usb: %s\n", strerror(errno));
    }
    fflush(stdout);

    printf("\n== 基线 ==\n"); monitor(hfd, 3000, "baseline");

    unsigned char pc[4] = {0x04, 0x02, 0x0E, 0x01};
    int r = ioctl(hfd, HIDIOCSFEATURE(4), pc);
    printf("SET PC 0x04{04 02 0E 01}: %s\n", r >= 0 ? "OK" : strerror(errno));
    fflush(stdout);
    monitor(hfd, 5000, "pc-mode");

    int types[] = {0x02, 0x04, 0x06, 0x08, 0x0A, 0x0C, 0x0E, 0x22, 0x24, 0x26};
    for (unsigned i = 0; i < sizeof(types) / sizeof(types[0]); i++) {
        unsigned char mb[5] = {0x05, (unsigned char) types[i], 0, 0, 0};
        r = ioctl(hfd, HIDIOCSFEATURE(5), mb);
        printf("SET 0x05 type=0x%02x: %s\n", types[i], r >= 0 ? "OK" : strerror(errno));
        fflush(stdout);
        monitor(hfd, 3000, "mobile");
    }

    g_stop = 1;
    usleep(400000);
    printf("\n== 探测结束 ==\n");
    return 0;
}
