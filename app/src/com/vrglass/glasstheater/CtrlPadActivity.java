package com.vrglass.glasstheater;

import android.app.Activity;
import android.os.Bundle;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * V3-PAD(DES-05 §3/§4): 模拟手柄双模式面板(T3 触摸区 / T4 指针视图)。
 * - 拍板①: 横屏锁定(manifest screenOrientation,不跟随系统旋转);沉浸式+常亮;
 * - T3: 触点绝对映射(面板像素→0..255 与 BLE 同刻度,经 VirtualPadSource 进程内直喂);
 *   轻点=合成确认沿(<40 内容px 防误触同现判定)+手机 Vibrator 轻震 10ms(拍板④ 默认开可关);
 *   快滑(>300px 且 <250ms)=既有抬手翻页入口;长按拖动锁定 v1 不做(拍板②);
 * - T4: 指向全现成(PhoneGazeSource),面板本地回显十字;屏上快捷按钮全面去物理键(定案):
 *   确认大圆钮 88dp 右下(拇指域),ACTION_DOWN 即命中(§4.3,服务端 120ms 去抖窗);
 *   返回/回正/翻页◀▶ 顶排 ≥48dp,按钮区与指针区互斥(View 边界分发天然保证);
 * - 状态行:指针内容坐标 · 触点 0..255 · 确认/翻页计数(§3.2)。
 * 样式全引 DES-03 token(gt_accent/btn_round_primary 等);纯原生控件,禁 lambda。
 */
public class CtrlPadActivity extends Activity {
    /** 面板十字/灵敏度像素系数(度→面板 px,仅本地回显) */
    private static final float GAZE_PX_PER_DEG = 9f;

    private String mMode = ConfigStore.CTRL_T3;   // 当前面板模式(=全局手柄类型 t3/t4)
    private FrameLayout mPadHost;
    private PadAreaView mPadView;
    private GazeAreaView mGazeView;
    private TextView mStatus;
    private Button mModeBtn, mBuzzBtn;
    private PhoneGazeSource mGaze;                // T4 本地回显源(眼镜端服务源互不影响)
    private boolean mBuzzOn;
    private int mConfirms, mPages;

