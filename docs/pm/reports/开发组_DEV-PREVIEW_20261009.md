# 开发组 DEV-PREVIEW:无眼镜视角模式(手机陀螺仪=头动) 20261009

**状态**:完成(含返工续)。基线 94b8721(V3-PAD 合流后),`app/build.sh` 六步+[7/7] 单元测试全过(136 用例绿),装机 SM-F7310(本机 127.0.0.1:5555)无眼镜完整自测,FATAL=0,force-stop 交还。
**改动范围**:`app/src/com/vrglass/glasstheater/DeskPreviewActivity.java` 单文件 +55/−4。**VrGlRenderer / desk 包 / PhoneGazeSource 零触碰**(git status 佐证)。

---

## 1. 接入点选择:喂 VrGlRenderer.setPose(现成入口,渲染器零改动)

### 1.1 为什么是那里

先读了 VrGlRenderer 的位姿输入面与 GlassPresentation 的透传链,确认眼镜 IMU 的完整通路:

```
眼镜链:ImuReader(→Mahony)→ GlassPresentation.setPose → VrGlRenderer.setPose
        → mPoseLock/mQ 快照 → GL 线程 snapshotQ() ─→ DeskScene.setHeadPose(射线起点头锚定,docs/07 §2)
                              → GL 线程 snapshotView() → 视图矩阵 R(G)ᵀ(场景/巨幕随头动)
```

`setPose(x,y,z,w)` 本就是 public 入口、mPoseLock 线程安全、GL 线程每圈取快照——**预览侧直接调用它即把手机位姿灌进眼镜 IMU 的同一条下游管线**,VrGlRenderer 一行未改(红线达标),KNOB/DISTORT 等渲染侧能力天然作用于此路径。

### 1.2 数据语义同构(为什么可以直接直喂)

- **回正语义一致**:PhoneGazeSource.qDelta =「R(qDelta)·ref = c」的回正后相对姿态(回正后=恒等);setPose 期望「回正后显示位姿」(恒等=相机中性)。两者恒等语义一致,直喂无固定偏差。
- **轴系一致**:setPose 约定 −ẑ=视线(docs/07 注:Q 数值系=回正体轴 x右/y上/z后);PhoneGazeSource 前向=R(qDelta)·(0,0,-1)(同一约定)。ENL→GL 置换已在 source 内完成(c=x,dz,−dy)。
- **roll 语义**:deltaQuat 取两方向最短弧 → qDelta 的绕前向 roll≈0,与「转头看」(yaw/pitch 为主、roll 最小)的人头语义一致;渲染器 roll 路径(setDeskRoll/rollImg)零涉及。
- **方向核对(推导)**:手机右转 θ → qDelta≈R_y(−θ) → 世界点屏幕(0,0,−d) 在相机系 x′=−d·sinθ<0,即「头右转,世界相对视野左移」= 正确头动语义;pitch 对称成立。装机实测截图与手持转向观感一致(mode1_view.png)。

### 1.3 接线本体(Sink 回调内三行分派)

```java
mGaze.start(this, new PhoneGazeSource.Sink() {
    @Override public void onGaze(float[] qDelta, float yawDeg, float pitchDeg) {
        if (mScene == null) return;
        if (mGazeMode == GAZE_OFF) return;   // 全关: 两槽都不喂, 场景静止
        mScene.onHandlePose(qDelta);         // 射线(现状); 视角模式下=头向射线(光标居中)
        if (mGazeMode == GAZE_VIEW && mGl != null) {
            mGl.setPose(qDelta[0], qDelta[1], qDelta[2], qDelta[3]);   // 位姿槽=眼镜 IMU 同一入口
        }
    }
});
```

RAY 分支与改前逐位一致(仅 onHandlePose);PhoneGazeSource 实例为预览私有(onCreate 自建),与主链(GlassService 所有权)无交叉——其本体零改动,本批只是 Sink 回调的消费者分派。

## 2. 三模式交互

| 模式 | 按钮文字/HUD 状态行 | 位姿槽 setPose | 射线槽 onHandlePose | 场景表现 |
|---|---|---|---|---|
| 射线(现状) | `陀螺仪:射线` / `预览 📱 x% · 射线` | 不喂(恒等) | 喂 | 场景固定中性,指针随手机 |
| 视角(新) | `陀螺仪:视角` / `… · 视角` | **喂(qDelta)** | 喂(同一 qDelta) | 场景随手机转动;射线=头向(光标居中,「看哪点哪」) |
| 全关 | `陀螺仪:关` / `… · 关` | 不喂 | 不喂 | 完全静止 |

- **切换入口**:顶栏中央新增「陀螺仪」按钮,点按循环 射线→视角→关;与既有「单眼/双目」(左)、「退出」(右)并排,不占用点屏/音量键(它们仍是场景确认)。
- **状态提示**:切换即 ①按钮文字更新(常驻态) ②HUD 状态行更新(场景内常驻) ③toast 白话提示(瞬态)——三重冗余,截图可证。
- **切换即回正(防残留)**:任一模式切换先把 setPose 与射线槽回恒等(射线模式=改前现状:场景固定中性,不残留上一次头角度),射线/视角模式再 `PhoneGazeSource.recenter()` 重记参考——下一帧 qDelta 从恒等渐入,无跳变。GL 重建(surfaceChanged)同样 recenter,保证确定性。
- **回正保留**:双指触屏=recenter(既有交互)在视角模式下=「回到中性视角」,继续可用。

## 3. 自测证据(无眼镜,SM-F7310 本机,截图于 docs/pm/reports/dev_preview_shots/)

