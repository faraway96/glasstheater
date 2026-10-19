package com.huawei.vrbase.data;

/** 复刻 apk_work/vscreen 的 com.huawei.vrbase.data.Quaternion（去掉 kotlin 注解与 Intrinsics 依赖）。 */
public final class Quaternion {
    private float w;
    private float x;
    private float y;
    private float z;

    public Quaternion() {
        this(0.0f, 0.0f, 0.0f, 1.0f);
    }

    public Quaternion(float x, float y, float z, float w) {
        this.x = x;
        this.y = y;
        this.z = z;
        this.w = w;
    }

    public Quaternion(Vector3 vector, float w) {
        this(vector.getX(), vector.getY(), vector.getZ(), w);
    }

    public float getW() {
        return this.w;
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

    public void setW(float f) {
        this.w = f;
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

    public Quaternion inverse() {
        return new Quaternion(-this.x, -this.y, -this.z, this.w);
    }

    public Quaternion times(Quaternion quaternion) {
        float f = this.w;
        float f2 = quaternion.x;
        float f3 = this.x;
        float f4 = quaternion.w;
        float f5 = this.y;
        float f6 = quaternion.z;
        float f7 = (f * f2) + (f3 * f4) + (f5 * f6);
        float f8 = this.z;
        float f9 = quaternion.y;
        return new Quaternion(
                f7 - (f8 * f9),
                ((f * f9) - (f3 * f6)) + (f5 * f4) + (f8 * f2),
                (((f * f6) + (f3 * f9)) - (f5 * f2)) + (f8 * f4),
                (((f * f4) - (f3 * f2)) - (f5 * f9)) - (f8 * f6));
    }

    public Vector3 times(Vector3 vector) {
        return times(new Quaternion(vector, 0.0f)).times(inverse()).getImaginary();
    }

    public Vector3 getImaginary() {
        return new Vector3(this.x, this.y, this.z);
    }

    public Matrix4 toMatrix4() {
        return new Matrix4(this);
    }

    public static boolean isDataValid(Quaternion data) {
        float d = (data.x * data.x) + (data.y * data.y) + (data.z * data.z) + (data.w * data.w);
        return !Float.isNaN(d) && Math.abs(((float) Math.sqrt((double) d)) - 1.0f) < 0.1f;
    }

    @Override
    public String toString() {
        return "(x " + this.x + ", y " + this.y + ", z " + this.z + ", w " + this.w + ')';
    }
}
