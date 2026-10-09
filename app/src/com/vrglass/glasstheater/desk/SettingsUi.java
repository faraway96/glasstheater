package com.vrglass.glasstheater.desk;

import android.app.Presentation;
import android.content.Context;
import android.util.Log;
import android.view.Display;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import com.vrglass.glasstheater.ImuReader;
import com.vrglass.glasstheater.PhoneGazeSource;
import com.vrglass.glasstheater.VrController;

/**
 * 设置面板 UI 共享件(P3):GlassService 桌面与 DeskPreviewActivity(无眼镜预览)共用。
 * 全部普通 Widget, 射线→MotionEvent 注入驱动(docs/06 §4);
 * 亮度走目标窗口 screenBrightness(零权限);音量走 AudioManager。
 */
public final class SettingsUi {
    /** 宿主差异抽象 */
    public interface Hooks {
        /** 亮度滑条目标窗口(桌面 GL Presentation 窗口 / 预览 Activity 窗口);null=隐藏亮度条 */
        Window brightnessWindow();
        /** 控制源三键(倾斜0/触摸板1/手机陀螺仪2);ARCH-1②: 写走 VrController.setPointerSrc
         * (启停手机源经 SrcListener 在 setter 内完成),宿主只需刷新自有 UI */
        void onPointerSrc(int idx);
        /** 「回正(全源)」按钮 */
        void onRecenterAll();
        /** 「电量刷新」按钮 */
        void onRefreshHud();
        void toast(String s);
    }

    /** 建面板 Presentation 并挂到 ViewPanel(宿主持返回值用于 dismiss) */
    public static Presentation showOnDisplay(Context ctx, ViewPanel vp, Display d,
            final Presentation pres, final Hooks h) {
        try {
            Presentation p = pres;
            if (p != null) { try { p.dismiss(); } catch (Throwable ignored) { } }
            p = new Presentation(ctx, d) {
                @Override protected void onCreate(android.os.Bundle b) {
                    super.onCreate(b);
                    setContentView(build(this.getContext(), h));
                }
            };
            p.show();
            vp.setDecor(p.getWindow().getDecorView());
            Log.i("SettingsUi", "设置 ViewPanel 上屏 display=" + d.getDisplayId());
            return p;
        } catch (Throwable t) {
            Log.w("SettingsUi", "设置 ViewPanel 失败 " + t);
            return pres;
        }
    }

    public static View build(Context c, final Hooks h) {
        float den = c.getResources().getDisplayMetrics().density;
        LinearLayout root = new LinearLayout(c);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (14 * den);
        root.setPadding(pad, pad, pad, pad);
        root.setBackgroundColor(0xF2101014);

        TextView title = new TextView(c);
        title.setText("设置");
        title.setTextSize(20);
        title.setTextColor(0xFFFFFFFF);
        root.addView(title);

        final Window bw = h.brightnessWindow();
        if (bw != null) {
            root.addView(label(c, "亮度(眼镜屏)"));
            SeekBar bright = new SeekBar(c);
            bright.setMax(100);
            WindowManager.LayoutParams la = bw.getAttributes();
            float cur = la != null && la.screenBrightness > 0 ? la.screenBrightness : 0.6f;
            bright.setProgress((int) (cur * 100f));
            bright.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                @Override public void onProgressChanged(SeekBar s, int p, boolean fromUser) {
                    if (!fromUser) return;
                    Window w = h.brightnessWindow();
                    if (w == null) return;
                    WindowManager.LayoutParams a = w.getAttributes();
                    a.screenBrightness = Math.max(0.02f, p / 100f);
                    try { w.setAttributes(a); } catch (Throwable ignored) { }
                }
                @Override public void onStartTrackingTouch(SeekBar s) { }
                @Override public void onStopTrackingTouch(SeekBar s) { }
            });
            root.addView(bright);
        }

        root.addView(label(c, "媒体音量"));
        final android.media.AudioManager am = (android.media.AudioManager)
                c.getSystemService(Context.AUDIO_SERVICE);
        final SeekBar vol = new SeekBar(c);
        vol.setMax(am != null ? am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC) : 15);
        vol.setProgress(am != null ? am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC) : 0);
        vol.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean fromUser) {
                if (!fromUser || am == null) return;
                try {
                    am.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, p, 0);
                } catch (Throwable ignored) { }
            }
            @Override public void onStartTrackingTouch(SeekBar s) { }
            @Override public void onStopTrackingTouch(SeekBar s) { }
        });
        root.addView(vol);

        root.addView(label(c, "控制源(手动, 不自动降级)"));
        LinearLayout srcRow = new LinearLayout(c);
        srcRow.setOrientation(LinearLayout.HORIZONTAL);
        String[] srcNames = {"倾斜", "触摸板", "手机陀螺仪"};
        for (int i = 0; i < 3; i++) {
            final int idx = i;
            Button b = new Button(c);
            b.setText(srcNames[i]);
            b.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    VrController.setPointerSrc(idx);   // ARCH-1②: setter 唯一写口
                    h.onPointerSrc(idx);
                    h.toast("指针源 → " + (idx == 1 ? "触摸板拖动"
                            : (idx == 0 ? "倾斜+磁偏航" : "手机陀螺仪")));
                }
            });
            srcRow.addView(b, new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        }
        root.addView(srcRow);

        LinearLayout btnRow = new LinearLayout(c);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        Button rc = new Button(c);
        rc.setText("回正(全源)");
        rc.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { h.onRecenterAll(); h.toast("已回正: 视角对齐正前"); }
        });
        btnRow.addView(rc, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        Button info = new Button(c);
        info.setText("电量刷新");
        info.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { h.onRefreshHud(); }
        });
        btnRow.addView(info, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        root.addView(btnRow);
        return root;
    }

    private static TextView label(Context c, String s) {
        TextView t = new TextView(c);
        t.setText(s);
        t.setTextSize(13);
        t.setTextColor(0xFFCCCCCC);
        int tp = (int) (6 * c.getResources().getDisplayMetrics().density);
        t.setPadding(0, tp, 0, tp / 2);
        return t;
    }

    /** 全源回正(手柄姿态 + 眼镜头动 + 手机源参考) */
    public static void recenterAll(ImuReader imu, PhoneGazeSource gaze) {
        VrController.recenter();
        if (imu != null) imu.recenter();
        if (gaze != null) gaze.recenter();
    }

    /** 静默 toast(预览/服务共用;异常吞掉防 GL 交互线程炸) */
    public static void toast(Context c, String s) {
        try { Toast.makeText(c, s, Toast.LENGTH_SHORT).show(); } catch (Throwable ignored) { }
    }

    private SettingsUi() { }
}
