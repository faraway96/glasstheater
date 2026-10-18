#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""shader_show.py —— 打印 libvrsdk .rodata 里指定 vaddr 处的完整 GLSL 源码。

用法: python3 tools/shader_show.py <so> 0xe933b 0xe9656
"""
import struct
import sys


def sections(path):
    d = open(path, 'rb').read()
    e_shoff, = struct.unpack_from('<I', d, 0x20)
    e_shentsize, e_shnum, e_shstrndx = struct.unpack_from('<HHH', d, 0x2E)
    raw = []
    for i in range(e_shnum):
        o = e_shoff + i * e_shentsize
        nm, ty, fl, ad, off, sz = struct.unpack_from('<IIIIII', d, o)
        raw.append((nm, ad, off, sz))
    _, _, shstr_off, _ = raw[e_shstrndx]
    shstr = d[shstr_off:]

    def name(no):
        e = shstr.index(b'\0', no)
        return shstr[no:e].decode()
    return d, {name(nm): (ad, off, sz) for nm, ad, off, sz in raw}


def read_cstr(d, off, sz, va_start, va):
    """从文件偏移读一个以 \0 结尾的串。"""
    p = off + (va - va_start)
    e = d.index(b'\0', p)
    return d[p:e].decode('utf-8', 'replace')


def main():
    path = sys.argv[1]
    d, secs = sections(path)
    ad, off, sz = secs['.rodata']
    for spec in sys.argv[2:]:
        va = int(spec, 0)
        print('=' * 74)
        print('@0x%x' % va)
        print('=' * 74)
        print(read_cstr(d, off, sz, ad, va))
        print()


main()
