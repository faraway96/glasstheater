package com.vrglass.glasstheater;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.display.DisplayManager;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Display;
import android.view.KeyEvent;
import android.view.Surface;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.ImageButton;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.IOException;

public class GlassPlayActivity extends Activity {
    private String[] mPaths, mTitles;
    private int mIndex;
    private int mGlassDisplayId = -1;

    private GlassPresentation mPres;
    private MediaPlayer mPlayer;
    private MediaSession mSession;
    private AudioManager mAudio;
    private DisplayManager mDm;
    private final Handler mHandler = new Handler(Looper.getMainLooper());

    private SeekBar mSeek;
    private TextView mTitle, mCur, mDur, mInfo;
    /** DEV-POLISH(任务3c): 播放主钮改 56dp 圆形 ImageButton(btn_round_primary),图标二态切换 */
    private ImageButton mToggle;

    private boolean mPrepared;
    private boolean mWantPlaying;   // surface 断开前的播放意图
    private int mVideoW, mVideoH;
    private AudioDeviceInfo mGlassAudio;
    private boolean mFinished;

    /* ---- V3: VR 手柄(3DoF)---- */
    private TextView mVrCtrl;
    private boolean mPanelOn = true;

    /** 手柄回调(VrController 已保证主线程);按键取按下沿 */
    private final VrController.Listener mVrListener = new VrController.Listener() {
        @Override public void onButton(int bit, boolean down) {
            if (!down) return;
            switch (bit) {
                case 4: toggle(); break;                   // Home=播放/暂停
                case 3: mAudio.adjustStreamVolume(AudioManager.STREAM_MUSIC,
                        AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI); break;
                case 2: mAudio.adjustStreamVolume(AudioManager.STREAM_MUSIC,
                        AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI); break;
                case 5: finish(); break;                   // 返回=退出播放
                case 0: togglePanel(); break;              // 触摸板=面板显隐
            }
        }
        @Override public void onPose(float[] quat) { }     // 播放页暂不消费手柄姿态
        @Override public void onTouch(int x, int y, boolean c) { }
        @Override public void onState(String s) {
            boolean c = VrController.isConnected();
            mVrCtrl.setText(c ? "手柄 · " + s : "手柄未连接");   // DEV-UIR(§5.1)
            mVrCtrl.setTextColor(c ? 0xFF30D158 : 0xFF8E8E93);   // gt_success / gt_text_tertiary
        }
    };

    /* ---- V2: 3DoF 头动巨幕(ARCH-1④: IMU 实例唯一归 GlassService,本页只注册位姿出口
     *  +经 cmd imuon/imuoff 启停;USB 授权统一走 GlassUsbGranter.ensure 单一入口) ---- */
    private static final String ACT_USB_PERM = "com.vrglass.glasstheater.USB_PERM";
    private boolean m3dofOn;
    private boolean mSbs3dOn;
    private Button mBtn3dof;

    /** 位姿出口(注册进 GlassService 共享 IMU 路由;3DoF 开启才投本页呈现) */
    private final ImuReader.PoseSink mTheaterPoseSink = new ImuReader.PoseSink() {
        @Override public void onPose(float x, float y, float z, float w) {
            if (m3dofOn && mPres != null) mPres.setPose(x, y, z, w);
        }
    };

    /** ARCH-1④: USB 授权宿主(流程在 GlassUsbGranter;本页差异=toast 文案与失败回摆) */
    private final GlassUsbGranter.Host mUsbGrantHost = new GlassUsbGranter.Host() {
        @Override public void onSilentGranted() {
            toast("已免弹窗授权");   // B3 收敛: Shizuku 就绪时不再多弹一次系统窗
        }
        @Override public boolean onDialogNeeded(UsbManager um, UsbDevice d, PendingIntent pi) {
            try {
                um.requestPermission(d, pi);
                toast("请允许访问 USB 设备");
                return true;
            } catch (Exception e) {
                toast("权限请求失败: " + e);
                revert3dof();
                return true;
            }
        }
        @Override public void onDialogSendFailed(Throwable t) { }
    };

    private void revert3dof() {
        m3dofOn = false;
        mBtn3dof.setText("3DoF · 关");
        if (mPres != null) mPres.set3dof(false);
    }

