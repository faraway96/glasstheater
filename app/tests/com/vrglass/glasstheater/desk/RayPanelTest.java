package com.vrglass.glasstheater.desk;

import com.vrglass.glasstheater.T;

/**
 * VER-01 单元测试:Ray(qRotVec 哈密顿主动式)+ Panel.rayHit(命中/未命中/UV 契约)。
 * 纯函数直测, 零 GL 触碰(VER-02 §2.4:两者是六件套中最干净件)。
 */
public class RayPanelTest {
    public static void main(String[] a) {
        // ---- Ray ----
        float[] v = {0, 0, -1};
        T.closeVec("q=identity 旋转向量不变",
                Ray.qRotVec(new float[]{0, 0, 0, 1}, v), v, 1e-5f);
        // 180° 绕 X:前向翻转为后向(约定无关的合理不变量)
        T.closeVec("180°绕X: -Z→+Z",
                Ray.qRotVec(new float[]{1, 0, 0, 0}, v), new float[]{0, 0, 1}, 1e-5f);
        // 归一化轴 90° 绕 Y:|v| 守恒 + 与原向量正交
        float s = (float) Math.sqrt(0.5);
        float[] q90y = {0, s, 0, s};
        float[] r = Ray.qRotVec(q90y, v);
        T.close("90°旋转模守恒", T.norm(r), 1f, 1e-5f);
        T.close("90°旋转与原向量正交", r[0] * v[0] + r[1] * v[1] + r[2] * v[2], 0, 1e-5f);
        // origin = R(head)·ANCHOR, 恒等头姿时=锚点常量
        T.closeVec("origin(恒等头姿)=ANCHOR",
                Ray.origin(new float[]{0, 0, 0, 1}), Ray.ANCHOR, 1e-5f);

        // ---- Panel.rayHit ----
        Panel p = new Panel(0, 0, -3, 2, 1, 0);   // 2m×1m @ 正前 3m
        p.setTexture(1, 100, 50);                  // 纵横比 2:1 → drawW/H=2/1
        T.close("drawW 校准", p.drawW(), 2.0, 1e-4);
        T.close("drawH 校准", p.drawH(), 1.0, 1e-4);

        Ray.Hit hit = new Ray.Hit();
        T.ok("正前射线命中", p.rayHit(new float[]{0, 0, 0}, new float[]{0, 0, -1}, hit));
        T.close("命中 t=3m", hit.t, 3.0, 1e-4);
        T.close("中心 u=0.5", hit.u, 0.5, 1e-4);
        T.close("中心 v=0.5", hit.v, 0.5, 1e-4);
        T.ok("命中点回填", Math.abs(hit.px) < 1e-5 && Math.abs(hit.py) < 1e-5
                && Math.abs(hit.pz + 3f) < 1e-4);

        // 右半偏移命中:x=+0.9 → u=0.95;x=+1.2 → 出界未命中
        T.ok("右偏 0.9m 命中", p.rayHit(new float[]{0, 0, 0}, norm3(0.3f, 0, -1), hit));
        T.close("u=0.95", hit.u, 0.95, 1e-3);
        T.ok("右偏 1.2m 出界", !p.rayHit(new float[]{0, 0, 0}, norm3(0.4f, 0, -1), hit));
        // 上缘命中:v 契约(左上原点):世界 +y(上) → v→0
        T.ok("上偏 0.45m 命中", p.rayHit(new float[]{0, 0, 0}, norm3(0, 0.15f, -1), hit));
        T.close("上缘 v≈0.05", hit.v, 0.05, 1e-3);
        // 竖直出界
        T.ok("上偏 0.6m 出界", !p.rayHit(new float[]{0, 0, 0}, norm3(0, 0.2f, -1), hit));
        // 面板背后起射:t≤0 无命中
        T.ok("背后起射未命中", !p.rayHit(new float[]{0, 0, -4}, new float[]{0, 0, -1}, hit));
        // 平行射线(denom≈0)
        T.ok("平行射线未命中", !p.rayHit(new float[]{0, 0, 0}, new float[]{1, 0, 0}, hit));
        // 未 setTexture(drawW=0) 一律未命中(防御)
        Panel p2 = new Panel(0, 0, -3, 2, 1, 0);
        T.ok("未标定尺寸未命中", !p2.rayHit(new float[]{0, 0, 0}, new float[]{0, 0, -1}, hit));

        System.exit(T.summary("RayPanelTest"));
    }

    private static float[] norm3(float x, float y, float z) {
        float n = (float) Math.sqrt(x * x + y * y + z * z);
        return new float[]{x / n, y / n, z / n};
    }
}
