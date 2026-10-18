#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""tex_flow.py -- 眼睛缓冲的纹理在畸变 draw 时刻绑在哪，尺寸多大。"""
import struct, sys, collections
REC=64
def u32(b,o): return struct.unpack_from('<I',b,o)[0]
path=sys.argv[1] if len(sys.argv)>1 else '.shots/grid5.bin'
d=open(path,'rb').read()
recs=[]
for i in range(len(d)//REC):
    r=d[i*REC:(i+1)*REC]
    recs.append((u32(r,0),u32(r,4),r[8:]))
cnt=collections.Counter(t for t,_,_ in recs)
print('类型分布: %s' % sorted(cnt.items()))
print()
# 纹理 id -> 尺寸
texsize={}
for t,seq,p in recs:
    if t==16:
        texsize.setdefault((u32(p,8),u32(p,12)), []).append(u32(p,16))
print('== glTexImage2D 尺寸 ==')
for k,v in sorted(texsize.items()):
    print('  %dx%d  ifmt=0x%x  x%d' % (k[0],k[1],v[0],len(v)))
print()
ev=[]
for t,seq,p in recs:
    if t==22: ev.append((seq,'BINDTEX',(u32(p,0),u32(p,4),u32(p,8))))
    elif t==12: ev.append((seq,'DRAW',(u32(p,12),u32(p,4))))
    elif t==17: ev.append((seq,'FBO',u32(p,4)))
ev.sort()
print('== 畸变 draw (prog=0x1b) 时刻绑在 unit0 的 2D 纹理 ==')
unit0={}
hits=collections.Counter()
n=0
for seq,kind,val in ev:
    if kind=='BINDTEX':
        tg,tex,unit=val
        if tg==0xde1: unit0[unit]=tex
    elif kind=='DRAW' and val[0]==0x1b:
        hits[unit0.get(0)] += 1
        n+=1
for k,v in hits.most_common(10):
    print('  tex=%-6s 被畸变 draw 使用 %d 次' % (k,v))
print('  合计 draw %d 次' % n)
print()
print('== ActiveTexture 用到的 unit ==')
units=collections.Counter(u32(p,0) for t,seq,p in recs if t==21)
print('  %s' % dict(units))
