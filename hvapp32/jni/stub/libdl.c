/*
 * 链接期桩库：只为让 libhvsync.so 产生 DT_NEEDED = libdl.so。
 *
 * 背景：libhvsync.so 用 -nostdlib 编译（termux 没有 32 位的 libdl.so/liblog.so 可链），
 * 结果产物没有任何 DT_NEEDED，Android 加载器在解析未定义符号时找不到作用域，
 * System.load 会报：
 *   UnsatisfiedLinkError: dlopen failed: cannot locate symbol "dlopen" referenced by libhvsync.so
 * 所以这里造一个空的同名桩链上去，让产物带上 DT_NEEDED；运行期该 DT_NEEDED 由系统的
 * libdl.so（其实现落在 libc）满足，本桩文件**不进 APK**。
 */
void *dlopen(const char *filename, int flags) {
    (void) filename;
    (void) flags;
    return 0;
}

void *dlsym(void *handle, const char *symbol) {
    (void) handle;
    (void) symbol;
    return 0;
}

char *dlerror(void) {
    return 0;
}
