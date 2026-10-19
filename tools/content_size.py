#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""content_size.py -- 巨幕在 47.5 度正方视场里应该占多大。

原厂实测：眼缓冲 2048，正方形视场 47.5 度，near=0.1 far=200。
巨幕 z=3.0 时 halfW = 3*tan(62/2) = 1.8026 m。
47.5 度视场在 z=3 处的可见半宽 = 3*tan(47.5/2) = 3*0.4404 = 1.3213 m。

所以巨幕半宽 1.8026 > 可见 1.3213，**超出视野 36%** -> 巨幕会撑满并超出屏幕。
"""
import math
z = 3.0
halfW = z*math.tan(math.radians(62.0)/2)
visible = z*math.tan(math.radians(47.5)/2)
print('巨幕 halfW  = %.4f m' % halfW)
print('47.5度可见  = %.4f m' % visible)
print('比例        = %.3f  (%.0f%% 超出视野)' % (halfW/visible, 100*(halfW/visible-1)))
print()
print('要让巨幕正好铺满 47.5 度视场，z=3 时 halfW 应为 %.4f' % visible)
print('对应 screenDeg = %.2f 度' % (2*math.degrees(math.atan2(visible,z))))
