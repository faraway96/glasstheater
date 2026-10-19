#!/usr/bin/env python3
"""cv10_eye_shape.py —— 用实抓到的原厂参数，重建「单眼采样区域」形状与 UV 表。

数据来源（全部是 .shots/grab.bin 实抓，不是猜的）：
  · loc=1/2 的 4x4 mov matrix（原厂顶点着色器 oTexCoord = proj.xy / proj.z）
  · setDistortion 存下的 c[4]（@this+0x4c/0x50/0x54/0x58）
  · VrGlassParams: B = [GP+0x5c]（分裂轴），B2 = [GP+0x60]（第二通道除法基准）
  · updateConstParams 存下的 [0x28] = getDispresiveScale(1.0)、[0x34] = t10、
    [0x38] / [0x3c]（flag 选的那个平移量 s10）
  · GlassOpticalInfo 的 4 个系数（原厂 getDispresiveScale mode=1 的多项式）

语义（libvrsdk VrVBO::getUV @0x623dc 逐条反汇编，arm32）：
    x = u/cols ; y = v/rows                       s16 = u/cols, s2 = v/rows
    s4  = [this+0x34] = t10                       （= |P14| - 0.5*P0c，线性斜率）
    s10 = flag ? [0x38] : [0x3c]                  （平移量）
    cA  = flag ? [0x4c] : [0x54]                  cB = flag ? [0x50] : [0x58]
    s20 = cB - P[4]*0.5 - P[4]*x                  ← 用 vnmls，注意是 **减**
    s22 = s10 + cA - s4*y
    n.x = s20 / B ;  n.y = s22 / B
    s   = getDispresiveScale(n.x² + n.y²)
    uv  = (n.x * s / [0x28],  n.y * s / [0x2c])
"""
import struct
import sys

GRID = 32


def f32(b, o):
    return struct.unpack_from('<f', b, o)[0]


def u32(b, o):
    return struct.unpack_from('<I', b, o)[0]


def mat(v):
    return [[v[c * 4 + r] for c in range(4)] for r in range(4)]


def apply(M, a):
    return [sum(M[r][c] * a[c] for c in range(4)) for r in range(4)]


def write_png(path, W, H, img):
    import zlib
    raw = bytearray()
    for y in range(H):
        raw.append(0)
        for x in range(W):
            raw += bytes(img[y][x])

    def chunk(tag, data):
        c = struct.pack('>I', len(data)) + tag + data
        return c + struct.pack('>I', zlib.crc32(tag + data) & 0xffffffff)
    png = b'\x89PNG\r\n\x1a\n'
    png += chunk(b'IHDR', struct.pack('>IIBBBBB', W, H, 8, 2, 0, 0, 0))
    png += chunk(b'IDAT', zlib.compress(bytes(raw), 9))
    png += chunk(b'IEND', b'')
    open(path, 'wb').write(png)


