#!/usr/bin/env python3
"""最小 ARM64 ELF 反汇编/调用图工具（不依赖 objdump/nm）。

用途：解析 .so 的导出/导入符号、PLT 映射，反汇编指定函数的
bl/b 调用目标并解析为符号名，用于恢复 C ABI 契约。

用法：
  arm64_dis.py <lib.so> syms                列出导出 FUNC
  arm64_dis.py <lib.so> callers <sym>       谁调用了 <sym>
  arm64_dis.py <lib.so> callgraph <sym>     <sym> 调用了谁
  arm64_dis.py <lib.so> adrp <sym>          <sym> 引用的字符串常量
"""
import struct
import sys
import subprocess


class Elf:
    def __init__(self, path):
        self.path = path
        with open(path, "rb") as f:
            self.d = f.read()
        d = self.d
        assert d[:4] == b"\x7fELF", "not ELF"
        assert d[4] == 2, "not 64-bit"
        self.machine = struct.unpack_from("<H", d, 18)[0]
        self.type = struct.unpack_from("<H", d, 16)[0]
        e_phoff = struct.unpack_from("<Q", d, 32)[0]
        e_shoff = struct.unpack_from("<Q", d, 40)[0]
        e_phentsize = struct.unpack_from("<H", d, 54)[0]
        e_phnum = struct.unpack_from("<H", d, 56)[0]
        e_shentsize = struct.unpack_from("<H", d, 58)[0]
        e_shnum = struct.unpack_from("<H", d, 60)[0]

        self.segments = []
        for i in range(e_phnum):
            o = e_phoff + i * e_phentsize
            p_type, p_flags = struct.unpack_from("<II", d, o)
            p_offset, p_vaddr, p_paddr, p_filesz, p_memsz, p_align = struct.unpack_from("<QQQQQQ", d, o + 8)
            self.segments.append(dict(type=p_type, flags=p_flags, off=p_offset,
                                      vaddr=p_vaddr, filesz=p_filesz, memsz=p_memsz))

        self.sections = []
        for i in range(e_shnum):
            o = e_shoff + i * e_shentsize
            name, s_type, flags, addr, off, size, link, info, align, entsize = struct.unpack_from("<IIQQQQIIQQ", d, o)
            self.sections.append(dict(name_off=name, type=s_type, flags=flags, addr=addr,
                                      off=off, size=size, link=link, info=info, entsize=entsize))
        # section header string table
        shstrndx = struct.unpack_from("<H", d, 62)[0]
        shstr = self.sections[shstrndx]
        self.secnames = {}
        for i, s in enumerate(self.sections):
            end = d.index(b"\0", shstr["off"] + s["name_off"])
            self.secnames[i] = d[shstr["off"] + s["name_off"]:end].decode("utf-8", "replace")
        self.sec_by_name = {n: self.sections[i] for i, n in self.secnames.items() if n}

    def vaddr_to_off(self, va):
        for s in self.segments:
            if s["type"] == 1 and s["vaddr"] <= va < s["vaddr"] + s["filesz"]:
                return s["off"] + (va - s["vaddr"])
        return None

    def read_at(self, va, n):
        off = self.vaddr_to_off(va)
        if off is None:
            return None
        return self.d[off:off + n]

    def dynsym(self):
        """return list of dict(name, value, size, info, shndx, type, bind)"""
        out = []
        for name in (".dynsym", ".symtab"):
            sec = self.sec_by_name.get(name)
            if not sec or not sec["size"]:
                continue
            strsec = self.sections[sec["link"]]
            entsize = sec["entsize"] or 24
            cnt = sec["size"] // entsize
            for i in range(cnt):
                o = sec["off"] + i * entsize
                st_name, st_info, st_other, st_shndx, st_value, st_size = struct.unpack_from("<IBBHQQ", self.d, o)
                if st_name == 0:
                    continue
                end = self.d.index(b"\0", strsec["off"] + st_name)
                nm = self.d[strsec["off"] + st_name:end].decode("utf-8", "replace")
                out.append(dict(name=nm, value=st_value, size=st_size, info=st_info,
                                shndx=st_shndx, type=st_info & 0xF, bind=st_info >> 4,
                                sect=name))
        return out

    def plt_map(self):
        """PLT stub vaddr -> imported symbol name (via .rela.plt order)."""
        rela = self.sec_by_name.get(".rela.plt")
        plt = self.sec_by_name.get(".plt")
        m = {}
        if not rela or not plt:
            return m
        dynsym = self.sec_by_name.get(".dynsym")
        symstr = self.sections[dynsym["link"]]
        n = rela["size"] // 24
        entsize = plt["entsize"] or 16
        for i in range(n):
            o = rela["off"] + i * 24
            r_offset, r_info, r_addend = struct.unpack_from("<QQq", self.d, o)
            symidx = r_info >> 32
            so = dynsym["off"] + symidx * 24
            st_name = struct.unpack_from("<I", self.d, so)[0]
            if st_name == 0:
                nm = "?"
            else:
                end = self.d.index(b"\0", symstr["off"] + st_name)
                nm = self.d[symstr["off"] + st_name:end].decode("utf-8", "replace")
            # AArch64 PLT: PLT0 occupies 32 bytes, then 16 bytes per rela.plt entry
            m[plt["addr"] + 32 + i * entsize] = nm
        return m

    def func_syms(self):
        return [s for s in self.dynsym() if s["type"] == 2 and s["value"]]


