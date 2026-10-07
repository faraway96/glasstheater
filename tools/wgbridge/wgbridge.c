/*
 * wgbridge.exe — Winlator/Wine 容器内常驻控制桥
 * ------------------------------------------------
 * 监听 TCP 7777(0.0.0.0),Android 侧直连(同一网络栈,无 proot)。
 * 行协议(UTF-8,每条命令一行,参数 base64):
 *   PING                        -> PONG
 *   EXEC  <b64 cmd>             -> cmd.exe /c <cmd>,回传 OK <len>\n<输出>
 *   START <b64 cmdline>         -> CreateProcess 分离启动(GUI 出现在容器屏幕) OK <pid>
 *   GETF  <b64 path>            -> OK <len>\n<文件原始字节>
 *   PUTF  <b64 path> <len>\n<len字节>  -> 写文件 OK
 *   LIST  <b64 dir>             -> OK <len>\n<dir /s /b 风格列表>
 *   EXIT                        -> 退出服务
 *   ...其他                      -> ERR unknown cmd
 * 返回错误: ERR <原因>\n
 *
 * 编译(llvm-mingw): x86_64-w64-mingw32-gcc -O2 -static -o wgbridge.exe wgbridge.c -lws2_32
 */
#include <winsock2.h>
#include <windows.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#define PORT 7777

/* ---------- base64 ---------- */
static int b64d(const char *in, unsigned char **out) {
    static const int T[256] = { 0 };
    static int init = 0;
    static int tab[256];
    if (!init) {
        const char *A = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
        memset(tab, -1, sizeof(tab));
        for (int i = 0; i < 64; i++) tab[(unsigned char)A[i]] = i;
        init = 1;
    }
    size_t n = strlen(in), pad = 0;
    while (n > 0 && in[n-1] == '=') { pad++; n--; }
    if (n == 0) { *out = NULL; return 0; }
    size_t max = (n * 3) / 4 + 4;
    unsigned char *buf = (unsigned char*)malloc(max);
    size_t o = 0; int acc = 0, bits = 0;
    for (size_t i = 0; i < n; i++) {
        int v = tab[(unsigned char)in[i]];
        if (v < 0) continue;
        acc = (acc << 6) | v; bits += 6;
        if (bits >= 8) { bits -= 8; buf[o++] = (acc >> bits) & 0xFF; }
    }
    *out = buf; return (int)o;
}

static void b64e(const unsigned char *in, size_t n, char **out) {
    static const char *A = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    size_t m = ((n + 2) / 3) * 4 + 1;
    char *buf = (char*)malloc(m);
    size_t o = 0; int acc = 0, bits = 0;
    for (size_t i = 0; i < n; i++) {
        acc = (acc << 8) | in[i]; bits += 8;
        while (bits >= 6) { bits -= 6; buf[o++] = A[(acc >> bits) & 0x3F]; }
    }
    if (bits > 0) buf[o++] = A[(acc << (6 - bits)) & 0x3F];
    while (o % 4) buf[o++] = '=';
    buf[o] = 0; *out = buf;
}

/* ---------- socket helpers ---------- */
static int read_line(SOCKET s, char *buf, int cap) {
    int o = 0; char c;
    while (o < cap - 1) {
        int r = recv(s, &c, 1, 0);
        if (r <= 0) return -1;
        if (c == '\n') break;
        if (c != '\r') buf[o++] = c;
    }
    buf[o] = 0; return o;
}

static int send_all(SOCKET s, const char *p, int n) {
    while (n > 0) {
        int w = send(s, p, n, 0);
        if (w <= 0) return -1;
        p += w; n -= w;
    }
    return 0;
}

static void reply_head(SOCKET s, const char *code, long len) {
    char h[128];
    int n = snprintf(h, sizeof(h), "%s %ld\n", code, len);
    send_all(s, h, n);
}

