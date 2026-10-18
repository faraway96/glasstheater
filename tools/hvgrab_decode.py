#!/usr/bin/env python3
"""hvgrab_decode.py —— 解析 libhvgrab 导出的原厂渲染链路参数（64B 定长记录）。

用法:
  python3 tools/hvgrab_decode.py .shots/grab.bin            # 摘要 + 关键参数
  python3 tools/hvgrab_decode.py .shots/grab.bin --json out.json
  python3 tools/hvgrab_decode.py .shots/grab.bin --uv out.csv  # 导出 UV 表
记录格式见 hvapp32/jni/hvgrab.c 顶部注释。
"""
import struct
import sys
import json
import collections

REC = 64
T_HELMET, T_GLASS48, T_SETDIST, T_UPDCONST = 1, 2, 3, 4
T_GETUV, T_MAT4, T_SCALAR, T_GPPARAMS, T_MARK = 5, 6, 7, 8, 9
T_DRAW = 12
NAMES = {1: 'HELMET', 2: 'GLASS48', 3: 'SETDIST', 4: 'UPDCONST', 5: 'GETUV',
         6: 'MAT4', 7: 'SCALAR', 8: 'GPPARAMS', 9: 'MARK', 12: 'DRAW'}
SEG2 = 0xA5A5


def f32(b, off):
    return struct.unpack_from('<f', b, off)[0]


def u32(b, off):
    return struct.unpack_from('<I', b, off)[0]


def load(path):
    d = open(path, 'rb').read()
    n = len(d) // REC
    out = []
    for i in range(n):
        r = d[i * REC:(i + 1) * REC]
        out.append((u32(r, 0), u32(r, 4), r[8:]))
    return out


def decode(recs):
    res = collections.defaultdict(list)
    for k, (t, seq, p) in enumerate(recs):
        if t == T_HELMET:
            res['helmet'].append({'seq': seq, 'f': [f32(p, 4 * i) for i in range(4)],
                                  'raw': p[:16].hex()})
        elif t == T_GLASS48:
            res['glass48'].append({'seq': seq, 'f': [f32(p, 4 * i) for i in range(12)],
                                   'raw': p[:48].hex()})
        elif t == T_SETDIST:
            res['setdist'].append({'seq': seq,
                                   'in': [f32(p, 4 * i) for i in range(4)],
                                   'c': [f32(p, 16 + 4 * i) for i in range(4)],
                                   'B': f32(p, 32), 'calls': u32(p, 36)})
        elif t == T_UPDCONST:
            res['updconst'].append({'seq': seq, 'phase': u32(p, 0),
                                    'f028': f32(p, 4), 'f02c': f32(p, 8), 'f030': f32(p, 12),
                                    'f034': f32(p, 16), 'f038': f32(p, 20), 'f03c': f32(p, 24),
                                    's18': f32(p, 28), 'p0c': f32(p, 32), 'p14': f32(p, 36),
                                    'sel': u32(p, 40), 'q74': u32(p, 44),
                                    'B': f32(p, 48), 'q68': f32(p, 52)})
        elif t == T_GPPARAMS:
            res['gpparams'].append({'seq': seq, 'raw': p[:56].hex()})
        elif t == T_GETUV:
            res['getuv'].append({'seq': seq, 'out': [f32(p, 4 * i) for i in range(12)],
                                 'u': u32(p, 48), 'v': u32(p, 52)})
        elif t == T_MAT4:
            # ★ 2026-10-18 新布局：loc(0) count(4) segflag(8) program(12) floats(16..)
            #   旧布局是 loc(0) count(4) segflag(8) floats(12..)，无 program。
            #   解码同时兼容两者：program!=0 视为新布局。
            loc, count, flag = u32(p, 0), u32(p, 4), u32(p, 8)
            prog = u32(p, 12)
            newfmt = (prog != 0)
            fbase = 16 if newfmt else 12
            nfl = 10 if newfmt else 11
            if flag == SEG2:
                nfl2 = 6 if newfmt else 5
                if res['mat4'] and res['mat4'][-1]['loc'] == loc \
                        and res['mat4'][-1]['prog'] == prog \
                        and res['mat4'][-1]['seq'] == seq - 1:
                    res['mat4'][-1]['v'] += [f32(p, fbase + 4 * i) for i in range(nfl2)]
                    res['mat4'][-1]['complete'] = True
                continue
            res['mat4'].append({'seq': seq, 'loc': loc, 'prog': prog, 'count': count,
                                'T': flag, 'v': [f32(p, fbase + 4 * i) for i in range(nfl)],
                                'complete': False})
        elif t == T_DRAW:
            res.setdefault('draw', []).append({
                'seq': seq, 'mode': u32(p, 0), 'count': u32(p, 4), 'itype': u32(p, 8),
                'prog': u32(p, 12), 'enabled': u32(p, 16),
                'size': [p[20 + i] for i in range(8)],
                'atype': [p[28 + i] for i in range(8)],
                'stride': [p[36 + i] for i in range(8)],
                'ptr': [u32(p, 44 + 4 * i) for i in range(3)]})
        elif t == 14:
            res.setdefault('grid', []).append({
                'vtx': u32(p, 0), 'col': u32(p, 4), 'row': u32(p, 8),
                'size': u32(p, 12),
                'posx': f32(p, 16), 'posy': f32(p, 20),
                'gx': f32(p, 24), 'gy': f32(p, 28), 'grid': f32(p, 32),
                'bx': f32(p, 36), 'by': f32(p, 40),
                'rx': f32(p, 44), 'ry': f32(p, 48)})
        elif t == 13:
            res.setdefault('vbo', []).append({
                'seq': seq, 'v': u32(p, 0), 'ai': u32(p, 4),
                'stride': u32(p, 8), 'off': u32(p, 12),
                'base': u32(p, 16), 'len': u32(p, 20),
                'raw': p[24:40],
                'f': [f32(p, 24 + 4 * i) for i in range(4)]})
        elif t == T_SCALAR:
            res['scalar'].append({'seq': seq, 'loc': u32(p, 0), 'kind': u32(p, 4),
                                  'v': [f32(p, 8), f32(p, 12), f32(p, 16)], 'count': u32(p, 20)})
    return res


