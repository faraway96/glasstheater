#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""geometry_check.py -- 巨幕取景几何核算。

实测（logcat）：surface W=854 H=789，媒体 1280x720（宽高比 1.778）。
eyeSquareSide = min(854,789) & ~3 = 788。

drawSceneEye 传 contW=vw2=1280, contH=vh2b=720。
drawEye3d 里：
    halfW = d * tan(screenDeg/2) * scale
    aspect = contW/contH = 1.778
    halfH = halfW / aspect       <- 这里！

halfH = halfW/1.778 意味着**竖直半高只有水平半宽的 56%**。
但帧缓冲是正方形（788x788），NDC x/y 映射到同样像素数，
所以画面在屏幕上竖直被压缩到 56% -> 看起来就是竖窄条。

正确做法：在正方形视口里，垂直 FOV 应等于水平 FOV（原厂 projM[0]==projM[5]），
halfH 必须等于 halfW，宽高比由**纹理采样**（uCrop/aspect 修正）解决，
不是靠压缩 quad 高度。
"""
import math
W,H = 854,789
contW,contH = 1280,720
eyeSide = min(W,H) & ~3
print('surface %dx%d  eyeSide=%d  content=%dx%d aspect=%.4f' % (W,H,eyeSide,contW,contH,contW/contH))
print()
d = 3.0
screenDeg = 62.0
halfW = d*math.tan(math.radians(screenDeg)/2)
aspect = contW/contH
halfH_bug = halfW/aspect
halfH_ok  = halfW
print('halfW        = %.4f m' % halfW)
print('halfH(现状)  = %.4f m   <- 压到 %.1f%%' % (halfH_bug, 100*halfH_bug/halfW))
print('halfH(正方)  = %.4f m' % halfH_ok)
print()
print('屏幕上看到的高度比例 = %.3f  (现状会显得很窄)' % (halfH_bug/halfW))
print('改成正方后 = 1.000，宽高比由 uCrop 采样解决')
