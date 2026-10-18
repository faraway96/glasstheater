#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""fbo_timeline.py -- 把 BindFBO / DrawElements / Viewport 串成时间线，定位畸变 pass 画到哪个 FBO。"""
import struct, sys, collections
REC=64
def u32(b,o): return struct.unpack_from('<I',b,o)[0]
path=sys.argv[1] if len(sys.argv)>1 else '.shots/grid4.bin'
d=open(path,'rb').read()
ev=[]
for i in range(len(d)//REC):
    r=d[i*REC:(i+1)*REC]
    t=u32(r,0); seq=u32(r,4); p=r[8:]
    if t==17: ev.append((seq,'FBO',u32(p,4)))
    elif t==15: ev.append((seq,'VP',(u32(p,8),u32(p,12))))
    elif t==12: ev.append((seq,'DRAW',(u32(p,12),u32(p,4))))
    elif t==18: ev.append((seq,'FBOTEX',(u32(p,0),u32(p,12),u32(p,20))))
ev.sort()
print('== 畸变 draw (prog=0x1b, cnt=6144) 出现时：在哪个 FBO / 哪个 viewport ==')
cur_fbo=None; cur_vp=None
hits=[]
for seq,kind,val in ev:
    if kind=='FBO': cur_fbo=val
    elif kind=='VP': cur_vp=val
    elif kind=='DRAW' and val==(0x1b,6144):
        hits.append((seq,cur_fbo,cur_vp))
for h in hits[:25]:
    print('  seq=%-6d FBO=%-3s viewport=%s' % h)
print('  合计 %d 次' % len(hits))
print()
agg=collections.Counter((h[1],h[2]) for h in hits)
print('== 聚合 (FBO, viewport) ==')
for k,v in sorted(agg.items()):
    print('  FBO=%-3s viewport=%-12s x%d' % (k[0],k[1],v))
print()
print('== 每帧里 2048 viewport 的 FBO 序列 ==')
runs=[]; cur=None; seqv=[]
for seq,kind,val in ev:
    if kind=='FBO': cur=val; seqv.append((seq,'FBO',val))
    elif kind=='VP' and val[0]==2048: seqv.append((seq,'VP2048',cur))
for s,k,v in seqv[:40]:
    print('  seq=%-6d %-8s %s' % (s,k,v))
