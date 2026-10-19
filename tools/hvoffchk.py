#!/data/data/com.dsharnessmobile.shell/files/usr/bin/python3
# -*- coding: utf-8 -*-
"""确认：读 HelmetOffsetInfo 是否需要先 SET_FEATURE 激活；以及能否读更多。

libWalleDev 只做了 ioctl(GET) 一件事，没有前置 SET —— 但那是 /dev/hwvr1
（hwvr 驱动）。我们走的是 /dev/hidraw*（usbhid 驱动），语义可能不同。
"""
import ctypes, fcntl, os, struct, sys

HIDIOCGFEATURE = lambda n: (3 << 30) | (n << 16) | (0x48 << 8) | 0x07
HIDIOCSFEATURE = lambda n: (3 << 30) | (n << 16) | (0x48 << 8) | 0x06


def get(fd, rid, size):
    buf = ctypes.create_string_buffer(size)
    buf[0] = bytes([rid])
    try:
        r = fcntl.ioctl(fd, HIDIOCGFEATURE(size), buf, True)
        return buf.raw[:r], r
    except OSError as e:
        return None, -e.errno


def setf(fd, payload):
    size = len(payload)
    buf = ctypes.create_string_buffer(size)
    buf[0:size] = payload
    try:
        return fcntl.ioctl(fd, HIDIOCSFEATURE(size), buf, True)
    except OSError as e:
        return -e.errno


def main():
    path = sys.argv[1] if len(sys.argv) > 1 else '/dev/hidraw1'
    fd = os.open(path, os.O_RDWR | os.O_NONBLOCK)
    print('=== %s ===' % path)

    print('[1] 不激活，直接 GET id=9 size=16 (libWalleDev 的原始做法)')
    b, r = get(fd, 9, 16)
    print('    -> %s' % ('OK  ' + ' '.join('%02x' % x for x in b) if r > 0 else 'errno %d' % -r))

    print('[2] 先 SET_FEATURE [05 00 00 00 00]（激活），再 GET')
    print('    SET -> %s' % ('OK' if setf(fd, bytes([5, 0, 0, 0, 0])) > 0 else 'errno'))
    b, r = get(fd, 9, 16)
    print('    -> %s' % ('OK  ' + ' '.join('%02x' % x for x in b) if r > 0 else 'errno %d' % -r))
    if r > 0:
        print('    f32 = %s' % ' '.join('%.6f' % v for v in struct.unpack_from('<4f', b, 0)))

    print('[3] 再关闭 / 重开设备，看值是否持久（不需激活）')
    os.close(fd)
    fd = os.open(path, os.O_RDWR | os.O_NONBLOCK)
    b, r = get(fd, 9, 16)
    print('    -> %s' % ('OK  ' + ' '.join('%02x' % x for x in b) if r > 0 else 'errno %d' % -r))

    print('[4] 其他长度：16 是唯一合法长度？')
    for n in (8, 12, 15, 16, 17, 24, 32, 48, 64):
        b, r = get(fd, 9, n)
        print('    size=%-3d -> %s' % (n, ('OK ' + ' '.join('%02x' % x for x in (b or b'')[:20])) if r > 0 else 'errno %d' % -r))

    print('[5] 相邻 report id 9 附近 (8,10) 与更长的 16B 变体')
    for rid in (8, 10):
        b, r = get(fd, rid, 16)
        print('    id=%-2d -> %s' % (rid, ('OK  ' + ' '.join('%02x' % x for x in b)) if r > 0 else 'errno %d' % -r))

    os.close(fd)


main()
