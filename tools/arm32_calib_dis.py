#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
arm32_calib_dis.py —— ARM32 (ARM + Thumb-2) 标定链分析器

针对 libWalleDev.so / libvrsdk.so / libHVRSDKServerApp.so 这类 **ELF32 ARM** 库。
不依赖 pyelftools / capstone：section 解析用 struct，反汇编交给 gobjdump。

与 tools/arm32_pool.py 的区别（重要，别混用）：
  * arm32_pool.py 假定 **Thumb** 且是 `ldr rN,[pc,#imm]` + `add rN,pc` 两段式（vrsdk 惯用法）
  * 本脚本同时支持：
      - ARM 模式：`ldr r3,[pc,#imm]` 是 **ldr 字面量**，pc = 指令地址 + 8
        `ldr r2,[pc,#imm]` + `add r2,pc,r2` 是 **GOT-relative**，pc = 指令地址 + 8
      - Thumb 模式：pc = (指令地址 + 4) & ~3
    并且会自动从符号表 st_value 的最低位判断该函数是 ARM 还是 Thumb。

子命令：
  sec <lib>                              # 列 section
  sym <lib> [pattern]                    # 列 dynsym（含 ARM/Thumb 判定）
  str <lib> <pattern>                    # 搜 .rodata 字符串，打印 vaddr（可直接喂 dis）
  dis <lib> <start_hex> <stop_hex>       # 反汇编并注解 pc-relative 字面量/GOT 槽
  at  <lib> <addr_hex> [len]             # 查某地址处的原始字节 + int/float 解释
  xref <lib> <addr_hex>                  # 谁引用了该 .rodata 地址（扫全 .text 的 ldr pc-rel）
  ioctl <hex>                            # 解 _IOC 命令字
  got <lib> <slot_hex>                   # 查 GOT 槽对应哪个符号/哪个本地对象

用法示例：
  python3 tools/arm32_calib_dis.py sym hvapp32/libs/armeabi-v7a/libWalleDev.so optical
  python3 tools/arm32_calib_dis.py dis hvapp32/libs/armeabi-v7a/libWalleDev.so 0x1055c 0x106b0
  python3 tools/arm32_calib_dis.py ioctl 0xc0304807
