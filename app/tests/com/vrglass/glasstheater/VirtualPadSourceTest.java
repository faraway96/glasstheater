package com.vrglass.glasstheater;

import java.util.ArrayList;
import java.util.List;

/**
 * V3-PAD(DES-05 §3.2): VirtualPadSource 手势判定/触点归一/转发语义 JVM 测试。
 * 阈值全部对齐现有实现:轻点<40 内容px(=handleButton bit1)/快滑>300px 且 <250ms。
 * VirtualPadSource 零 android 依赖,纯 JVM 可执行。
 */
public class VirtualPadSourceTest {
    /** 事件记录宿主 */
    private static class Rec implements VirtualPadSource.Host {
        final List<String> ev = new ArrayList<String>();
        @Override public void onTouch(int x, int y, boolean c) {
            ev.add("T" + x + "," + y + (c ? "+" : "-"));
        }
        @Override public void onButton(int bit, boolean down) {
            ev.add("B" + bit + (down ? "+" : "-"));
        }
        @Override public void onState(String s) { ev.add("S:" + s); }
        @Override public void onGesture(String d) { ev.add("G:" + d); }
        String join() {
            StringBuilder sb = new StringBuilder();
            for (String e : ev) sb.append(sb.length() == 0 ? "" : "|").append(e);
            return sb.toString();
        }
        void clear() { ev.clear(); }
    }

    public static void main(String[] a) throws Exception {
        VirtualPadSource vp = VirtualPadSource.get();
        Rec r = new Rec();

        // ① 归一:0..1 → 0..255(BLE 同刻度);越界钳位
        vp.attach(r);
        vp.dispatchTouch(0.5f, 0.25f, true);
        T.ok("归一(0.5,0.25)→(128,64)", r.ev.contains("T128,64+"));
        vp.dispatchTouch(2.0f, -1.0f, true);
        T.ok("越界钳位→(255,0)", r.ev.contains("T255,0+"));
        vp.dispatchTouch(0.5f, 0.25f, false);
        r.clear();
        vp.detach(r);
        T.ok("无宿主直喂不抛", vpLastSafe(vp));

        // ② 轻点:位移<40 内容px → 合成确认沿,且按钮沿先于抬手(服务侧 mTouchOn 语义)
        vp.attach(r);
        vp.dispatchTouch(0.5f, 0.5f, true);
        vp.dispatchTouch(0.505f, 0.5f, true);    // 8px < 40
        vp.dispatchTouch(0.503f, 0.5f, false);
        String seq = r.join();
        T.ok("轻点=按钮沿先于抬手", seq.indexOf("B1+|B1-") >= 0
                && seq.indexOf("B1-") < seq.lastIndexOf("T"));
        T.ok("轻点合成 bit1 down+up 各一次", count(seq, "B1+") == 1 && count(seq, "B1-") == 1);
        T.ok("轻点手势回显", seq.contains("G:轻点"));
        r.clear();

        // ③ 快滑:>300px 且 <250ms → 快滑回显,不合成确认沿
        vp.dispatchTouch(0.8f, 0.5f, true);
        vp.dispatchTouch(0.5f, 0.5f, true);      // 0.3*1600=480px > 300,同步执行 <250ms
        vp.dispatchTouch(0.2f, 0.5f, false);
        seq = r.join();
        T.ok("快滑不合成确认", count(seq, "B1+") == 0);
        T.ok("快滑手势回显(◀=下一页方向)", seq.contains("G:快滑◀"));
        r.clear();

        // ④ 慢拖:>300px 但 ≥250ms → 拖动(非快滑)
        vp.dispatchTouch(0.5f, 0.2f, true);
        Thread.sleep(260);                        // 超时窗
        vp.dispatchTouch(0.9f, 0.2f, true);
        vp.dispatchTouch(0.9f, 0.2f, false);
        seq = r.join();
        T.ok("慢长拖=拖动非快滑", seq.contains("G:拖动") && !seq.contains("G:快滑"));
        T.ok("慢长拖不合成确认", count(seq, "B1+") == 0);
        r.clear();

        // ⑤ synthTap:无接触历史=面板中心(127,127)合成完整笔画+确认沿+收笔
        vp.dispatchTouch(0.2f, 0.2f, false);      // 确保非接触态
        r.clear();
        vp.synthTap();
        seq = r.join();
        T.ok("synthTap 含触点(127,127)", seq.contains("T127,127+"));
        T.ok("synthTap 确认沿成对", count(seq, "B1+") == 1 && count(seq, "B1-") == 1);
        T.ok("synthTap 收笔(先按钮后抬手)", seq.indexOf("B1+") < seq.lastIndexOf("T127,127-"));
        r.clear();

        // ⑥ dispatchButton 直发(返回=bit5)
        vp.dispatchButton(5, true);
        vp.dispatchButton(5, false);
        seq = r.join();
        T.ok("dispatchButton 转发 bit5", seq.contains("B5+") && seq.contains("B5-"));
        r.clear();

        // ⑦ 提供方生命周期:attach≠活跃;start/stop 切 isActive;stop 摘主宿主留回显
        T.ok("未 start 时 isActive=false", !vp.isActive());
        Rec primary = new Rec();
        vp.start(primary);
        T.ok("start 后 isActive=true", vp.isActive());
        vp.dispatchTouch(0.5f, 0.5f, true);
        vp.dispatchTouch(0.5f, 0.5f, false);
        T.ok("主宿主与回显宿主同收", primary.ev.size() > 0 && r.ev.size() > 0);
        vp.stop();
        T.ok("stop 后 isActive=false", !vp.isActive());
        primary.clear();
        r.clear();
        vp.dispatchButton(0, true);
        T.ok("stop 摘主宿主,回显宿主仍在", primary.ev.size() == 0 && r.ev.contains("B0+"));
        vp.detach(r);
        T.ok("用例收尾(套件隔离)", true);

        System.exit(T.summary("VirtualPadSourceTest"));
    }

    /** 无宿主 dispatch 安全性(早退;返回 true 即未抛) */
    private static boolean vpLastSafe(VirtualPadSource vp) {
        try {
            vp.dispatchTouch(0.1f, 0.1f, false);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static int count(String s, String sub) {
        int n = 0, i = 0;
        while ((i = s.indexOf(sub, i)) >= 0) { n++; i += sub.length(); }
        return n;
    }
}
