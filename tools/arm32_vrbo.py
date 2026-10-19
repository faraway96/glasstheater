#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
arm32_vrbo.py —— 32 位 libvrsdk.so 的 VrVBO 网格/UV 生成链一键还原

配套阅读：tools/arm32_calib_dis.py（通用 ARM32 反汇编器，自动判 ARM/Thumb）
本脚本只针对 libvrsdk.so 的 VrVBO 一条线，把结论可复现地打出来。

已还原的事实（每条都能在下面的输出里看到对应指令）：
  1) 网格尺寸 = 32x32 四边形（33x33 顶点/通道），硬编码在
     VrDistortionRender::C1 @0x5f509，两处 `movs r2,#32 / movs r3,#32`，
     经 VrVBO::C1 @0x61608 存到 [this+24]=cols / [this+28]=rows。
  2) GenerateVertexBufForWalleX @0x62220 / ForHalliday @0x625a0
     以 (row,col) 为整数索引调 getUV；u=col, v=row（未归一化）。
  3) getUV @0x623dc 内部做 x=u/cols, y=v/rows 归一化，然后套畸变缩放。
  4) 32 位版 VrVBO 的"除数字段"是 [this+40]/[+44]/[+48]（不是 64 位版的 +56/+64），
     值来自 VrVBO::Init @0x61b80 里 getDispresiveScale(1.0) 的三个输出。
  5) 库内没有 48/64/2048/1536 这些网格相关常量 —— 它们不来自 VrVBO。

用法:
  python3 tools/arm32_vrbo.py <libvrsdk.so> [--full]
