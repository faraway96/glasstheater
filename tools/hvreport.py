#!/data/data/com.dsharnessmobile.shell/files/usr/bin/python3
# -*- coding: utf-8 -*-
"""枚举 hidraw 的报表，逐 report id 试 GET_FEATURE。

背景：hvoffset.py 用固定 id=9 全部 EPIPE(STALL)——说明 id=9 不在报表描述符里。
hidraw 的 GET_FEATURE 要求 (report_id, 长度) 与描述符一致，否则内核 STALL。
所以先解析 report_descriptor，列出合法的 feature report，再逐个读。
"""
import ctypes, fcntl, glob, os, struct, sys

HIDIOCGFEATURE = lambda n: (3 << 30) | (n << 16) | (0x48 << 8) | 0x07
HIDIOCGRDESCSIZE = 0x80044801
HIDIOCGRDESC = 0x90044802


def parse_descriptor(desc):
    """返回 [(report_id, kind, size_bytes)]，kind in ('input','output','feature')"""
    out = []
    i = 0
    g_report_id = 0
    g_size = 0        # 单条数据字节数
    g_count = 0
    g_report_size_bits = None
    while i < len(desc):
        b = desc[i]
        if b == 0xFE:                 # long item
            i += 3 + desc[i + 1]
            continue
        bSize = b & 3
        bType = (b >> 2) & 3
        bTag = (b >> 4) & 0xF
        data = desc[i + 1:i + 1 + bSize]
        i += 1 + bSize
        if bType != 0:                # global / local
            if bType == 1:            # global
                if bTag == 0:         # usage page
                    pass
                elif bTag == 7:       # report size
                    g_report_size_bits = int.from_bytes(data, 'little')
                elif bTag == 8:       # report id
                    g_report_id = int.from_bytes(data, 'little')
                elif bTag == 9:       # report count
                    g_count = int.from_bytes(data, 'little')
            continue
        # main item
        if bTag == 8:                 # input
            nbytes = (g_report_size_bits or 0) * g_count // 8
            out.append((g_report_id, 'input', max(1, nbytes)))
        elif bTag == 9:               # output
            nbytes = (g_report_size_bits or 0) * g_count // 8
            out.append((g_report_id, 'output', max(1, nbytes)))
        elif bTag == 11:              # feature
            nbytes = (g_report_size_bits or 0) * g_count // 8
            out.append((g_report_id, 'feature', max(1, nbytes)))
    return out


def get_desc(fd):
    buf = ctypes.create_string_buffer(4)
    try:
        fcntl.ioctl(fd, HIDIOCGRDESCSIZE, buf, True)
    except OSError:
        return None
    size = struct.unpack('<I', buf.raw[:4])[0]
    if size <= 0 or size > 4096:
        return None
    # HIDIOCGRDESC 的入参是 struct hidraw_report_descriptor { __u32 size; __u8 value[HID_MAX_DESCRIPTOR_SIZE]; }
    rb = ctypes.create_string_buffer(4 + 4096)
    struct.pack_into('<I', rb, 0, size)
    try:
        fcntl.ioctl(fd, HIDIOCGRDESC, rb, True)
    except OSError:
        return None
    return rb.raw[4:4 + size]


def get_feature(fd, report_id, length):
    total = length + (1 if report_id else 0)
    buf = ctypes.create_string_buffer(total)
    if report_id:
        buf[0] = bytes([report_id])
    try:
        fcntl.ioctl(fd, HIDIOCGFEATURE(total), buf, True)
    except OSError as e:
        return None, e.errno
    return buf.raw, 0


def main():
    devs = sys.argv[1:] or sorted(glob.glob('/dev/hidraw*'))
    for path in devs:
        name = os.path.basename(path)
        print('=== %s ===' % path)
        try:
            with open('/sys/class/hidraw/%s/device/uevent' % name) as f:
                for line in f:
                    if line.startswith('HID_NAME'):
                        print('    %s' % line.strip())
        except OSError:
            pass
        try:
            fd = os.open(path, os.O_RDWR | os.O_NONBLOCK)
        except OSError as e:
            print('    open 失败: %s\n' % e)
            continue

        desc = get_desc(fd)
        if not desc:
            print('    描述符读取失败\n')
            os.close(fd)
            continue
        print('    描述符 %d B: %s' % (len(desc), ' '.join('%02x' % x for x in desc)))
        reports = parse_descriptor(desc)
        feat = [r for r in reports if r[1] == 'feature']
        print('    解析出 report: %s' % reports)
        print('    feature report: %s' % feat)

        seen = set()
        for rid, kind, sz in feat:
            if (rid, sz) in seen:
                continue
            seen.add((rid, sz))
            fill = 0x00
            payload, err = get_feature(fd, rid, sz)
            if err:
                print('    id=%-2d len=%-4d -> errno %d (%s)' % (rid, sz, err, os.strerror(err)))
            else:
                show = payload[1:] if rid else payload
                print('    id=%-2d len=%-4d -> OK  %s' % (rid, sz, ' '.join('%02x' % x for x in show[:64])))
                if sz >= 16:
                    vals = []
                    for k in range(0, min(len(show), 48), 4):
                        if k + 4 <= len(show):
                            vals.append('%.6f' % struct.unpack_from('<f', show, k)[0])
                    if vals:
                        print('           f32: %s' % ' '.join(vals))

        # 兜底：把 id 0..15 全试一遍（长 128），看有没有漏的
        print('    --- 兜底扫描 id0..15 len=128 ---')
        for rid in range(0, 16):
            payload, err = get_feature(fd, rid, 128)
            if err == 0:
                show = payload[1:] if rid else payload
                print('      id=%-2d -> OK  %s' % (rid, ' '.join('%02x' % x for x in show[:48])))
            elif err != 32:
                print('      id=%-2d -> errno %d %s' % (rid, err, os.strerror(err)))
        os.close(fd)
        print()


main()
