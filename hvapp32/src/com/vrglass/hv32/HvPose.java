package com.vrglass.hv32;

import android.os.ParcelFileDescriptor;
import android.system.Os;

import java.io.FileDescriptor;
import java.io.FileOutputStream;

/**
 * 把眼镜 IMU 喂回**厂商自己的**运行时（libWalleDev 的眼镜设备链路）。
 *
 * <p>原厂跟头链路的末段是（全链 RE 实证，见 .work32/imu_re/DELIVERY_帧格式与注入.md）：
 * <pre>
 *   内核 hwvr 薄中继 → /dev/hwvr1 → libWalleDev
 *     WalleCommon::ThreadLoop → openDev()（"/dev/hwvr1"）
 *       → handleGlassDeviceData()（poll 20ms + read(1024)）
 *         → Wallex::processImuEvent → ProcessDataImu → notifyDataRecv
 *           → 厂商融合/预测 → present 用这个姿态做 ATW
 * </pre>
 * hwvr 是华为内核里的 HID 子驱动，三星机上不存在 ⇒ 这条链在本机从来没起来
 * （现场证据：HxrHelmet::getTrackedPose 刷 "tracking not begin"，进程内也没有厂商设备线程）。
 *
 * <p>我们只补"缺的那段数据"，不重写任何算法：
 * <ol>
 *   <li>探测态：挂钩后全透传，先看厂商到底有没有去开 {@code /dev/hwvr1}；</li>
 *   <li>注入态：把那个 fd 换成这里创建的管道，帧 = 眼镜的原始 60B HID 报文
 *       （格式与厂商解析器逐字段一致，无需改写或换算）。</li>
 * </ol>
 *
 * <p>帧来源：{@link ImuReader} 的 {@link ImuReader.RawSink}（USB Host API 直读，免 root）。
 * 注意两者**互斥**：我们自己的 reader 用 {@code claimInterface(ifc, true)} 会摘掉内核
 * HID 驱动，内核侧 /dev/hidraw* 随之失效——所以要么我们读、要么厂商读，不能同时。
 * 本类走"我们读 + 喂给厂商"，正是为了绕开这个互斥。
 */
public final class HvPose {
    private HvPose() {
    }

    /** 加载注入器（在 NativeLib.loadSo 之后、NativeLib.init 之前调用）。 */
    public static void load(String nativeLibraryDir) {
        System.load(nativeLibraryDir + "/libhvpose.so");
    }

    /** 安装 GOT 钩子（只改 libWalleDev.so 自己的 .got.plt）。0=成功 -1=dlopen失败 -2=未找到。 */
    public static native int nativeInstall();

    /** 0=只探测（透传）1=注入（重定向到本类的喂帧管道）。返回当前模式。 */
    public static native int nativeSetMode(int mode);

    /** 把管道的读端交给注入器（厂商 openDev 时拿到的就是它）。 */
    public static native int nativeSetFd(int fd);

    public static native int nativeOpens();

    public static native int nativeHwvrOpens();

    public static native int nativeReads();

    public static native int nativePolls();

    public static native int nativeIoctls();

    public static native int nativeFrames();

    /** 存活探针计数（libWalleDev 的 memset 调用次数）：>0 即证明 GOT 换槽对该库生效。 */
    public static native int nativeMemsets();

    public static native int nativeMode();

    public static native int nativeGlassFd();

    /** 记录厂商两个 vtable 的真实地址（`_ZTV6Wallex`/`_ZTV5Walle`，都是导出符号）。 */
    public static native int nativeResolveVtables();

    /** 只扫描不调用（零风险）：在进程可读写内存里按"首字==厂商 vtable"反查宿主持有的插件实例。 */
    public static native int nativeCandidates();

    /** 第 i 个命中的实例地址。 */
    public static native int nativeCandidateAt(int i);

    /**
     * 调**厂商自己的** {@code Wallex::onStartGlass}（虚表槽 8，vptr+0x20）激活眼镜设备链路。
     * 这是"补缺失数据"的那一步：宿主本该由华为框架驱动来调它，我们跑的是进程内自建服务端。
     * @return 已调用次数（<0 = 没找到实例）
     */
    public static native int nativeActivate();

    public static native int nativeCalled();

    // ══ 补最后一道门：厂商 HxrHelmet::beginTracking ══
    // 它唯一的调用者是 HxrSession::beginSession（会话建立时），那一刻本机"眼镜设备"还没做成
    // 在场 ⇒ 卡在 "beginTracking(46): helmet not available!" 且不再重试。
    // 注入打开（设备在场）之后，我们自己调厂商这个函数补上。
    /** 用 tracking 对象指针当锚点扫内存找 HxrHelmet 实例；返回命中数。 */
    public static native int nativeHelmetFind();

    /** 第 i 个命中实例地址。 */
    public static native int nativeHelmetAt(int i);

    /** 对命中实例调厂商 HxrHelmet::beginTracking()；返回调用次数。 */
    public static native int nativeHelmetBegin();

    public static native int nativeHelmetCalled();

    /** 实例里的 tracking 已开始标志（this+0x100）：1=已 begin 0=未 -1=还没实例。 */
    public static native int nativeHelmetFlag();

    private static ParcelFileDescriptor[] sPipe;
    private static FileOutputStream sOut;
    private static volatile boolean sFeeding;

    /** 建管道、把读端交给注入器。返回读端 fd（<0 = 失败）。 */
    public static synchronized int openFeed() {
        if (sOut != null) {
            return nativeGlassFd();
        }
        try {
            ParcelFileDescriptor[] p = ParcelFileDescriptor.createPipe();
            int readFd = p[0].detachFd();   // 所有权交给 native（厂商拿到的就是它）
            FileDescriptor wfd = p[1].getFileDescriptor();
            sOut = new FileOutputStream(wfd);
            // 写端设非阻塞：厂商不读时丢帧，绝不能把我们自己的 USB 读线程卡死
            try {
                Os.fcntlInt(wfd, android.system.OsConstants.F_SETFL,
                        android.system.OsConstants.O_NONBLOCK);
            } catch (Throwable ignored) {
            }
            sPipe = p;
            sFeeding = true;
            return nativeSetFd(readFd);
        } catch (Throwable t) {
            sOut = null;
            sPipe = null;
            sFeeding = false;
            return -1;
        }
    }

    public static synchronized void closeFeed() {
        sFeeding = false;
        try {
            if (sOut != null) {
                sOut.close();
            }
        } catch (Throwable ignored) {
        }
        sOut = null;
        sPipe = null;
        nativeSetFd(-1);
    }

    public static boolean feeding() {
        return sFeeding;
    }

    /** 喂一帧原始 60B HID 报文；厂商不读 → 丢弃（不阻塞、不抛）。 */
    public static void feed(byte[] frame, int len) {
        FileOutputStream o = sOut;
        if (o == null || len <= 0) {
            return;
        }
        try {
            o.write(frame, 0, len);
        } catch (Throwable ignored) {
            // EAGAIN = 管道满（厂商没在消费）→ 丢帧即可
        }
    }
}
