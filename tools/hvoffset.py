#!/data/data/com.dsharnessmobile.shell/files/usr/bin/python3
# -*- coding: utf-8 -*-
"""读华为 VR Glass 的 HelmetOffsetInfo(16B) / GlassOpticalInfo(48B)。

依据（本仓库逆向，可复核）：
  libWalleDev.so:WalleCommon::ioGetOffsetInfo()       @0x106ac
      buf[0]=9; ioctl(mHid, 0xc0104807, buf); memcpy_s(this+0xe8, 16, buf, 16)
  libWalleDev.so:WalleCommon::ioGetGlassOpticalInfo() @0x1055c
      buf[0]=9; ioctl(mHid, 0xc0304807, buf); memcpy_s(this+0xb8, 48, buf, 48)
  命令字 == 标准 HID feature report: _IOWR('H',7,len) == HIDIOCGFEATURE(len)
      len=16 -> 0xC0104807      len=48 -> 0xC0304807
  → 直接对 /dev/hidrawN 发 HIDIOCGFEATURE 即可拿到同样字节。

用法(root): python3 hvoffset.py [hidrawN ...]
"""
import ctypes, fcntl, os, struct, sys, glob

HIDIOCGFEATURE = lambda n: (3 << 30) | (n << 16) | (0x48 << 8) | 0x07


def f32(b, off):
    return struct.unpack_from('<f', b, off)[0]


def dump(tag, b):
    print("    %-20s[%d]: %s" % (tag, len(b), ' '.join('%02x' % x for x in b)))
    if len(b) % 4 == 0:
        vals = ' '.join('[%d]=%.6f' % (i // 4, f32(b, i)) for i in range(0, len(b), 4))
        print("    %-20s  f32: %s" % ("", vals))


def get_feature(fd, report_id, length):
    """返回 (payload_without_report_id, err)"""
    total = length + 1
    buf = ctypes.create_string_buffer(total)
    buf[0] = bytes([report_id])
    try:
        r = fcntl.ioctl(fd, HIDIOCGFEATURE(total), buf, True)
    except OSError as e:
        return None, e.errno
    return buf.raw[1:1 + length], 0


def main():
    devs = sys.argv[1:]
    if not devs:
        devs = sorted(glob.glob('/dev/hidraw*'),
                      key=lambda p: int(''.join(c for c in os.path.basename(p) if c.isdigit()) or 0))
    print("=== 候选设备 %d 个 ===" % len(devs))
    for d in devs:
        print("   %s" % d)
    print()

    for path in devs:
        name = os.path.basename(path)
        print("--- %s" % path)
        uev = '/sys/class/hidraw/%s/device/uevent' % name
        try:
            with open(uev) as f:
                for line in f:
                    if line.startswith(('HID_NAME', 'HID_ID')):
                        print("    %s" % line.strip())
        except OSError as e:
            print("    (uevent 读不到: %s)" % e)

        try:
            fd = os.open(path, os.O_RDWR | os.O_NONBLOCK)
        except OSError:
            try:
                fd = os.open(path, os.O_RDONLY | os.O_NONBLOCK)
            except OSError as e:
                print("    open 失败: %s\n" % e)
                continue

        plan = [(9, 16, 'HelmetOffsetInfo  0xC0104807'),
                (9, 48, 'GlassOpticalInfo  0xC0304807'),
                (9, 62, 'VersionInfo       0xC03E4807'),
                (9, 5,  'Feature5          0xC0054806?')]
        for rid, ln, label in plan:
            payload, err = get_feature(fd, rid, ln)
            if err:
                print("    id=%d len=%-2d %-28s -> errno %d (%s)"
                      % (rid, ln, label, err, os.strerror(err)))
            else:
                print("    id=%d len=%-2d %-28s -> OK" % (rid, ln, label))
                dump(label.split()[0], payload)

        # 再扫一遍 report id，排除 id 差异
        print("    --- report id 扫描 (len=16) ---")
        for rid in range(0, 6):
            payload, err = get_feature(fd, rid, 16)
            if err:
                print("      id=%d -> errno %d (%s)" % (rid, err, os.strerror(err)))
            else:
                dump("id=%d" % rid, payload)
        os.close(fd)
        print()


main()
