#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""fit_eyeB.py -- 对左右眼各 1089 顶点，穷举 (s10,cA,cB,B,符号) 找出正确组合。

公式（与已闭合的 verify_getuv_physical.py 一致）：
    su = (s10 + cA) - P34*cu
    sv = (P4/2 - cB) - P4*cy        <= 注意是 -cB，之前一度写成 +cB 导致全错
    r  = (su^2 + sv^2) / B^2
    k  = poly(r) / (B * poly(1))
    out = -(su, sv) * k

待定：s10 / cA / cB 每只眼不同（setDistortion 与 updateConstParams 的 flag 分支）。
"""
import struct, sys
REC=64
P4=0.066; P34=0.0594
COEF=[0.9857,0.3807,-0.5079,0.5304]
def poly(r): return COEF[0]+COEF[1]*r+COEF[2]*r*r+COEF[3]*r**3
BASE=poly(1.0)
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

def err(arr, s10, cA, cB, B, sgn):
    worst=0.0; at=0
    for i,x in enumerate(arr):
        cu=(i%33)/32.0; cy=(i//33)/32.0
        su=(s10+cA)-P34*cu
        sv=(P4*0.5-cB)-P4*cy
        r=(su*su+sv*sv)/(B*B)
        k=poly(r)/(B*BASE)
        d=max(abs(sgn*su*k-x['gx']), abs(sgn*sv*k-x['gy']))
        if d>worst: worst,at=d,i
    return worst, at

S10=(0.0267,0.0327); CA=(-4.125e-5,4.125e-5); CB=(-2.0625e-4,2.475e-4)
BOPT=(0.032,-0.032); SGN=(1.0,-1.0)
for name,arr in (('左眼 L',L),('右眼 R',R)):
    best=None
    for s10 in S10:
      for cA in CA:
        for cB in CB:
          for B in BOPT:
            for sgn in SGN:
              e,at=err(arr,s10,cA,cB,B,sgn)
              if best is None or e<best[0]: best=(e,s10,cA,cB,B,sgn,at)
    e,s10,cA,cB,B,sgn,at=best
    print('%s 最优: err=%.4e  s10=%.4f cA=%+.3e cB=%+.3e B=%+.4f sgn=%+.0f  @(col=%d,row=%d)'
          % (name,e,s10,cA,cB,B,sgn,at%33,at//33))
