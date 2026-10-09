package com.vrglass.glasstheater;

import java.util.concurrent.CopyOnWriteArrayList;

/**
 * DES-05 §3.3: 模拟手柄源(V3-PAD)——与 VrController.Listener 同构的「Listener 提供方」。
 * CtrlPadActivity/测试页把面板触点进程内直喂到本类,本类按现有语义合成
 * onTouch/onButton 流转发给宿主(GlassService 的 mVrListener),眼镜端零管线改动。
 *
 * 刻度与阈值(全部与既有实现同源,不自建逻辑):
 *  - 触点归一: 面板触点(0..1) → 0..255(与 BLE 触点 [15]/[16] 同刻度);
 *    GlassService.handleTouch 现成换算 0..255 → 1600 内容坐标。
 *  - 轻点(确认): 接触期位移 <40 内容px → 抬手时合成 onButton(1, true/false) 一帧,
 *    复用 handleButton bit1 的「位移<40 才算点击」防误触判定(DES-05 §1.2 原则3);
 *    按钮沿先于抬手 touch 发出——服务侧 mTouchOn 仍为 true,确认链才可达。
 *  - 快滑(翻页): 最大位移 >300 内容px 且时窗 <250ms → 经既有抬手分支落 pageStep
 *    (2D 桌面 mStandby.pageStep / VD onPadLift 同一入口,零双触发;本类只做判定
 *    与 onGesture 回显,不另发翻页事件)。
 *  - 长按拖动锁定 v1 不做(拍板②);双指 v1 不消费。
 *
 * 确认轻震(拍板④ 默认开可关): 本类保持零 android 依赖(JVM 可测),震动经
 * setBuzz 钩子由 CtrlPadActivity 挂入,轻点合成时回调一次。
 *
 * 线程约定: 调用方(Activity/Service 主线程)串行;无锁。
 * 禁 lambda / 无三方库 / 无新 public static 可变字段(单例经 get() 私有静态)。
 */
public class VirtualPadSource {
    /** 内容逻辑坐标(与 StandbyView/TestPadView 一致) */
    public static final int S = 1600;
    /** 轻点阈值:接触期位移 <40 内容px(=GlassService.handleButton bit1 判定值) */
    public static final float TAP_MAX_DISP = 40f;
    /** 快滑阈值:最大位移 >300 内容px(=VdSession.onPadLift 同值) */
    public static final float SWIPE_MIN_DISP = 300f;
    /** 快滑时窗 <250ms(DES-05 §3.2) */
    public static final long SWIPE_MAX_MS = 250L;

    /** 宿主=VrController.Listener 四回调的转发目标(同构签名,宿主直连现有处理链) */
    public interface Host {
        void onTouch(int x, int y, boolean contact);
        void onButton(int bit, boolean down);
        void onState(String s);
        /** 手势判定回显(轻点/快滑/拖动),面板状态行与测试页消费 */
        void onGesture(String desc);
    }

    /** 确认轻震钩子(拍板④;宿主=CtrlPadActivity 的 Vibrator 包装) */
    public interface Buzz { void onConfirmBuzz(); }

    private static volatile VirtualPadSource sInst;

    /** 进程内单例(§3.3;服务与面板同进程取同一实例) */
    public static VirtualPadSource get() {
        VirtualPadSource i = sInst;
        if (i == null) {
            synchronized (VirtualPadSource.class) {
                i = sInst;
                if (i == null) i = new VirtualPadSource();
                sInst = i;
            }
        }
        return i;
    }

    private final CopyOnWriteArrayList<Host> mHosts = new CopyOnWriteArrayList<Host>();
    private volatile Host mPrimary;          // 服务提供方宿主(start/stop 生命周期)
    private volatile boolean mActive;        // ctrlOnline() 消费
    private static volatile Buzz sBuzz;

    /** 挂确认轻震钩子(null=摘除;Activity onCreate/onDestroy 成对调用) */
    public static void setBuzz(Buzz b) { sBuzz = b; }

    private VirtualPadSource() { }

    /* ---------------- 生命周期(提供方注册;幂等) ---------------- */

    /** 服务侧:虚拟源成为提供方——挂转发宿主并置活跃(ctrlOnline()=true)。幂等。 */
    public void start(Host h) {
        if (h != null) mHosts.addIfAbsent(h);
        mPrimary = h;
        mActive = true;
    }

    /** 服务侧:撤销提供方(其余回显宿主不动;isActive()=false) */
    public void stop() {
        mActive = false;
        Host p = mPrimary;
        if (p != null) mHosts.remove(p);
        mPrimary = null;
    }

