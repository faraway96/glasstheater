#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Measure the rendered surface region in a screenshot.
Usage: python3 tools/measure.py <png> [y0 y1]
"""
import sys, os
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from pngtool import load_rgba


def main():
    p = sys.argv[1]
    w, h, rgba = load_rgba(p)
    y0 = int(sys.argv[2]) if len(sys.argv) > 2 else 0
    y1 = int(sys.argv[3]) if len(sys.argv) > 3 else h
    print('image %dx%d  region y=%d..%d' % (w, h, y0, y1))

    def px(x, y):
        i = (y * w + x) * 4
        return rgba[i], rgba[i + 1], rgba[i + 2]

    def nonblack(x, y, thr=24):
        r, g, b = px(x, y)
        return r + g + b > thr

    print('--- row extent (every 8px) ---')
    for y in range(y0, min(y1, h), 8):
        xs = [x for x in range(0, w, 2) if nonblack(x, y)]
        if xs:
            print('y=%4d  x=%d..%d  n=%d' % (y, xs[0], xs[-1], len(xs)))
        else:
            print('y=%4d  (empty)' % y)

    mid = (y0 + min(y1, h)) // 2
    print('--- column runs at y=%d ---' % mid)
    runs = []
    cur = None
    for x in range(w):
        b = nonblack(x, mid)
        if cur is None or cur[0] != b:
            if cur:
                runs.append((cur[0], cur[1], x - 1))
            cur = (b, x)
    if cur:
        runs.append((cur[0], cur[1], w - 1))
    for b, a, z in runs:
        r, g, bl = px((a + z) // 2, mid)
        print('  nonblack=%-5s x=%4d..%4d w=%4d  mid_rgb=(%d,%d,%d)' % (b, a, z, z - a + 1, r, g, bl))


main()
