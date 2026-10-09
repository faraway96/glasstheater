# 开发组 DEV-CMDPAD:测试基建批(指针投影抽取+陀螺黄金用例+命令手柄) 20261009

**状态**:完成。基线 57b40ae(DEV-PREVIEW 后最新 HEAD),`tools/run_tests.sh` **232 用例全绿**(原 136 + 新增 96),`app/build.sh` 七步过,装机 SM-F7310(127.0.0.1:5555)冒烟 FATAL=0,`tools/cmdpad_demo.sh` 实机 **8/8 断言全过**,force-stop 交还。
**用户原话→落点**:「陀螺仪数据转 2D 坐标/空间坐标,验证算法正确性」→ A/B 两块纯函数抽取+黄金用例;「命令手柄,命令控制指针/按钮/陀螺仪数据」→ C 命令手柄(cmd 总线+broadcast 双通道,adb 一行驱动)。

---

## 0. 交付摘要

| 块 | 内容 | 状态 |
|---|---|---|
| A | `PointerProjector` 纯静态抽取(handlePose/mGazeSink 变薄壳,零行为变化)+ `GyroProjectTest` 36 用例 | ✅ |
| B | `GyroIntegrationTest` 35 用例(陀螺积分收敛±5°/回正语义/KNOB 外推方向与右乘契约;`applyGyroExtrapolation` 仅放宽包私有) | ✅ |
| C | `CmdPadSource`(命令数据源,VirtualPadSource 同构)+ cmd 总线 9 分支 + `CmdPadReceiver`(exported 白名单)+ `tools/cmdpad_demo.sh` | ✅ 默认关,8/8 跑通 |

新增文件 6:`app/src/.../PointerProjector.java`、`CmdPadSource.java`、`CmdPadReceiver.java`;`app/tests/.../GyroProjectTest.java`、`GyroIntegrationTest.java`、`CmdPadSourceTest.java`;新脚本 `tools/cmdpad_demo.sh`。改动 4:`GlassService.java`(只增分支/私有方法/薄壳化)、`ImuReader.java`(仅可见性)、`AndroidManifest.xml`(.receiver 声明)、`tools/run_tests.sh`(注册 3 套件)。**VrGlRenderer/desk 包零触碰**。

---

## 1. 块 A:指针投影抽取(VER-02 §2.4 接缝)与映射假设

### 1.1 抽取本体(同输入同输出,逐字搬移)

`handlePose` 原公式(`:796-799`)→ `PointerProjector.project(pitchTilt, rollTilt, contentS, k, invertX, invertY, out2)`:

```
sx = invertX!=0 ? -1 : 1(作用于 roll);sy = invertY!=0 ? -1 : 1(作用于 pitch)
fx = S/2 + roll·k    (右倾 → 右移;磁航向对角退化已弃,滚转横向稳定的现行回退态)
fy = S/2 − pitch·k   (俯仰 → 上下)
```

`mGazeSink` 原公式(`:472-473`)→ `projectGaze(yawDeg, pitchDeg, contentS, k, sens, out2)`:`fx=S/2+yaw·k·sens, fy=S/2−pitch·k·sens`。**映射假设**:两条路径输入语义不同(倾斜源 pitch/roll+反转开关 vs 陀螺源 yaw/pitch+灵敏度),故分列两法不合并参数表;钳位统一 `clampCoord(v,S)`=原 `clampf(v,120,S-120)`(EDGE=120 单一来源)。**留在服务侧不抽**:One Euro 滤波与 60Hz 节流(时序状态)、调试欧拉角回显(mYaw/mPitch/mRoll)、padgyro 命令路径(见 §3)。handlePose 现为薄壳:getTilt→project→filter→clamp→回显。

### 1.2 GyroProjectTest 黄金用例表(S=1600,K=22;容差 ±2%,居中/钳位精确)

