package com.vrglass.glasstheater;

import android.Manifest;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanResult;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** V3 前哨: BLE 扫描 + GATT 服务探测(手柄协议验证) */
public class BleScanActivity extends Activity {
    private BluetoothAdapter mAdapter;
    private BluetoothLeScanner mScanner;
    private BluetoothGatt mGatt;
    private ArrayAdapter<String> mList;
    private TextView mInfo;
    private BluetoothGattCharacteristic mChE5, mChFfb4;
    private boolean mSubE5Done, mSubFfb4Done;
    private final StringBuilder mHex = new StringBuilder();
    private long mLastCapNs = 0;
    private final java.util.UUID UUID_SVC =
            java.util.UUID.fromString("622f5b2a-60da-4484-929a-69e3a9140258");
    private final java.util.UUID UUID_E5 =
            java.util.UUID.fromString("233827e5-09cc-45a4-a59b-4d024138cbbe");
    private final java.util.UUID UUID_FFB4 =
            java.util.UUID.fromString("ffb4a651-c224-420b-a134-13d3aba313fb");
    private final java.util.UUID UUID_CCCD =
            java.util.UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");
    private final Map<String, BluetoothDevice> mDevs = new HashMap<>();
    private final Map<String, Integer> mRssi = new HashMap<>();
    private boolean mScanning;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        setContentView(R.layout.activity_ble_scan);
        mInfo = (TextView) findViewById(R.id.ble_info);
        ListView lv = (ListView) findViewById(R.id.ble_list);
        mList = new ArrayAdapter<>(this, android.R.layout.simple_list_item_1);
        lv.setAdapter(mList);
        BluetoothManager bm = (BluetoothManager) getSystemService(BLUETOOTH_SERVICE);
        mAdapter = bm.getAdapter();
        mScanner = mAdapter.getBluetoothLeScanner();

        if (Build.VERSION.SDK_INT >= 31) {
            requestPermissions(new String[]{Manifest.permission.BLUETOOTH_SCAN,
                    Manifest.permission.BLUETOOTH_CONNECT}, 1);
        }