def dis_bl(elf, va, size):
    """scan instructions, yield (addr, kind, target) for bl/b."""
    code = elf.read_at(va, size)
    if code is None:
        return []
    res = []
    for i in range(0, len(code) - 3, 4):
        w = struct.unpack_from("<I", code, i)[0]
        a = va + i
        if (w & 0xFC000000) == 0x94000000:  # BL
            imm = w & 0x03FFFFFF
            if imm & 0x02000000:
                imm -= 0x04000000
            res.append((a, "bl", a + imm * 4))
        elif (w & 0xFC000000) == 0x14000000:  # B
            imm = w & 0x03FFFFFF
            if imm & 0x02000000:
                imm -= 0x04000000
            res.append((a, "b", a + imm * 4))
        elif (w & 0x7F000000) == 0x34000000:  # CBZ/CBNZ
            imm = (w >> 5) & 0x7FFFF
            if imm & 0x40000:
                imm -= 0x80000
            res.append((a, "cbz", a + imm * 4))
        elif (w & 0x7E000000) == 0x36000000:  # TBZ/TBNZ
            imm = (w >> 5) & 0x3FFF
            if imm & 0x2000:
                imm -= 0x4000
            res.append((a, "tbz", a + imm * 4))
    return res


def sym_at(syms, va, plt):
    if va in plt:
        return "PLT:" + plt[va]
    best = None
    for s in syms:
        if s["value"] <= va < s["value"] + max(s["size"], 4):
            if best is None or s["value"] > best["value"]:
                best = s
    if best:
        return best["name"] + ("+%d" % (va - best["value"]) if va != best["value"] else "")
    return None


