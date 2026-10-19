#!/usr/bin/env python3
"""DEX 方法字节码反汇编器（纯标准库）。

指令长度表来源: Android dex-format 官方 opcode 表（按 code unit 计）。
用法:
  python3 dexdis.py <dex> <类名子串> <方法名> [更多方法名...]
  python3 dexdis.py <dex> --list <类名子串>
"""
import struct, sys

# 官方 DEX 指令长度（16bit units），索引 = opcode
FMT_LEN = {}
for op, n in {
 **{i:1 for i in range(0x00,0x0e)}, 0x0e:1,0x0f:1,0x10:1,0x11:1,0x12:1,0x13:2,0x14:3,
 0x15:2,0x16:2,0x17:3,0x18:5,0x19:2,0x1a:2,0x1b:3,0x1c:2,0x1d:1,0x1e:1,0x1f:2,0x20:2,
 0x21:1,0x22:2,0x23:2,0x24:3,0x25:3,0x26:3,0x27:1,0x28:1,0x29:2,0x2a:3,0x2b:3,0x2c:3,
 0x2d:2,0x2e:2,0x2f:2,0x30:2,0x31:2,0x32:2,0x33:2,0x34:2,0x35:2,0x36:2,0x37:2,0x38:2,
 0x39:2,0x3a:2,0x3b:2,0x3c:2,0x3d:2,
 **{i:1 for i in range(0x3e,0x44)}, 0x44:2,0x45:2,0x46:2,0x47:2,0x48:2,0x49:2,0x4a:2,
 0x4b:2,0x4c:2,0x4d:2,0x4e:2,0x4f:2,0x50:2,0x51:2,0x52:2,0x53:2,0x54:2,0x55:2,0x56:2,
 0x57:2,0x58:2,0x59:2,0x5a:2,0x5b:2,0x5c:2,0x5d:2,0x5e:2,0x5f:2,0x60:2,0x61:2,0x62:2,
 0x63:2,0x64:2,0x65:2,0x66:2,0x67:2,0x68:2,0x69:2,0x6a:2,0x6b:2,0x6c:2,0x6d:2,
 0x6e:3,0x6f:3,0x70:3,0x71:3,0x72:3,0x73:0,0x74:3,0x75:3,0x76:3,0x77:3,0x78:3,
 0x79:1,0x7a:1,0x7b:1,0x7c:1,0x7d:1,0x7e:1,0x7f:1,0x80:1,0x81:1,0x82:1,0x83:1,0x84:1,
 0x85:1,0x86:1,0x87:1,0x88:1,0x89:1,0x8a:1,0x8b:1,0x8c:1,0x8d:1,0x8e:1,0x8f:1,0x90:2,
 0x91:2,0x92:2,0x93:2,0x94:2,0x95:2,0x96:2,0x97:2,0x98:2,0x99:2,0x9a:2,0x9b:2,0x9c:2,
 0x9d:2,0x9e:2,0x9f:2,0xa0:2,0xa1:2,0xa2:2,0xa3:2,0xa4:2,0xa5:2,0xa6:2,0xa7:2,0xa8:2,
 0xa9:2,0xaa:2,0xab:2,0xac:2,0xad:2,0xae:2,0xaf:2,0xb0:3,0xb1:3,0xb2:3,0xb3:3,0xb4:3,
 0xb5:3,0xb6:3,0xb7:3,0xb8:3,0xb9:3,0xba:3,0xbb:3,0xbc:3,0xbd:3,0xbe:3,0xbf:3,0xc0:3,
 0xc1:3,0xc2:3,0xc3:3,0xc4:3,0xc5:3,0xc6:3,0xc7:3,0xc8:3,0xc9:3,0xca:3,0xcb:3,0xcc:3,
 0xcd:3,0xce:3,0xcf:3,0xd0:3,0xd1:3,0xd2:3,0xd3:3,0xd4:3,0xd5:3,0xd6:3,0xd7:3,0xd8:3,
 0xd9:3,0xda:3,0xdb:3,0xdc:3,0xdd:3,0xde:3,0xdf:3,0xe0:3,0xe1:3,0xe2:3,0xe3:3,0xe4:3,
 0xe5:3,0xe6:3,0xe7:3,0xe8:3,0xe9:3,0xea:3,0xeb:3,0xec:3,0xed:3,0xee:3,0xef:3,0xf0:3,
 0xf1:3,0xf2:3,0xf3:3,0xf4:3,0xf5:3,0xf6:3,0xf7:3,0xf8:3,0xf9:3,0xfa:3,0xfb:3,0xfc:3,
 0xfd:3,0xfe:3,0xff:3,
}.items():
    FMT_LEN[op] = n

