#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""tri_report.py -- 判定单通道 vs 双通道。"""
import struct, sys, collections
REC=64
def u32(b,o): return struct.unpack_from('<I',b,o)[0]
path=sys.argv[1] if len(sys.argv)>1 else '.shots/grid4.bin'
d=open(path,'rb').read()
recs=[]
for i in range(len(d)//REC):
    r=d[i*REC:(i+1)*REC]
    recs.append((u32(r,0),u32(r,4),r[8:]))
cnt=collections.Counter(t for t,_,_ in recs)
print('类型分布: %s' % sorted(cnt.items()))
print()
print('== 新类型说明 ==')
print('  17=BindFramebuffer 18=FboTexture(2D/Layer) 19=DrawArrays 20=TexImage3D 21=ActiveTexture')
print()
print('== glTexImage3D (type=20, 20=texture array 层数) ==')
any20=False
for t,seq,p in recs:
    if t==20:
        any20=True
        print('  target=0x%-5x level=%d %dx%dx%d ifmt=0x%x' % (u32(p,0),u32(p,4),u32(p,8),u32(p,12),u32(p,16),u32(p,20)))
if not any20: print('  (无)')
print()
print('== glFramebufferTexture* (type=18) ==')
seen=collections.Counter()
for t,seq,p in recs:
    if t==18:
        seen[(u32(p,0),u32(p,4),u32(p,8),u32(p,12),u32(p,16),u32(p,20))]+=1
for k,v in sorted(seen.items()):
    kind='LAYER' if k[0] else 'TEX2D'
    print('  %-5s target=0x%-5x att=0x%-4x tex=%d level=%d layer=%d  x%d' % (kind,k[1],k[2],k[3],k[4],k[5],v))
print()
print('== glDrawArrays (type=19) ==')
das=collections.Counter()
for t,seq,p in recs:
    if t==19: das[(u32(p,0),u32(p,4),u32(p,8),u32(p,12))]+=1
for k,v in sorted(das.items()):
    print('  mode=%-4d first=%-4d count=%-5d prog=0x%x  x%d' % (k[0],k[1],k[2],k[3],v))
print()
print('== glBindFramebuffer 序列（前 30） ==')
n=0
for t,seq,p in recs:
    if t==17:
        if n<30: print('  seq=%-6d target=0x%-5x fb=%d' % (seq,u32(p,0),u32(p,4)))
        n+=1
print('  合计 %d 次' % n)
