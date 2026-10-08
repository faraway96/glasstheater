# GlassTheater 3D 桌面实现方案（参考华为 VR 桌面逆向结论）

> 前置：`05_华为VR桌面逆向_3D场景与资源.md`；资产包 `assets_vr/`
> 原则：纯 GLES20 + 复用 demo 已验证的管线（SBS/VirtualDisplay/BLE 手柄），不引入 Unity

---

## 0. 选型结论

| 选项 | 判断 |
|---|---|
| Unity 重写 | ❌ 40MB 运行时，与自定义 Presentation/VirtualDisplay/IMU 路径整合成本高，解决不了任何系统层难点 |
| 纯 GLES 场景 + View-as-Texture 混合 | ✅ **推荐**：渲染件少量代码，复杂 UI 白拿 Android 工具包 |
| 纯 GLES 自绘全部 UI | 备选：设置/列表类 UI 在 GLES 里重造太亏 |

华为架构对应关系：
华为(Unity uGUI 世界空间 Canvas) → 我们(GLES 四边形 + View VirtualDisplay 纹理)
华为(EXTERNAL 贴图 phone 材质) → 我们(现有 EXTERNAL_OES 视频管线，已就绪)
华为(HVRLinePointer 射线) → 我们(手柄姿态射线 + 面板 AABB 求交)

## 1. 渲染分层（DeskRenderer，一帧内顺序）

```
1. 环境球   球面网格(48×24段) + cam20_R.png，只随视角旋转（位于无穷远）
2. 面板     圆角四边形 × N，各自纹理；开深度测试
3. 视频墙   EXTERNAL_OES 纹理（现有 drawEye3d 路径直接贴中央面板矩形）
4. HUD      电量/信号小图标（无深度）
5. 射线     LineRenderer 风格：从手柄出发的渐变细四边形条 + Gaze 圆环 sprite（最后画，关深度）
```

双目：现有 `drawEye3d` 的 per-eye MVP 流程不变，两眼各画一遍（场景 ~20 draw call，90Hz 预算 11ms 内富余）。

## 2. 场景图（刻意保持极简）

```
com.vrglass.glasstheater.desk/
  DeskScene.java      // Panel 列表 + 环境球；update(手柄姿态) + drawEye(eye, vp)
  Panel.java          // pos/quat/size/texture/state(normal|hover|active) + rayHit(Ray)
  EnvSphere.java      // 程序化球面 VBO + 向内贴图绘制（关背面剔除或反向索引）
  Ray.java            // origin(手柄) + dir(quat 旋转 -Z)
  TextCache.java      // Canvas/StaticLayout → Bitmap → GL 纹理，LruCache(str+size)
  IconLoader.java     // PackageManager.loadIcon → Bitmap → 纹理（华为 AppLauncher 同款）
  ViewPanel.java      // VirtualDisplay(size) + setView(View) → SurfaceTexture → OES
  DeskActivity2.java  // 组装场景 + 手柄输入路由
```

复用不动：`VrGlRenderer`(SBS/投影)、`ImuReader/AttitudeSolver`、`VrController`(BLE 姿态/按键)、
`DeskActivity` 的 `createVirtualDisplay/attachPresentation` 模式。

## 3. 布局参数（对齐华为观感）

| 元素 | 位置 | 尺寸 |
|---|---|---|
| 视频墙 | 正前 z=-3m | 16:9，水平占 ~70° |
| Dock | 俯角 -30°，z=-2.5m | 5 图标（库/设置/投屏/视频/返回），图标 0.18m |
| 最近应用 | 偏航 -40° | 竖列 4 项（PanelEntity0~3 同款） |
| 设置面板 | 偏航 +40° | ViewPanel 渲染普通 LinearLayout |
| 回正 | 手柄菜单键 | 视角对齐正前（RecenterCanvas 同款） |

材质：黑色 70% 半透明底 + `assets_vr/ui/background_1.png` 白圆角描边（华为 = 白圆角浮岛 + 深空间）。
hover 态：白描边亮度 ×2 或轻微放大 1.03（华为 FooterPanel BackImage/FrontImage 翻转同思路）。

## 4. View-as-Texture 要点（ViewPanel）

```java
// 已验证模式：DeskActivity.createVirtualDisplay("GlassDesk",1280,720,...)
// 差异：这里 display 尺寸 = 面板纹理尺寸(如 800×450)，density 按 160dpi 固定
SurfaceTexture st;  // GL 线程创建，onFrameAvailable 置脏标记
VirtualDisplay vd = dm.createVirtualDisplay(..., st.getSurface(), ...);
vd.setDisplayInsets? // 不需要；面板上跑 inflate(R.layout.desk_settings) 即可
// 渲染循环：st.updateTexImage() → OES 纹理 → 面板四边形
// 交互：射线命中面板 → 命中点 UV → MotionEvent 注入 View(.dispatchTouchEvent)
```

