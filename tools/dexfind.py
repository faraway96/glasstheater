#!/usr/bin/env python3
"""DEX 字符串引用定位器（纯标准库）。

用法:
  python3 dexfind.py <dex> --refs    <子串>...
  python3 dexfind.py <dex> --class   <类名子串>
  python3 dexfind.py <dex> --strings <子串>...
  python3 dexfind.py <dex> --calls   <方法名子串>    # 谁调用了该方法
"""
import struct, sys

# DEX 指令长度表（单位: 16bit code unit），按 opcode 0x00..0xff
_L = [
    1,1,2,3,1,2,3,1,2,3,1,1,1,1,1,1,          # 00-0f
    1,1,2,2,3,1,3,3,3,2,2,2,2,2,1,1,          # 10-1f
    2,2,2,2,2,1,1,1,1,1,1,1,1,1,1,1,          # 20-2f
    2,2,2,2,2,2,2,1,1,1,1,1,1,1,1,1,          # 30-3f
    1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,          # 40-4f
    1,1,1,1,1,1,1,1,1,1,2,2,2,2,2,2,          # 50-5f
    1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,          # 60-6f
    2,2,2,2,2,2,2,2,2,2,2,2,2,2,2,2,          # 70-7f
    2,2,2,2,2,2,2,2,2,2,1,1,1,1,1,1,          # 80-8f
    2,2,2,2,2,2,2,2,2,2,1,1,1,1,1,1,          # 90-9f
    1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,          # a0-af
    1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,          # b0-bf
    1,1,1,1,1,2,1,2,2,2,1,1,1,1,1,1,          # c0-cf
    2,2,2,2,2,2,2,2,2,2,2,2,2,2,1,1,          # d0-df
    2,2,2,2,2,2,2,2,2,2,2,2,2,2,2,2,          # e0-ef
    3,3,3,3,3,1,2,2,3,3,3,3,3,3,1,1,          # f0-ff
]


def uleb(d, off):
    r = 0; s = 0
    while True:
        b = d[off]; off += 1
        r |= (b & 0x7f) << s
        if not (b & 0x80):
            break
        s += 7
    return r, off


class Dex:
    def __init__(self, path):
        d = open(path, 'rb').read()
        assert d[:4] == b'dex\n'
        self.d = d
        g = lambda o: struct.unpack_from('<I', d, o)[0]
        ns, os_, nt, ot, np_, op, nf, of, nm, om, nc, oc = (
            g(0x38), g(0x3c), g(0x40), g(0x44), g(0x48), g(0x4c),
            g(0x50), g(0x54), g(0x58), g(0x5c), g(0x60), g(0x64))
        self.strs = []
        for i in range(ns):
            o = struct.unpack_from('<I', d, os_ + 4 * i)[0]
            ln, o2 = uleb(d, o)
            self.strs.append(d[o2:o2 + ln].decode('utf-8', 'replace'))
        self.types = [self.strs[struct.unpack_from('<I', d, ot + 4 * i)[0]]
                      for i in range(nt)]
        self.proto_str = []
        for i in range(np_):
            so = struct.unpack_from('<I', d, op + 12 * i + 8)[0]
            self.proto_str.append(so)

        # class -> [(method_name, code_off, insns_size, method_idx)]
        self.classes = {}
        for ci in range(nc):
            o = oc + 32 * ci
            class_idx = struct.unpack_from('<I', d, o)[0]
            cdata = struct.unpack_from('<I', d, o + 24)[0]
            cname = self.types[class_idx]
            if cdata == 0:
                continue
            p = cdata
            sfs, p = uleb(d, p)
            ifs, p = uleb(d, p)
            dms, p = uleb(d, p)
            vms, p = uleb(d, p)
            for _ in range(sfs + ifs):
                _, p = uleb(d, p); _, p = uleb(d, p)
            ms = []
            for count in (dms, vms):
                midx = 0
                for _ in range(count):
                    diff, p = uleb(d, p)
                    _, p = uleb(d, p)
                    code, p = uleb(d, p)
                    midx += diff
                    if not code:
                        continue
                    isz = struct.unpack_from('<I', d, code + 12)[0]
                    nidx = struct.unpack_from('<I', d, om + 8 * midx + 4)[0]
                    ms.append((self.strs[nidx], code, isz, midx))
            self.classes[cname] = ms
        self._om = om

    def scan(self, code, isz):
        """正确对齐地扫一条方法，返回 (引用字符串集合, 调用方法 idx 集合)。"""
        d = self.d
        i = code + 16
        end = i + isz * 2
        ss, cs = set(), set()
        while i + 2 <= end:
            w = struct.unpack_from('<H', d, i)[0]
            if w == 0:                      # nop / payload 填充
                i += 2; continue
            op = w & 0xff
            if op == 0x00:                  # 真 nop，或 payload 头
                op2 = (w >> 8) & 0xff
                if op2 != 0:                # payload
                    size = struct.unpack_from('<H', d, i + 2)[0]
                    i += (size * 2 + 4 + 1) & ~1
                    continue
                i += 2; continue
            if op == 0x1a:
                _x = struct.unpack_from('<H', d, i + 2)[0]
                if _x < len(self.strs): ss.add(_x)
            elif op == 0x1b:
                _x = struct.unpack_from('<I', d, i + 2)[0]
                if _x < len(self.strs): ss.add(_x)
            elif op in (0x6e, 0x6f, 0x70, 0x71, 0x72):
                cs.add(struct.unpack_from('<H', d, i + 2)[0])
            elif op in (0x74, 0x75, 0x76, 0x77, 0x78):
                cs.add(struct.unpack_from('<H', d, i + 2)[0])
            ln = _L[op] if op < len(_L) else 1
            i += ln * 2
        return ss, cs

    def method_name(self, midx):
        d = self.d
        cidx = struct.unpack_from('<H', d, self._om + 8 * midx)[0]
        nidx = struct.unpack_from('<I', d, self._om + 8 * midx + 4)[0]
        t = self.types[cidx] if cidx < len(self.types) else '?t%d' % cidx
        s = self.strs[nidx] if nidx < len(self.strs) else '?s%d' % nidx
        return t + '::' + s



