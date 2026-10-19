#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
arm32_pool.py —— ARM32 (Thumb-2) 字面量池 / 常量解析器

用途：libvrsdk.so 这类 32 位库大量使用
    ldr  rN, [pc, #imm]      ; 取字面量 W（= 目标地址相对值）
    add  rN, pc              ; 再加当前 pc
来拼出 rodata 地址（PIC 惯用法）。要还原「这行日志/常量是哪个」必须把两步合起来算。

本脚本：
  1) 解析 ELF32 的 section 头（无需 pyelftools）
  2) 反汇编指定范围（调用 gobjdump，缩略名/符号都不要，只要地址+字节）
  3) 识别 `ldr rX, [pc, #imm]` 紧跟 `add rX, pc` 的配对，
     按 ARM Thumb 语义算 pc = (该指令地址 + 4) & ~3，
     目标字面量地址 T = pc + W，再把 T 处按 rX 的用途分类：
       - T 落在 .rodata 且像 C 字符串 -> 打印字符串
       - 否则打印 4/8 字节原始值（float / double / int）
  4) 也单独导出「给定地址处 4 字节浮点/整数」的查询

用法:
  python3 tools/arm32_pool.py <lib.so> <start_hex> <end_hex> [--raw]
  python3 tools/arm32_pool.py <lib.so> --at 0x62e64 [--len 64]
  python3 tools/arm32_pool.py <lib.so> --findstr 0x1015dc     # 谁引用了这个 rodata 串

要点（ARM32 特有）:
  * pc 一定是 4 字节对齐后的 (addr+4)  （Thumb 下 pc = 当前指令 + 4）
  * 函数符号表里 st_value 的最低位是 Thumb 标志位：真实地址 = value & ~1
    （这是本次踩到的坑：vrsdk.so 的 dynsym 里 VrVBO::getUV 是 0x623dd，真地址 0x623dc）
