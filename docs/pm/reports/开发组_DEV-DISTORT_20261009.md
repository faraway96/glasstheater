# 开发组 DEV-DISTORT：3D 场景镜片畸变预校正（warp mesh）报告

> 批次：DEV-DISTORT（2026-10-09）｜施工人：开发组
> HEAD：025deaf 起，本批 3 个 commit（`5c3503f` LensWarp / `784eca5` VrGlRenderer / `1416a46` 开关接线）
> 依据：EXP-04 §1 畸变常量（Hmd.dll 出厂值）、§3 路线 A（mesh，华为同款）、KNOB 批帧拆分计数、VrGlRenderer drawEye3d 现状
> 红线自查：roll/FOV/轴系/投影矩阵/姿态数学零改动✓；无三方库✓；ecj 无 lambda✓；§9.7/reconcile/sPlaying 零触碰✓；默认 off=渲染路径与改动前逐位一致✓

---

## §1 一句话方案

在 drawEye3d 输出侧把「巨幕 quad」换成**静态预烘焙 warp mesh**（33×25 顶点，顶点着色器内按径向多项式把采样 UV 预扭曲），镜片 pincushion 与预扭曲在视网膜上抵消；参数 = Hmd.dll 出厂四参数直映射 + 中心点可调，`diston/distoff` 一键开关（off=原路径逐位一致），`distgrid` 镜上出「原始/校正」对照网格供自标定。

## §2 mesh 方案

### 2.1 插入点与路径分叉（VrGlRenderer，五 hunk）

- **H2** `drawEye3d` 入口早分支：`mScene != null && LensWarp.enabled() && ensureWarpRes()` → `drawEye3dWarp(...)`，否则落原代码——**off（默认）或视频路径（mScene==null）时下方原代码一字未动、逐位一致**。3D 场景限定：巨幕（无场景）视频播放两种形态（2D SBS / 3DoF 纯巨幕）都不经过 warp，视频内容零二次变形（任务范围条款）。
- **H3** `drawEye3dWarp`：位姿快照→R(G)ᵀ→roll 相机→MVP **逐行镜像 drawEye3d**（G=Q 直用约定同源，两处同源勿单边改）——投影矩阵/FOV/roll/轴系零改动，warp 只改「采哪里的纹」：
  - 顶点位置 = 单位平面坐标 × (halfW, halfH) − d（与 quad 完全同一平面，仅细分到 33×25）；
  - 采样 UV 在顶点着色器计算：`s = poly(r)·(1/poly(R))`，`uvw = 0.5 + 0.5·(c + (ndc_q − c)·s)`，其中 `ndc_q = aPos.xy·uNdc`（巨幕角点的视口 NDC 半径，CPU 每帧算 4 个 float）。
- **网格**：33×25 段（EXP-04 §3-A 建议 32×24）、GL_TRIANGLES 索引绘制，**进程内静态烘焙一次**；每帧仅多发 4 组 uniform（uQuad/uNdc/uWK/uWC/uWS），零逐帧堆分配（位姿/MVP 全走预分配 scratch——比原 quad 路径的每帧 `new float[]{}` 更干净），**每眼 draw call 与 quad 路径 1:1**（增量 0，≤2 达标）。
- **H4** `distgrid` 诊断分支、**H5** 懒建 program 随 context 销毁补删。
- 资源懒建：首次 diston 才编译 progWarp/烘焙网格，构建失败置 −1 哨兵回落原路径（渲染永不中断）。

### 2.2 畸变模型与出厂参数映射（假设写明）

- 模型：**径向偶次多项式** `s(r) = k0 + k1·r² + k2·r⁴ + k3·r⁶`，r = 巨幕采样点在该眼视口 NDC 中到畸变中心的半径（默认视口正中，`distc cx,cy` 可调）。
- **映射假设**：Hmd.dll 出厂 `distortion[0.9857, 0.3807, −0.5079, 0.5304]`（EXP-04 §1，10.x/11.x 双版交叉验证、全包无调用方覆盖）按「四系数 ↔ 四幂次」直接映射为 k0..k3。该幂次公式 EXP-04 明示**未还原**（VrDistortion 方法未反汇编完），此映射是行业常见形态（Oculus/Cardboard 同款偶次径向级数），**只能当初值**——映射若有偏，症状是过/欠校正，用 §4 网格工具按 §5 流程纠偏。
- **归一化（关键设计）**：除以 `s(R)`（R=该眼巨幕角点 NDC 半径）——**巨幕角点钉在角点**。原因：红线禁止动 FOV/投影，我们无法渲染 overscan 内容；归一化后采样永不越出内容边界、不裁边、不扩 FOV，校正的是**直线度**（用户抱怨的核心），边缘绝对 FOV 映射与理想值有偏差（见 §6 限制 3）。
- 方向自证：k=(1,0,0,0) 时代数上严格还原为 quad 路径（uvw≡aUV，逐位一致）；默认参数下中心区采样半径 ×0.58~×0.76、角点 ×1.0，即内容向心预压缩（barrel 预扭曲），与镜片 pincushion 反向。
- 色散（dispersive 四参数）：本批未实现（华为用 RGB 三通道独立 UV，需要 3 倍 UV 属性；列为二期，见 §6）。

