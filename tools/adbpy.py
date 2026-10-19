#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
adbpy.py — 纯 Python 的极简 ADB 客户端（无需 adb 二进制 / 无需 libbrotli）
用途：从本机（Z Flip5）通过 TCP 连接另一台已开启网络调试的手机并执行 shell 命令。

依赖：/sdcard/testkey （PKCS#8 私钥，已被目标机授权）
用法：
    python3 tools/adbpy.py <host>:<port> "shell command"
    python3 tools/adbpy.py 10.169.197.185:5555 "id"
    python3 tools/adbpy.py 10.169.197.185:5555 --pull /remote/path /local/path
"""
import socket, struct, base64, hashlib, re, sys, time, os

DEFAULT_KEY = '/sdcard/testkey'
ADB_VERSION = 0x01000001
MAGIC = 0xFFFFFFFF


# ---------------- RSA 私钥解析 ----------------
def _read_len(d, i):
    b = d[i]; i += 1
    if b < 0x80:
        return b, i
    nb = b & 0x7f
    return int.from_bytes(d[i:i + nb], 'big'), i + nb


def _read_tlv(d, i):
    d[i]; i += 1
    ln, i = _read_len(d, i)
    return d[i:i + ln], i + ln


def parse_pkcs8_rsa(der):
    pki, _ = _read_tlv(der, 0)
    _ver, i = _read_tlv(pki, 0)
    _alg, i = _read_tlv(pki, i)
    pk, _ = _read_tlv(pki, i)
    seq, _ = _read_tlv(pk, 0)
    _v2, i = _read_tlv(seq, 0)
    fields = []
    for _ in range(3):          # n, e, d
        b, i = _read_tlv(seq, i)
        fields.append(int.from_bytes(b.lstrip(b'\x00') or b'\x00', 'big'))
    return fields[0], fields[1], fields[2]


def load_key(path=DEFAULT_KEY):
    txt = open(path).read()
    m = re.findall(r'-----BEGIN PRIVATE KEY-----\n(.*?)-----END PRIVATE KEY-----', txt, re.S)
    if m:
        return parse_pkcs8_rsa(base64.b64decode(''.join(m[0].split())))
    raise SystemExit('未在 %s 中找到 PKCS#8 私钥' % path)


def android_pubkey_payload(n, e, comment=b'u0_a312@localhost'):
    """标准 adbkey.pub 载荷：<base64(android pubkey blob)> <user@host>\\0
    后缀不能省 —— 真机 adbkey.pub 就是这个格式，缺了它 adbd/框架可能拒绝持久化该密钥。"""
    bits = n.bit_length(); nbytes = bits // 8; words = bits // 32
    mod32 = 1 << 32
    n0inv = (mod32 - pow(n, -1, mod32)) % mod32
    rr = pow(2, bits * 2, n)

    def le(v, size):
        bl = (v.bit_length() + 7) // 8
        be = v.to_bytes(bl, 'big')
        if be[0] >= 0x80:
            be = b'\x00' + be
        out = bytearray(size)
        i, j = len(be) - 1, 0
        while i >= 0 and j < size:
            out[j] = be[i]; i -= 1; j += 1
        return bytes(out)

    st = struct.pack('<II', words, n0inv) + le(n, nbytes) + le(rr, nbytes) + struct.pack('<I', e)
    return base64.b64encode(st) + b' ' + comment + b'\x00'


def sha1_sign(msg, n, e, d):
    k = (n.bit_length() + 7) // 8
    digest_info = bytes.fromhex('3021300906052b0e03021a05000414') + hashlib.sha1(msg).digest()
    t_len = len(digest_info) + 11
    em = b'\x00\x01' + b'\xff' * (k - t_len - 3) + b'\x00' + digest_info
    return pow(int.from_bytes(em, 'big'), d, n).to_bytes(k, 'big')


def checksum(data):
    return sum(data) & MAGIC


# ---------------- 客户端 ----------------
class AdbClient:
    def __init__(self, host, port=5555, key=DEFAULT_KEY, banner=b'host::hv32tool', verbose=False):
        self.host, self.port = host, port
        self.n, self.e, self.d = load_key(key)
        self.pubkey = android_pubkey_payload(self.n, self.e)
        self.banner = banner
        self.verbose = verbose
        self.s = None
        self.next_id = 1

    # --- 帧 ---
    def _send(self, cmd, arg0, arg1, data=b''):
        m = cmd.encode()
        magic = struct.unpack('<I', m)[0] ^ MAGIC
        head = m + struct.pack('<IIII', arg0, arg1, len(data), checksum(data)) + struct.pack('<I', magic)
        self.s.sendall(head + data)
        if self.verbose:
            sys.stderr.write('  >> %s a0=%d a1=%d len=%d\n' % (cmd, arg0, arg1, len(data)))

    def _read(self, timeout=8):
        self.s.settimeout(timeout)
        head = b''
        while len(head) < 24:
            c = self.s.recv(24 - len(head))
            if not c:
                return None
            head += c
        cmd = head[0:4].decode('ascii', 'replace')
        arg0, arg1, dlen, _crc = struct.unpack('<IIII', head[4:20])
        data = b''
        while len(data) < dlen:
            c = self.s.recv(min(dlen - len(data), 1 << 20))
            if not c:
                return None
            data += c
        if self.verbose:
            sys.stderr.write('  << %s a0=%d a1=%d len=%d\n' % (cmd, arg0, arg1, dlen))
        return (cmd, arg0, arg1, data)

    def connect(self, retries=3):
        last = None
        for attempt in range(retries):
            try:
                return self._connect_once()
            except (IOError, OSError) as ex:
                last = ex
                sys.stderr.write('[adbpy] 第 %d 次连接失败：%s\n' % (attempt + 1, ex))
                self.close()
                time.sleep(2)
        raise last

    def _connect_once(self, patience=180):
        self.s = socket.create_connection((self.host, self.port), timeout=8)
        self._send('CNXN', ADB_VERSION, 1024 * 1024, self.banner + b'\x00')
        pubkey_sent = False
        rounds = 0
        deadline = time.time() + patience
        while time.time() < deadline:
            rounds += 1
            msg = self._read(timeout=15)
            if msg is None:
                raise IOError('连接中断（未授权 / 对端关闭）')
            cmd, a0, a1, data = msg
            if cmd == 'CNXN':
                return data
            if cmd == 'AUTH':
                if a0 == 1:                       # 要求签名 token
                    if rounds > 1 and not pubkey_sent:
                        # 设备不会主动索要公钥，必须自己送，否则永远不会弹授权窗
                        pubkey_sent = True
                        self._send('AUTH', 3, 0, self.pubkey)
                        sys.stderr.write('\n[adbpy] 公钥已发送 —— 请在手机上点「允许」，'
                                         '并务必勾选「始终允许使用这台计算机进行调试」\n')
                        sys.stderr.write('[adbpy] 正在等待授权（最多 %d 秒）…\n' % patience)
                        sys.stderr.flush()
                    if pubkey_sent:
                        # 关键：发完公钥后要慢下来，给人留出点弹窗的时间
                        time.sleep(6)
                    self._send('AUTH', 2, 0, sha1_sign(data, self.n, self.e, self.d))
                elif a0 == 3:
                    pubkey_sent = True
                    self._send('AUTH', 3, 0, self.pubkey)
            # 其它帧忽略
        raise IOError('等待授权超时（%d 秒内未在手机上确认）' % patience)

    def close(self):
        try:
            if self.s:
                self.s.close()
        except Exception:
            pass

    # --- 服务 ---
    def open_stream(self, service):
        lid = self.next_id; self.next_id += 1
        self._send('OPEN', lid, 0, service.encode() + b'\x00')
        while True:
            msg = self._read(timeout=15)
            if msg is None:
                return None, None
            cmd, a0, a1, data = msg
            if cmd == 'OKAY':
                return lid, a0
            if cmd == 'CLSE':
                return None, None

    def shell(self, command, timeout=60, raw=False, service='shell:'):
        """执行一条 shell 命令，返回 (stdout+stderr 文本, exit_code)。"""
        lid, rid = self.open_stream(service + command)
        if lid is None:
            return (b'[open failed]' if raw else '[无法打开通道]', -1)
        out = bytearray()
        deadline = time.time() + timeout
        code = 0
        while time.time() < deadline:
            try:
                msg = self._read(timeout=max(1, deadline - time.time()))
            except socket.timeout:
                break
            if msg is None:
                break
            cmd, a0, a1, data = msg
            if cmd == 'WRTE':
                out += data
                self._send('OKAY', lid, a0, b'')
            elif cmd == 'OKAY':
                pass
            elif cmd == 'CLSE':
                self._send('CLSE', lid, a0, b'')
                break
        if raw:
            return bytes(out), code
        return (out.decode('utf-8', 'replace'), code)

    def pull(self, remote, local, timeout=900):
        """拉取文件：用 exec: 通道 + cat，无 PTY 所以二进制安全。"""
        data, _ = self.shell('cat "%s"' % remote, timeout=timeout, raw=True, service='exec:')
        with open(local, 'wb') as f:
            f.write(data)
        return len(data)


def serve(c, base, poll=0.25):
    """常驻模式：只授权一次，之后长期复用同一条连接。"""
    req = os.path.join(base, '.adb_req')
    out = os.path.join(base, '.adb_out')
    done = os.path.join(base, '.adb_done')
    for p in (req, out, done):
        if os.path.exists(p):
            os.remove(p)
    sys.stderr.write('[adbpy] 常驻会话就绪，等待命令…\n')
    sys.stderr.flush()
    while True:
        if not os.path.exists(req):
            time.sleep(poll)
            continue
        try:
            cmd = open(req).read()
        except OSError:
            time.sleep(poll)
            continue
        try:
            os.remove(req)
        except OSError:
            pass
        if cmd.strip() == '__quit__':
            break
        text = ''
        for attempt in range(3):
            try:
                text, _ = c.shell(cmd, timeout=1200)
                break
            except Exception as ex:                       # 断线自动重连
                text = '[adbpy 会话异常: %r]\n' % (ex,)
                sys.stderr.write(text)
                c.close()
                time.sleep(2)
                try:
                    c.connect()
                    sys.stderr.write('[adbpy] 重连成功\n')
                except Exception as ex2:
                    text += '[重连失败: %r]\n' % (ex2,)
        with open(out, 'w') as f:
            f.write(text)
        with open(done, 'w') as f:
            f.write('0')
    sys.stderr.write('[adbpy] 常驻会话结束\n')


def main():
    if len(sys.argv) < 3:
        print(__doc__)
        return 2
    target = sys.argv[1]
    host, _, port = target.partition(':')
    port = int(port or 5555)
    c = AdbClient(host, port, verbose=bool(os.environ.get('ADBPY_VERBOSE')))
    banner = c.connect()
    sys.stderr.write('[adbpy] 已连接 %s:%d  %s\n' % (host, port, banner.decode('utf-8', 'replace')[:150]))
    try:
        if sys.argv[2] == '--serve':
            base = sys.argv[3] if len(sys.argv) > 3 else '.'
            serve(c, base)
        elif sys.argv[2] == '--pull':
            n = c.pull(sys.argv[3], sys.argv[4])
            print('[adbpy] 已拉取 %d 字节 -> %s' % (n, sys.argv[4]))
        elif sys.argv[2] == '--script':
            # 每个空行分隔一条命令，逐条执行，单连接跑完
            blocks = open(sys.argv[3]).read().split('\n\n')
            for i, blk in enumerate(blocks):
                blk = blk.strip()
                if not blk:
                    continue
                out, _ = c.shell(blk, timeout=180)
                sys.stdout.write('\n########## [%d] %s\n' % (i, blk.split('\n')[0][:90]))
                sys.stdout.write(out)
                sys.stdout.flush()
        else:
            out, _ = c.shell(sys.argv[2])
            sys.stdout.write(out)
    finally:
        c.close()
    return 0


if __name__ == '__main__':
    sys.exit(main())
