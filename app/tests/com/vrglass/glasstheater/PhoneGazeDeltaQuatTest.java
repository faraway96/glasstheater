package com.vrglass.glasstheater;

import com.vrglass.glasstheater.desk.Ray;

import java.lang.reflect.Method;

/**
 * VER-01 单元测试:PhoneGazeSource.deltaQuat(手机陀螺仪 a→b 最短弧;private static 反射直调,
 * 不改产品代码可见性)。契约:R(q)·a = b(docs/07 qRotVec 逆问题)。
 */
public class PhoneGazeDeltaQuatTest {
    public static void main(String[] a) throws Exception {
        Method m = Class.forName("com.vrglass.glasstheater.PhoneGazeSource")
                .getDeclaredMethod("deltaQuat", float[].class, float[].class, float[].class);
        m.setAccessible(true);

        float[] fw = {0, 0, -1};
        // 1. a=b → 恒元
        float[] out = new float[4];
        m.invoke(null, fw, fw, out);
        T.closeVec("a=b → identity", out, new float[]{0, 0, 0, 1}, 1e-5f);

        // 2. 已知旋转的逆问题:90° 绕 Y 作用于前向 → delta 还原同一旋转
        float s = (float) Math.sqrt(0.5);
        float[] q90y = {0, s, 0, s};
        float[] b = Ray.qRotVec(q90y, fw);
        m.invoke(null, fw, b, out);
        T.close("delta 归一化", T.norm(out), 1f, 1e-5f);
        float[] fwd = Ray.qRotVec(out, fw);
        T.closeVec("R(delta)·a ≈ b(往返契约)", fwd, b, 1e-4f);

        // 3. 任意一对方向同样满足契约(取 b=+Y)
        float[] up = {0, 1, 0};
        m.invoke(null, fw, up, out);
        T.close("任意对归一化", T.norm(out), 1f, 1e-5f);
        T.closeVec("任意对往返", Ray.qRotVec(out, fw), up, 1e-4f);

        // 4. 反平行退化分支(a=-b):输出有限且归一(不要求方向唯一)
        float[] back = {0, 0, 1};
        m.invoke(null, fw, back, out);
        T.ok("反平行输出有限", !Float.isNaN(out[0]) && !Float.isNaN(out[3]));
        T.close("反平行归一化", T.norm(out), 1f, 1e-4f);

        System.exit(T.summary("PhoneGazeDeltaQuatTest"));
    }
}