/* 捕获进程输出: 管道 + cmd.exe /c */
static void do_exec(SOCKET s, unsigned char *cmd, int clen) {
    cmd[clen] = 0;
    SECURITY_ATTRIBUTES sa = { sizeof(sa), NULL, TRUE };
    HANDLE rd = NULL, wr = NULL;
    if (!CreatePipe(&rd, &wr, &sa, 1 << 20)) { reply_head(s, "ERR", 0); return; }
    SetHandleInformation(rd, HANDLE_FLAG_INHERIT, 0);

    char cmdline[32768];
    snprintf(cmdline, sizeof(cmdline), "cmd.exe /c %s", (char*)cmd);

    STARTUPINFOA si; memset(&si, 0, sizeof(si));
    si.cb = sizeof(si);
    si.dwFlags = STARTF_USESTDHANDLES;
    si.hStdOutput = wr; si.hStdError = wr; si.hStdInput = GetStdHandle(STD_INPUT_HANDLE);
    PROCESS_INFORMATION pi; memset(&pi, 0, sizeof(pi));

    BOOL ok = CreateProcessA(NULL, cmdline, NULL, NULL, TRUE, CREATE_NO_WINDOW,
                             NULL, NULL, &si, &pi);
    CloseHandle(wr);
    if (!ok) { CloseHandle(rd); reply_head(s, "ERR", 0); return; }

    /* 读满缓冲直到 EOF(上限 16MB) */
    size_t cap = 1 << 24, off = 0;
    char *buf = (char*)malloc(cap);
    DWORD n;
    while (off + 65536 < cap && ReadFile(rd, buf + off, 65536, &n, NULL) && n > 0) off += n;
    CloseHandle(rd);
    WaitForSingleObject(pi.hProcess, 15000);
    DWORD code = 0; GetExitCodeProcess(pi.hProcess, &code);
    CloseHandle(pi.hThread); CloseHandle(pi.hProcess);

    /* 回包: OK <len> <exitcode>\n<payload> */
    char h[128];
    int hn = snprintf(h, sizeof(h), "OK %ld %lu\n", (long)off, (unsigned long)code);
    send_all(s, h, hn);
    if (off) send_all(s, buf, (int)off);
    free(buf);
}

/* 分离启动 GUI 程序 */
static void do_start(SOCKET s, unsigned char *cmd, int clen) {
    cmd[clen] = 0;
    STARTUPINFOA si; memset(&si, 0, sizeof(si));
    si.cb = sizeof(si);
    PROCESS_INFORMATION pi; memset(&pi, 0, sizeof(pi));
    char cmdline[32768];
    snprintf(cmdline, sizeof(cmdline), "%s", (char*)cmd);
    BOOL ok = CreateProcessA(NULL, cmdline, NULL, NULL, FALSE, 0,
                             NULL, NULL, &si, &pi);
    if (!ok) { reply_head(s, "ERR", 0); return; }
    char h[128];
    int hn = snprintf(h, sizeof(h), "OK %lu\n", (unsigned long)pi.dwProcessId);
    send_all(s, h, hn);
    CloseHandle(pi.hThread);
    CloseHandle(pi.hProcess);
}

/* 读文件回传 */
static void do_getf(SOCKET s, unsigned char *path, int plen) {
    path[plen] = 0;
    HANDLE f = CreateFileA((char*)path, GENERIC_READ, FILE_SHARE_READ, NULL,
                           OPEN_EXISTING, 0, NULL);
    if (f == INVALID_HANDLE_VALUE) { reply_head(s, "ERR", 0); return; }
    DWORD hi = 0, lo = GetFileSize(f, &hi);
    size_t cap = ((size_t)hi << 32) | lo;
    char *buf = (char*)malloc(cap + 1);
    DWORD got = 0, total = 0;
    while (total < cap && ReadFile(f, buf + total, cap - total, &got, NULL) && got > 0) total += got;
    CloseHandle(f);
    char h[128];
    int hn = snprintf(h, sizeof(h), "OK %ld\n", (long)total);
    send_all(s, h, hn);
    if (total) send_all(s, buf, (int)total);
    free(buf);
}

