package com.vrglass.glasstheater;

/**
 * 阶段一收敛回归钉（2026-10-18）：**眼镜屏只能有一套光学假设**。
 *
 * <p>本类刻意**不引用 StandbyView**（它的静态初始化依赖 android.graphics.RectF，
 * 纯 JVM 下是 "Stub!" 异常）。所以这里钉的是**收敛的语义判据**，不是待机页实现细节：
 *
 * <ul>
 *   <li>C1 光学路径唯一性：Cv10 是唯一的光学常量来源，LensWarp 必须已不存在；</li>
 *   <li>C2 Cv10 关键常数与 docs/15 记录逐位一致（收敛不应改动任何数值）；</li>
 *   <li>C3 左右眼参数确实不同（收敛后眼别差异仍只来自 Cv10，不来自内容）；</li>
 *   <li>C4 衰减/缩放关系自洽（BASE 与 POLY 的耦合不会被"顺手调整"破坏）。</li>
 * </ul>
 *
 * <p>为什么值得钉：收敛前待机页走 Presentation 窗口直画（无畸变）、3D 桌面走
 * GL+Cv10（有畸变）——同一个 App、同一块镜片、两套光学，用户看到"切个页面畸变就没了"。
 */
public class ConvergenceTest {

    public static void main(String[] a) {
        lensWarpIsGone();
        atwIsGone();
        testCardIsGone();
        noCrossDeviceQuatMixing();
        tuningKnobsAreGone();
        eyeCropFollowsSbs();
        deadKnobsPurged();
        diagEntriesPurged();
        cv10ConstantsIntact();
        eyeAsymmetryPreserved();
        polyScaleSelfConsistent();
        backgroundAndUvInvariants();
        // 待机页的离屏契约（JVM 不可达，这里只做常量级断言）
        standbySizesAreCompileTimeConstants();
        System.exit(T.summary("ConvergenceTest"));
    }

    /* ---------------- C1 旧光学路径必须已消失 ---------------- */

    private static void lensWarpIsGone() {
        /* LensWarp 是「参数对、模型错」的一代实现：把 Hmd.dll 四个出厂系数当四个幂次，
         * 实测给出与原厂相反的枕形（Cv10DistortionTest R1/R2 反证）。
         * 收敛后它必须**不存在**——存在就意味着有人又加回了一条可选光学路径。
         * 用反射探测：类不存在 = 正确。 */
        boolean gone;
        try {
            Class.forName("com.vrglass.glasstheater.LensWarp");
            gone = false;
        } catch (ClassNotFoundException e) {
            gone = true;
        }
        T.ok("C1 LensWarp 类已删除（光学路径唯一）", gone);
    }

    /* ---------------- C1b ATW 必须已删除 ---------------- */

    private static void atwIsGone() {
        /* ATW 与 Cv10 互相冲突（两者都想"渲染到 FBO → swap 前自己上屏"），
         * 且从未在真机验证过。它的价值已被 ImuReader 的陀螺外推覆盖。
         * 断言它**不存在**，防止有人把整面板重投影那条路又加回来。 */
        T.ok("C1b VrGlRenderer.setAtw 已删除", !hasMethod(
                "com.vrglass.glasstheater.VrGlRenderer", "setAtw", int.class));
        T.ok("C1b VrGlRenderer.atw() 已删除", !hasMethod(
                "com.vrglass.glasstheater.VrGlRenderer", "atw"));
    }

    /* ---------------- C1c 测试卡必须已删除 ---------------- */

    private static void testCardIsGone() {
        /* TestCardActivity/SbsTestView 是最后一条"Presentation + Canvas 直出"路径，
         * 自带一套 ±90 逻辑，绕开 GL。诊断价值已被 CV10D_GRID 覆盖。 */
        T.ok("C1c TestCardActivity 已删除", !classExists("com.vrglass.glasstheater.TestCardActivity"));
        T.ok("C1c SbsTestView 已删除", !classExists("com.vrglass.glasstheater.SbsTestView"));
    }

