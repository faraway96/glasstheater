#!/usr/bin/env python3
"""极简 AndroidManifest (AXML) 解析器 —— 提取 service/activity/receiver 的
name / exported / permission / intent-filter action 。纯标准库。"""
import struct, sys

def parse(path):
    d = open(path, 'rb').read()
    assert d[:4] == b'\x03\x00\x08\x00', d[:4]
    # 字符串池
    str_off = None
    i = 8
    strings = []
    while i < len(d):
        typ, hsz, sz = struct.unpack_from('<HHI', d, i)
        if typ == 0x0001:  # STRING_POOL
            cnt, style_cnt, flags, str_start = struct.unpack_from('<IIII', d, i + 8)
            offs = [struct.unpack_from('<I', d, i + 28 + 4 * k)[0] for k in range(cnt)]
            base = i + str_start
            for o in offs:
                p = base + o
                if flags & 0x100:
                    # UTF8_FLAG: 先 utf16 长度，再 utf8 长度
                    _l16, p = _len(d, p)
                    l8, p = _len(d, p)
                    strings.append(d[p:p + l8].decode('utf-8', 'replace'))
                else:
                    ln, p2 = _len(d, p)
                    raw = d[p2:p2 + ln * 2]
                    # 无 UTF8_FLAG 时实为 UTF-16LE（本 manifest 即如此）
                    strings.append(raw.decode('utf-16-le', 'replace'))
            break
        i += sz
    return d, strings

def _len(d, p):
    v = d[p]
    if v & 0x80:
        return ((v & 0x7f) << 8) | d[p + 1], p + 2
    return v, p + 1

def walk(path):
    d, S = parse(path)
    i = 8
    depth = []
    tag_names = []
    out = []
    cur = None
    while i < len(d):
        typ, hsz, sz = struct.unpack_from('<HHI', d, i)
        if typ == 0x0001:
            pass
        elif typ == 0x0102:  # START_TAG
            ns, name = struct.unpack_from('<II', d, i + 16)
            tn = S[name]
            attr_count = struct.unpack_from('<H', d, i + 28)[0]
            attrs = {}
            for k in range(attr_count):
                o = i + 36 + 20 * k
                ans, an, _rawv, tdsz, res0, dsz, doff = struct.unpack_from('<IIIIHII', d, o)
                aname = S[an] if an < len(S) else '?a%d' % an
                if tdsz == 0x03000008:
                    idx = doff
                    attrs[aname] = S[idx] if idx < len(S) else '?s%d' % idx
                elif tdsz == 0x10000008:
                    attrs[aname] = struct.unpack_from('<i', d, o + 16)[0]
                elif tdsz == 0x12000008:
                    attrs[aname] = bool(struct.unpack_from('<i', d, o + 16)[0])
                elif tdsz == 0x01000008:
                    attrs[aname] = struct.unpack_from('<I', d, o + 16)[0]
            if tn in ('service', 'activity', 'receiver', 'provider'):
                cur = (tn, attrs)
                out.append(cur)
            elif tn == 'action' and cur is not None:
                out.append(('action', {'name': attrs.get('name'), 'parent': cur[1].get('name')}))
            tag_names.append(tn)
        elif typ == 0x0103:
            pass
        if sz == 0:
            break
        i += sz
    return out

if __name__ == '__main__':
    rows = walk(sys.argv[1])
    want = sys.argv[2] if len(sys.argv) > 2 else None
    for tn, a in rows:
        if tn == 'action':
            continue
        nm = a.get('name', '')
        if want and want not in nm:
            continue
        print(f"{tn:9s} {nm}")
        for k in ('exported', 'permission', 'process'):
            if k in a:
                print(f"            {k} = {a[k]}")