def main():
    path = '.shots/grab.bin'
    for a in sys.argv[1:]:
        if a.endswith('.bin'):
            path = a
    d = open(path, 'rb').read()
    recs = [(u32(d, i * 64), d[i * 64 + 8:(i + 1) * 64]) for i in range(len(d) // 64)]
    mov1 = mov2 = None
    c = None
    B = B2 = None
    scale028 = t10 = f38 = f3c = None
    coeff = None
    gpraw = b''
    for t, p in recs:
        if t == 6:
            loc = u32(p, 0)
            flag = u32(p, 8)
            if loc not in (1, 2):
                continue
            cur = mov1 if loc == 1 else mov2
            if flag == 0xA5A5:
                if cur is not None and len(cur) == 11:
                    ext = [f32(p, 12 + 4 * i) for i in range(5)]
                    if loc == 1:
                        mov1 = cur + ext
                    else:
                        mov2 = cur + ext
            elif cur is None:
                if loc == 1:
                    mov1 = [f32(p, 12 + 4 * i) for i in range(11)]
                else:
                    mov2 = [f32(p, 12 + 4 * i) for i in range(11)]
        elif t == 3:
            c = [f32(p, 16 + 4 * i) for i in range(4)]
            B = f32(p, 32)
        elif t == 4:
            if u32(p, 0) == 1:
                scale028 = f32(p, 4)
                t10 = f32(p, 16)
                f38 = f32(p, 20)
                f3c = f32(p, 24)
        elif t == 2 and coeff is None:
            coeff = [f32(p, 4 * i) for i in range(4)]
        elif t == 8:
            gpraw += p[:56]
    # VrGlassParams 快照：每条记录 56B，但只有前 28B 有内容（偏移 0..27 和 28..55）
    flat = bytearray(128)
    for k in range(4):
        seg = gpraw[k * 56:(k + 1) * 56]
        for i in range(28):
            o = k * 28 + i
            if o < 128:
                flat[o] = seg[i]
    if len(gpraw) >= 224:
        B2 = struct.unpack_from('<f', bytes(flat), 0x60)[0]
    print('mov matrix(左/flag0) =', ['%.6f' % x for x in mov1])
    print('mov matrix(右/flag1) =', ['%.6f' % x for x in (mov2 or mov1)])
    print('c[4] =', ['%.8g' % x for x in c], ' B=[GP+0x5c]=%.8g' % B)
    print('[0x28]=%.8g  t10=[0x34]=%.8g  [0x38]=%.8g  [0x3c]=%.8g' %
          (scale028, t10, f38, f3c))
    print('多項式系数 =', ['%.8g' % x for x in coeff])

    def pscale(rr):
        a1, a2, a3, a4 = coeff
        return 1.0 + a1 * rr + a2 * rr * rr + a3 * rr ** 3 + a4 * rr ** 4

    M = mat(mov1)

    def uv_at(i, j, flag=False):
        u = i / (GRID - 1.0)
        v = j / (GRID - 1.0)
        cA = c[0] if flag else c[2]
        cB = c[1] if flag else c[3]
        s10 = f38 if flag else f3c
        nx = cB / B - t10 * u      # P[4] == 0 → 项消失
        ny = (s10 + cA - t10 * v) / B
        s = pscale(nx * nx + ny * ny)
        gx = nx * s / scale028
        gy = ny * s / scale028
        p = apply(M, [gx, gy, -1.0, 1.0])
        z = max(p[2], 1e-5)
        return p[0] / z, p[1] / z

    pts = [[uv_at(i, j) for i in range(GRID)] for j in range(GRID)]
    us = [p[0] for r in pts for p in r]
    vs = [p[1] for r in pts for p in r]
    print('\n采样窗口（眼纹理 0..1，flag=0）：')
    print('  u: %.5f .. %.5f   宽 %.5f' % (min(us), max(us), max(us) - min(us)))
    print('  v: %.5f .. %.5f   高 %.5f' % (min(vs), max(vs), max(vs) - min(vs)))
    print('  四角:')
    for (j, i, nm) in [(0, 0, '左下'), (0, GRID - 1, '右下'),
                       (GRID - 1, 0, '左上'), (GRID - 1, GRID - 1, '右上')]:
        print('    %-4s -> (%.5f, %.5f)' % (nm, pts[j][i][0], pts[j][i][1]))
    print('  边中点:')
    print('    下中 -> (%.5f, %.5f)' % pts[0][GRID // 2])
    print('    上中 -> (%.5f, %.5f)' % pts[GRID - 1][GRID // 2])
    print('    左中 -> (%.5f, %.5f)' % pts[GRID // 2][0])
    print('    右中 -> (%.5f, %.5f)' % pts[GRID // 2][GRID - 1])

    # 另一只眼（flag=1）
    pts1 = [[uv_at(i, j, True) for i in range(GRID)] for j in range(GRID)]
    us1 = [p[0] for r in pts1 for p in r]
    vs1 = [p[1] for r in pts1 for p in r]
    print('\n采样窗口（flag=1）：u %.5f..%.5f  v %.5f..%.5f' %
          (min(us1), max(us1), min(vs1), max(vs1)))

    if '--png' in sys.argv:
        draw(pts, sys.argv[sys.argv.index('--png') + 1], 'eye_shape_reconstructed.png')


def draw(pts, out, label):
    W, H = 512, 1024
    img = [[(18, 18, 22) for _ in range(W)] for _ in range(H)]
    # 1 格 = 1/32 的归一化范围；显示 v 的 0..1.4
    vr = 1.4
    for j in range(len(pts) - 1):
        for i in range(len(pts[0]) - 1):
            p = pts[j][i]
            x = int(p[0] * W)
            y = int((1 - p[1] / vr) * H)
            if 0 <= x < W and 0 <= y < H:
                img[y][x] = (255, 70, 70)
    for xx in range(W):
        yq = int((1 - 1.0 / vr) * H)
        if 0 <= yq < H:
            img[yq][xx] = (60, 60, 90)
    outline = [pts[0][i] for i in range(len(pts[0]))]
    outline += [pts[j][-1] for j in range(len(pts))]
    outline += [pts[-1][i] for i in range(len(pts[0]) - 1, -1, -1)]
    outline += [pts[j][0] for j in range(len(pts) - 1, -1, -1)]
    for k in range(len(outline) - 1):
        a, b = outline[k], outline[k + 1]
        for t in range(301):
            x = int((a[0] + (b[0] - a[0]) * t / 300) * W)
            y = int((1 - (a[1] + (b[1] - a[1]) * t / 300) / vr) * H)
            if 0 <= x < W and 0 <= y < H:
                img[y][x] = (0, 255, 90)
    write_png(out, W, H, img)
    print('\n已画 %s（绿=窗口边界，红=网格顶点，蓝=纹理 v=1 那条线）' % out)


if __name__ == '__main__':
    main()
