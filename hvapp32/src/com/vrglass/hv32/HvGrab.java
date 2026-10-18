package com.vrglass.hv32;

/**
 * 原厂渲染链路「全参数抓取器」的 Java 面（对应 jni/hvgrab.c）。
 *
 * 输出为二进制定长记录流（64B/条），由 tools/hvgrab_decode.py 解析。
 * 记录格式见 hvgrab.c 顶部注释。全部钩子只记录、不改行为；关闭后 100% 走原路径。
 */
public final class HvGrab {
    /** .so 是否已加载（不代表钩子已装）。 */
    public static volatile boolean loaded;

    private HvGrab() {
    }

    public static void load(String nativeLibraryDir) {
        System.load(nativeLibraryDir + "/libhvgrab.so");
    }

    /** 安装钩子并把记录写到 path。返回挂钩数（>0 = 成功）。 */
    public static native int nativeInstall(String path);

    /** 统计：0 helmet 1 glassparams 2 setdist 3 updconst 4 getuv 5 mat4 6 scalar 7 drops 8 seq */
    public static native int nativeStats(int which);

    public static native int nativeSetEnable(int on);

    /** 每 N 次矩阵上传记一条（默认 1）。 */
    public static native int nativeSetMatStride(int n);

    public static native int nativeFlush();

    public static native int nativeClose();

    /** 把已抓到的记录倒到一个 shell 可读的目录（/sdcard/Android/data/<pkg>/files/grab.bin）。 */
    public static native int nativeDumpTo(String path);

    /** 一句话状态。 */
    /** 按 program 的 glUniformMatrix4fv 调用分布（诊断用）。 */
    public static String progStats() {
        StringBuilder sb = new StringBuilder();
        sb.append("progs=").append(nativeStats(20)).append(" [");
        for (int i = 0; i < 12; i++) {
            int c = nativeStats(21 + i);
            if (c == 0) break;
            if (i > 0) sb.append(' ');
            sb.append('#').append(i).append('=').append(c);
        }
        sb.append(']');
        return sb.toString();
    }

    public static String status() {
        StringBuilder sb = new StringBuilder();
        sb.append("helmet=").append(nativeStats(0));
        sb.append(" gp=").append(nativeStats(1));
        sb.append(" setdist=").append(nativeStats(2));
        sb.append(" upd=").append(nativeStats(3));
        sb.append(" mat4=").append(nativeStats(5));
        sb.append(" uni=").append(nativeStats(6));
        sb.append(" vbo=").append(nativeStats(42));
        sb.append(" vdmp=").append(nativeStats(43));
        sb.append(" draw=").append(nativeStats(40));
        sb.append(" drawn=").append(nativeStats(41));
        sb.append(" seq=").append(nativeStats(8));
        sb.append(" drop=").append(nativeStats(7));
        return sb.toString();
    }
}
