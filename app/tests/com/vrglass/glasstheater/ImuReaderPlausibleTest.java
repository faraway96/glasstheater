package com.vrglass.glasstheater;

/**
 * DEV-T2 单元测试:ImuReader.plausible(USB IMU 60B 帧合法性判定, 布局 accel@16..27 gyro@32..43 float LE)。
 * 覆盖:合法帧 / 加计模长上下界 / gyro 上限 / NaN+Infinity / 全零 / 短帧越界防御。
 * 纯 JVM:plausible 仅用 Float/Math, 类静态区无 android 初始化。
 */
public class ImuReaderPlausibleTest {

    public static void main(String[] a) {
        T.ok("P1 合法帧(1g, 静止陀螺)", plausible(0f, 1f, 0f, 0f, 0f, 0f));
        T.ok("P1 合法帧(剧烈晃动 5g + 500°/s)", plausible(3f, 4f, 0f, 500f, 0f, 0f));

        T.ok("P2 加计模长 10g>8 → 拒", !plausible(6f, 8f, 0f, 0f, 0f, 0f));
        T.ok("P2 加计模长 0.1<0.2 → 拒", !plausible(0.1f, 0f, 0f, 0f, 0f, 0f));
        T.ok("P3 陀螺 2000≥上限 → 拒", !plausible(0f, 1f, 0f, 2000f, 0f, 0f));
        T.ok("P3 陀螺 1999 过", plausible(0f, 1f, 0f, 1999f, 0f, 0f));

        T.ok("P4 accel NaN → 拒", !plausible(Float.NaN, 1f, 0f, 0f, 0f, 0f));
        T.ok("P4 gyro Infinity → 拒", !plausible(0f, 1f, 0f, Float.POSITIVE_INFINITY, 0f, 0f));
        T.ok("P5 全零帧(模长 0) → 拒", !plausible(0f, 0f, 0f, 0f, 0f, 0f));
        T.ok("P6 20B 短帧越界 → 拒不崩", !ImuReader.plausible(new byte[20]));
        T.ok("P6 null 帧 → 拒不崩", !ImuReader.plausible(null));

        System.exit(T.summary("ImuReaderPlausibleTest"));
    }

    /** 构造 60B 帧: accel(x,y,z)@16 起(float LE), gyro@32 起 */
    private static boolean plausible(float ax, float ay, float az, float gx, float gy, float gz) {
        byte[] b = new byte[60];
        putF(b, 16, ax); putF(b, 20, ay); putF(b, 24, az);
        putF(b, 32, gx); putF(b, 36, gy); putF(b, 40, gz);
        return ImuReader.plausible(b);
    }

    private static void putF(byte[] b, int off, float v) {
        int i = Float.floatToIntBits(v);
        b[off] = (byte) i; b[off + 1] = (byte) (i >> 8);
        b[off + 2] = (byte) (i >> 16); b[off + 3] = (byte) (i >> 24);
    }
}