"""
import os
import re
import struct
import subprocess
import sys

OBJDUMP = os.environ.get("GOB JDUMP", "gobjdump")


class Elf32:
    def __init__(self, path):
        self.path = path
        self.data = open(path, "rb").read()
        assert self.data[:4] == b"\x7fELF", "not ELF"
        assert self.data[4] == 1, "not ELF32"
        e_shoff, = struct.unpack_from("<I", self.data, 0x20)
        e_shentsize, e_shnum, e_shstrndx = struct.unpack_from("<HHH", self.data, 0x2E)
        raw = []
        for i in range(e_shnum):
            off = e_shoff + i * e_shentsize
            name, typ, flags, addr, offset, size, link, info, align, entsize = \
                struct.unpack_from("<IIIIIIIIII", self.data, off)
            raw.append(dict(nameoff=name, type=typ, flags=flags, addr=addr,
                            offset=offset, size=size, entsize=entsize))
        shstr = raw[e_shstrndx]
        base = shstr["offset"]
        for s in raw:
            end = self.data.index(b"\0", base + s["nameoff"])
            s["name"] = self.data[base + s["nameoff"]:end].decode("latin1")
        self.sections = raw

    def section_of(self, vaddr):
        for s in self.sections:
            if s["type"] != 8 and s["addr"] <= vaddr < s["addr"] + s["size"]:
                return s
        return None

    def read(self, vaddr, n):
        s = self.section_of(vaddr)
        if not s:
            return None
        off = s["offset"] + (vaddr - s["addr"])
        return self.data[off:off + n]

    def cstr(self, vaddr, maxlen=400):
        s = self.section_of(vaddr)
        if not s or s["name"] not in (".rodata", ".data.rel.ro", ".data",
                                      ".data.rel.ro.local"):
            return None
        off = s["offset"] + (vaddr - s["addr"])
        end = self.data.index(b"\0", off, off + maxlen + 1) if b"\0" in self.data[off:off + maxlen + 1] else -1
        if end < 0:
            return None
        raw = self.data[off:end]
        if len(raw) < 2:
            return None
        printable = sum(1 for c in raw if 32 <= c < 127 or c in (9, 10, 13))
        if printable < len(raw) * 0.9:
            return None
        return raw.decode("latin1")


def f32(u):
    return struct.unpack("<f", struct.pack("<I", u & 0xFFFFFFFF))[0]


def f64(u):
    return struct.unpack("<d", struct.pack("<Q", u & 0xFFFFFFFFFFFFFFFF))[0]


LDR_PC = re.compile(
    r"^\s*([0-9a-f]+):\s+([0-9a-f ]{8})\s+ldr(?:\.w)?\s+(r\d+|ip|sl|fp|sp)\s*,\s*\[pc,\s*#(\d+)\]\s*(?:@\s*\(([0-9a-f]+)\))?")
ADD_PC = re.compile(
    r"^\s*([0-9a-f]+):\s+([0-9a-f ]{8})\s+add(?:\.w)?\s+(r\d+|ip|sl|fp|sp)\s*,\s*pc")


def disasm(lib, start, stop):
    out = subprocess.run(
        ["gobjdump", "-d", "--start-address=%d" % start, "--stop-address=%d" % stop, lib],
        capture_output=True, text=True).stdout
    return out.splitlines()


def pairs(lib, start, stop, elf=None):
    """返回 [(ldr_addr, reg, pool_addr, add_addr, delta, target_addr)]

    Thumb PIC 惯用法：
        ldr rX, [pc, #imm]   ; rX = *(pool) = delta（PC 相对增量，不是地址）
        add rX, pc           ; target = delta + ((add_addr + 4) & ~3)
    优先采用 objdump 注释里的 pool 地址（最可靠），否则自己算。
    很多场合第二句是 add.w / 交错出现，这里允许中间夹 1 条无关指令。
    """
    if elf is None:
        elf = Elf32(lib)
    lines = disasm(lib, start, stop)
    res = []
    pending = {}
    for ln in lines:
        m = LDR_PC.match(ln)
        if m:
            a = int(m.group(1), 16)
            if m.group(5):
                pool = int(m.group(5), 16)
            else:
                pool = ((a + 4) & ~3) + int(m.group(4))
            delta = load_word(elf, pool)
            pending[m.group(3)] = (a, pool, delta, 0)
            continue
        m = ADD_PC.match(ln)
        if m and m.group(3) in pending:
            lda, pool, delta, _ = pending.pop(m.group(3))
            a = int(m.group(1), 16)
            pc_add = (a + 4) & ~3
            res.append((lda, m.group(3), pool, a, delta,
                        None if delta is None else (delta + pc_add) & 0xFFFFFFFF))
            continue
        for k in list(pending):
            lda, pool, delta, n = pending[k]
            if n >= 1:
                del pending[k]
            else:
                pending[k] = (lda, pool, delta, n + 1)
    return res


def load_word(elf, waddr):
    b = elf.read(waddr, 4)
    if not b or len(b) < 4:
        return None
    return struct.unpack("<I", b)[0]


def show_pairs(lib, start, stop):
    elf = Elf32(lib)
    out = []
    for (lda, reg, waddr) in pairs(lib, start, stop):
        w = load_word(elf, waddr)
        if w is None:
            out.append((lda, reg, waddr, None, None))
            continue
        # 字面量存放的是「相对偏移」还是 4 字节常量，需看上下文；
        # 这里同时给出两种解释
        # 1) 作为 rodata 字符串地址：W 本身
        s1 = elf.cstr(w)
        # 2) 作为相对偏移：base = 该 add 指令地址
        out.append((lda, reg, waddr, w, s1))
    return out


def cmd_range(lib, start, stop):
    elf = Elf32(lib)
    print("# 扫描 %s  [0x%x, 0x%x)" % (lib, start, stop))
    print("# ldr@addr  reg  pool@addr  word      -> 若 word 是字符串地址则显示")
    for (lda, reg, waddr, w, s1) in show_pairs(lib, start, stop):
        line = "  ldr@%06x %-3s pool@%06x  word=0x%08x" % (lda, reg, waddr, w or 0)
        if s1:
            line += "  str=%r" % (s1[:110],)
        else:
            line += "  f32=%.6g  int=%d" % (f32(w or 0), w or 0)
        print(line)


def cmd_at(lib, addr, n=64):
    elf = Elf32(lib)
    sec = elf.section_of(addr)
    print("addr=0x%x section=%s" % (addr, sec["name"] if sec else "?"))
    b = elf.read(addr, n)
    if not b:
        print("  不可读")
        return
    for i in range(0, len(b) - 3, 4):
        u, = struct.unpack_from("<I", b, i)
        s = elf.cstr(addr + i)
        tag = ("  str=%r" % s[:100]) if s else ""
        print("  +%02x  0x%08x  f32=%-14.6g int=%-12d%s" % (i, u, f32(u), u, tag))


def cmd_findstr(lib, target, span=(0x42390, 0xcf3fc)):
    """在 .text 里找哪些函数的字面量池引用了 target 地址"""
    elf = Elf32(lib)
    hits = []
    for (lda, reg, waddr) in pairs(lib, span[0], span[1]):
        w = load_word(elf, waddr)
        if w == target:
            hits.append(lda)
    if not hits:
        print("未找到引用 0x%x 的 ldr/add pc 对" % target)
    for h in hits:
        print("  引用点 ldr@0x%06x" % h)


def main():
    if len(sys.argv) < 3:
        print(__doc__)
        return
    lib = sys.argv[1]
    if sys.argv[2] == "--at":
        cmd_at(lib, int(sys.argv[3], 16), int(sys.argv[5]) if len(sys.argv) > 5 else 64)
    elif sys.argv[2] == "--findstr":
        cmd_findstr(lib, int(sys.argv[3], 16))
    else:
        cmd_range(lib, int(sys.argv[2], 16), int(sys.argv[3], 16))


if __name__ == "__main__":
    main()