OP = {
 0x00:'nop',0x01:'move',0x02:'move/from16',0x03:'move/16',0x04:'move-wide',0x05:'move-wide/from16',
 0x06:'move-wide/16',0x07:'move-object',0x08:'move-object/from16',0x09:'move-object/16',
 0x0a:'move-result',0x0b:'move-result-wide',0x0c:'move-result-object',0x0d:'move-exception',
 0x0e:'return-void',0x0f:'return',0x10:'return-wide',0x11:'return-object',
 0x12:'const/4',0x13:'const/16',0x14:'const',0x15:'const/high16',0x16:'const-wide/16',
 0x17:'const-wide/32',0x18:'const-wide',0x19:'const-wide/high16',0x1a:'const-string',
 0x1b:'const-string/jumbo',0x1c:'const-class',0x1d:'monitor-enter',0x1e:'monitor-exit',
 0x1f:'check-cast',0x20:'instance-of',0x21:'array-length',0x22:'new-instance',0x23:'new-array',
 0x24:'filled-new-array',0x25:'filled-new-array/range',0x26:'fill-array-data',0x27:'throw',
 0x28:'goto',0x29:'goto/16',0x2a:'goto/32',0x2b:'packed-switch',0x2c:'sparse-switch',
 0x2d:'cmpl-float',0x2e:'cmpg-float',0x2f:'cmpl-double',0x30:'cmpg-double',0x31:'cmp-long',
 0x32:'if-eq',0x33:'if-ne',0x34:'if-lt',0x35:'if-ge',0x36:'if-gt',0x37:'if-le',
 0x38:'if-eqz',0x39:'if-nez',0x3a:'if-ltz',0x3b:'if-gez',0x3c:'if-gtz',0x3d:'if-lez',
 0x44:'aget',0x45:'aget-wide',0x46:'aget-object',0x47:'aget-boolean',0x48:'aget-byte',
 0x49:'aget-char',0x4a:'aget-short',0x4b:'aput',0x4c:'aput-wide',0x4d:'aput-object',
 0x4e:'aput-boolean',0x4f:'aput-byte',0x50:'aput-char',0x51:'aput-short',
 0x52:'iget',0x53:'iget-wide',0x54:'iget-object',0x55:'iget-boolean',0x56:'iget-byte',
 0x57:'iget-char',0x58:'iget-short',0x59:'iput',0x5a:'iput-wide',0x5b:'iput-object',
 0x5c:'iput-boolean',0x5d:'iput-byte',0x5e:'iput-char',0x5f:'iput-short',
 0x60:'sget',0x61:'sget-wide',0x62:'sget-object',0x63:'sget-boolean',0x64:'sget-byte',
 0x65:'sget-char',0x66:'sget-short',0x67:'sput',0x68:'sput-wide',0x69:'sput-object',
 0x6a:'sput-boolean',0x6b:'sput-byte',0x6c:'sput-char',0x6d:'sput-short',
 0x6e:'invoke-virtual',0x6f:'invoke-super',0x70:'invoke-direct',0x71:'invoke-static',
 0x72:'invoke-interface',0x74:'invoke-virtual/range',0x75:'invoke-super/range',
 0x76:'invoke-direct/range',0x77:'invoke-static/range',0x78:'invoke-interface/range',
 0x7b:'neg-int',0x7c:'not-int',0x7d:'neg-long',0x7e:'not-long',0x7f:'neg-float',
 0x80:'neg-double',0x81:'int-to-long',0x82:'int-to-float',0x83:'int-to-double',
 0x84:'long-to-int',0x85:'long-to-float',0x86:'long-to-double',0x87:'float-to-int',
 0x88:'float-to-long',0x89:'float-to-double',0x8a:'double-to-int',0x8b:'double-to-long',
 0x8c:'double-to-float',0x8d:'int-to-byte',0x8e:'int-to-char',0x8f:'int-to-short',
 0x90:'add-int',0x91:'sub-int',0x92:'mul-int',0x93:'div-int',0x94:'rem-int',0x95:'and-int',
 0x96:'or-int',0x97:'xor-int',0x98:'shl-int',0x99:'shr-int',0x9a:'ushr-int',
 0xb0:'add-int/lit16',0xd0:'add-int/lit8',0xd8:'add-int/lit8',
}