    /** 回显宿主(测试页等)只观察不改变活跃态 */
    public void attach(Host h) { if (h != null) mHosts.addIfAbsent(h); }

    public void detach(Host h) { if (h != null) mHosts.remove(h); }

    /** ctrlOnline() 消费:虚拟源是否在提供 */
    public boolean isActive() { return mActive; }

    /* ---------------- 输入入口(CtrlPadActivity/测试页调) ---------------- */

    /**
     * 面板触点直喂:fx/fy ∈ 0..1(触点在面板区内的归一比例) → 0..255 刻度。
     * 手势判定见类注释;抬手时按「轻点→合成确认沿 / 快滑→回显」收尾。
     */
    public void dispatchTouch(float fx, float fy, boolean contact) {
        if (mHosts.isEmpty()) return;
        if (fx < 0f) fx = 0f; else if (fx > 1f) fx = 1f;
        if (fy < 0f) fy = 0f; else if (fy > 1f) fy = 1f;
        int x = Math.round(fx * 255f);
        int y = Math.round(fy * 255f);
        long now = System.nanoTime() / 1000000L;
        if (contact && !mContact) {              // 接触开始:重置笔画
            mDownX = x; mDownY = y; mLastX = x; mLastY = y;
            mMaxDisp = 0f; mDownMs = now;
        } else if (contact) {                    // 拖动:累计最大位移(内容px,与服务同式)
            mLastX = x; mLastY = y;
            float dx = Math.abs((x - mDownX) / 255f * S);
            float dy = Math.abs((y - mDownY) / 255f * S);
            mMaxDisp = Math.max(mMaxDisp, Math.max(dx, dy));
        } else if (!contact && mContact) {       // 抬手:先分类,后发抬手
            float dx = (x - mDownX) / 255f * S;
            long dt = now - mDownMs;
            if (mMaxDisp < TAP_MAX_DISP) {
                // 轻点:合成确认沿(按钮沿先于抬手发出,服务侧 mTouchOn 仍成立)
                if (sBuzz != null) { try { sBuzz.onConfirmBuzz(); } catch (Throwable ignored) { } }
                fireButton(1, true);
                fireButton(1, false);
                fireGesture("轻点确认 (" + mLastX + "," + mLastY + ")");
            } else if (mMaxDisp > SWIPE_MIN_DISP && dt < SWIPE_MAX_MS) {
                fireGesture(dx < 0 ? "快滑◀ 翻页下一页" : "快滑▶ 翻页上一页");
            } else {
                fireGesture("拖动 " + (int) mMaxDisp + "px");
            }
        }
        mContact = contact;
        if (contact) { mLastX = x; mLastY = y; }
        fireTouch(x, y, contact);
    }

    /** 快捷钮直喂(返回=bit5 等;确认走 synthTap 以获得正确触点上下文) */
    public void dispatchButton(int bit, boolean down) {
        fireButton(bit, down);
    }

    /** 快捷「确认」钮(T3):在最近触点合成一次轻点沿(无触点历史=面板中心) */
    public void synthTap() {
        if (mHosts.isEmpty()) return;
        int x = mContact ? mLastX : 127, y = mContact ? mLastY : 127;
        if (!mContact) {
            fireTouch(x, y, true);               // 服务侧需 mTouchOn 才消费确认
            mContact = true;
        }
        if (sBuzz != null) { try { sBuzz.onConfirmBuzz(); } catch (Throwable ignored) { } }
        fireButton(1, true);
        fireButton(1, false);
        if (mContact) {
            fireTouch(x, y, false);              // 合成笔画即刻收笔
            mContact = false;
        }
        fireGesture("轻点确认 (" + x + "," + y + ")");
    }

    /** 最近触点(0..255;测试页/面板回显用) */
    public int lastX255() { return mLastX; }
    public int lastY255() { return mLastY; }

    /* ---------------- 内部 ---------------- */

    private boolean mContact;
    private int mDownX, mDownY, mLastX = 127, mLastY = 127;
    private float mMaxDisp;
    private long mDownMs;

    private void fireTouch(final int x, final int y, final boolean contact) {
        for (Host h : mHosts) {
            try { h.onTouch(x, y, contact); } catch (Throwable ignored) { }
        }
    }

    private void fireButton(final int bit, final boolean down) {
        for (Host h : mHosts) {
            try { h.onButton(bit, down); } catch (Throwable ignored) { }
        }
    }

    private void fireGesture(final String desc) {
        for (Host h : mHosts) {
            try { h.onGesture(desc); } catch (Throwable ignored) { }
        }
    }
}