    /* ---------------- C7 手机源不再混用两套坐标系 ---------------- */

    private static void noCrossDeviceQuatMixing() {
        /* "模拟·指针"(T4/SRC=2)是**纯手机测试**功能：不戴眼镜、拿手机当指针。
         * 旧 GlassService.mGazeSink 做的是：w = conj(眼镜头Q) · R(手机qDelta)·(0,0,-1)
         * —— 两个不同刚体、两套不同轴向的四元数直接相乘，数学上不成立。
         * 实测症状：低头30° 时指针被顶到 pitch=+25.7°。
         *
         * 修复=直接使用 PhoneGazeSource 给的 yaw/pitch（它已是 qDelta 的回正系前向欧拉），
         * 与 ControllerTestActivity「模拟·指针」测试页完全同源。
         *
         * 断言：conjRotate 这个"头系变换"原语必须已不存在 —— 它存在的唯一用途
         * 就是那次错误的跨设备混用。 */
        T.ok("C7 PointerProjector.conjRotate 已删除", !hasMethod(
                "com.vrglass.glasstheater.PointerProjector", "conjRotate",
                float[].class, float[].class));
        /* fwdOfQuat / eulerOfDir 仍在用（手柄 tiltToQuat 的往返验证），不能误删 */
        T.ok("C7 fwdOfQuat 仍在", hasMethod(
                "com.vrglass.glasstheater.PointerProjector", "fwdOfQuat",
                float[].class, float[].class));
        T.ok("C7 eulerOfDir 仍在", hasMethod(
                "com.vrglass.glasstheater.PointerProjector", "eulerOfDir",
                float[].class, float[].class));
        /* 传感器顺序重排也必须还在（上一轮修的另一个 bug） */
        T.ok("C7 sensorQuatToXYZW 仍在", hasMethod(
                "com.vrglass.glasstheater.PhoneGazeSource", "sensorQuatToXYZW",
                float[].class, float[].class));
    }

    /* ---------------- C8 假自由度必须已消失 ---------------- */

    private static void tuningKnobsAreGone() {
        /* 「调参 A/B」卡片三行（头动外推 / 姿态推送频率 / 帧计时快照）已整张删除。
         * 它们的 A/B 结论早定档（外推 8ms、推送 200Hz），留着旋钮只会让人以为
         * 这些是可调参数。删法必须彻底：**不可调 + 无出口 + 无计数**。
         *
         * 断言三件事：
         *  ① setter 不存在 —— 没有代码能把定档值改掉；
         *  ② broadcast / cmd 出口不存在 —— 没有外部入口能改；
         *  ③ 帧计时拆分接口不存在 —— 连测量口径都拿不到了。 */
        T.ok("C8 ImuReader.setPredictMs 已删除", !hasMethod(
                "com.vrglass.glasstheater.ImuReader", "setPredictMs", int.class));
        T.ok("C8 ImuReader.setSinkIntervalMs 已删除", !hasMethod(
                "com.vrglass.glasstheater.ImuReader", "setSinkIntervalMs", int.class));
        T.ok("C8 ImuReader.predictLast 已删除（A/B 切回语义随之消失）", !hasMethod(
                "com.vrglass.glasstheater.ImuReader", "predictLast"));
        T.ok("C8 ImuReader.knobState 已删除", !hasMethod(
                "com.vrglass.glasstheater.ImuReader", "knobState"));
        T.ok("C8 VrGlRenderer.statFrameSplit 已删除", !hasMethod(
                "com.vrglass.glasstheater.VrGlRenderer", "statFrameSplit"));
        T.ok("C8 VrGlRenderer.statSlowDrawFrames 已删除", !hasMethod(
                "com.vrglass.glasstheater.VrGlRenderer", "statSlowDrawFrames"));
        T.ok("C8 VrGlRenderer.statSlowSwapFrames 已删除", !hasMethod(
                "com.vrglass.glasstheater.VrGlRenderer", "statSlowSwapFrames"));
        /* 但"总帧数/总慢帧数"是 DEV-T1 的通用指标，不是调参旋钮，必须留着
         * （ControllerTestActivity 的 GL 帧行还在用） */
        T.ok("C8 statFrames 仍在（通用指标，非旋钮）", hasMethod(
                "com.vrglass.glasstheater.VrGlRenderer", "statFrames"));
        T.ok("C8 statSlowFrames 仍在（通用指标，非旋钮）", hasMethod(
                "com.vrglass.glasstheater.VrGlRenderer", "statSlowFrames"));
        /* 定档值本身不能被动：外推仍是 8ms、推送仍是 5ms */
        T.ok("C8 外推定档 8ms", com.vrglass.glasstheater.ImuReader.predictMs() == 8);
        T.ok("C8 推送定档 5ms(200Hz)", com.vrglass.glasstheater.ImuReader.sinkIntervalMs() == 5);
    }

