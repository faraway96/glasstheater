#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""probe_grid.py —— 把实测 33x33 网格按行/列切片打印，用于目视核对结构。

用法: python3 tools/probe_grid.py [.shots/grid_full.csv]
"""
import csv
import sys

SCREEN_M = 0.066
B_DIV = 0.032
P34 = 0.0594
S10 = 0.0327
C = [4.125e-5, -2.0625e-4, -4.125e-5, 2.475e-4]
COEF = [0.9857, 0.3807, -0.5079, 0.5304]


def poly(r):
    return COEF[0] + COEF[1] * r + COEF[2] * r * r + COEF[3] * r ** 3


def main():
    path = sys.argv[1] if len(sys.argv) > 1 else ".shots/grid_full.csv"
    rows = []
    with open(path) as f:
        for d in csv.DictReader(f):
            rows.append({k: float(v) for k, v in d.items()})
    rows.sort(key=lambda r: int(r["vtx"]))
    S = 33
    grid = {}
    for r in rows:
        vi = int(r["vtx"])
        grid[(vi % S, vi // S)] = r

    print("== 核对索引映射：vtx -> (col,row) -> (posx,posy) ==")
    for vi in (0, 1, 32, 33, 34, 1056, 1088):
        r = rows[vi]
        print("   vtx=%4d  posx=%+.5f posy=%+.5f  (col=%d,row=%d)" % (
            vi, r["posx"], r["posy"], vi % S, vi // S))

    print("\n== 实测 G 通道按 (col,row) ==")
    hdr = "        " + "".join("col=%2d   " % c for c in (0, 8, 16, 24, 32))
    print(hdr)
    for row in (0, 8, 16, 24, 32):
        line = "row=%2d  " % row
        for col in (0, 8, 16, 24, 32):
            r = grid[(col, row)]
            line += "(%+.4f,%+.4f) " % (r["Gx"], r["Gy"])
        print(line)

    print("\n== 物理 s18 / s16（getUV 内部量）==")
    print("   s18 = ((s10+cA) - P34*cu)/B   s16 = (cB - P4/2 - P4*cy)/B")
    for row in (0, 8, 16, 24, 32):
        cy = row / 32.0
        s16 = (C[1] - SCREEN_M * 0.5 - SCREEN_M * cy) / B_DIV
        line = "row=%2d cy=%.3f s16=%+.5f  " % (row, cy, s16)
        for col in (0, 16, 32):
            cu = col / 32.0
            s18 = ((S10 + C[0]) - P34 * cu) / B_DIV
            line += " s18(%-2d)=%+.5f" % (col, s18)
        print(line)

    print("\n== 实测的 |Gx| / |Gy| 是否随 row 单调 ==")
    for col in (0, 16, 32):
        print("   col=%2d (%+.4f,%+.4f) | %+.4f | %+.4f | %+.4f | %+.4f | %+.4f" % (
            col, grid[(col, 0)]["Gx"], grid[(col, 0)]["Gy"],
            grid[(col, 0)]["Gy"], grid[(col, 8)]["Gy"], grid[(col, 16)]["Gy"],
            grid[(col, 24)]["Gy"], grid[(col, 32)]["Gy"]))

    print("\n== 实测 Gx 随 col（固定 row）==")
    for row in (0, 16, 32):
        line = "   row=%2d: " % row
        for col in (0, 8, 16, 24, 32):
            line += "%+.4f " % grid[(col, row)]["Gx"]
        print(line)


main()
