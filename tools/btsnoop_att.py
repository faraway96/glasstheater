#!/usr/bin/env python3
"""从 btsnoop_hci.log 抽 ATT Handle Value Notification(0x1B)。
格式: btsnoop 头 16B; 每记录 24B 头(orig_len,inc_len,flags,drops,ts) + body。
Android btsnoop body 首字节 = H4 类型(0x02=ACL), 其后 ACL 头 4B(handle+dlen), 再 L2CAP(4B: len+cid), 再 ATT。
用法: python3 btsnoop_att.py <log> [handle_hex]
"""
import struct, sys, collections

path = sys.argv[1]
want = int(sys.argv[2], 16) if len(sys.argv) > 2 else None
d = open(path, 'rb').read()
assert d[:7] == b'btsnoop', d[:8]
print(f"# size={len(d)} datalink={struct.unpack('>I', d[12:16])[0]}")

off, pkts = 16, []
while off + 24 <= len(d):
    ol, il, fl, dr, ts = struct.unpack('>IIIIq', d[off:off+24]); off += 24
    pkts.append((fl, ts, d[off:off+il])); off += il
print(f"# packets={len(pkts)}")

att, frames, l2cids = collections.Counter(), [], collections.Counter()
for fl, ts, b in pkts:
    if len(b) < 1 or b[0] != 0x02:      # 只看 H4 ACL
        continue
    if len(b) < 5:
        continue
    acl = b[1:]
    dlen = struct.unpack('<H', acl[2:4])[0]
    l2 = acl[4:4+dlen]
    if len(l2) < 4:
        continue
    l2len, cid = struct.unpack('<HH', l2[0:4])
    l2cids[cid] += 1
    if cid != 0x0004:                    # ATT
        continue
    a = l2[4:4+l2len]
    if not a:
        continue
    att[a[0]] += 1
    if a[0] == 0x1B and len(a) >= 3:     # Handle Value Notification
        vh = struct.unpack('<H', a[1:3])[0]
        if want is None or vh == want:
            frames.append((ts, fl & 1, vh, a[3:]))

print(f"# L2CAP CIDs: { {hex(k): v for k, v in l2cids.most_common(6)} }")
print("# ATT opcodes:")
for op, n in att.most_common():
    print(f"#   0x{op:02x} : {n}")
print(f"# notifications: {len(frames)}")
if frames:
    print("# handles:", dict(collections.Counter(h for _, _, h, _ in frames)))
    print("# payload lens:", dict(collections.Counter(len(v) for _, _, _, v in frames)))
    print("# first 10:")
    for ts, dirn, h, v in frames[:10]:
        print(f"{ts}  0x{h:04x}  {v.hex()}")
    out = path + '.frames.bin'
    with open(out, 'wb') as f:
        for _, _, _, v in frames:
            f.write(bytes([len(v)]) + v)
    print(f"# dumped -> {out}")
