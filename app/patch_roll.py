# -*- coding: utf-8 -*-
# 桌面全局 roll 补丁: 场景/boot/视频墙双眼同 roll; 纯巨幕保持 rL/rR; 预览 mono 不受影响
import io, sys

BASE = '/storage/emulated/0/Aicode/Vrglass/app/src/com/vrglass/glasstheater/'

def patch(path, pairs):
    fp = BASE + path
    s = io.open(fp, encoding='utf-8').read()
    for i, (old, new) in enumerate(pairs):
        n = s.count(old)
        if n != 1:
            print('FAIL %s #%d count=%d' % (path, i, n))
            print('--- anchor head ---')
            print(old[:120])
            sys.exit(1)
        s = s.replace(old, new)
    io.open(fp, 'w', encoding='utf-8').write(s)
    print('OK', path)

# 1) VrGlRenderer: 场景双眼用 mDeskRoll; 视频墙桌面模式用 mDeskRoll
patch('VrGlRenderer.java', [
    (
        'drawSceneEye(sc, snapshotView(), 0, 0, W, H, 0);',
        'drawSceneEye(sc, snapshotView(), 0, 0, W, H, mDeskRoll);'
    ),
    (
        'float[] V = snapshotView();\n'
        '                    drawSceneEye(sc, V, 0, 0, W / 2, H, 0);      // 实测: 场景与视频 quad 不同, 不需要半屏 roll 补偿\n'
        '                    drawSceneEye(sc, V, W / 2, 0, W / 2, H, 0);',
        'float[] V = snapshotView();\n'
        '                    drawSceneEye(sc, V, 0, 0, W / 2, H, mDeskRoll);\n'
        '                    drawSceneEye(sc, V, W / 2, 0, W / 2, H, mDeskRoll);'
    ),
    (
        'int vL = mScene != null ? mDeskRoll : rL;',
        '__SENTINEL_VL__'
    ),
])

# 1b) 视频墙桌面模式双眼同 roll: vL/vR 定义行 + 四处调用
fp = BASE + 'VrGlRenderer.java'
s = io.open(fp, encoding='utf-8').read()
if '__SENTINEL_VL__' in s:
    s = s.replace('__SENTINEL_VL__',
                  'int vL = mScene != null ? mDeskRoll : rL;   // 桌面=双眼同 roll(实测半屏同向旋转); 纯巨幕=原 rL/rR')
    s = s.replace('int vR = mScene != null ? mDeskRoll : rR;',
                  'int vR = mScene != null ? mDeskRoll : rR;')
else:
    # 插入 vL/vR 定义(在 if (mSbs3d) 之前, 场景块之后)
    anchor = '                }\n                if (mSbs3d) {\n                    drawEye3d(prog3, aPos3, aUV, uMVP, uST3, uCrop3, uTex3,\n                            xform, cx0, cy0, midX, cy1, 0, 0, W / 2, H, eyeW, vh2b, rL);'
    assert s.count(anchor) == 1, 'vl-anchor=%d' % s.count(anchor)
    s = s.replace(anchor,
        '                }\n'
        '                int vL = mScene != null ? mDeskRoll : rL;   // 桌面=双眼同 roll(实测半屏同向旋转); 纯巨幕=原 rL/rR\n'
        '                int vR = mScene != null ? mDeskRoll : rR;\n'
        '                if (mSbs3d) {\n'
        '                    drawEye3d(prog3, aPos3, aUV, uMVP, uST3, uCrop3, uTex3,\n'
        '                            xform, cx0, cy0, midX, cy1, 0, 0, W / 2, H, eyeW, vh2b, vL);')
    s = s.replace('xform, midX, cy0, cx1, cy1, W / 2, 0, W / 2, H, eyeW, vh2b, rR);',
                  'xform, midX, cy0, cx1, cy1, W / 2, 0, W / 2, H, eyeW, vh2b, vR);')
    s = s.replace('xform, cx0, cy0, cx1, cy1, 0, 0, W / 2, H, vw2, vh2b, rL);',
                  'xform, cx0, cy0, cx1, cy1, 0, 0, W / 2, H, vw2, vh2b, vL);')
    s = s.replace('xform, cx0, cy0, cx1, cy1, W / 2, 0, W / 2, H, vw2, vh2b, rR);',
                  'xform, cx0, cy0, cx1, cy1, W / 2, 0, W / 2, H, vw2, vh2b, vR);')
io.open(fp, 'w', encoding='utf-8').write(s)
print('OK video wall vL/vR')

