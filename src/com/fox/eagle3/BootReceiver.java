package com.fox.eagle3;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

import java.io.File;
import java.io.FileWriter;
import java.io.BufferedReader;
import java.io.InputStreamReader;

/**
 * 开机自启。
 *
 * 两件事：
 *  1. 拉起 HudService（否则车机重启后 HUD 就没了，得连电脑重装）
 *  2. 用 su 执行 /data/local/tmp/ts/boot.sh 把 Tailscale 拉起来
 *
 * 为什么第 2 件事要在 app 里做：
 *  tailscaled 重启后不会自己回来，而它没起来时 Mac 又连不上车机（死锁）。
 *  车机的 su 是 setuid root 的 /system/xbin/su，如果它放行普通 app，
 *  这里就能在开机时把隧道重新架起来，以后再也不用手动。
 *  su 拒绝也不影响 HUD 本身，只是记一条日志。
 */
public class BootReceiver extends BroadcastReceiver {

    private static final String TAG = "Eagle3Boot";
    private static final String TS_BOOT = "/data/local/tmp/ts/boot.sh";

    @Override public void onReceive(Context ctx, Intent intent) {
        String action = intent == null ? "" : intent.getAction();
        log(ctx, "onReceive action=" + action);

        // ── 0. 把「USB 调试」开关重新置 1（不动系统分区）
        //    某些车机重启会把 Settings.Global.ADB_ENABLED 打回 0，adbd 就再也不起来，
        //    这台机器上表现为「连不上车机」。置 1 会让 UsbDeviceManager 重新下发
        //    sys.usb.config=adb → init 的 `on property:sys.usb.config=adb` 拉起 adbd。
        //    需要的 WRITE_SECURE_SETTINGS 由 adb 一次性授予，普通应用即可持有。
        ensureAdbEnabled(ctx);

        // ── 0b. adbd 看门狗（后台线程，绝对不能占主线程）
        //     ★ 2026-11-22 实测结论：本车开机时 adbd 会在 6.3 秒被 init 拉起，
        //       随后被 USB 初始化的 `stop adbd` 杀掉，而 Settings.Global.ADB_ENABLED 一直是 1。
        //       所以「只检查开关是不是 0」完全无效 —— 开关是 1 但 adbd 是死的。
        //       正确判据是「5555 端口有没有在监听」；没监听就强制做一次 0→1 切换，
        //       让 UsbDeviceManager 重新下发 sys.usb.config=adb，init 随即拉起 adbd。
        //       （这也正是工程模式里手动开 ADB 的实际效果，完全在 /data 层，不动系统分区。）
        final Context appCtx = ctx.getApplicationContext();
        new Thread(new Runnable() {
            @Override public void run() {
                long[] at = new long[]{ 6000L, 20000L, 45000L, 90000L, 180000L };
                long start = System.currentTimeMillis();
                for (long t : at) {
                    long wait = start + t - System.currentTimeMillis();
                    if (wait > 0) { try { Thread.sleep(wait); } catch (InterruptedException e) { return; } }
                    ensureAdbdAlive(appCtx);
                }
                // 3 分钟后再持续盯 10 分钟（车机可能在启动后期反复重配 USB）
                for (int i = 0; i < 10; i++) {
                    try { Thread.sleep(60000L); } catch (InterruptedException e) { return; }
                    ensureAdbdAlive(appCtx);
                }
                log(appCtx, "adbd 看门狗结束（已盯 13 分钟）");
            }
        }, "adb-watchdog").start();
        log(ctx, "adbd 看门狗已启动: 6/20/45/90/180 秒 + 之后每 60 秒盯 10 分钟");

        // ── 1. HUD 服务
        try {
            Intent i = new Intent(ctx, HudService.class);
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i);
            else ctx.startService(i);
            log(ctx, "HudService 已拉起");
        } catch (Throwable t) {
            log(ctx, "HudService 拉起失败: " + t);
        }

        // ── 2. Tailscale
        // 注意：开机链路已经由 /system/etc/init/eagle3-ts.rc 接管（更可靠）。
        // 这里只是兜底 —— 万一那个 rc 被刷机覆盖了，app 还能试着拉一次。
        // 车机的 su 在 app 上下文会卡在 pipe_read 等授权（弹不出对话框），
        // 所以必须带超时并强制回收，否则每次开机都留一个僵尸线程。
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    File f = new File(TS_BOOT);
                    if (!f.exists()) { log(ctx, TS_BOOT + " 不存在，跳过"); return; }

