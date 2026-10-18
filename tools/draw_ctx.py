#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""draw_ctx.py -- 把 draw / viewport / useprogram 按时间顺序配对，找出畸变 pass 的真实靶子。"""
import struct, sys
REC=64
def u32(b,o): return struct.unpack_from('<I',b,o)[0]
path=sys.argv[1] if len(sys.argv)>1 else '.shots/grid2.bin'
d=open(path,'rb').read()
ev=[]
for i in range(len(d)//REC):
    r=d[i*REC:(i+1)*REC]
    t=u32(r,0); seq=u32(r,4); p=r[8:]
    if t==15: ev.append((seq,'VP',(u32(p,0),u32(p,4),u32(p,8),u32(p,12))))
    elif t==12:
        ev.append((seq,'DRAW',dict(mode=u32(p,0),cnt=u32(p,4),itype=u32(p,8),
                                   prog=u32(p,12),en=u32(p,16),
                                   size=[p[20+j] for j in range(5)],
                                   stride=[u32(p,36+4*j) if False else r[8+36+j] for j in range(0)])))
ev.sort()
print('事件总数 %d' % len(ev))
cur=None
shown=0
for seq,kind,val in ev:
    if kind=='VP':
        cur=val
    elif kind=='DRAW':
        if shown<40:
            print('  seq=%-6d prog=0x%-3x cnt=%-5d viewport=%s' % (seq,val['prog'],val['cnt'],cur))
            shown+=1
print()
print('== 统计：每个 program 出现时最近的 viewport ==')
import collections
cur=None; agg=collections.defaultdict(collections.Counter)
for seq,kind,val in ev:
    if kind=='VP': cur=val
    elif kind=='DRAW': agg[val['prog']][cur]+=1
for prog in sorted(agg):
    print('  prog=0x%-3x : %s' % (prog, dict(agg[prog])))
