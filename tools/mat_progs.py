#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""mat_progs.py -- 列出抓包里所有 MAT4，按 program 分组，看哪个能把 +-3.4 映到 [0,1]。

之前的错误：默认所有矩阵都属于同一个 program。实际抓包里有多个 program，
畸变用的那套矩阵未必是我取的那个。判据：哪个矩阵能把 getUV 的输出
(实测 -3.38..+3.28) 映射到 [0,1]。
"""
import struct, sys, collections
REC=64
SEG2=0xA5A5
def u32(b,o): return struct.unpack_from('<I',b,o)[0]
def f32(b,o): return struct.unpack_from('<f',b,o)[0]
path = sys.argv[1] if len(sys.argv)>1 else '.shots/grid_full.bin'
d=open(path,'rb').read()
recs=[]
for i in range(len(d)//REC):
    r=d[i*REC:(i+1)*REC]; recs.append((u32(r,0),u32(r,4),r[8:]))
print('总记录 %d' % len(recs))
mats=[]
for t,seq,p in recs:
    if t==6:
        loc=u32(p,0); cnt=u32(p,4); flag=u32(p,8); prog=u32(p,12)
        nf = 10 if prog else 11
        fbase = 16 if prog else 12
        v=[f32(p,fbase+4*i) for i in range(nf)]
        if flag==SEG2:
            if mats and mats[-1]['loc']==loc and mats[-1]['prog']==prog:
                mats[-1]['v'] += [f32(p,fbase+4*i) for i in range(6 if prog else 5)]
                mats[-1]['done']=True
            continue
        mats.append(dict(seq=seq,loc=loc,prog=prog,count=cnt,v=v,done=False,flag=flag))
print('MAT4 条数 %d，完整 %d' % (len(mats), sum(1 for m in mats if m['done'])))
byprog=collections.defaultdict(list)
for m in mats: byprog[m['prog']].append(m)
print('涉及 program: %s' % sorted(byprog.keys()))
for prog in sorted(byprog):
    ms=byprog[prog]
    print()
    print('=== program 0x%x : %d 条 ===' % (prog, len(ms)))
    for m in ms:
        tag='loc=%d cnt=%d %s' % (m['loc'],m['count'],'OK' if m['done'] else 'INCOMPLETE')
        print('  %-28s v=%s' % (tag, ' '.join('%+.5f'%x for x in m['v'][:16])))
