import urllib.request, lzma, io, tarfile, os, sys
MIR='https://mirrors.tuna.tsinghua.edu.cn/termux/apt/termux-main'
PFX='/data/data/com.dsharnessmobile.shell/files/usr'
idx=urllib.request.urlopen(MIR+'/dists/stable/main/binary-aarch64/Packages',timeout=60).read().decode()
pkgs={}
for b in idx.split('\n\n'):
    d={}
    for l in b.split('\n'):
        if ': ' in l:
            k,v=l.split(': ',1); d[k]=v
    if 'Package' in d: pkgs[d['Package']]=d
def deps_of(n):
    out=set()
    for dep in pkgs.get(n,{}).get('Depends','').split(','):
        m=dep.strip().split(' ')[0].split('|')[0].strip()
        if m: out.add(m)
    return out
need,queue=set(),['openjdk-17','ecj','findutils']
while queue:
    n=queue.pop()
    if n in need or n not in pkgs: continue
    need.add(n); queue.extend(deps_of(n))
print('pull:',sorted(need))
for n in sorted(need):
    d=pkgs[n]; fn=d['Filename'].split('/')[-1]; dest=PFX+'/tmp/'+fn
    if not os.path.exists(dest):
        urllib.request.urlretrieve(MIR+'/'+d['Filename'],dest)
    raw=open(dest,'rb').read()
    pos,members=8,{}
    while pos<len(raw):
        hdr=raw[pos:pos+60]
        if len(hdr)<60: break
        nm=hdr[0:16].decode().strip().rstrip('/')
        sz=int(hdr[48:58].decode().strip())
        members[nm]=raw[pos+60:pos+60+sz]
        pos+=60+sz+(sz&1)
    data=members.get('data.tar.xz')
    if data is None: print(n,'no data.tar.xz'); continue
    tf=tarfile.open(fileobj=io.BytesIO(lzma.decompress(data)))
    n_installed=0
    for m in tf.getmembers():
        p=m.name.lstrip('./')
        if 'libc++_shared.so' in p: continue
        target=os.path.join(PFX,p)
        try:
            if m.isdir():
                os.makedirs(target,exist_ok=True); continue
            if m.issym():
                os.makedirs(os.path.dirname(target),exist_ok=True)
                try: os.symlink(m.linkname,target)
                except FileExistsError: pass
                continue
            if m.isfile():
                os.makedirs(os.path.dirname(target),exist_ok=True)
                with open(target,'wb') as f: f.write(tf.extractfile(m).read())
                os.chmod(target,m.mode)
                n_installed+=1
        except Exception as e:
            print('  skip',p,e)
    print(n,'OK, files:',n_installed)
