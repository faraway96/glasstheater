package com.huawei.vrbase.data;

import android.opengl.Matrix;

/** 复刻 apk_work/vscreen 的 com.huawei.vrbase.data.Matrix4（去掉 kotlin 注解/Intrinsics）。 */
public final class Matrix4 {
    public static final int MATRIX_SIZE = 16;
    private float[] mArray;

    public Matrix4() {
        float[] fArr = new float[16];
        this.mArray = fArr;
        Matrix.setIdentityM(fArr, 0);
    }

    public Matrix4(float[] array) {
        float[] fArr = new float[16];
        this.mArray = fArr;
        if (array.length == 16) {
            System.arraycopy(array, 0, fArr, 0, 16);
        }
    }

    public Matrix4(Matrix4 matrix) {
        this(matrix.mArray);
    }

    public Matrix4(Quaternion quaternion) {
        this.mArray = new float[16];
        float x = quaternion.getX() * quaternion.getX();
        float y = quaternion.getY() * quaternion.getY();
        float z = quaternion.getZ() * quaternion.getZ();
        float w = quaternion.getW() * quaternion.getW();
        float x2 = quaternion.getX() * quaternion.getY();
        float x3 = quaternion.getX() * quaternion.getZ();
        float x4 = quaternion.getX() * quaternion.getW();
        float y2 = quaternion.getY() * quaternion.getZ();
        float y3 = quaternion.getY() * quaternion.getW();
        float z2 = quaternion.getZ() * quaternion.getW();
        float f = 2.0f;
        float f2 = 1.0f;
        System.arraycopy(new float[]{
                ((x + w) * f) - f2, (x2 + z2) * f, (x3 - y3) * f, 0.0f,
                (x2 - z2) * f, ((y + w) * f) - f2, (y2 + x4) * f, 0.0f,
                (x3 + y3) * f, (y2 - x4) * f, (f * (z + w)) - f2, 0.0f,
                0.0f, 0.0f, 0.0f, 1.0f}, 0, this.mArray, 0, 16);
    }

    public float[] getArray() {
        return (float[]) this.mArray.clone();
    }

    public Matrix4 invert() {
        float[] fArr = this.mArray;
        if (Matrix.invertM(fArr, 0, fArr, 0)) {
            return this;
        }
        return new Matrix4();
    }

    public Matrix4 rotate(float angle, float x, float y, float z) {
        Matrix.rotateM(this.mArray, 0, angle, x, y, z);
        return this;
    }

    public Matrix4 scale(float x, float y, float z) {
        Matrix.scaleM(this.mArray, 0, x, y, z);
        return this;
    }

    public Matrix4 translate(Vector3 vector) {
        Matrix.translateM(this.mArray, 0, vector.getX(), vector.getY(), vector.getZ());
        return this;
    }

    public Vector3 times(Vector3 vector) {
        float[] fArr = new float[4];
        Matrix.multiplyMV(fArr, 0, this.mArray, 0,
                new float[]{vector.getX(), vector.getY(), vector.getZ(), 1.0f}, 0);
        return new Vector3(fArr[0], fArr[1], fArr[2]);
    }

    public Matrix4 times(Matrix4 matrix) {
        float[] fArr = new float[16];
        Matrix.multiplyMM(fArr, 0, this.mArray, 0, matrix.mArray, 0);
        return new Matrix4(fArr);
    }

    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i <= 3; i++) {
            sb.append('\n' + this.mArray[i] + ", " + this.mArray[i + 4] + ", "
                    + this.mArray[i + 8] + ", " + this.mArray[i + 12]);
        }
        return sb.toString();
    }
}