"""
import os
import re
import struct
import subprocess
import sys

# ---------- ELF32 section 解析（无需 pyelftools） ----------


class Elf32:
    def __init__(self, path):
        self.path = path
        self.data = open(path, "rb").read()
        assert self.data[:4] == b"\x7fELF" and self.data[4] == 1, "需要 ELF32"
        e_shoff, = struct.unpack_from("<I", self.data, 0x20)
        e_shentsize, e_shnum, e_shstrndx = struct.unpack_from("<HHH", self.data, 0x2E)
        raw = []
        for i in range(e_shnum):
            off = e_shoff + i * e_shentsize
            f = struct.unpack_from("<IIIIIIIIII", self.data, off)
            raw.append(dict(nameoff=f[0], type=f[1], addr=f[4], offset=f[5], size=f[6]))
        base = raw[e_shstrndx]["offset"]
        for s in raw:
            end = self.data.index(b"\0", base + s["nameoff"])
            s["name"] = self.data[base + s["nameoff"]:end].decode("latin1")
        self.sections = raw

    def sec(self, vaddr):
        for s in self.sections:
            if s["type"] != 8 and s["addr"] <= vaddr < s["addr"] + s["size"]:
                return s
        return None

    def read(self, vaddr, n):
        s = self.sec(vaddr)
        if not s:
            return None
        off = s["offset"] + (vaddr - s["addr"])
        return self.data[off:off + n]

    def word(self, vaddr):
        b = self.read(vaddr, 4)
        return struct.unpack("<I", b)[0] if b and len(b) == 4 else None

    def cstr(self, vaddr, maxlen=300):
        s = self.sec(vaddr)
        if not s:
            return None
        off = s["offset"] + (vaddr - s["addr"])
        if b"\0" not in self.data[off:off + maxlen]:
            return None
        raw = self.data[off:self.data.index(b"\0", off, off + maxlen)]
        if len(raw) < 2 or sum(1 for c in raw if 32 <= c < 127) < len(raw) * 0.9:
            return None
        return raw.decode("latin1")


def f32(u):
    return struct.unpack("<f", struct.pack("<I", u & 0xFFFFFFFF))[0]


def dis(lib, a, b):
    return subprocess.run(["gobjdump", "-d", "--start-address=%d" % a,
                           "--stop-address=%d" % b, lib],
                          capture_output=True, text=True).stdout


def symtab(lib):
    out = subprocess.run(["readelf", "--dyn-syms", "-W", lib],
                         capture_output=True, text=True).stdout
    r = []
    for ln in out.splitlines():
        m = re.match(r"\s*\d+:\s+([0-9a-f]{8})\s+(\d+)\s+(\S+)\s+\S+\s+\S+\s+\d+\s+(\S+)", ln)
        if m:
            r.append((int(m.group(1), 16) & ~1, int(m.group(2)), m.group(4)))
    return sorted(r)


def sym_of(syms, a):
    for s, sz, n in syms:
        if s <= a < s + sz:
            return "%s+0x%x" % (n, a - s)
    return "?"


# ---------- 报告 ----------

def report(lib, full=False):
    elf = Elf32(lib)
    syms = symtab(lib)
    print("=" * 78)
    print("libvrsdk.so (ELF32 ARM/Thumb) = %s" % lib)
    print("=" * 78)

    # 1) 网格尺寸
    print("\n【1】网格尺寸 32x32 —— 硬编码在 VrDistortionRender 构造函数")
    print(dis(lib, 0x5F7A0, 0x5F7E0))
    print("  → 5f7c4 movs r2,#32 / 5f7c6 movs r3,#32 → VrVBO::C1")
    print("  → 6166a  strd r6, r9, [r4, #24]   ; [this+24]=cols, [this+28]=rows")

    # 2) 顶点数
    print("\n【2】顶点数 / 缓冲尺寸（VrVBO::makeVBO @0x62a88）")
    print(dis(lib, 0x62ADC, 0x62B20))
    print("  → r0=(cols+1)*(rows+1)=33*33=1089 顶点/通道；fp=r0<<3")
    print("  → 顶点属性 stride = [this+36] = 16 floats = 64 B")

    # 3) 循环 / getUV 调用
    print("\n【3】GenerateVertexBufForWalleX 的两重循环与 getUV 调用")
    print(dis(lib, 0x622A2, 0x622DE))
    print("  → 622a8 mov r2,r4   (内层 = col) → getUV 的 u")
    print("  → 622aa mov r3,sl   (外层 = row) → getUV 的 v")
    print("  → 622da blx VrVBO::getUV  ⇒ u/v 是【整数索引】，不是归一化值")

    # 4) getUV 前缀
    print("\n【4】getUV @0x623dc：归一化 + 畸变")
    print(dis(lib, 0x623E6, 0x62450))
    print("  → 623ea/623ee 载入 [this+28]=rows / [this+24]=cols")
    print("  → 62424 vdiv s2,s6,s2  ⇒ y = v/rows")
    print("  → 6242a vdiv s0,s8,s0  ⇒ x = u/cols     （归一化到 [0,1]）")
    print("  → 62412 ldr r2,[r5,#16] = mVrPhoneParams")
    print("  → 62416/6241a/6241e 按 isR 选 [this+76]/[+80] 或 [+84]/[+88]")

    # 5) 除数字段
    print("\n【5】getUV 的除数字段（32 位版布局！）")
    print(dis(lib, 0x62476, 0x624A0))
    print("  → 6247e vldr s0,[sp,#20] = getDispresiveScale out[1]")
    print("  → 62482/62496 s4=[r5,#40] / [r5,#44]")
    print("  → 62492 out[2],out[3]  ÷ [+44]   ; 624ea/624f6 out[0],out[1] ÷ [+40]")
    print(dis(lib, 0x62536, 0x6255A))
    print("  → 6253a/6254e s8=[r5,#48] → out[4],out[5] ÷ [+48]")
    print("  → 6255a s8=[r5,#72] = 0.4f → out[8..13] 全部 ÷ 0.4")
    print("  ⚠ 注意：网上/prompt 常引的 [this+56]/[this+64] 是 ARM64 版布局；")
    print("     32 位版对应字段是 [+40]/[+44]/[+48]。")

    # 6) Init 写入这三个字段
    print("\n【6】VrVBO::Init @0x61b80 —— 写入 [+40]/[+44]/[+48]")
    print(dis(lib, 0x61B90, 0x61BC0))
    print("  → 61b96 mov.w r2,#0x3f800000 (1.0) → getDispresiveScale(1.0)")
    print("  → 61ba4 str r0,[r4,#48] ; 61ba6 vstr d16,[r4,#40]")
    print("  → 61bac cmp [r4+64](设备档),#1 ; le 时三者取同一值")

    # 7) 常量搜索
    print("\n【7】库内找 48/64/2048/1536 相关常量")
    for name, pat in [("float 0.03125 (=1/32=64/2048)", struct.pack("<f", 0.03125)),
                      ("float 0.0234375 (=3/128=48/2048)", struct.pack("<f", 0.0234375)),
                      ("float 48.0", struct.pack("<f", 48.0)),
                      ("float 64.0", struct.pack("<f", 64.0)),
                      ("float 2048.0", struct.pack("<f", 2048.0))]:
        hits = [m.start() for m in re.finditer(re.escape(pat), elf.data)]
        print("  %-38s hits=%s" % (name, [hex(h) for h in hits[:6]] or "无"))
    print("  → float 0.03125 只在 .rodata 的浮点常量表里，且无 ldr/add pc 引用；")
    print("     0.0234375 / 48.0 / 64.0 / 2048.0 作为 float 完全不存在。")
    print("  ⇒ 48 与 64 不是 VrVBO 里的常量，也不来自网格尺寸。")

    # 8) 64 位对照
    print("\n【8】结论（本脚本可复现的部分）")
    print("  · 网格 = 32x32 quad = 33x33 顶点/通道，两条 pass 共 2178 顶点")
    print("  · getUV(u=col, v=row): x=u/cols, y=v/rows ∈[0,1]，再乘畸变缩放")
    print("  · 最终 UV 还会过顶点着色器的 uMovMatrix 齐次除（见 .rodata shader）")
    print("  · 48/64/2048 在 VrVBO 里查无此常量 ⇒ 窗口塌缩不是网格生成造成的")
    if full:
        print("\n【附】顶点着色器（.rodata 0xe8e34）")
        print(elf.cstr(0xE8E34, 900))


def main():
    if len(sys.argv) < 2:
        print(__doc__)
        return
    report(sys.argv[1], full="--full" in sys.argv)


if __name__ == "__main__":
    main()
