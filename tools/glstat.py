#!/usr/bin/env python3
"""眼镜屏 raw 帧缓冲统计：每眼纯绿占比 + 主色。用法: glstat.py <raw> [label]"""
import struct, sys, collections
p=sys.argv[1]; label=sys.argv[2] if len(sys.argv)>2 else p.split('/')[-1]
d=open(p,'rb').read()
w,h,fmt=struct.unpack('<III',d[:12]); off=16 if len(d)-12!=w*h*4 else 12
def px(x,y):
    i=off+y*w*4+x*4; return (d[i],d[i+1],d[i+2])
for eye,(x0,x1) in (("左眼",(0,w//2)),("右眼",(w//2,w))):
    g=tot=0; cnt=collections.Counter()
    for y in range(0,h,10):
        for x in range(x0,x1,10):
            r,gg,b=px(x,y); tot+=1
            if gg>200 and r<80 and b<80: g+=1
            cnt[(r//32*32,gg//32*32,b//32*32)]+=1
    top=", ".join("%s x%d"%(k,v) for k,v in cnt.most_common(3))
    print("%-26s %s: 纯绿 %5.1f%%  主色: %s"%(label,eye,100.0*g/tot,top))