注：View 内触控交互（滑列表）二期再做，一期 ViewPanel 只展示不交互。

## 5. 交互（射线求交，无物理引擎）

```
Ray: origin=手柄世界位姿平移, dir = q_handle * (0,0,-1)
hit: 对每块面板求 t = dot(panelPos - origin, n) / dot(dir, n)
     命中点落在四边形范围内 → 取最近者 → hover
按键: 触摸板点击 = 确认（华为 HVRTouchPad 同款）；返回键 = 关面板/回正
```

面板全部朝向用户（法线 +Z），求交 30 行；手柄姿态 → 世界系遵循 demo 既有 AX_A/AX_B 轴约定。

## 6. 分期与验收

| 期 | 范围 | 代码量 | 验收 |
|---|---|---|---|
| P1 场景 | EnvSphere + 3 块静态面板 + 视频墙 + Dock 贴图 | ~400 行 | 眼镜里看到华为风桌面并播视频 |
| P2 交互 | Ray/hover/确认 + Dock 切换面板组 | ~250 行 | 射线指哪亮哪、可点击切换 |
| P3 桌面 | 应用网格(IconLoader) + 设置 ViewPanel + 回正 + 电量 HUD | ~500 行 | 能启动手机应用、调亮度/音量 |
| P4 打磨 | boot_anim 168 帧序列帧(RGBA4444)、面板渐变、翻页 | ~200 行 | 开机动画+转场对齐华为 |

## 7. 风险与对策

| 风险 | 对策 |
|---|---|
| 眼镜 IMU 未激活（激活命令未知） | 视角固定 + 手柄回正兜底；场景集中在正前 ±50°（华为本就如此）；IMU 通了只换 mQ 来源，渲染零改动 |
| 90Hz 双目吞吐 | 场景 <25 draw call；序列帧用 RGBA4444；ViewPanel 数量 ≤3，尺寸 ≤800×450 |
| OES 与普通纹理切换状态泄漏 | 分程序：OES 用现有 prog，普通纹理 prog3，绘制按层分组不交错 |
| 手柄协议尚未全通（docs/vrhandle_协议逆向.md） | P1/P2 可先用触屏/手机端模拟射线调试，协议通了即插即用 |

## 8. 资产就位清单（assets_vr/）

- `env/cam20_R.png` 环境球 → P1
- `ui/background_1.png` 白圆角面板 → P1
- `ui/Gaze_1.png`/`HVRSetCursor_1.png`/`line_render_*` 凝视点/光标/射线 → P2
- `boot_anim/*.png` 开机 168 帧 → P4
- `meshes/`（参考用，程序化几何可替代）
- Dock 图标：华为原版在 ETC2 图集未解出 → 直接自绘或用系统图标，观感无损失

---

## 9. P0-P4 实施记录（2026-10-08，新增章节；§1-§8 原文未动）

四期 + 手机源全部落地（6 个里程碑提交），本节记录**实测修正**与**对上文方案的偏离**，供回看。

### 9.1 实测修正（与 §8/§4 预期不符处）

| 项 | 预期（上文） | 实测 | 处理 |
|---|---|---|---|
| aapt 打包 | `-A $ROOT/assets_vr` → 代码 `open("assets_vr/ui/...")` | `-A` 把 assets_vr **内容**落到 APK `assets/` 根，路径无 `assets_vr/` 前缀（即 `ui/background_1.png`） | `desk/DeskAssets` 按实际路径固化一处 |
| 环境球文件名 | `cam20_R.png` | `cam20_R_144.png`（带版本后缀） | DeskAssets 常量以实测清单为准 |
| boot 帧尺寸 | 未记 | **800×160 条带帧**（非全屏），168 帧 | 流式解码 RGBA_4444（≈256KB/帧），黑底居中条带，30fps≈5.6s |
| boot 播放时机 | — | 每次进桌面都播会烦 | 进程级只播一次（`sBootPlayed`），巨幕退出回桌面不重播 |

### 9.2 架构偏离：桌面宿主 = GlassService 内 Presentation（非 §2 的 DeskActivity2）

