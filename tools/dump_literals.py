#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""dump_literals.py —— 读 ELF32 任意 vaddr 处的原始字节 + float/double 解释。

用途：objdump 把 .text 尾部的字面量池当指令反汇编（"Address is out of bounds"
或 "ldr r1,[sp,#616]"），需要直接读字节才能拿到真值。

用法：
  python3 tools/dump_literals.py <elf> 0x623d0:8 0x623d8:4
"""
import struct
import sys


class Elf32:
    def __init__(self, path):
        self.d = open(path, "rb").read()
        assert self.d[:4] == b"\x7fELF", "not ELF"
        e_shoff, = struct.unpack_from("<I", self.d, 0x20)
        e_shentsize, e_shnum, e_shstrndx = struct.unpack_from("<HHH", self.d, 0x2E)
        self.secs = []
        for i in range(e_shnum):
            o = e_shoff + i * e_shentsize
            nm, ty, fl, ad, off, sz = struct.unpack_from("<IIIIII", self.d, o)
            self.secs.append((nm, ad, off, sz))
        _, shstr_ad, shstr_off, _ = self.secs[e_shstrndx]
        self.shstr = self.d[shstr_off:]
        for i, (nm, ad, off, sz) in enumerate(self.secs):
            self.secs[i] = (self._str(nm), ad, off, sz)

    def _str(self, no):
        e = self.shstr.index(b"\x00", no)
        return self.shstr[no:e].decode()

    def foff(self, va):
        for nm, ad, off, sz in self.secs:
            if ad and ad <= va < ad + sz:
                return nm, off + (va - ad)
        raise KeyError(hex(va))


def main():
    elf = Elf32(sys.argv[1])
    for spec in sys.argv[2:]:
        va_s, ln_s = spec.split(":")
        va = int(va_s, 0)
        ln = int(ln_s, 0)
        nm, fo = elf.foff(va)
        b = elf.d[fo:fo + ln]
        out = ["%s %s %s" % (hex(va), nm, b.hex())]
        for i in range(0, len(b) - 3, 4):
            out.append("  f32[+%d]=%.9g" % (i, struct.unpack_from("<f", b, i)[0]))
        for i in range(0, len(b) - 7, 8):
            out.append("  f64[+%d]=%.12g" % (i, struct.unpack_from("<d", b, i)[0]))
        for i in range(0, len(b) - 3, 4):
            out.append("  u32[+%d]=0x%08x" % (i, struct.unpack_from("<I", b, i)[0]))
        print("\n".join(out))


main()