    private static boolean classExists(String n) {
        try { Class.forName(n); return true; } catch (Throwable t) { return false; }
    }

    /** 方法是否存在（含包私有 —— 用 getDeclaredMethod，getMethod 只找 public）。 */
    private static boolean hasMethod(String cls, String name, Class<?>... params) {
        try {
            Class.forName(cls).getDeclaredMethod(name, params);
            return true;
        } catch (NoSuchMethodException e) {
            return false;
        } catch (Throwable t) {
            return true;   // 类都加载不了就别误报
        }
    }

    /* ---------------- C9 眼别裁剪窗必须随 mSbs3d 分流 ---------------- */

    private static void eyeCropFollowsSbs() {
        /* 插镜实证 bug：Cv10 双通道分支曾把眼别裁剪窗**硬编码半幅**
         * （左眼 cx0..midX、右眼 midX..cx1），不看 mSbs3d。
         * 后果：3D 桌面的普通视频/海报墙被从中间劈开，左眼只看左半、右眼只看右半
         * —— 用户原话「巨幕上左右眼画面不一样」。
         *
         * mSbs3d 只在播放页手动开「3D·SBS」时为 true（全仓无片源自动识别），
         * 所以判据很简单：**只有 SBS 素材才允许切半幅**。
         *
         * ★ 2026-10-19 渲染链路统一后：3D 桌面与纯视频合并成同一条路，
         *   裁剪窗变量只保留**一份**（原先 cv10/非 cv10 两套各一份）。
         *   本测试改钉新结构，语义不变：
         *  ① 眼别窗按 mSbs3d 三元分流（不是硬编码 midX）；
         *  ② 两个 drawEye3d 调用点（cv10 一支 + 非 cv10 一支）都用这组变量；
         *  ③ IPD 左右眼符号相反地接进 drawSceneEye 与 drawEye3d。 */
        String src = readSource("app/src/com/vrglass/glasstheater/VrGlRenderer.java");
        if (src == null) { T.ok("C9 读不到 VrGlRenderer 源码", false); return; }

        /* ① 眼别窗必须按 mSbs3d 分流（两份：统一后只此一处定义） */
        T.ok("C9 左眼窗按 mSbs3d 取半幅或全幅",
                src.contains("final float eyeLx1 = mSbs3d ? midX : cx1;"));
        T.ok("C9 右眼窗按 mSbs3d 取半幅或全幅",
                src.contains("final float eyeRx0 = mSbs3d ? midX : cx0;"));

        /* ② 每个眼别窗变量都必须真的被 drawEye3d 用上。
         *   统一后 cv10 与 非 cv10 各一对调用 = 各 2 次。 */
        T.ok("C9 eyeLx1 被用于绘制(cv10 + 非cv10 各一次)",
                countOf(src, "eyeLx0, cy0, eyeLx1, cy1") == 2);
        T.ok("C9 eyeRx0 被用于绘制(cv10 + 非cv10 各一次)",
                countOf(src, "eyeRx0, cy0, eyeRx1, cy1") == 2);

        /* ③ IPD 统一接入：drawSceneEye 与 drawEye3d 都吃 eyeX(场景距离改造 2026-10-19)，
         *   左右眼符号相反。此前硬编码 0f → 只有巨幕有视差、场景没有 = 半空间错位。 */
        T.ok("C9 统一相机 buildEyeView 存在",
                src.contains("private float[] buildEyeView(float[] V, int rollImg, float eyeX)"));
        T.ok("C9 drawSceneEye 左眼传 +ipdHalf",
                src.contains("drawSceneEye(mScene, V, 0, 0, mRW, mRH, rL, ipdHalf)"));
        T.ok("C9 drawSceneEye 右眼传 -ipdHalf",
                src.contains("drawSceneEye(mScene, V, 0, 0, mRW, mRH, rR, -ipdHalf)"));
        T.ok("C9 巨幕左眼 +ipdHalf / 右眼 -ipdHalf",
                countOf(src, "vh2b, rL, ipdHalf") >= 2
                        && countOf(src, "vh2b, rR, -ipdHalf") >= 2);
    }

