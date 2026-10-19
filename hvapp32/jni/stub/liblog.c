/*
 * 链接期桩库：只为让 libhvsync.so 产生 DT_NEEDED = liblog.so（理由见同目录 libdl.c）。
 * 运行期 __android_log_print 由系统的 liblog.so 满足；本桩文件**不进 APK**。
 */
int __android_log_print(int prio, const char *tag, const char *fmt, ...) {
    (void) prio;
    (void) tag;
    (void) fmt;
    return 0;
}
