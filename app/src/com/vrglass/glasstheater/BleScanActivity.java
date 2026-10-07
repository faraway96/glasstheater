package com.vrglass.glasstheater;

import android.Manifest;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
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
