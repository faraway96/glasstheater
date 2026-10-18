#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""verify_cols64.py -- 用真实 cols=64 / rows=32 重新闭合 getUV。

实测：
    posx 步长 = 0.03125 = 2/64   =>  cols = 64
    posy 步长 = 0.06250 = 2/32   =>  rows = 32
    glBufferData size = 139392 B = 2178 顶点 x 64 B  (2178 = 2 x 33 x 33)

代码里一直写 cu = col/32，分母错了一倍。
"""
import struct
import sys

REC = 64
P4 = 0.066; B = 0.032; P34 = 0.0594; S10 = 0.0327
CA = 4.125e-5; CB = -2.0625e-4
COEF = [0.9857, 0.3807, -0.5079, 0.5304]
DISP = [-0.003, -0.0079, 0.0056, 0.0078]
COLS = 64
ROWS = 32
M = [0.499979, 0.0, 0.0, 0.0,
     -0.0475565, 0.450520, -0.0951131, 0.0,
     0.0, 0.0, 0.0, 1.0,
     0.498097, 0.538028, 0.996195, 0.0]
V = S10 + CA
W = P4 * 0.5 - CB

def poly(r):
    return COEF[0] + COEF[1]*r + COEF[2]*r*r + COEF[3]*r**3

def disp(r, ch):
    if ch == 'R': return (1.0+DISP[0]) + DISP[1]*r
    if ch == 'B': return (1.0+DISP[2]) + DISP[3]*r
    return 1.0

BASE = poly(1.0)

def getuv(col, row, ch='G'):
    cu = col / float(COLS)
    cy = row / float(ROWS)
    su = V - P34*cu
    sv = W - P4*cy
    r = (su*su + sv*sv) / (B*B)
    k = poly(r) * disp(r, ch) / (B*BASE)
    return -su*k, -sv*k

def mul(x, y, z, w):
    return (M[0]*x+M[4]*y+M[8]*z+M[12]*w,
            M[1]*x+M[5]*y+M[9]*z+M[13]*w,
            M[2]*x+M[6]*y+M[10]*z+M[14]*w,
            M[3]*x+M[7]*y+M[11]*z+M[15]*w)

def load(path):
    d = open(path,'rb').read()
    out = []
    for i in range(len(d)//REC):
        r = d[i*REC:(i+1)*REC]
        if struct.unpack_from('<I', r, 0)[0] != 14: continue
        p = r[8:]
        out.append(dict(
            posx=struct.unpack_from('<f',p,16)[0],
            posy=struct.unpack_from('<f',p,20)[0],
            gx=struct.unpack_from('<f',p,24)[0],
            gy=struct.unpack_from('<f',p,28)[0],
            bx=struct.unpack_from('<f',p,36)[0],
            by=struct.unpack_from('<f',p,40)[0],
            rx=struct.unpack_from('<f',p,44)[0],
            ry=struct.unpack_from('<f',p,48)[0]))
    return out

def main():
    path = sys.argv[1] if len(sys.argv)>1 else '.shots/grid_full.bin'
    grids = load(path)
    print('== 判据 1: getUV 用 cols=64 对拍实测 ==')
    worst = 0.0
    for ch, kx, ky in (('G','gx','gy'), ('B','bx','by'), ('R','rx','ry')):
        mx = 0.0; at = None
        for g in grids:
            col = (g['posx']+1.0)*COLS
            row = (g['posy']+1.0)/2.0*ROWS
            e = max(abs(getuv(col,row,ch)[0]-g[kx]), abs(getuv(col,row,ch)[1]-g[ky]))
            if e > mx: mx, at = e, g
        print('  [%s] max|err|=%.6e  @pos=(%+.4f,%+.4f)' % (ch, mx, at['posx'], at['posy']))
        worst = max(worst, mx)
    print('  => %s' % ('PASS (<1e-4)' if worst < 1e-4 else 'FAIL'))
    print()
    print('== 判据 2: 走完 uMovMatrix 是否落进 [0,1] ==')
    us=[];vs=[]
    for g in grids:
        col = (g['posx']+1.0)*COLS
        row = (g['posy']+1.0)/2.0*ROWS
        gx_,gy_ = getuv(col,row,'G')
        a,b,z,w = mul(gx_,gy_,-1.0,1.0)
        us.append(a/z); vs.append(b/z)
    print('  u in [%.4f, %.4f]' % (min(us),max(us)))
    print('  v in [%.4f, %.4f]' % (min(vs),max(vs)))
    ins = sum(1 for u,v in zip(us,vs) if 0<=u<=1 and 0<=v<=1)
    print('  落在 [0,1]^2: %d/%d (%.1f%%)' % (ins,len(us),100.0*ins/len(us)))

main()