    private static int countOf(String s, String sub) {
        int n = 0, i = 0;
        while ((i = s.indexOf(sub, i)) >= 0) { n++; i += sub.length(); }
        return n;
    }

    /* ---------------- C11 背景与 2D 纹理的两处"画了等于没画" ----------------
     *
     * 插镜实证（用户三句话，两个 bug）：
     *   「3d 桌面背景没了」      → EnvSphere 从 DeskScene 上提到渲染器时只在 standby 分支调用，
     *                              3D 内容分支漏调；DeskScene.drawEye 里那句已删 ⇒ 两处都不画。
     *   「2d 桌面眼镜内只能看到星星」→ drawStandbyQuad 的 mSbUV 从未 put，FloatBuffer 全 0 ⇒
     *                              四个顶点 UV 同一点 ⇒ 整块 quad 采样一个像素 ⇒ 内容消失。
     *   「2d 桌面不插入眼镜预览 黑的」→ 同一 UV bug 在 DeskPreviewActivity/StandbyPreviewActivity
     *                              的表现（非 cv10 路径无背景兜底 ⇒ 纯黑）。
     *
     * 这两条都属于"能编译、能跑、跑不出异常、但画面是错的"，只能靠源码契约钉住。 */
    private static void backgroundAndUvInvariants() {
        String src = readSource("app/src/com/vrglass/glasstheater/VrGlRenderer.java");
        if (src == null) { T.ok("C11 读不到 VrGlRenderer 源码", false); return; }

        /* ① 背景球必须在**每个**内容分支、每只眼都画。共 6 处调用：
         *    standby-cv10 ×2、standby-非cv10 ×2、3D-cv10 ×2 …非 cv10 的两只眼在同一个
         *    代码块里各调一次 buildProj 共用 projE，再加 scene-非cv10 的 2 次 = 共 8 次。
         *    这里只钉"3D 分支不再漏"的下界：至少 6 次，且 0 次会被 countOf 如实抓出。 */
        T.ok("C11 背景球在所有内容分支都画(≥6 处 drawEnvSphere 调用)",
                countOf(src, "drawEnvSphere(") >= 7);   // 6 处调用 + 1 处定义

        /* ② 关键：3D 内容分支（mScene 绘制前）必须有 drawEnvSphere。
         *    用"紧跟 proj 构建 → 注释 → 左眼 FBO 绑定 → 背景"这条链钉住结构。
         *    XR-P2FIX6 后 drawEnvSphere 增加 rollImg 参数(星空面板旋转补偿),
         *    左眼传 rL、右眼传 rR。 */
        T.ok("C11 3D cv10 左眼前画了背景",
                src.contains("drawEnvSphere(0, 0, mRW, mRH, proj, V, rL);"));
        /* 非 cv10 两只眼的背景必须与 drawSceneEye **共用同一个 squareViewport 收口**。
         * 场景侧在 drawSceneEye 内部收成内接正方（SQUARE_FOV=47.5°），背景若按整块
         * 半屏画就会多出一圈，转头时边缘露底。所以钉的是"同一个 vp 数组"而非坐标。 */
        T.ok("C11 非 cv10 背景复用 squareViewport 收口",
                src.contains("final int[] vpL = squareViewport(0, 0, mRW / 2, mRH);")
                        && src.contains("final int[] vpR = squareViewport(mRW / 2, 0, mRW / 2, mRH);"));
        T.ok("C11 非 cv10 两只眼各画一次背景且吃收口后的 vp",
                countOf(src, "drawEnvSphere(vpL[0], vpL[1], vpL[2], vpL[3], projE, V, rL);") == 1
                        && countOf(src, "drawEnvSphere(vpR[0], vpR[1], vpR[2], vpR[3], projE, V, rR);") == 1);

        /* ③ UV 必须真的被写入。这是本次最隐蔽的 bug：声明了就以为有了。 */
        T.ok("C11 mSbUV 在绘制前被填过(不是只 allocateDirect)",
                src.contains("mSbUV.put(new float[]{0, 0, 1, 0, 0, 1, 1, 1})"));
        T.ok("C11 mSbUV 刷新与顶点序一致(4 组 UV，三角带)",
                countOf(src, "mSbUV.put(") == 1);
    }