def uleb(d, o):
    r = 0; s = 0
    while True:
        b = d[o]; o += 1
        r |= (b & 0x7f) << s
        if not (b & 0x80):
            break
        s += 7
    return r, o


class Dex:
    def __init__(self, path):
        d = open(path, 'rb').read()
        self.d = d
        g = lambda o: struct.unpack_from('<I', d, o)[0]
        self.ns, self.os_ = g(0x38), g(0x3c)
        self.nt, self.ot = g(0x40), g(0x44)
        self.np, self.op = g(0x48), g(0x4c)
        self.nf, self.of = g(0x50), g(0x54)
        self.nm, self.om = g(0x58), g(0x5c)
        self.nc, self.oc = g(0x60), g(0x64)
        self.strs = []
        for i in range(self.ns):
            o = struct.unpack_from('<I', d, self.os_ + 4 * i)[0]
            ln, o2 = uleb(d, o)
            self.strs.append(d[o2:o2 + ln].decode('utf-8', 'replace'))
        self.types = [self.strs[struct.unpack_from('<I', d, self.ot + 4 * i)[0]]
                      for i in range(self.nt)]
        self.methods = []   # (cls, name, code_off, insns_size)
        for ci in range(self.nc):
            o = self.oc + 32 * ci
            cls_i = struct.unpack_from('<I', d, o)[0]
            cdata = struct.unpack_from('<I', d, o + 24)[0]
            cname = self.types[cls_i]
            if not cdata:
                continue
            p = cdata
            sfs, p = uleb(d, p); ifs, p = uleb(d, p)
            dms, p = uleb(d, p); vms, p = uleb(d, p)
            for _ in range(sfs + ifs):
                _, p = uleb(d, p); _, p = uleb(d, p)
            for cnt in (dms, vms):
                midx = 0
                for _ in range(cnt):
                    diff, p = uleb(d, p); _, p = uleb(d, p); code, p = uleb(d, p)
                    midx += diff
                    if not code:
                        continue
                    isz = struct.unpack_from('<I', d, code + 12)[0]
                    nidx = struct.unpack_from('<I', d, self.om + 8 * midx + 4)[0]
                    self.methods.append((cname, self.strs[nidx], code, isz))

    def mname(self, mi):
        d = self.d
        ci = struct.unpack_from('<H', d, self.om + 8 * mi)[0]
        ni = struct.unpack_from('<I', d, self.om + 8 * mi + 4)[0]
        return "%s::%s" % (self.types[ci] if ci < len(self.types) else '?',
                           self.strs[ni] if ni < len(self.strs) else '?')

    def fname(self, fi):
        d = self.d
        ci = struct.unpack_from('<H', d, self.of + 8 * fi)[0]
        ti = struct.unpack_from('<H', d, self.of + 8 * fi + 2)[0]
        ni = struct.unpack_from('<I', d, self.of + 8 * fi + 4)[0]
        return "%s->%s" % (self.types[ci] if ci < len(self.types) else '?',
                           self.strs[ni] if ni < len(self.strs) else '?')

    def tname(self, ti):
        return self.types[ti] if ti < len(self.types) else '?t%d' % ti

    def sname(self, si):
        return self.strs[si] if si < len(self.strs) else '?s%d' % si

    def disasm(self, code, isz):
        d = self.d
        i = code + 16
        end = i + isz * 2
        out = []
        while i < end:
            w = struct.unpack_from('<H', d, i)[0]
            if w == 0:
                nxt = (w >> 8) & 0xff
                if nxt != 0:
                    # payload
                    if nxt == 1:
                        sz = struct.unpack_from('<H', d, i + 2)[0]
                        out.append("  [packed-switch size=%d]" % sz)
                        i += ((sz * 4 + 8 + 1) & ~1)
                    elif nxt == 2:
                        sz = struct.unpack_from('<H', d, i + 2)[0]
                        out.append("  [sparse-switch size=%d]" % sz)
                        i += ((sz * 8 + 4 + 1) & ~1)
                    elif nxt == 3:
                        el, sz = struct.unpack_from('<HH', d, i + 2)
                        out.append("  [fill-array-data elems=%d]" % sz)
                        i += ((sz * el + 8 + 1) & ~1)
                    else:
                        i += 2
                    continue
                out.append("  nop")
                i += 2
                continue
            op = w & 0xff
            a = (w >> 8) & 0xff
            nm = OP.get(op, 'op_%02x' % op)
            ex = ""
            if op == 0x1a:
                ex = '  "%s"' % self.sname(struct.unpack_from('<H', d, i + 2)[0])
            elif op == 0x1b:
                ex = '  "%s"' % self.sname(struct.unpack_from('<I', d, i + 2)[0])
            elif op in (0x1c, 0x1f, 0x20, 0x22, 0x23):
                ex = '  ' + self.tname(struct.unpack_from('<H', d, i + 2)[0])
            elif op in (0x6e,0x6f,0x70,0x71,0x72,0x74,0x75,0x76,0x77,0x78):
                mi = struct.unpack_from('<H', d, i + 2)[0]
                ex = '  ' + self.mname(mi)
            elif op in (0x52,0x53,0x54,0x55,0x56,0x57,0x58,0x59,0x5a,0x5b,0x5c,0x5d,0x5e,0x5f,
                        0x60,0x61,0x62,0x63,0x64,0x65,0x66,0x67,0x68,0x69,0x6a,0x6b,0x6c,0x6d):
                fi = struct.unpack_from('<H', d, i + 2)[0]
                ex = '  ' + self.fname(fi)
            elif op == 0x13:
                ex = '  #%d' % struct.unpack_from('<h', d, i + 2)[0]
            elif op == 0x14:
                ex = '  #%d' % struct.unpack_from('<i', d, i + 2)[0]
            elif op == 0x12:
                ex = '  #%d' % (a if a < 8 else a - 16)
            elif op == 0x29:
                ex = '  -> +%d' % struct.unpack_from('<h', d, i + 2)[0]
            elif op in (0x28,):
                ex = '  -> +%d' % (a if a < 128 else a - 256)
            elif op == 0x2b:
                ex = '  ' + self.sname(struct.unpack_from('<I', d, i + 2)[0])
            out.append("  %s%s" % (nm, ex))
            i += FMT_LEN.get(op, 1) * 2
        return out


if __name__ == '__main__':
    dex = Dex(sys.argv[1])
    if sys.argv[2] == '--list':
        sub = sys.argv[3]
        seen = {}
        for c, m, co, iz in dex.methods:
            if sub in c:
                seen.setdefault(c, []).append(m)
        for c in sorted(seen):
            print("=== %s (%d 方法)" % (c, len(seen[c])))
            for m in seen[c]:
                print("   ", m)
    else:
        cls_sub = sys.argv[2]
        want = set(sys.argv[3:])
        for c, m, co, iz in dex.methods:
            if cls_sub not in c:
                continue
            if want and m not in want:
                continue
            print("=== %s::%s  (%d units)" % (c, m, iz))
            for l in dex.disasm(co, iz):
                print(l)
            print()
