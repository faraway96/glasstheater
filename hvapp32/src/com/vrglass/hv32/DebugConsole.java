package com.vrglass.hv32;

import android.util.Log;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.HashMap;
import java.util.Map;

/**
 * 调试控制台：app 内起一个本地 TCP 服务器，接收文本命令并执行。
 *
 * 为什么需要：玻璃渲染的每一次验证都要「改一行 → build → install → 启动 → 肉眼看」，
 * 一轮好几分钟，而中间大部分改动只是调参数（背景色、视口、图案开关、投影矩阵…）。
 * 有了这个控制台，改参数走 socket 命令，**不用重编译**；只有结构性改动才需要重新构建。
 *
 * 协议（纯文本，一行一条，回复以 "OK " 或 "ERR " 开头，最后一行是 "END"）：
 *   help                     列出所有命令
 *   state                    打印当前运行状态
 *   set <key> <value>        设置一个可变参数（见下方 KEYS）
 *   get <key>                读一个参数
 *   call <method> [args...]  反射调用 MainActivity 上的调试方法
 *   echo <text>              回显（连通性测试）
 *
 * 只绑定 127.0.0.1，且仅在本机 adb shell / 特权 shell 可达，不对外暴露。
 */
public class DebugConsole {
    private static final String TAG = "HV32-DBG";

    /** 可变参数表：名字 → 读取/写入器。渲染线程每帧读，volatile 保证可见。 */
    public interface Knob {
        String get();

        String set(String v);
    }

    private final MainActivity mAct;
    private final int mPort;
    private final Map<String, Knob> mKnobs = new HashMap<String, Knob>();
    private ServerSocket mServer;
    private volatile boolean mRun;
    private int mCmds;

    public DebugConsole(MainActivity act, int port) {
        mAct = act;
        mPort = port;
    }

    public void register(String name, Knob k) {
        mKnobs.put(name, k);
    }

    /**
     * ★ 文件轮询通道（主力）：shell 的 SELinux 域不允许连 app 的本地 socket，
     *   但 app 自己要读写 /sdcard 完全没问题。所以约定：
     *     /sdcard/hv32_cmd.txt   ← 命令（每次读完整内容；执行后清空）
     *     /sdcard/hv32_out.txt   ← 结果（追加「>>> 命令」+ 输出）
     *   app 每 400ms 轮询一次。改参数不用重编译。
     */
    /** 命令/结果文件放在 app 自己的外部目录 —— Android 11+ 分区存储下，
     *  app 无权读写 /sdcard 根目录，但 /sdcard/Android/data/<pkg>/files 完全自由。 */
    public String cmdFile() {
        java.io.File d = mAct.getExternalFilesDir(null);
        if (d == null) {
            d = mAct.getFilesDir();
        }
        return new java.io.File(d, "hv32_cmd.txt").getAbsolutePath();
    }

    public String outFile() {
        java.io.File d = mAct.getExternalFilesDir(null);
        if (d == null) {
            d = mAct.getFilesDir();
        }
        return new java.io.File(d, "hv32_out.txt").getAbsolutePath();
    }

    public void startFileChannel() {
        mRun = true;
        new Thread(new Runnable() {
            @Override
            public void run() {
                Log.i(TAG, "文件通道就绪: 命令=" + cmdFile() + " 结果=" + outFile());
                while (mRun) {
                    try {
                        Thread.sleep(400);
                    } catch (InterruptedException e) {
                        return;
                    }
                    java.io.File f = new java.io.File(cmdFile());
                    if (!f.exists()) {
                        continue;
                    }
                    String txt;
                    try {
                        txt = readAll(f);
                    } catch (Throwable t) {
                        continue;
                    }
                    if (txt == null || txt.trim().isEmpty()) {
                        continue;
                    }
                    // 清空命令文件（先清再执行，避免重复执行）
                    try {
                        java.io.FileWriter w = new java.io.FileWriter(f, false);
                        w.write("");
                        w.close();
                    } catch (Throwable ignored) {
                    }
                    StringBuilder res = new StringBuilder();
                    for (String line : txt.split("\n")) {
                        String t2 = line.trim();
                        if (t2.isEmpty() || t2.startsWith("#")) {
                            continue;
                        }
                        mCmds++;
                        Log.i(TAG, "◀(文件) " + t2);
                        String r;
                        try {
                            r = exec(t2);
                        } catch (Throwable e) {
                            r = "ERR " + e;
                        }
                        res.append(">>> ").append(t2).append('\n').append(r).append('\n');
                        Log.i(TAG, "▶ " + r.replace('\n', '|'));
                    }
                    try {
                        java.io.FileWriter w = new java.io.FileWriter(outFile(), true);
                        w.write(res.toString());
                        w.close();
                    } catch (Throwable t) {
                        Log.w(TAG, "写结果失败: " + t);
                    }
                }
            }
        }, "hv32-cmdfile").start();
    }