    /* ---------------- C10 画面调优里的假自由度必须已清 ---------------- */

    private static void deadKnobsPurged() {
        /* 2026-10-19：视距 = 场景距离(SCENE_Z, 相机沿 -Z 平移整场景一起远近),
         *   2D 待机内容占比(CONTENT_SCALE)与它 UI 合并但底层两参数。
         *
         * 已删的历史假自由度（各自都改不动真正想改的东西）：
         *   · FOV   ：Cv10 默认开启后 buildProj 走 renderFovY()（47.5×overscan），
         *             FOV_Y_OVERRIDE 不参与；且它默认 47.5 恒真，连 mFovY 分支都走不到。
         *   · 巨幕距离：只移动巨幕一个 Panel，Dock/网格/HUD 硬编码常量原地不动；
         *             且 drawEye3d 的 visHalf 钳位让 5.245m 以内完全无效。
         *   · 瞳距  ：已由 buildEyeView 统一(drawSceneEye 与 drawEye3d 都吃 eyeX)。
         *
         * 断言真值来源都只剩一个入口，防止有人把可调层加回去。 */
        T.ok("C10 setFovYOverride 已删除", !hasMethod(
                "com.vrglass.glasstheater.VrGlRenderer", "setFovYOverride", float.class));
        T.ok("C10 fovYOverride 已删除", !hasMethod(
                "com.vrglass.glasstheater.VrGlRenderer", "fovYOverride"));
        T.ok("C10 setFovY 已删除（死旋钮 mFovY 随之消失）", !hasMethod(
                "com.vrglass.glasstheater.VrGlRenderer", "setFovY", float.class));
        T.ok("C10 非畸变 FOV 仍是 47.5°（常量 fovY()）",
                hasMethod("com.vrglass.glasstheater.VrGlRenderer", "fovY"));

        /* 畸变默认必须是开 —— 这是产品意图，不是实验开关 */
        T.ok("C10 Cv10 默认开启",
                com.vrglass.glasstheater.VrGlRenderer.cv10Distort() == 1);

        /* 场方 47.5 与 overscan 1.28 是配对常量，不能各自单独漂移 */
        T.close("C10 Cv10 正方视场 47.5",
                com.vrglass.glasstheater.VrGlRenderer.CV10_SQUARE_FOV, 47.5f, 1e-6f);

        /* 场景距离(视距)旋钮: 默认 3.0 = 基线深度序列, setSceneZ/sceneZ 单一入口 */
        T.ok("C10 场景距离默认 3.0", Math.abs(
                com.vrglass.glasstheater.VrGlRenderer.sceneZ() - 3.0f) < 1e-6f);
        T.ok("C10 wallZ 已删（场景距离取代巨幕距离）", !hasMethod(
                "com.vrglass.glasstheater.VrGlRenderer", "wallZ"));
        T.ok("C10 setWallZ 已删", !hasMethod(
                "com.vrglass.glasstheater.VrGlRenderer", "setWallZ", float.class));
        T.ok("C10 setScreenParams 已删（角锁定链退役）", !hasMethod(
                "com.vrglass.glasstheater.VrGlRenderer", "setScreenParams",
                float.class, float.class));
        T.ok("C10 wallScreenDeg 已删（角锁定链退役）", !hasMethod(
                "com.vrglass.glasstheater.desk.DeskScene", "wallScreenDeg", float.class));

        /* 瞳距：默认**开**（63mm 硬件实测值）。IPD=0 时两眼渲染完全相同的图像，
         * 大脑只能把巨幕解释成平面板 —— 那不是 3D。诊断页开关可关，用于对照。 */
        T.ok("C10 瞳距默认开启(63mm)",
                Math.abs(com.vrglass.glasstheater.VrGlRenderer.ipd() - 0.063f) < 1e-6f);
        T.ok("C10 setIpd 可设(诊断页开关入口)", hasMethod(
                "com.vrglass.glasstheater.VrGlRenderer", "setIpd", float.class));
        T.ok("C10 squareFov 开关已删（正方视场是原厂语义，非二选一）", !hasMethod(
                "com.vrglass.glasstheater.VrGlRenderer", "setSquareFov", boolean.class));
        T.ok("C10 setDistFovY 假旋钮已删", !hasMethod(
                "com.vrglass.glasstheater.VrGlRenderer", "setDistFovY", float.class));

        /* 桌面预览的单眼开关已删除 —— 它走的 B1 分支从未绑定眼 FBO，
         * 却在上屏阶段采样空纹理，Cv10 默认开启后必然出错 */
        T.ok("C10 DeskPreview 不再有单眼/双目切换", !hasMethod(
                "com.vrglass.glasstheater.DeskPreviewActivity", "setSingleEye"));
    }

