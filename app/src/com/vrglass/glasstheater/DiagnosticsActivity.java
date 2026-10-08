package com.vrglass.glasstheater;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.view.View;

/** DES-03a: 诊断与工具中心——6 个工具页统一入口(§9)。纯静态行,零业务逻辑。 */
public class DiagnosticsActivity extends Activity {
    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        setContentView(R.layout.activity_diagnostics);
        bind(R.id.diag_testcard, TestCardActivity.class);
        bind(R.id.diag_imu,      ImuTestActivity.class);
        bind(R.id.diag_standby,  StandbyPreviewActivity.class);
        bind(R.id.diag_deskprev, DeskPreviewActivity.class);
        bind(R.id.diag_ctltest,  ControllerTestActivity.class);
        bind(R.id.diag_ble,      BleScanActivity.class);
        // FIX-01④: 指针链路诊断(非页面,点按即向 GlassService 发 deskdiag dump 到 logcat)
        findViewById(R.id.diag_deskdiag).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                GlassService.deskDiag(DiagnosticsActivity.this);
                android.widget.Toast.makeText(DiagnosticsActivity.this,
                        "已发 deskdiag,logcat 过滤 deskdiag 查看", android.widget.Toast.LENGTH_LONG).show();
            }
        });
        // DEV-VD: 应用上镜自检(可信虚拟屏测试卡;眼镜+Shizuku 在线时 ①建屏→②收帧→④合成全链自证)
        findViewById(R.id.diag_vdtest).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                GlassService.vdTest(DiagnosticsActivity.this);
                android.widget.Toast.makeText(DiagnosticsActivity.this,
                        "已发 vdtest: 眼镜应显示测试卡,Home 短按退出;logcat 过滤 VdSession",
                        android.widget.Toast.LENGTH_LONG).show();
            }
        });
    }
    private void bind(int id, final Class<?> target) {
        findViewById(id).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                startActivity(new Intent(DiagnosticsActivity.this, target));
            }
        });
    }
}
