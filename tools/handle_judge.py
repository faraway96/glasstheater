#!/usr/bin/env python3
"""手柄 BLE(ffb4a651) 真机抓帧判决：判定 [8..13] 是陀螺还是磁力计。

输入: Android btsnoop_hci.log (root 可读: /data/log/bt/btsnoop_hci.log)
用法: python3 handle_judge.py <btsnoop.log> [handle_hex=0x37]
另存: <log>.frames.bin, 每条 = 1B len + payload
"""
import struct, sys, math, statistics, collections

PATH = sys.argv[1]
HANDLE = int(sys.argv[2], 16) if len(sys.argv) > 2 else 0x37


def frames(path, handle):
    d = open(path, 'rb').read()
    off, out = 16, []
    while off + 24 <= len(d):
        ol, il, fl, dr, ts = struct.unpack('>IIIIq', d[off:off+24]); off += 24
        b = d[off:off+il]; off += il
        if len(b) < 5 or b[0] != 0x02:
            continue
        acl = b[1:]
        dlen = struct.unpack('<H', acl[2:4])[0]
        l2 = acl[4:4+dlen]
        if len(l2) < 4:
            continue
        l2len, cid = struct.unpack('<HH', l2[0:4])
        if cid != 4:
            continue
        a = l2[4:4+l2len]
        if a and a[0] == 0x1B and struct.unpack('<H', a[1:3])[0] == handle:
            out.append((ts, bytes(a[3:])))
    return out


def s16(b, i):
    return struct.unpack('<h', bytes(b[i:i+2]))[0]


def mag(v):
    return math.sqrt(sum(c*c for c in v))


def pearson(x, y):
    n = len(x); mx = sum(x)/n; my = sum(y)/n
    sx = math.sqrt(sum((a-mx)**2 for a in x))
    sy = math.sqrt(sum((b-my)**2 for b in y))
    if sx == 0 or sy == 0:
        return 0.0
    return sum((x[i]-mx)*(y[i]-my) for i in range(n))/(sx*sy)


fr = frames(PATH, HANDLE)
print(f"# 输入 {PATH}  handle=0x{HANDLE:02x}")
print(f"# 抓到 notify 帧: {len(fr)}")
if not fr:
    sys.exit(1)

tsl = [t for t, _ in fr]
span = (tsl[-1]-tsl[0])/1e6
gaps = [(tsl[i+1]-tsl[i])/1000.0 for i in range(len(tsl)-1)]
med = statistics.median(gaps)
print(f"# 时长 {span:.1f}s  中位帧距 {med:.2f}ms ({1000/med:.1f}Hz)  "
      f">100ms 断流 {len([g for g in gaps if g > 100])} 次")
print(f"# 载荷长度: {dict(collections.Counter(len(v) for _, v in fr))}")

A = [(s16(v, 2), s16(v, 4), s16(v, 6)) for _, v in fr]
B = [(s16(v, 8), s16(v, 10), s16(v, 12)) for _, v in fr]

print("\n## 通道幅值")
for nm, V in (("A=[2..7]", A), ("B=[8..13]", B)):
    m = [mag(v) for v in V]
    print(f"  {nm:9s} |v| 中位={statistics.median(m):8.1f} 均值={statistics.mean(m):8.1f} "
          f"std/均值={statistics.pstdev(m)/statistics.mean(m):.3f}")

# 角速度代理 = 归一化重力方向变化率(∝|ω|)
gdir, rate = [], []
for i, v in enumerate(A):
    n = mag(v) or 1.0
    gdir.append((v[0]/n, v[1]/n, v[2]/n))
    if i == 0:
        rate.append(0.0)
    else:
        dt = max((tsl[i]-tsl[i-1])/1e6, 1e-4)
        rate.append(math.sqrt(sum((gdir[i][k]-gdir[i-1][k])**2 for k in range(3)))/dt)

mB = [mag(v) for v in B]

print("\n## 判决 1：B 模长 vs 角速度 — 陀螺应强正相关")
print(f"  corr(|B|, |ω代理|) = {pearson(mB, rate):+.3f}")

order = sorted(range(len(rate)), key=lambda i: rate[i])
q = max(len(order)//7, 1)
still, moving = order[:q], order[-q:]
print("\n## 判决 2：静止段 vs 运动段")
print(f"  {'段':<6s}{'|ω代理|':>12s}{'|B|':>12s}")
for nm, idx in (("静止", still), ("运动", moving)):
    print(f"  {nm:<6s}{statistics.mean([rate[i] for i in idx]):12.4f}"
          f"{statistics.mean([mB[i] for i in idx]):12.1f}")

print("\n## 判决 3：B 分量 vs 归一化重力方向 — 磁力计随姿态变, 陀螺不变")
for k, ax in enumerate("XYZ"):
    cs = [abs(pearson([v[k] for v in B], [g[j] for g in gdir])) for j in range(3)]
    print(f"  B.{ax}: max|corr(g)| = {max(cs):.3f}")
cs_a = [abs(pearson([v[k] for v in A], [g[j] for g in gdir])) for k in range(3) for j in range(3)]
print(f"  (对照) A 的 max|corr(g)| = {max(cs_a):.3f}")

bins = collections.defaultdict(list)
for i in range(len(A)):
    ang = math.degrees(math.acos(max(-1.0, min(1.0, gdir[i][1]))))
    bins[round(ang/15)*15].append(mB[i])
print("\n## 判决 4：按倾角分箱的 |B| — 陀螺=常数; 磁力计=随姿态变")
for k in sorted(bins):
    if len(bins[k]) > 50:
        print(f"  倾角 {k:4d}°  n={len(bins[k]):5d}  |B|={statistics.mean(bins[k]):7.1f} "
              f"(std {statistics.pstdev(bins[k]):6.1f})")

print("\n## 其它字节")
print(f"  [0]  恒={sorted(set(v[0] for _, v in fr))}")
print(f"  [17] ={sorted(set(v[17] for _, v in fr))}")
print(f"  [15] 范围 {min(v[15] for _, v in fr)}..{max(v[15] for _, v in fr)}")
print(f"  [16] 范围 {min(v[16] for _, v in fr)}..{max(v[16] for _, v in fr)}")
cnt = [(v[18] << 8) | v[19] for _, v in fr]
dc = [(cnt[i+1]-cnt[i]) & 0xFFFF for i in range(len(cnt)-1)]
print(f"  [18..19] BE 计数 中位差={statistics.median(dc)} -> "
      f"{statistics.median(dc)*10.04/1000:.2f}ms ({1000/(statistics.median(dc)*10.04/1000):.1f}Hz)")
print(f"  [1]  范围 {min(v[1] for _, v in fr)}..{max(v[1] for _, v in fr)} uniq={len(set(v[1] for _, v in fr))}")
print(f"  [14] 范围 {min(v[14] for _, v in fr)}..{max(v[14] for _, v in fr)} uniq={len(set(v[14] for _, v in fr))}")

out = PATH + ".frames.bin"
with open(out, 'wb') as f:
    for _, v in fr:
        f.write(bytes([len(v)]) + v)
print(f"\n# 原始帧已转储 -> {out}")
