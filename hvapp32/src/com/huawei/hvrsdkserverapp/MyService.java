package com.huawei.hvrsdkserverapp;

import android.content.Context;
import android.content.ContextWrapper;
import android.util.Log;

/**
 * 复刻 apk_work/sdkserver 的 com.huawei.hvrsdkserverapp.MyService 的原生接口。
 *
 * 原版是 android.app.Service，onCreate() 里：
 *     setServiceContext(this);           // this 既是 Service 也是 Context
 *     new Thread(() -> startNative())    // 线程里启动原生服务端
 * 这里用 ContextWrapper 复刻「thiz == context」的语义（原生侧两处拿到的是同一对象）。
 *
 * 类名 / 方法名 / 签名必须逐字一致：原生符号是动态查找的
 *   Java_com_huawei_hvrsdkserverapp_MyService_setServiceContext / _startNative
 *
 * ⚠️ 故意不写 static { System.loadLibrary(...) }：本类在 NativeLib.loadSo() 的按序预加载
 *    之后才被引用，静态块反而会在依赖未就位时提前触发加载。
 */
public class MyService extends ContextWrapper {
    private static final String TAG = "HV32-SRV";

    private native int setServiceContext(Context context);

    private native int startNative();

    private native int stopNative();

    private native String stringFromJNI();

    public MyService(Context base) {
        super(base);
    }

    /** 启动原生服务端（libHVRSDKServerApp 的 ServerMain）。返回启动线程。 */
    public static Thread boot(final Context ctx) {
        final MyService svc = new MyService(ctx);
        try {
            int r = svc.setServiceContext(svc);
            Log.i(TAG, "setServiceContext(self) -> " + r);
        } catch (Throwable t) {
            Log.e(TAG, "setServiceContext 失败: " + t);
        }
        try {
            String v = svc.stringFromJNI();
            Log.i(TAG, "stringFromJNI -> " + v);
        } catch (Throwable t) {
            Log.w(TAG, "stringFromJNI 失败(非致命): " + t);
        }
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    int r = svc.startNative();
                    Log.i(TAG, "startNative -> " + r);
                } catch (Throwable e) {
                    Log.e(TAG, "startNative 抛异常: " + Log.getStackTraceString(e));
                }
            }
        }, "hv32-server");
        t.start();
        return t;
    }
}
