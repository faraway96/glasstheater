#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""tex_report.py -- 眼纹理尺寸 (type=16)。"""
import struct, sys, collections
REC=64
def u32(b,o): return struct.unpack_from('<I',b,o)[0]
path=sys.argv[1] if len(sys.argv)>1 else '.shots/grid3.bin'
d=open(path,'rb').read()
recs=[]
for i in range(len(d)//REC):
    r=d[i*REC:(i+1)*REC]
    recs.append((u32(r,0),r[8:]))
cnt=collections.Counter(t for t,_ in recs)
print('类型分布: %s' % sorted(cnt.items()))
print()
print('== glTexImage2D (type=16) ==')
seen=collections.Counter()
for t,p in recs:
    if t!=16: continue
    tg=u32(p,0); lv=u32(p,4); w=u32(p,8); h=u32(p,12); ifmt=u32(p,16)
    seen[(tg,lv,w,h,ifmt)]+=1
for k,v in sorted(seen.items()):
    print('  target=0x%-5x level=%d  %dx%d  ifmt=0x%x   x%d' % (k[0],k[1],k[2],k[3],k[4],v))
print()
print('== 视口 ==')
vps=collections.Counter()
for t,p in recs:
    if t==15: vps[(u32(p,0),u32(p,4),u32(p,8),u32(p,12))]+=1
for k,v in sorted(vps.items()):
    print('  %dx%d  x%d' % (k[2],k[3],v))