def disasm(dx, cls_sub, meth):
    import struct as _s
    d = dx.d
    for cname, ms in dx.classes.items():
        if cls_sub not in cname:
            continue
        for mname, code, isz, midx in ms:
            if mname != meth:
                continue
            print(f"=== {cname}::{mname}  insns={isz} code_off=0x{code:x}")
            i = code + 16
            end = i + isz * 2
            while i < end:
                w = _s.unpack_from('<H', d, i)[0]
                if w == 0:
                    i += 2; continue
                op = w & 0xff
                nm = OPNAME.get(op, f"op_{op:02x}")
                extra = ""
                if op == 0x1a:
                    idx = _s.unpack_from('<H', d, i + 2)[0]
                    extra = '  "%s"' % (dx.strs[idx] if idx < len(dx.strs) else idx)
                elif op == 0x1b:
                    idx = _s.unpack_from('<H', d, i + 2)[0]
                    extra = '  "%s"' % (dx.strs[idx] if idx < len(dx.strs) else idx)
                elif op in (0x6e,0x6f,0x70,0x71,0x72,0x74,0x75,0x76,0x77,0x78):
                    midx2 = _s.unpack_from('<H', d, i + 2)[0]
                    extra = f'  {dx.method_name(midx2)}'
                print(f"  {i-code-16:4d}: {nm}{extra}")
                ln = _L[op] if op < len(_L) else 1
                i += ln * 2
            return True
    return False

