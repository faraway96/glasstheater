package com.vrglass.glasstheater;

/**
 * P3.2 三件单测: ①CV10 谓词规格镜像(0x808b 铁证用例; 单源=runtime MonadoView.cv10Predicate,
 * shell 无共享模块故本测试为该公式的规格钉——两处需同步, 报告已注明) ②IMU 停止允许性门控
 * (件2: XR 会话期供给解耦)。
 */
public class XrEnumGateTest {
    /** 规格镜像: 与 MonadoView.cv10Predicate 逐字同式(单源注记见类注释)。 */
    static boolean cv10Predicate(String name, int flags, int w, int h) {
        if (name != null && name.startsWith("HUAWEIAV03")) return true;
        if ((flags & 2) == 0) return false;   // FLAG_PRESENTATION
        return (w == 3200 && h == 1600) || (w == 1600 && h == 3200);
    }

    public static void main(String[] a) {
        // ---- 件1: CV10 谓词(实机 enum 转储铁证) ----
        T.ok("E1 CV10 实名直中(0x808b 任意位)", cv10Predicate("HUAWEIAV03", 0x808b, 0, 0));
        T.ok("E2 0x808b+3200x1600(旧掩码拒/新式过)", cv10Predicate(null, 0x808b, 3200, 1600));
        T.ok("E3 竖向 1600x3200", cv10Predicate(null, 0x808b, 1600, 3200));
        T.ok("E4 非 PRESENTATION 拒(仅尺寸)", cv10Predicate(null, 0x8000, 3200, 1600) == false);
        T.ok("E5 47 innermirror 拒(名+尺寸)", cv10Predicate("innermirror", 0x4c0eb & 0xffff, 1920, 1200) == false);
        T.ok("E6 内置屏拒(0xc083 1080x2640)", cv10Predicate("内置屏幕", 0xc083, 1080, 2640) == false);
        T.ok("E7 外屏拒(1120x1080)", cv10Predicate(null, 0x808b, 1120, 1080) == false);
        T.ok("E8 null 名不炸", cv10Predicate(null, 2, 3200, 1600));

        // ---- 件2: IMU 供给门控(停止允许性) ----
        T.ok("G1 纯桌面可停", GlassService.imuStopAllowed(false, false));
        T.ok("G2 巨幕消费中不可停(ARCH-1④)", !GlassService.imuStopAllowed(true, false));
        T.ok("G3 XR 会话不可停(件2 主张)", !GlassService.imuStopAllowed(false, true));
        T.ok("G4 双消费者不可停", !GlassService.imuStopAllowed(true, true));
        System.exit(T.summary("XrEnumGateTest"));
    }
}
