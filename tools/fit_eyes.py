#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""fit_eyes.py -- 分别拟合左右眼的常数，看 flag 分支到底改了什么。

数据事实（.shots/grid2.bin）：
  左眼 0..1088   posx -1..0   col=0..32
  右眼 1089..2177 posx  0..1   col=0..32
同一 (col,row) 处两眼 G 值不同：
  col=32,row=0  左 +1.7510   右 +3.3873
  col=0, row=0  左 -3.3766   右 -1.7455
说明 flag 改变的不只是平移量 s10，还有 B（归一化除数）。
"""
import struct, sys
REC=64
P4=0.066; P34=0.0594
COEF=[0.9857,0.3807,-0.5079,0.5304]
COLS=32; ROWS=32
def poly(r): return COEF[0]+COEF[1]*r+COEF[2]*r*r+COEF[3]*r**3

def load(path):
    d=open(path,'rb').read(); out=[]
    for i in range(len(d)//REC):
        r=d[i*REC:(i+1)*REC]
        if struct.unpack_from('<I',r,0)[0]!=14: continue
        p=r[8:]
        out.append(dict(posx=struct.unpack_from('<f',p,16)[0],
                        posy=struct.unpack_from('<f',p,20)[0],
                        gx=struct.unpack_from('<f',p,24)[0],
                        gy=struct.unpack_from('<f',p,28)[0]))
    return out

g=load(sys.argv[1] if len(sys.argv)>1 else '.shots/grid2.bin')
L=g[:1089]; R=g[1089:2178]

print('== 左右眼在相同 (col,row) 的对比 ==')
for col,row in ((0,0),(16,16),(32,0),(0,32),(32,32)):
    l=L[row*33+col]; r=R[row*33+col]
    print('  col=%2d row=%2d  左 G=(%+.5f,%+.5f)  右 G=(%+.5f,%+.5f)  比 %.4f'
          % (col,row,l['gx'],l['gy'],r['gx'],r['gy'], r['gx']/l['gx'] if abs(l['gx'])>1e-9 else 0))

print()
print('== 对每只眼，扫 B 与 s10，看哪组能闭合 ==')
def err_for(arr, s10, cA, cB, B, sgn=-1.0):
    worst=0.0
    for i,x in enumerate(arr):
        col=i%33; row=i//33
        cu=col/float(COLS); cy=row/float(ROWS)
        su=(s10+cA)-P34*cu
        sv=(cB-P4*0.5)-P4*cy
        r=(su*su+sv*sv)/(B*B)
        k=poly(r)/(B*poly(1.0))
        worst=max(worst, abs(sgn*su*k-x['gx']), abs(sgn*sv*k-x['gy']))
    return worst

import itertools
BEST={}
for name,arr in (('L',L),('R',R)):
    best=None
    for s10 in (0.0267,0.0274,0.0327,0.0334):
      for cA in (-4.125e-5,4.125e-5):
        for cB in (-2.0625e-4,2.475e-4,0.0):
          for Bm in (0.032,-0.032,0.016,-0.016,0.064,-0.064):
            for sgn in (1.0,-1.0):
              e=err_for(arr,s10,cA,cB,Bm,sgn)
              if best is None or e<best[0]: best=(e,s10,cA,cB,Bm,sgn)
    BEST[name]=best
    print('  %s 最优: err=%.4e  s10=%.4f cA=%+.3e cB=%+.3e B=%+.4f sgn=%+.0f' % ((name,)+best))

print()
print('== 用各自最优参数逐点复核 ==')
for name,arr in (('L',L),('R',R)):
    e,s10,cA,cB,Bm,sgn=BEST[name]
    mx=0.0; at=None
    for i,x in enumerate(arr):
        col=i%33; row=i//33
        cu=col/float(COLS); cy=row/float(ROWS)
        su=(s10+cA)-P34*cu; sv=(cB-P4*0.5)-P4*cy
        r=(su*su+sv*sv)/(Bm*Bm); k=poly(r)/(Bm*poly(1.0))
        d=max(abs(sgn*su*k-x['gx']), abs(sgn*sv*k-x['gy']))
        if d>mx: mx,at=d,(col,row)
    print('  %s max|err|=%.4e @(col=%d,row=%d)' % (name,mx,at[0],at[1]))
