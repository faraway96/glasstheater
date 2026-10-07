#!/usr/bin/env python3
"""wgctl.py — wgbridge.exe 客户端(Android 侧直连容器)

用法:
  wgctl.py ping                       # 探活
  wgctl.py exec  <命令>               # cmd /c 执行,回传输出
  wgctl.py start <命令行>             # 分离启动 GUI 程序
  wgctl.py getf  <容器内路径> [输出]   # 取文件
  wgctl.py putf  <本地文件> <容器内路径> # 推文件
  wgctl.py exit                       # 关闭桥
"""
import base64, socket, sys

HOST, PORT = "127.0.0.1", 7777


def recv_line(s):
    buf = b""
    while not buf.endswith(b"\n"):
        c = s.recv(1)
        if not c:
            raise EOFError("bridge closed")
        buf += c
    return buf[:-1].decode(errors="replace")


def recv_n(s, n):
    out = b""
    while len(out) < n:
        c = s.recv(min(1 << 16, n - len(out)))
        if not c:
            raise EOFError("bridge closed mid-payload")
        out += c
    return out


def cmd_line(s, name, arg=None, extra=None):
    line = name if arg is None else name + " " + base64.b64encode(
        arg.encode("utf-8") if isinstance(arg, str) else arg).decode()
    s.sendall(line.encode() + b"\n")
    if extra is not None:
        s.sendall(extra)
    head = recv_line(s).split(" ")
    if head[0] == "ERR":
        return "ERR"
    n = int(head[1])
    return head + [recv_n(s, n) if n else b""]


def main():
    a = sys.argv[1:]
    if not a:
        print(__doc__)
        return 1
    s = socket.create_connection((HOST, PORT), timeout=180)
    try:
        op = a[0]
        if op == "ping":
            s.sendall(b"PING\n")
            print(recv_line(s))
        elif op == "exec" and len(a) > 1:
            r = cmd_line(s, "EXEC", " ".join(a[1:]))
            if r[0] == "ERR":
                print("ERR (exec failed)")
            else:
                sys.stdout.write(r[2].decode("utf-8", "replace"))
                print(f"\n[exit={r[1]}]")
        elif op == "start" and len(a) > 1:
            r = cmd_line(s, "START", " ".join(a[1:]))
            print("started pid=" + r[1] if r[0] == "OK" else "ERR")
        elif op == "getf" and len(a) > 1:
            r = cmd_line(s, "GETF", a[1])
            if r[0] == "ERR":
                print("ERR (open failed)")
            else:
                out = a[2] if len(a) > 2 else None
                if out:
                    open(out, "wb").write(r[2])
                    print(f"saved {len(r[2])}B -> {out}")
                else:
                    sys.stdout.buffer.write(r[2])
        elif op == "putf" and len(a) > 2:
            data = open(a[1], "rb").read()
            line = "PUTF " + base64.b64encode(a[2].encode()).decode()
            s.sendall(line.encode() + b"\n" + str(len(data)).encode() + b"\n")
            s.sendall(data)
            print(recv_line(s))
        elif op == "exit":
            s.sendall(b"EXIT\n")
            print(recv_line(s))
        else:
            print("bad args")
            return 1
    finally:
        s.close()
    return 0


if __name__ == "__main__":
    sys.exit(main())
