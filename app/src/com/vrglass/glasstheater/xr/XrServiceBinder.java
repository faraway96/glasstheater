package com.vrglass.glasstheater.xr;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.IBinder;

/**
 * P3.1 案A 方案B（PM 裁定，探索组_上游事件机制对照_20261011）：本机 ROM 对
 * runtime→壳广播（含显式组件）持续丢包（零系统队列痕迹），改走上游同构的
 * binder 控制面——壳显式 bind runtime 的 MonadoService（AIDL IMonado 宿主，
 * action org.freedesktop.monado.ipc.CONNECT）：
 *   onServiceConnected ≈ XR_READY（触发 mXrActive 置位+让位）；
 *   onServiceDisconnected ≈ XR_EXITED（触发 teardown 粘性回桌面）。
 * 心跳语义等价转换（DES-07 §3.1 ④ 的取舍）：IMonado 无探活方法，双信号=
 * ①bind 存活（pingBinder）②UDP 桥 sentHead 持续增长（壳侧观测量）；3s 探测、
 * 连续 4 次头帧零增长即判断流（≈12s 看门狗），广播心跳到达时喂狗保留兼容。
 * 广播面（XrEventReceiver/XR_PREPARE）标记 deprecated 保留（ROM 白名单问题
 * 解耦，未来再战）；取证日志按原任务 a) 保留于 GtXrEvents。
 * 禁 lambda 纪律：匿名 ServiceConnection/Runnable。
 */
public final class XrServiceBinder {

    /** runtime 侧 MonadoService（exported, monado-service 进程, FGS）。 */
    public static final String RUNTIME_PKG = "com.vrglass.glasstheater.xr";
    public static final String SERVICE_CLS = "org.freedesktop.monado.ipc.MonadoService";
    public static final String SERVICE_ACTION = "org.freedesktop.monado.ipc.CONNECT";

    /** 宿主回调（GlassService 主线程由框架保证）。 */
    public interface Host {
        void onServiceReady();      // ≈ XR_READY
        void onServiceGone();       // ≈ XR_EXITED（断流/断链）
        String logTag();
    }

    private final Context mApp;
    private final Host mHost;
    private IBinder mBinder;
    private boolean mConnected;

    private long mLastSentHead = -1;
    private int mStaleTicks;

    private final ServiceConnection mConn = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder binder) {
            mBinder = binder;
            mConnected = true;
            mStaleTicks = 0;
            mLastSentHead = -1;
            android.util.Log.i(mHost.logTag(), "MonadoService connected: "
                    + name.flattenToString() + " binder=" + (binder != null)
                    + " ping=" + (binder != null && binder.pingBinder()));
            mHost.onServiceReady();
        }

        @Override public void onServiceDisconnected(ComponentName name) {
            // 进程死亡/被杀: binder 框架保证回调(免疫广播丢弃)
            android.util.Log.w(mHost.logTag(), "MonadoService disconnected: " + name.flattenToString());
            mConnected = false;
            mBinder = null;
            mHost.onServiceGone();
        }

        @Override public void onBindingDied(ComponentName name) {
            android.util.Log.w(mHost.logTag(), "MonadoService bindingDied: " + name.flattenToString());
            mConnected = false;
            mBinder = null;
            mHost.onServiceGone();
        }
    };

    public XrServiceBinder(Context app, Host host) {
        mApp = app.getApplicationContext();
        mHost = host;
    }

    /** 显式 bind（xrEnter 调;幂等——已连接则跳过）。 */
    public boolean bind() {
        if (mConnected) return true;
        try {
            Intent i = new Intent(SERVICE_ACTION);
            i.setClassName(RUNTIME_PKG, SERVICE_CLS);
            boolean ok = mApp.bindService(i, mConn,
                    Context.BIND_AUTO_CREATE | Context.BIND_IMPORTANT | Context.BIND_ABOVE_CLIENT);
            android.util.Log.i(mHost.logTag(), "bind MonadoService: ok=" + ok
                    + " (" + RUNTIME_PKG + "/" + SERVICE_CLS + ")");
            return ok;
        } catch (Throwable t) {
            android.util.Log.w(mHost.logTag(), "bind MonadoService FAILED: "
                    + android.util.Log.getStackTraceString(t));
            return false;
        }
    }

    /** 解绑（xrTeardown 调;幂等）。 */
    public void unbind() {
        mConnected = false;
        mBinder = null;
        try {
            mApp.unbindService(mConn);
            android.util.Log.i(mHost.logTag(), "unbind MonadoService");
        } catch (Throwable ignored) { }
    }

    public boolean connected() { return mConnected; }

    /** 3s 探活（看门狗喂狗点）: 双信号=bind 存活 + sentHead 增长。
     *  @return true=喂狗（存活）; false=断流（调用方 teardown）。 */
    public boolean probe(long sentHeadNow) {
        if (!mConnected || mBinder == null || !mBinder.pingBinder()) {
            android.util.Log.w(mHost.logTag(), "probe: binder dead (connected=" + mConnected + ")");
            return false;
        }
        if (sentHeadNow > mLastSentHead) {
            mStaleTicks = 0;
        } else {
            mStaleTicks++;
            android.util.Log.w(mHost.logTag(), "probe: sentHead stale tick " + mStaleTicks
                    + " (sent=" + sentHeadNow + ")");
        }
        mLastSentHead = sentHeadNow;
        return mStaleTicks < 4;   // 4×3s≈12s, 与 12s 看门狗语义对齐
    }
}
