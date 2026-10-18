#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""verify_getuv_physical.py —— 【零自由参数】复现原厂 33x33 畸变网格（1089 点 x 3 通道）。

## 结论：getUV 的"非线性"已完全闭合

模型 = libvrsdk.so getUV @0x623dc 的字面直译：

    cu = col/cols ;  cy = row/rows

    su = V - P34*cu                 V   = s10 + cA = 0.032741250
    sv = W - P4 *cy                 W   = P4/2 - cB = 0.033206250
    r  = (su^2 + sv^2) / B^2        B   = 0.032

    poly(r) = 0.9857 + 0.3807r - 0.5079r^2 + 0.5304r^3

    每色通道 k 有自己的色散因子（@0x621da 单色散线性分支）：
        f_k(r) = (1 + c_k) + m_k * r      f_G(r) = 1（基准通道）
        out_k  = -(su, sv) * poly(r) * f_k(r) / (B * poly(1))
    注意分母 poly(1) 三通道共用 —— 实测 out_ch/out_G 恰好等于 f_ch(r) 本身。

## 常数的出处（全部实抓，零拟合）

| 量 | 值 | 来源 |
|---|---|---|
| P4  | 0.066 | mVrPhoneParams[+0x04] screenMeters |
| B   | 0.032 | VrGlassParams[+0x5c] |
| P34 | 0.0594 | VrVBO[+0x34] = 0.5*eyeSeparation(0.1188) |
| s10 | 0.0327 | VrVBO[+0x38] = B + 0.0007（updateConstParams）|
| cA  | 4.125e-5 | VrVBO::setDistortion c[0] |
| cB  | -2.0625e-4 | VrVBO::setDistortion c[1] |
| poly| 0.9857, 0.3807, -0.5079, 0.5304 | GlassOpticalInfo |
| 色散| -0.003, -0.0079, 0.0056, 0.0078 | VrGlassParams[+0x4c..0x58] |

色散 4 个值按反汇编的顺序是：
    c[0x4c] → (1+c4) 的偏移，作用在 ds0
    c[0x50] → 斜率 m，作用在 ds0
    c[0x54] → (1+c6) 的偏移，作用在 ds2
    c[0x58] → 斜率 m，作用在 ds2
实测 G 是基准通道（ds1，无偏移），R 取 -0.003/-0.0079，B 取 +0.0056/+0.0078。

## 两个与标定无关的独立预言

    out_x = 0  ⇔  cu = V/P34 = 0.5511995
    out_y = 0  ⇔  cy = W/P4  = 0.5031250
实测插值 0.5512021 / 0.5031215 ⇒ 差 2.6e-06 / 3.5e-06。

用法:
  python3 tools/verify_getuv_physical.py [.shots/grid_full.csv] [-v]
