#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""verify_botheyes.py -- 用 2178 个真实顶点（左眼+右眼）分别闭合 getUV 的 flag 分支。

新抓包 .shots/grid2.bin 揭示的事实：
  VBO = 2178 顶点 = 2 x 33 x 33，左右眼各一份
    顶点 0..1088     posx in [-1, 0]   左眼
    顶点 1089..2177  posx in [ 0, 1]   右眼
  glViewport = 2048 x 2048 每眼  （另有 738x369 是手机预览）

而且两眼是镜像：
    posx=0 处  左眼 G=+1.7510   右眼 G=-1.7455   （幅值同、符号反）
这正是 getUV 的 flag 分支（cA/cB/s10 左右眼不同）。
"""
import struct, sys
REC=64
P4=0.066; B=0.032; P34=0.0594
COEF=[0.9857,0.3807,-0.5079,0.5304]
DISP=[-0.003,-0.0079,0.0056,0.0078]
COLS=32; ROWS=32

# flag=true(右眼) / false(左眼) 的两套常数（setDistortion + updateConstParams）
EYE = {
  'L': dict(s10=0.0267, cA=-4.125e-5, cB= 2.475e-4),
  'R': dict(s10=0.0327, cA= 4.125e-5, cB=-2.0625e-4),
}

def poly(r): return COEF[0]+COEF[1]*r+COEF[2]*r*r+COEF[3]*r**3
def disp(r,ch):
    if ch=='R': return (1.0+DISP[0])+DISP[1]*r
    if ch=='B': return (1.0+DISP[2])+DISP[3]*r
    return 1.0
BASE=poly(1.0)

def getuv(col,row,eye,ch='G'):
    e=EYE[eye]
    cu=col/float(COLS); cy=row/float(ROWS)
    su=(e['s10']+e['cA'])-P34*cu
    sv=(e['cB']-P4*0.5)-P4*cy
    r=(su*su+sv*sv)/(B*B)
    k=poly(r)*disp(r,ch)/(B*BASE)
    return -su*k, -sv*k

def load(path):
    d=open(path,'rb').read()
    out=[]
    for i in range(len(d)//REC):
        r=d[i*REC:(i+1)*REC]
        if struct.unpack_from('<I',r,0)[0]!=14: continue
        p=r[8:]
        out.append(dict(posx=struct.unpack_from('<f',p,16)[0],
                        posy=struct.unpack_from('<f',p,20)[0],
                        gx=struct.unpack_from('<f',p,24)[0],
                        gy=struct.unpack_from('<f',p,28)[0],
                        bx=struct.unpack_from('<f',p,36)[0],
                        by=struct.unpack_from('<f',p,40)[0],
                        rx=struct.unpack_from('<f',p,44)[0],
                        ry=struct.unpack_from('<f',p,48)[0]))
    return out

def main():
    path=sys.argv[1] if len(sys.argv)>1 else '.shots/grid2.bin'
    g=load(path)
    print('顶点总数 %d' % len(g))
    L=g[:1089]; R=g[1089:2178]
    print('左眼 %d 顶点 posx %.4f..%.4f' % (len(L),min(x['posx'] for x in L),max(x['posx'] for x in L)))
    print('右眼 %d 顶点 posx %.4f..%.4f' % (len(R),min(x['posx'] for x in R),max(x['posx'] for x in R)))
    print()
    for name,arr in (('左眼 L',L),('右眼 R',R)):
        for eye in ('L','R'):
            worst=0.0; at=None
            for x in arr:
                col=round((x['posx']-(0.0 if eye=='L' else 0.0))*COLS)
                col=round(x['posx']*COLS) if False else None
                # 用 posy 定 row；col 由 posx 反推（每眼 posx 跨度 1.0）
                col_f=(x['posx']+1.0)*COLS if name.startswith('左') else x['posx']*COLS
                col_i=int(round(col_f))
                row_i=int(round((x['posy']+1.0)/2.0*ROWS))
                e=max(abs(getuv(col_i,row_i,eye,'G')[0]-x['gx']),
                      abs(getuv(col_i,row_i,eye,'G')[1]-x['gy']))
                if e>worst: worst,at=e,x
            print('  %s 用 flag=%s : max|err|=%.4e  @pos=(%+.4f,%+.4f)' % (name,eye,worst,at['posx'],at['posy']))

main()
