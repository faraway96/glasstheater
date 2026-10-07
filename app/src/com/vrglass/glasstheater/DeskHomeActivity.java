package com.vrglass.glasstheater;

import android.app.Activity;
import android.os.Bundle;
import android.widget.TextView;

/**
 * 眼镜桌面自举 Activity:owner 应用在自己创建的虚拟屏上启动本 Activity,
 * 验证"私有/公共虚拟屏上 owner Activity 能否被 resume 渲染"。
 * 简单亮相即可 — 成功后眼镜里能看到这行大字。
 */
public class DeskHomeActivity extends Activity {
    /** 同进程静态:是否已落在目标虚拟屏(DeskActivity 轮询用) */
    public static volatile boolean sOnTarget;
    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        setContentView(R.layout.activity_desk_home);
        TextView info = (TextView) findViewById(R.id.deskhome_info);
        info.setText("displayId=" + (getDisplay() != null ? getDisplay().getDisplayId() : "?")
                + "  " + new java.util.Date().toString());
    }
}
