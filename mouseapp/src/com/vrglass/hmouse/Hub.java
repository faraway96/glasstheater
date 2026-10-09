package com.vrglass.hmouse;

/**
 * APP-MOUSE1: 进程内组件桥(设置页/调试广播 → 无障碍服务)。
 * 红线合规: 实例引用收 private static volatile, 不新增 public static 可变字段。
 * 单进程架构(HMouseService/MouseAccessibilityService/Activity/Receiver 同进程),
 * 语义等价于主应用 VrController 的单监听注册位, 但只指向无障碍服务单例。
 */
public final class Hub {
    private static volatile MouseAccessibilityService sA11y;

    private Hub() { }

    /** 无障碍服务 onServiceConnected 注册 / onDestroy 注销(允许 null=注销) */
    public static void setA11y(MouseAccessibilityService s) { sA11y = s; }

    /** 只读出口;未开启无障碍时返回 null, 调用方自行降级 */
    public static MouseAccessibilityService a11y() { return sA11y; }
}
