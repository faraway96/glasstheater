package com.vrglass.hv32;

import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Choreographer;

/**
 * A+ 方案的 Java 侧：用 Android Choreographer 取真实显示级 vsync 时间戳，
 * 经 JNI 递给 libhvsync → HVR::setVsync。
 *
 * 为什么是 Choreographer：华为原本就是在应用侧 Java 框架里干这件事
 * （hvrframework.dex 里的 VrFramework$VrDisplay$ChoreographerVsync），
 * 由 HvrFrameworkClass::StartVsync → HvrJniClass::CallStaticBooleanMethod 启动。
 * 我们只替掉那一句，从而绕开整套 EMUI 平台类（android.vrsystem.IVRListener 等）。
 *
 * ★★ 必须跑在 **主线程 Looper** 上，绝不能自己 new HandlerThread ★★
 *
 * 踩过的坑（实测崩溃）：
 *   Fatal signal 6 in tid (hv32-vsync)
 *   Abort message: 'Could not write wake signal to fd 0 (returned -1): Bad file descriptor'
 *   栈：#00 Looper::wake() → android::base::SetAborter → art::Runtime::Abort
 *
 * 成因链：
 *   ① 华为栈的 EGL 原生围栏（sync_file）会占用 fd 0，驱动随后把 fd 0 关掉；
 *   ② 此时现场恰好是「fd 0 空着」，我们新建的 HandlerThread 里 Looper 用 eventfd()
 *      申请唤醒 fd，内核就把 **最低可用 fd = 0** 分给了它；
 *   ③ 华为栈下一帧又去关 fd 0 → 我们的 Looper 唤醒 fd 变成 EBADF；
 *   ④ Looper::wake() 里那是 LOG_ALWAYS_FATAL → 线程自杀。
 *
 * 主线程 Looper 在进程启动时就建好了（那时 fd 0/1/2 都还在），所以它的唤醒 fd
 * 永远不可能是 0。把心跳挂到主线程 Choreographer 上，这个坑就绕开了。
 *
 * 周期取 75Hz：运行时自己算的 predictedDisplayPeriod = 0x00CB7355 ns = 13333333ns，
 * 我们跟它对齐，免得内部帧计数越走越偏。
 */
public final class VsyncFeeder implements Choreographer.FrameCallback {
    private static final String TAG = "HV32-SYNC";
    private static final long PERIOD_NS = 1_000_000_000L / 75L; // 13333333ns

    private Choreographer mChoreographer;
    private volatile boolean mRun;
    private volatile long mCount;
    private int mErrors;

    public long count() {
        return mCount;
    }

    /** 必须在有 Looper 的线程上调用；推荐主线程。 */
    public void start() {
        if (mRun) {
            return;
        }
        mRun = true;
        mChoreographer = Choreographer.getInstance();
        mChoreographer.postFrameCallback(this);
        Log.i(TAG, "vsync 心跳已启动（主线程 Choreographer，目标 "
                + (1_000_000_000L / PERIOD_NS) + "Hz）");
    }

    public void stop() {
        mRun = false;
        mChoreographer = null;
    }

    @Override
    public void doFrame(long frameTimeNanos) {
        if (!mRun) {
            return;
        }
        try {
            HvSyncNative.nativePushVsync(frameTimeNanos, PERIOD_NS);
            mCount++;
        } catch (Throwable t) {
            if (mErrors++ < 3) {
                Log.e(TAG, "pushVsync 失败: " + t);
            }
        }
        Choreographer c = mChoreographer;
        if (mRun && c != null) {
            c.postFrameCallback(this);
        }
    }
}