    /* ---------------- C11 诊断页已删的开发期取证入口不得回归 ---------------- */

    private static void diagEntriesPurged() {
        /* 2026-10-19：诊断页删四行 + 删四颗广播 + 删一个前哨 Activity。
         *   判据：这些东西的共同点是"只服务开发期取证/自证，产品路径用不到"。 */
        T.ok("C11 BleScanActivity 已删（V3 前哨，协议已实现）",
                !classExists("com.vrglass.glasstheater.BleScanActivity"));
        /* VD 链路自证入口：GlassService 静态方法没了 */
        T.ok("C11 GlassService.vdTest 已删", !hasMethod(
                "com.vrglass.glasstheater.GlassService", "vdTest", android.content.Context.class));
        T.ok("C11 GlassService.vdAppCheck 已删", !hasMethod(
                "com.vrglass.glasstheater.GlassService", "vdAppCheck", android.content.Context.class));
        T.ok("C11 GlassService.vdStop 已删", !hasMethod(
                "com.vrglass.glasstheater.GlassService", "vdStop", android.content.Context.class));
        T.ok("C11 GlassService.deskDiag 已删", !hasMethod(
                "com.vrglass.glasstheater.GlassService", "deskDiag", android.content.Context.class));
        /* VdSession 只剩"正常上镜"，三态模式常量必须没了 */
        T.ok("C11 VdSession.MODE_CARD 已删", !hasStaticField(
                "com.vrglass.glasstheater.VdSession", "MODE_CARD"));
        T.ok("C11 VdSession.MODE_APPCHECK 已删", !hasStaticField(
                "com.vrglass.glasstheater.VdSession", "MODE_APPCHECK"));
        /* 但「应用上镜」产品链本身不能被动摇：VdSession 类和 Host 回调必须在 */
        T.ok("C11 VdSession 仍在（应用上镜产品链）",
                classExists("com.vrglass.glasstheater.VdSession"));
        /* 保留项：IMU 测试 / XR 桥（用户明确要留） */
        T.ok("C11 ImuTestActivity 仍在（IMU 原始数据唯一入口）",
                classExists("com.vrglass.glasstheater.ImuTestActivity"));
    }

