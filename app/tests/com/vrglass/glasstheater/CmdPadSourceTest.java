package com.vrglass.glasstheater;

import java.util.ArrayList;
import java.util.List;

/**
 * DEV-CMDPAD(C) 单元测试:CmdPadSource 命令手柄源(纯 JVM,零 android 依赖)。
 * 钉住转发语义与 VirtualPadSource 同构:接触沿管理/轻点按钮沿先于抬手(服务侧 mTouchOn
 * 确认链可达)/padoff 自动抬手防悬挂笔画/active 门(默认关=零事件)/越界钳位。
 */
public class CmdPadSourceTest {
    /** 事件记录宿主 */
    private static class Rec implements CmdPadSource.Host {
        final List<String> ev = new ArrayList<String>();
        @Override public void onTouch(int x, int y, boolean c) {
            ev.add("T" + x + "," + y + (c ? "+" : "-"));
        }
        @Override public void onButton(int bit, boolean down) {
            ev.add("B" + bit + (down ? "+" : "-"));
        }
        @Override public void onPose(float yawDeg, float pitchDeg) {
            ev.add("P" + (int) yawDeg + "," + (int) pitchDeg);
        }
        @Override public void onEcho(String line) { ev.add("E:" + line); }
        String join() {
            StringBuilder sb = new StringBuilder();
            for (String e : ev) sb.append(sb.length() == 0 ? "" : "|").append(e);
            return sb.toString();
        }
        void clear() { ev.clear(); }
        int count(String sub) {
            int n = 0, i = 0;
            while ((i = join().indexOf(sub, i)) >= 0) { n++; i += sub.length(); }
            return n;
        }
    }

    public static void main(String[] a) {
        CmdPadSource cp = CmdPadSource.get();
        Rec r = new Rec();

        // ① active 门:默认关=零事件(padon 前任何命令不进管线)
        T.ok("C1 单例同实例", cp == CmdPadSource.get());
        T.ok("C1 默认 isActive=false(刹车: 默认关零行为)", !cp.isActive());
        cp.attach(r);
        cp.move(100, 100);
        cp.tap(100, 100);
        cp.button(0, true);
        cp.gyro(30f, 10f);
        cp.up();
        T.ok("C1 未 padon 全部命令零事件", r.ev.isEmpty());
        r.clear();

        // ② move/up:接触沿管理 + 0..255 钳位
        cp.start(r);
        T.ok("C2 start 后 isActive=true", cp.isActive());
        cp.move(200, 150);
        cp.move(210, 150);
        cp.move(-5, 300);            // 越界钳位
        cp.up();
        cp.up();                     // 幂等:非接触态空操作
        String seq = r.join();
        T.ok("C2 首次 move 自动落笔", seq.startsWith("T200,150+"));
        T.ok("C2 拖动不重复接触沿", r.count("T200,150+") == 1 && seq.contains("|T210,150+"));
        T.ok("C2 越界钳位 (−5,300)→(0,255)", seq.contains("T0,255+"));
        T.ok("C2 up 抬手恰一次", r.count("T210,150-") == 0 && r.count("T0,255-") == 1);
        T.ok("C2 重复 up 幂等(第二条是回显非事件)", r.count("T0,255-") == 1 && r.count("E:padup (无笔画") == 1);
        r.clear();

        // ③ tap:完整轻点笔画=落笔→bit1 down/up→抬手(按钮沿先于抬手);收前笔
        cp.move(60, 60);             // 先画一笔(接触中)
        r.clear();
        cp.tap(100, 80);
        seq = r.join();
        T.ok("C3 tap 收前笔(先抬手)", seq.startsWith("T60,60-|"));
        T.ok("C3 tap 落笔→B1+→B1-→抬手 全序",
                seq.equals("T60,60-|T100,80+|B1+|B1-|T100,80-|E:padtap 100 80"));
        T.ok("C3 确认沿成对各一次", r.count("B1+") == 1 && r.count("B1-") == 1);
        r.clear();
        cp.tap(300, -1);             // 越界钳位(非接触态 tap 不收前笔)
        T.ok("C3 tap 越界钳位 (300,−1)→(255,0)", r.join().contains("T255,0+"));
        T.ok("C3 非接触态 tap 无收前笔(序列以落笔开头)", r.join().startsWith("T255,0+"));
        r.clear();

        // ④ button 直发 + 0..5 守卫(与 handleButton 同款越界忽略)
        cp.button(5, true);
        cp.button(5, false);
        cp.button(7, true);          // 越界: 忽略
        cp.button(-1, false);        // 越界: 忽略
        seq = r.join();
        T.ok("C4 bit5 down/up 直发", seq.contains("B5+") && seq.contains("B5-"));
        T.ok("C4 越界 bit 忽略", r.count("B7+") == 0 && r.count("B-1-") == 0);
        T.ok("C4 越界有回显不静默", seq.contains("E:padbtn 7"));
        r.clear();

        // ⑤ gyro:透传 + ±180/±90 钳位
        cp.gyro(30f, -10f);
        cp.gyro(200f, 50f);          // yaw 钳 180
        cp.gyro(-300f, -100f);       // yaw 钳 −180, pitch 钳 −90
        seq = r.join();
        T.ok("C5 gyro 透传 P30,-10", seq.contains("P30,-10"));
        T.ok("C5 gyro yaw 钳 ±180/pitch 钳 ±90",
                seq.contains("P180,50") && seq.contains("P-180,-90"));
        r.clear();

        // ⑥ padoff:关门 + 悬挂笔画自动抬手 + 后续命令零事件
        cp.move(120, 130);           // 留悬挂笔画
        r.clear();
        cp.stop();
        seq = r.join();
        T.ok("C6 stop 自动抬手防悬挂", seq.contains("T120,130-") && !cp.isActive());
        T.ok("C6 stop 抬手恰一次", r.count("T120,130-") == 1);
        r.clear();
        cp.move(1, 1);
        cp.tap(2, 2);
        cp.button(0, true);
        cp.gyro(1f, 1f);
        T.ok("C6 关态后续命令零事件", r.count("|T") == 0 && r.count("B0+") == 0 && r.count("P1,1") == 0);

        // ⑦ 重开:同宿主复用,最近触点保留(C6 最后一笔 (120,130);关态命令不覆盖)
        cp.start(r);
        T.ok("C7 重开后 isActive=true", cp.isActive());
        T.ok("C7 最近触点保留(缺省 tap 用)", cp.lastX255() == 120 && cp.lastY255() == 130);
        r.clear();
        cp.stop();
        cp.detach(r);
        T.ok("C7 收尾(套件隔离: 关+摘宿主)", !cp.isActive());

        System.exit(T.summary("CmdPadSourceTest"));
    }
}
