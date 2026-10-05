#!/usr/bin/env node
// 极简 ADB over TCP 客户端 (auth: RSA SHA1 签名 + RSA_PUBLIC 注册)
// 用法: node adbcli.js <host:port> "shell 命令"
const net = require('net');
const crypto = require('crypto');
const fs = require('fs');
const path = require('path');

const KEY_DIR = '/storage/emulated/0/Aicode/Vrglass/tools';
const KEY_PRIV = path.join(KEY_DIR, 'adbkey.pem');
const [host, port] = process.argv[2].split(':');
const shellCmd = process.argv[3];

// ---- RSA key (持久化,首次授权后复用) ----
function loadKey() {
  if (fs.existsSync(KEY_PRIV)) return fs.readFileSync(KEY_PRIV, 'utf8');
  const { privateKey } = crypto.generateKeyPairSync('rsa', { modulusLength: 2048 });
  const pem = privateKey.export({ type: 'pkcs1', format: 'pem' });
  fs.writeFileSync(KEY_PRIV, pem);
  return pem;
}
const PRIV = loadKey();

// ---- Android RSAPublicKey (libmincrypt 格式, adbd 线上格式) ----
function androidPublicKey() {
  const pub = crypto.createPublicKey(PRIV);
  const jwk = pub.export({ format: 'jwk' });
  const n = Buffer.from(jwk.n, 'base64url');   // big-endian, 含前导0
  const e = Buffer.from(jwk.e, 'base64url');
  const nBig = BigInt('0x' + n.toString('hex'));
  // n0inv = -n^-1 mod 2^32 ; rr = 2^(2*2048) mod n
  const two32 = 1n << 32n;
  const n0inv = two32 - ((nBig % two32) === 0n ? 0n : modInv(nBig, two32));
  const rr = (1n << 4096n) % nBig;
  const wordsLE = (big) => {
    const hexLen = 256; // 64 words * 8 hex
    let h = big.toString(16).padStart(hexLen, '0');
    const out = [];
    for (let i = 0; i < 64; i++) {
      const w = h.slice(i * 8, i * 8 + 8);
      const wb = Buffer.from(w, 'hex').reverse(); // word 内小端
      out.push(wb);
    }
    return Buffer.concat(out);
  };
  const head = Buffer.alloc(8);
  head.writeUInt32LE(64, 0);              // len: 64 words
  head.writeUInt32LE(Number(n0inv), 4);
  const tail = Buffer.alloc(4);
  tail.writeUInt32LE(Number(BigInt('0x' + e.toString('hex'))), 0);
  const blob = Buffer.concat([head, wordsLE(nBig), wordsLE(rr), tail]);
  return blob;
}
function modInv(a, m) {
  let [g, x] = [a % m, 1n], [, y] = [m, 0n], m0 = m;
  while (m !== 0n) { const q = g / m; [g, m] = [m, g % m]; [x, y] = [y, x - q * y]; }
  return ((x % m0) + m0) % m0;
}

// ---- ADB 包 ----
function pkt(cmd, arg0, arg1, data = Buffer.alloc(0)) {
  const head = Buffer.alloc(24);
  head.write(cmd, 0, 'ascii');
  head.writeUInt32LE(arg0, 4);
  head.writeUInt32LE(arg1, 8);
  head.writeUInt32LE(data.length, 12);
  let sum = 0; for (const b of data) sum = (sum + b) >>> 0;
  head.writeUInt32LE(sum, 16);
  head.writeUInt32LE(head.readUInt32LE(0) ^ 0xFFFFFFFF, 20);
  return Buffer.concat([head, data]);
}
function parse(buf) {
  if (buf.length < 24) return null;
  const cmd = buf.toString('ascii', 0, 4);
  const arg0 = buf.readUInt32LE(4), arg1 = buf.readUInt32LE(8);
  const dlen = buf.readUInt32LE(12);
  return { cmd, arg0, arg1, dlen, need: 24 + dlen, data: buf.slice(24, 24 + dlen) };
}

// ---- 主流程 ----
const sock = net.connect(Number(port || 5555), host);
let rbuf = Buffer.alloc(0);
let remoteId = 0, localId = 1;
let phase = 'cnxn';
let authTries = 0;

sock.on('connect', () => sock.write(pkt('CNXN', 0x01000001, 4096)));
sock.on('data', (chunk) => {
  rbuf = Buffer.concat([rbuf, chunk]);
  while (true) {
    const p = parse(rbuf);
    if (!p || rbuf.length < p.need) return;
    rbuf = rbuf.slice(p.need);
    if (p.cmd === 'CNXN') {
      if (phase === 'cnxn') { console.error('[adb] 连接成功(未要求认证或已授权)'); sendOpen(); }
      else { console.error('[adb] 认证通过!'); sendOpen(); }
      phase = 'ready';
    } else if (p.cmd === 'AUTH') {
      authTries++;
      if (p.arg0 === 1) { // TOKEN
        const sig = crypto.createSign('RSA-SHA1').update(p.data).sign(PRIV);
        sock.write(pkt('AUTH', 2, 0, sig));
        if (authTries >= 2) { // 第二次 token → 发公钥注册(手机会弹窗)
          const pk = androidPublicKey();
          const suffix = Buffer.from(' user@dsh\x00', 'ascii');
          sock.write(pkt('AUTH', 3, 0, Buffer.concat([pk, suffix])));
          console.error('[adb] 已发送公钥——请在华为手机上点击"允许USB调试"');
        }
      }
    } else if (p.cmd === 'OKAY') {
      remoteId = p.arg0;
    } else if (p.cmd === 'WRTE') {
      process.stdout.write(p.data);
      sock.write(pkt('OKAY', localId, remoteId));
    } else if (p.cmd === 'CLSE') {
      sock.end(); process.exit(0);
    }
  }
});
function sendOpen() {
  sock.write(pkt('OPEN', localId, 0, Buffer.from('shell:' + shellCmd + '\0', 'ascii')));
}
sock.on('error', (e) => { console.error('[adb] 错误:', e.message); process.exit(1); });
setTimeout(() => { console.error('[adb] 超时(20s)'); process.exit(2); }, 20000);
