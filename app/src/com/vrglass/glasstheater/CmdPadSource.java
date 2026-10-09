package com.vrglass.glasstheater;

import java.util.concurrent.CopyOnWriteArrayList;

/**
 * DEV-CMDPAD(C): 命令手柄源——与 VirtualPadSource 同构的「Listener 提供方」数据源,
 * 但数据来自命令(cmd 总线 / broadcast)而非面板触摸或 BLE。用户原话:「手柄部分可以
 * 加个调试或者命令手柄。接受命令控制指针或者按钮。比如也可以输入陀螺仪的数据。
 * 这样就可以用命令实现手柄控制测试了。」
 *
 * 语义(全部落现有管线,零管线改动;宿主=GlassService.mCmdPadHost,与 mVPadHost 同位同链):
 *  - move(x,y):  触点绝对值 0..255(BLE 触摸同刻度)→ onTouch(x,y,true);首次 move 自动
 *                合成接触沿(服务侧 handleTouch 记笔画起点)。padmove。
 *  - up():       onTouch(last,false) 抬手收笔。padup。
 *  - tap(x,y):   完整轻点笔画 = 收前笔(若在接触中)→ 落笔 → bit1 down/up(按钮沿先于
 *                抬手,服务侧 mTouchOn 语义与 VirtualPadSource 轻点同款)→ 抬手;
 *                命中判定全在服务侧(handleButton bit1: 位移<40 → handlePrimaryDown)。
 *  - button(bit,down): 直发 onButton(bit 0..5: 0扳机/1触摸按压/2/3/4Home/5返回)。
 *  - gyro(yaw,pitch): onPose(yawDeg,pitchDeg) 转发 → 宿主按 PointerProjector.projectGaze
 *                投影直写指针(与手机陀螺仪源 mGazeSink 同式)。padgyro。
 *  - active 门:  仅 padon 后转发;padoff 即停(并自动抬手,防悬挂笔画把真手柄拖成拖动态)。
 *
 * 线程约定: 调用方(Service onStartCommand / BroadcastReceiver 主线程)串行;无锁。
 * 禁 lambda / 无 android 依赖(JVM 可测) / 无新 public static 可变字段(单例经 get() 私有静态)。
 */
public class CmdPadSource {
    /** 宿主=现有管线三入口(与 VrController.Listener 同构;命令源无连接态字符串,不设 onState) */
    public interface Host {
        void onTouch(int x, int y, boolean contact);
        void onButton(int bit, boolean down);
        /** 陀螺仪数据(yaw/pitch, 度, 相对参考) → 宿主投影成指针位移 */
        void onPose(float yawDeg, float pitchDeg);
        /** 命令回显(logcat;demo 脚本与自动化以 logcat 断言) */
        void onEcho(String line);
    }

    private static volatile CmdPadSource sInst;

    /** 进程内单例(服务与 receiver 同进程取同一实例) */
    public static CmdPadSource get() {
        CmdPadSource i = sInst;
        if (i == null) {
            synchronized (CmdPadSource.class) {
                i = sInst;
                if (i == null) i = new CmdPadSource();
                sInst = i;
            }
        }
        return i;
    }

    private final CopyOnWriteArrayList<Host> mHosts = new CopyOnWriteArrayList<Host>();
    private volatile boolean mActive;    // padon/padoff 门(默认关=零行为)
    private boolean mContact;
    private int mLastX = 127, mLastY = 127;

    private CmdPadSource() { }

    /* ---------------- 生命周期(唯一宿主=GlassService;幂等) ---------------- */

    /** padon:挂宿主并开门(替换旧宿主,单宿主语义) */
    public void start(Host h) {
        if (h != null) mHosts.addIfAbsent(h);
        mActive = true;
    }

    /** padoff:关门并自动抬手(防悬挂笔画);宿主保留,再 padon 即复用 */
    public void stop() {
        mActive = false;
        if (mContact) {
            fireTouch(mLastX, mLastY, false);
            mContact = false;
        }
    }

