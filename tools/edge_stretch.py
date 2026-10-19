#!/usr/bin/env python3
"""测得自研 app 的"边缘拉伸"几何：对基线截图做亮块质心分析，
按世界点分布观察屏幕密度。用法: edge_stretch.py raw W H
"""
import struct, sys, math
inp = sys.argv[1]; W=int(sys.argv[2]); H=int(sys.argv[3])
d = open(inp,'rb').read()
# 每只眼 1600x1600；取左眼 (x 0..1599)
def eye_stats(x0):
    lums = []
    for y in range(0, H, 8):
        for x in range(x0, x0+W, 8):
            o=(y*W+x)*4
            l = (d[o]+d[o+1]+d[o+2])//3
            lums.append((x-x0, y, l))
    # 亮像素（星空/文字/面板）在四个环带上的密度
    cx, cy = W/2, H/2
    bands = [0]*5
    counts = [0]*5
    for x,y,l in lums:
        r = math.hypot((x-cx)/cx, (y-cy)/cy)
        if r > 1.41: continue
        b = min(4, int(r/0.2828))
        counts[b]+=1
        if l > 60: bands[b]+=1
    return [(bands[i]/counts[i] if counts[i] else 0) for i in range(5)]
print('左眼亮像素密度 中心→边缘:', ['%.4f'%v for v in eye_stats(0)])
print('右眼亮像素密度 中心→边缘:', ['%.4f'%v for v in eye_stats(1600)])
