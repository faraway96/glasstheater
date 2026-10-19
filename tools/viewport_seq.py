#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""viewport_seq.py -- 看 2048 视口在一帧里出现几次，判断单通道 vs 双通道。"""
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
    elif t==12: ev.append((seq,'DRAW',(u32(p,12),u32(p,4))))
ev.sort()
print('== 事件流里 2048 视口前后发生了什么 ==')
prev=None
shown=0
for seq,kind,val in ev:
    if kind=='VP':
        if val[2]==2048 and shown<8:
            print('  [%d] VIEWPORT 2048x2048' % seq)
            shown+=1
        prev=val
    else:
        if prev and prev[2]==2048 and shown<8:
            print('        DRAW prog=0x%x cnt=%d' % val)
print()
print('== 统计 2048 视口出现次数 ==')
n2048=sum(1 for s,k,v in ev if k=='VP' and v[2]==2048)
n738=sum(1 for s,k,v in ev if k=='VP' and v[2]==738)
ndraw=sum(1 for s,k,v in ev if k=='DRAW')
print('  viewport 2048: %d 次' % n2048)
print('  viewport 738 : %d 次' % n738)
print('  draw 总数    : %d' % ndraw)
print()
print('== 相邻两个 2048 视口之间有多少 draw ==')
runs=[]; cur=0; inrun=False
for seq,kind,val in ev:
    if kind=='VP':
        if val[2]==2048:
            if inrun: runs.append(cur)
            cur=0; inrun=True
        else:
            if inrun: runs.append(cur); inrun=False
    elif kind=='DRAW' and inrun:
        cur+=1
if runs: print('  每段 draw 数: %s' % runs[:12])
