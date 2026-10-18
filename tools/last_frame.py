
#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""last_frame.py -- 只看每一帧的结尾：最后一次 bindFramebuffer(0) 之后画了什么。

用户洞察：FBO 中间切换很多，但以最后一次为准 —— 最后画到默认帧缓冲（fb=0）
的那次 draw 才是真正上屏的内容。

本脚本按帧切分（fb 0 -> 非0 -> ... -> 0），取每段的尾部。
"""
import struct, sys, collections

REC = 64

def u32(b, o):
    return struct.unpack_from('<I', b, o)[0]

path = sys.argv[1] if len(sys.argv) > 1 else '.shots/grid5.bin'
d = open(path, 'rb').read()

ev = []
for i in range(len(d) // REC):
    r = d[i*REC:(i+1)*REC]
    t = u32(r, 0); seq = u32(r, 4); p = r[8:]
    if t == 17:
        ev.append((seq, 'FBO', u32(p, 4)))
    elif t == 15:
        ev.append((seq, 'VP', (u32(p, 8), u32(p, 12))))
    elif t == 12:
        ev.append((seq, 'DRAW', (u32(p, 12), u32(p, 4))))
    elif t == 22:
        ev.append((seq, 'TEX', (u32(p, 0), u32(p, 4), u32(p, 8))))
    elif t == 21:
        ev.append((seq, 'ACTIVE', u32(p, 0)))
ev.sort()

print('== 主线：最后一个 bindFramebuffer 的状态 ==')
cur_fbo = None
cur_vp = None
unit_tex2d = {}
draws_to_default = []
for seq, kind, val in ev:
    if kind == 'FBO':
        cur_fbo = val
    elif kind == 'VP':
        cur_vp = val
    elif kind == 'ACTIVE':
        pass
    elif kind == 'TEX':
        tg, tex, unit = val
        if tg == 0xde1:
            unit_tex2d[unit] = tex
    elif kind == 'DRAW':
        if cur_fbo == 0:
            draws_to_default.append((seq, val[0], val[1], cur_vp,
                                     unit_tex2d.get(0), unit_tex2d.get(1)))

print('  画到默认帧缓冲(fb=0)的 draw 共 %d 次' % len(draws_to_default))
print()
print('  seq       prog   count  viewport        tex(unit0) tex(unit1)')
for row in draws_to_default[-30:]:
    print('  %-9d 0x%-4x %-6d %-15s %-10s %s'
          % (row[0], row[1], row[2], str(row[3]), str(row[4]), str(row[5])))

print()
print('== 聚合：上屏 draw 的 (prog, count, viewport) ==')
agg = collections.Counter((r[1], r[2], r[3]) for r in draws_to_default)
for k, v in agg.most_common(10):
    print('  prog=0x%-3x count=%-5d viewport=%-14s x%d' % (k[0], k[1], str(k[2]), v))

print()
print('== 上屏 draw 用的纹理 ==')
tagg = collections.Counter((r[4], r[5]) for r in draws_to_default)
for k, v in tagg.most_common(10):
    print('  unit0=%-6s unit1=%-6s x%d' % (k[0], k[1], v))
