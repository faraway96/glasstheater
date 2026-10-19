#!/usr/bin/env python3
"""眼镜屏 NDC 网格叠加器：把等角网格（头不动时应为等间距经纬线）画到截图上，
用于定量观察"边缘拉伸"。用 v2 直读 raw RGBA。
用法: ndcgrid.py in.raw out.png [W] [H] [step]
"""
import struct, zlib, sys

def write_png(path, W, H, rgb):
    raw = b''.join(b'\x00' + rgb[y*W*3:(y+1)*W*3] for y in range(H))
    def chunk(t, d):
        return struct.pack('>I', len(d)) + t + d + struct.pack('>I', zlib.crc32(t+d) & 0xffffffff)
    hdr = struct.pack('>IIBBBBB', W, H, 8, 2, 0, 0, 0)
    open(path,'wb').write(b'\x89PNG\r\n\x1a\n' + chunk(b'IHDR', hdr)
        + chunk(b'IDAT', zlib.compress(raw, 6)) + chunk(b'IEND', b''))

inp, outp = sys.argv[1], sys.argv[2]
W = int(sys.argv[3]) if len(sys.argv)>3 else 3200
H = int(sys.argv[4]) if len(sys.argv)>4 else 1600
step = int(sys.argv[5]) if len(sys.argv)>5 else 2
d = open(inp,'rb').read()
oW, oH = W//step, H//step
buf = bytearray(oW*oH*3)
for y in range(oH):
    for x in range(oW):
        o = ((y*step)*W + x*step)*4
        buf[(y*oW+x)*3:(y*oW+x)*3+3] = d[o:o+3]

# 画等间距网格（每 1/8）
def put(x, y, c):
    if 0 <= x < oW and 0 <= y < oH:
        i = (y*oW+x)*3
        buf[i:i+3] = bytes(c)
cols = [(255,80,80), (80,255,80), (80,160,255)]
for k in range(1, 8):
    for cid, col in enumerate(cols):
        # 竖线
        x = int(oW*k/8)
        for y in range(0, oH, 1):
            if (y//8) % 3 == cid: put(x, y, col); put(x+1, y, col)
        y = int(oH*k/8)
        for x in range(0, oW, 1):
            if (x//8) % 3 == cid: put(x, y, col); put(x, y+1, col)
write_png(outp, oW, oH, bytes(buf))
print('ok', outp, oW, 'x', oH)
