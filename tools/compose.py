#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""把多张 PNG 横向/纵向拼成一张对比图（纯 python，无 PIL）。

用法:
  python3 tools/compose.py <out.png> <h|v> <in1.png> <in2.png> [...] [--scale K] [--labels a,b,c]
说明:
  h = 横向排列（等高对齐），v = 纵向排列（等宽对齐）
  --scale K  统一缩放因子（默认自动：按第一张的高度/宽度对齐）
  --labels   用 ASCII 标签在左上角标记（无法渲染中文字形，故用 A/B/C）
"""
import sys, os
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from pngtool import load_rgba, write_png, scale_nn


def main():
    a = sys.argv[1:]
    out = a[0]
    direction = a[1]
    inputs = []
    scale = None
    labels = None
    i = 2
    while i < len(a):
        if a[i] == '--scale':
            scale = float(a[i + 1]); i += 2
        elif a[i] == '--labels':
            labels = a[i + 1].split(','); i += 2
        else:
            inputs.append(a[i]); i += 1

    imgs = []
    for p in inputs:
        w, h, rgba = load_rgba(p)
        imgs.append((w, h, rgba))
        print("载入 %s  %dx%d" % (p, w, h))

    if scale is None:
        if direction == 'h':
            # 以最大高度为基准
            target_h = max(h for _, h, _ in imgs)
            scale = (target_h, 'h')
        else:
            target_w = max(w for w, _, _ in imgs)
            scale = (target_w, 'w')

    def fit(idx):
        w, h, rgba = imgs[idx]
        if isinstance(scale, tuple):
            if scale[1] == 'h':
                k = scale[0] / float(h)
            else:
                k = scale[0] / float(w)
        else:
            k = scale
        nw, nh = max(1, int(w * k)), max(1, int(h * k))
        return scale_nn(w, h, rgba, k) if abs(k - 1.0) > 1e-6 else (w, h, rgba)

    fitted = [fit(i) for i in range(len(imgs))]

    if direction == 'h':
        H = max(h for _, h, _ in fitted)
        W = sum(w for w, _, _ in fitted)
    else:
        W = max(w for w, _, _ in fitted)
        H = sum(h for _, h, _ in fitted)

    canvas = bytearray(W * H * 4)
    # 填黑
    for p in range(0, len(canvas), 4):
        canvas[p + 3] = 255

    ox = oy = 0
    for idx, (w, h, rgba) in enumerate(fitted):
        # 居中放置
        if direction == 'h':
            x0 = ox
            y0 = (H - h) // 2
            ox += w
        else:
            x0 = (W - w) // 2
            y0 = oy
            oy += h
        for y in range(h):
            s = y * w * 4
            d = ((y0 + y) * W + x0) * 4
            canvas[d:d + w * 4] = rgba[s:s + w * 4]
        if labels and idx < len(labels):
            draw_label(canvas, W, H, x0 + 4, y0 + 4, labels[idx])

    write_png(out, W, H, canvas)
    print("→ %s  %dx%d" % (out, W, H))


# 5x7 点阵字模，仅够画 A-F 与数字
FONT = {
    'A': ["01110", "10001", "10001", "11111", "10001", "10001", "10001"],
    'B': ["11110", "10001", "11110", "10001", "10001", "10001", "11110"],
    'C': ["01111", "10000", "10000", "10000", "10000", "10000", "01111"],
    'D': ["11110", "10001", "10001", "10001", "10001", "10001", "11110"],
    'E': ["11111", "10000", "11110", "10000", "10000", "10000", "11111"],
    'F': ["11111", "10000", "11110", "10000", "10000", "10000", "10000"],
    '1': ["00100", "01100", "00100", "00100", "00100", "00100", "01110"],
    '2': ["01110", "10001", "00001", "00110", "01000", "10000", "11111"],
    '3': ["11111", "00010", "00100", "00010", "00001", "10001", "01110"],
}


def draw_label(buf, W, H, x, y, text, sc=3, pad=2):
    """在 (x,y) 处画 ASCII 标签（白字黑底）。"""
    cw, ch = 5 * sc, 7 * sc
    total_w = len(text) * (cw + sc) + pad * 2
    total_h = ch + pad * 2
    # 黑底
    for yy in range(max(0, y), min(H, y + total_h)):
        for xx in range(max(0, x), min(W, x + total_w)):
            i = (yy * W + xx) * 4
            buf[i] = buf[i + 1] = buf[i + 2] = 0
            buf[i + 3] = 255
    cx = x + pad
    for chx in text.upper():
        rows = FONT.get(chx)
        if rows:
            for ry, row in enumerate(rows):
                for rx, bit in enumerate(row):
                    if bit == '1':
                        for dy in range(sc):
                            for dx in range(sc):
                                px = cx + rx * sc + dx
                                py = y + pad + ry * sc + dy
                                if 0 <= px < W and 0 <= py < H:
                                    i = (py * W + px) * 4
                                    buf[i] = buf[i + 1] = buf[i + 2] = 255
        cx += cw + sc


main()
