package com.vrglass.deskunlock;

import java.lang.reflect.Method;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * v4:折叠态虚拟屏保活。
 * 背景(2026-10-07 实测):GlassDesk 虚拟屏上任务能 Resumed 但 visible=false/
 * visibleRequested=false,折叠(CLOSED)时 OneUI 把 Desk 容器 Minimized、应用窗口不渲染。
 * 本版:
 *   1) ActivityTaskSupervisor.isCallerAllowedToLaunchOnDisplay -> true(上代 CoverUnlock 已验证)
 *   2) DisplayContent.isSleeping() 对非默认屏(did>1)强制 false —— 折叠睡眠门主攻点
 *   3) DesktopMode/Dex 控制器探针:dump 方法表 + 钩 minim*/sleep*/fold* 调用流(诊断)
 *   4) Task.setVisible 调用追踪(诊断)
 */
public class MainHook implements IXposedHookLoadPackage {

    private static final String TAG = "DeskUnlock";

    private static void log(String s) { android.util.Log.e(TAG, s); }

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpp) {
        if (!"android".equals(lpp.packageName)) return;
        log("v4 injected into system_server");
        ClassLoader cl = lpp.classLoader;

        // 1) am start --display 门禁(上代验证)
        forceTrue(cl, "com.android.server.wm.ActivityTaskSupervisor",
                "isCallerAllowedToLaunchOnDisplay");

        // 2) 折叠睡眠门:虚拟屏强制醒着
        try {
            Class<?> dc = XposedHelpers.findClass("com.android.server.wm.DisplayContent", cl);
            XposedBridge.hookAllMethods(dc, "isSleeping", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    if (!Boolean.TRUE.equals(p.getResult())) return;
                    int did = -1;
                    try { did = XposedHelpers.getIntField(p.thisObject, "mDisplayId"); }
                    catch (Throwable t) {
                        try { did = (Integer) XposedHelpers.callMethod(p.thisObject, "getDisplayId"); }
                        catch (Throwable ignore) { }
                    }
                    if (did > 1) {
                        p.setResult(Boolean.FALSE);
                        log("isSleeping(d" + did + ") true->false (fold-keep-awake)");
                    }
                }
            });
            log("hooked DisplayContent.isSleeping");
        } catch (Throwable t) {
            log("isSleeping hook err: " + t);
        }

        // 3) DesktopMode/Dex 控制器探针
        String[] probes = {
                "com.android.server.wm.DesktopModeController",
                "com.samsung.android.desktopmode.DesktopModeController",
                "com.android.server.wm.DexController",
                "com.android.server.wm.DesktopModeTaskOrganizer",
                "com.android.server.wm.DesktopModes"
        };
        for (final String name : probes) {
            try {
                Class<?> c = XposedHelpers.findClass(name, cl);
                StringBuilder sb = new StringBuilder(name + " methods:");
                for (Method m : c.getDeclaredMethods()) sb.append(' ').append(m.getName());
                log(sb.toString());
                for (Method m : c.getDeclaredMethods()) {
                    final String mn = m.getName();
                    String low = mn.toLowerCase();
                    if (low.contains("minim") || low.contains("sleep") || low.contains("fold")) {
                        XposedBridge.hookMethod(m, new XC_MethodHook() {
                            @Override protected void beforeHookedMethod(MethodHookParam p) {
                                log(name + "." + mn + " IN");
                            }
                            @Override protected void afterHookedMethod(MethodHookParam p) {
                                log(name + "." + mn + " OUT -> " + p.getResult());
                            }
                        });
                    }
                }
            } catch (Throwable t) {
                log("probe " + name + ": class not found(跳过)");
            }
        }

        // 4) Task 可见性追踪
        try {
            Class<?> task = XposedHelpers.findClass("com.android.server.wm.Task", cl);
            XposedBridge.hookAllMethods(task, "setVisible", new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) {
                    if (p.args.length > 0) {
                        log("Task.setVisible(" + p.args[0] + ") " + desc(p.thisObject));
                    }
                }
            });
            log("hooked Task.setVisible");
        } catch (Throwable t) {
            log("Task.setVisible err: " + t);
        }
    }

    private static void forceTrue(ClassLoader cl, String cn, String mn) {
        try {
            Class<?> c = XposedHelpers.findClass(cn, cl);
            XposedBridge.hookAllMethods(c, mn, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    if (Boolean.FALSE.equals(p.getResult())) {
                        p.setResult(Boolean.TRUE);
                        log(mn + " false->true");
                    }
                }
            });
            log("hooked " + cn + "." + mn);
        } catch (Throwable t) {
            log("forceTrue " + mn + " err: " + t);
        }
    }

    private static String desc(Object o) {
        try {
            return "Task#" + XposedHelpers.getIntField(o, "mTaskId");
        } catch (Throwable t) {
            return String.valueOf(o);
        }
    }
}
