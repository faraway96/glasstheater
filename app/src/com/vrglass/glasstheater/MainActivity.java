package com.vrglass.glasstheater;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.hardware.display.DisplayManager;
import android.os.Bundle;
import android.provider.MediaStore;
import android.view.Display;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;

public class MainActivity extends Activity {
    private static final int REQ_MEDIA = 1;

    private DisplayManager mDm;
    private TextView mStatus;
    private EditText mUrl;
    private ListView mList;
    private final ArrayList<String> mPaths = new ArrayList<>();
    private final ArrayList<String> mNames = new ArrayList<>();
    private final ArrayList<Integer> mDurs = new ArrayList<>();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        mDm = (DisplayManager) getSystemService(DISPLAY_SERVICE);
        GlassService.start(this);
        mStatus = (TextView) findViewById(R.id.status);
        mUrl = (EditText) findViewById(R.id.url);
        mList = (ListView) findViewById(R.id.list);

        ArrayAdapter<String> ad = new ArrayAdapter<String>(
                this, android.R.layout.simple_list_item_2, android.R.id.text1) {
            @Override
            public View getView(int pos, View cv, ViewGroup parent) {
                View v = super.getView(pos, cv, parent);
                TextView t1 = (TextView) v.findViewById(android.R.id.text1);
                TextView t2 = (TextView) v.findViewById(android.R.id.text2);
                t1.setText(mNames.get(pos));
                int d = mDurs.get(pos);
                t2.setText(d > 0
                        ? String.format("%d:%02d  ·  %s", d / 60000, (d / 1000) % 60, mPaths.get(pos))
                        : mPaths.get(pos));
                return v;
            }
        };
        mList.setAdapter(ad);
        mList.setOnItemClickListener(new android.widget.AdapterView.OnItemClickListener() {
            @Override
            public void onItemClick(android.widget.AdapterView<?> p, View v, int pos, long id) {
                playRange(pos, pos);
            }
        });

