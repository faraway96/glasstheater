#!/data/data/com.dsharnessmobile.shell/files/usr/bin/python3
# -*- coding: utf-8 -*-
"""确认 HelmetOffsetInfo 的字节对齐：请求不同 count，看首字节是否是 report id 前缀。

若设备回显 report id，则 count=17 时应得到 [09] + 原来的16字节；首字节不是 09，
说明设备返回的是无前缀的裸数据，16 字节就是结构体全部。
"""
import ctypes, fcntl, glob, os, struct, sys

HIDIOCGFEATURE = lambda n: (3 << 30) | (n << 16) | (0x48 << 8) | 0x07
HIDIOCSFEATURE = lambda n: (3 << 30) | (n << 16) | (0x48 << 8) | 0x06


def call(fd, fn, size, rid, payload=None):
    buf = ctypes.create_string_buffer(size)
    if payload is not None:
        buf[0:len(payload)] = payload[:size]
    else:
        buf[0] = bytes([rid])
    try:
        r = fcntl.ioctl(fd, fn(size), buf, True)
        return buf.raw[:max(r, 0)], r
    except OSError as e:
        return None, -e.errno


def main():
    for path in sys.argv[1:] or ['/dev/hidraw1']:
        print('=== %s ===' % path)
        fd = os.open(path, os.O_RDWR | os.O_NONBLOCK)
        call(fd, HIDIOCSFEATURE, 5, 0, bytes([5, 0, 0, 0, 0]))   # 激活
        for rid in (9,):
            for n in (16, 17, 18, 20):
                b, r = call(fd, HIDIOCGFEATURE, n, rid)
                if r > 0:
                    print('  id=%d count=%-3d ret=%-3d : %s' % (rid, n, r, ' '.join('%02x' % x for x in b)))
                else:
                    print('  id=%d count=%-3d -> errno %d' % (rid, n, -r))
        # 用 count=16 多读几次看稳定性
        print('  --- 重复 5 次 count=16 ---')
        for i in range(5):
            b, r = call(fd, HIDIOCGFEATURE, 16, 9)
            if r > 0:
                f = struct.unpack_from('<4f', b, 0)
                print('    %d: %s   f32=%s' % (i, ' '.join('%02x' % x for x in b),
                                               ' '.join('%.6f' % v for v in f)))
        # 试试 48 字节的 GlassOpticalInfo 用别的 report id / 先激活 PC 模式
        print('  --- GlassOpticalInfo(48) 尝试 ---')
        for payload, tag in ((bytes([4, 2, 0x0E, 0x01]), 'Hmd.dll PC模式 04{02 0E 01}'),
                             (bytes([5, 0x7E, 0, 0, 0]), 'ActiveDev 05{7E}')):
            b, r = call(fd, HIDIOCSFEATURE, len(payload), 0, payload)
            print('    SET %-28s -> %s' % (tag, 'OK' if r > 0 else 'errno %d' % (-r)))
            for rid in range(0, 16):
                b2, r2 = call(fd, HIDIOCGFEATURE, 48, rid)
                if r2 > 0:
                    print('      GET 48 id=%-2d ret=%d : %s' % (rid, r2, ' '.join('%02x' % x for x in b2[:24])))
        os.close(fd)


main()
