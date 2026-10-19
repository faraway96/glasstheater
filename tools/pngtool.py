#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Pure-python PNG decode/crop/scale/write (no PIL available on this device).

Usage:
  python3 tools/pngtool.py info  <in.png>
  python3 tools/pngtool.py crop  <in.png> <out.png> <x> <y> <w> <h> [scale]
  python3 tools/pngtool.py scale <in.png> <out.png> <scale>
  python3 tools/pngtool.py probe <in.png> <x> <y> [n]
  python3 tools/pngtool.py scan  <in.png> [step]      # row/col band summary
"""
import sys, zlib, struct


def read_png(path):
    data = open(path, 'rb').read()
    assert data[:8] == b'\x89PNG\r\n\x1a\n', 'not a png'
    pos = 8
    idat = []
    ihdr = None
    plte = None
    trns = None
    while pos < len(data):
        ln = struct.unpack('>I', data[pos:pos + 4])[0]
        typ = data[pos + 4:pos + 8]
        body = data[pos + 8:pos + 8 + ln]
        pos += 12 + ln
        if typ == b'IHDR':
            ihdr = struct.unpack('>IIBBBBB', body)
        elif typ == b'IDAT':
            idat.append(body)
        elif typ == b'PLTE':
            plte = body
        elif typ == b'tRNS':
            trns = body
        elif typ == b'IEND':
            break
    w, h, depth, ctype, comp, filt, inter = ihdr
    assert depth == 8, 'only 8-bit supported, got %d' % depth
    assert inter == 0, 'interlaced not supported'
    raw = zlib.decompress(b''.join(idat))
    ch = {0: 1, 2: 3, 3: 1, 4: 2, 6: 4}[ctype]
    stride = w * ch
    out = bytearray(h * stride)
    prev = bytearray(stride)
    p = 0
    for y in range(h):
        ft = raw[p]; p += 1
        line = bytearray(raw[p:p + stride]); p += stride
        if ft == 1:
            for i in range(ch, stride):
                line[i] = (line[i] + line[i - ch]) & 0xFF
        elif ft == 2:
            for i in range(stride):
                line[i] = (line[i] + prev[i]) & 0xFF
        elif ft == 3:
            for i in range(stride):
                a = line[i - ch] if i >= ch else 0
                line[i] = (line[i] + ((a + prev[i]) >> 1)) & 0xFF
        elif ft == 4:
            for i in range(stride):
                a = line[i - ch] if i >= ch else 0
                b = prev[i]
                c = prev[i - ch] if i >= ch else 0
                pa = abs(b - c); pb = abs(a - c); pc = abs(a + b - 2 * c)
                pr = a if (pa <= pb and pa <= pc) else (b if pb <= pc else c)
                line[i] = (line[i] + pr) & 0xFF
        elif ft != 0:
            raise ValueError('bad filter %d at row %d' % (ft, y))
        out[y * stride:(y + 1) * stride] = line
        prev = line
    return w, h, ch, ctype, plte, trns, out


def rgba_of(ctype, ch, plte, px, idx):
    if ctype == 3:
        i = px[idx] * 3
        return plte[i], plte[i + 1], plte[i + 2], 255
    if ctype == 0:
        v = px[idx]; return v, v, v, 255
    if ctype == 4:
        v = px[idx]; return v, v, v, px[idx + 1]
    if ctype == 2:
        return px[idx], px[idx + 1], px[idx + 2], 255
    return px[idx], px[idx + 1], px[idx + 2], px[idx + 3]


def write_png(path, w, h, rgba):
    raw = bytearray()
    for y in range(h):
        raw.append(0)
        raw += rgba[y * w * 4:(y + 1) * w * 4]
    comp = zlib.compress(bytes(raw), 6)

    def chunk(t, b):
        return struct.pack('>I', len(b)) + t + b + struct.pack('>I', zlib.crc32(t + b) & 0xFFFFFFFF)

    ihdr = struct.pack('>IIBBBBB', w, h, 8, 6, 0, 0, 0)
    open(path, 'wb').write(b'\x89PNG\r\n\x1a\n' + chunk(b'IHDR', ihdr)
                           + chunk(b'IDAT', comp) + chunk(b'IEND', b''))


def to_rgba(w, h, ch, ctype, plte, buf):
    if ctype == 6:
        return bytearray(buf)
    out = bytearray(w * h * 4)
    for y in range(h):
        base = y * w * ch
        o = y * w * 4
        for x in range(w):
            r, g, b, a = rgba_of(ctype, ch, plte, buf, base + x * ch)
            i = o + x * 4
            out[i] = r; out[i + 1] = g; out[i + 2] = b; out[i + 3] = a
    return out


def load_rgba(path):
    w, h, ch, ctype, plte, trns, buf = read_png(path)
    return w, h, to_rgba(w, h, ch, ctype, plte, buf)


def crop_rgba(w, h, rgba, x, y, cw, chh):
    x = max(0, x); y = max(0, y)
    cw = min(cw, w - x); chh = min(chh, h - y)
    out = bytearray(cw * chh * 4)
    for r in range(chh):
        s = ((y + r) * w + x) * 4
        out[r * cw * 4:(r + 1) * cw * 4] = rgba[s:s + cw * 4]
    return cw, chh, out


def scale_nn(w, h, rgba, k):
    nw, nh = int(w * k), int(h * k)
    out = bytearray(nw * nh * 4)
    for y in range(nh):
        sy = min(h - 1, int(y / k))
        for x in range(nw):
            sx = min(w - 1, int(x / k))
            s = (sy * w + sx) * 4
            d = (y * nw + x) * 4
            out[d:d + 4] = rgba[s:s + 4]
    return nw, nh, out


def main():
    a = sys.argv
    if len(a) < 2:
        print(__doc__); return
    cmd = a[1]
    if cmd == 'info':
        w, h, ch, ctype, plte, trns, buf = read_png(a[2])
        print('w=%d h=%d channels=%d colortype=%d bytes=%d' % (w, h, ch, ctype, len(buf)))
    elif cmd == 'crop':
        src, dst = a[2], a[3]
        x, y, cw, chh = int(a[4]), int(a[5]), int(a[6]), int(a[7])
        k = float(a[8]) if len(a) > 8 else 1.0
        w, h, rgba = load_rgba(src)
        cx, cy, c = crop_rgba(w, h, rgba, x, y, cw, chh)
        if k != 1.0:
            cx, cy, c = scale_nn(cx, cy, c, k)
        write_png(dst, cx, cy, c)
        print('crop %s -> %s  %dx%d -> %dx%d scale=%s' % (src, dst, cw, chh, cx, cy, k))
    elif cmd == 'scale':
        w, h, rgba = load_rgba(a[2])
        nw, nh, o = scale_nn(w, h, rgba, float(a[4]))
        write_png(a[3], nw, nh, o)
        print('scale -> %dx%d' % (nw, nh))
    elif cmd == 'probe':
        w, h, rgba = load_rgba(a[2])
        x, y = int(a[3]), int(a[4])
        n = int(a[5]) if len(a) > 5 else 6
        for dy in range(-n, n + 1):
            row = []
            for dx in range(-n, n + 1):
                px, py = min(w - 1, max(0, x + dx)), min(h - 1, max(0, y + dy))
                i = (py * w + px) * 4
                row.append('%02x%02x%02x' % (rgba[i], rgba[i + 1], rgba[i + 2]))
            print('y=%4d %s' % (y + dy, ' '.join(row)))
    elif cmd == 'scan':
        w, h, rgba = load_rgba(a[2])
        step = int(a[3]) if len(a) > 3 else 40
        print('size %dx%d step=%d' % (w, h, step))
        for y in range(0, h, step):
            vals = []
            for x in range(0, w, max(1, w // 8)):
                i = (y * w + x) * 4
                vals.append('%02x%02x%02x' % (rgba[i], rgba[i + 1], rgba[i + 2]))
            print('y=%4d  %s' % (y, ' '.join(vals)))
    else:
        print(__doc__)


if __name__ == '__main__':
    main()