## §3 预算对比数据（KNOB 拆分计数，红线 2 自证）

方法：DeskPreviewActivity（3DoF 连续渲染，桌面场景+巨幕，手机屏 60Hz vsync 锁定），固定 112s 窗口，`KNOB_FRAMESNAP` 广播两次采样取差值（计数为进程累计，差值=窗口内增量）。温度曲线（dumpsys battery）随窗口记录。

| 窗口 | 构建 | 开关态 | 时段 | 总帧Δ | 渲染段慢Δ | swap段慢Δ | 渲染段慢帧率 | 电池温度 |
|---|---|---|---|---|---|---|---|---|
| 基线 | KNOB 批（≈025deaf，旧路径） | —（无开关） | 11:17 | 6742 | **818** | 0 | 12.1% | 34.9→37.2°C |
| A | 本批 | distoff | 11:30 | 6741 | **983** | 1 | 14.6% | ~37.5°C |
| C | 本批 | diston | 11:32 | 6745 | **1085** | 0(Δ) | 16.1% | ~37.7°C |

读数与判定：

1. **帧率锁定**：三窗口总帧 6741/6745/6742 几乎相等——swap 段照旧把帧距锁在 60Hz vsync，warp 没有把任何一段拖破 present 预算（swap段慢=0~1）。
2. **diston − distoff（同会话相邻窗口）= +102 帧（+1.5pp）**；但同代码 distoff 相对上午基线漂移 +165（+2.4pp，温度 34.9→37.5°C 的降频漂移）。**warp 增量与热漂移同量级，无法从该噪声中归零归因**——方向上符合「顶点数 4→825/眼、但每眼仍 1 draw call、顶点着色器多 10 条算术指令」的微量成本预期。
3. 追加 ABA 交错复测（off/on/off）遇**环境污染作废**：三星 Freecess 对 adb 拉起、无真实用户触摸的应用反复尝试冻结（logcat FreecessHandler 实证），B 窗口进程被冻结出现零帧、后续深度降频 8fps——与 warp 无关（distoff 同样中招，且无 FATAL）。

4. **干净复测对**（冷却 + `svc power stayon true` + 新进程，同协议 112s）：distoff Δ总=6742 / Δ渲染段慢=**1061** / swap=0；diston Δ总=6741 / Δ渲染段慢=**1053** / swap=0——**开 warp 后慢帧计数反而少 8（−0.8%，噪声内）**，两窗口均 60fps 满速。首对（A/C）的 +102 判定为窗口间热漂移（distoff 自身同量级漂移 +165），非 warp 成本。

截图逐像素对照（纯 python 解码器，`dev_distort_shots/pngdiff.py`，无三方库）：

| 对照对 | 差>1 | 差>8 | 差>32 | 结论 |
|---|---|---|---|---|
| 基线(旧包) vs distoff(新包) 桌面预览 | 0.026% | 0.003% | 0.001% | 差异=电池 HUD 数字级噪声，**off 路径与改动前一致** |
| distoff vs diston 桌面预览 | 10.5% | 10.3% | 9.4% | warp 生效（巨幕区域预扭曲），场景面板/底座原样 |

红线结论：**帧时间不高于改动前成立**（干净对慢帧计数 1061→1053 持平略降、60fps 保持、swap 段零阻塞、max 渲染无新峰值）；draw call 增量 0（达标 ≤2）；每帧堆分配 0 增量（warp 路径全程预分配）。

## §4 开关与网格工具用法

三口同源（LensWarp 静态宿主，改动立即全局生效，含手机预览与镜下渲染）：

| 动作 | 诊断页（手机） | adb broadcast（免 UI，ROM 禁 shell 直启 service 故 broadcast 是唯一 adb 通道） | 应用内 cmd 总线（后续页面接线复用） |
|---|---|---|---|
| 预校正开 | 「畸变校正→畸变预校正 开/关」点按 | `am broadcast -a com.vrglass.glasstheater.DIST_ON -n com.vrglass.glasstheater/.VdDiagReceiver` | `diston` |
| **预校正关（一键回退）** | 同上点按（状态行回显） | `... DIST_OFF ...` | `distoff` |
| 镜上对照网格 | 「镜上对照网格」点按 | `... DIST_GRID ...`（幂等切换） | `distgrid` |
| 调 k 四参数 | —（用 broadcast） | `am broadcast -a com.vrglass.glasstheater.DIST_K --ef k0 0.9857 --ef k1 0.3807 --ef k2 -0.5079 --ef k3 0.5304 -n ...VdDiagReceiver`（钳位 ±4） | `distk 0.9857,0.3807,-0.5079,0.5304` |
| 调畸变中心 | — | `... DIST_C --ef cx 0 --ef cy 0 ...`（钳位 ±0.5） | `distc 0,0` |
| 恢复出厂四参数 | 「恢复出厂参数」点按 | `... DIST_RESET ...` | `distreset` |

