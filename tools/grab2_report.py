#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""grab2_report.py -- 解析新抓包：视口(type=15) + 全量网格(type=14, 2178 顶点)。"""
import struct, sys, collections
REC=64
def u32(b,o): return struct.unpack_from('<I',b,o)[0]
def f32(b,o): return struct.unpack_from('<f',b,o)[0]
path=sys.argv[1] if len(sys.argv)>1 else '.shots/grid2.bin'
d=open(path,'rb').read()
recs=[]
for i in range(len(d)//REC):
    r=d[i*REC:(i+1)*REC]
    recs.append((u32(r,0),u32(r,4),r[8:]))
cnt=collections.Counter(t for t,_,_ in recs)
print('文件 %s  %d 条' % (path, len(recs)))
print('类型分布: %s' % sorted(cnt.items()))
print()
print('== glViewport 记录 (type=15) ==')
vps=[]
for t,seq,p in recs:
    if t==15:
        vps.append((u32(p,0),u32(p,4),u32(p,8),u32(p,12)))
for v in vps[:20]:
    print('  x=%-5d y=%-5d w=%-6d h=%-6d' % v)
if vps:
    ws=sorted(set(v[2] for v in vps)); hs=sorted(set(v[3] for v in vps))
    print('  w 取值: %s' % ws)
    print('  h 取值: %s' % hs)
print()
grids=[p for t,seq,p in recs if t==14]
print('== grid 顶点 (type=14): %d 条 ==' % len(grids))
if grids:
    sizes=sorted(set(u32(g,12) for g in grids))
    print('  size 取值: %s' % sizes)
    px=sorted(set(round(f32(g,16),6) for g in grids))
    py=sorted(set(round(f32(g,20),6) for g in grids))
    print('  posx 不同值 %d: %.5f..%.5f' % (len(px),px[0],px[-1]))
    print('  posy 不同值 %d: %.5f..%.5f' % (len(py),py[0],py[-1]))
    if len(px)>1:
        print('  posx 步长 %.8f -> cols=%.4f' % (px[1]-px[0], 2.0/(px[1]-px[0])))
    if len(py)>1:
        print('  posy 步长 %.8f -> rows=%.4f' % (py[1]-py[0], 2.0/(py[1]-py[0])))
    print()
    print('  抽样（前半 / 后半）:')
    n=len(grids)
    for i in (0,1,n//2-1,n//2,n//2+1,n-2,n-1):
        g=grids[i]
        print('    #%-5d pos=(%+.5f,%+.5f) G=(%+.5f,%+.5f)' % (i, f32(g,16),f32(g,20),f32(g,24),f32(g,28)))
