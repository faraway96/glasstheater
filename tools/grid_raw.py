#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""grid_raw.py —— 从 hvgrab 的 grid_full.bin 解出真实 size / posx / posy / UV。

★ 关键：抓取器里的 col/row 是**用 vtx%33 假设出来的**，不是实测。
   真正可信的是 size（glBufferData 字节数）和 posx/posy（VBO 里的原始 float）。
   本脚本只用这些原始量，反推 cols/rows。

记录格式（hvgrab.c my_bufdata，type=14，定长 64B）：
    [0]type(u32) [4]seq(u32) [8..63] payload(56B)
    payload:
      +0  vtxIndex    +4  col(假设)   +8  row(假设)   +12 size(字节)
      +16 pos.x  +20 pos.y  +24 G.x  +28 G.y  +32 grid
      +36 B.x    +40 B.y    +44 R.x  +48 R.y

用法: python3 tools/grid_raw.py [.shots/grid_full.bin]
"""
import struct
import sys

REC = 64


def u32(b, o):
    return struct.unpack_from('<I', b, o)[0]


def f32(b, o):
    return struct.unpack_from('<f', b, o)[0]


def main():
    path = sys.argv[1] if len(sys.argv) > 1 else '.shots/grid_full.bin'
    d = open(path, 'rb').read()
    n = len(d) // REC
    print('文件 %s  %d 字节  %d 条记录' % (path, len(d), n))

    types = {}
    grids = []
    for i in range(n):
        r = d[i * REC:(i + 1) * REC]
        t = u32(r, 0)
        types[t] = types.get(t, 0) + 1
        if t == 14:
            p = r[8:]
            grids.append(dict(
                vtx=u32(p, 0), col=u32(p, 4), row=u32(p, 8), size=u32(p, 12),
                posx=f32(p, 16), posy=f32(p, 20),
                gx=f32(p, 24), gy=f32(p, 28), grid=f32(p, 32),
                bx=f32(p, 36), by=f32(p, 40), rx=f32(p, 44), ry=f32(p, 48)))
    print('类型分布: %s' % sorted(types.items()))
    print('grid(type=14) 记录: %d' % len(grids))
    if not grids:
        return

    sizes = sorted(set(g['size'] for g in grids))
    print('\n★ size（glBufferData 字节数）取值: %s' % sizes)
    for s in sizes:
        stride = 64                      # 实抓 makeVBO: [this+36]=16 float
        nv = s / stride
        print('   size=%d  ->  顶点数 = %d / 64 = %.3f' % (s, s, nv))
        import math
        r = int(round(math.sqrt(nv)))
        print('      若为方阵: sqrt(%.3f) = %.4f  =>  %d x %d = %d'
              % (nv, nv ** 0.5, r, r, r * r))

    print('\n== posx / posy 的真实范围与步长 ==')
    px = sorted(set(round(g['posx'], 7) for g in grids))
    py = sorted(set(round(g['posy'], 7) for g in grids))
    print('  posx 不同值 %d 个: %.6f .. %.6f' % (len(px), px[0], px[-1]))
    print('  posy 不同值 %d 个: %.6f .. %.6f' % (len(py), py[0], py[-1]))
    if len(px) > 1:
        print('  posx 步长 = %.8f  =>  2/cols = %.8f  =>  cols = %.6f'
              % (px[1] - px[0], px[1] - px[0], 2.0 / (px[1] - px[0])))
    if len(py) > 1:
        print('  posy 步长 = %.8f  =>  2/rows = %.8f  =>  rows = %.6f'
              % (py[1] - py[0], py[1] - py[0], 2.0 / (py[1] - py[0])))

    print('\n== 每个 (posx,posy) 是否有多个顶点？==')
    seen = {}
    for g in grids:
        k = (round(g['posx'], 6), round(g['posy'], 6))
        seen[k] = seen.get(k, 0) + 1
    dup = sum(1 for v in seen.values() if v > 1)
    print('  不同的 (posx,posy) 组合: %d   其中重复的: %d' % (len(seen), dup))
    print('  → 若为 0，说明 posx/posy 唯一确定一个顶点，网格就是 %dx%d'
          % (len(px), len(py)))

    print('\n== 抽样 ==')
    for g in grids[:4] + grids[len(grids) // 2:len(grids) // 2 + 4] + grids[-4:]:
        print('  vtx=%-4d pos=(%+.5f,%+.5f) G=(%+.5f,%+.5f) grid=%.5f'
              % (g['vtx'], g['posx'], g['posy'], g['gx'], g['gy'], g['grid']))


main()