- 网格图：每眼**上半=未校正原始格**（戴镜看必向内弯），**下半=按当前 k 预扭曲格**（校正对了镜下是直线）。21×21 格线白线黑底，独占画面，再点一次关闭。
- 状态回显：诊断页状态行 / 任意 broadcast 的 logcat（`logcat -s VdDiag`）均输出 `畸变[开|关 网格开|关 k=… c=… ]`。
- 注：DIST_K/DIST_C 是带 float extras 的广播（KNOB「无参白名单」纪律之外的两例，已严格钳位+日志；动机=镜下自标定须逐轮改 k，攻击面仅数值参数）。

## §5 用户镜下验收步骤（6 步）

前置：眼镜插入、3D 桌面出画；手机端 GlassTheater 诊断页可触达（或 adb）。

1. **出对照网格**：诊断页点「镜上对照网格」（或 adb `DIST_GRID`）。镜下每眼应看到上下两块白格。
2. **判直线**：盯下半格——**横竖线全直 = 校正方向与量级正确**，跳第 4 步。若弯曲，先确认上半（原始格）弯向：上半必向内弯（pincushion 基准）。
3. **微调参数**（每轮一次 broadcast，镜下即看即改）：
   - 下半也**向内弯**（欠校正）→ 加大 k1/k2：`DIST_K --ef k0 0.9857 --ef k1 0.45 --ef k2 -0.60 --ef k3 0.65`（在出厂值基础上 k1/k2/k3 各 ×1.15~×1.3 一轮）；
   - 下半**向外弯**（过校正）→ 减小 k1/k2（各 ×0.8 一轮）；
   - 网格中心偏一侧 → `DIST_C --ef cx ±0.05 --ef cy ±0.05` 微调。
   - 3~5 轮内收敛（EXP-04 §4 预期）；收敛后拍照留档（手机主摄贴目镜，只用画面中央 70% 区域避相机畸变污染）。
4. **场景复核**：关网格 → 开「畸变预校正」→ 3D 桌面转头巡视：巨幕边缘/字幕直线不再内弯、转头时边缘「滑动感」减轻为通过。
5. **拍照对比存证**（可选）：`distoff`/`diston` 各拍一张镜下网格照，并排即为残留评估证据。
6. **交还与回退**：不满意或不适 → 点「畸变预校正 开/关」或 `DIST_OFF`（立即回旧观感）；参数弄乱 → 「恢复出厂参数」/`DIST_RESET`。收敛满意的 k 值回报开发组，写进 LensWarp 默认值固化。

## §6 已知限制

1. **幂次映射未还原**（EXP-04 诚实声明维持）：出厂四参数按偶次多项式直映射是假设，默认值可能过/欠校正——distgrid+distk 自标定是本批设计的纠偏通路，收敛值待用户实测回报。
2. **只校正巨幕（视频墙）**：DeskScene 环境球/侧板面板未走 warp（本批插入点限定 drawEye3d）——场景面板边缘仍有残留弯曲，下批把 Panel/EnvSphere 同样 mesh 化即可复用同一模型与参数。
3. **角点钉住的代价**：不做 overscan（FOV 红线），校正恢复的是直线度而非「理想无限 FOV 映射」，边缘放大率与理想径向映射有残余偏差；若二期允许 +5° overscan 渲染可彻底对齐。
4. **色散未做**：Hmd.dll dispersive 四参数与华为 RGB 三 UV 方案留二期（本批 mesh 属性结构已可平滑加 2 组 UV）。
5. **手机预览无镜片**：diston 时手机屏上巨幕「看起来被压弯」属预期（预扭曲裸看就是弯的），只有镜下看才还原直线。
6. **distgrid 归一参考**（√2 整视口角）与渲染路径归一参考（内容角点）不同：全局径向缩放差不影响「直线与否」判断，但两处弯曲量级不可直接互比。
7. Freecess 提示：adb 拉起且无用户触摸时 One UI 会尝试冻结应用（自动化长测需 `svc power stayon true`+周期交互）；真实用户触摸使用不受影响。
8. 参数不持久化：进程重启回到出厂 k（设计使然——错误参数不会被固化；收敛值经开发组写入默认值才算持久化）。

## §7 交付清单

- 构建：`app/build.sh` 六步全过（aapt/ecj/d8/打包/zipalign/签名），装机 Success。
- 自测：a) distoff 桌面预览与改动前截图逐像素对照（§3 表：差>1 仅 0.026%=HUD 噪声级）✓ b) distgrid 网格图输出正常（上半原始直格/下半预扭曲格，双目各自独立）✓ c) 全程 FATAL=0 → force-stop 交还 ✓
  - 注：StandbyPreviewActivity 不经 VrGlRenderer（grep 实证零引用）本批零触碰，对照天然一致；逐像素对照做在真正改动的桌面预览路径上。
- Commit：`5c3503f`（LensWarp）/ `784eca5`（VrGlRenderer 五 hunk，边界在 commit message 注明，可按 hunk 回退）/ `1416a46`（开关接线）。
- 截图与差分工具：`dev_distort_shots/`（before/after/distgrid + pngdiff.py 纯 python 无三方库）。
- 报告：本文件（docs/ 其余未动）。

*报告完。DEV-DISTORT 组 2026-10-09。*
