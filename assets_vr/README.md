# 华为 VR 桌面资产包（提取自 华为VR桌面_10.0.0.374.apk）

来源：`com.huawei.vrlauncherx` (Unity 2018.2.21f1 / Mono)，提取工具链与脚本见
`apk_work/`（UnityPy 1.7.43 + 手动 .deb 搭建的 numpy/Pillow 环境，`renv.sh`）。

## 目录内容

| 目录 | 内容 | 原始格式 |
|---|---|---|
| `env/cam20_R.png` | **3D 场景环境球贴图**（2048×2048，白色曲面展馆内部+窗外湖景，向内包裹贴到天空球） | DXT1(RGB) |
| `panel_textures/PhoneTex.png` | **手机投屏面板 UV 参考纹理**（2048×2048，材质名 `phone`） | RGBA4444 |
| `ui/background_1.png` | 面板背景：白色圆角浮岛（900×310，四角 alpha 圆角），材质 `HVR_WhiteButoon`/`MsgBG` | RGBA32 |
| `ui/Gaze_1.png` | 凝视点圆环（56×56） | RGBA32 |
| `ui/HVRSetCursor_1.png` | 手柄光标 | RGBA32 |
| `ui/line_render_*.png` | 手柄射线渐变贴图（LineRenderer 材质 `LineRender`） | RGBA32 |
| `ui/library_*.png` | 媒体库分页箭头/翻页面板九宫 | RGBA32 |
| `ui/Knob,Inc,Dec,res_new_recenter,HVRVolumePattern,controller_pairing` | 旋钮/加减钮/回正/音量条/手柄配对图 | RGBA4444 |
| `boot_anim/VRbootinganimation_000~167.png` | **开机序列帧动画 168 帧**（800×160，类 `SequenceFrameAnimation`/`TextureAni` 驱动） | RGBA4444 |
| `meshes/*.obj` | **38 个网格**：面板圆角框 `polySurface275_*`、手柄模型 `c_tadafa/c_bfad/v_madf`、`pCube/pSphere` 等（Maya 导出） | Mesh |

## 在 demo (GLES20) 中直接可用的加载方式

```java
// PNG → GL 纹理（RGBA4444/RGBA32 通用）
Bitmap b = BitmapFactory.decodeStream(in);
GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, b, 0);

// OBJ → 顶点缓冲（demo VrGlRenderer 的 aPos3/aUV 管线直接吃）
// 见 apk_work/out/meshes/*.obj（v/vt/vn/f 齐全）
```

## 未提取（可选）

- 4 张 fmt47(ETC2_RGBA8) 图集：应用图标图集 `SpriteAtlasTexture-icon_Group0(1024×2048)` 等。
  桌面应用图标实际来自系统已安装应用（`AppLauncher` 读取），此图集仅是占位美术，价值低。
  需要时用 `texture2ddecoder`（要 clang 编译）或补 UnityPy 解码。

## 完整原始提取产物

`apk_work/out/`（textures 221 张 + h_textures 186 张 + sprites 370 个 + meshes 38 + inventory.json 清单）