    /** 手势/状态回显宿主(只观察;不改变 VirtualPadSource 活跃态) */
    private final VirtualPadSource.Host mEcho = new VirtualPadSource.Host() {
        @Override public void onTouch(int x, int y, boolean contact) { refreshStatus(); }
        @Override public void onButton(int bit, boolean down) { }
        @Override public void onState(String s) { }
        @Override public void onGesture(String desc) {
            if (desc != null && desc.startsWith("轻点")) mConfirms++;
            if (desc != null && desc.startsWith("快滑")) mPages++;
            refreshStatus();
        }
    };

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        String t = getIntent() != null ? getIntent().getStringExtra("mode") : null;
        mMode = ConfigStore.CTRL_T4.equals(t) ? ConfigStore.CTRL_T4
                : (ConfigStore.CTRL_T3.equals(t) ? ConfigStore.CTRL_T3
                : ConfigStore.getCtrlType(this));
        if (!ConfigStore.CTRL_T4.equals(mMode)) mMode = ConfigStore.CTRL_T3;
        mBuzzOn = ConfigStore.isPadHaptic(this);

        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_FULLSCREEN);

        float den = getResources().getDisplayMetrics().density;
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFF000000);
        root.setPadding((int) (8 * den), (int) (4 * den), (int) (8 * den), (int) (4 * den));

        // ---- 顶排快捷钮(≥48dp;确认/返回/回正/翻页 + 震动开关 + 模式切换) ----
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        mkBtn(top, "返回", 0, new View.OnClickListener() {
            @Override public void onClick(View v) {
                VirtualPadSource.get().dispatchButton(5, true);    // 合成返回沿(2D 关浮层/VD 注返回)
                VirtualPadSource.get().dispatchButton(5, false);
            }
        });
        mkBtn(top, "回正", 0, new View.OnClickListener() {
            @Override public void onClick(View v) {
                GlassService.notifyPhoneRecenter(CtrlPadActivity.this);
                if (mGaze != null) mGaze.recenter();
                toast("已回正记参考");
            }
        });
        mkBtn(top, "翻页◀", 0, new View.OnClickListener() {
            @Override public void onClick(View v) { padPage(-1); }
        });
        mkBtn(top, "翻页▶", 0, new View.OnClickListener() {
            @Override public void onClick(View v) { padPage(1); }
        });
        mBuzzBtn = mkBtn(top, mBuzzOn ? "震动:开" : "震动:关", 0, new View.OnClickListener() {
            @Override public void onClick(View v) {
                mBuzzOn = !mBuzzOn;
                ConfigStore.setPadHaptic(CtrlPadActivity.this, mBuzzOn);
                mBuzzBtn.setText(mBuzzOn ? "震动:开" : "震动:关");
            }
        });
        mModeBtn = mkBtn(top, "", 0, new View.OnClickListener() {
            @Override public void onClick(View v) {
                applyMode(ConfigStore.CTRL_T3.equals(mMode)
                        ? ConfigStore.CTRL_T4 : ConfigStore.CTRL_T3);
            }
        });
        // 顶排横向可滚(窄屏不裁剪「模式」钮;DES-03 §1.5 可点元素完整可见)
        android.widget.HorizontalScrollView topScroll =
                new android.widget.HorizontalScrollView(this);
        topScroll.setHorizontalScrollBarEnabled(false);
        topScroll.addView(top, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(topScroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // ---- 内容区(触摸区/指针视图二选一,按钮区与指针区互斥) ----
        mPadHost = new FrameLayout(this);
        mPadView = new PadAreaView();
        mPadHost.addView(mPadView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        mGazeView = new GazeAreaView(this);
        mPadHost.addView(mGazeView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        // T4 屏上按钮(§4.2):右下确认大圆钮 88dp(ACTION_DOWN 即命中);左下返回钮 48dp
        final Button confirm = new Button(this);
        confirm.setText("确认");
        confirm.setTextSize(18);
        confirm.setTextColor(getColor(R.color.gt_on_accent));
        confirm.setBackgroundResource(R.drawable.btn_round_primary);
        confirm.setOnTouchListener(new View.OnTouchListener() {
            @Override public boolean onTouch(View v, MotionEvent e) {
                if (e.getActionMasked() == MotionEvent.ACTION_DOWN) {
                    GlassService.notifyPhoneConfirm(CtrlPadActivity.this);  // down 即命中(§4.3)
                    mConfirms++;                                           // 面板状态行计数(T4 路径)
                    refreshStatus();
                    buzz();
                    return true;
                }
                return true;   // up 无动作(命中已在 down 完成);按钮消费自身事件=指针区互斥
            }
        });
        FrameLayout.LayoutParams clp = new FrameLayout.LayoutParams(
                (int) (88 * den), (int) (88 * den), Gravity.BOTTOM | Gravity.END);
        clp.rightMargin = (int) (24 * den);
        clp.bottomMargin = (int) (24 * den);
        mPadHost.addView(confirm, clp);
        Button backCorner = new Button(this);
        backCorner.setText("返回");
        backCorner.setTextColor(getColor(R.color.gt_text_primary));
        backCorner.setBackgroundResource(R.drawable.btn_secondary);
        backCorner.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                VirtualPadSource.get().dispatchButton(5, true);
                VirtualPadSource.get().dispatchButton(5, false);
            }
        });
        FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(
                (int) (64 * den), (int) (64 * den), Gravity.BOTTOM | Gravity.START);
        blp.leftMargin = (int) (24 * den);
        blp.bottomMargin = (int) (24 * den);
        mPadHost.addView(backCorner, blp);
        root.addView(mPadHost, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // ---- 状态行(§3.2) ----
        mStatus = new TextView(this);
        mStatus.setTextAppearance(this, android.R.style.TextAppearance_Small);
        mStatus.setTextColor(getColor(R.color.gt_text_tertiary));
        mStatus.setTypeface(android.graphics.Typeface.MONOSPACE);
        mStatus.setPadding(0, (int) (6 * den), 0, 0);
        root.addView(mStatus, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        setContentView(root);

        VirtualPadSource.get().attach(mEcho);          // 手势/状态回显
        VirtualPadSource.setBuzz(new VirtualPadSource.Buzz() {
            @Override public void onConfirmBuzz() { buzz(); }   // 拍板④: 轻点确认轻震(默认开)
        });
        applyMode(mMode);
    }

    /* ---- 模式与动作 ---- */

    /** 面板模式切换(=全局手柄类型切换:落盘+服务绑定,拍板③ 手动切换不做自动跟随) */
    private void applyMode(String t) {
        mMode = t;
        ConfigStore.putCtrlType(this, t);
        GlassService.notifyCtrlType(this);
        boolean t4 = ConfigStore.CTRL_T4.equals(t);
        mPadView.setVisibility(t4 ? View.GONE : View.VISIBLE);
        mGazeView.setVisibility(t4 ? View.VISIBLE : View.GONE);
        mModeBtn.setText(t4 ? "模式:指针" : "模式:触摸");
        if (t4 && mGaze == null) {
            mGaze = new PhoneGazeSource();
            mGaze.start(this, new PhoneGazeSource.Sink() {
                @Override public void onGaze(float[] qDelta, float yawDeg, float pitchDeg) {
                    mGazeView.onGaze(yawDeg, pitchDeg);   // 视图内部 post 到主线程重绘
                }
            });
        } else if (!t4 && mGaze != null) {
            mGaze.stop();
            mGaze = null;
        }
        refreshStatus();
    }

    private void padPage(int dir) {
        GlassService.notifyPadPage(this, dir);
        mPages++;
        refreshStatus();
    }

    /** 状态行刷新(指针内容坐标 · 触点 0..255 · 确认/翻页计数) */
    private void refreshStatus() {
        VirtualPadSource vp = VirtualPadSource.get();
        int px = Math.round(vp.lastX255() / 255f * VirtualPadSource.S);
        int py = Math.round(vp.lastY255() / 255f * VirtualPadSource.S);
        if (ConfigStore.CTRL_T4.equals(mMode)) {
            mStatus.setText(String.format("指针 yaw %+.1f° pitch %+.1f° · 确认 %d 次",
                    mGazeView.mYaw, mGazeView.mPitch, mConfirms));
        } else {
            mStatus.setText(String.format("指针 (%d,%d) · 触点 (%d,%d) · 确认 %d 次 · 翻页 %d",
                    px, py, vp.lastX255(), vp.lastY255(), mConfirms, mPages));
        }
    }

    /** 确认轻震 10ms(拍板④ 默认开,ConfigStore ctrl_pad_haptic) */
    private void buzz() {
        if (!mBuzzOn) return;
        try {
            Vibrator v = (Vibrator) getSystemService(VIBRATOR_SERVICE);
            if (v == null) return;
            v.vibrate(VibrationEffect.createOneShot(10, VibrationEffect.DEFAULT_AMPLITUDE));
        } catch (Throwable ignored) { }
    }

    private Button mkBtn(LinearLayout row, String label, int pad, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextSize(14);
        b.setTextColor(getColor(R.color.gt_text_primary));
        b.setBackgroundResource(R.drawable.btn_secondary);
        b.setIncludeFontPadding(false);
        b.setMinimumHeight((int) (48 * getResources().getDisplayMetrics().density));
        b.setOnClickListener(l);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.rightMargin = (int) (6 * getResources().getDisplayMetrics().density);
        row.addView(b, lp);
        return b;
    }

    private void toast(String s) {
        android.widget.Toast.makeText(this, s, android.widget.Toast.LENGTH_SHORT).show();
    }

    @Override
    protected void onDestroy() {
        VirtualPadSource.get().detach(mEcho);
        VirtualPadSource.setBuzz(null);
        if (mGaze != null) {
            mGaze.stop();
            mGaze = null;
        }
        super.onDestroy();
    }

    /* ---- T3 触摸面板区(自绘;触点绝对映射直喂 VirtualPadSource) ---- */

    private final class PadAreaView extends View {
        private boolean mOn;
        private float mFx = 0.5f, mFy = 0.5f;
        private final java.util.ArrayDeque<float[]> mTrail = new java.util.ArrayDeque<float[]>();
        private final android.graphics.Paint mBorder = new android.graphics.Paint(
                android.graphics.Paint.ANTI_ALIAS_FLAG);
        private final android.graphics.Paint mDot = new android.graphics.Paint(
                android.graphics.Paint.ANTI_ALIAS_FLAG);
        private final android.graphics.Paint mLine = new android.graphics.Paint(
                android.graphics.Paint.ANTI_ALIAS_FLAG);

        PadAreaView() {
            super(CtrlPadActivity.this);
            mBorder.setStyle(android.graphics.Paint.Style.STROKE);
            mBorder.setStrokeWidth(getResources().getDisplayMetrics().density);
            mBorder.setColor(0xFF48484A);                       // gt_divider 系
            mDot.setColor(getColor(R.color.gt_accent));
            mLine.setColor(0x40FFFFFF);
            mLine.setStrokeWidth(2f);
        }

        @Override protected void onDraw(android.graphics.Canvas c) {
            c.drawColor(0xFF101014);
            float in = 12 * getResources().getDisplayMetrics().density;
            c.drawRoundRect(in, in, getWidth() - in, getHeight() - in, 24, 24, mBorder);
            float cx = getWidth() / 2f, cy = getHeight() / 2f;
            c.drawLine(cx - 40, cy, cx + 40, cy, mLine);        // 中心十字淡标
            c.drawLine(cx, cy - 40, cx, cy + 40, mLine);
            synchronized (mTrail) {
                for (float[] p : mTrail) {
                    c.drawCircle(in + p[0] * (getWidth() - 2 * in),
                            in + p[1] * (getHeight() - 2 * in), 6, mDot);
                }
            }
            if (mOn) {
                c.drawCircle(in + mFx * (getWidth() - 2 * in),
                        in + mFy * (getHeight() - 2 * in), 14, mDot);   // 当前触点回显
            }
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            float in = 12 * getResources().getDisplayMetrics().density;
            float w = Math.max(1f, getWidth() - 2 * in), h = Math.max(1f, getHeight() - 2 * in);
            float fx = (e.getX() - in) / w, fy = (e.getY() - in) / h;
            int act = e.getActionMasked();
            if (act == MotionEvent.ACTION_DOWN || act == MotionEvent.ACTION_MOVE) {
                mOn = true;
                mFx = fx;
                mFy = fy;
                synchronized (mTrail) {
                    mTrail.addLast(new float[]{fx, fy});
                    while (mTrail.size() > 24) mTrail.pollFirst();
                }
                VirtualPadSource.get().dispatchTouch(fx, fy, true);
            } else if (act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_CANCEL) {
                mOn = false;
                VirtualPadSource.get().dispatchTouch(fx, fy, false);   // 抬手=轻点/快滑判定收尾
                synchronized (mTrail) { mTrail.clear(); }
            }
            refreshStatus();
            invalidate();
            return true;
        }
    }

    /* ---- T4 指针回显视图(纯回显不接收点击;中心淡十字+指向随动) ---- */

    private final class GazeAreaView extends View {
        private float mYaw, mPitch;
        private final android.graphics.Paint mCross = new android.graphics.Paint(
                android.graphics.Paint.ANTI_ALIAS_FLAG);
        private final android.graphics.Paint mFaint = new android.graphics.Paint(
                android.graphics.Paint.ANTI_ALIAS_FLAG);
        private final android.graphics.Paint mTxt = new android.graphics.Paint(
                android.graphics.Paint.ANTI_ALIAS_FLAG);

        GazeAreaView(android.content.Context c) {
            super(c);
            mCross.setColor(getColor(R.color.gt_accent));
            mCross.setStrokeWidth(6f);
            mFaint.setColor(0x30FFFFFF);
            mFaint.setStrokeWidth(2f);
            mTxt.setColor(0xFF8E8E93);
            mTxt.setTextSize(15 * getResources().getDisplayMetrics().density);
        }

        /** 传感器线程回调 → 主线程重绘(脱敏:仅角度数值) */
        void onGaze(final float yawDeg, final float pitchDeg) {
            post(new Runnable() {
                @Override public void run() {
                    mYaw = yawDeg;
                    mPitch = pitchDeg;
                    invalidate();
                    refreshStatus();
                }
            });
        }

        @Override protected void onDraw(android.graphics.Canvas c) {
            c.drawColor(0xFF0A0A0C);
            float cx = getWidth() / 2f, cy = getHeight() / 2f;
            c.drawLine(cx - 60, cy, cx + 60, cy, mFaint);       // 中央淡十字
            c.drawLine(cx, cy - 60, cx, cy + 60, mFaint);
            float sens = ConfigStore.GAZE_SENS_FACTORS[ConfigStore.getGazeSensIdx(this.getContext())];
            float px = cx + clamp(mYaw * GAZE_PX_PER_DEG * sens, -getWidth() / 2f + 40,
                    getWidth() / 2f - 40);
            float py = cy - clamp(mPitch * GAZE_PX_PER_DEG * sens, -getHeight() / 2f + 40,
                    getHeight() / 2f - 40);
            c.drawLine(px - 34, py, px + 34, py, mCross);       // 指向随动十字
            c.drawLine(px, py - 34, px, py + 34, mCross);
            c.drawText("举手机指向目标 · 按右下「确认」钮", cx,
                    28 * getResources().getDisplayMetrics().density, mTxt);
        }

        private float clamp(float v, float lo, float hi) {
            return v < lo ? lo : (v > hi ? hi : v);
        }
    }
}
