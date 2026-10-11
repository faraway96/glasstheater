# DES-08 设置迁移与 3D 场景瘦身设计（ViewPanel 退役）

> 编号：DES-08 ｜ 组：设计组 ｜ 日期：2026-10-11 ｜ 状态：待 PM 评审
> 任务缘起：用户镜下体验拍板——3D 场景「设置 ViewPanel」（右面板，虚拟屏+View 渲染+触摸注入链）退役，设置迁移手机 App。当晚实证该链路脆弱（墙面纹理被 ViewPanel 内容抢占的 P0）且镜内指针拖滑条体验差（DES-01 操作分域铁律：眼镜端零键盘，设置类归手机）。
> 性质：纯设计稿；权威文档/看板/代码零改动。关联：DES-06（§2.1-④/⑤、§5-3、§7 预算）、DES-VR01（K1/K2 旋钮）、DES-02（§3 分域总表）、DES-03（token）、DES-04（手机桥先例）。

---

## 1. ViewPanel 退役清单（代码事实，行号为开发批输入）

### 1.1 链路构成
`ViewPanel`(desk/ViewPanel.java, 176 行) = GL 线程建 OES 纹理+SurfaceTexture(:48-64) → `createVirtualDisplay("GTDeskSettings", 800×450, 160dpi, PRESENTATION|OWN_CONTENT_ONLY)`(:66-70) → 宿主建 `Presentation` 装普通 View 树(SettingsUi.java:38-56) → 射线 UV→`dispatchTouch` MotionEvent 注入 decor；渲染侧每帧 `updateTexImage` 贴世界 quad。**P0 抢纹理根因即在此**：ViewPanel OES 与视频墙 OES 同管线共存，VD 帧到达时机与墙纹理绑定/更新路径互相污染——退役=结构性消灭，非补丁。

### 1.2 删除面（按文件）
| 文件 | 位置 | 内容 |
|---|---|---|
| desk/ViewPanel.java | 全文件 176 行 | 整类删除 |
| desk/SettingsUi.java | 全文件 166 行 | 整类删除（滑条 UI 随链路退役；`recenterAll` 静态方法迁至 DeskScene 宿主或保留为工具类单点） |
| desk/DeskScene.java | :63 | Host 接口 `onViewPanelReady` 删除 |
| | :77, :136-140 | `mViewPanel`/`mVpShown/mVpAlpha/mVpAnim/mVpPressed/mDockPending` 状态组删除 |
| | :176-181, :214-220 | 触摸注入 UP/DOWN 分支删除（MOVE 注入 `maybeVpMove` :753-763 删） |
| | :249-266 | `ACT_PANEL` 常量、`dockCellAction` default 分支、`dockActiveCell` mVpShown 分支随 Dock 改四格（§2） |
| | :272-277 | `toggleViewPanel()` 删除 |
| | :387, :405, :439-465 | releaseGl/首帧装载/构造 ViewPanel 块删除（`mPanels` 移除注册） |
| | :698-702 | draw 主路径 ViewPanel 分支删除 |
| | :713-726 | `stepVpAnim` 删除 |
| GlassService.java | :2460-2464, :2527-2543 | `onViewPanelReady` 回调与 `showSettingsPanel` 删除 |
| | :2546-2558 | `buildSettingsUi` 删除 |
| | :1791, :2503 | `SettingsUi.recenterAll` 改直调迁移后落点 |
| DeskPreviewActivity.java | :53, :254-270 | `mVpPres` 与预览端 ViewPanel 装载块删除（预览仍可跑，仅少右面板） |
| 单测 | DeskDesk3dTest 等 | dockCellAction 路由序断言更新为四格 |

⚠ **区分两条 VD 链**：GlassService 的 `mVdPres/mVd`（:177 等）是 **DEV-VD 应用上镜链**，与本退役无关，**零触碰**。退役的只有 `"GTDeskSettings"` 一块 VD。

## 2. Dock「设置」格去向（二选一）

| 方案 | 内容 | 现成度 | 判定 |
|---|---|---|---|
| a) 移除格、Dock 回四格 | 媒体库/应用/巨幕/投屏；位图重排 1024 宽四等分（DeskScene:36 `DOCK_ITEMS` 改 4 项，:1023/:1051 布局循环自适应） | 高（DES-06 删「返回」格同款先例） | **✅ 推荐** |
| b) 保留格改「唤起手机 App 设置页」 | 镜内点格→壳发 heads-up 通知/亮屏→点通知跳 App 设置页 | 中低：手机桥 heads-up 通道有先例（DES-04 ghost 格），但「深度链接到设置页子分区」需新增 intent extra+页面路由；且用户戴镜时取手机操作本身反直觉 | 备选 |

**推荐 a**：①业界惯例（Quest/XREAL）镜内 Dock 不设全量设置入口，设置在 companion App；②方案 b 要用户「戴着眼镜去摸手机」，交互动线断裂；③四格布局与 2D 桌面 Dock 四格（DES-04）语义对齐。方案 b 的「提醒能力」由 §3 的 App 侧入口自然覆盖，无须镜内格。