| 文件 | 证据点 |
|---|---|
| `mode0_ray.png` | 射线模式:按钮/HUD=射线;场景中性(地平线水平、底座居中);射线随手机指向右下 |
| `mode1_view.png` | 视角模式:按钮/HUD=视角;场景随手机当前持握角度大幅转动(与 mode0 对比=头动生效) |
| `view_diston.png` | 视角模式+diston:VdDiag 回执「畸变[开 …]」;巨幕带内容预扭曲 |
| `view_distoff.png` | 视角模式+distoff:回执「畸变[关 …]」;同机位 A/B 对照,环境球/面板/底座原样(与 DEV-DISTORT 报告 §5 结论一致) |
| `mode2_off.png` | 全关:按钮/HUD=关;场景回中性且静止(切换即回正生效) |

**日志证据(logcat)**:
- 位姿槽实时进流:`渲染侧Q q=[0.032 -0.117 0.367 0.922] age=8ms` → 次秒 `q=[0.069 -0.393 -0.184 0.898] age=5ms`——相邻两秒四元数大变化+age 个位毫秒=手机在转、位姿槽在收、渲染在消费。
- DISTORT 同管线生效:diston 后 23ms `VrGlRenderer: DEV-DISTORT warp mesh 就绪 32x24 段`——warp 路径在预览内真实懒建激活(与眼镜同代码路径)。
- **FATAL=0**:全程 crash 缓冲与主缓冲 `FATAL EXCEPTION` 计数均为 0。

**环境球/空间参照**:desk 场景自带环境球(只随视角旋转)+底座/面板组+地平线,视角转动参照充分(本批无需新增场景元素)。

## 4. DES-06 重设计的预览验收步骤(下游 DEV-DESK3D 批使用)

无眼镜即可对 3D 桌面重设计做「头动视角」验收,规程:

1. **装机**:`bash app/build.sh` 全过 → `adb -s 127.0.0.1:5555 install -r app/build/GlassTheater.apk`。
2. **进预览**:`adb shell am start -n com.vrglass.glasstheater/.MainActivity --es open deskpreview`(约 1s 开机动画后场景出现;黑色 Logo 期=BootAnimPlayer,非异常)。
3. **切视角模式**:点顶栏中央「陀螺仪」按钮一次(射线→视角;adb:`input -d <逻辑屏id> tap 374 36`,本机逻辑屏 1;按钮 bounds 以 `uiautomator dump` 为准)。
4. **视角跟随验收**:手持手机转动(手机背面指向目标,取景框握持)→ 场景应随转随停,环境球/地平线为参照;双指触屏=回中性。验收要点:场景移动方向与头动语义一致(右转→世界左移)、无漂移(ROTATION_VECTOR 零漂)、无跳变。
5. **DES-06 版式验收**:转动视角逐一检查 面板层级/底座五格(媒体库/设置/投屏/巨幕/返回)/应用网格 2×4 翻页/设置 ViewPanel 滑条 在非中性视角下的可读性与命中(点屏/音量键=确认,射线=头向居中光标)。
6. **畸变叠加验收**:`am broadcast -a com.vrglass.glasstheater.DIST_ON/OFF -n com.vrglass.glasstheater/.VdDiagReceiver` A/B 各截一张——巨幕带内容变形差可见,场景元素应原样。
7. **退出交还**:adb 返回键或「退出」按钮;批量脚本用 `am force-stop com.vrglass.glasstheater`。
8. **回归判据**:三模式循环一轮无崩溃;logcat crash 缓冲 FATAL=0;切回射线模式场景回中性(现状语义)。

## 5. 遗留

1. **KNOB 外推本体不在预览复现**(与任务书预期的出入,诚实标注):外推算法位于 ImuReader 推送侧(陀螺短时外推后才 setPose),预览喂的是 PhoneGazeSource,不经 ImuReader——预览能验证的是**外推所灌入的同一 mQ 消费管线**(snapshotView/snapshotQ/场景头锚),外推量本身仍需眼镜 IMU 链实测。DEV-DESK3D 镜下验收时顺带 `pred8/pred16` 对照即可。
2. **单源语义**:视角模式下射线=头向(同一 qDelta),无法同时仿真「独立手柄」;后续可评估接 V3-PAD 的 VirtualPadSource 做双源预览(头=手机陀螺仪+柄=面板)。
3. **adb 交互通道**:本机为多逻辑屏折叠机,`input` 默认打到非激活逻辑屏 0,须 `input -d 1`;已写入 §4 规程,防下游复验踩坑。
4. ROM「Scene 辅助服务」toast 周期性遮挡屏幕(系统工具箱行为,非本应用);开机动画期截图偏暗为 BootAnimPlayer 正常表现。

## 6. 返工续

- **中断原因**:本批首次构建/重构建两次被同工作区并发批(V3-PAD)的中间态编译错打断(GlassService 引用未落盘的 CtrlPadActivity、VirtualPadSource.refreshPadText 未定义)——非本批改动缺陷;按「不动他人文件」纪律轮询等待。
- **恢复基线**:PM 通知 V3-PAD 合流(3fc4b22/6e9dd06/71fe861/3aa9bb7,符号完整、136 用例绿)后,于 94b8721 重建:六步+[7/7] 全过,`tools/run_tests.sh` 136 用例全绿(11+8+7+47+11+20+21+11)。
- **改动保全**:本批 DeskPreviewActivity(+55/−4,含中断前已完成的「切换即回正」微调)在合流中完好,重测前逐条核对(三模式接线/applyGazeMode 回正逻辑)。
- **重测结论**:§3 全部证据为恢复基线后重测所得(首测证据因 relaunch 作废,含一次误截 BootAnim 期的排查截图已清理);期间定位并解决 `input tap` 逻辑屏问题(§5.3)。
- **交付**:装机→自测→截图→FATAL=0→`am force-stop` 交还,全链闭环。

—— 开发组 DEV-PREVIEW,2026-10-09
