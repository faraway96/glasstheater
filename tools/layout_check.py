#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""layout_check.py -- 验证 2048x2048 的双眼几何布局。

事实：
  glViewport / glTexImage2D = 2048 x 2048（单张）
  左眼 pos.x in [-1,0]  右眼 pos.x in [0,1]   （NDC，uMVPMatrix=I）
  drawElements count = 6144 = 2 x 32 x 32 x 3，一次画完整块网格

如果 NDC 直接铺满 2048 视口，则：
  左眼占据 NDC x[-1,0] -> 视口 x[0, 1024]
  右眼占据 NDC x[ 0,1] -> 视口 x[1024, 2048]
  每眼 1024 x 2048  -> 宽高比 0.5，纵向被压 2 倍

若用 uMVPMatrix 把 x 缩 2 倍：
  左眼 NDC x[-0.5,0] -> 视口 x[512,1024]
  右眼 NDC x[ 0,0.5] -> 视口 x[1024,1536]
  每眼 512 x 2048 -> 更糟

结论：单张 2048^2 塞两眼必然横向减半。要正方每眼必须两张（array/two-attachment）。
"""
print('== 2048x2048 单张摆放两眼 ==')
print('  左眼 NDC x[-1,0] -> 视口像素 x[0,1024]   -> 1024x2048 (宽高比 0.5)')
print('  右眼 NDC x[ 0,1] -> 视口像素 x[1024,2048] -> 1024x2048 (宽高比 0.5)')
print('  => 每眼都不是正方形，纵向被压 2 倍')
print()
print('== 面板 3200x1600，SBS 对半 ==')
print('  每眼面板 = 1600x1600 正方形')
print('  眼纹理 2048x2048 正方形 -> overscan = 2048/1600 = %.3f' % (2048/1600.0))
print('  => 眼纹理必须是「每眼一张正方 2048」')
print()
print('== 但实测只有一张 2048^2 的 glTexImage2D ==')
print('  且 uniform 是 sampler2DArray + eyeIndex')
print('  => 极可能是 GL_TEXTURE_2D_ARRAY：2048x2048x2 层，')
print('     glTexImage2D(width=2048,height=2048,ifmt=GL_RGBA8) 只是逐层上传的其中一层，')
print('     或由 glTexImage3D 建 array 后再用 glTexSubImage2D 逐层填。')
