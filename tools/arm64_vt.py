#!/usr/bin/env python3
"""ARM64 vtable 解析：把 _ZTV<Class> 的虚函数项解析成符号名。

背景：Itanium C++ ABI 里对象的 vptr 指向 vtable+16（前两项是 offset-to-top 与 typeinfo），
所以 `ldr x8,[obj]; ldr x8,[x8,#N]; blr x8` 中的 N 对应的实际表项是 vtable 符号 + 16 + N。

用法：
  arm64_vt.py <lib.so> <mangled_vtable_sym|demangled子串> [起始偏移 ...]
  例：arm64_vt.py libvrsdk.so _ZTV17VRRenderWalleImpl 80
"""
import re
import struct
import subprocess
import sys


def relocs(path):
    """用 gobjdump -R 拿动态重定位（含解析好的符号名）"""
    out = subprocess.run(["gobjdump", "-R", path], capture_output=True, text=True).stdout
    tbl = {}
    for L in out.splitlines():
        m = re.match(r"^([0-9a-f]{16})\s+(\S+)\s+(.*)$", L.strip())
        if m:
            tbl[int(m.group(1), 16)] = (m.group(2), m.group(3).strip())
    return tbl


def symtab(path):
    out = subprocess.run(["readelf", "--dyn-syms", "-W", path], capture_output=True, text=True).stdout
    by_addr, by_name = {}, {}
    for L in out.splitlines():
        p = L.split()
        if len(p) >= 8 and re.match(r"^[0-9a-f]{16}$", p[1]):
            addr, name = int(p[1], 16), p[7]
            by_addr[addr] = name
            by_name.setdefault(name, addr)
    return by_addr, by_name


def clean(n):
    return n.replace("@@Base", "").replace("@Base", "")


def main():
    path, want = sys.argv[1], sys.argv[2]
    idxs = [int(x) for x in sys.argv[3:]] or [0]
    by_addr, by_name = symtab(path)
    rl = relocs(path)

    vname = want if want.startswith("_ZTV") else None
    if vname is None:
        cands = [n for n in by_name if n.startswith("_ZTV") and want in n]
        if not cands:
            print("找不到 vtable，包含 '%s' 的候选项：" % want)
            for n in sorted(by_name):
                if n.startswith("_ZTV") and want.lower() in n.lower():
                    print("   ", n)
            return
        vname = cands[0]
        print("匹配到 %s" % vname)

    base = by_name.get(vname)
    if base is None:
        print("vtable 符号不在 .dynsym：", vname)
        return
    print("=== %s @ 0x%x ===" % (vname, base))
    for off in idxs:
        a = base + 16 + off          # vptr 相对偏移 → 表项地址
        raw = rl.get(a)
        val = by_addr.get(a)
        # 有些项是 RELATIVE，需要从 readelf -r 里拿 addend
        add = None
        if raw and raw[0] == "R_AARCH64_RELATIVE":
            m = re.search(r"\+0x([0-9a-f]+)", raw[1])
            if m:
                add = int(m.group(1), 16)
        target = None
        nm = None
        if raw and not raw[0].startswith("R_AARCH64_RELATIVE"):
            nm = clean(raw[1])
        elif add is not None:
            target = add
            nm = by_addr.get(add)
            if nm is None:
                # 猜最近的符号
                near = [(abs(addr - add), n) for addr, n in by_addr.items() if n.startswith("_ZN")]
                if near:
                    d, n = min(near)
                    nm = "%s+0x%x" % (n, add - (add - d)) if d else n
        print("  vptr+%-4d (表项 0x%x) -> %s%s" % (
            off, a, nm or "?", "  [0x%x]" % target if target else ""))


if __name__ == "__main__":
    main()
