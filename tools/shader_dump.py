#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""shader_dump.py —— 把 ELF 里所有 GLSL 源码段原样导出（按 #version 切分）。

libvrsdk 把着色器以明文存在 .rodata，用 \0 分隔。本脚本只认"像 GLSL"的串，
把它们按出现顺序列出，方便确认到底有几套 program、各自吃哪些 attribute。
"""
import re
import struct
import sys


def load(path):
    d = open(path, 'rb').read()
    e_shoff, = struct.unpack_from('<I', d, 0x20)
    e_shentsize, e_shnum, e_shstrndx = struct.unpack_from('<HHH', d, 0x2E)
    secs = []
    for i in range(e_shnum):
        o = e_shoff + i * e_shentsize
        nm, ty, fl, ad, off, sz = struct.unpack_from('<IIIIII', d, o)
        secs.append((nm, ad, off, sz))
    _, shstr_ad, shstr_off, _ = secs[e_shstrndx]
    shstr = d[shstr_off:]

    def name(no):
        e = shstr.index(b'\0', no)
        return shstr[no:e].decode()
    out = {}
    for nm, ad, off, sz in secs:
        out[name(nm)] = (ad, off, sz)
    return d, out


def main():
    path = sys.argv[1]
    d, secs = load(path)
    ad, off, sz = secs['.rodata']
    blob = d[off:off + sz]

    # GLSL 关键字
    hits = []
    for m in re.finditer(rb'#version[0-9a-zA-Z .]*\n', blob):
        start = m.start()
        # 向后取到 \0
        end = blob.index(b'\0', start)
        src = blob[start:end]
        if b'gl_Position' in src or b'gl_FragColor' in src or b'out ' in src:
            hits.append((ad + start, src))

    print('共找到 %d 段 GLSL（.rodata vaddr %s）' % (len(hits), hex(ad)))
    for va, src in hits:
        txt = src.decode('utf-8', 'replace')
        first = txt.split(chr(10))[0]
        # 归类
        kind = 'VERT' if 'gl_Position' in txt else 'FRAG'
        print('\n' + '=' * 72)
        print('@0x%x  %s  %s  (%d bytes)' % (va, kind, first[:50], len(src)))
        ins = re.findall(r'\bin\s+\w+\s+(\w+)', txt)
        attrs = re.findall(r'\battribute\s+\w+\s+(\w+)', txt)
        unis = re.findall(r'\buniform\s+\w+\s+(\w+)', txt)
        outs = re.findall(r'\bout\s+\w+\s+(\w+)', txt)
        if ins or attrs:
            print('  in/attr :', ','.join(ins + attrs))
        if unis:
            print('  uniform :', ','.join(unis))
        if outs:
            print('  out     :', ','.join(outs))


main()