§2 计划 `DeskActivity2.java` 组装场景。实施发现 Activity 路线撞后台启动限制（插眼镜自动进桌面需要 BAL 豁免），
而 GlassService 的 `showIdle` 已是"插入即接管 + reconcile 每秒重建"的现成宿主——桌面改为 **service 内
GlassPresentation（SurfaceView+VrGlRenderer+DeskScene）**，粘性恢复免费获得（START_STICKY/reconcile 原样不动）：

- 入口：`GlassService.sDeskMode=true`（默认）→ 插眼镜直接出桌面；`cmd desk2d/desk3d` 可切回 2D 待机页调试
- 让位：巨幕 Activity 置 `sPlaying=true` → reconcile 收桌面；退出巨幕桌面自动回来
- 渲染：`VrGlRenderer` 加 `setScene(DeskScene)` 钩子，m3dof 分支每眼"场景 → 现有 drawEye3d 视频墙"；
  null 时零回归（巨幕 V1-V3 不受影响）
- IMU：service 侧 startDeskImu（已授权直启，未授权请求一次；失败=视角固定，§7 兜底成立）

### 9.3 ViewPanel 落地方式（§4 的系统组件选型）

§4 只说 VirtualDisplay+SurfaceTexture。实施用 **Presentation 承载 View 树**（VD 的 display 直接建
Presentation）：系统负责 View 渲染/density（160dpi 自动正确），免手写 measure/layout/draw 循环。
交互按 §4 注入路线：射线确认 → UV → `MotionEvent` → decorView.dispatchTouchEvent（按压沿途 ~30Hz MOVE，
滑条可拖）。亮度不走 WRITE_SETTINGS：直接设桌面 GL Presentation 的窗口 `screenBrightness`（眼镜屏生效，零权限）。

### 9.4 交互补充定案（§5 之外）

- 双击触摸板（<300ms 且位移 <20）= 全源回正（docs/07 §4.6 落地）；设置面板另有「回正」按钮
- 应用网格翻页 = 触摸板左右滑（dx>45，400ms 去抖），页码右上角指示
- 组切换渐变：150ms 淡出 → 换纹理 → 200ms 淡入；boot 播完面板整体渐入
- 手机源（docs/00 §2）双出口：桌面=射线（`PhoneGazeSource` 旋转矢量→ENU→GL 置换→回正记参考）；
  2D 指针=与手柄同一 mPtrX/mPtrY 管线；确认=音量键（本 App Activity 前台时拦截）/触屏轻点

### 9.5 待设备验收清单（docs/06 §6 标准需眼镜实测）

- [ ] P1：眼镜里看到华为风桌面并播视频（环境球方向/镜像可调 `EnvSphere.UFLIP`；侧板 yaw 号向如反, 两处常量）
- [ ] P2：射线指哪亮哪（hover×2 描边）+ Dock 点击切组 + 射线只画到命中点 + 光标贴面
- [ ] C2：设置面板切「手机陀螺仪」→ 手机即激光笔；双指触屏回正；音量键确认（前台）
- [ ] P3：网格点应用能启动；亮度/音量滑条射线可拖；电量 HUD 实时
- [ ] P4：插眼镜开机动画一次、跳过有效、组切换/翻页渐变
- [ ] 回归：巨幕（3DoF/SBS 3D）与待机页（指针/测试页）不受影响

### 9.6 无眼镜预览 harness（2026-10-08 实测补充）

`screencap` + adb 5555 闭环已在无眼镜条件下过完 §6 绝大部分验收（截图记录于 app/build/preview*.png）：

| 验收项 | 结果 |
|---|---|
| P1 桌面渲染（环境球/面板/Dock/HUD） | ✓ 单眼平铺正确；Dock 白底深色图标可读（background_1 实为白面板） |
| View-as-Texture 设置面板 | ✓ Presentation-on-VD 正立渲染（UV 翻转修复后），滑条/按钮齐全 |
| P2 射线/光标 | ✓ 手机陀螺仪驱动可见；点击路由实测（dock click 日志） |
| P2 媒体库点播 / 视频墙 | ✓ MediaStore 扫库 → 轮播（texTs≠0, videoWH=2304x480） |
| P4 开机动画/渐变 | 代码路径同渲染管线，预览已覆盖渲染段 |
| **双目 SBS-B 生产路径** | ✓ `am start --es mono 0` → 左右半视口 ±90°、双目同姿一致（= 眼镜屏实际画面） |

