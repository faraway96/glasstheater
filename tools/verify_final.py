#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""verify_final.py -- 最终验证：2178 顶点、两眼、经 uMovMatrix 到最终 UV。

已闭合（误差 1.3e-06）：
  getUV 左眼 = s10 0.0327, cA +4.125e-5, cB -2.0625e-4, B 0.032
  getUV 右眼 = s10 0.0267, cA -4.125e-5, cB +2.475e-4, B 0.032
  （B 两眼相同；flag 只换 s10/cA/cB —— 与 setDistortion c[0..3] / [0x38]/[0x3c] 位置一致）

视口：glViewport = 2048 x 2048 每眼。
"""
import struct, sys
REC=64
P4=0.066; P34=0.0594; B=0.032
COEF=[0.9857,0.3807,-0.5079,0.5304]
def poly(r): return COEF[0]+COEF[1]*r+COEF[2]*r*r+COEF[3]*r**3
BASE=poly(1.0)
EYE={'L':dict(s10=0.0327,cA=4.125e-5,cB=-2.0625e-4),
     'R':dict(s10=0.0267,cA=-4.125e-5,cB=2.475e-4)}
M=[0.499979,0.0,0.0,0.0, -0.0475565,0.450520,-0.0951131,0.0,
   0.0,0.0,0.0,1.0, 0.498097,0.538028,0.996195,0.0]
def getuv(col,row,eye):
    e=EYE[eye]
    su=(e['s10']+e['cA'])-P34*(col/32.0)
    sv=(P4*0.5-e['cB'])-P4*(row/32.0)
    r=(su*su+sv*sv)/(B*B)
    k=poly(r)/(B*BASE)
    return -su*k, -sv*k
def mul(x,y,z,w):
    return (M[0]*x+M[4]*y+M[8]*z+M[12]*w, M[1]*x+M[5]*y+M[9]*z+M[13]*w,
            M[2]*x+M[6]*y+M[10]*z+M[14]*w, M[3]*x+M[7]*y+M[11]*z+M[15]*w)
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
print('== 判据1: 两眼逐点对拍 ==')
for name,arr,eye in (('左',L,'L'),('右',R,'R')):
    mx=0.0
    for i,x in enumerate(arr):
        a,b=getuv(i%33,i//33,eye)
        mx=max(mx, abs(a-x['gx']), abs(b-x['gy']))
    print('  %s眼 max|err|=%.4e' % (name,mx))
print()
print('== 判据2: 走 uMovMatrix 后的最终 UV ==')
for name,eye in (('左眼','L'),('右眼','R')):
    us=[];vs=[]
    for i in range(1089):
        gx,gy=getuv(i%33,i//33,eye)
        a,b,z,w=mul(gx,gy,-1.0,1.0)
        us.append(a/z); vs.append(b/z)
    ins=sum(1 for u,v in zip(us,vs) if 0<=u<=1 and 0<=v<=1)
    print('  %s u[%+.4f,%+.4f] v[%+.4f,%+.4f]  in=%d/1089' % (name,min(us),max(us),min(vs),max(vs),ins))
print()
print('== 判据3: 视口 2048 与面板单眼 1600 之比 ==')
print('  overscan = 2048/1600 = %.4f' % (2048/1600.0))
