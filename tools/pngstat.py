#!/usr/bin/env python3
"""PNG 解码 + 条纹统计（无 PIL 依赖）。
用法: pngstat.py <png> [y_frac] [halves]
  halves=2 时按左右两半分别统计（内嵌窗左右眼布局）"""
import struct, zlib, sys

def png_decode(path):
    d=open(path,'rb').read()
    assert d[:8]==b'\x89PNG\r\n\x1a\n', "不是 PNG"
    pos=8; idat=b''; W=H=bd=ct=None
    while pos<len(d):
        ln=struct.unpack('>I',d[pos:pos+4])[0]; typ=d[pos+4:pos+8]
        data=d[pos+8:pos+8+ln]; pos+=12+ln
        if typ==b'IHDR': W,H,bd,ct,_,_,il=struct.unpack('>IIBBBBB',data)
        elif typ==b'IDAT': idat+=data
        elif typ==b'IEND': break
    raw=zlib.decompress(idat)
    ch={0:1,2:3,3:1,4:2,6:4}[ct]
    assert bd==8, "仅支持 8bit"
    stride=W*ch; rows=[]; prev=bytearray(stride); p=0
    for y in range(H):
        f=raw[p]; p+=1
        line=bytearray(raw[p:p+stride]); p+=stride
        if f==1:
            for i in range(ch,stride): line[i]=(line[i]+line[i-ch])&255
        elif f==2:
            for i in range(stride): line[i]=(line[i]+prev[i])&255
        elif f==3:
            for i in range(stride):
                a=line[i-ch] if i>=ch else 0
                line[i]=(line[i]+((a+prev[i])>>1))&255
        elif f==4:
            for i in range(stride):
                a=line[i-ch] if i>=ch else 0
                b=prev[i]; c=prev[i-ch] if i>=ch else 0
                pp=a+b-c; pa=abs(pp-a); pb=abs(pp-b); pc=abs(pp-c)
                pr=a if (pa<=pb and pa<=pc) else (b if pb<=pc else c)
                line[i]=(line[i]+pr)&255
        rows.append(bytes(line)); prev=line
    return W,H,ch,rows

def px(rows,ch,x,y):
    r=rows[y]; i=x*ch; return (r[i],r[i+1],r[i+2])

def stripes(rows,ch,W,H,x0,x1,y):
    cls=[]
    for x in range(x0,x1):
        r,g,b=px(rows,ch,x,y); L=(r+g+b)/3.0
        cls.append('W' if L>170 else ('B' if L<85 else '?'))
    runs=[]; cur=cls[0]; n=1
    for c in cls[1:]:
        if c==cur: n+=1
        else: runs.append((cur,n)); cur=c; n=1
    runs.append((cur,n))
    eff=[(c,n) for c,n in runs if c in 'WB' and n>8]
    return eff

if __name__=='__main__':
    p=sys.argv[1]; yf=float(sys.argv[2]) if len(sys.argv)>2 else 0.5
    halves=int(sys.argv[3]) if len(sys.argv)>3 else 1
    W,H,ch,rows=png_decode(p); y=int(H*yf)
    print("%s  %dx%d ch=%d  y=%d"%(p.split('/')[-1],W,H,ch,y))
    segs=[("全幅",(0,W))]
    if halves==2: segs=[("左",(0,W//2)),("右",(W//2,W))]
    for name,(x0,x1) in segs:
        eff=stripes(rows,ch,W,H,x0,x1,y)
        print("  %s: 条纹 %2d 条  宽度=%s"%(name,len(eff),",".join(str(n) for _,n in eff[:14])))
    # 主色
    import collections
    cnt=collections.Counter()
    for yy in range(0,H,max(1,H//40)):
        for xx in range(0,W,max(1,W//80)):
            r,g,b=px(rows,ch,xx,yy); cnt[(r//32*32,g//32*32,b//32*32)]+=1
    print("  主色: "+", ".join("%s x%d"%(k,v) for k,v in cnt.most_common(4)))
