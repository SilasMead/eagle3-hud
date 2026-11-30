package com.fox.eagle3;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Binder;
import android.os.Handler;
import android.os.IBinder;
import android.os.IInterface;
import android.os.Looper;
import android.os.Parcel;
import android.os.RemoteException;
import android.util.Log;
import android.view.Surface;

/**
 * 元境「鹰眼小地图」对外 Binder 客户端 —— Eagle3 v11 的数据通道。
 *
 * 反编译元境 com.baic.icc.bmap（2026-11-07）所得，全部为 exported、无权限校验：
 *   service = protocol.kotei.map.MapProtocolService
 *   action  = com.kotei.map.widget
 *   binder  = protocol.kotei.map.widget.IWidgetMapControl
 *   实现    = kotei.platform.cockpit.map.protocol.protocol.WidgetImpl（真实渲染）
 *
 * 事务码：
 *   1 addSurface(Surface, w, h, String pkg, boolean isEagle)
 *   2 surfaceChanged(...)   3 removedSurface()
 *   4 registerMapCallback   5 unregisterMapCallback
 *   6 renderResume          7 renderPause       8 setMapShowMode
 *
 * 这个通道不需要 root / ADB / frida / 注入 / 离线地图包。
 * 车机重启后只要 App 自启，bindService 会自动把元境服务拉起来并重新绑定。
 */
public class KoteiWidgetClient {
    private static final String TAG = "Eagle3Native";
    private static final String ACTION = "com.kotei.map.widget";
    private static final String PKG = "com.baic.icc.bmap";
    private static final String D_CTRL = "protocol.kotei.map.widget.IWidgetMapControl";
    private static final String D_CB = "protocol.kotei.map.widget.IMapCallback";

    private final Context ctx;
    private final Handler h = new Handler(Looper.getMainLooper());
    private final Cb callback = new Cb();

    private IBinder ctrl;
    private Surface surface;
    private int width, height;
    private String tag;
    private boolean eagle = true;
    private boolean released = false;
    private boolean bound = false;
    private int retry = 0;

    public KoteiWidgetClient(Context c) {
        ctx = c.getApplicationContext();
    }

    private void log(String s) { Log.i(TAG, s); }

    /** 绑定并把 Surface 交给元境渲染。Surface 可在绑定前或之后设置，都会自动生效。 */
    public void attach(Surface s, int w, int h, boolean isEagle, String pkgTag) {
        surface = s;
        width = w;
        height = h;
        eagle = isEagle;
        tag = pkgTag;
        released = false;
        if (ctrl != null) addSurface();
        else bind();
    }

    public void release() {
        released = true;
        h.removeCallbacksAndMessages(null);
        if (ctrl != null) {
            call(3, "removedSurface", null);
            call(5, "unregisterMapCallback", p -> p.writeStrongBinder(callback));
        }
        if (bound) {
            try { ctx.unbindService(conn); } catch (Throwable ignored) { }
            bound = false;
        }
        ctrl = null;
        surface = null;
    }

    private final ServiceConnection conn = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName n, IBinder b) {
            ctrl = b;
            retry = 0;
            String desc = "?";
            try { desc = b.getInterfaceDescriptor(); } catch (Throwable ignored) { }
            log("CONNECTED " + n + " descriptor=" + desc);
            call(4, "registerMapCallback", p -> p.writeStrongBinder(callback));
            if (surface != null && !released) addSurface();
        }

        @Override public void onServiceDisconnected(ComponentName n) {
            log("DISCONNECTED " + n + " → 准备重连");
            ctrl = null;
            bound = false;
            scheduleRebind();
        }
    };

    private void bind() {
        if (released || bound) return;
        try {
            Intent it = new Intent(ACTION);
            it.setPackage(PKG);
            boolean ok = ctx.bindService(it, conn, Context.BIND_AUTO_CREATE);
            bound = ok;
            log("bindService=" + ok);
            if (!ok) scheduleRebind();
        } catch (Throwable t) {
            log("bind EX " + t);
            scheduleRebind();
        }
    }

    /** 元境开机可能比我们慢；失败就退避重试，直到连上（这就是"重启后不用管"的关键） */
    private void scheduleRebind() {
        if (released) return;
        retry++;
        long delay = retry <= 6 ? 2000L : 10000L;
        h.postDelayed(() -> { if (!released && ctrl == null) bind(); }, delay);
    }

    private void addSurface() {
        call(1, "addSurface", surfaceArgs());
        call(6, "renderResume", null);
        call(8, "setMapShowMode", p -> p.writeInt(eagle ? 1 : 0));
        // WidgetMapManager.init 是异步的；等它就绪后再补一次 surfaceChanged，
        // 保证 surfaceCreated() 在 initSuccess==true 时真正绑定。
        h.postDelayed(() -> {
            if (!released && ctrl != null && surface != null) {
                call(2, "surfaceChanged", surfaceArgs());
                call(6, "renderResume", null);
            }
        }, 1500);
    }

    private ParcelWriter surfaceArgs() {
        final Surface s = surface;
        final int w = width, hh = height;
        final String t = tag;
        final boolean e = eagle;
        return p -> {
            p.writeInt(1);
            s.writeToParcel(p, 0);
            p.writeInt(w);
            p.writeInt(hh);
            p.writeString(t);
            p.writeInt(e ? 1 : 0);
        };
    }

    private interface ParcelWriter { void write(Parcel p); }

    private void call(int code, String label, ParcelWriter pw) {
        final IBinder b = ctrl;
        if (b == null) { log(label + " SKIP ctrl=null"); return; }
        Parcel d = Parcel.obtain(), r = Parcel.obtain();
        try {
            d.writeInterfaceToken(D_CTRL);
            if (pw != null) pw.write(d);
            boolean ok = b.transact(code, d, r, 0);
            r.readException();
            log(label + " ok=" + ok);
        } catch (Throwable t) {
            log(label + " EX " + t);
        } finally {
            d.recycle();
            r.recycle();
        }
    }

    private class Cb extends Binder implements IInterface {
        Cb() { attachInterface(this, D_CB); }
        @Override public IBinder asBinder() { return this; }
        @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags)
                throws RemoteException {
            if (code == 1) {
                data.enforceInterface(D_CB);
                log("onMapSceneChanged(" + data.readInt() + ")");
                reply.writeNoException();
                return true;
            }
            if (code == 2) {
                data.enforceInterface(D_CB);
                log("onMapShowing(" + data.readString() + ")");
                reply.writeNoException();
                return true;
            }
            if (code == 1598968902) { reply.writeString(D_CB); return true; }
            return super.onTransact(code, data, reply, flags);
        }
    }
}