        findViewById(R.id.refresh).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { loadVideos(); }
        });
        findViewById(R.id.ble_scan).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                startActivity(new Intent(MainActivity.this, BleScanActivity.class));
            }
        });
        findViewById(R.id.vrctrl).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { toggleVrCtrl(); }
        });
        findViewById(R.id.ctltest).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                startActivity(new Intent(MainActivity.this, ControllerTestActivity.class));
            }
        });
        findViewById(R.id.mirror).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                startActivity(new Intent(MainActivity.this, MirrorActivity.class));
            }
        });
        findViewById(R.id.testcard).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                startActivity(new Intent(MainActivity.this, TestCardActivity.class));
            }
        });
        findViewById(R.id.imutest).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                startActivity(new Intent(MainActivity.this, ImuTestActivity.class));
            }
        });
        findViewById(R.id.desk).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                startActivity(new Intent(MainActivity.this, DeskActivity.class));
            }
        });
        findViewById(R.id.desk3d).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                GlassService.enable3dDesk(MainActivity.this);
                Toast.makeText(MainActivity.this,
                        "3D desk starting (glasses required)", Toast.LENGTH_SHORT).show();
            }
        });
        findViewById(R.id.perm).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                startActivity(new Intent(MainActivity.this, PermActivity.class));
            }
        });
        findViewById(R.id.play_url).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                String u = mUrl.getText().toString().trim();
                if (u.length() == 0) {
                    Toast.makeText(MainActivity.this, "先输入 URL 或路径", Toast.LENGTH_SHORT).show();
                    return;
                }
                mPaths.clear(); mNames.clear(); mDurs.clear();
                mPaths.add(u); mNames.add(u); mDurs.add(0);
                launch(new int[]{0});
            }
        });

        if (checkSelfPermission(Manifest.permission.READ_MEDIA_VIDEO)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.READ_MEDIA_VIDEO}, REQ_MEDIA);
        }
        mDm.registerDisplayListener(new DisplayManager.DisplayListener() {
            @Override public void onDisplayAdded(int id) { updateStatus(); }
            @Override public void onDisplayRemoved(int id) { updateStatus(); }
            @Override public void onDisplayChanged(int id) { updateStatus(); }
        }, null);
    }

    /** V3: 手柄连接开关(扫描+自动连接,状态走 toast) */
    private boolean mVrOn;
    private void toggleVrCtrl() {
        if (checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN)
                != PackageManager.PERMISSION_GRANTED
                || checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.BLUETOOTH_SCAN,
                    Manifest.permission.BLUETOOTH_CONNECT}, 2);
        }
        mVrOn = !mVrOn;
        Button b = (Button) findViewById(R.id.vrctrl);
        if (mVrOn) {
            VrController.start(this, new VrController.Listener() {
                @Override public void onButton(int bit, boolean down) { }
                @Override public void onPose(float[] quat) { }
                @Override public void onState(String s) {
                    Toast.makeText(MainActivity.this, "手柄: " + s, Toast.LENGTH_SHORT).show();
                }
                @Override public void onTouch(int x, int y, boolean c) { }
            });
            b.setText("🎮 手柄断开");
        } else {
            VrController.stop();
            b.setText("🎮 手柄连接(3DoF 按键+姿态)");
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        loadVideos();
        updateStatus();
    }

    private void loadVideos() {
        if (checkSelfPermission(Manifest.permission.READ_MEDIA_VIDEO)
                != PackageManager.PERMISSION_GRANTED) return;
        mPaths.clear(); mNames.clear(); mDurs.clear();
        Cursor c = null;
        try {
            c = getContentResolver().query(
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                    new String[]{
                            MediaStore.Video.Media._ID,
                            MediaStore.Video.Media.DISPLAY_NAME,
                            MediaStore.Video.Media.DATA,
                            MediaStore.Video.Media.DURATION},
                    null, null,
                    MediaStore.Video.Media.DATE_ADDED + " DESC");
            while (c != null && c.moveToNext()) {
                mNames.add(c.getString(1));
                mPaths.add(c.getString(2));
                mDurs.add((int) c.getLong(3));
            }
        } catch (Exception e) {
            Toast.makeText(this, "媒体库读取失败: " + e, Toast.LENGTH_LONG).show();
        } finally {
            if (c != null) c.close();
        }
        ((ArrayAdapter) mList.getAdapter()).notifyDataSetChanged();
    }

    /** 播放区间 [from..to](长按后续接) */
    private void playRange(int from, int to) {
        launch(new int[]{from});
    }

    /** 桌面「巨幕」Dock 复用:最近一次手机端选中的播放清单(P2 接入点) */
    public static volatile String[] sLastPaths, sLastTitles;

    /* ---- C2: 手机源输入件(docs/00 §2: 音量键=确认, 触屏双指=回正记参考) ---- */

    @Override
    public boolean dispatchKeyEvent(android.view.KeyEvent e) {
        // POINTER_SRC=2 时音量键作为「确认」消费(前台拦截;后台手机在口袋时此路不通,
        // 触屏轻点是兜底确认 —— docs/00 §2 双确认通道)
        if (VrController.POINTER_SRC == 2 && e.getAction() == android.view.KeyEvent.ACTION_DOWN
                && (e.getKeyCode() == android.view.KeyEvent.KEYCODE_VOLUME_DOWN
                || e.getKeyCode() == android.view.KeyEvent.KEYCODE_VOLUME_UP)) {
            GlassService.notifyPhoneConfirm(this);
            return true;   // 消费, 不动音量
        }
        return super.dispatchKeyEvent(e);
    }

    @Override
    public boolean dispatchTouchEvent(android.view.MotionEvent e) {
        // 双指同时按下 = 手机源回正记参考
        if (e.getActionMasked() == android.view.MotionEvent.ACTION_POINTER_DOWN
                && e.getPointerCount() >= 2
                && VrController.POINTER_SRC == 2) {
            GlassService.notifyPhoneRecenter(this);
        }
        return super.dispatchTouchEvent(e);
    }

    private void launch(int[] idx) {
        ArrayList<String> p = new ArrayList<>(), n = new ArrayList<>();
        ArrayList<Integer> d = new ArrayList<>();
        for (int i : idx) {
            if (i >= 0 && i < mPaths.size()) { p.add(mPaths.get(i)); n.add(mNames.get(i)); d.add(mDurs.get(i)); }
        }
        if (p.isEmpty()) return;
        sLastPaths = p.toArray(new String[0]);
        sLastTitles = n.toArray(new String[0]);
        Intent it = new Intent(this, GlassPlayActivity.class);
        it.putExtra("paths", sLastPaths);
        it.putExtra("titles", sLastTitles);
        startActivity(it);
    }

        private Display findGlassDisplay() {
        for (Display dp : mDm.getDisplays()) {
            if (dp.getDisplayId() == Display.DEFAULT_DISPLAY) continue;
            String nm = dp.getName();
            if (nm == null) continue;
            String u = nm.toUpperCase();
            if (u.contains("HUAWEI") || u.contains("AV03") || u.contains("CV10")) return dp;
        }
        return null;
    }

    private void updateStatus() {
        StringBuilder sb = new StringBuilder();
        Display g = findGlassDisplay();
        sb.append(g != null ? "✔ 眼镜屏已连接" : "✘ 未检测到眼镜(插入 VR Glass)");
        sb.append("\n");
        for (Display dp : mDm.getDisplays()) {
            android.util.DisplayMetrics dm = new android.util.DisplayMetrics();
            dp.getRealMetrics(dm);
            sb.append(String.format("  [%d] %s  %dx%d @%.0fHz rot=%d%s\n",
                    dp.getDisplayId(), dp.getName(), dm.widthPixels, dm.heightPixels,
                    dp.getRefreshRate(), dp.getRotation(),
                    dp.getDisplayId() == Display.DEFAULT_DISPLAY ? " (手机)" : ""));
        }
        mStatus.setText(sb.toString());
    }
}