                    Process p = Runtime.getRuntime().exec(
                            new String[]{"/system/xbin/su", "-c", TS_BOOT});
                    boolean ok = p.waitFor(20, java.util.concurrent.TimeUnit.SECONDS);
                    if (!ok) {
                        p.destroyForcibly();
                        log(ctx, "su 20 秒未返回（等授权中），已终止 —— 靠 init rc 走");
                        return;
                    }
                    log(ctx, "boot.sh 退出码=" + p.exitValue() + " " + readAll(p).trim());
                } catch (Throwable t) {
                    log(ctx, "拉起 Tailscale 失败: " + t);
                }
            }
        }, "ts-boot").start();
    }

    /** 读当前「USB 调试」开关（读失败按 1 处理，避免误判成关） */
    static int curAdbEnabled(Context ctx) {
        try {
            return android.provider.Settings.Global.getInt(ctx.getContentResolver(),
                    android.provider.Settings.Global.ADB_ENABLED, 1);
        } catch (Throwable t) {
            return 1;
        }
    }

    /** 5555 端口是否有人在听 —— 这才是 adbd 真正活着的判据 */
    static boolean isAdbTcpUp() {
        java.net.Socket s = null;
        try {
            s = new java.net.Socket();
            s.connect(new java.net.InetSocketAddress("127.0.0.1", 5555), 400);
            return true;
        } catch (Throwable t) {
            return false;
        } finally {
            try { if (s != null) s.close(); } catch (Throwable ignored) { }
        }
    }

    private static void writeAdb(Context ctx, int v) {
        try {
            android.provider.Settings.Global.putInt(ctx.getContentResolver(),
                    android.provider.Settings.Global.ADB_ENABLED, v);
        } catch (Throwable t) {
            log(ctx, "写 ADB 开关失败（没授 WRITE_SECURE_SETTINGS？）: " + t);
        }
    }

    /**
     * ★ 保证 adbd 真的在监听 5555（阻塞方法，必须在后台线程调用）。
     *
     * 为什么不能只看 adb_enabled：
     *   本车开机时 adbd 会被 init 启动、再被 USB 初始化的 `stop adbd` 杀掉，
     *   而 ADB_ENABLED 全程是 1。所以「开关=1」不代表 adbd 活着。
     * 做法：强制 0 → 1 切换，触发 UsbDeviceManager 重新下发 sys.usb.config=adb，
     *   init 的 `on property:sys.usb.config=adb` 就会重新拉起 adbd。
     *   这与工程模式手动开关 ADB 等效，全部在 /data 层，不碰系统分区。
     */
    static void ensureAdbdAlive(Context ctx) {
        if (isAdbTcpUp()) return;                     // 已经好了，绝不折腾
        log(ctx, "5555 未监听（adbd 已死）→ 强制重配 USB");
        for (int round = 1; round <= 3; round++) {
            writeAdb(ctx, 0);
            try { Thread.sleep(900L); } catch (InterruptedException e) { return; }
            writeAdb(ctx, 1);
            for (int w = 0; w < 8; w++) {
                try { Thread.sleep(700L); } catch (InterruptedException e) { return; }
                if (isAdbTcpUp()) {
                    log(ctx, "★adbd 已恢复（第 " + round + " 轮强制切换）");
                    return;
                }
            }
        }
        log(ctx, "adbd 三轮强制切换仍未恢复，等下一轮看门狗");
    }

    /**
     * 确保「USB 调试」全局开关是开的。
     *
     * 这是**唯一**能在不碰系统分区的前提下保住 ADB 的把手：
     * 车机重启若把 ADB_ENABLED 打回 0，adbd 就永远不起来；
     * 我们把它写回 1，系统会自己重配 USB（sys.usb.config=adb），init 随即拉起 adbd。
     * 开关本来就是 1 时什么都不做，避免每次开机都触发一次 USB 重配。
     */
    static void ensureAdbEnabled(Context ctx) {
        try {
            int cur = android.provider.Settings.Global.getInt(ctx.getContentResolver(),
                    android.provider.Settings.Global.ADB_ENABLED, 0);
            if (cur == 1) {
                log(ctx, "ADB 开关=1（无需处理）");
                return;
            }
            android.provider.Settings.Global.putInt(ctx.getContentResolver(),
                    android.provider.Settings.Global.ADB_ENABLED, 1);
            log(ctx, "ADB 开关原本是关的 → 已重新置 1");
        } catch (Throwable t) {
            log(ctx, "ADB 开关写入失败（没授 WRITE_SECURE_SETTINGS？）: " + t);
        }
    }

    private static String readAll(Process p) {
        StringBuilder sb = new StringBuilder();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
            String line;
            while ((line = r.readLine()) != null) {
                sb.append(line).append('\n');
                if (sb.length() > 2000) break;
            }
        } catch (Throwable ignored) { }
        try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getErrorStream()))) {
            String line;
            while ((line = r.readLine()) != null) {
                sb.append(line).append('\n');
                if (sb.length() > 3000) break;
            }
        } catch (Throwable ignored) { }
        return sb.toString();
    }

    /** 记到 app 的外部目录，方便 adb 直接 grep */
    static void log(Context ctx, String msg) {
        android.util.Log.i(TAG, msg);
        try {
            File dir = ctx.getExternalFilesDir(null);
            if (dir == null) return;
            if (!dir.exists()) dir.mkdirs();
            File f = new File(dir, "boot.log");
            if (f.length() > 256 * 1024) f.delete();
            try (FileWriter w = new FileWriter(f, true)) {
                w.write(new java.text.SimpleDateFormat("MM-dd HH:mm:ss",
                        java.util.Locale.US).format(new java.util.Date())
                        + "  " + msg + "\n");
            }
        } catch (Throwable ignored) { }
    }
}