/* 写文件(先收 b64 路径, 再收 \n 后跟 len 原始字节) */
static void do_putf(SOCKET s, unsigned char *path, int plen) {
    path[plen] = 0;
    char lenline[64];
    if (read_line(s, lenline, sizeof(lenline)) <= 0) { reply_head(s, "ERR", 0); return; }
    long total = atol(lenline);
    HANDLE f = CreateFileA((char*)path, GENERIC_WRITE, 0, NULL,
                           CREATE_ALWAYS, 0, NULL);
    if (f == INVALID_HANDLE_VALUE) { reply_head(s, "ERR", 0); return; }
    char chunk[65536];
    long left = total;
    while (left > 0) {
        long want = left < (long)sizeof(chunk) ? left : (long)sizeof(chunk);
        long got = 0;
        while (got < want) {
            int r = recv(s, chunk + got, (int)(want - got), 0);
            if (r <= 0) { CloseHandle(f); reply_head(s, "ERR", 0); return; }
            got += r;
        }
        DWORD w = 0; WriteFile(f, chunk, (DWORD)want, &w, NULL);
        left -= want;
    }
    CloseHandle(f);
    reply_head(s, "OK", 0);
}

/* 列目录(借用 cmd dir)走 do_exec 即可,这里不再单独实现 */

int main(void) {
    WSADATA wsa; WSAStartup(MAKEWORD(2, 2), &wsa);

    SOCKET ls = socket(AF_INET, SOCK_STREAM, 0);
    BOOL reuse = TRUE;
    setsockopt(ls, SOL_SOCKET, SO_REUSEADDR, (char*)&reuse, sizeof(reuse));
    struct sockaddr_in a; memset(&a, 0, sizeof(a));
    a.sin_family = AF_INET;
    a.sin_addr.s_addr = htonl(INADDR_ANY);
    a.sin_port = htons(PORT);
    if (bind(ls, (struct sockaddr*)&a, sizeof(a)) < 0) return 2;
    if (listen(ls, 4) < 0) return 3;

    /* 服务就绪标记(DSH 侧轮询该文件亦可判断) */
    FILE *f = fopen("C:\\wgbridge.ready", "w");
    if (f) { fputs("ok", f); fclose(f); }

    for (;;) {
        SOCKET c = accept(ls, NULL, NULL);
        if (c == INVALID_SOCKET) continue;
        char line[8192];
        int n = read_line(c, line, sizeof(line));
        if (n <= 0) { closesocket(c); continue; }

        /* 格式: CMD <b64arg> 或 CMD */
        char *sp = strchr(line, ' ');
        char *b64 = NULL;
        if (sp) { *sp = 0; b64 = sp + 1; }

        if (strcmp(line, "PING") == 0) {
            send_all(c, "PONG\n", 5);
        } else if (strcmp(line, "EXIT") == 0) {
            send_all(c, "BYE\n", 4);
            closesocket(c); break;
        } else if (b64) {
            unsigned char *arg = NULL;
            int alen = b64d(b64, &arg);
            if (alen < 0) { reply_head(c, "ERR", 0); closesocket(c); continue; }
            if (arg && alen < (1 << 20)) arg[alen] = 0;
            if (strcmp(line, "EXEC") == 0)       do_exec(c, arg, alen);
            else if (strcmp(line, "START") == 0) do_start(c, arg, alen);
            else if (strcmp(line, "GETF") == 0)  do_getf(c, arg, alen);
            else if (strcmp(line, "PUTF") == 0)  do_putf(c, arg, alen);
            else reply_head(c, "ERR", 0);
            free(arg);
        } else {
            reply_head(c, "ERR", 0);
        }
        closesocket(c);
    }
    closesocket(ls);
    WSACleanup();
    DeleteFileA("C:\\wgbridge.ready");
    return 0;
}
