#!/usr/bin/env python3
"""穷举 HID feature report：<dev> <size> [rid_lo] [rid_hi]
打印所有成功的 report（厂商 report 常不在描述符里）。"""
import sys, os, fcntl, ctypes, struct
dev=sys.argv[1]; size=int(sys.argv[2]); lo=int(sys.argv[3]) if len(sys.argv)>3 else 0
hi=int(sys.argv[4]) if len(sys.argv)>4 else 63
HIDIOCGFEATURE=lambda n:(0xC0000000|(n<<16)|(ord('H')<<8)|0x07)
fd=os.open(dev, os.O_RDWR)
hits=[]
for rid in range(lo,hi+1):
    buf=ctypes.create_string_buffer(size)
    ctypes.memset(buf,0,size)
    buf[0]=bytes([rid])
    try:
        fcntl.ioctl(fd, HIDIOCGFEATURE(size), buf, True)
        data=buf.raw[:size]
        hits.append((rid,data))
        print("OK  %s rid=%-3d size=%d  hex=%s"%(dev,rid,size,data.hex()))
    except OSError:
        pass
os.close(fd)
if not hits: print("(无成功) %s size=%d rid=%d..%d"%(dev,size,lo,hi))