OPNAME = {
 0x00:'nop',0x01:'move',0x02:'move/from16',0x03:'move/16',0x04:'move-wide',
 0x07:'move-object',0x0a:'move-result',0x0c:'move-result-object',0x0e:'return-void',
 0x0f:'return',0x10:'return-wide',0x11:'return-object',0x12:'const/4',0x13:'const/16',
 0x14:'const',0x15:'const/high16',0x16:'const-wide/16',0x17:'const-wide/32',
 0x18:'const-wide',0x19:'const-wide/high16',0x1a:'const-string',0x1b:'const-string/jumbo',
 0x1c:'const-class',0x1d:'monitor-enter',0x1e:'monitor-exit',0x1f:'check-cast',
 0x20:'instance-of',0x21:'array-length',0x22:'new-instance',0x23:'new-array',
 0x24:'filled-new-array',0x25:'filled-new-array/range',0x26:'fill-array-data',
 0x27:'throw',0x28:'goto',0x29:'goto/16',0x2a:'goto/32',0x2b:'packed-switch',
 0x2c:'sparse-switch',0x2d:'cmpl-float',0x2e:'cmpg-float',0x2f:'cmpl-double',
 0x30:'cmpg-double',0x31:'cmp-long',0x32:'if-eq',0x33:'if-ne',0x34:'if-lt',
 0x35:'if-ge',0x36:'if-gt',0x37:'if-le',0x38:'if-eqz',0x39:'if-nez',
 0x3a:'if-ltz',0x3b:'if-gez',0x3c:'if-gtz',0x3d:'if-lez',
 0x44:'aget',0x46:'aget-object',0x4a:'aput',0x4c:'aput-object',
 0x52:'iget',0x53:'iget-wide',0x54:'iget-object',0x55:'iget-boolean',
 0x56:'iget-byte',0x57:'iget-char',0x58:'iget-short',0x59:'iput',
 0x5a:'iput-wide',0x5b:'iput-object',0x5c:'iput-boolean',0x5d:'iput-byte',
 0x5e:'iput-char',0x5f:'iput-short',0x60:'sget',0x62:'sget-object',
 0x67:'sput',0x69:'sput-object',
 0x6e:'invoke-virtual',0x6f:'invoke-super',0x70:'invoke-direct',
 0x71:'invoke-static',0x72:'invoke-interface',0x74:'invoke-virtual/range',
 0x75:'invoke-super/range',0x76:'invoke-direct/range',
 0x77:'invoke-static/range',0x78:'invoke-interface/range',
 0x7b:'neg-int',0x7c:'not-int',0x8d:'int-to-long',0x8e:'int-to-float',
 0x90:'add-int',0x91:'sub-int',0x92:'mul-int',0x93:'div-int',0x94:'rem-int',
 0x95:'and-int',0x96:'or-int',0x97:'xor-int',0x98:'shl-int',0x99:'shr-int',
 0x9a:'ushr-int',0xa0:'add-long',0xa4:'add-double',0xab:'add-int/2addr',
 0xb0:'add-int/lit16',0xd0:'add-int/lit8',0xd8:'add-int/lit8',
}

if __name__ == '__main__':
    dx = Dex(sys.argv[1])
    mode, args = sys.argv[2], sys.argv[3:]
    print(f"# 字符串={len(dx.strs)} 类={len(dx.classes)}")

    if mode == '--strings':
        for i, s in enumerate(dx.strs):
            if any(a.lower() in s.lower() for a in args):
                print(f"  [{i}] {s}")

    elif mode == '--refs':
        want = {i for i, s in enumerate(dx.strs)
                if any(a.lower() in s.lower() for a in args)}
        print(f"# 命中串索引 {sorted(want)}")
        n = 0
        for cname, ms in dx.classes.items():
            for mname, code, isz, midx in ms:
                ss, cs = dx.scan(code, isz)
                hit = ss & want
                if hit:
                    n += 1
                    print(f"  {cname}::{mname}")
                    for h in sorted(hit):
                        print(f"      <- \"{dx.strs[h]}\"")
        print(f"# 引用方法数 {n}")

    elif mode == '--disasm':
        disasm(dx, args[0], args[1])

    elif mode == '--class':
        for cname, ms in dx.classes.items():
            if args[0] not in cname:
                continue
            print(f"\n=== {cname}  ({len(ms)} 方法)")
            for mname, code, isz, midx in ms:
                ss, cs = dx.scan(code, isz)
                strs = sorted(set(dx.strs[i] for i in ss if len(dx.strs[i]) > 2))
                callees = sorted({dx.method_name(c) for c in cs})
                print(f"\n  {mname}   ({isz} code units)")
                if strs:
                    for s in strs[:40]:
                        print(f"      str \"{s}\"")
                if callees:
                    for c in callees[:40]:
                        print(f"      call {c}")

    elif mode == '--calls':
        for cname, ms in dx.classes.items():
            for mname, code, isz, midx in ms:
                ss, cs = dx.scan(code, isz)
                for c in cs:
                    nm = dx.method_name(c)
                    if any(a in nm for a in args):
                        print(f"  {cname}::{mname}  ->  {nm}")
                        break

