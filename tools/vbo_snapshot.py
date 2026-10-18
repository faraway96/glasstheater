#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""vbo_snapshot.py -- 对比 glBufferData 时刻(type=14) 与 glDrawElements 时刻(type=13) 的顶点数据。

type=13 记录的是绘制那一刻按 attribute 偏移取的 16 字节原始内容（4 个 float）。
若它与 type=14 的第一顶点一致，说明我们 dump 的 UV 就是真正上到 GPU 的 UV。
"""
import struct, sys
REC=64
def u32(b,o): return struct.unpack_from('<I',b,o)[0]
def f32(b,o): return struct.unpack_from('<f',b,o)[0]
path=sys.argv[1] if len(sys.argv)>1 else '.shots/grid2.bin'
d=open(path,'rb').read()
recs=[]
for i in range(len(d)//REC):
    r=d[i*REC:(i+1)*REC]
    recs.append((u32(r,0),u32(r,4),r[8:]))
print('== type=13 绘制时刻 VBO 快照 ==')
for t,seq,p in recs:
    if t!=13: continue
    v=u32(p,0); ai=u32(p,4); stride=u32(p,8); off=u32(p,12)
    base=u32(p,16); ln=u32(p,20)
    f4=[f32(p,24+4*j) for j in range(4)]
    print('  seq=%-5d vtx=%-3d attrib=%-2d stride=%-3d off=0x%-3x len=%-5d  f4=[%s]'
          % (seq,v,ai,stride,off,ln, ' '.join('%+.5f'%x for x in f4)))
print()
print('== type=14 第一个顶点 ==')
for t,seq,p in recs:
    if t!=14: continue
    print('  vtx=%d pos=(%+.5f,%+.5f) G=(%+.5f,%+.5f) grid=%+.5f B=(%+.5f,%+.5f) R=(%+.5f,%+.5f)'
          % (u32(p,0), f32(p,16),f32(p,20), f32(p,24),f32(p,28), f32(p,32),
             f32(p,36),f32(p,40), f32(p,44),f32(p,48)))
    break
