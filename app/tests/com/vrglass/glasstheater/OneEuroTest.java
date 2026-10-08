package com.vrglass.glasstheater;

/**
 * VER-01 单元测试:GlassService$OneEuro(自适应低通;包私有静态嵌套,同包直访零反射)。
 * 覆盖:首样直通 / dt≤0 直通 / 恒值不动 / 阶跃收敛 / 强平滑(beta=0) / reset。
 */
public class OneEuroTest {
    public static void main(String[] a) {
        // 1. 首样直通 + 恒值不动
        GlassService.OneEuro o = new GlassService.OneEuro(1f, 0.007f, 1f);
        T.close("首样直通", o.filter(5f, 100), 5.0, 1e-6);
        T.close("dt=0 直通", o.filter(5f, 100), 5.0, 1e-6);
        T.close("恒值输出=恒值", o.filter(5f, 200), 5.0, 1e-4);

        // 2. 阶跃响应:0.007β 高跟手档, +100 阶跃后向目标收敛且不过冲
        //    (dxHat 亦经低通, 首拍截止频率渐升——锚定「单调逼近」而非固定步长)
        float r1 = o.filter(105f, 300);
        T.ok("阶跃首拍已向目标走(60~105)", r1 > 60f && r1 <= 105f);
        float r2 = o.filter(105f, 400);
        float r3 = o.filter(105f, 500);
        T.ok("继续收敛不倒退", r3 >= r2 - 1f);
        T.close("3 拍内贴近目标", r3, 105.0, 5.0);

        // 3. 强平滑(beta=0, minCutoff 低):阶跃被压成小步长(治手抖语义)
        GlassService.OneEuro slow = new GlassService.OneEuro(0.01f, 0f, 1f);
        slow.filter(0f, 0);
        float rs = slow.filter(100f, 100);
        T.ok("强平滑首拍只走出小步(<20) 实际=" + rs, rs > 0f && rs < 20f);

        // 4. reset 丢历史, 下一样直通(测试页三档切换语义)
        o.reset();
        T.close("reset 后直通", o.filter(-7f, 900), -7.0, 1e-6);

        System.exit(T.summary("OneEuroTest"));
    }
}
