#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""反解合成器实际采样的 UV 窗口。

原理：drawProbe 用 R 通道编码列、G 通道编码行：
    R = col/(n-1)*255 ,  G = row/(n-1)*255
输出图里任意像素的 (col,row) 可直接反解，于是
    U = col/(n-1) ,  V = row/(n-1)
就是该像素对应的 FBO 归一化坐标。整幅输出的 U/V 范围 = 实际采样窗口。

用法: python3 tools/uvwin.py <png> <n> [split]
  split: 左右眼分别分析（默认自动）
"""
import sys, os
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from pngtool import load_rgba


def analyze(w, h, rgba, x0, x1, n, label):
    us, vs = [], []
    for y in range(0, h, 2):
        for x in range(x0, x1, 2):
            i = (y * w + x) * 4
            r, g, b = rgba[i], rgba[i + 1], rgba[i + 2]
            u = r / 255.0
            v = g / 255.0
            us.append(u)
            vs.append(v)
    if not us:
        return
    print("%s  像素数=%d" % (label, len(us)))
    print("   U: min=%.4f max=%.4f  跨度=%.4f  (=FBO 宽的 %.2f%%)"
          % (min(us), max(us), max(us) - min(us), 100 * (max(us) - min(us))))
    print("   V: min=%.4f max=%.4f  跨度=%.4f  (=FBO 高的 %.2f%%)"
          % (min(vs), max(vs), max(vs) - min(vs), 100 * (max(vs) - min(vs))))
    cu = (min(us) + max(us)) / 2
    cv = (min(vs) + max(vs)) / 2
    print("   中心: U=%.4f V=%.4f   (正中应为 0.5000/0.5000)" % (cu, cv))
    if max(us) - min(us) > 0.001:
        print("   → 横向放大倍数 ≈ %.1fx   纵向 ≈ %.1fx"
              % (1.0 / (max(us) - min(us)), 1.0 / max(1e-6, max(vs) - min(vs))))
    # 分布直方（10 段）
    print("   U 分布:", end=" ")
    for k in range(10):
        lo, hi = k / 10.0, (k + 1) / 10.0
        c = sum(1 for u in us if lo <= u < hi)
        if c:
            print("%.1f-%.1f:%d%%" % (lo, hi, 100 * c // len(us)), end=" ")
    print()


def main():
    p = sys.argv[1]
    n = int(sys.argv[2]) if len(sys.argv) > 2 else 64
    w, h, rgba = load_rgba(p)
    print("图像 %dx%d  探针维度 n=%d\n" % (w, h, n))
    mode = sys.argv[3] if len(sys.argv) > 3 else "auto"
    if mode == "both" or (mode == "auto" and w > 1.5 * h):
        analyze(w, h, rgba, 0, w // 2, n, "[左半/eye0]")
        analyze(w, h, rgba, w // 2, w, n, "[右半/eye1]")
    else:
        analyze(w, h, rgba, 0, w, n, "[整幅]")


main()
