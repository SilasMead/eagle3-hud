package com.fox.eagle3;

import android.util.Log;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

/**
 * 车机本地 adb 客户端（纯 TCP，不依赖 adb 二进制）。
 *
 * 背景：车机 adbd 监听 :::5555，且 adb shell 就是 root（uid=0, u:r:su:s0）。
 * app 自己没法 su（要密码），但可以走本机 adb 拿到 root shell —— 这样就能
 * 开机自动起 frida-server 并注入元境，去拿 getPathWrap() 的路线几何。
 *
 * adb 协议最小实现：CNXN → OPEN("shell:...") → WRTE/OKAY → CLSE
 */
public final class LocalAdb {
    private static final String TAG = "Eagle3Adb";

    private static final int A_CNXN = 0x4e584e43; // CNXN
    private static final int A_OPEN = 0x4e45504f; // OPEN
    private static final int A_OKAY = 0x59414b4f; // OKAY
    private static final int A_CLSE = 0x45534c43; // CLSE
    private static final int A_WRTE = 0x45545257; // WRTE
    private static final int A_AUTH = 0x48545541; // AUTH

    private LocalAdb() { }

    public static class Result {
        public boolean ok;
        public String out = "";
        public String err = "";
        public long ms;
        @Override public String toString() {
            return (ok ? "OK" : "FAIL") + " (" + ms + "ms) out=[" + out.trim()
                    + (err.isEmpty() ? "" : "] err=[" + err.trim()) + "]";
        }
    }

    /**
     * 把 adbd 提成 root（等价于桌面 adb root）。
     * 重启后 adbd 是 shell 身份，注入 frida 需要 root —— 这条就不用手动敲 adb root 了。
     */
    public static boolean makeRoot() {
        Socket s = null;
        try {
            s = connect();
            if (s == null) return false;
            s.setSoTimeout(5000);
            InputStream in = s.getInputStream();
            OutputStream out = s.getOutputStream();
            write(out, A_CNXN, 0x01000000, 256 * 1024, "host::\0".getBytes(StandardCharsets.UTF_8));
            Msg m = read(in);
            if (m == null || m.cmd != A_CNXN) return false;
            // root: 服务会让 adbd 以 root 重启并断开连接
            write(out, A_OPEN, 1, 0, "root:\0".getBytes(StandardCharsets.UTF_8));
            Log.i(TAG, "sent root: request");
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "makeRoot: " + t);
            return false;
        } finally {
            try { if (s != null) s.close(); } catch (Throwable ignored) { }
        }
    }

    /** 当前是不是已经是 root 了 */
    public static boolean isRoot() {
        Result r = shell("id");
        return r.ok && r.out.contains("uid=0");
    }

    /** 执行一条 shell 命令（adbd 是 root，所以命令也是 root 身份） */
    public static Result shell(String cmd) {
        Result r = new Result();
        long t0 = System.currentTimeMillis();
        Socket s = null;
        try {
            s = connect();
            if (s == null) {
                r.err = "connect failed";
                return r;
            }
            s.setSoTimeout(6000);
            InputStream in = s.getInputStream();
            OutputStream out = s.getOutputStream();

            // 1) 握手
            write(out, A_CNXN, 0x01000000, 256 * 1024, "host::\0".getBytes(StandardCharsets.UTF_8));
            Msg m = read(in);
            if (m == null) { r.err = "no handshake reply"; return r; }
            if (m.cmd == A_AUTH) { r.err = "adbd 要求认证(ro.adb.secure)"; return r; }
            if (m.cmd != A_CNXN) { r.err = "unexpected cmd 0x" + Integer.toHexString(m.cmd); return r; }

            // 2) 打开 shell 流
            write(out, A_OPEN, 1, 0, ("shell:" + cmd + "\0").getBytes(StandardCharsets.UTF_8));

            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            int remoteId = -1;
            long deadline = System.currentTimeMillis() + 12000;
            while (System.currentTimeMillis() < deadline) {
                Msg x = read(in);
                if (x == null) break;
                if (x.cmd == A_OKAY && remoteId < 0) {
                    remoteId = x.arg0;
                } else if (x.cmd == A_WRTE) {
                    if (x.data != null && x.data.length > 0) buf.write(x.data, 0, x.data.length);
                    // 回执，否则对端会停发
                    write(out, A_OKAY, remoteId < 0 ? 1 : remoteId, x.arg0, null);
                } else if (x.cmd == A_CLSE) {
                    break;
                }
            }
            r.out = buf.toString("UTF-8");
            r.ok = true;
        } catch (Throwable t) {
            r.err = String.valueOf(t);
        } finally {
            try { if (s != null) s.close(); } catch (Throwable ignored) { }
            r.ms = System.currentTimeMillis() - t0;
            Log.i(TAG, "shell(" + cmd + ") -> " + r);
        }
        return r;
    }

    private static Socket connect() {
        String[] hosts = {"127.0.0.1", "::1", "localhost"};
        for (String h : hosts) {
            try {
                Socket s = new Socket();
                s.connect(new InetSocketAddress(h, 5555), 2500);
                if (s.isConnected()) return s;
            } catch (Throwable ignored) { }
        }
        return null;
    }

    private static void write(OutputStream os, int cmd, int a0, int a1, byte[] data) throws Exception {
        int len = data == null ? 0 : data.length;
        ByteBuffer b = ByteBuffer.allocate(24 + len).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(cmd);
        b.putInt(a0);
        b.putInt(a1);
        b.putInt(len);
        b.putInt(0);                 // checksum：新版 adb 忽略
        b.putInt(cmd ^ 0xFFFFFFFF);  // magic
        if (len > 0) b.put(data);
        os.write(b.array());
        os.flush();
    }

    private static class Msg {
        int cmd, arg0, arg1;
        byte[] data;
    }

    private static Msg read(InputStream is) {
        try {
            byte[] h = readN(is, 24);
            if (h == null) return null;
            ByteBuffer b = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN);
            Msg m = new Msg();
            m.cmd = b.getInt();
            m.arg0 = b.getInt();
            m.arg1 = b.getInt();
            int len = b.getInt();
            b.getInt();
            b.getInt();
            if (len > 0 && len < 1024 * 1024) m.data = readN(is, len);
            else m.data = new byte[0];
            return m;
        } catch (Throwable t) {
            return null;
        }
    }

    private static byte[] readN(InputStream is, int n) throws Exception {
        byte[] buf = new byte[n];
        int off = 0;
        while (off < n) {
            int k = is.read(buf, off, n - off);
            if (k <= 0) return off == 0 ? null : java.util.Arrays.copyOf(buf, off);
            off += k;
        }
        return buf;
    }
}
