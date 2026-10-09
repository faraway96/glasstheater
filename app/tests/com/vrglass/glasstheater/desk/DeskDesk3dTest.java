package com.vrglass.glasstheater.desk;

import com.vrglass.glasstheater.T;

/**
 * DEV-DESK3D 单元测试(DES-06 P0 纯函数面, 纯 JVM 零 android 初始化):
 *   ① Dock 五格重排定案(媒体库/应用/巨幕/投屏/设置, 「返回」格删除)与格→动作映射;
 *   ② N1 海报索引环回步进 + mm:ss 时长格式;
 *   ③ HUD 低电量(<20% → gt_warning)判定;
 *   ④ rowOf 行几何回归(DEV-T2 语义未动佐证:视觉重制不碰命中区)。
 */
public class DeskDesk3dTest {
    public static void main(String[] a) {
        // ---- ① Dock 重排(DES-06 §2.2/§4.2) ----
        T.ok("D1 五格", DeskScene.DOCK_ITEMS.length == 5);
        T.ok("D2 序=媒体库", "媒体库".equals(DeskScene.DOCK_ITEMS[0]));
        T.ok("D3 序=应用", "应用".equals(DeskScene.DOCK_ITEMS[1]));
        T.ok("D4 序=巨幕", "巨幕".equals(DeskScene.DOCK_ITEMS[2]));
        T.ok("D5 序=投屏", "投屏".equals(DeskScene.DOCK_ITEMS[3]));
        T.ok("D6 序=设置", "设置".equals(DeskScene.DOCK_ITEMS[4]));
        boolean noBack = true;
        for (String s : DeskScene.DOCK_ITEMS) if ("返回".equals(s)) noBack = false;
        T.ok("D7 「返回」格已删(bit5 承接)", noBack);
        T.ok("D8 格0 媒体库→组切换", DeskScene.dockCellAction(0) == DeskScene.ACT_LIBRARY);
        T.ok("D9 格1 应用→主页组", DeskScene.dockCellAction(1) == DeskScene.ACT_HOME);
        T.ok("D10 格2 巨幕→发射", DeskScene.dockCellAction(2) == DeskScene.ACT_THEATER);
        T.ok("D11 格3 投屏→组切换", DeskScene.dockCellAction(3) == DeskScene.ACT_CAST);
        T.ok("D12 格4 设置→面板显隐", DeskScene.dockCellAction(4) == DeskScene.ACT_PANEL);
        T.ok("D13 越界钳末格(=面板显隐)", DeskScene.dockCellAction(99) == DeskScene.ACT_PANEL);

        // ---- ② N1 海报轮播纯函数 ----
        T.ok("P1 环回 +1", DeskMedia.posterStep(0, 1, 5) == 1);
        T.ok("P2 末张 +1 → 0", DeskMedia.posterStep(4, 1, 5) == 0);
        T.ok("P3 首张 -1 → 末张", DeskMedia.posterStep(0, -1, 5) == 4);
        T.ok("P4 大步长取模", DeskMedia.posterStep(2, 7, 5) == 4);
        T.ok("P5 空库安全", DeskMedia.posterStep(0, 1, 0) == 0);
        T.ok("P6 mm:ss", "12:34".equals(DeskMedia.mmss(754_000)));
        T.ok("P7 零", "00:00".equals(DeskMedia.mmss(0)));
        T.ok("P8 负值防御", "00:00".equals(DeskMedia.mmss(-5)));
        T.ok("P9 h:mm:ss", "1:02:05".equals(DeskMedia.mmss(3_725_000)));
        T.ok("P10 进位秒", "00:01".equals(DeskMedia.mmss(1_000)));

        // ---- ③ HUD 低电量判定(DES-06 §3.1: <20% → gt_warning) ----
        T.ok("H1 常态双电量", !DeskScene.lowBatt("🎮 85%    📱 92%"));
        T.ok("H2 手柄低", DeskScene.lowBatt("🎮 18%    📱 92%"));
        T.ok("H3 手机低", DeskScene.lowBatt("📱 8%"));
        T.ok("H4 边界 20% 含", DeskScene.lowBatt("20%"));
        T.ok("H5 21% 不告警", !DeskScene.lowBatt("21%"));
        T.ok("H6 100% 不告警", !DeskScene.lowBatt("100%"));
        T.ok("H7 无百分号", !DeskScene.lowBatt("预览 · 视角"));
        T.ok("H8 null 防御", !DeskScene.lowBatt(null));
        T.ok("H9 孤立%不误判", !DeskScene.lowBatt("% %"));

        // ---- ④ rowOf 几何回归(视觉重制未动命中区) ----
        float top = 210f / 896f, rh = (896f - 210f) / 4f / 896f;
        T.ok("R1 标题区 -1", DeskScene.rowOf(0f) == -1);
        T.ok("R2 行界一致", DeskScene.rowOf(top + rh) == 1 && DeskScene.rowOf(top + rh * 3.5f) == 3);
        T.ok("R3 v=1 钳 3", DeskScene.rowOf(1.0f) == 3);

        System.exit(T.summary("DeskDesk3dTest"));
    }
}
