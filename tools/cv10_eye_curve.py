#!/usr/bin/env python3
"""cv10_eye_curve.py —— 量出原厂实际的眼睛轮廓（从手机屏截图）。

截图里眼睛区域是「明显亮于背景」的一块；背景接近纯黑。
1) 用局部亮度阈值分离前景
2) 取最大连通块的外接框 = 两眼整体
3) 按行/列扫边界，量出每只眼的轮廓
用法: python3 tools/cv10_eye_curve.py shot.png
"""
import struct
import zlib
import sys


def read_png(path):
    d = open(path, 'rb').read()
    assert d[:8] == b'\x89PNG\r\n\x1a\n'
    pos = 8
    w = h = ct = None
    idat = b''
    while pos < len(d):
        ln = struct.unpack('>I', d[pos:pos + 4])[0]
        tag = d[pos + 4:pos + 8]
        data = d[pos + 8:pos + 8 + ln]
        pos += 12 + ln
        if tag == b'IHDR':
            w, h, bd, ct = struct.unpack('>IIBB', data[:10])
        elif tag == b'IDAT':
            idat += data
        elif tag == b'IEND':
            break
    raw = zlib.decompress(idat)
    bpp = 4 if ct == 6 else 3
    stride = w * bpp
    out = bytearray(w * h * 3)
    prev = bytearray(stride)
    p = 0
    for y in range(h):
        f = raw[p]
        p += 1
        line = bytearray(raw[p:p + stride])
        p += stride
        if f == 1:
            for i in range(bpp, stride):
                line[i] = (line[i] + line[i - bpp]) & 0xff
        elif f == 2:
            for i in range(stride):
                line[i] = (line[i] + prev[i]) & 0xff
        elif f == 3:
            for i in range(stride):
                a = line[i - bpp] if i >= bpp else 0
                line[i] = (line[i] + ((a + prev[i]) >> 1)) & 0xff
        elif f == 4:
            for i in range(stride):
                a = line[i - bpp] if i >= bpp else 0
                b = prev[i]
                c = prev[i - bpp] if i >= bpp else 0
                q = a + b - c
                pa, pb, pc = abs(q - a), abs(q - b), abs(q - c)
                pr = a if (pa <= pb and pa <= pc) else (b if pb <= pc else c)
                line[i] = (line[i] + pr) & 0xff
        for x in range(w):
            s = x * bpp
            o = (y * w + x) * 3
            out[o] = line[s]
            out[o + 1] = line[s + 1]
            out[o + 2] = line[s + 2]
        prev = line
    return w, h, out


def main():
    path = sys.argv[1]
    W, H, px = read_png(path)
    print('截图 %s  %dx%d' % (path, W, H))

    def lum(x, y):
        o = (y * W + x) * 3
        return px[o] + px[o + 1] + px[o + 2]

    # 亮度直方图，用 Otsu 找阈值
    hist = [0] * 256
    for y in range(H):
        for x in range(W):
            hist[lum(x, y) // 3] += 1
    total = W * H
    sum_all = sum(i * hist[i] for i in range(256))
    sumB = wB = 0
    best = -1
    thr = 0
    for t in range(256):
        wB += hist[t]
        if wB == 0:
            continue
        wF = total - wB
        if wF == 0:
            break
        sumB += t * hist[t]
        mB = sumB / wB
        mF = (sum_all - sumB) / wF
        v = wB * wF * (mB - mF) ** 2
        if v > best:
            best, thr = v, t
    print('Otsu 阈值 = %d (0..255)' % thr)

    # 连通块（4 邻域），只保留足够大的
    seen = bytearray(W * H)
    comps = []
    for y in range(H):
        for x in range(W):
            if seen[y * W + x] or lum(x, y) // 3 <= thr:
                continue
            stack = [(x, y)]
            seen[y * W + x] = 1
            n = 0
            x0 = x1 = x
            y0 = y1 = y
            mask = []
            while stack:
                cx, cy = stack.pop()
                n += 1
                mask.append((cx, cy))
                if cx < x0: x0 = cx
                if cx > x1: x1 = cx
                if cy < y0: y0 = cy
                if cy > y1: y1 = cy
                for dx, dy in ((1, 0), (-1, 0), (0, 1), (0, -1)):
                    nx, ny = cx + dx, cy + dy
                    if 0 <= nx < W and 0 <= ny < H and not seen[ny * W + nx] \
                            and lum(nx, ny) // 3 > thr:
                        seen[ny * W + nx] = 1
                        stack.append((nx, ny))
            if n > 500:
                comps.append((n, x0, y0, x1, y1, mask))
    comps.sort(reverse=True, key=lambda c: c[0])
    print('大块数量 = %d' % len(comps))
    for c in comps[:4]:
        print('  n=%-7d bbox=(%d,%d)-(%d,%d)  %dx%d'
              % (c[0], c[1], c[2], c[3], c[4], c[3] - c[1] + 1, c[4] - c[2] + 1))
    return 0


if __name__ == '__main__':
    sys.exit(main())