"""
import csv
import sys

P4 = 0.066
B = 0.032
P34 = 0.0594
S10 = 0.0327
CA = 4.125e-5
CB = -2.0625e-4
COEF = [0.9857, 0.3807, -0.5079, 0.5304]
DISP = [-0.003, -0.0079, 0.0056, 0.0078]
COLS = ROWS = 32

V = S10 + CA
W = P4 * 0.5 - CB

# 通道 -> (偏移 c_k, 斜率 m_k)。G 是基准（无反汇编偏移项）。
CH = {
    "R": (DISP[0], DISP[1]),
    "G": (0.0, 0.0),
    "B": (DISP[2], DISP[3]),
}


def poly(r):
    return COEF[0] + COEF[1] * r + COEF[2] * r * r + COEF[3] * r ** 3


def factor(r, ch):
    a, m = CH[ch]
    return (1.0 + a) + m * r


BASE = poly(1.0)      # 三通道共用同一个归一化基准


def get_uv(col, row, ch):
    cu = col / float(COLS)
    cy = row / float(ROWS)
    su = V - P34 * cu
    sv = W - P4 * cy
    r = (su * su + sv * sv) / (B * B)
    k = poly(r) * factor(r, ch) / (B * BASE)
    return -su * k, -sv * k


def main():
    path = sys.argv[1] if len(sys.argv) > 1 and not sys.argv[1].startswith("-")         else ".shots/grid_full.csv"
    rows = {}
    with open(path) as f:
        for d in csv.DictReader(f):
            rows[int(float(d["vtx"]))] = {k: float(v) for k, v in d.items()}

    print("== 实抓常数（零拟合参数）==")
    print("   P4 = %.6f     B  = %.6f     P34 = %.6f" % (P4, B, P34))
    print("   V  = s10+cA  = %.9f" % V)
    print("   W  = P4/2-cB = %.9f" % W)
    print("   BASE         = poly(1.0) = %.7f  （三通道共用）" % BASE)
    print("   色散因子 f_k(r) = (1+c_k) + m_k*r :")
    for ch in ("G", "R", "B"):
        a, m = CH[ch]
        print("     %s : f(r) = %.6f %+.6f*r" % (ch, 1 + a, m))

    print("\n== 独立预言 vs 实测（过零点，与标定无关）==")
    def cross(axis, row_fix, col_fix):
        seq = []
        for vi in rows:
            col, row = vi % 33, vi // 33
            if col_fix is None:
                if row != row_fix:
                    continue
                seq.append((col, rows[vi][axis]))
            else:
                if col != col_fix:
                    continue
                seq.append((row, rows[vi][axis]))
        seq.sort()
        for i in range(1, len(seq)):
            if (seq[i - 1][1] < 0) != (seq[i][1] < 0):
                a, b = seq[i - 1], seq[i]
                return a[0] + (b[0] - a[0]) * (a[1] / (a[1] - b[1]))
        return None
    cx = cross("Gx", 16, None)
    cy_ = cross("Gy", None, 16)
    print("   out_x 过零  预言 cu = %.7f   实测 %.7f   差 %.1e"
          % (V / P34, cx / 32.0, abs(cx / 32.0 - V / P34)))
    print("   out_y 过零  预言 cy = %.7f   实测 %.7f   差 %.1e"
          % (W / P4, cy_ / 32.0, abs(cy_ / 32.0 - W / P4)))

    print("\n== 逐点对拍：1089 点 x 3 通道（零拟合参数）==")
    worst = 0.0
    for ch in ("G", "R", "B"):
        mxu = mxv = 0.0
        au = av = None
        for vi, r in rows.items():
            ox, oy = get_uv(vi % 33, vi // 33, ch)
            if abs(ox - r[ch + "x"]) > mxu:
                mxu, au = abs(ox - r[ch + "x"]), (vi % 33, vi // 33, ox, r[ch + "x"])
            if abs(oy - r[ch + "y"]) > mxv:
                mxv, av = abs(oy - r[ch + "y"]), (vi % 33, vi // 33, oy, r[ch + "y"])
        print("   [%sx] max|err|=%.3e  @(col=%2d,row=%2d)  pred=%+.7f  meas=%+.7f"
              % (ch, mxu, au[0], au[1], au[2], au[3]))
        print("   [%sy] max|err|=%.3e  @(col=%2d,row=%2d)  pred=%+.7f  meas=%+.7f"
              % (ch, mxv, av[0], av[1], av[2], av[3]))
        worst = max(worst, mxu, mxv)

    print("\n== 判据 ==")
    ok = worst < 1e-4
    print("   全局最大绝对误差 = %.4e   （输出量级 3.5 ⇒ 相对 %.2e）"
          % (worst, worst / 3.5))
    print("   → %s" % ("PASS：getUV 完全闭合，零自由参数" if ok else "FAIL"))
    if ok:
        print("   『非线性关系，拟合残差 95.9%』的结论作废：那是建模方式错，不是数据错。")
    return 0 if ok else 1


sys.exit(main())