def sig(v, nd=4):
    return '[' + ' '.join(('%.*f' % (nd, x)) for x in v) + ']'


def main():
    if len(sys.argv) < 2:
        print(__doc__)
        return 1
    path = sys.argv[1]
    recs = load(path)
    res = decode(recs)
    cnt = collections.Counter(t for t, _, _ in recs)
    print('文件 %s  %d 条记录' % (path, len(recs)))
    print('类型分布: ' + ', '.join('%s=%d' % (NAMES.get(k, k), v)
                                   for k, v in sorted(cnt.items())))
    print('\n===== 一、静态标定参数（几何初始化时一次性写入）=====')
    for h in res['helmet']:
        print('① HelmetOffsetInfo = %s   raw=%s' % (h['f'], h['raw']))
    for g in res['glass48'][:2]:
        print('② GlassOpticalInfo = %s' % ['%.6g' % v for v in g['f'][:4]])
        print('   raw48           = %s' % g['raw'])
        tail = g['f'][4:]
        print('   f[4..11]        = %s' % ['%.6g' % v for v in tail])
    for s in res['setdist']:
        print('③ setDistortion 入参 = %s' % ['%.8g' % v for v in s['in']])
        print('   存储 c[4]          = %s' % ['%.8g' % v for v in s['c']])
        print('   B=[GP+92]          = %.8g' % s['B'])
    for u in res['updconst']:
        ph = '前' if u['phase'] == 0 else '后'
        print('④ updateConstParams%s: [0x28]=%.8g [0x2c]=%.8g [0x30]=%.8g '
              '[0x34]=%.8g [0x38]=%.8g [0x3c]=%.8g  s18=%.8g sel=%d q74=%d B=%.8g' %
              (ph, u['f028'], u['f02c'], u['f030'], u['f034'], u['f038'], u['f03c'],
               u['s18'], u['sel'], u['q74'], u['B']))
    gps = ''.join(g['raw'] for g in res['gpparams'])
    if gps:
        print('⑥ VrGlassParams 原始快照 = %s' % gps)
    print('\n===== 二、每帧 uniform（GL 实际收到的那一份）=====')
    # ★ 按 (program, location) 分组 —— location 是 per-program 的，只按 loc 分会把
    #   不同 program 的同名 location 混在一起（2026-10-18 修正）
    bypl = collections.defaultdict(list)
    for m in res['mat4']:
        bypl[(m['prog'], m['loc'])].append(m)
    print('⑦ 矩阵 %d 次，按 (program, location) 分组：' % len(res['mat4']))
    print('   ★ location 是 per-program 的：同一个 loc 在不同 program 里含义不同')
    for (prog, loc) in sorted(bypl):
        ms = bypl[(prog, loc)]
        uniq = []
        for m in ms:
            if not uniq or any(abs(a - b) > 1e-6 for a, b in zip(m['v'], uniq[-1]['v'])):
                uniq.append(m)
        print('   program=0x%08x loc=%-2d 次数=%-5d 不同值=%-3d count=%d 完整=%s' %
              (prog, loc, len(ms), len(uniq), ms[0]['count'], ms[-1]['complete']))
        for m in uniq[:3]:
            print('        %s' % sig(m['v'], 5))
    bysca = collections.defaultdict(list)
    for s in res['scalar']:
        bysca[(s['loc'], s['kind'])].append(s)
    drw = res.get('draw', [])
    print('⑨ glDrawElements 大网格绘制 %d 次（count>=3000 才抓）：' % len(drw))
    for d in drw[:6]:
        print('   prog=0x%08x count=%-6d itype=0x%x enabled=0x%02x'
              % (d['prog'], d['count'], d['itype'], d['enabled']))
        print('      size=%s atype=%s' % (d['size'], d['atype']))
        print('      stride=%s ptr=%s' % (d['stride'], ['0x%x' % x for x in d['ptr']]))
    vbo = res.get('vbo', [])
    print('⑩ 绘制时刻 VBO 实际内容 %d 条（按 attrib 拆）:' % len(vbo))
    NAMES_A = {0: 'aPos', 1: 'aTex?1', 2: 'aGrid', 3: 'aTex?3', 4: 'aTex?4'}
    for r in vbo:
        if r['v'] < 2:
            print('   attrib %d(%s) stride=%d off=0x%x  vtx%d  float4=%s'
                  % (r['ai'], NAMES_A.get(r['ai'], '?'), r['stride'], r['off'], r['v'],
                     ['%.5f' % x for x in r['f']]))
    gr = res.get('grid', [])
    print('⑪ 全网格顶点 %d 条（type=14）:' % len(gr))
    if gr:
        print('    size=%d  顶点数=%d' % (gr[0]['size'], len(gr)))
        for r in gr[:4]:
            print('    col=%2d row=%2d pos=(%+8.5f,%+8.5f) G=(%+10.5f,%+10.5f) B=(%+10.5f,%+10.5f) grid=%.5f'
                  % (r['col'], r['row'], r['posx'], r['posy'], r['gx'], r['gy'], r['bx'], r['by'], r['grid']))
        rows = sorted(set(r['row'] for r in gr))
        print('    覆盖 row: %s' % (str(min(rows)) + '..' + str(max(rows)) if rows else '?'))
    print('⑧ 标量 uniform %d 次：' % len(res['scalar']))
    for (loc, kind) in sorted(bysca):
        ss = bysca[(loc, kind)]
        uniq = []
        for s in ss:
            if not uniq or any(abs(a - b) > 1e-7 for a, b in zip(s['v'], uniq[-1]['v'])):
                uniq.append(s)
        print('   loc=%-2d kind=%d 次数=%-4d 不同值=%-3d count=%d  值=%s' %
              (loc, kind, len(ss), len(uniq), ss[0]['count'],
               ' | '.join(sig(u['v'], 6) for u in uniq[:4])))
    if '--json' in sys.argv:
        out = sys.argv[sys.argv.index('--json') + 1]
        open(out, 'w').write(json.dumps(dict(res), indent=1))
        print('\n已写 JSON: %s' % out)
    return 0


if __name__ == '__main__':
    sys.exit(main())
