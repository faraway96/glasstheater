package com.huawei.vrbase.data;

/** 复刻 apk_work/vscreen 的 com.huawei.vrbase.data.Vector3（去掉 kotlin 注解与 Intrinsics 依赖）。 */
public final class Vector3 {
    private float x;
    private float y;
    private float z;

    public Vector3() {
        this(0.0f, 0.0f, 0.0f);
    }

    public Vector3(float x, float y, float z) {
        this.x = x;
        this.y = y;
        this.z = z;
    }

    public Vector3(Vector3 vector) {
        this(vector.x, vector.y, vector.z);
    }

    public float getX() {
        return this.x;
    }

    public float getY() {
        return this.y;
    }

    public float getZ() {
        return this.z;
    }

    public void setX(float f) {
        this.x = f;
    }

    public void setY(float f) {
        this.y = f;
    }

    public void setZ(float f) {
        this.z = f;
    }

    public float dot(Vector3 other) {
        return (this.x * other.x) + (this.y * other.y) + (this.z * other.z);
    }

    public float length() {
        return (float) Math.sqrt(dot(this));
    }

    public Vector3 cross(Vector3 other) {
        return new Vector3((this.y * other.z) - (other.y * this.z),
                (this.z * other.x) - (other.z * this.x),
                (this.x * other.y) - (other.x * this.y));
    }

    public Vector3 plus(Vector3 other) {
        return new Vector3(this.x + other.x, this.y + other.y, this.z + other.z);
    }

    public Vector3 times(float value) {
        return new Vector3(this.x * value, this.y * value, this.z * value);
    }

    public Vector3 div(float value) {
        return value != 0.0f
                ? new Vector3(this.x / value, this.y / value, this.z / value)
                : new Vector3(this.x, this.y, this.z);
    }

    public Vector3 getUnitVector() {
        return div(length());
    }

    public boolean isCoordinateOrigin() {
        return this.x == 0.0f && this.y == 0.0f && this.z == 0.0f;
    }

    @Override
    public String toString() {
        return "(" + this.x + ", " + this.y + ", " + this.z + ')';
    }
}
