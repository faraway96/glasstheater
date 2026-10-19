#!/usr/bin/env python3
"""把 screencap raw (RGBA_8888) 转成 PNG，并可缩小。用法: raw2png.py in.raw out.png [W] [H] [scale]"""
import struct, zlib, sys

def write_png(path, W, H, rgb_rows):
    raw = b''.join(b'\x00' + r for r in rgb_rows)
    def chunk(t, d):
        c = struct.pack('>I', len(d)) + t + d
        return c + struct.pack('>I', zlib.crc32(t + d) & 0xffffffff)
    hdr = struct.pack('>IIBBBBB', W, H, 8, 2, 0, 0, 0)
    open(path, 'wb').write(b'\x89PNG\r\n\x1a\n' + chunk(b'IHDR', hdr)
                           + chunk(b'IDAT', zlib.compress(raw, 6)) + chunk(b'IEND', b''))

inp, outp = sys.argv[1], sys.argv[2]
W = int(sys.argv[3]) if len(sys.argv) > 3 else 3200
H = int(sys.argv[4]) if len(sys.argv) > 4 else 1600
step = int(sys.argv[5]) if len(sys.argv) > 5 else 1
d = open(inp, 'rb').read()
assert len(d) >= W * H * 4, (len(d), W * H * 4)
rows = []
for y in range(0, H, step):
    base = y * W * 4
    line = bytearray()
    R = d[base:base + W * 4:4]
    G = d[base:base + W * 4:4]
    for x in range(0, W, step):
        o = base + x * 4
        line += bytes((d[o], d[o+1], d[o+2]))
    rows.append(bytes(line))
write_png(outp, W // step, H // step, rows)
print('ok', outp, W // step, 'x', H // step)