    private final Runnable mPoll = new Runnable() {
        @Override public void run() {
            if (mPlayer != null && mPrepared) {
                try {
                    int pos = mPlayer.getCurrentPosition();
                    int d = mPlayer.getDuration();
                    if (d > 0) mSeek.setMax(d);
                    if (!mSeekDragging) mSeek.setProgress(pos);
                    mCur.setText(fmt(pos));
                    mDur.setText(fmt(d));
                } catch (IllegalStateException ignored) { }
            }
            mHandler.postDelayed(this, 500);
            ImuReader timu = GlassService.theaterImu();   // ARCH-1④: 共享实例只读访问
            if (timu != null) {
                ImuReader.Stats s = timu.stats();
                float[] eu = new float[3];
                timu.getEulerDeg(eu);
                mInfo.setText(String.format(
                        "IMU %s | %dHz f=%d e=%d | yaw%.0f° pitch%.0f° roll%.0f°",
                        s.running ? s.ifaceDesc : s.phase,
                        s.hz, s.frames, s.errs, eu[0], eu[1], eu[2]));
            }
        }
    };
    private boolean mSeekDragging;

    /** USB 权限弹窗结果 → 开 IMU */
    private final BroadcastReceiver mUsbPerm = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            UsbDevice d = (UsbDevice) i.getParcelableExtra(UsbManager.EXTRA_DEVICE);
            boolean ok = i.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false);
            if (ok && d != null && m3dofOn) startImu();
            else if (!ok) toast("USB 权限被拒,3DoF 不可用");
        }
    };

    private final BroadcastReceiver mUsbDetach = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            UsbDevice d = (UsbDevice) i.getParcelableExtra(UsbManager.EXTRA_DEVICE);
            if (d != null && d.getVendorId() == 0x12d1) {
                toast("眼镜已断开,退出播放");
                finish();
            }
        }
    };

    private final DisplayManager.DisplayListener mDispListener =
            new DisplayManager.DisplayListener() {
        @Override public void onDisplayAdded(int id) {
            if (mGlassDisplayId < 0 && findGlassDisplay() != null) {
                attachPresentation();
            }
        }
        @Override public void onDisplayRemoved(int id) {
            if (id == mGlassDisplayId) {
                toast("眼镜屏已移除");
                finish();
            }
        }
        @Override public void onDisplayChanged(int id) { }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        mPaths = getIntent().getStringArrayExtra("paths");
        mTitles = getIntent().getStringArrayExtra("titles");
        mIndex = getIntent().getIntExtra("index", 0);
        if (mPaths == null || mPaths.length == 0) { finish(); return; }

        GlassService.notifyTheater(this, true);   // ARCH-1②: 接管置位走 cmd(不再 import 静态字段)
        setContentView(R.layout.activity_glass_play);
        Window w = getWindow();
        w.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        mAudio = (AudioManager) getSystemService(AUDIO_SERVICE);
        mDm = (DisplayManager) getSystemService(DISPLAY_SERVICE);
        mSeek = (SeekBar) findViewById(R.id.seek);
        mTitle = (TextView) findViewById(R.id.title);
        mCur = (TextView) findViewById(R.id.cur);
        mDur = (TextView) findViewById(R.id.dur);
        mInfo = (TextView) findViewById(R.id.info);
        mToggle = (ImageButton) findViewById(R.id.toggle);   // DEV-POLISH(任务3c): 圆形主钮
        mVrCtrl = (TextView) findViewById(R.id.vrctrl);

        mTitle.setText(currentTitle());
        mTitle.setSelected(true);

        findViewById(R.id.exit).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { finish(); }
        });
        findViewById(R.id.prev).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { prev(); }
        });
        findViewById(R.id.next).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { next(); }
        });
        mToggle.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { toggle(); }
        });
        ((Button) findViewById(R.id.rotate)).setText("显示 · SBS-A");
        findViewById(R.id.rotate).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (mPres != null) {
                    int m = (mPres.getSbsMode() + 1) % 3;
                    mPres.setSbsMode(m);
                    ((Button) findViewById(R.id.rotate)).setText(
                            "显示 · " + new String[]{"平铺", "SBS-A", "SBS-B"}[m]);
                }
            }
        });
        findViewById(R.id.stretch).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (mPres != null) {
                    boolean s = !mPres.isStretch();
                    mPres.setStretch(s);
                    ((Button) findViewById(R.id.stretch)).setText(s ? "充满" : "适应");
                }
            }
        });
        mBtn3dof = (Button) findViewById(R.id.btn3dof);
        mBtn3dof.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { toggle3dof(); }
        });
        final Button btn3d = (Button) findViewById(R.id.btn3d);
        btn3d.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                mSbs3dOn = !mSbs3dOn;
                btn3d.setText(mSbs3dOn ? "3D · SBS" : "3D · 关");   // DEV-UIR(§5.1)
                if (mPres != null) mPres.setSbs3d(mSbs3dOn);
                toast(mSbs3dOn ? "SBS 左右 3D:请播左右格式的 3D 片源"
                               : "3D 关闭:双眼同画面");
            }
        });
        findViewById(R.id.btncenter).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                ImuReader im = GlassService.theaterImu();   // ARCH-1④: 共享实例只读访问
                if (im != null) { im.recenter(); toast("已回正"); }
                else toast("先开 3DoF");
            }
        });
        mSeek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar sb, int p, boolean fromUser) { }
            @Override public void onStartTrackingTouch(SeekBar sb) { mSeekDragging = true; }
            @Override public void onStopTrackingTouch(SeekBar sb) {
                mSeekDragging = false;
                if (mPlayer != null && mPrepared) mPlayer.seekTo(sb.getProgress());
            }
        });

        registerReceiver(mUsbDetach, new IntentFilter(UsbManager.ACTION_USB_DEVICE_DETACHED));
        registerReceiver(mUsbPerm, new IntentFilter(ACT_USB_PERM));
        GlassDisplay.addListener(this, mDispListener);   // ARCH-1①: 单点注册(主线程投递语义同原 null handler)

        VrController.start(this, mVrListener);  // V3: 手柄扫描+自动连接(已连则只换 Listener)

        initSession();

        Display glass = findGlassDisplay();
        if (glass == null) {
            // FIX-01①(c): DES-02 §4「需眼镜」提示——无眼镜点播=优雅失败:toast+横幅,停留本页不崩
            mInfo.setText("需眼镜:播放画面在眼镜巨幕,插入后自动接管");
            toast("需眼镜:插入眼镜后再点播(画面上眼镜巨幕,手机屏仅控制)");
        } else {
            attachPresentation();
        }
        openCurrent();
        mHandler.post(mPoll);
    }

    private String currentTitle() {
        if (mTitles != null && mIndex < mTitles.length) return mTitles[mIndex];
        return "视频 " + (mIndex + 1);
    }

    /** ARCH-1①: 识别规则唯一权威实现收进 GlassDisplay(本文件原第三份副本已删) */
    private Display findGlassDisplay() {
        return GlassDisplay.find(mDm);
    }

    private void attachPresentation() {
        Display glass = findGlassDisplay();
        if (glass == null) return;
        mGlassDisplayId = glass.getDisplayId();
        if (mPres != null) {
            try { mPres.dismiss(); } catch (Exception ignored) { }
        }
        mPres = new GlassPresentation(this, glass, new GlassPresentation.SurfaceCb() {
            @Override public void onGlassSurface(Surface s) {
                if (mPlayer != null) mPlayer.setSurface(s);
                if (s != null && mWantPlaying && mPrepared) {
                    mPlayer.start();
                    updatePlaybackState(true);
                }
            }
        });
        mPres.setOnDismissListener(new android.content.DialogInterface.OnDismissListener() {
            @Override public void onDismiss(android.content.DialogInterface dlg) {
                if (!mFinished && mGlassDisplayId >= 0 && findGlassDisplay() == null) {
                    finish();
                }
            }
        });
        if (mVideoW > 0) mPres.setVideoSize(mVideoW, mVideoH);
        if (m3dofOn) mPres.set3dof(true);
        try {
            mPres.show();
            mInfo.setText("眼镜屏 [" + mGlassDisplayId + "] 已接管");
        } catch (Exception e) {
            mInfo.setText("Presentation 启动失败: " + e);
        }
    }

    private void initSession() {
        mSession = new MediaSession(this, "GlassTheater");
        mSession.setCallback(new MediaSession.Callback() {
            @Override public boolean onMediaButtonEvent(Intent i) {
                KeyEvent ke = (KeyEvent) i.getParcelableExtra(Intent.EXTRA_KEY_EVENT);
                if (ke != null && ke.getAction() == KeyEvent.ACTION_DOWN) {
                    onMediaKey(ke.getKeyCode());
                }
                return true;
            }
        });
        mSession.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS
                | MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS);
        mSession.setActive(true);
        updatePlaybackState(false);
    }

    private void onMediaKey(int kc) {
        switch (kc) {
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
                toggle(); break;
            case KeyEvent.KEYCODE_MEDIA_PLAY:
                if (!isPlaying()) toggle(); break;
            case KeyEvent.KEYCODE_MEDIA_PAUSE:
                if (isPlaying()) toggle(); break;
            case KeyEvent.KEYCODE_MEDIA_NEXT:
            case KeyEvent.KEYCODE_MEDIA_FAST_FORWARD:
                next(); break;
            case KeyEvent.KEYCODE_MEDIA_PREVIOUS:
            case KeyEvent.KEYCODE_MEDIA_REWIND:
                prev(); break;
        }
    }

    private void updatePlaybackState(boolean playing) {
        if (mSession == null) return;
        PlaybackState.Builder b = new PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE
                        | PlaybackState.ACTION_PLAY_PAUSE | PlaybackState.ACTION_SKIP_TO_NEXT
                        | PlaybackState.ACTION_SKIP_TO_PREVIOUS
                        | PlaybackState.ACTION_FAST_FORWARD | PlaybackState.ACTION_REWIND);
        b.setState(playing ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED,
                mPlayer != null && mPrepared ? mPlayer.getCurrentPosition() : 0, 1f);
        mSession.setPlaybackState(b.build());
    }

    private void openCurrent() {
        releasePlayer();
        mPrepared = false;
        mWantPlaying = true;
        // FIX-01①(a): 全路径状态防御——空表/越界直接软失败,不进状态机
        if (mPaths == null || mIndex < 0 || mIndex >= mPaths.length) {
            softFail("片源列表无效");
            return;
        }
        MediaPlayer p = new MediaPlayer();
        try {
            p.setAudioStreamType(AudioManager.STREAM_MUSIC);
            p.setDataSource(mPaths[mIndex]);
        } catch (Exception e) {
            // FIX-01①(a): setDataSource 失败(文件不存在/不可读/非法路径)→ 释放实例,软失败停本页
            try { p.release(); } catch (Throwable ignored) { }
            mPlayer = null;
            softFail("setDataSource: " + e);
            return;
        }
        mPlayer = p;
        mPlayer.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
            @Override public void onPrepared(MediaPlayer mp) {
                mPrepared = true;
                mVideoW = mp.getVideoWidth();
                mVideoH = mp.getVideoHeight();
                if (mPres != null) mPres.setVideoSize(mVideoW, mVideoH);
                pickAudioOutput();
                if (mWantPlaying) {
                    mp.start();
                    updatePlaybackState(true);
                }
                setToggleIcon(true);   // DEV-POLISH(任务3c): 圆形主钮图标二态(原 setText「暂停」)
                int d = mp.getDuration();
                mSeek.setMax(d);
                mDur.setText(fmt(d));
            }
        });
        mPlayer.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
            @Override public void onCompletion(MediaPlayer mp) { next(); }
        });
        mPlayer.setOnErrorListener(new MediaPlayer.OnErrorListener() {
            @Override public boolean onError(MediaPlayer mp, int what, int extra) {
                // FIX-01①: 异步媒体错误同样软失败——toast+停留本页(可上一/下一重试),不闪退
                softFail("播放错误 " + what + "/" + extra);
                return true;
            }
        });
        mPlayer.setScreenOnWhilePlaying(true);
        if (mPres != null) {
            try {
                // GL 未就绪时 getSurface()=null → setSurface(null) 合法(清面),待 onGlassSurface 补挂
                mPlayer.setSurface(mPres.getSurface());
            } catch (Throwable t) {
                android.util.Log.w("GlassPlay", "setSurface 失败(等 onGlassSurface 补挂): " + t);
            }
        }
        try {
            mPlayer.prepareAsync();
        } catch (IllegalStateException e) {
            // FIX-01①(b): dropbox 23:32/00:04 两次实证崩溃点(原 :392 行)。根因:原生层
            // setDataSource 静默失败(mPlayer 未达 Initialized)时 prepareAsync 抛
            // IllegalStateException——兜底为 toast「播放失败」,停在本页不崩
            softFail("prepareAsync: " + e);
        } catch (Throwable t) {
            softFail("prepareAsync: " + t);
        }
    }

    /** 优先把音频路由到眼镜 USB 扬声器 */
    private void pickAudioOutput() {
        mGlassAudio = null;
        AudioDeviceInfo usb = null;
        try {
            for (AudioDeviceInfo d : mAudio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
                String n = d.getProductName() == null ? ""
                        : d.getProductName().toString().toUpperCase();
                if (n.contains("GLASS") || n.contains("HUAWEI")) { mGlassAudio = d; break; }
                if (usb == null && (d.getType() == AudioDeviceInfo.TYPE_USB_DEVICE
                        || d.getType() == AudioDeviceInfo.TYPE_USB_HEADSET
                        || d.getType() == AudioDeviceInfo.TYPE_USB_ACCESSORY)) {
                    usb = d;
                }
            }
        } catch (Exception ignored) { }
        if (mGlassAudio == null) mGlassAudio = usb;
        if (mPlayer != null && mGlassAudio != null) {
            boolean ok = mPlayer.setPreferredDevice(mGlassAudio);
            mInfo.setText("音频→" + mGlassAudio.getProductName()
                    + (ok ? " ✓" : " ✗ (系统默认)"));
        } else {
            mInfo.setText("音频→系统默认 (未找到眼镜USB音频)");
        }
    }

    private boolean isPlaying() {
        try { return mPlayer != null && mPrepared && mPlayer.isPlaying(); }
        catch (IllegalStateException e) { return false; }
    }

    /** DEV-POLISH(任务3c, DES-03 §4.8 P1): 圆形主钮图标二态(播放中=ic_pause/暂停态=ic_play) */
    private void setToggleIcon(boolean playing) {
        mToggle.setImageResource(playing ? R.drawable.ic_pause : R.drawable.ic_play);
        mToggle.setContentDescription(playing ? "暂停" : "播放");
    }

    private void toggle() {
        if (mPlayer == null || !mPrepared) return;
        try {
            if (mPlayer.isPlaying()) {
                mPlayer.pause();
                mWantPlaying = false;
                setToggleIcon(false);   // DEV-POLISH(任务3c): 原 setText「播放」
                updatePlaybackState(false);
            } else {
                mPlayer.start();
                mWantPlaying = true;
                setToggleIcon(true);   // DEV-POLISH(任务3c): 原 setText「暂停」
                updatePlaybackState(true);
            }
        } catch (IllegalStateException ignored) { }
    }

    private void next() {
        if (mIndex < mPaths.length - 1) { mIndex++; openCurrent(); mTitle.setText(currentTitle()); }
        // FIX-01①(a): 软失败后 mPlayer 可能为 null/未就绪——重播需守卫,防 NPE
        else if (mPaths.length == 1 && mPlayer != null && mPrepared) {
            try { mPlayer.seekTo(0); mPlayer.start(); } catch (IllegalStateException ignored) { }
        }
    }

    private void prev() {
        if (mPlayer != null && mPrepared && mPlayer.getCurrentPosition() > 3000) {
            mPlayer.seekTo(0);
        } else if (mIndex > 0) { mIndex--; openCurrent(); mTitle.setText(currentTitle()); }
        else if (mPlayer != null && mPrepared) mPlayer.seekTo(0);
    }

    /* ---- V2: 3DoF 开关与共享 IMU 生命周期(ARCH-1④) ---- */
    private void toggle3dof() {
        m3dofOn = !m3dofOn;
        mBtn3dof.setText(m3dofOn ? "3DoF · 开" : "3DoF · 关");   // DEV-UIR(§5.1)
        if (mPres != null) mPres.set3dof(m3dofOn);
        if (!m3dofOn) { stopImu(); return; }
        int r = GlassUsbGranter.ensure(this, buildUsbPermPi(), mUsbGrantHost);
        if (r == GlassUsbGranter.NO_DEVICE) {
            toast("未找到眼镜 IMU(12d1:107E),插好眼镜再试");
            revert3dof();
            return;
        }
        if (GlassUsbGranter.isGranted(this)) {
            startImu();
        }
        // 未授权: 弹窗在途,等 mUsbPerm 接收器回调(原路径同形态)
    }

    /** 弹窗回调 PendingIntent(action/接收器=本页注册的 ACT_USB_PERM,原样保留) */
    private PendingIntent buildUsbPermPi() {
        return PendingIntent.getBroadcast(this, 0,
                new Intent(ACT_USB_PERM).setPackage(getPackageName()),
                PendingIntent.FLAG_MUTABLE);
    }

    /** 3DoF 数据链: 注册位姿出口+经 cmd 请求服务端共享 IMU(授权已由 toggle3dof/接收器确保) */
    private void startImu() {
        GlassService.setTheaterPoseSink(mTheaterPoseSink);
        GlassService.setTheaterImuListener(new ImuReader.Listener() {
            @Override public void onImuEvent(String what) { toast("IMU: " + what); }
        }, new Handler(Looper.getMainLooper()));
        GlassService.notifyTheaterImu(this, true);
    }

    private void stopImu() {
        GlassService.setTheaterPoseSink(null);
        GlassService.setTheaterImuListener(null, null);
        GlassService.notifyTheaterImu(this, false);
    }

    /* ---- V3: 手柄——触摸板切换手机端控制面板 ---- */
    private void togglePanel() {
        mPanelOn = !mPanelOn;
        View p = findViewById(R.id.panel);
        if (p != null) p.setVisibility(mPanelOn ? View.VISIBLE : View.GONE);
        toast(mPanelOn ? "控制面板:显示" : "控制面板:隐藏(触摸板恢复)");
    }

    /** FIX-01①: 软失败——toast「播放失败:原因」+状态行,停在本页不崩不 finish
     *  (原 fail() 直接 finish: 点播首帧即失败时表现为页面闪退;修复项要求停留本页) */
    private void softFail(String msg) {
        try {
            toast("播放失败: " + msg);
            mInfo.setText("播放失败: " + msg);
            releasePlayer();
            mPrepared = false;
            updatePlaybackState(false);
        } catch (Throwable ignored) { }
    }

    private static String fmt(int ms) {
        if (ms < 0) ms = 0;
        return String.format("%d:%02d", ms / 60000, (ms / 1000) % 60);
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    private void releasePlayer() {
        if (mPlayer != null) {
            try {
                mPlayer.stop();
            } catch (Throwable ignored) { }
            try {
                mPlayer.release();
            } catch (Throwable ignored) { }
            mPlayer = null;
        }
    }

    /** DEV-V1UX(P1-10): 离开播放页(退出/切后台)记录断点,影院 tab「继续观看」置顶;失败静默 */
    @Override
    protected void onStop() {
        super.onStop();
        try {
            if (mPaths != null && mIndex >= 0 && mIndex < mPaths.length) {
                long pos = 0, dur = 0;
                if (mPlayer != null && mPrepared) {
                    try {
                        pos = mPlayer.getCurrentPosition();
                        dur = mPlayer.getDuration();
                    } catch (Throwable ignored) { }
                }
                PlayHistory.record(this, mPaths[mIndex], currentTitle(), pos, dur);
            }
        } catch (Throwable ignored) { }
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        // MediaSession 未就绪时的兜底
        switch (keyCode) {
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
            case KeyEvent.KEYCODE_MEDIA_PLAY:
            case KeyEvent.KEYCODE_MEDIA_PAUSE:
            case KeyEvent.KEYCODE_MEDIA_NEXT:
            case KeyEvent.KEYCODE_MEDIA_PREVIOUS:
            case KeyEvent.KEYCODE_MEDIA_FAST_FORWARD:
            case KeyEvent.KEYCODE_MEDIA_REWIND:
                onMediaKey(keyCode);
                return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        GlassService.notifyTheater(this, false);   // ARCH-1②: 接管解除走 cmd
        mFinished = true;
        stopImu();
        // ARCH-1:5(B6, VER-02 §2.6 C4): stop() 会杀掉其他页(addListener)共享的 BLE 连接,
        // 改为只注销本页监听——连接归 GlassService mVrOwned 所有权语义管(批次内唯一
        // 有意行为变化: 播放退出后手柄连接/测试页不再被误杀)
        VrController.removeListener(mVrListener);
        mHandler.removeCallbacks(mPoll);
        unregisterReceiver(mUsbDetach);
        unregisterReceiver(mUsbPerm);
        GlassDisplay.removeListener(mDispListener);   // ARCH-1①: 单点注销
        releasePlayer();
        if (mPres != null) {
            try { mPres.dismiss(); } catch (Exception ignored) { }
            mPres = null;
        }
        if (mSession != null) {
            mSession.setActive(false);
            mSession.release();
            mSession = null;
        }
    }
}
