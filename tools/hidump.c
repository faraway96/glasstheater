/* hidump — 抓 IMU 全帧用于场域分析 */
#include <stdio.h>
#include <string.h>
#include <dirent.h>
#include <fcntl.h>
#include <unistd.h>
#include <time.h>
#include <sys/select.h>
static int hexline(const char *path, char *out, size_t n) {
    int f = open(path, O_RDONLY); if (f < 0) return -1;
    ssize_t r = read(f, out, n - 1); close(f);
    if (r < 0) return -1; out[r] = 0;
    while (r > 0 && (out[r-1]=='\n'||out[r-1]=='\r')) out[--r]=0;
    return 0;
}
int main(int argc, char **argv) {
    int seconds = argc > 1 ? atoi(argv[1]) : 12;
    char cand[8][64]; int n = 0;
    DIR *d = opendir("/sys/class/hidraw");
    struct dirent *e;
    while (d && (e = readdir(d)) && n < 8) {
        char p[256], v[512];
        if (strncmp(e->d_name, "hidraw", 6)) continue;
        snprintf(p, sizeof(p), "/sys/class/hidraw/%s/device/uevent", e->d_name);
        if (hexline(p, v, sizeof(v)) < 0) continue;
        if (strstr(v, "12D1") && strstr(v, "107E"))
            snprintf(cand[n++], 64, "/dev/%s", e->d_name);
    }
    if (d) closedir(d);
    int fd = -1;
    for (int i = 0; i < n; i++) {
        int f = open(cand[i], O_RDONLY | O_NONBLOCK);
        if (f < 0) continue;
        fd_set rf; FD_ZERO(&rf); FD_SET(f, &rf);
        struct timeval tv = {0, 300000};
        if (select(f+1, &rf, 0, 0, &tv) > 0) {
            unsigned char t[64];
            int rr = read(f, t, sizeof(t));
            if (rr == 60 && t[0] == 0x01) { fd = f; printf("用 %s\n", cand[i]); break; }
        }
        close(f);
    }
    if (fd < 0) { printf("未找到 IMU 流接口\n"); return 1; }
    FILE *bin = fopen("/data/local/tmp/imu.bin", "wb");
    struct timeval t0, now;
    gettimeofday(&t0, NULL);
    long cnt = 0;
    for (;;) {
        gettimeofday(&now, NULL);
        int el = now.tv_sec - t0.tv_sec;
        if (el >= seconds) break;
        fd_set rf; FD_ZERO(&rf); FD_SET(fd, &rf);
        struct timeval tv = {0, 100000};
        if (select(fd+1, &rf, 0, 0, &tv) <= 0) continue;
        unsigned char b[64];
        int r = read(fd, b, sizeof(b));
        if (r == 60) {
            cnt++;
            if (fwrite(b, 1, 60, bin) != 60) break;
            if (cnt % 25 == 1) {  /* 抽样打印 */
                printf("%3ds #%04ld:", el, cnt);
                for (int i = 0; i < 60; i++) printf(" %02x", b[i]);
                printf("\n"); fflush(stdout);
            }
        }
    }
    fclose(bin);
    printf("共 %ld 帧 → /data/local/tmp/imu.bin\n", cnt);
    return 0;
}