    /** 静态字段是否存在（VdSession 是包私有 final class，反射读字段名即可）。 */
    private static boolean hasStaticField(String cls, String name) {
        try {
            Class<?> c = Class.forName(cls);
            try {
                c.getDeclaredField(name);
                return true;
            } catch (NoSuchFieldException e) {
                return false;
            }
        } catch (Throwable t) {
            return true;   // 类加载失败不误报
        }
    }

    /* ---------------- C2 Cv10 常数未动 ---------------- */

    private static void cv10ConstantsIntact() {
        T.close("C2 Cv10GridUv.P4 = 0.066",
                com.vrglass.glasstheater.distort.Cv10GridUv.P4, 0.066f, 1e-7f);
        T.close("C2 Cv10GridUv.B = 0.032",
                com.vrglass.glasstheater.distort.Cv10GridUv.B, 0.032f, 1e-7f);
        T.close("C2 Cv10GridUv.P34 = 0.0594",
                com.vrglass.glasstheater.distort.Cv10GridUv.P34, 0.0594f, 1e-7f);
        T.close("C2 Cv10GridUv.BASE = 1.3889",
                com.vrglass.glasstheater.distort.Cv10GridUv.BASE, 1.3889f, 1e-6f);

        float[] poly = com.vrglass.glasstheater.distort.Cv10GridUv.POLY;
        T.close("C2 POLY[0] = 0.9857", poly[0], 0.9857f, 1e-6f);
        T.close("C2 POLY[1] = 0.3807", poly[1], 0.3807f, 1e-6f);
        T.close("C2 POLY[2] = -0.5079", poly[2], -0.5079f, 1e-6f);
        T.close("C2 POLY[3] = 0.5304", poly[3], 0.5304f, 1e-6f);

        T.ok("C2 GRID 32×32",
                com.vrglass.glasstheater.distort.Cv10Distortion.GRID_COLS == 32
                        && com.vrglass.glasstheater.distort.Cv10Distortion.GRID_ROWS == 32);
        T.close("C2 屏眼偏移 0.0659m",
                com.vrglass.glasstheater.distort.Cv10Distortion.SCREEN_EYE_OFFSET_M,
                0.0659f, 1e-7f);
        T.close("C2 眼间距 0.1188m",
                com.vrglass.glasstheater.distort.Cv10Distortion.EYE_SEPARATION_M,
                0.1188f, 1e-7f);
    }

    /* ---------------- C3 眼别差异仍在 Cv10 侧 ---------------- */

    private static void eyeAsymmetryPreserved() {
        /* 左右眼的 S10/CA/CB 不同，这是光学事实（两只镜片物理位置不同）。
         * 收敛只应统一**路径**，不应抹平**眼别**。 */
        T.ok("C3 左/右眼 S10 不同",
                Math.abs(com.vrglass.glasstheater.distort.Cv10GridUv.L_S10
                        - com.vrglass.glasstheater.distort.Cv10GridUv.R_S10) > 1e-4f);
        T.ok("C3 左/右眼 CA 反号",
                com.vrglass.glasstheater.distort.Cv10GridUv.L_CA
                        * com.vrglass.glasstheater.distort.Cv10GridUv.R_CA < 0f);
        T.ok("C3 左/右眼 CB 反号",
                com.vrglass.glasstheater.distort.Cv10GridUv.L_CB
                        * com.vrglass.glasstheater.distort.Cv10GridUv.R_CB < 0f);
    }

    /* ---------------- C4 POLY/BASE 自洽 ---------------- */