| 输入(pitch°,roll°) | 开关 | 期望 2D | 实测 | 断言 |
|---|---|---|---|---|
| (0,0) | 任意 | (800,800) | 精确 | G1 居中与 K/开关无关 + 纯函数两次逐位同 |
| (0,30) 右倾 | 0/1 | (1460,800) | 1460 | G2 方向+±2% |
| roll 0→10→30 | 0/1 | x 严格递增 | ✓ | G3 单调;线性扫描 −35..35 步5 全 ±2%;±30 等距对称 |
| (20,0) 抬头 | 0/1(默认反转) | (800,1240) | 1240 | G4 反转语义(2026-10-08 实测:倾斜上下反)+单调 |
| (20,0) | invertY=0 | (800,360) | 360 | G4 关反转 |
| (0,30) | invertX=1 | (140,·) | 140 | G5 镜像等大 |
| (0,±40) 屏外 | 0/1 | 钳 1480/120 | 精确 | G6 钳位生效+边界含等号+幂等;钳位沿 30.909°=1480 |
| gaze yaw10/pitch5 | sens=1 | (1020,690) | ✓ | G7 yaw→x+/抬头→y−;sens=2 线性 (1240,580);yaw=±31 屏外钳 120/1480 |

36 用例覆盖:方向正确性/单调性/线性±2%/开关镜像/钳位边界/居中不变性/纯函数无漂移。

---

## 2. 块 B:陀螺积分→空间坐标黄金用例

### 2.1 映射假设(先探针定值,后写断言——黄金值来自实现实测而非拍脑袋)

AttitudeSolver 契约(与 AttitudeSolverTest 同):水平 accel=(0,0,1);**转轴与重力同轴时(z 轴)加速度计不对抗,纯积分收敛;转轴与重力正交时(y 轴)Mahony 修正对抗,收敛到稳态平衡**(90°/s×1s 实测 −73.28°,非 90°)——据此 z 轴作「收敛±5°」黄金序列,y 轴作「方向性/单调性」序列。外推契约:体轴系**右乘** Δq(Q̇=½Q⊗ω_body 推导),与 solver 单步积分同约定。

### 2.2 黄金用例表

| 合成序列 | 期望 | 实测 | 断言 |
|---|---|---|---|
| z 轴 90°/s×1s,accel(0,0,1) 恒定 | roll 89.94±5;quat≈{0,0,.7071,.7071} 归一 | 89.94 / {0,.00000,.70710,.70712} | I1 四元数+欧拉双断言 |
| z 轴 ×0.5s | roll 45±5 | 44.999 | I1 半程单调 |
| y 轴 +90°/s×1s | Δyaw=−73.28(方向锚定) | −73.28 | I2 ±7 容差 |
| y 轴 −90°/s×1s | 反号,|Δ| 对称 ≤1 | +73.28 | I2 方向反转 |
| y 轴 ×0.5s | |Δ|=40.10 < 73.28 | 40.10 | I2 阻尼下仍单调 |
| x 轴 90°/s 至 45°,accel=(0,sinθ,cosθ) 随转(物理一致) | pitch 45.20±5,yaw/roll≈0 | 45.20 | I3 |
| 转后 recenter() | quat=identity(1e-3) | 精确 | I4 回正语义;续转 0.5s Δ=−30.83 从新参考起算 |
| 外推 identity+(0,90°/s,0) dt=4/8/16ms | yaw −0.36/−0.72/−1.44°,线性,与 solver 单步一致 | 全中(1e-4 quat 逐分量同) | I6 方向+线性+同轴推进 90°→90.72° |
| 外推 z90° 姿态 +(90°/s,0,0) 8ms | ≡ q⊗Δq(右乘参考实现,1e-4) | ✓ | I7 右乘契约(非平行轴下左乘可区分,防回归成世界系左乘) |
| 静止 0.001 rad/s(<阈值 0.02)/NaN/全零 | 返回 false,q 不变 | ✓ | I5 防御;dt=0 → true 但零位移 |