## 3. 手机 App 设置页扩展规范（Tab4 设置，DES-02 §2）

新增分区「**眼镜画面调优**」卡片（置于现有眼镜状态卡之后）：

| 控件 | 规格 | 落点 |
|---|---|---|
| FOV 滑块 | 55-78°，步进 1，默认=当前收敛值；改值即发 `VR_FOV --ef deg` 同款（VdDiagReceiver.java:87 白名单现成） | K1（DES-VR01 §3）；UI 提示「调整后建议跑畸变网格复核」 |
| 巨幕距离滑块 | 2.0-6.0m，步进 0.1，默认 3.0；`WALL_Z --ef m` 同款（:97） | K2；文案「画面远近」用户语言 |
| 恢复默认按钮 | 两旋钮回出厂 + 持久化清默认 | ConfigStore gtcfg 新域 `tuning`（K1/K2 现为 volatile 不落盘，App 侧必须持久化才达「设置」语义；GL 侧启动读一次） |

**诊断页散落入口收纳**（DiagnosticsActivity 现状 :45-107）：**工具/诊断属性留诊断中心**（distgrid 网格、DIST_K/DIST_C 微调、framesnap、调参 A/B、XR 状态卡——是「取证工具」非「用户设置」）；**用户可感的调优项迁设置页**（FOV/距离/恢复默认+后续畸变强度档位若产品化）。诊断页头部加一行灰字「画面调优已移至 设置→眼镜画面调优」防双入口漂移。token 全走 `@color/gt_*`（gt_bg_card 卡面/gt_accent 滑块激活/gt_text_secondary 副行，DES-03 §1.1），SeekBar 主题继承免改（DES-03 §206 先例）。

## 4. 镜内快捷保留建议

- **保留「回正」**：双击触摸板现成（DeskScene 基座），零 UI 零面板——这是佩戴中不可替代的高频动作（DES-01 分域判据③）。
- **不新增快捷格**：亮度/音量归手机（亮度=Presentation 窗 screenBrightness 零权限链路改由手机设置页经 service 下发到当前窗口；音量=手机音量键/媒体音量天然可用）。镜内只留快捷、全量设置在 companion App 的业界惯例下，本镜现有按键面（bit1-5+双击）已覆盖「播放暂停/回正/桌面导航」，无需更多。

## 5. 渲染预算收益（对照 DES-06 §7）

| 项 | 现状 | 退役后 | 收益 |
|---|---|---|---|
| draw call/眼 | ~8（含 ViewPanel OES quad 1） | **7** | −1，红线 ≤12 余量 4→5 |
| 每帧 OES updateTexImage + 800×450 纹理合成 | ViewPanel 有帧即更新 | 0 | 消除一次外部纹理采样+上传竞争（P0 抢墙纹理的根因面） |
| 系统 VD 合成 | GTDeskSettings VD 常驻（SurfaceFlinger 侧虚拟屏合成+Presentation View 树每帧绘制） | 0 | 省一路 display 合成 + View 测量绘制 CPU |
| 触摸注入 | 射线→MotionEvent 注入 ~30Hz（主线程） | 0 | 主线程减负（与 GL 线程解耦） |
| 慢帧率 | 12.1% 基线（DISTORT 协议） | 验收复测应 ≤ 基线 | P3.1 验收条款 |

## 6. 分期边界

- **P3.1（退役施工，开发批）**：§1.2 全部删除面 + Dock 四格重排（位图/`DOCK_ITEMS`/dockCellAction/单测）+ 预览回归（DeskPreview 少右面板构图对照）。过渡期 K1/K2 仍走 adb broadcast（VdDiagReceiver 白名单不动），诊断页现状保留——**功能不丢，入口暂为开发者级**。
- **P4（App 设置扩展，独立批）**：§3 设置页分区 + ConfigStore `tuning` 持久化 + GL 侧启动读默认 + 诊断页收纳引导行。与 P3.1 文件集合不相交（App 层 vs desk/GL 层），符合看板代码分区纪律。
- **顺序约束**：P3.1 先行（脆弱链路尽早消灭）；P4 落地前用户调优走广播，可接受（本就是调参期工作流，DES-VR01 §4 同款）。

## 7. 红线自检

只新建本设计稿 ✔；权威文档/看板/代码零改动 ✔；行号均为开发批输入非施工 ✔；两条 VD 链严格区分、DEV-VD 零触碰 ✔；K1 改动须绑 distgrid 复核的 DES-VR01 §5-3 红线已在 §3 转写为 App 侧提示 ✔。

---
*DES-08 完 ｜ 关联：DES-06（退役其 §2.1-④/§5-3 定案修订）· DES-VR01（K1/K2 消费入口升级）· DES-02（分域铁律兑现）· DES-03（token）· DES-04（Dock 四格先例）*