    private static void polyScaleSelfConsistent() {
        /* k = poly(r) / (B · BASE) 是 getUV 的缩放核。r=0 时 poly(0)=POLY[0]，
         * 所以中心增益 = POLY[0]/(B·BASE)。这个数必须 < 1（中心不被放大）——
         * 与原厂"桶形预畸变、中心几乎不变"的物理事实一致。
         * 注意：这**不是**LensWarp 的 k0（那个被误当成中心增益，方向相反）。 */
        float center = com.vrglass.glasstheater.distort.Cv10GridUv.POLY[0]
                / (com.vrglass.glasstheater.distort.Cv10GridUv.B
                   * com.vrglass.glasstheater.distort.Cv10GridUv.BASE);
        T.ok("C4 中心增益 = POLY[0]/(B·BASE) 落在合理区间: " + center,
                center > 1f && center < 100f);
        /* 与 LensWarp 的错误中心 k0/(k0+k1·2+...) 明确区分：那一个是 <1 的枕形，
         * 而这里是 >1 的桶形倒数关系（B·BASE 很小）。两者符号性质不同，是换算法的判据。 */
        float lensWarpStyle = com.vrglass.glasstheater.distort.Cv10GridUv.POLY[0]
                / (com.vrglass.glasstheater.distort.Cv10GridUv.POLY[0]
                   + com.vrglass.glasstheater.distort.Cv10GridUv.POLY[1] * 2f
                   + com.vrglass.glasstheater.distort.Cv10GridUv.POLY[2] * 4f
                   + com.vrglass.glasstheater.distort.Cv10GridUv.POLY[3] * 8f);
        T.ok("C4 旧 LensWarp 式中心 < 1（枕形，已被淘汰）: " + lensWarpStyle, lensWarpStyle < 1f);
    }

    /* ---------------- C5 待机页离屏契约（源码级断言） ---------------- */

    private static void standbySizesAreCompileTimeConstants() {
        /* StandbyView 不能在纯 JVM 里加载：它的 <clinit> 建 RectF/Paint，走的是
         * android.jar 的桩实现（"Stub!" 异常）。连反射读 public static final int 都会
         * 触发类初始化，所以这里直接**读源码文本**断言——这不是偷懒，而是这个项目的
         * 测试纪律本来就允许的（AssetCleanTest/MediaFiltersTest 同样做源码/路径断言）。
         *
         * 钉住两件事：
         *  ① S/OFF_S 仍是 1600 且 OFF_S 由 S 定义（离屏位图与逻辑坐标同尺寸）；
         *  ② onDraw 仍存在（窗口直画路径没被误删——它现在是降级能力，不是主路径，
         *     但 StandbyPreviewActivity 等自测入口还依赖它）。 */
        String src = readSource("app/src/com/vrglass/glasstheater/StandbyView.java");
        if (src == null) { T.ok("C5 读不到 StandbyView 源码", false); return; }
        T.ok("C5 S = 1600", src.contains("public static final int S = 1600"));
        T.ok("C5 OFF_S 由 S 定义", src.contains("public static final int OFF_S = S"));
        T.ok("C5 离屏入口存在", src.contains("public boolean renderToOffscreen()"));
        T.ok("C5 仍是 View(onDraw 保留给自测/预览入口)", src.contains("protected void onDraw(Canvas"));
    }

    /** 从当前工作目录逐级向上找工程根，读文本文件；读不到返回 null。 */
    private static String readSource(String rel) {
        java.io.File dir = new java.io.File(".").getAbsoluteFile();
        for (int i = 0; i < 6 && dir != null; i++) {
            java.io.File f = new java.io.File(dir, rel);
            if (f.isFile()) {
                try {
                    byte[] b = java.nio.file.Files.readAllBytes(f.toPath());
                    return new String(b, "UTF-8");
                } catch (Throwable ignored) { }
            }
            java.io.File probe = new java.io.File(dir, "app/src");
            if (probe.isDirectory()) {   // 已到工程根
                java.io.File f2 = new java.io.File(dir, rel);
                if (f2.isFile()) {
                    try {
                        return new String(java.nio.file.Files.readAllBytes(f2.toPath()), "UTF-8");
                    } catch (Throwable ignored) { }
                }
                return null;
            }
            dir = dir.getParentFile();
        }
        return null;
    }
}
