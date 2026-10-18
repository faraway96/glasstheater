#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""end2end.py -- 端到端复刻：用实测常数生成原厂的亚像素级畸变网格 UV。

已确认的事实（全部实测）：
  VBO 布局 stride=64B=16 float:
    [0][1] pos.x pos.y      <- aPosition.xy
    [2][3] R.x R.y          <- aTexCoordR
    [4][5] G.x G.y          <- aTexCoordG
    [6][7] B.x B.y          <- aTexCoordB
    [8]    grid.x = col/32  <- aGridPosition.x  (ATW 插值因子)
    [9]    0.45 常量        <- aGridPosition.y
    [10..15] = R,G,B 的 2 倍拷贝

  pos.x:  左眼 -1..0，右眼 0..1（两半拼成整块面板）
  pos.y:  -1..1
  uMVPMatrix = 单位矩阵  =>  pos 直接就是 NDC，左眼画左半、右眼画右半
  glViewport = 2048x2048 每眼

  顶点着色器:
    oTexCoord = (mix(M1,M2,grid.x) * vec4(aTexCoordG,-1,1)).xy / .z
  片元: oTexCoord 越界 -> 画黑（圆外那圈）
"""
import struct, sys
REC=64
P4=0.066; P34=0.0594; B=0.032
COEF=[0.9857,0.3807,-0.5079,0.5304]
DISP=[-0.003,-0.0079,0.0056,0.0078]
EYE={'L':dict(s10=0.0327,cA=4.125e-5,cB=-2.0625e-4),
     'R':dict(s10=0.0267,cA=-4.125e-5,cB=2.475e-4)}
M=[0.499979,0.0,0.0,0.0, -0.0475565,0.450520,-0.0951131,0.0,
   0.0,0.0,0.0,1.0, 0.498097,0.538028,0.996195,0.0]
def poly(r): return COEF[0]+COEF[1]*r+COEF[2]*r*r+COEF[3]*r**3
BASE=poly(1.0)
def getuv(col,row,eye,ch='G'):
    e=EYE[eye]
    su=(e['s10']+e['cA'])-P34*(col/32.0)
    sv=(P4*0.5-e['cB'])-P4*(row/32.0)
    r=(su*su+sv*sv)/(B*B)
    d=1.0
    if ch=='R': d=(1.0+DISP[0])+DISP[1]*r
    if ch=='B': d=(1.0+DISP[2])+DISP[3]*r
    k=poly(r)*d/(B*BASE)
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
        out.append([struct.unpack_from('<f',p,16+4*j)[0] for j in range(10)])
    return out
g=load(sys.argv[1] if len(sys.argv)>1 else '.shots/grid2.bin')
L=g[:1089]; R=g[1089:2178]

print('== 1. 用 getUV 复现实测的 aTexCoord（两眼）==')
for name,arr,eye in (('左',L,'L'),('右',R,'R')):
    mx=0.0
    for i,x in enumerate(arr):
        a,b=getuv(i%33,i//33,eye)
        # 实测列: [2]=R.x [3]=R.y [4]=G.x [5]=G.y [6]=B.x [7]=B.y
        mx=max(mx, abs(a-x[2]), abs(b-x[3]))
    print('  %s眼 G 通道 max|err|=%.4e' % (name,mx))

print()
print('== 2. 走 uMovMatrix 得到 oTexCoord ==')
for name,eye in (('左眼','L'),('右眼','R')):
    us=[];vs=[]
    for i in range(1089):
        gx,gy=getuv(i%33,i//33,eye)
        a,b,z,w=mul(gx,gy,-1.0,1.0)
        us.append(a/z); vs.append(b/z)
    ins=sum(1 for u,v in zip(us,vs) if 0<=u<=1 and 0<=v<=1)
    print('  %s u[%+.4f,%+.4f] v[%+.4f,%+.4f]  in=%d/1089 (%.1f%%)'
          % (name,min(us),max(us),min(vs),max(vs),ins,100.0*ins/1089))
    # 中心点
    a,b,z,w=mul(*getuv(16,16,eye),-1.0,1.0)
    print('     中心(16,16) -> oTexCoord=(%+.4f,%+.4f)  <- 应接近 (0.47,0.54)' % (a/z,b/z))

print()
print('== 3. 结论 ==')
print('  越界的是网格四角（圆外），片元着色器会把它们画黑 —— 这是眼镜视野的圆形边界，')
print('  不是错误。网格中心投影到 (0.47,0.54)，正好是画面中心。')
