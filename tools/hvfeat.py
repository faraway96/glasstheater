#!/data/data/com.dsharnessmobile.shell/files/usr/bin/python3
# -*- coding: utf-8 -*-
"""按内核驱动的精确语义读华为 VR Glass 的 feature report。

关键：hw_hidraw_get_report() 把 **ioctl 的 size 字段当作 count** 传给
hid_hw_raw_request，并把 **buffer[0] 当作 report number**：
    len = _IOC_SIZE(cmd);
    copy_from_user(&report_number, buffer, 1);
    hid_hw_raw_request(dev, report_number, buf, count /*=len*/, FEATURE, GET_REPORT);
    len = min(ret, count); copy_to_user(buffer, buf, len);

所以调用形状必须完全一致：
    buf = bytearray(size) ; buf[0] = report_id
    ioctl(fd, HIDIOCGFEATURE(size), buf)     # size 就是命令字里的 size，不要 +1

libWalleDev.so 的实际调用（逐条反汇编确认）：
    ioGetOffsetInfo()       buf[0]=9 ; ioctl(0xc0104807)  -> size 16
    ioGetGlassOpticalInfo() buf[0]=9 ; ioctl(0xc0304807)  -> size 48
"""
import ctypes, fcntl, glob, os, struct, sys

HIDIOCGFEATURE = lambda n: (3 << 30) | (n << 16) | (0x48 << 8) | 0x07
HIDIOCSFEATURE = lambda n: (3 << 30) | (n << 16) | (0x48 << 8) | 0x06


def call(fd, cmd_fn, size, report_id, payload=None):
    """payload=None -> GET ; 否则 SET"""
    buf = ctypes.create_string_buffer(size)
    if payload is not None:
        buf[0:len(payload)] = payload[:size]
    else:
        buf[0] = bytes([report_id])
    try:
        r = fcntl.ioctl(fd, cmd_fn(size), buf, True)
        return buf.raw, r
    except OSError as e:
        return None, -e.errno


def show(tag, b):
    print('      %-22s %s' % (tag, ' '.join('%02x' % x for x in b)))
    if len(b) >= 16:
        vals = []
        for k in range(0, len(b) - 3, 4):
            vals.append('%d:%.6f' % (k // 4, struct.unpack_from('<f', b, k)[0]))
        print('      %-22s f32 %s' % ('', ' '.join(vals[:12])))


def main():
    devs = sys.argv[1:] or sorted(glob.glob('/dev/hidraw*'))
    # 每条命令字：名称, SET/GET, size
    cmds = [('OffsetInfo(16)', 'G', 16), ('GlassOptical(48)', 'G', 48),
            ('VersionInfo(62)', 'G', 62), ('HallidayVer(80)', 'G', 80),
            ('VendorInfo(4)', 'G', 4), ('Active(5)', 'S', 5)]

    for path in devs:
        name = os.path.basename(path)
        hname = ''
        try:
            with open('/sys/class/hidraw/%s/device/uevent' % name) as f:
                for line in f:
                    if line.startswith('HID_NAME'):
                        hname = line.split('=', 1)[1].strip()
        except OSError:
            pass
        print('=== %s   %s ===' % (path, hname))
        try:
            fd = os.open(path, os.O_RDWR | os.O_NONBLOCK)
        except OSError as e:
            print('    open 失败: %s\n' % e)
            continue

        # 先试激活（HIDIOCSFEATURE(5)，report 0x05 的经典激活帧）
        _, r = call(fd, HIDIOCSFEATURE, 5, 0, bytes([0x05, 0x00, 0x00, 0x00, 0x00]))
        print('    SET_FEATURE size=5 [05 00 00 00 00] -> %s' % ('OK' if r > 0 else 'errno %d %s' % (-r, os.strerror(-r))))

        for label, kind, size in cmds:
            if kind != 'G':
                continue
            hits = []
            for rid in (9, 0, 1, 2, 3, 4, 5, 6, 7, 8, 10, 11, 12, 13, 14, 15):
                b, r = call(fd, HIDIOCGFEATURE, size, rid)
                if r > 0:
                    hits.append((rid, b, r))
            if hits:
                for rid, b, r in hits:
                    print('    OK  %-18s size=%-3d id=%-2d ret=%d' % (label, size, rid, r))
                    show('id=%d' % rid, b)
            else:
                print('    --  %-18s size=%-3d 全部 report id 都 STALL/失败' % (label, size))
        os.close(fd)
        print()


main()