"""
import os
import re
import struct
import subprocess
import sys

OBJDUMP = os.environ.get("GOBJDUMP", "gobjdump")


# --------------------------------------------------------------------------
class Elf32:
    def __init__(self, path):
        self.path = path
        self.data = open(path, "rb").read()
        if self.data[:4] != b"\x7fELF":
            raise SystemExit("not ELF")
        if self.data[4] != 1:
            raise SystemExit("not ELF32 (this tool is for armeabi-v7a)")
        e_shoff, = struct.unpack_from("<I", self.data, 0x20)
        e_shentsize, e_shnum, e_shstrndx = struct.unpack_from("<HHH", self.data, 0x2E)
        raw = []
        for i in range(e_shnum):
            o = e_shoff + i * e_shentsize
            nm, ty, fl, ad, off, sz, lk, inf, al, es = struct.unpack_from(
                "<IIIIIIIIII", self.data, o)
            raw.append(dict(nameoff=nm, type=ty, flags=fl, addr=ad, offset=off,
                            size=sz, link=lk, info=inf, align=al, entsize=es))
        shstr = raw[e_shstrndx]
        base = shstr["offset"]
        for s in raw:
            e = self.data.index(b"\0", base + s["nameoff"])
            s["name"] = self.data[base + s["nameoff"]:e].decode("latin1")
        self.sections = raw
        self._symcache = None

    # ---------- section helpers ----------
    def sect(self, name):
        for s in self.sections:
            if s["name"] == name:
                return s
        return None

    def sofn(self, foff):
        """file offset -> (section, vaddr)"""
        for s in self.sections:
            if s["type"] != 8 and s["offset"] <= foff < s["offset"] + s["size"]:
                return s, s["addr"] + (foff - s["offset"])
        return None, None

    def read(self, va, n):
        s = self.sect_of(va)
        if not s:
            return None
        return self.data[s["offset"] + (va - s["addr"]):][:n]

    def sect_of(self, va):
        for s in self.sections:
            if s["type"] != 8 and s["addr"] <= va < s["addr"] + s["size"]:
                return s
        return None

    def cstr(self, va, maxlen=400):
        s = self.sect_of(va)
        if not s:
            return None
        off = s["offset"] + (va - s["addr"])
        end = self.data.index(b"\0", off)
        if end - off > maxlen:
            return None
        b = self.data[off:end]
        if not b:
            return None
        # 可打印性判定
        ok = sum(1 for c in b if 32 <= c < 127) / len(b)
        return b.decode("latin1") if ok > 0.85 else None

    def is_string_like(self, va):
        s = self.sect_of(va)
        if not s or s["name"] not in (".rodata", ".data.rel.ro", ".data",
                                      ".data.rel.ro.local"):
            return None
        return self.cstr(va)

    # ---------- symbols ----------
    def syms(self):
        if self._symcache is not None:
            return self._symcache
        out = []
        dyn = self.sect(".dynsym")
        dynstr = self.sect(".dynstr")
        if not dyn:
            return out
        for i in range(dyn["size"] // 16):
            o = dyn["offset"] + i * 16
            nm, val, sz, info, other, shndx = struct.unpack_from("<IIIBBH", self.data, o)
            e = self.data.index(b"\0", dynstr["offset"] + nm)
            name = self.data[dynstr["offset"] + nm:e].decode("latin1")
            typ = info & 0xF
            out.append(dict(i=i, name=name, value=val, size=sz, type=typ,
                            bind=info >> 4, shndx=shndx,
                            is_thumb=(typ == 2 and (val & 1) == 1),
                            addr=val & ~1 if typ == 2 else val))
        self._symcache = out
        return out

    def find_syms(self, pattern):
        pat = re.compile(pattern, re.I)
        return [s for s in self.syms() if pat.search(s["name"])]

    def sym_at(self, addr):
        for s in self.syms():
            if s["type"] == 2 and s["addr"] <= addr < s["addr"] + s["size"]:
                return s
        return None

    # ---------- literal resolution ----------
    def arm_pc(self, insn_addr):
        return insn_addr + 8

    def thumb_pc(self, insn_addr):
        return (insn_addr + 4) & ~3

    def resolve_ldr_pc(self, insn_addr, imm, thumb):
        pc = self.thumb_pc(insn_addr) if thumb else self.arm_pc(insn_addr)
        tgt = pc + imm
        return tgt

    def got_sym(self, slot_va):
        """GOT 槽 -> 符号名 / 本地地址"""
        rel = self.sect(".rel.dyn")
        dynstr = self.sect(".dynstr")
        if not rel:
            return None
        for i in range(rel["size"] // 8):
            o = rel["offset"] + i * 8
            r_off, r_info = struct.unpack_from("<II", self.data, o)
            if r_off == slot_va:
                sym = r_info >> 8
                typ = r_info & 0xFF
                if sym == 0:
                    return ("<reloc0>", typ, None)
                dy = self.sect(".dynsym")
                nm, val, sz, info, other, shndx = struct.unpack_from(
                    "<IIIBBH", self.data, dy["offset"] + sym * 16)
                e = self.data.index(b"\0", dynstr["offset"] + nm)
                name = self.data[dynstr["offset"] + nm:e].decode("latin1")
                return (name, typ, val)
        return None

    def got_value(self, slot_va):
        """静态链接时 GOT 槽里已填好的值（本地对象）"""
        b = self.read(slot_va, 4)
        if not b:
            return None
        return struct.unpack("<I", b)[0]


# --------------------------------------------------------------------------
HEXTOK = re.compile(r"^[0-9a-f]{2,8}$")


def parse_disasm(txt):
    """gobjdump 文本 -> [(addr, op_string)]。注意 hex 字节字段可能是多个空格分隔的
    token（Thumb 是 4 位如 'f60f 10a8'，ARM 是 8 位），必须全部剥掉再取助记符。
    这是本任务踩过的坑：只剥一个 token 会把 '10a8' 当成助记符，导致所有
    addw/ldr 匹配全部落空。"""
    out = []
    for ln in txt.splitlines():
        m = re.match(r"^\s*([0-9a-f]+):\s+(.*?)\s*$", ln)
        if not m:
            continue
        addr = int(m.group(1), 16)
        toks = m.group(2).split()
        k = 0
        while k < len(toks) and HEXTOK.match(toks[k]) and len(toks[k]) >= 4:
            k += 1
        if k == 0:
            continue
        out.append((addr, " ".join(toks[k:])))
    return out


def annotate(lib, start, stop, thumb=None):
    """反汇编并注解 pc-relative 字面量 / GOT 访问"""
    cmd = [OBJDUMP, "-d", "--start-address=%d" % start,
           "--stop-address=%d" % stop, lib.path]
    txt = subprocess.run(cmd, capture_output=True, text=True).stdout
    # Thumb 自动判定
    s = lib.sym_at(start)
    if thumb is None:
        thumb = bool(s and s["is_thumb"])
    print("# %s  [%#x, %#x)  mode=%s  (sym=%s)" % (
        os.path.basename(lib.path), start, stop,
        "THUMB" if thumb else "ARM", s["name"] if s else "-"))
    parse_disasm_used = True
    insns = parse_disasm(txt)
    print("# ---- pc-relative / GOT 引用注释 ----")
    for idx, (addr, op) in enumerate(insns):
        handled = False
        m = re.match(r"ldr\s+r(\d+),\s*\[pc,\s*#(\d+)\]", op)
        if m:
            reg, imm = m.group(1), int(m.group(2))
            tgt = lib.resolve_ldr_pc(addr, imm, thumb)
            val = lib.read(tgt, 4)
            word = struct.unpack("<I", val)[0] if val else None
            note = ""
            if word is not None:
                strv = lib.is_string_like(word)
                gs = lib.got_sym(word)
                if strv:
                    note = "  ==> str %#x %r" % (word, strv[:70])
                elif gs:
                    note = "  ==> GOT[%#x] reloc=%s type=%d symval=%s" % (
                        word, gs[0], gs[1], hex(gs[2]) if gs[2] else "-")
                else:
                    note = "  ==> word %#x (%d / %.7g f)" % (
                        word, word, struct.unpack("<f", struct.pack("<I", word))[0])
                # ldr+add pc 惯例：下一条是 add rX, pc
                if idx + 1 < len(insns):
                    a2, o2 = insns[idx + 1]
                    if re.match(r"add\s+r%d,\s*pc" % int(reg), o2):
                        note += "   [+ add r%s,pc]" % reg
            print("  %#010x  %-34s pool@%#x word=%s%s" % (
                addr, op, tgt, hex(word) if word is not None else "?", note))
            handled = True
        m = re.match(r"addw\s+r(\d+),\s*pc,\s*#(\d+)", op)
        if m:
            tgt = ((addr + 4) & ~3) + int(m.group(2)) if thumb else (addr + 8) + int(m.group(2))
            note = ""
            b4 = lib.read(tgt, 4)
            if b4:
                w, = struct.unpack("<I", b4)
                note = " -> word %#x" % w
            s2 = lib.sym_at(tgt)
            if s2:
                note += " (in %s)" % s2["name"]
            print("  %#010x  %-34s -> %#x%s" % (addr, op, tgt, note))
            handled = True
        m = re.match(r"adr(?:\.[wn])?\s+r(\d+),\s*(0x[0-9a-f]+)", op)
        if m:
            print("  %#010x  %-34s -> %s" % (addr, op, m.group(2)))
    return txt


# --------------------------------------------------------------------------
def main():
    if len(sys.argv) < 3:
        print(__doc__)
        return 1
    cmd = sys.argv[1]
    if cmd == "ioctl":
        c = int(sys.argv[2], 0)
        print("_IOC(%#x): dir=%d size=%d type=%r(%#x) nr=%d" % (
            c, (c >> 30) & 3, (c >> 16) & 0x3FFF,
            chr((c >> 8) & 0xFF), (c >> 8) & 0xFF, c & 0xFF))
        names = {0: "NONE", 1: "WRITE(_IOW)", 2: "READ(_IOR)", 3: "READ|WRITE(_IOWR)"}
        print("  语义: %s" % names[(c >> 30) & 3])
        return 0

    lib = Elf32(sys.argv[2])

    if cmd == "sec":
        for s in lib.sections:
            print("%-18s type=%-2d addr=%#010x off=%#08x size=%#x" % (
                s["name"], s["type"], s["addr"], s["offset"], s["size"]))
    elif cmd == "sym":
        pat = sys.argv[3] if len(sys.argv) > 3 else "."
        for s in lib.find_syms(pat):
            print("%-4d %#010x size=%-6d %-7s %s" % (
                s["i"], s["addr"], s["size"],
                "THUMB" if s["is_thumb"] else ("ARM" if s["type"] == 2 else "OBJ"),
                s["name"]))
    elif cmd == "str":
        pat = re.compile(sys.argv[3], re.I)
        sec = lib.sect(".rodata")
        blob = lib.data[sec["offset"]:sec["offset"] + sec["size"]]
        base = sec["addr"]
        for m in re.finditer(rb"[\x20-\x7e]{3,}", blob):
            t = m.group(0).decode("latin1")
            if pat.search(t):
                print("%#010x  %r" % (base + m.start(), t))
    elif cmd == "dis":
        start = int(sys.argv[3], 0)
        stop = int(sys.argv[4], 0)
        thumb = None
        if len(sys.argv) > 5:
            thumb = sys.argv[5].lower() in ("thumb", "1", "true")
        annotate(lib, start, stop, thumb)
    elif cmd == "at":
        a = int(sys.argv[3], 0)
        n = int(sys.argv[4]) if len(sys.argv) > 4 else 16
        b = lib.read(a, n)
        print("%#x: %s" % (a, b.hex()))
        for i in range(0, n, 4):
            if i + 4 <= len(b):
                w, = struct.unpack_from("<I", b, i)
                f, = struct.unpack_from("<f", b, i)
                print("  +%-3d %#010x  u32=%-12d f32=%.8g" % (i, w, w, f))
    elif cmd == "xref":
        # 扫 .text 里的 ldr pc-relative，找指向目标地址的
        want = int(sys.argv[3], 0)
        txt = subprocess.run([OBJDUMP, "-d", "--section=.text", lib.path],
                             capture_output=True, text=True).stdout
        line_re = re.compile(r"^\s*([0-9a-f]+):\s+([0-9a-f]{8})\s+(.*)$")
        for ln in txt.splitlines():
            m = line_re.match(ln)
            if not m:
                continue
            addr = int(m.group(1), 16)
            op = m.group(3)
            mm = re.match(r"ldr\s+r(\d+),\s*\[pc,\s*#(\d+)\]\s*@\s*(0x[0-9a-f]+)", op)
            if not mm:
                continue
            for thumb in (False, True):
                tgt = lib.resolve_ldr_pc(addr, int(mm.group(2)), thumb)
                v = lib.read(tgt, 4)
                if v and struct.unpack("<I", v)[0] == want:
                    s = lib.sym_at(addr)
                    print("%#010x (%s) -> %#x   [%s]" % (
                        addr, "thumb" if thumb else "arm", tgt,
                        s["name"] if s else "-"))
    elif cmd == "got":
        slot = int(sys.argv[3], 0)
        gs = lib.got_sym(slot)
        print("GOT %#x: reloc=%s" % (slot, gs))
        v = lib.got_value(slot)
        print("        static value=%#x" % (v or 0))
        for s in lib.syms():
            if v and s["addr"] == v:
                print("        -> sym %s (size=%d)" % (s["name"], s["size"]))
    else:
        print(__doc__)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
