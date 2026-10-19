/*
 * 链接期桩库：只为让 libhvglhook.so 产生 DT_NEEDED = libc.so。
 *
 * 理由同同目录 libdl.c：-nostdlib 产物若不声明任何 DT_NEEDED，Android 加载器
 * 解析符号时找不到作用域，System.load 会报
 *   UnsatisfiedLinkError: cannot locate symbol "mprotect" referenced by libhvglhook.so
 * 运行期这些符号由系统的 libc.so 满足；本桩文件**不进 APK**。
 */
int mprotect(void *addr, unsigned long len, int prot) {
    (void) addr;
    (void) len;
    (void) prot;
    return 0;
}

struct dl_phdr_info;

int dl_iterate_phdr(int (*cb)(struct dl_phdr_info *, unsigned long, void *), void *data) {
    (void) cb;
    (void) data;
    return 0;
}