用法：
```
su -c 'setprop service.adb.tcp.port 5555; stop adbd; start adbd'
adb connect 127.0.0.1:5555   # 预推本机 adbkey.pub 到 /data/misc/adb/adb_keys 免确认
adb shell pm grant com.vrglass.glasstheater android.permission.READ_MEDIA_VIDEO
su -c 'am start -n com.vrglass.glasstheater/.DeskPreviewActivity'           # 单眼平铺
su -c 'am start -n ... --es mono 0'                                          # 双目 SBS-B
adb shell screencap -p /data/local/tmp/p.png && adb pull ...
```
预览专用改动（不影响眼镜路径）：`VrGlRenderer.setSingleEye/setFovY`（默认关/默认 78°）；
`DeskPreviewActivity`（manifest 已注册, exported=false）；交互=音量键/点屏确认、双指回正。
实测修复：DeskMedia 并发 attach 导致 setVideoSurfaceTexture -22 → 全部收敛主线程；
ViewPanel OES 上下颠倒 → quad UV v 翻转；Dock 图标白底不可见 → 深色。本机注意：
screencap 在多显示设备须落盘再 pull（stdout 混入警告文本），桌面插拔事件勿与预览混跑
（误触旧版 DeskActivity 的「创建虚拟屏」会拉起 V2.5 流程）。

### 9.7 眼镜插入崩溃分析(2026-10-08, QCM 双面板机实测)

插入时序(logcat 实证): USB 插入 → GlassService(FGS) → [T+55s] 眼镜 DP 屏挂载
`HUAWEIAV03 3200×1600@90Hz FLAG_SECURE EXTERNAL` → **T+1.1s 本应用 reconcile 上 GL 桌面
→ sreminder/Launcher 集体 `DisplayEventReceiver EPIPE(-32)` → T+9s system_server 重启(软重启)。
结论: 热插拔窗口内立即上 GL Presentation 与显示栈崩溃强相关(也不能排除平台对这块 90Hz
FLAG_SECURE 外接屏的热插拔本身不稳, 待复现区分)。

处置:
- `GlassService.sDeskMode` 默认回退 `false`(插眼镜 → 2D 待机页, 长期验证稳定);
  桌面 `cmd desk3d` 手动开;
- showIdle 桌面路径加 **4s 稳定窗**(延迟+复验仍在屏+非播放) 再上 GL;
- 激活语义澄清: 显示点亮=系统 DP 协商, 应用不发显示命令; IMU 激活=ImuReader.activateLadder
  (HID SET_REPORT 0x0304/0x0305) 仅在 USB 权限授予后执行, 本次崩溃发生在权限授予前;
  `claimInterface(force=true)` 抢占内核 HID 驱动——与 DP 协商并发时的安全性待复测, 复测时
  建议: 插入后先在系统弹窗授权, 观察桌面稳定 ≥10s 再进 GL 桌面。
- 测试纪律: 眼镜插入实验前 force-stop 预览进程(其 surface 抖动会建删 VD, 干扰归因)。

### 9.8 镜下校准记录(2026-10-08 晚, 真机 CV10 实测)

per-eye roll 结论(SBS-B 半屏物理旋转, 实测确认):
- **boot 动画 + 视频墙 + 场景全部走同一规则: 左眼 rL=+90 / 右眼 rR=-90**, 三者统一后镜下正立
- 教训: 场景曾一度无 roll(v1)与全局同向 roll(v2)都判错——v2 判坏实为 IMU 参考系随机(进场时
  姿态=P0)与 roll 问题叠加, 手柄回正可用后才能单变量判断
- 侧板/设置面板 yaw ±40°→**±28°**(r 2.5→2.2m): 78° FOV 半场 39°, ±40° 恰好出画(实测只见到设置面板)

授权: **Shizuku 静默 USB 授权**——本机 shell uid 实测持 MANAGE_USB, IShellService.grantGlassUsb(dev,uid)
→IUsbManager.grantDevicePermission; 权限管理页与桌面 IMU 启动两处优先静默, 系统弹窗(勾默认框=设备级
永久)降级为兜底。

进场体验定稿: 插眼镜 → **2D 待机页**(sDeskMode=false 默认, 插入即 GL 曾打崩显示栈, §9.7) →
手机「3D desk on glasses」按钮(enable3dDesk) → 4s 稳定窗上屏 → **3s 自动全源回正**(手柄 Home 长按/
双击触摸板仍可手动) → 验收。sDeskMode 验证稳定后翻回 true 恢复"插入即桌面"定稿。

无眼镜自测: DeskPreviewActivity(单眼平铺/SBS 双目, --es mono 0)+adb 5555 screencap 闭环,
SBS 半屏画面=眼镜屏真实内容(本机 FLAG_SECURE 挡 screencap -d)。

版本: `desk-alpha1`(P0-P4 全量+镜下校准; 已知遗留=巨幕音频路由/侧板观感细调/boot 动画时长)。


