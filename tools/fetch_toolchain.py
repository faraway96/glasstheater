import urllib.request, lzma, io, tarfile, os, sys, re

MIR = 'https://mirrors.tuna.tsinghua.edu.cn/termux/apt/termux-main'
STG = '/data/data/com.dsharnessmobile.shell/files/usr/tmp/stage'
os.makedirs(STG, exist_ok=True)

idx = urllib.request.urlopen(MIR + '/dists/stable/main/binary-aarch64/Packages', timeout=60).read().decode()
pkgs = {}
for b in idx.split('\n\n'):
    d = {}
    for l in b.split('\n'):
        if ': ' in l:
            k, v = l.split(': ', 1)
            d[k] = v
    if 'Package' in d:
        pkgs[d['Package']] = d

def deps_of(name):
    out = set()
    for dep in pkgs.get(name, {}).get('Depends', '').split(','):
        n = dep.strip().split(' ')[0].split('|')[0].strip()
        if n: out.add(n)
    return out

# BFS 收集
root = sys.argv[1:] if len(sys.argv) > 1 else ['clang']
need, queue = set(), list(root)
while queue:
    n = queue.pop()
    if n in need or n not in pkgs: continue
    need.add(n)
    queue.extend(deps_of(n))
print('需要包:', len(need), sorted(need)[:20])

base = os.path.join(STG, 'data/data/com.termux/files/usr')
for n in sorted(need):
    d = pkgs[n]
    fn = d['Filename'].split('/')[-1]
    dest = os.path.join(STG, fn)
    if not os.path.exists(dest):
        urllib.request.urlretrieve(MIR + '/' + d['Filename'], dest)
    raw = open(dest, 'rb').read()
    pos, members = 8, {}
    while pos < len(raw):
        hdr = raw[pos:pos+60]
        if len(hdr) < 60: break
        nm = hdr[0:16].decode().strip().rstrip('/')
        sz = int(hdr[48:58].decode().strip())
        members[nm] = raw[pos+60:pos+60+sz]
        pos += 60 + sz + (sz & 1)
    for nm, body in members.items():
        if nm.startswith('data.tar'):
            tar = lzma.decompress(body) if nm.endswith('.xz') else body
            tf = tarfile.open(fileobj=io.BytesIO(tar))
            tf.extractall(base)
    print('OK', n)
print('全部解包完成 ->', base)
