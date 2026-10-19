#!/usr/bin/env python3
"""从 rsm.dis (objdump -d 文本) 抽函数体。用于探明厂商接收端期望的数据格式。

用法:
  python3 rsm_dis_dump.py <symbol子串|0x地址> [--full] [--grep 正则]
  python3 rsm_dis_dump.py --callers <0x地址>     # 谁调用了这个 PLT 桩
  python3 rsm_dis_dump.py --list <正则>          # 列出匹配的函数
"""
import re, sys

DIS = '/storage/emulated/0/Aicode/Vrglass/.work32/imu_re/rsm.dis'


def load():
    lines = open(DIS, encoding='utf-8', errors='replace').read().split('\n')
    funcs = []
    for i, l in enumerate(lines):
        m = re.match(r'^([0-9a-f]{8}) <([^>]+)>:', l)
        if m:
            funcs.append((i, int(m.group(1), 16), m.group(2)))
    return lines, funcs


def body(lines, funcs, idx):
    end = funcs[idx+1][0] if idx+1 < len(funcs) else len(lines)
    return lines[funcs[idx][0]:end]


def find_by_addr(funcs, addr):
    for k, (i, a, n) in enumerate(funcs):
        if a == addr:
            return k
    for k, (i, a, n) in enumerate(funcs):
        if a <= addr < a + 0x4000:
            return k
    return None


def main():
    lines, funcs = load()
    args = sys.argv[1:]
    if not args:
        print(__doc__)
        return

    if args[0] == '--list':
        pat = re.compile(args[1])
        for i, a, n in funcs:
            if pat.search(n) and '@plt' not in n:
                print(f"0x{a:06x}  {n}")
        return

    if args[0] == '--callers':
        target = int(args[1], 16)
        # 找 PLT 桩地址
        plt = None
        for i, a, n in funcs:
            if a == target and '@plt' in n:
                plt = target
                break
        out = []
        for k, (i, a, n) in enumerate(funcs):
            if '@plt' in n:
                continue
            for l in body(lines, funcs, k):
                if re.search(r'\bbl(?:x)?\s+%x\b' % target, l) or \
                   re.search(r'\bbl(?:x)?\s+0*%x\b' % target, l):
                    out.append((a, n))
                    break
        for a, n in sorted(set(out)):
            print(f"0x{a:06x}  {n}")
        return

    # 按符号或地址定位
    key = args[0]
    k = None
    if key.startswith('0x'):
        k = find_by_addr(funcs, int(key, 16))
    else:
        for kk, (i, a, n) in enumerate(funcs):
            if key in n and '@plt' not in n:
                k = kk
                break
    if k is None:
        print(f"未找到: {key}")
        return

    a, n = funcs[k][1], funcs[k][2]
    bl = body(lines, funcs, k)
    calls = sorted({m.group(1) for l in bl
                    for m in [re.search(r'bl(?:x)?\s+[0-9a-f]+ <([^>]+)>', l)] if m})
    print(f"=== 0x{a:06x}  {n}")
    print(f"行数={len(bl)}")
    print("调用:", ", ".join(calls)[:500])
    print('-' * 70)
    grep = None
    if '--grep' in args:
        grep = re.compile(args[args.index('--grep')+1])
    full = '--full' in args
    for l in bl:
        if full or not grep or grep.search(l):
            print(l)
        if not full and not grep and len(bl) > 120:
            pass


if __name__ == '__main__':
    main()
