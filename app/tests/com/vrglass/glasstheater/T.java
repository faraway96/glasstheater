package com.vrglass.glasstheater;

/**
 * VER-01 单元测试断言器(零依赖,替代 JUnit——项目无三方库纪律, tests 不进 APK)。
 * 每个 Test 类一个 main,共用本计数器(每 JVM 实例独立);退出码=失败数截断到 1。
 */
public final class T {
    private static int sPass, sFail;

    private T() { }

    public static void ok(String name, boolean cond) {
        if (cond) { sPass++; }
        else { sFail++; System.out.println("  FAIL  " + name); }
    }

    public static void close(String name, double actual, double expected, double eps) {
        ok(name + " (actual=" + actual + " expected=" + expected + ")",
                Math.abs(actual - expected) <= eps);
    }

    /** 四元数/向量逐分量近似 */
    public static void closeVec(String name, float[] a, float[] b, float eps) {
        boolean all = a.length == b.length;
        for (int i = 0; all && i < a.length; i++) all = Math.abs(a[i] - b[i]) <= eps;
        StringBuilder sb = new StringBuilder(name).append(" (got=");
        for (float v : a) sb.append(String.format("%.4f,", v));
        sb.append(" want=");
        for (float v : b) sb.append(String.format("%.4f,", v));
        sb.append(")");
        ok(sb.toString(), all);
    }

    public static float norm(float[] q) {
        float s = 0;
        for (float v : q) s += v * v;
        return (float) Math.sqrt(s);
    }

    /** 每类结束调用:打印小计并返回失败数(非 0 时 main 以 1 退出) */
    public static int summary(String cls) {
        System.out.println("[" + cls + "] pass=" + sPass + " fail=" + sFail);
        return sFail > 0 ? 1 : 0;
    }
}