    /** 服务 ctrlOnline() 只读消费:命令手柄是否在提供(padon 才 true) */
    public boolean isActive() { return mActive; }

    /** 观察宿主(测试/诊断回显;只观察,不改 active 门) */
    public void attach(Host h) { if (h != null) mHosts.addIfAbsent(h); }

    public void detach(Host h) { if (h != null) mHosts.remove(h); }

    /* ---------------- 命令入口 ---------------- */

    /** padmove x y:触点绝对值 0..255(越界钳位);非接触态自动落笔 */
    public void move(int x, int y) {
        if (!mActive || mHosts.isEmpty()) return;
        x = clamp255(x); y = clamp255(y);
        boolean edge = !mContact;            // 接触沿(首次 move 自动落笔)
        mContact = true;
        mLastX = x; mLastY = y;
        fireTouch(x, y, true);
        fireEcho("padmove " + x + " " + y + (edge ? " (落笔)" : ""));
    }

    /** padup:抬手收笔(非接触态幂等空操作) */
    public void up() {
        if (!mActive || mHosts.isEmpty()) return;
        if (!mContact) { fireEcho("padup (无笔画,忽略)"); return; }
        mContact = false;
        fireTouch(mLastX, mLastY, false);
        fireEcho("padup (" + mLastX + "," + mLastY + ")");
    }

    /** padtap [x y]:完整轻点笔画(收前笔→落笔→bit1 down/up→抬手);缺省=最近触点 */
    public void tap(int x, int y) {
        if (!mActive || mHosts.isEmpty()) return;
        x = clamp255(x); y = clamp255(y);
        if (mContact) {                      // 收前笔:保证新笔画位移从 0 起算(服务侧 <40 判定)
            fireTouch(mLastX, mLastY, false);
            mContact = false;
        }
        fireTouch(x, y, true);               // 落笔(服务侧 mTouchOn=true, mTouchMaxDisp=0)
        mContact = true;
        fireButton(1, true);                 // 按钮沿先于抬手(服务侧确认链可达,同 VPad 轻点)
        fireButton(1, false);
        fireTouch(x, y, false);              // 抬手收笔
        mContact = false;
        mLastX = x; mLastY = y;
        fireEcho("padtap " + x + " " + y);
    }

    /** padbtn N down|up:按钮直发(bit 0..5,越界忽略——与 handleButton 同守卫) */
    public void button(int bit, boolean down) {
        if (!mActive || mHosts.isEmpty()) return;
        if (bit < 0 || bit > 5) { fireEcho("padbtn " + bit + " (越界,忽略)"); return; }
        fireButton(bit, down);
        fireEcho("padbtn " + bit + (down ? " down" : " up"));
    }

    /** padgyro yaw pitch:陀螺仪数据(度;yaw±180/pitch±90 越界钳位) → onPose 转发 */
    public void gyro(float yawDeg, float pitchDeg) {
        if (!mActive || mHosts.isEmpty()) return;
        if (yawDeg > 180f) yawDeg = 180f; else if (yawDeg < -180f) yawDeg = -180f;
        if (pitchDeg > 90f) pitchDeg = 90f; else if (pitchDeg < -90f) pitchDeg = -90f;
        firePose(yawDeg, pitchDeg);
        fireEcho("padgyro " + (int) yawDeg + " " + (int) pitchDeg);
    }

    /** 最近触点(0..255;脚本把内容坐标换算回 255 刻度时对照用) */
    public int lastX255() { return mLastX; }
    public int lastY255() { return mLastY; }

    /* ---------------- 内部 ---------------- */

    private static int clamp255(int v) { return v < 0 ? 0 : (v > 255 ? 255 : v); }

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

    private void firePose(final float yawDeg, final float pitchDeg) {
        for (Host h : mHosts) {
            try { h.onPose(yawDeg, pitchDeg); } catch (Throwable ignored) { }
        }
    }

    private void fireEcho(final String line) {
        for (Host h : mHosts) {
            try { h.onEcho(line); } catch (Throwable ignored) { }
        }
    }
}
