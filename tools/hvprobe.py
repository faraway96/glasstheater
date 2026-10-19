#!/usr/bin/env python3
"""HID feature report 系统探测（python3+ctypes，需 su）。
用法: hvprobe.py <hidraw路径> <report_id> <size>   → 打印 hex + float 解释
"""
import sys, os, fcntl, ctypes, struct
dev=sys.argv[1]; rid=int(sys.argv[2],0); size=int(sys.argv[3],0)
HIDIOCGFEATURE=lambda n: (0xC0000000 | (n<<16) | (ord('H')<<8) | 0x07)
fd=os.open(dev, os.O_RDWR)
buf=ctypes.create_string_buffer(size)
ctypes.memset(buf, 0, size)
buf[0]=bytes([rid & 0xFF])
try:
    fcntl.ioctl(fd, HIDIOCGFEATURE(size), buf, True)
    data=buf.raw[:size]
    print("OK  %s id=%d size=%d"%(dev,rid,size))
    print("  hex: "+data.hex())
    nb=(len(data)//4)*4
    fl=struct.unpack('<%df'%(nb//4), data[:nb])
    print("  f32: "+" ".join("%.6g"%x for x in fl[:16]))
except OSError as e:
    print("ERR %s id=%d size=%d → %s"%(dev,rid,size,e))
finally:
    os.close(fd)
