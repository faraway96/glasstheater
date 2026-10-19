#!/usr/bin/env python3
"""按厂商协议激活眼镜 HID，然后尝试读取 48 字节光学标定。
协议（来自 libWalleDev.so WalleCommon::ioActiveDev @0xeecc）：
  SET_FEATURE(0xC0054806, size=5): buf[0]=5(报告id), buf[1..4]=DEVICE_TYPE&0x7E
  GET_FEATURE(0xC0104807, size=16) → HelmetOffsetInfo
  GET_FEATURE(0xC0304807, size=48) → GlassOpticalInfo
用法: hvactivate.py <hidraw> [type]"""
import sys, os, fcntl, ctypes, struct
dev=sys.argv[1]; dtype=int(sys.argv[2],0) if len(sys.argv)>2 else 1
def IOC(t,nr,n): return (0xC0000000|(n<<16)|(ord(t)<<8)|nr)
SET= lambda n: IOC('H',0x06,n)
GET= lambda n: IOC('H',0x07,n)
fd=os.open(dev, os.O_RDWR)
def getf(rid,size):
    b=ctypes.create_string_buffer(size); ctypes.memset(b,0,size); b[0]=bytes([rid])
    try:
        fcntl.ioctl(fd, GET(size), b, True)
        d=b.raw[:size]; fl=struct.unpack('<%df'%(size//4), d)
        return True, d, fl
    except OSError as e:
        return False, str(e), None
def setf(rid, payload, size):
    b=ctypes.create_string_buffer(size); ctypes.memset(b,0,size); b[0]=bytes([rid])
    for i,v in enumerate(payload[:size-1]): b[1+i]=bytes([v])
    try:
        fcntl.ioctl(fd, SET(size), b, True); return True, b.raw[:size].hex()
    except OSError as e:
        return False, str(e)
print("设备 %s  尝试 DEVICE_TYPE=%d (payload=%d)"%(dev,dtype,dtype & 0x7E))
# 读前状态
ok,d,fl = getf(9,48); print("  激活前 GET id=9 size=48 →", "OK "+d.hex() if ok else "ERR "+str(d))
ok,d,fl = getf(9,16); print("  激活前 GET id=9 size=16 →", "OK "+d.hex() if ok else "ERR "+str(d))
# 激活
for size in (5,):
    ok,msg = setf(5, [dtype & 0x7E,0,0,0], size)
    print("  SET_FEATURE id=5 size=%d payload=%d → %s"%(size, dtype&0x7E, "OK" if ok else "ERR "+msg))
for extra in ([1,0,0,0],[2,0,0,0],[0x7e,0,0,0]):
    ok,msg = setf(5, extra, 5); print("  SET_FEATURE id=5 payload=%s → %s"%(extra[0], "OK" if ok else "ERR "+msg))
# 激活后重读
ok,d,fl = getf(9,48); print("  激活后 GET id=9 size=48 →", ("OK "+d.hex()+"  f32="+str(fl)) if ok else "ERR "+str(d))
ok,d,fl = getf(9,16); print("  激活后 GET id=9 size=16 →", "OK "+d.hex() if ok else "ERR "+str(d))
for size in (48,):
    for rid in range(0,32):
        ok,d,fl = getf(rid,size)
        if ok: print("  ★ 激活后新发现: rid=%d size=%d → %s f32=%s"%(rid,size,d.hex(),fl))
os.close(fd)
