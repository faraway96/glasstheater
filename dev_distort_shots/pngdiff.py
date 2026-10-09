#!/usr/bin/env python
# DEV-DISTORT 自测工具: 纯 python PNG 解码(无三方库) + 两图逐像素差分统计。
# 用法: python dev_distort_shots/pngdiff.py before.png after.png
import sys, zlib, struct

def read_png(path):
    d = open(path, 'rb').read()
    assert d[:8] == b'\x89PNG\r\n\x1a\n', 'not png'
    pos, idat, w = 8, b'', None
    while pos < len(d):
        ln = struct.unpack('>I', d[pos:pos+4])[0]
        typ = d[pos+4:pos+8]
        data = d[pos+8:pos+8+ln]
        if typ == b'IHDR':
            w, h, depth, ctype = struct.unpack('>IIBB', data[:10])
            assert depth == 8 and ctype in (2, 6) and data[12] == 0, 'unsupported png'
            ch = 3 if ctype == 2 else 4
        elif typ == b'IDAT':
            idat += data
        pos += 12 + ln
    raw = zlib.decompress(idat)
    stride = w * ch
    out = bytearray(w * h * ch)
    prev = bytearray(stride)
    p = 0
    for y in range(h):
        f = raw[p]; p += 1
        line = bytearray(raw[p:p+stride]); p += stride
        if f == 1:
            for i in range(ch, stride): line[i] = (line[i] + line[i-ch]) & 0xFF
        elif f == 2:
            for i in range(stride): line[i] = (line[i] + prev[i]) & 0xFF
        elif f == 3:
            for i in range(stride):
                a = line[i-ch] if i >= ch else 0
                line[i] = (line[i] + ((a + prev[i]) >> 1)) & 0xFF
        elif f == 4:
            for i in range(stride):
                a = line[i-ch] if i >= ch else 0
                b = prev[i]
                c = prev[i-ch] if i >= ch else 0
                pp = a + b - c
                pa, pb, pc = abs(pp-a), abs(pp-b), abs(pp-c)
                pr = a if (pa <= pb and pa <= pc) else (b if pb <= pc else c)
                line[i] = (line[i] + pr) & 0xFF
        out[y*stride:(y+1)*stride] = line
        prev = line
    return w, h, ch, bytes(out)

def main():
    w1, h1, c1, a = read_png(sys.argv[1])
    w2, h2, c2, b = read_png(sys.argv[2])
    print(f'{sys.argv[1].split("/")[-1]}: {w1}x{h1} ch{c1} | {sys.argv[2].split("/")[-1]}: {w2}x{h2} ch{c2}')
    if (w1, h1) != (w2, h2):
        print('尺寸不同, 无法逐像素比对'); return
    ch = min(c1, c2)
    n = diff1 = diff8 = diff32 = 0
    maxd = 0
    for i in range(0, len(a), ch):
        for k in range(ch):
            dd = abs(a[i+k] - b[i+k])
            if dd > maxd: maxd = dd
            if dd > 1:
                diff1 += 1
                if dd > 8: diff8 += 1
                if dd > 32: diff32 += 1
        n += 1
    tot = n * ch
    print(f'采样点={tot} 差>1={(diff1/tot)*100:.3f}% 差>8={(diff8/tot)*100:.3f}% 差>32={(diff32/tot)*100:.3f}% 最大差={maxd}')

main()
