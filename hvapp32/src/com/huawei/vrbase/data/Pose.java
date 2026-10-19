package com.huawei.vrbase.data;

/**
 * 复刻 apk_work/vscreen 的 com.huawei.vrbase.data.Pose（去掉 kotlin 注解/Intrinsics）。
 *
 * 原生侧对 Pose 的读写两种方式都已覆盖：
 *   · 方法：setPosition(FFF)V / setOrientation(FFFF)V（renderer 的字符串表里已见）
 *   · 字段：position / orientation（getPosition/getOrientation 供 Java 侧使用）
 */
public final class Pose {
    public Vector3 position = new Vector3(0.0f, 0.0f, 0.0f);
    public Quaternion orientation = new Quaternion(0.0f, 0.0f, 0.0f, 1.0f);

    public Quaternion getOrientation() {
        return this.orientation;
    }

    public Vector3 getPosition() {
        return this.position;
    }

    public void setOrientation(Quaternion quaternion) {
        this.orientation = quaternion;
    }

    public void setPosition(Vector3 vector3) {
        this.position = vector3;
    }

    public void setOrientation(float x, float y, float z, float w) {
        this.orientation.setX(x);
        this.orientation.setY(y);
        this.orientation.setZ(z);
        this.orientation.setW(w);
    }

    public void setPosition(float x, float y, float z) {
        this.position.setX(x);
        this.position.setY(y);
        this.position.setZ(z);
    }

    @Override
    public String toString() {
        return "{position" + this.position + ", orientation" + this.orientation + '}';
    }
}
