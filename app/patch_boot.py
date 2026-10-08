# -*- coding: utf-8 -*-
# boot 动画 per-eye roll 补偿(与视频墙 rL/rR 同规则; v1 场景保持 0)
import io, sys

BASE = '/storage/emulated/0/Aicode/Vrglass/app/src/com/vrglass/glasstheater/'

def patch(path, pairs):
    fp = BASE + path
    s = io.open(fp, encoding='utf-8').read()
    for i, (old, new) in enumerate(pairs):
        n = s.count(old)
        if n != 1:
            print('FAIL %s #%d count=%d' % (path, i, n))
            sys.exit(1)
        s = s.replace(old, new)
    io.open(fp, 'w', encoding='utf-8').write(s)
    print('OK', path)

# 1) BootAnimPlayer: draw 增加 rollDeg(绕 NDC z 旋转 + 过扫)
patch('desk/BootAnimPlayer.java', [
    (
        '    void draw(int vpX, int vpY, int vpW, int vpH) {',
        '    void draw(int vpX, int vpY, int vpW, int vpH, int rollDeg) {'
    ),
    (
        '        float[] m = new float[16];\n'
        '        Matrix.setIdentityM(m, 0);\n'
        '        Matrix.scaleM(m, 0, sx, sy, 1);',
        '        float[] m = new float[16];\n'
        '        Matrix.setIdentityM(m, 0);\n'
        '        Matrix.rotateM(m, 0, rollDeg, 0, 0, 1);          // 半屏物理旋转补偿(与视频墙 rL/rR 同规则)\n'
        '        Matrix.scaleM(m, 0, sx * 1.5f, sy * 1.5f, 1);    // 旋转过扫, 防露角'
    ),
])

# 2) DeskScene: mBootRoll 字段 + 渲染器注入 setter + draw 传参
patch('desk/DeskScene.java', [
    (
        '    private BootAnimPlayer mBoot;',
        '    private BootAnimPlayer mBoot;\n'
        '    private volatile int mBootRoll;                    // 本眼 boot roll(渲染器按 rL/rR 注入)'
    ),
    (
        '                mBoot.draw(vpX, vpY, vpW, vpH);',
        '                mBoot.draw(vpX, vpY, vpW, vpH, mBootRoll);'
    ),
    (
        '    /** P4: 组渐变步进',
        '    /** 渲染器每眼注入 boot roll(左 rL/右 rR, 与视频墙同规则) */\n'
        '    public void setBootRoll(int r) { mBootRoll = r; }\n\n'
        '    /** P4: 组渐变步进'
    ),
])

# 3) VrGlRenderer: 每眼注入 boot roll(单眼=rotX, 双目=rL/rR)
patch('VrGlRenderer.java', [
    (
        '                        sc.setHeadPose(snapshotQ());\n'
        '                        drawSceneEye(sc, snapshotView(), 0, 0, W, H, 0);',
        '                        sc.setBootRoll(rotX);\n'
        '                        sc.setHeadPose(snapshotQ());\n'
        '                        drawSceneEye(sc, snapshotView(), 0, 0, W, H, 0);'
    ),
    (
        '                    sc.setHeadPose(snapshotQ());\n'
        '                    float[] V = snapshotView();\n'
        '                    drawSceneEye(sc, V, 0, 0, W / 2, H, 0);',
        '                    sc.setBootRoll(rL);\n'
        '                    sc.setHeadPose(snapshotQ());\n'
        '                    float[] V = snapshotView();\n'
        '                    drawSceneEye(sc, V, 0, 0, W / 2, H, 0);'
    ),
    (
        '                    drawSceneEye(sc, V, W / 2, 0, W / 2, H, 0);\n'
        '                }\n'
        '                if (mSbs3d) {',
        '                    sc.setBootRoll(rR);\n'
        '                    drawSceneEye(sc, V, W / 2, 0, W / 2, H, 0);\n'
        '                }\n'
        '                if (mSbs3d) {'
    ),
])

print('ALL OK')
