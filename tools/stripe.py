#!/usr/bin/env python3
"""眼镜屏条纹计数：沿水平线统计白/黑竖条纹条数与宽度 → 反推合成器采样缩放。
用法: stripe.py <raw> [y_frac]"""
import struct, sys
p=sys.argv[1]; yf=float(sys.argv[2]) if len(sys.argv)>2 else 0.5
d=open(p,'rb').read()
w,h,fmt=struct.unpack('<III',d[:12]); off=16 if len(d)-12!=w*h*4 else 12
y=int(h*yf)
def lum(x):
    i=off+y*w*4+x*4
    return (d[i]+d[i+1]+d[i+2])/3.0
for eye,(x0,x1) in (("左眼",(0,w//2)),("右眼",(w//2,w))):
    lums=[lum(x) for x in range(x0,x1)]
    # 阈值分类（白>170，黑<85），忽略中间与红条
    cls=[]
    for L in lums:
        if L>170: cls.append('W')
        elif L<85: cls.append('B')
        else: cls.append('?')
    # 游程
    runs=[]; cur=cls[0]; n=1
    for c in cls[1:]:
        if c==cur: n+=1
        else: runs.append((cur,n)); cur=c; n=1
    runs.append((cur,n))
    # 只统计足够宽的有效条纹
    eff=[(c,n) for c,n in runs if c in 'WB' and n>20]
    widths=[n for c,n in eff]
    print("%s %s: 有效条纹 %d 条  宽度=%s  首尾=%s" % (
        p.split('/')[-1], eye, len(eff),
        ",".join(str(x) for x in widths[:12]),
        "".join(c for c,_ in eff[:12])))
