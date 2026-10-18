#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""fit_getuv_ratio.py —— 用实测 33x33 网格验证 VrVBO::getUV 的解析结构。

## 结构来源（libvrsdk.so 反汇编，非猜测）

GenerateVertexBufForWalleX @0x62220：
    s16 = 2.0/rows ; s18 = 1.0/cols          (0x6223e/0x62246 定序：先 r0=rows)
    attr[0] = -1 + s18*col        -> posx ∈ [-1, 0]
    attr[1] = -1 + s16*row        -> posy ∈ [-1, 1]
    getUV(u=col, v=row)

getUV @0x623dc：
    cu = col/cols ; cy = row/rows
    s16 = ( a - H*cy ) / D1      a = A1 - H*0.5
    s18 = ( d - P34*cu ) / D1
    r2  = s16*s16 + s18*s18
    getDispresiveScale(r2) -> {ds0, ds1, ds2}
    out[2k+0] = s18 * ds_k / Dk
    out[2k+1] = s16 * ds_k / Dk

## 关键推论（本脚本要验证的）

比值  t = out[2k] / out[2k+1] = s18 / s16 与 ds、Dk **无关**，必然是

    t = (d - P34*cu) / (a - H*cy)

即 t 关于 (cu, cy) 的分式线性函数。改写为可线性回归的形式（两边同除 d）：

    t = A + B*cu + C*(t*cy)
        A = a/d ,  B = -P34/d ,  C = H/d

用纯 Python 最小二乘解 (A,B,C)，再看残差是否降到浮点噪声量级。

已知 [this+52] = 0.0594 = P34（updateConstParams 实抓），
故 d = -B/0.0594 可定标，进而 a = A*d、H = C*d。

用法:
  python3 tools/fit_getuv_ratio.py .shots/grid_full.csv
"""
import csv
import sys

# 列定义：CSV 里 posx/posy 是 attr[0]/attr[1]；其余三组按反汇编顺序 2/3,4/5,6/7
# 但 CSV 表头是历史命名（G,B,R），这里按"组"处理并同时按通道名跑一遍。
GROUPS = [("A", "Gx", "Gy"), ("B", "Bx", "By"), ("C", "Rx", "Ry")]

P34_KNOWN = 0.0594   # [this+0x34]，updateConstParams 实抓


def load(path):
    rows = []
    with open(path) as f:
        for d in csv.DictReader(f):
            r = {k: float(v) for k, v in d.items()}
            r["cu"] = r["posx"] + 1.0          # = col/cols
            r["cy"] = (r["posy"] + 1.0) / 2.0  # = row/rows
            rows.append(r)
    return rows


def lstsq3(rows, fn):
    """解 ||M x - y||，M 为 n x 3。返回 (x, 残差向量)。"""
    n = 3
    ata = [[0.0] * n for _ in range(n)]
    atb = [0.0] * n
    for row in rows:
        m, y = fn(row)
        for i in range(n):
            atb[i] += m[i] * y
            for j in range(n):
                ata[i][j] += m[i] * m[j]
    # 高斯消元
    a = [ata[i][:] + [atb[i]] for i in range(n)]
    for i in range(n):
        p = max(range(i, n), key=lambda k: abs(a[k][i]))
        if abs(a[p][i]) < 1e-30:
            raise SystemExit("奇异矩阵")
        a[i], a[p] = a[p], a[i]
        for k in range(i + 1, n):
            f = a[k][i] / a[i][i]
            for j in range(i, n + 1):
                a[k][j] -= f * a[i][j]
    x = [0.0] * n
    for i in range(n - 1, -1, -1):
        s = a[i][n] - sum(a[i][j] * x[j] for j in range(i + 1, n))
        x[i] = s / a[i][i]
    resid = []
    for row in rows:
        m, y = fn(row)
        resid.append(y - sum(m[i] * x[i] for i in range(n)))
    return x, resid


def fit_group(rows, xk, yk):
    def fn(row):
        t = row[xk] / row[yk]
        # t = A + B*cu + C*(t*cy)
        return [1.0, row["cu"], t * row["cy"]], t

    (A, B, C), res = lstsq3(rows, fn)
    ts = [(row[xk] / row[yk]) for row in rows]
    scale = max(abs(v) for v in ts)
    mx = max(abs(v) for v in res)
    return dict(A=A, B=B, C=C, max_abs=mx, max_rel=mx / scale, res=res, ts=ts)


def main():
    path = sys.argv[1] if len(sys.argv) > 1 else ".shots/grid_full.csv"
    rows = load(path)
    print("== 网格 %d 点，33x33 ==" % len(rows))
    print("   posx ∈ [%.4f, %.4f]  posy ∈ [%.4f, %.4f]" % (
        min(r["posx"] for r in rows), max(r["posx"] for r in rows),
        min(r["posy"] for r in rows), max(r["posy"] for r in rows)))

    for name, xk, yk in GROUPS:
        f = fit_group(rows, xk, yk)
        print("\n[组 %s]  t = %s/%s" % (name, xk, yk))
        print("   A = %.9f   B = %.9f   C = %.9f" % (f["A"], f["B"], f["C"]))
        print("   max|resid| = %.3e   (占 t 最大值 %.6f 的 %.3e)" % (
            f["max_abs"], max(abs(v) for v in f["ts"]), f["max_rel"]))
        if abs(f["B"]) > 1e-12:
            d = -f["B"] / P34_KNOWN
            a = f["A"] * d
            H = f["C"] * d
            print("   定标 P34=%.4f ⇒  d(=[this+0x38?]) = %.6f   a(=[this+0x3c]-H/2) = %.6f   H = %.6f" % (
                P34_KNOWN, d, a, H))

    # 结构判据
    print("\n== 判据 ==")
    ok = True
    for name, xk, yk in GROUPS:
        f = fit_group(rows, xk, yk)
        if f["max_rel"] > 1e-3:
            ok = False
        print("   组 %s 分式线性残差 %.3e  %s" % (name, f["max_rel"], "PASS" if f["max_rel"] <= 1e-3 else "FAIL"))
    print("   结论：getUV 的 out[0]/out[1] 比值%s 符合 (d-P34·cu)/(a-H·cy)" % ("确实" if ok else "**不**"))


main()
