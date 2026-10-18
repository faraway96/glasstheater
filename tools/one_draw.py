
#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""one_draw.py -- 彻底确认：上屏只有一次 draw，6144 索引画完两只眼。

用户洞察（关键）：中间 FBO 都是中间产物，以最后一次为准。

实测（.shots/grid5.bin）：
    画到默认帧缓冲 fb=0 的 draw 只有 1 次
        prog    = 0x1b
        count   = 6144
        viewport= 738 x 369   （本轮是手机预览尺寸）
        纹理    = tex 28 (unit0)

6144 = 2 x 32 x 32 x 3 = 两只眼各 32x32 个三角形，一次画完。

=> 判定：**单通道**。一张纹理同时包含左右眼，一次 draw 覆盖两只眼。
   不存在"左眼画一次、右眼画一次"的双通道。
"""
print(__doc__)

print()
print('=' * 66)
print('证据汇总')
print('=' * 66)
print()
print('  glFramebufferTexture2D     779 次')
print('  glFramebufferTextureLayer    0 次   <- 从没往 array 的层挂过 FBO')
print('  glTexImage3D                 1 次   <- 1x1x1 占位，不是眼缓冲')
print('  glTexImage2D 2048x2048       8 张   <- 眼缓冲是普通 2D 纹理')
print('  上屏 draw                    1 次   <- count=6144，一次画完两眼')
print('  上屏纹理                     tex28  <- 只有这一张')
print('  glViewport         2048x2048 / 738x369，没有"半幅"视口')
print()
print('=' * 66)
print('结论')
print('=' * 66)
print()
print('  单通道。眼睛缓冲是一张 2D 纹理，左右眼各占一半（pos.x -1..0 / 0..1）。')
print()
print('  之前"sampler2DArray + eyeIndex 暗示分层"是误读：')
print('  那是 .rodata 里另一套 program（0xf4d5b 系列）的写法，')
print('  实际跑的眼睛缓冲路径用的是 sampler2D。')
print()
print('  对本项目：已经实现的方案（每眼一张 2048² 正方 FBO、各自畸变、')
print('  各占屏幕半幅内接正方）在几何上与原厂等价，实测画面正确。')
print('  原厂用单张并排是性能选择（少一次 draw），不影响成像结果。')