35 用例。`ImuReader.applyGyroExtrapolation` private→包私有(仅测试可见性,同 plausible 的 DEV-T2 先例,逻辑零改动)。

---

## 3. 块 C:CmdPad 命令手柄(运行时 E2E 工具)

### 3.1 架构(只增数据源,不改管线)

```
adb broadcast ──→ CmdPadReceiver(exported 白名单+数值 extras 钳位)
                      │ 全部转 cmd 串(语义单源)
in-app ─────────→ GlassService.onStartCommand 新分支(padon/padoff/padmove/padup/
                      │           padtap/padbtn/padgyro/padstate)
                      ▼
                CmdPadSource.get()(active 门:默认关)
                      ▼
        mCmdPadHost(与 mVPadHost 同位同链):onTouch→mDeskScene+handleTouch
        onButton→mDeskScene+maybeDoubleTapRecenter+handleButton
        onPose→PointerProjector.projectGaze 直写 mPtrX/Y+pushPose(与 mGazeSink 同式)
```

- **padon 语义**:记当前指针源→`setPointerSrc(1)`(触点绝对映射管线,padmove/padtap 落点通道;经官方 setter,SrcListener→syncPhoneGaze 幂等,手机源照常启停)→开门。**padoff**:自动抬手防悬挂笔画→还原 padon 前源(实测 还原=2 ✓)。不碰 ctrltype/BLE——真柄优先级不受影响,模拟类型(t3/t4)下只是追加一个命令源。
- **唯一管线读点变化**:`ctrlOnline()` T1 分支追加 `|| mCmdPad.isActive()`——padon 调试语义下无真柄指针也可见;默认关时该项恒 false,短路后与旧式逐位一致。
- **padgyro 直写指针**与 padmove(触摸绝对)后写者赢,同多源既有语义;handlePose 原路径零触碰。

### 3.2 命令一览

| 命令(cmd 总线) | broadcast 动作(--ei/--ef extras) | 语义 |
|---|---|---|
| `padon` / `padoff` | `CMDPAD_ON` / `CMDPAD_OFF` | 开/关命令手柄(默认关);padoff 还原指针源 |
| `padmove x y` | `CMDPAD_MOVE` x,y(0..255) | 触点绝对值落笔/拖动;首次自动落笔;越界钳位 |
| `padup` | `CMDPAD_UP` | 抬手收笔(幂等) |
| `padtap [x y]` | `CMDPAD_TAP` x,y(缺省 127,127) | 完整轻点笔画:收前笔→落笔→bit1 down/up→抬手(服务侧位移<40 命中) |
| `padbtn N down\|up` | `CMDPAD_BTN` bit(0..5),down(1/0) | 按钮直发:0扳机 1触摸按压 2/3 4Home(短按退 VD) 5返回(收浮层) |
| `padgyro yaw pitch` | `CMDPAD_GYRO` yaw,pitch(度) | 陀螺数据→指针(yaw 右转+/pitch 抬头+,±180/±90 钳位,sens 生效) |
| `padstate` | —(诊断) | logcat 一行状态(active/src/还原值/最近触点)+toast |

命令换算:内容坐标→触点 `x255 = x1600/1600×255`(如 Dock 亮度格中心 970,1347 → 155,215)。

### 3.3 双通道说明(实机验证)

- **broadcast(adb 唯一可用通道)**:本机 ROM 禁 shell 直启 service(`am start-foreground-service` 报 `Requires permission not exported`,与 VdDiagReceiver 时代结论一致),已实测;receiver 收到后经 `GlassService.cmdPad(c,cmd)`→sendCmd 转同一条 cmd 总线,无第二套解析。
- **cmd 总线**:in-app 路径(通知/面板/未来手机端遥控)与 broadcast 共用;shell 直启被 ROM 拦不构成缺陷(设计如此)。

