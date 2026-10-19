package com.huawei.vrbase;

import android.graphics.PointF;

/**
 * 复刻 apk_work/vscreen 的 com.huawei.vrbase.HandleEvent（jadx 反编译）。
 * 原生库用 GetMethodID 找 setXxxState / setTouchPadTouchX 等方法，名字与签名必须一致。
 */
public class HandleEvent {
    public static final int KEY_ALL = 127;
    public static final int KEY_BACK = 2;
    public static final int KEY_CONFIRM = 4;
    public static final int KEY_HOME = 1;
    public static final int KEY_TOUCH = 64;
    public static final int KEY_TRIGGER = 8;
    public static final int KEY_VOLUME_DOWN = 32;
    public static final int KEY_VOLUME_UP = 16;

    private long mChangedKeys;
    private boolean mIsControllerChange = false;
    private long mKeyStates = 0;
    private PointF mTouchValue = new PointF();
    private long mCreateTime = System.nanoTime() / 1000000;

    private void setBit(int i, boolean z) {
        long j = this.mKeyStates & ((long) (~i));
        this.mKeyStates = j;
        this.mKeyStates = (z ? i : 0L) | j;
    }

    public void calculateChangeKey(long j) {
        this.mChangedKeys = j ^ this.mKeyStates;
    }

    public long getAllKeyStates() {
        return this.mKeyStates;
    }

    public boolean getControllerChangeState() {
        return this.mIsControllerChange;
    }

    public long getCreateTime() {
        return this.mCreateTime;
    }

    public PointF getTouchValue() {
        return this.mTouchValue;
    }

    public boolean isKeyChanged(int i) {
        return (this.mChangedKeys & ((long) i)) != 0;
    }

    public boolean isPressing(int i) {
        return (this.mKeyStates & ((long) i)) != 0;
    }

    public void setBackState(boolean z) {
        setBit(KEY_BACK, z);
    }

    public void setControllerChangeState(boolean z) {
        this.mIsControllerChange = z;
    }

    public void setHomeState(boolean z) {
        setBit(KEY_HOME, z);
    }

    public void setTouchPadPressState(boolean z) {
        setBit(KEY_CONFIRM, z);
    }

    public void setTouchPadTouchState(boolean z) {
        setBit(KEY_TOUCH, z);
    }

    public void setTouchPadTouchX(float f) {
        this.mTouchValue.x = f;
    }

    public void setTouchPadTouchY(float f) {
        this.mTouchValue.y = f;
    }

    public void setTriggerState(boolean z) {
        setBit(KEY_TRIGGER, z);
    }

    public void setVolumeDownState(boolean z) {
        setBit(KEY_VOLUME_DOWN, z);
    }

    public void setVolumeUpState(boolean z) {
        setBit(KEY_VOLUME_UP, z);
    }

    @Override
    public String toString() {
        return "{Key States(" + Long.toBinaryString(this.mKeyStates) + "), Change Keys("
                + Long.toBinaryString(this.mChangedKeys) + "), Touch " + this.mTouchValue + "}";
    }
}
