#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""fov_check.py -- 为什么巨幕会上下撑满。

surface W=854 H=789, eyeSide=788。drawSceneEye 传 vpw=mRW=788, vph=mRH=788。
buildProj 用 fovY = mFovY。DeskPreviewActivity 里明确设了 setFovY(95)。

正方视口 + fovY=95 度 => 可见半角 = 47.5 度，
在 z=d 处的可见半宽/半高 = d*tan(47.5) = d*1.0913。

巨幕 halfW = d*tan(screenDeg/2) = d*tan(31) = d*0.6009  (screenDeg=62)
     halfH = halfW/1.778 = d*0.3380

所以巨幕宽度只占可见宽度的 0.6009/1.0913 = 55%，
高度只占 0.3380/1.0913 = 31%。

那为什么看起来撑满？因为**场景里还有别的物体**（环境球/星空）铺满整个视野，
而视频墙只是中间一条。检查一下 screenDeg 到底是多少。
"""
import math
d = 3.0
eyeSide = 788
fovY = 95.0
tanHalfFov = math.tan(math.radians(fovY)/2)
print('FOV=%.1f 度 -> tan(半角)=%.4f' % (fovY, tanHalfFov))
for deg in (62.0, 47.5, 30.0):
    halfW = d*math.tan(math.radians(deg)/2)
    print('screenDeg=%.1f -> halfW=%.4f  占可见宽度 %.1f%%, 占可见高度 %.1f%%'
          % (deg, halfW, 100*halfW/tanHalfFov/d, 100*(halfW/1.778)/tanHalfFov/d))
print()
print('wallScreenDeg(3.0) 见 DeskScene —— 由屏幕物理尺寸算出')
