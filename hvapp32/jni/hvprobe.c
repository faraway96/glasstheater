/*
 * 原厂手柄 API 探针：验证 HVR_Android_GetController* 能否在本机调用。
 *
 * 依据 docs/原厂手柄API-可调用性取证.md：
 *   GetControllerHandle()            → 根句柄
 *   GetValidControllerIndices(h,out) → 有效索引
 *   GetControllerByIndex(h,idx)      → controller 对象
 *   GetControllerPosture(obj,out)    → 姿态（内部 vtable[+0x18]，xyz 取负）
 *   GetControllerGyroscope(obj,out)  → 陀螺（vtable[+0x2c]）
 *   ResetControllerCenter(obj)       → 回正（vtable[+0x0c]）
 *
 * 全部为虚表转发、零初始化，故可直接 dlsym 调用。
 * 若句柄为空 ⇒ 依赖华为系统服务，此路不通（会如实打印）。
 */
#include <jni.h>
#include <dlfcn.h>
#include <string.h>
#include <stdio.h>
#include <android/log.h>

#define TAG "HV32-PROBE-API"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN,  TAG, __VA_ARGS__)

typedef void *(*fn_getHandle)(void);
typedef int   (*fn_getIndices)(void *h, int *out16);
typedef void *(*fn_byIndex)(void *h, int idx);
typedef int   (*fn_posture)(void *obj, float *out3);
typedef int   (*fn_gyro)(void *obj, float *out3);
typedef int   (*fn_accel)(void *obj, float *out3);
typedef int   (*fn_reset)(void *obj);
typedef int   (*fn_update)(void *h);

static void *g_lib;
static fn_getHandle p_getHandle;
static fn_getIndices p_getIndices;
static fn_byIndex   p_byIndex;
static fn_posture   p_posture;
static fn_gyro      p_gyro;
static fn_accel     p_accel;
static fn_reset     p_reset;
static fn_update    p_update;

static int loadAll(void) {
    if (g_lib) return 1;
    const char *names[] = {
        "libvrunityplugin.so", "libPluginProxy.so", "libremotevr.so", NULL
    };
    for (int i = 0; names[i]; i++) {
        g_lib = dlopen(names[i], RTLD_NOW);
        if (g_lib) {
            LOGI("dlopen 成功: %s", names[i]);
            break;
        }
        LOGW("dlopen 失败 %s: %s", names[i], dlerror());
    }
    if (!g_lib) return 0;
    p_getHandle = (fn_getHandle) dlsym(g_lib, "HVR_Android_GetControllerHandle");
    p_getIndices= (fn_getIndices)dlsym(g_lib, "HVR_Android_GetValidControllerIndices");
    p_byIndex  = (fn_byIndex)  dlsym(g_lib, "HVR_Android_GetControllerByIndex");
    p_posture  = (fn_posture)  dlsym(g_lib, "HVR_Android_GetControllerPosture");
    p_gyro     = (fn_gyro)     dlsym(g_lib, "HVR_Android_GetControllerGyroscope");
    p_accel    = (fn_accel)    dlsym(g_lib, "HVR_Android_GetControllerAccelerometer");
    p_reset    = (fn_reset)    dlsym(g_lib, "HVR_Android_ResetControllerCenter");
    p_update   = (fn_update)   dlsym(g_lib, "HVR_Android_UpdateControllerData");
    LOGI("dlsym: handle=%p indices=%p byIndex=%p posture=%p gyro=%p accel=%p reset=%p update=%p",
         p_getHandle, p_getIndices, p_byIndex, p_posture, p_gyro, p_accel, p_reset, p_update);
    return (p_getHandle && p_getIndices && p_byIndex && p_posture);
}

/** 探针主入口：返回 0 成功，其它失败；详细结果打印到 logcat。 */
int Java_com_vrglass_hv32_Inject3DofNative_nativeProbeVendorApi(void *e, void *c) {
    (void) e; (void) c;
    if (!loadAll()) {
        LOGW("★ 原厂 API 不可用：库没加载或符号缺失");
        return -1;
    }
    void *root = p_getHandle();
    LOGI("GetControllerHandle() = %p", root);
    if (!root) {
        LOGW("★ 根句柄为空 ⇒ 依赖华为系统服务，此路不通");
        return -2;
    }
    int idx[16];
    memset(idx, 0, sizeof(idx));
    int r = p_getIndices(root, idx);
    LOGI("GetValidControllerIndices -> %d, 索引: %d,%d,%d,%d",
         r, idx[0], idx[1], idx[2], idx[3]);
    int found = 0;
    for (int i = 0; i < 4; i++) {
        if (idx[i] < 0 || idx[i] > 8) continue;
        if (p_update) p_update(root);
        void *obj = p_byIndex(root, idx[i]);
        LOGI("  GetControllerByIndex(%d) = %p", idx[i], obj);
        if (!obj) continue;
        found++;
        float pose[4] = {0, 0, 0, 0};
        float gyro[4] = {0, 0, 0, 0};
        float acc[4]  = {0, 0, 0, 0};
        int rp = p_posture(obj, pose);
        int rg = p_gyro ? p_gyro(obj, gyro) : -99;
        int ra = p_accel ? p_accel(obj, acc) : -99;
        LOGI("   idx=%d posture(%d)= (%.4f,%.4f,%.4f)", idx[i], rp, pose[0], pose[1], pose[2]);
        LOGI("   idx=%d gyro(%d)  = (%.4f,%.4f,%.4f)", idx[i], rg, gyro[0], gyro[1], gyro[2]);
        LOGI("   idx=%d accel(%d) = (%.4f,%.4f,%.4f)", idx[i], ra, acc[0], acc[1], acc[2]);
    }
    LOGI("★ 探针结束：找到 %d 个有效 controller", found);
    return found > 0 ? 0 : -3;
}
