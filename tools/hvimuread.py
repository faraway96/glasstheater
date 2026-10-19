#!/usr/bin/env python3
"""读 HID 输入流（IMU 等）：非阻塞读 /dev/hidraw，按 report id 分类打印前几帧。
用法: hvimuread.py <hidraw> <秒数>"""
import sys, os, select, time, collections
dev=sys.argv[1]; secs=float(sys.argv[2]) if len(sys.argv)>2 else 3
fd=os.open(dev, os.O_RDONLY|os.O_NONBLOCK)
t0=time.time(); cnt=collections.Counter(); samples={}
while time.time()-t0 < secs:
    r,_,_=select.select([fd],[],[],0.3)
    if not r: continue
    try: d=os.read(fd, 256)
    except BlockingIOError: continue
    if not d: continue
    rid=d[0]; cnt[(rid,len(d))]+=1
    if (rid,len(d)) not in samples: samples[(rid,len(d))]=d
os.close(fd)
print("=== %s 输入流 %.1fs 统计 ==="%(dev,secs))
for k,v in cnt.most_common(10):
    rid,ln=k
    s=samples[k]
    print("  report id=%-3d 长度=%-4d 帧数=%-6d hex=%s"%(rid,ln,v,s[:40].hex()))
if not cnt: print("  (无数据)")