def main():
    path = sys.argv[1]
    cmd = sys.argv[2] if len(sys.argv) > 2 else "syms"
    elf = Elf(path)
    syms = elf.func_syms()
    plt = elf.plt_map()

    if cmd == "syms":
        for s in sorted(syms, key=lambda x: x["value"]):
            if s["bind"] in (1, 2) and s["shndx"] != 0:
                print("0x%08x %6d %s" % (s["value"], s["size"], s["name"]))
    elif cmd == "callgraph":
        want = sys.argv[3]
        tgt = [s for s in syms if s["name"] == want and s["shndx"] != 0]
        if not tgt:
            print("no such defined func:", want)
            return
        s = tgt[0]
        print("=== callgraph of %s (0x%x size %d)" % (want, s["value"], s["size"]))
        for a, kind, t in dis_bl(elf, s["value"], s["size"]):
            nm = sym_at(syms, t, plt)
            if nm:
                print("  0x%06x  %-4s -> %s" % (a, kind, nm))
            else:
                print("  0x%06x  %-4s -> 0x%x (local)" % (a, kind, t))
    elif cmd == "callers":
        want = sys.argv[3]
        tgt = [s for s in syms if s["name"] == want and s["shndx"] != 0]
        # 注意：库内"导出"符号的调用同样走本库 PLT（为了可被 interpose），
        # 所以即使符号有定义，也必须把同名 PLT 桩地址一起纳入搜索目标。
        pltaddrs = [a for a, n in plt.items() if n == want]
        targets = set(pltaddrs)
        where = []
        for s in tgt:
            targets.add(s["value"])
            where.append("0x%x" % s["value"])
        if tgt:
            print("=== callers of %s at %s%s" % (
                want, where, ("  (也有 plt %s)" % ["0x%x" % a for a in pltaddrs]) if pltaddrs else ""))
        else:
            print("=== callers of IMPORTED %s (plt %s)" % (want, ["0x%x" % a for a in pltaddrs]))
        for s in syms:
            if s["size"] == 0 or s["shndx"] == 0:
                continue
            for a, kind, t in dis_bl(elf, s["value"], s["size"]):
                if t in targets:
                    print("  %s+0x%x (0x%x) -> %s" % (s["name"], a - s["value"], a, kind))
    elif cmd == "adrp":
        want = sys.argv[3]
        tgt = [s for s in syms if s["name"] == want and s["shndx"] != 0]
        if not tgt:
            print("no such func")
            return
        s = tgt[0]
        code = elf.read_at(s["value"], s["size"])
        print("=== adrp/ldr+add string refs in %s" % want)
        page = None
        adrp_rd = -1
        for i in range(0, len(code) - 3, 4):
            w = struct.unpack_from("<I", code, i)[0]
            a = s["value"] + i
            if (w & 0x9F000000) == 0x90000000:  # ADRP
                immlo = (w >> 29) & 3
                immhi = (w >> 5) & 0x7FFFF
                imm = (immhi << 2) | immlo
                if imm & (1 << 20):
                    imm -= (1 << 21)
                page = (a & ~0xFFF) + (imm << 12)
                adrp_rd = w & 0x1F
            elif (w & 0xFFC00000) == 0xF9400000 and page:  # LDR Xt,[Xn,#imm]
                imm12 = (w >> 10) & 0xFFF
                addr = page + imm12 * 8
                data = elf.read_at(addr, 128)
                if data:
                    end = data.find(b"\0")
                    st = data[:end if end > 0 else 64]
                    if st and all(32 <= c < 127 for c in st[:20]):
                        print("  0x%06x -> 0x%x  %r" % (a, addr, st[:80]))
            elif (w & 0xFF000000) == 0x91000000 and page:  # ADD Xd,Xn,#imm
                rn = (w >> 5) & 0x1F
                if rn == adrp_rd and ((w >> 22) & 3) == 0:
                    addr = page + ((w >> 10) & 0xFFF)
                    data = elf.read_at(addr, 128)
                    if data:
                        end = data.find(b"\0")
                        st = data[:end if end > 0 else 64]
                        if st and all(32 <= c < 127 for c in st[:20]):
                            print("  0x%06x -> 0x%x  %r" % (a, addr, st[:100]))
    elif cmd == "fields":
        want = sys.argv[3]
        base = int(sys.argv[4]) if len(sys.argv) > 4 else 0
        tgt = [s for s in syms if s["name"] == want and s["shndx"] != 0]
        if not tgt:
            print("no such func:", want)
            return
        for s in tgt:
            print("=== struct field access via x%d in %s (0x%x size %d)"
                  % (base, want, s["value"], s["size"]))
            code = elf.read_at(s["value"], s["size"])
            if not code:
                continue
            for i in range(0, len(code) - 3, 4):
                w = struct.unpack_from("<I", code, i)[0]
                a = s["value"] + i
                op = w & 0xFFC00000
                kind = sz = None
                if op == 0xB9400000: kind, sz = "ldr", 4
                elif op == 0xF9400000: kind, sz = "ldr", 8
                elif op == 0xB9000000: kind, sz = "str", 4
                elif op == 0xF9000000: kind, sz = "str", 8
                elif op == 0x39400000: kind, sz = "ldrb", 1
                elif op == 0x79400000: kind, sz = "ldrh", 2
                elif op == 0xB9800000: kind, sz = "ldrsw", 4
                if kind and ((w >> 5) & 0x1F) == base:
                    imm = ((w >> 10) & 0xFFF) * sz
                    print("  0x%06x  %-5s x%-2d [x%d + 0x%x]   (off=%d)"
                          % (a, kind, w & 0x1F, base, imm, imm))
    else:
        print(__doc__)


if __name__ == "__main__":
    main()
