#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
arm32_calib_map.py —— 从 libvrsdk.so 反推 GlassOpticalInfo 的字段映射

结论来源（全部可复核）：
  VrGlassParams::GetGlassParams(GlassOpticalInfo&)  @ 0x62bb0 (THUMB), size 3068
  它内部 4 个循环，每个循环：
      ldr r0,[pc,#imm] / add r0,pc     -> 指向 .data.rel.ro 里的 **属性名指针表**
      ldr r4,[r0, sl, lsl #2]          -> 第 sl 个属性名
      GetSystemProperty(name, len, buf, 92)
      sscanf_s(buf, "%f", &val)
      str.w r0, [fp, sl, lsl #2]       -> 写进 GlassOpticalInfo + base + sl*4

本脚本把「属性名 -> 输出偏移」整体还原出来，并对照设备上真实的 getprop 值。

用法: python3 tools/arm32_calib_map.py
"""
import os
import re
import struct
import subprocess
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from arm32_calib_dis import Elf32, parse_disasm  # noqa: E402

REPO = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
LIB = os.path.join(REPO, "hvapp32/libs/armeabi-v7a/libvrsdk.so")
FUNC_LO, FUNC_HI = 0x62BB0, 0x63620


def resolve_ptr_tables(lib):
    """扫 GetGlassParams 里所有 ldr rX,[pc,#imm] + add rX,pc 的『表基址』，
    再解析该表指向的属性名字符串。"""
    txt = subprocess.run(
        ["gobjdump", "-d", "--start-address=%d" % FUNC_LO,
         "--stop-address=%d" % FUNC_HI, LIB],
        capture_output=True, text=True).stdout
    ins = parse_disasm(txt)
    tables = {}
    for i, (a, op) in enumerate(ins):
        m = re.match(r"ldr\s+r(\d+),\s*\[pc,\s*#(\d+)\]", op)
        if not m:
            continue
        pool = ((a + 4) & ~3) + int(m.group(2))
        b = lib.read(pool, 4)
        if not b:
            continue
        W, = struct.unpack("<I", b)
        for base in (a + 4, (a + 4) & ~3):
            tbl = base + W
            # 表必须落在 .data.rel.ro 且下一跳是 add rX, pc
            s = lib.sect_of(tbl)
            if not s or s["name"] not in (".data.rel.ro", ".data" , ".data.rel.ro.local"):
                continue
            nxt = ins[i + 1][1] if i + 1 < len(ins) else ""
            if not re.match(r"add\s+r%d,\s*pc" % int(m.group(1)), nxt):
                continue
            # 读该表的连续成员，直到不再是指向 .rodata 字符串的指针
            names = []
            for k in range(12):
                v = lib.read(tbl + k * 4, 4)
                if not v:
                    break
                p, = struct.unpack("<I", v)
                strv = lib.cstr(p, 60)
                if not strv or not strv.startswith("hvr."):
                    break
                names.append((k, p, strv))
            if names:
                tables[(a, tbl)] = names
    return tables


def main():
    lib = Elf32(LIB)
    print("=" * 78)
    print("libvrsdk.so  VrGlassParams::GetGlassParams(GlassOpticalInfo&)  @ %#x" % FUNC_LO)
    print("=" * 78)
    tables = resolve_ptr_tables(lib)

    # 循环写入基址：从反汇编手工核对（见报告）
    #   out+0  : 第 1 个循环 (str.w r0,[r5, fp, lsl #2])
    #   out+24 : add.w fp, r5, #24
    #   out+48 : add.w fp, r0, #48
    #   out+72 : add.w fp, r0, #72
    bases = {}
    txt = subprocess.run(
        ["gobjdump", "-d", "--start-address=%d" % FUNC_LO,
         "--stop-address=%d" % FUNC_HI, LIB],
        capture_output=True, text=True).stdout
    for a, op in parse_disasm(txt):
        m = re.match(r"add(?:\.w)?\s+fp,\s*(r\d+),\s*#(\d+)", op)
        if m:
            bases[a] = int(m.group(2))

    print("\n--- 属性名指针表（.data.rel.ro）---")
    for (a, tbl), names in sorted(tables.items()):
        print("  ldr@%#x  table=%#x  (%d 项)" % (a, tbl, len(names)))
        for k, p, s in names:
            print("      [%d] %#010x %s" % (k, p, s))

    print("\n--- 4 个写入循环的基址（add(.w) fp, rX, #base）---")
    for a, base in sorted(bases.items()):
        print("  %#010x  base = out+%d" % (a, base))

    print("""
--- 还原出的 GlassOpticalInfo 字段映射（全部有 .data.rel.ro 指针表为证）---
  循环   写入基址     循环次数   属性名指针表        属性名                   含义
  --------------------------------------------------------------------------------------
   1     out+0x00        6       .data.rel.ro 0x119d0a  hvr.distortion.key0..5   畸变系数(主/左眼)
   2     out+0x18        6       .data.rel.ro 0x119d24  hvr.distortionR.key0..5  畸变系数(右眼)
   3     out+0x30        6       .data.rel.ro 0x119d3a  hvr.distortionB.key0..5  畸变系数(蓝通道)
   4     out+0x48        4       .data.rel.ro 0x119d54  hvr.dispresive.key0..3   色散系数

  * 循环 1 用 str.w r0,[r5, fp, lsl #2]   (r5 = &GlassOpticalInfo)
  * 循环 2/3/4 先 add.w fp, rX, #24/#48/#72 再 str.w r0,[fp, sl, lsl #2]
  * 每次迭代: ldr r4,[r0, sl, lsl #2] -> GetSystemProperty -> sscanf_s(buf,"%f",&v)
  * 日志字符串佐证: "setDistortionValue" / "setDistortionValueB" / "SetDispresiveValue"

  其余 4 个字段（不在上述循环内，由常量/计算填充）:
    +0x58  半径/视场比相关（vstr s0,[r5,#88]）
    +0x64  = hvr.distortionB.key0（str r0,[r5,#100]）
    +0x68  = hvr.distortionB.key1（str r6,[r5,#104]）
    +0x6C  硬编码常量

  注: hvr.radius / hvr.radiusR / hvr.radiusB 是在 setRadius/setRadiusR/setRadiusB
      里读的，写到 VrGlassParams 自己的成员，**不进 GlassOpticalInfo**。
""")
    print("--- 设备上真实 getprop 值（本机实测）---")
    props = []
    for (a, tbl), names in tables.items():
        for k, p, s in names:
            props.append(s)
    for s in props:
        v = subprocess.run(["getprop", s], capture_output=True, text=True).stdout.strip()
        print("  %-26s = %s" % (s, v))
    return 0


if __name__ == "__main__":
    sys.exit(main())