        findViewById(R.id.ble_sub).setOnClickListener(new android.view.View.OnClickListener() {
            @Override public void onClick(android.view.View v) { startSubscribe(); }
        });
        findViewById(R.id.ble_scan).setOnClickListener(new android.view.View.OnClickListener() {
            @Override public void onClick(android.view.View v) { toggleScan(); }
        });
        lv.setOnItemClickListener(new android.widget.AdapterView.OnItemClickListener() {
            @Override public void onItemClick(android.widget.AdapterView<?> p, android.view.View v, int pos, long id) {
                String key = (String) mList.getItem(pos);
                String mac = key.substring(key.lastIndexOf('(') + 1, key.lastIndexOf(')'));
                BluetoothDevice d = mDevs.get(mac);
                if (d == null) return;
                if (!hasPerm(Manifest.permission.BLUETOOTH_CONNECT)) { toast("缺 BLUETOOTH_CONNECT 授权"); return; }
                stopScan();
                log("连接 " + mac);
                mGatt = d.connectGatt(BleScanActivity.this, false, mCb);
            }
        });
    }

    private boolean hasPerm(String p) {
        return Build.VERSION.SDK_INT < 31 || checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED;
    }

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); }
    private void log(String s) {
        mInfo.setText(mInfo.getText() + "\n" + s);
        android.util.Log.i("BleScan", s);
    }

    private void toggleScan() {
        if (mScanning) { stopScan(); return; }
        if (!hasPerm(Manifest.permission.BLUETOOTH_SCAN)) { toast("缺 BLUETOOTH_SCAN 授权"); return; }
        mList.clear(); mDevs.clear(); mRssi.clear();
        mScanner.startScan(mCbScan);
        mScanning = true;
        ((Button) findViewById(R.id.ble_scan)).setText("停止扫描");
        log("扫描中…(手柄保持配对模式)");
    }

    private void appendHex(String tag, byte[] data) {
        StringBuilder sb = new StringBuilder();
        sb.append(tag).append(" [").append(data.length).append("] ");
        long now = System.nanoTime();
        long dt = mLastCapNs == 0 ? 0 : (now - mLastCapNs) / 1_000_000;
        mLastCapNs = now;
        for (byte b : data) sb.append(String.format("%02x ", b));
        String line = "+" + dt + "ms  " + sb;
        mHex.append(line).append('\n');
        if (mHex.length() > 6000) mHex.delete(0, mHex.length() - 4000);
        mInfo.setText(mHex);
        android.util.Log.i("BleCap", line);
    }

    private void startSubscribe() {
        if (mGatt == null) { toast("先扫描并点连设备"); return; }
        BluetoothGattService svc = mGatt.getService(UUID_SVC);
        if (svc == null) { toast("未发现华为服务(先点连设备完成服务发现)"); return; }
        mChE5 = svc.getCharacteristic(UUID_E5);
        mChFfb4 = svc.getCharacteristic(UUID_FFB4);
        mSubE5Done = mSubFfb4Done = false;
        mHex.setLength(0);
        mLastCapNs = 0;
        log("订阅 E5 …");
        if (!enableNotify(mChE5)) log("E5 订阅失败");
    }

    private boolean enableNotify(BluetoothGattCharacteristic ch) {
        if (ch == null || !hasPerm(Manifest.permission.BLUETOOTH_CONNECT)) return false;
        mGatt.setCharacteristicNotification(ch, true);
        android.bluetooth.BluetoothGattDescriptor ccc = ch.getDescriptor(UUID_CCCD);
        if (ccc == null) { log("无 CCCD: " + ch.getUuid()); return false; }
        ccc.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
        return mGatt.writeDescriptor(ccc);
    }

    private void stopScan() {
        if (mScanning) { try { mScanner.stopScan(mCbScan); } catch (Exception ignored) { } }
        mScanning = false;
        ((Button) findViewById(R.id.ble_scan)).setText("开始扫描");
    }

    private final ScanCallback mCbScan = new ScanCallback() {
        @Override public void onScanResult(int type, ScanResult r) {
            BluetoothDevice d = r.getDevice();
            String name = d.getName() == null ? "?" : d.getName();
            String mac = d.getAddress();
            boolean isNew = !mDevs.containsKey(mac);
            mDevs.put(mac, d);
            mRssi.put(mac, r.getRssi());
            if (isNew) {
                List<android.os.ParcelUuid> us = r.getScanRecord() != null
                        ? r.getScanRecord().getServiceUuids() : null;
                String u = us == null || us.isEmpty() ? "-" : us.toString();
                mList.add("[" + name + "] RSSI " + r.getRssi() + " (" + mac + ")  " + u);
                mList.notifyDataSetChanged();
                if (name.toLowerCase().contains("华为") || name.toLowerCase().contains("huawei")
                        || name.toLowerCase().contains("cf20") || name.toLowerCase().contains("controller"))
                    log("★ 目标: " + name + " " + mac + " UUIDs=" + u);
            }
        }
        @Override public void onScanFailed(int e) { log("扫描失败: " + e); }
    };

    private final BluetoothGattCallback mCb = new BluetoothGattCallback() {
        @Override public void onConnectionStateChange(BluetoothGatt g, int st, int nw) {
            log("连接状态: " + st + " → " + nw);
            if (nw == BluetoothProfile.STATE_CONNECTED) {
                log("已连接,发现服务中…");
                g.discoverServices();
            } else if (nw == BluetoothProfile.STATE_DISCONNECTED) {
                log("已断开");
            }
        }
        @Override public void onDescriptorWrite(BluetoothGatt g,
                android.bluetooth.BluetoothGattDescriptor d, int st) {
            if (st != 0) { log("CCCD 写失败 st=" + st); return; }
            if (UUID_E5.equals(d.getCharacteristic().getUuid())) {
                mSubE5Done = true;
                log("E5 通知已开 ✓");
                if (mChFfb4 != null) {
                    log("订阅 ffb4 …");
                    if (!enableNotify(mChFfb4)) log("ffb4 订阅失败");
                }
            } else if (UUID_FFB4.equals(d.getCharacteristic().getUuid())) {
                mSubFfb4Done = true;
                log("ffb4 通知已开 ✓ — 现在按手柄按键/摸触摸板/转一转!");
            }
        }

        @Override public void onCharacteristicChanged(BluetoothGatt g,
                BluetoothGattCharacteristic c, byte[] v) {
            String tag = UUID_FFB4.equals(c.getUuid()) ? "FFB4" : "E5";
            appendHex(tag, v);
        }

        @Override public void onCharacteristicChanged(BluetoothGatt g,
                BluetoothGattCharacteristic c) {
            byte[] v = c.getValue();
            if (v != null) {
                String tag = UUID_FFB4.equals(c.getUuid()) ? "FFB4" : "E5";
                appendHex(tag, v);
            }
        }

        @Override public void onServicesDiscovered(BluetoothGatt g, int st) {
            log("服务发现完成 status=" + st);
            for (BluetoothGattService s : g.getServices()) {
                log("SVC " + s.getUuid());
                for (BluetoothGattCharacteristic c : s.getCharacteristics()) {
                    int pr = c.getProperties();
                    log("  CHR " + c.getUuid() + " prop="
                            + ((pr & BluetoothGattCharacteristic.PROPERTY_WRITE) != 0 ? "W" : "")
                            + ((pr & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0 ? "WnR" : "")
                            + ((pr & BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0 ? "N" : "")
                            + ((pr & BluetoothGattCharacteristic.PROPERTY_READ) != 0 ? "R" : ""));
                }
            }
        }
    };

    @Override
    protected void onDestroy() {
        stopScan();
        if (mGatt != null) { try { mGatt.close(); } catch (Exception ignored) { } }
        super.onDestroy();
    }
}