---

## 4. 演示脚本用法与实机结果

```bash
# 单设备: bash tools/cmdpad_demo.sh
# 多设备: ADB_SERIAL=127.0.0.1:5555 bash tools/cmdpad_demo.sh
```

前置:眼镜在屏(2D 待机)+服务运行(手机端开一次 App);**无需真手柄**。流程:padon → padmove×5 画正方形(878,753→1506,753→1506,1380→878,1380→闭合 内容坐标)+padup → padtap(155,215) 点 Dock 亮度格(托盘浮层开) → padbtn5 收浮层 → padgyro 30/0、30/20、0/0 扫视角 → padoff。

实机(SM-F7310,14:49):**8/8 断言全过**,logcat 实录:`cmdpad on(指针源 1, 还原=2)` → 5×padmove+padup → `手柄: 触摸按压点击`+`cmdpad padtap 155 215` → `padbtn 5 down/up` → 3×padgyro → `cmdpad off`。镜下目视项(脚本无法断言,已留提示):正方形轨迹/托盘开合/指针随 padgyro 移动。冒烟全程 FATAL=0,force-stop 交还(进程数=0)。

## 5. 用户/验证组怎么用它做自动化

1. **回归冒烟(无硬件)**:`ADB_SERIAL=<serial> bash tools/cmdpad_demo.sh` 一条命令,退出码即结果(0=过);CI 可直接消费。logcat 断言模式:`logcat -d -s GlassService | grep 'cmdpad padtap 155 215'`。
2. **指针自动化**:坐标全在 1600 内容坐标系(`StandbyView.hit()` 同一命中表),`padtap` 前无需知道 255 刻度——`x255=x1600×255/1600` 一行换算;点哪个格查 StandbyView 的 RG_ 矩形即可,免 UI 自动化(折叠屏机上 UI 自动化会与外屏操作互相干扰,VER-02 已记录)。
3. **A/B 对比**:真柄/模拟柄/命令柄三源可随时切(padon/padoff 不动 ctrltype),同机复现「同一序列在真柄 vs 命令柄」行为差;`padstate` 出诊断行。
4. **算法验证**:A/B 黄金用例进 `run_tests.sh`(232 用例),验证组改投影/积分参数后跑一遍即知方向性/单调性/收敛是否破坏;断言器 T.java 零依赖,加用例照 GyroProjectTest 抄。

## 6. 红线自检

- **行为保持**:padoff 态逐位同旧(ctrlOnline 短路短路实证);A/B 抽取纯函数搬移,黄金用例同输入同输出钉死;OneEuro/节流/回显留在服务侧原序。
- **VrGlRenderer/desk 零触碰**(git status 佐证)。
- **禁 lambda/三方库**:全部匿名内部类/手工解析;测试零依赖。
- **刹车令**:无新 public static 可变字段(CmdPadSource 单例经私有 sInst;服务侧 mCmdPadSrcRestore/mCmdPadProj 均私有实例)。
- **run_tests 232 全绿**(136+96);build 七步过;装机冒烟 FATAL=0。

## 7. 遗留与建议

1. `padgyro` 在 src==1 且笔画接触中会被触摸绝对映射覆盖(后写者赢)——与真柄多源语义一致,非缺陷;自动化时 padgyro 与 padmove 不要交叠。
2. 托盘开合(R_BRI→toggleTray)无 logcat 痕迹,脚本断言停在「点击命中」一层;如需全自动断言可后续给 dispatchStandbyRegions 加一次性 dump(未做,避免超范围)。
3. shell 直启 service 被 ROM 拦是平台事实;若未来要 cmd 总线直达 adb,需 Shizuku shell 通道(项目已有基础设施,另行立项)。
4. 眼镜未插时命令照常流动(logcat 断言全过),仅无画面;镜下目视项待下次插眼镜时由用户/验证组复核(脚本已标注)。
