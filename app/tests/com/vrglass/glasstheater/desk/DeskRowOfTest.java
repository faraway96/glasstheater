package com.vrglass.glasstheater.desk;

import com.vrglass.glasstheater.T;

/**
 * DEV-T2 单元测试:DeskScene.rowOf(侧板 v 坐标→行号判定, 与 drawSideBitmap 行几何对齐)。
 * 几何(SideH=896): 标题区 top=210/896, 4 行均分 rh=(896-210)/4/896; 界外=-1, 行号钳 0..3。
 * 纯 JVM:rowOf 仅算术, DeskScene 静态区无 android 初始化。
 */
public class DeskRowOfTest {
    private static final float TOP = 210f / 896f;
    private static final float RH = (896f - 210f) / 4f / 896f;

    public static void main(String[] a) {
        T.ok("R1 标题区(0) → -1", DeskScene.rowOf(0f) == -1);
        T.ok("R1 标题区下缘上方 → -1", DeskScene.rowOf(TOP - 0.01f) == -1);

        T.ok("R2 top 恰入行 0", DeskScene.rowOf(TOP) == 0);
        for (int r = 0; r < 4; r++) {
            T.ok("R2 行 " + r + " 中心命中", DeskScene.rowOf(TOP + RH * (r + 0.5f)) == r);
        }

        T.ok("R3 超出 4 行总高 → 界外 -1", DeskScene.rowOf(TOP + RH * 4f + 0.01f) == -1);
        T.ok("R3 v=1.0(恰底缘, r 截断=4) → 钳 3", DeskScene.rowOf(1.0f) == 3);
        T.ok("R4 行 3 内不越界", DeskScene.rowOf(TOP + RH * 3.5f) == 3);
        T.ok("R5 行 0/1 分界恰判上行 1", DeskScene.rowOf(TOP + RH) == 1);

        System.exit(T.summary("DeskRowOfTest"));
    }
}
