#!/data/data/com.dsharnessmobile.shell/files/usr/bin/python
# IMU 探测 v2: hidraw SET_FEATURE 激活 + usbfs bulk EP81/82/83 并发监听 (需 root)
import os, sys, time, glob, fcntl, struct, ctypes, threading, select

HIDIOCSFEATURE = lambda n: (3 << 30) | (n << 16) | (0x48 << 8) | 0x06
HIDIOCGFEATURE = lambda n: (3 << 30) | (n << 16) | (0x48 << 8) | 0x07
USBDEVFS_CLAIMINTERFACE = 0x8004550F
USBDEVFS_BULK = 0xC0185504

class BulkReq(ctypes.Structure):
    _fields_ = [("ep", ctypes.c_uint), ("len", ctypes.c_int),
                ("timeout", ctypes.c_int), ("data", ctypes.c_void_p)]

def find_dev():
    for d in glob.glob('/sys/class/hidraw/hidraw*'):
        try:
            uev = open(d + '/device/uevent').read()
        except Exception:
            continue
        if '12D1' in uev.upper() and '107E' in uev.upper():
            return '/dev/' + os.path.basename(d)
    return None

def find_usbnode():
    # 找 12d1:107E 的 /dev/bus/usb 节点
    for b in glob.glob('/sys/bus/usb/devices/*'):
        bn = os.path.basename(b)
        if ':' in bn:
            continue
        try:
            vid = open(b + '/idVendor').read().strip().lower()
            pid = open(b + '/idProduct').read().strip().lower()
        except Exception:
            continue
        if vid == '12d1' and pid == '107e':
            return '/dev/bus/usb/' + bn
    return None

stop_flag = False
def bulk_reader(fd, ep, tag):
    buf = ctypes.create_string_buffer(512)
    while not stop_flag:
        req = BulkReq(ep, 512, 300, ctypes.cast(buf, ctypes.c_void_p).value)
        try:
            r = fcntl.ioctl(fd, USBDEVFS_BULK, req)
        except OSError:
            time.sleep(0.05)
            continue
        n = req.len
        if n > 0:
            data = bytes(buf.raw[:n])
            print('[%s] %dB: %s' % (tag, n, data.hex()))
            sys.stdout.flush()

def main():
    print('== hidraw ==')
    hid = find_dev()
    print('hidraw:', hid)
    print('usb node:', find_usbnode())
    if not hid:
        print('眼镜未连接'); return 1
    hfd = os.open(hid, os.O_RDWR | os.O_NONBLOCK)
    # GET 基础信息
    for name, ln in [('vendor', 4), ('version', 62), ('optical', 48), ('offset', 16), ('halliday', 80)]:
        buf = bytearray(ln)
        try:
            r = fcntl.ioctl(hfd, HIDIOCGFEATURE(ln), bytes(buf))
            print('GET %s:' % name, bytes(buf).hex())
        except OSError as e:
            print('GET %s: 失败 errno=%d' % (name, e.errno))
    sys.stdout.flush()

    un = find_usbnode()
    ufd = -1
    if un:
        ufd = os.open(un, os.O_RDWR)
        for iface in (0, 1, 2):
            try:
                fcntl.ioctl(ufd, USBDEVFS_CLAIMINTERFACE, ctypes.c_int(iface))
                print('claim 接口%d OK' % iface)
            except OSError as e:
                print('claim 接口%d 失败 errno=%d' % (iface, e.errno))
        sys.stdout.flush()
        for ep, tag in ((0x81, 'EP81'), (0x82, 'EP82'), (0x83, 'EP83')):
            threading.Thread(target=bulk_reader, args=(ufd, ep, tag), daemon=True).start()

    def setfeat(buf, tag):
        try:
            r = fcntl.ioctl(hfd, HIDIOCSFEATURE(len(buf)), bytes(buf))
            print('SET %s OK r=%d' % (tag, r))
        except OSError as e:
            print('SET %s 失败 errno=%d' % (tag, e.errno))
        sys.stdout.flush()

    print('\n== 基线 3s =='); sys.stdout.flush()
    time.sleep(3)
    print('\n== PC 模式 0x04{04 02 0E 01} =='); setfeat(bytes([0x04, 0x02, 0x0E, 0x01]), 'PC')
    time.sleep(5)
    for t in (0x02, 0x04, 0x06, 0x08, 0x0A, 0x0C, 0x0E, 0x22, 0x24, 0x26):
        print('\n== 0x05 type=0x%02x ==' % t); sys.stdout.flush()
        setfeat(bytes([0x05, t, 0, 0, 0]), 'mobile%02x' % t)
        time.sleep(3)
    stop_flag = True
    time.sleep(0.5)
    print('\n== 探测结束 ==')
    return 0

sys.exit(main())
