package com.vrglass.glasstheater;

/**
 * Shell 命令执行接口(手写 AIDL stub,运行于 Shizuku server 进程,shell 身份)。
 * Shizuku 13.1.5 的 newProcess 是 private,UserService 是官方推荐路径。
 */
public interface IShellService extends android.os.IInterface {

    /** Shizuku 版本核对用 */
    int getVersion() throws android.os.RemoteException;

    /** 执行 shell 命令,返回 stdout(stderr 已吞并);失败返回 "ERR ..." */
    String exec(String cmd) throws android.os.RemoteException;

    /** 卸载用户服务 */
    void destroy() throws android.os.RemoteException;

    /** 官方保留的退出方法 */
    void exit() throws android.os.RemoteException;

    /** 以 shell/root 身份创建受信任虚拟屏(可承载第三方 Activity),返回 displayId(-1 失败) */
    int createTrustedDisplay(android.view.Surface s, int w, int h, int dpi)
            throws android.os.RemoteException;

    /** 销毁受信任虚拟屏 */
    void destroyDisplay() throws android.os.RemoteException;

    /** Silent USB grant: MANAGE_USB via shell uid (Shizuku). dev comes from the
     *  caller (enumeration needs no permission); uid = caller app uid. */
    void grantGlassUsb(android.hardware.usb.UsbDevice dev, int uid)
            throws android.os.RemoteException;

    abstract class Stub extends android.os.Binder implements IShellService {
        private static final String DESC = "com.vrglass.glasstheater.IShellService";

        public Stub() { attachInterface(this, DESC); }

        public static IShellService asInterface(android.os.IBinder obj) {
            if (obj == null) return null;
            android.os.IInterface iin = obj.queryLocalInterface(DESC);
            if (iin != null && iin instanceof IShellService) return (IShellService) iin;
            return new Proxy(obj);
        }

        @Override public android.os.IBinder asBinder() { return this; }

        @Override public boolean onTransact(int code, android.os.Parcel data,
                android.os.Parcel reply, int flags) throws android.os.RemoteException {
            switch (code) {
                case 1: { // exec
                    data.enforceInterface(DESC);
                    String _cmd = data.readString();
                    String _res = this.exec(_cmd);
                    reply.writeNoException();
                    reply.writeString(_res);
                    return true;
                }
                case 2: { // getVersion
                    data.enforceInterface(DESC);
                    int _res = this.getVersion();
                    reply.writeNoException();
                    reply.writeInt(_res);
                    return true;
                }
                case 6: { // exit
                    data.enforceInterface(DESC);
                    this.exit();
                    reply.writeNoException();
                    return true;
                }
                case 3: { // destroy
                    data.enforceInterface(DESC);
                    this.destroy();
                    reply.writeNoException();
                    return true;
                }
                case 4: { // createTrustedDisplay
                    data.enforceInterface(DESC);
                    android.view.Surface _s = android.view.Surface.CREATOR.createFromParcel(data);
                    int _w = data.readInt(), _h = data.readInt(), _dpi = data.readInt();
                    int _res = this.createTrustedDisplay(_s, _w, _h, _dpi);
                    reply.writeNoException();
                    reply.writeInt(_res);
                    return true;
                }
                case 5: { // destroyDisplay
                    data.enforceInterface(DESC);
                    this.destroyDisplay();
                    reply.writeNoException();
                    return true;
                }
                case 7: { // grantGlassUsb
                    data.enforceInterface(DESC);
                    android.hardware.usb.UsbDevice _d =
                            android.hardware.usb.UsbDevice.CREATOR.createFromParcel(data);
                    int _uid = data.readInt();
                    this.grantGlassUsb(_d, _uid);
                    reply.writeNoException();
                    return true;
                }
            }
            return super.onTransact(code, data, reply, flags);
        }

        private static class Proxy implements IShellService {
            private final android.os.IBinder mRemote;

            Proxy(android.os.IBinder remote) { mRemote = remote; }

            @Override public android.os.IBinder asBinder() { return mRemote; }

            public String getInterfaceDescriptor() { return DESC; }

            @Override public void grantGlassUsb(android.hardware.usb.UsbDevice dev,
                    int uid) throws android.os.RemoteException {
                android.os.Parcel d = android.os.Parcel.obtain();
                android.os.Parcel r = android.os.Parcel.obtain();
                try {
                    d.writeInterfaceToken(DESC);
                    dev.writeToParcel(d, 0);
                    d.writeInt(uid);
                    boolean ok = mRemote.transact(7, d, r, 0);
                    if (!ok) throw new android.os.RemoteException("grantGlassUsb failed");
                    r.readException();
                } finally { r.recycle(); d.recycle(); }
            }

            @Override public String exec(String cmd) throws android.os.RemoteException {
                android.os.Parcel d = android.os.Parcel.obtain();
                android.os.Parcel r = android.os.Parcel.obtain();
                try {
                    d.writeInterfaceToken(DESC);
                    d.writeString(cmd);
                    boolean ok = mRemote.transact(1, d, r, 0);
                    if (!ok) throw new android.os.RemoteException("exec transact failed");
                    r.readException();
                    return r.readString();
                } finally { r.recycle(); d.recycle(); }
            }

            @Override public int getVersion() throws android.os.RemoteException {
                android.os.Parcel d = android.os.Parcel.obtain();
                android.os.Parcel r = android.os.Parcel.obtain();
                try {
                    d.writeInterfaceToken(DESC);
                    boolean ok = mRemote.transact(2, d, r, 0);
                    if (!ok) throw new android.os.RemoteException("getVersion failed");
                    r.readException();
                    return r.readInt();
                } finally { r.recycle(); d.recycle(); }
            }

            @Override public void destroy() throws android.os.RemoteException {
                android.os.Parcel d = android.os.Parcel.obtain();
                android.os.Parcel r = android.os.Parcel.obtain();
                try {
                    d.writeInterfaceToken(DESC);
                    mRemote.transact(3, d, r, 0);
                    r.readException();
                } finally { r.recycle(); d.recycle(); }
            }

            @Override public int createTrustedDisplay(android.view.Surface s,
                    int w, int h, int dpi) throws android.os.RemoteException {
                android.os.Parcel d = android.os.Parcel.obtain();
                android.os.Parcel r = android.os.Parcel.obtain();
                try {
                    d.writeInterfaceToken(DESC);
                    s.writeToParcel(d, 0);
                    d.writeInt(w); d.writeInt(h); d.writeInt(dpi);
                    boolean ok = mRemote.transact(4, d, r, 0);
                    if (!ok) throw new android.os.RemoteException("createTrustedDisplay failed");
                    r.readException();
                    return r.readInt();
                } finally { r.recycle(); d.recycle(); }
            }

            @Override public void exit() throws android.os.RemoteException {
                android.os.Parcel d = android.os.Parcel.obtain();
                android.os.Parcel r = android.os.Parcel.obtain();
                try {
                    d.writeInterfaceToken(DESC);
                    mRemote.transact(6, d, r, 0);
                    r.readException();
                } finally { r.recycle(); d.recycle(); }
            }

            @Override public void destroyDisplay() throws android.os.RemoteException {
                android.os.Parcel d = android.os.Parcel.obtain();
                android.os.Parcel r = android.os.Parcel.obtain();
                try {
                    d.writeInterfaceToken(DESC);
                    mRemote.transact(5, d, r, 0);
                    r.readException();
                } finally { r.recycle(); d.recycle(); }
            }
        }
    }
}