    private static String readAll(java.io.File f) throws Exception {
        java.io.FileInputStream in = new java.io.FileInputStream(f);
        try {
            byte[] b = new byte[(int) f.length()];
            int n = in.read(b);
            return n > 0 ? new String(b, 0, n, "UTF-8") : "";
        } finally {
            in.close();
        }
    }

    public void startSocketChannel() {
        mRun = true;
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    mServer = new ServerSocket(mPort, 4, InetAddress.getByName("127.0.0.1"));
                    Log.i(TAG, "调试控制台已监听 127.0.0.1:" + mPort
                            + "（用 adb shell 里 `echo help | nc 127.0.0.1 " + mPort + "` 交互）");
                    while (mRun) {
                        Socket s = mServer.accept();
                        handle(s);
                    }
                } catch (Throwable t) {
                    if (mRun) {
                        Log.e(TAG, "调试控制台异常: " + Log.getStackTraceString(t));
                    }
                }
            }
        }, "hv32-debug").start();
    }

    /** 同时启动 socket 和文件两条通道（哪条通就用哪条）。 */
    public void start() {
        startFileChannel();
        startSocketChannel();
    }

    public void stop() {
        mRun = false;
        try {
            if (mServer != null) {
                mServer.close();
            }
        } catch (Throwable ignored) {
        }
        mServer = null;
    }

    public int cmdCount() {
        return mCmds;
    }

    private void handle(Socket s) {
        PrintWriter out = null;
        try {
            s.setSoTimeout(3000);
            BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream()));
            out = new PrintWriter(s.getOutputStream(), true);
            String line;
            while ((line = in.readLine()) != null) {
                String t = line.trim();
                if (t.isEmpty()) {
                    continue;
                }
                mCmds++;
                Log.i(TAG, "◀ " + t);
                String r;
                try {
                    r = exec(t);
                } catch (Throwable e) {
                    r = "ERR " + e;
                }
                for (String ln : r.split("\n")) {
                    out.println(ln);
                }
                out.println("END");
                out.flush();
                Log.i(TAG, "▶ " + r.replace('\n', '|'));
            }
        } catch (Throwable e) {
            Log.w(TAG, "会话结束: " + e);
        } finally {
            try {
                if (out != null) {
                    out.close();
                }
            } catch (Throwable ignored) {
            }
            try {
                s.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private String exec(String cmd) throws Exception {
        String[] a = cmd.split("\\s+");
        String op = a[0].toLowerCase();

        if ("help".equals(op)) {
            StringBuilder sb = new StringBuilder("OK 命令:\n");
            sb.append("  help | state | echo <t>\n");
            sb.append("  set <key> <v> | get <key>   (当前只有 rot / roteye，且只对眼镜输出生效)\n");
            sb.append("  call <method> [args...]     (反射调用 MainActivity 的 public 方法)\n");
            sb.append("参数表 (").append(mKnobs.size()).append("):\n");
            for (String k : mKnobs.keySet()) {
                sb.append("  ").append(k).append(" = ").append(mKnobs.get(k).get()).append('\n');
            }
            return sb.toString().trim();
        }
        if ("echo".equals(op)) {
            return "OK " + cmd.substring(Math.min(5, cmd.length()));
        }
        if ("state".equals(op)) {
            return "OK " + mAct.debugState() + " cmds=" + mCmds;
        }
        if ("get".equals(op)) {
            if (a.length < 2) {
                return "ERR get 需要 key";
            }
            Knob k = mKnobs.get(a[1]);
            return k == null ? ("ERR 无此参数: " + a[1]) : ("OK " + k.get());
        }
        if ("set".equals(op)) {
            if (a.length < 3) {
                return "ERR set 需要 key 和值";
            }
            Knob k = mKnobs.get(a[1]);
            if (k == null) {
                return "ERR 无此参数: " + a[1];
            }
            return "OK " + a[1] + " = " + k.set(a[2]);
        }
        if ("call".equals(op)) {
            if (a.length < 2) {
                return "ERR call 需要方法名";
            }
            Object[] args = new Object[a.length - 2];
            Class<?>[] types = new Class<?>[a.length - 2];
            for (int i = 2; i < a.length; i++) {
                args[i - 2] = a[i];
                types[i - 2] = String.class;
            }
            java.lang.reflect.Method m = mAct.getClass()
                    .getMethod(a[1], types);
            Object r = m.invoke(mAct, args);
            return "OK " + a[1] + " -> " + r;
        }
        return "ERR 未知命令: " + op + "（试 help）";
    }
}