# 2) DeskScene: boot roll 字段/注入 + draw 传参
patch('desk/DeskScene.java', [
    (
        '    private BootAnimPlayer mBoot;',
        '    private BootAnimPlayer mBoot;\n'
        '    private volatile int mBootRoll;                    // boot 全屏 quad 全局 roll(渲染器注入)'
    ),
    (
        '                mBoot.draw(vpX, vpY, vpW, vpH);',
        '                mBoot.draw(vpX, vpY, vpW, vpH, mBootRoll);'
    ),
    (
        '    /** P4: 组渐变步进',
        '    /** 渲染器每帧注入 boot 全局 roll(与场景/视频墙同值) */\n'
        '    public void setBootRoll(int r) { mBootRoll = r; }\n\n'
        '    /** P4: 组渐变步进'
    ),
])

# 3) BootAnimPlayer: roll 参数 + 旋转过扫
patch('desk/BootAnimPlayer.java', [
    (
        '    void draw(int vpX, int vpY, int vpW, int vpH) {',
        '    void draw(int vpX, int vpY, int vpW, int vpH, int rollDeg) {'
    ),
    (
        '        Matrix.setIdentityM(m, 0);\n'
        '        Matrix.scaleM(m, 0, sx, sy, 1);',
        '        Matrix.setIdentityM(m, 0);\n'
        '        Matrix.rotateM(m, 0, rollDeg, 0, 0, 1);          // 全局 roll(与场景/视频墙同值)\n'
        '        Matrix.scaleM(m, 0, sx * 1.5f, sy * 1.5f, 1);    // 旋转过扫, 防露角'
    ),
])

# 4) GlassPresentation: roll 透传
patch('GlassPresentation.java', [
    (
        '    /** IMU 位姿(x,y,z,w 回正后);GL 线程每圈取用 */',
        '    /** 桌面全局 roll(度): 场景/boot/视频墙双眼同值; 纯巨幕忽略 */\n'
        '    public void setDeskRoll(int r) {\n'
        '        mDeskRollP = r;\n'
        '        if (mGl != null) mGl.setDeskRoll(r);\n'
        '    }\n'
        '    public int getDeskRoll() { return mDeskRollP; }\n'
        '    private volatile int mDeskRollP;\n\n'
        '    /** IMU 位姿(x,y,z,w 回正后);GL 线程每圈取用 */'
    ),
    (
        '        if (mDeskScene != null) mGl.setScene(mDeskScene);',
        '        if (mDeskScene != null) {\n'
        '            mGl.setScene(mDeskScene);\n'
        '            mGl.setDeskRoll(mDeskRollP);\n'
        '        }'
    ),
])

# 5) GlassService: 默认 90°, 进场自动回正, deskcw 循环
patch('GlassService.java', [
    (
        '        p.setScene(scene);\n'
        '        p.set3dof(true);\n'
        '        p.show();',
        '        p.setScene(scene);\n'
        '        p.set3dof(true);\n'
        '        p.setDeskRoll(90);                          // 镜下实测: 半屏同向旋转, 默认 +90(可 deskcw 循环)\n'
        '        p.show();'
    ),
    (
        '        startDeskImu();\n'
        '        syncPhoneGaze();   // C2: 源=2 时手机陀螺仪射线接管(docs/00 §2)',
        '        startDeskImu();\n'
        '        syncPhoneGaze();   // C2: 源=2 时手机陀螺仪射线接管(docs/00 §2)\n'
        '        // 进场自动回正: IMU 参考系=启动时姿态, 2.5s 后把"正前"定为当前视线\n'
        '        mHandler.postDelayed(new Runnable() { @Override public void run() {\n'
        '            if (mIdle != null) {\n'
        '                com.vrglass.glasstheater.desk.SettingsUi.recenterAll(mImu, mPhoneGaze);\n'
        '                android.util.Log.i("GlassService", "桌面: 自动回正(正前=当前视线)");\n'
        '            }\n'
        '        }}, 2500);'
    ),
    (
        '            else if ("deskcw".equals(cmd)) {   // 桌面滚转微调(镜下 90° 步进循环)\n'
        '                DESK_ROLL = (DESK_ROLL + 90) % 360;\n'
        '                toast("桌面滚转 → " + DESK_ROLL + "°");\n'
        '            }',
        '            else if ("deskcw".equals(cmd)) {   // 桌面滚转微调(镜下 90° 步进循环)\n'
        '                DESK_ROLL = (DESK_ROLL + 90) % 360;\n'
        '                if (mIdle instanceof GlassPresentation) {\n'
        '                    ((GlassPresentation) mIdle).setDeskRoll(DESK_ROLL);\n'
        '                }\n'
        '                toast("桌面滚转 → " + DESK_ROLL + "°");\n'
        '            }'
    ),
])

print('ALL PATCHES APPLIED')
