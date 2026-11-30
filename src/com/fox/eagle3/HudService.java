package com.fox.eagle3;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.PendingIntent;
import android.app.NotificationManager;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Binder;
import android.os.Parcel;
import android.content.ComponentName;
import java.io.File;
import java.util.ArrayList;
import android.content.ServiceConnection;
import android.os.Looper;
import android.util.Log;
import android.view.Display;
import android.view.Gravity;
import android.view.WindowManager;

import java.util.List;

/**
 * Eagle3 HUD 服务。
 *
 * 数据层：高德车机版广播（AUTONAVI_STANDARD_BROADCAST_SEND / KEY_TYPE 10001）
 *         + GPS（车标位置与朝向）
 * 路线层：本地路网 + Dijkstra（assets/roads.json），不联网
 * 呈现层：HudView 全屏铺到 1000×400 副屏
 */
public class HudService extends Service implements LocationListener {

    private static final String TAG = "Eagle3";
    private static final String AMAP_ACTION = "AUTONAVI_STANDARD_BROADCAST_SEND";
    /** 高德/元境的接收端 action —— 往这里发 KEY_TYPE 就是"查询" */
    private static final String AMAP_RECV = "AUTONAVI_STANDARD_BROADCAST_RECV";

    private Handler main = new Handler(Looper.getMainLooper());
    private RoadNet net = new RoadNet();
    private HudView view;
    private WindowManager wm;
    private Display hudDisplay;
    private WindowManager.LayoutParams lp;          // 保留引用，便于动态改尺寸/位置

    // ── v11 原生通道：元境鹰眼小地图直接渲染到副屏（无需注入 / root / 地图包）
    volatile boolean nativeMode = false;
    volatile boolean nativeFill = true;
    volatile boolean nativeEagle = true;
    volatile boolean nativePass = true;         // 直通：原样显示元境渲染的完整地图
    private NativeMapView nativeView;
    private WindowManager.LayoutParams nativeLp;

    // ── 可调窗口配置（副屏 1000×400，默认四分之一大小）
    static final String PREFS = "eagle3cfg";
    volatile int winW = 500, winH = 200, winX = 250, winY = 100;

    private final Object routeLock = new Object();
    private volatile double destLat, destLng;         // 已转 WGS-84
    private volatile boolean routeBusy = false;
    private volatile long lastRouteKey = 0;
    private volatile long lastRouteTryMs = 0;
    private volatile boolean simMode = false;   // 虚拟行驶（调参/演示用，不产生真实位移）
    private int dbgCount = 0;
    private volatile long lastGuidanceMs = 0;
    /** 退出导航的时刻：用来拒绝高德退出后仍持续发送的空引导广播 */
    private volatile long navEndedMs = 0;
    /**
     * 画线专用单线程。
     *
     * 原来每次重算都 new Thread() —— 广播每秒 1~5 条，节流后约 4 次/秒，
     * 一秒创建四个线程跑几十毫秒的短任务再销毁。线程创建开销 + Thread/Runnable
     * 反复分配，GC 抖动明显，越用越卡。
     * 换成常驻单线程，任务排队执行，稳定零分配。
     */
    private java.util.concurrent.ExecutorService routeExec;
    /**
     * 旧 A* 算路路径的开关。
     * 现在是 false —— 绿线只读高德广播，不用本地算路。
     * 保留代码只为对照排查，正常运行时这段不会执行。
     */
    private static final boolean USE_ASTAR = false;
    /** true = 绿线只用高德广播构造（不查路网、不算路）；false = 回退旧 A* 路径，用于对照排查 */
    private static final boolean USE_GUIDE_ONLY = true;
    /**
     * 穿路口延伸开关。
     * 2026-10-31 关闭（用户要求）：延伸段是用「转向推出来的方向」去路网上接路，
     * 一旦接错，整条线看起来就"对不上"，连带前面准的部分也失去信任。
     * 现在绿线只画高德真正指到的那一段，到路口就停。
     */
    private static final boolean USE_CONTINUE = false;
    private volatile long lastRoadsMs = 0;
    private volatile double lastRoadsLat = 1e9, lastRoadsLng = 1e9;

    // ── 跟随算路状态（v4.1：从「事件触发」改成「持续跟随」）
    private volatile long lastRouteOkMs = 0;          // 上次算路成功时刻
    private volatile double lastRouteFromLat = 1e9, lastRouteFromLng = 1e9;
    private volatile double lastRouteRemainM = -1;    // 上一次的剩余里程，用于识别高德重算
    private volatile int lastRouteAllM = 0;           // 上一次的总里程，用于识别重新规划
    private volatile long reverseUntil = 0;           // 倒车判定有效期
    private volatile long lastGpsLogMs = 0;
    private int guideDumpCount = 0;
    private double lastMoveBrg = -1;      // 上一次位移方向
    private int moveBrgStable = 0;        // 连续几次位移方向一致
    private long lastBeatKey = Long.MIN_VALUE;   // 高德指示指纹（停车时用于判断是否需要重算）

    // ── 滚动转向骨架
    // 高德每次只广播两步，但「已行驶里程 + 剩余距离」是绝对量：
    // 车往前开，已行驶增加多少、剩余就减少多少，动作点的绝对里程是稳定的。
    // 于是边走边记，几步之后就攒出一条越来越长的转向序列 —— 这才是「拿高德所有转向」的正确姿势。
    private final java.util.TreeMap<Integer, Integer> skeleton = new java.util.TreeMap<>();
    private int skelAllDis = -1;
    private volatile int[] skTurn = null;
    private volatile double[] skDist = null;
    /** 车一动就重算的最小间隔 */
    private static final long ROUTE_MIN_GAP_MS = 900;
    /** 多久没重算就强制重算一次 */
    private static final long ROUTE_STALE_MS = 5000;
    /** 移动多少米重算一次 */
    private static final double ROUTE_MOVE_M = 30;

    private boolean running = false;
    /** 城市/地图包检测只在首次定位后跑一次 */
    private boolean cityChecked = false;
    private static final String CH_MAP = "eagle3_map";

    @Override
    public void onCreate() {
        super.onCreate();
        routeExec = java.util.concurrent.Executors.newSingleThreadExecutor();
        createChannel();
        startForeground(1, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION);

        // 服务每次启动都确认一次「USB 调试」开关：重启后被复位时靠这个拉回 adbd，
        // 否则 app 拿不到 root，注入和路线全断（不动系统分区的唯一办法）。
        BootReceiver.ensureAdbEnabled(this);

        // ★ 服务内也盯 adbd：判据是「5555 有没有在听」，不是「开关是不是 1」。
        //   本车实测开关一直是 1，但 adbd 开机后会被 stop adbd 杀掉 —— 只看开关会漏。
        //   开机后 10 分钟内每 40 秒查一次，死了就强制 0→1 切换把它拉回来。
        new Thread(new Runnable() {
            @Override public void run() {
                for (int i = 0; i < 15; i++) {
                    try { Thread.sleep(40000L); } catch (InterruptedException e) { return; }
                    if (!BootReceiver.isAdbTcpUp()) {
                        flog(HudService.this, "★5555 未监听 → 服务看门狗强制重配（第 " + (i + 1) + " 次复查）");
                        BootReceiver.ensureAdbdAlive(HudService.this);
                    }
                }
            }
        }, "adb-watchdog").start();

        // ★ 防重入：服务被重复拉起时 onCreate 会跑到第二次（装完包立刻 am start、
        //   开机广播和手动启动撞一起都会）。这里先把上一层的窗口摘掉再建新的，
        //   否则副屏上会叠两层 HUD —— 上层若路网还没载完就是纯黑底，
        //   正好把下层的白路网整块盖住，表现就是「突然没路网了」。
        try { if (wm != null && view != null) wm.removeViewImmediate(view); } catch (Throwable ignored) { }
        try { if (wm != null && nativeView != null) wm.removeViewImmediate(nativeView); } catch (Throwable ignored) { }
        view = null;
        nativeView = null;

        view = new HudView(this);
        showOnHud();          // nativeMode 在这里由 loadConfig() 决定

        if (!nativeMode) {
            // 自绘模式才需要本地路网（7.9MB / 172 万边）。原生模式下元境自己渲染，加载纯属浪费内存。
            new Thread(new Runnable() {
                @Override public void run() {
                    net.load(HudService.this);
                    // 路网就绪后补刷一次（GPS 可能比路网先到，导致首次刷新被跳过）
                    main.post(new Runnable() {
                        @Override public void run() {
                            if (view.hasFix) {
                                lastRoadsLat = 1e9;      // 强制刷新
                                refreshNearRoads();
                            }
                            requestRoute();              // 路网就绪后补算一次（首次算路可能因未就绪被跳过）
                        }
                    });
                }
            }, "net-load").start();
        } else {
            flog(this, "原生模式：跳过本地路网加载（省内存，位置由元境负责）");
        }

        registerAmap();
        ensureLocationPermission();
        if (!nativeMode) startGps();   // 原生模式位置由元境画，不需要我们的 GPS

        // 手动刷新定位（控制台按钮 / adb shell am broadcast -a com.fox.eagle3.GPSREFRESH）
        try {
            registerReceiver(new BroadcastReceiver() {
                @Override public void onReceive(Context c, Intent it) {
                    flog(HudService.this, "★手动刷新定位");
                    lastGpsRetryMs = 0;
                    view.hasFix = false;      // 强制重新判定，避免继续用旧位置
                    view.fixMs = 0;
                    startGps();
                    view.postInvalidateOnAnimation();
                }
            }, new IntentFilter("com.fox.eagle3.GPSREFRESH"));
        } catch (Throwable ignored) { }

        // 重新注入（控制台按钮 / adb shell am broadcast -a com.fox.eagle3.REINJECT）
        // 场景：frida 掉了、元境重启过、或者长时间没绿线 —— 不用重启 App，点一下重来
        try {
            registerReceiver(new BroadcastReceiver() {
                @Override public void onReceive(Context c, Intent it) {
                    flog(HudService.this, "★手动重新注入");
                    injected = false;
                    injectTry = 0;
                    if (view != null) view.diagText = null;
                    new Thread(new Runnable() {
                        @Override public void run() {
                            LocalAdb.shell("pkill -f fi64");
                            try { Thread.sleep(800); } catch (Throwable ignored) { }
                            doInject();
                        }
                    }, "reinject").start();
                }
            }, new IntentFilter("com.fox.eagle3.REINJECT"));
        } catch (Throwable ignored) { }

        // 控制台：adb shell am broadcast -a com.fox.eagle3.PANEL
        try {
            registerReceiver(new BroadcastReceiver() {
                @Override public void onReceive(Context c, Intent it) {
                    ControlPanel.toggle(HudService.this);
                }
            }, new IntentFilter("com.fox.eagle3.PANEL"));
        } catch (Throwable ignored) { }

        // 演示模式开关：adb shell am broadcast -a com.fox.eagle3.DEMO --ez on true
        try {
            registerReceiver(new BroadcastReceiver() {
                @Override public void onReceive(Context c, Intent it) {
                    if (it.getBooleanExtra("on", true)) startDemo();
                    else stopDemo();
                }
            }, new IntentFilter("com.fox.eagle3.DEMO"));
        } catch (Throwable ignored) { }

        // 窗口配置：adb shell am broadcast -a com.fox.eagle3.CONFIG --ei w 500 --ei h 200 --ei x 0 --ei y 0 --ef view 450
        try {
            registerReceiver(new BroadcastReceiver() {
                @Override public void onReceive(Context c, Intent it) {
                    android.content.SharedPreferences.Editor e =
                            getSharedPreferences(PREFS, MODE_PRIVATE).edit();
                    if (it.hasExtra("w")) e.putInt("w", it.getIntExtra("w", 500));
                    if (it.hasExtra("h")) e.putInt("h", it.getIntExtra("h", 200));
                    if (it.hasExtra("x")) e.putInt("x", it.getIntExtra("x", 250));
                    if (it.hasExtra("y")) e.putInt("y", it.getIntExtra("y", 100));
                    if (it.hasExtra("view")) e.putFloat("view", it.getFloatExtra("view", 450f));
                    if (it.hasExtra("tilt")) e.putFloat("tilt", it.getFloatExtra("tilt", 0.8f));
                    if (it.hasExtra("heading")) e.putFloat("heading", it.getFloatExtra("heading", -1f));
                    if (it.hasExtra("compact")) e.putBoolean("compact", it.getBooleanExtra("compact", true));
                    // 转向箭头窗口位置微调：am broadcast -a com.fox.eagle3.CONFIG --ei tx 840 --ei ty 20
                    // 转向箭帽参数：必须同时写进 prefs —— 末尾 applyConfig() 会 loadConfig()
                    // 从 prefs 重新读一遍，只改静态字段会被立刻覆盖（之前 adb 调参不生效就是这个）
                    if (it.hasExtra("arrow_size")) {
                        float v = Math.max(0.3f, Math.min(3f, it.getFloatExtra("arrow_size", 1.25f)));
                        TurnArrowView.SIZE_SCALE = v;
                        e.putFloat("arrow_size", v);
                    }
                    if (it.hasExtra("arrow_tilt")) {
                        float v = Math.max(0f, Math.min(0.45f, it.getFloatExtra("arrow_tilt", 0.12f)));
                        TurnArrowView.SLOPE = v;
                        e.putFloat("arrow_tilt", v);
                    }
                    if (it.hasExtra("arrow_show_m")) {
                        int v = Math.max(0, Math.min(1000, it.getIntExtra("arrow_show_m", 200)));
                        TurnArrowView.SHOW_M = v;
                        e.putInt("arrow_show_m", v);
                    }
                    if (it.hasExtra("arrow_speed")) {
                        float v = Math.max(0.2f, Math.min(2f, it.getFloatExtra("arrow_speed", 0.5f)));
                        TurnArrowView.SPEED = v;
                        e.putFloat("arrow_speed", v);
                    }
                    if (it.hasExtra("slight_deg")) {
                        int v = Math.max(10, Math.min(75, it.getIntExtra("slight_deg", 30)));
                        TurnArrowView.SLIGHT_DEG = v;
                        e.putInt("slight_deg", v);
                    }
                    if (it.hasExtra("tx") || it.hasExtra("ty")) {
                        moveTurnPanel(it.getIntExtra("tx", -1), it.getIntExtra("ty", -1));
                    }
                    boolean modeChanged = it.hasExtra("native_mode")
                            && it.getBooleanExtra("native_mode", true) != nativeMode;
                    if (it.hasExtra("native_mode")) e.putBoolean("native_mode", it.getBooleanExtra("native_mode", true));
                    if (it.hasExtra("native_fill")) e.putBoolean("native_fill", it.getBooleanExtra("native_fill", true));
                    if (it.hasExtra("native_eagle")) e.putBoolean("native_eagle", it.getBooleanExtra("native_eagle", true));
                    if (it.hasExtra("native_pass")) {
                        nativePass = it.getBooleanExtra("native_pass", true);
                        e.putBoolean("native_pass", nativePass);
                        if (nativeView != null) nativeView.setPassthrough(nativePass);
                    }
                    e.apply();
                    if (modeChanged) restartService(); else applyConfig();
                }
            }, new IntentFilter("com.fox.eagle3.CONFIG"));
        } catch (Throwable ignored) { }


        // 虚拟行驶：adb shell am broadcast -a com.fox.eagle3.SIMDRIVE --ez on true
        try {
            registerReceiver(new BroadcastReceiver() {
                @Override public void onReceive(Context c, Intent it) {
                    boolean on = it.getBooleanExtra("on", true);
                    if (on) startSimDrive(); else stopSimDrive();
                }
            }, new IntentFilter("com.fox.eagle3.SIMDRIVE"));
        } catch (Throwable ignored) { }
        // 自动注入：开机后自己走本机 adb → root → frida 注入元境 → route.json
        // 不需要 Mac、不需要手动 adb、不需要 su 密码
        scheduleAutoInject();

        startRouteSync();
        // ★ 只用高德：元境的自动注入默认关闭（它的 route*.json 会干扰判断）
        if (!AMAP_ONLY) startInjectWatchdog();
        startAmapInject();
        main.postDelayed(navWatchdog, 1000);
        // ★ 常驻悬浮球：开机/重启后不用再点 app 图标，点球即可开控制台
        main.postDelayed(new Runnable() {
            @Override public void run() { ControlPanel.ensureBall(HudService.this); }
        }, 2500);
        // 远程执行一条 root shell：adb shell am broadcast -a com.fox.eagle3.ADB --es cmd "ls /data"
        try {
            registerReceiver(new BroadcastReceiver() {
                @Override public void onReceive(Context c, Intent it) {
                    final String cmd = it.getStringExtra("cmd");
                    if (cmd == null) return;
                    new Thread(new Runnable() {
                        @Override public void run() {
                            LocalAdb.Result r = LocalAdb.shell(cmd);
                            flog(HudService.this, "adb命令[" + cmd + "] -> " + r);
                        }
                    }, "adb-cmd").start();
                }
            }, new IntentFilter("com.fox.eagle3.ADB"));
        } catch (Throwable ignored) { }
        Log.i(TAG, "service started");
        flog(this, "════ Eagle3 v14 启动（高德 native 路线）════");
    }

    // ══════════════════════════════ 自动注入（本机 adb → root → frida → route.json）

    private int injectTry = 0;
    private volatile boolean injected = false;
    /** 当前 fi64 挂着的元境 PID：元境重启后 PID 变，据此判断要不要重注入 */
    private volatile int hookedPid = 0;

    /**
     * route.json 同步。
     *
     * frida 写的是 /data/local/tmp/route.json，那个目录的 SELinux 标签是 shell_data_file，
     * 普通应用（untrusted_app）读不到 —— 现象就是「frida 明明写成功了，app 一直画广播的 6 点线」。
     * 这里用本机 root shell 把它搬进 app 私有目录，pickRouteFile() 第二个路径即可命中。
     */
    private Thread routeSyncThread;
    private volatile long syncedMtime = 0;

    private void startRouteSync() {
        if (routeSyncThread != null) return;
        routeSyncThread = new Thread(new Runnable() {
            @Override public void run() {
                int fails = 0;
                while (running) {
                    try {
                        // ★★ 一次 shell 拿全部候选文件的「大小 + mtime」。
                        //   以前只盯 route.json —— 但元境写哪个文件是不固定的：
                        //   同一次导航里 setRouteInfo/getPathWrap 可能什么都不给（route.json = 0 字节），
                        //   真正的全程路线落在 route_add.json / route_plan.json。
                        //   结果就是「frida 明明抓到了，app 却永远只有一小截绿线」。
                        LocalAdb.Result st = LocalAdb.shell(
                                "for n in gbl_route route route_add route_plan route_wrap; do "
                              + "p=/data/local/tmp/$n.json; "
                              + "[ -f $p ] && echo \"$n $(stat -c %s $p) $(stat -c %Y $p)\"; "
                              + "done 2>/dev/null");
                        String out = st.out == null ? "" : st.out;
                        // ★ 优先级：gbl_route（高德 native 真值，402 点全程）最高。
                        //   它是从 RoutePathLayer::AddRouteItem 的 int32 坐标数组里直接抠出来的，
                        //   跟高德屏幕上画的是同一条线，不存在"猜路"的问题。
                        //   只有它不存在时才退回元境那几个文件。
                        String pick = "";
                        long sig = 0;
                        boolean gblExists = false;
                        for (String ln : out.split("\n")) {
                            String[] c = ln.trim().split("\\s+");
                            if (c.length < 3 || !"gbl_route".equals(c[0])) continue;
                            gblExists = true;
                            try {
                                long sz = Long.parseLong(c[1]);
                                long mt = Long.parseLong(c[2]);
                                if (sz > 400) { pick = "gbl_route"; sig = mt * 100000L + sz; }
                            } catch (Throwable ignored) { }
                        }
                        // 次选：体积最大且 > 400 字节（片段路线都很小，全程路线几千字节）
                        // ★ 但高德文件存在却还是空的时候不许退回元境：
                        //   那样会拿 24 小时前的旧路线去画（实测日志「早 87382 秒」）。
                        if (pick.isEmpty() && !gblExists) {
                            long bestSz = 400;
                            for (String ln : out.split("\n")) {
                                String[] c = ln.trim().split("\\s+");
                                if (c.length < 3) continue;
                                try {
                                    long sz = Long.parseLong(c[1]);
                                    long mt = Long.parseLong(c[2]);
                                    if (sz > bestSz) { bestSz = sz; pick = c[0]; sig = mt * 100000L + sz; }
                                } catch (Throwable ignored) { }
                            }
                        }
                        if (!pick.isEmpty()) {
                            fails = 0;
                            if (sig != syncedMtime) {
                                LocalAdb.Result c = LocalAdb.shell("cat /data/local/tmp/" + pick + ".json");
                                if (c.ok && c.out != null && c.out.length() > 400
                                        && c.out.contains("\"pts\"")) {
                                    // 先写临时文件再改名，避免 app 读到写了一半的 JSON
                                    java.io.File dst = new java.io.File(getFilesDir(), "route.json");
                                    java.io.File tmp = new java.io.File(getFilesDir(), "route.json.tmp");
                                    java.io.FileOutputStream fo =
                                            new java.io.FileOutputStream(tmp, false);
                                    fo.write(c.out.getBytes("UTF-8"));
                                    fo.close();
                                    if (dst.exists()) dst.delete();
                                    if (!tmp.renameTo(dst)) {
                                        // 改名失败（极少数机型）就退回复制
                                        java.io.FileOutputStream f2 =
                                                new java.io.FileOutputStream(dst, false);
                                        f2.write(c.out.getBytes("UTF-8"));
                                        f2.close();
                                        tmp.delete();
                                    }
                                    syncedMtime = sig;
                                    flog(HudService.this, "路线已同步: " + pick + ".json "
                                            + c.out.length() + " 字节 → app 目录");
                                }
                            }
                        } else {
                            fails++;
                        }
                    } catch (Throwable ignored) { fails++; }
                    try {
                        // adbd 不可用时别每 3 秒都去撞（每次都等连接超时）
                        Thread.sleep(fails > 2 ? 15000L : 3000L);
                    } catch (Throwable ignored) { }
                }
            }
        }, "route-sync");
        routeSyncThread.setDaemon(true);
        routeSyncThread.start();
    }


    /**
     * 注入看门狗：元境重启后 PID 会变，fi64 挂在旧进程上就再也不会被调用 ——
     * 表现就是「重新导航也没有完整绿线」。每 30 秒核对一次，发现不一致就自动重注入。
     */
    // ══════════════════════════ 高德路线自动注入
    //
    // 高德的路线几何只在「建路那一刻」往 native 层塞一次
    // （bl::RoutePathLayer::AddRouteItem），之后无论拖地图、切全览都不会再调。
    // 所以必须「提前挂好」：高德进程一起来就注入 gbl_extract.js，等用户点导航。
    //
    // 注入器是 fi64（/data/local/tmp/fi64），attach 后常驻，
    // 把路线写成 /data/local/tmp/gbl_route.json，再由 startRouteSync() 搬进私有目录。

    private volatile int hookedAmapPid = 0;
    private volatile long lastAmapInjectMs = 0;
    private volatile boolean amapHookOk = false;
    /** true = 只从高德取路线，不再自动注入元境 */
    private static final boolean AMAP_ONLY = true;

    private void startAmapInject() {
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                deployGblScript();
                while (running) {
                    try {
                        LocalAdb.Result r = LocalAdb.shell("pidof com.autonavi.amapauto");
                        int pid = 0;
                        String s = r.out == null ? "" : r.out.trim().replaceAll("[^0-9]", " ");
                        for (String p : s.split("\\s+")) {
                            if (p.isEmpty()) continue;
                            try { pid = Integer.parseInt(p); } catch (Throwable ignored) { }
                            if (pid > 0) break;
                        }
                        if (pid == 0) {
                            hookedAmapPid = 0;
                            amapHookOk = false;
                        } else if (pid != hookedAmapPid) {
                            if (System.currentTimeMillis() - lastAmapInjectMs > 8000L) {
                                doAmapInject(pid);
                            }
                        } else if (!amapHookOk) {
                            // 用脚本心跳判断 agent 是否真活着（fi64 加载完会退出，
                            // 只看 gblext.log 里那句 EXTRACT_READY 会误判成"钩子就绪"）
                            LocalAdb.Result lg = LocalAdb.shell(
                                    "cat /data/local/tmp/gbl_alive.txt 2>/dev/null");
                            long beat = 0;
                            try {
                                beat = Long.parseLong(lg.out == null ? "" : lg.out.trim());
                            } catch (Throwable ignored) { }
                            if (beat > 0 && System.currentTimeMillis() - beat < 20000L) {
                                amapHookOk = true;
                                flog(HudService.this, "高德钩子就绪 pid=" + pid);
                            } else if (System.currentTimeMillis() - lastAmapInjectMs > 20000L) {
                                hookedAmapPid = 0;
                            }
                        }
                    } catch (Throwable ignored) { }
                    try { Thread.sleep(5000L); } catch (Throwable ignored) { }
                }
            }
        }, "amap-inject");
        t.setDaemon(true);
        t.start();
    }

    /** 把 assets 里的注入脚本搬到 /data/local/tmp（SELinux 下只有 root 放得进去） */
    private void deployGblScript() {
        try {
            java.io.File dst = new java.io.File(getFilesDir(), "gbl_extract.js");
            java.io.InputStream in = getAssets().open("gbl_extract.js");
            java.io.FileOutputStream out = new java.io.FileOutputStream(dst, false);
            byte[] b = new byte[8192];
            int n;
            while ((n = in.read(b)) > 0) out.write(b, 0, n);
            out.close();
            in.close();
            LocalAdb.Result r = LocalAdb.shell(
                    "cp " + dst.getAbsolutePath() + " /data/local/tmp/gbl_extract.js; "
                  + "chmod 644 /data/local/tmp/gbl_extract.js; "
                  + "touch /data/local/tmp/gbl_route.json /data/local/tmp/gbl_alive.txt; "
                  + "chmod 666 /data/local/tmp/gbl_route.json /data/local/tmp/gbl_alive.txt; "
                  + "[ -x /data/local/tmp/fi64 ] && echo FI64_OK || echo FI64_MISS");
            flog(this, "注入脚本已部署: " + (r.out == null ? "" : r.out.trim()));
        } catch (Throwable t) {
            flog(this, "注入脚本部署失败: " + t);
        }
    }

    private void doAmapInject(int pid) {
        lastAmapInjectMs = System.currentTimeMillis();
        hookedAmapPid = pid;
        amapHookOk = false;
        try {
            // 分三条发：一条长命令里塞 $(pgrep) 实测会被吞掉，整条都不执行
            LocalAdb.shell("killall fi64");
            LocalAdb.shell(": > /data/local/tmp/gblext.log; : > /data/local/tmp/gbl_route.json; "
                    + ": > /data/local/tmp/gbl_alive.txt; "
                    + "chmod 666 /data/local/tmp/gblext.log /data/local/tmp/gbl_route.json "
                    + "/data/local/tmp/gbl_alive.txt");
            LocalAdb.Result r = LocalAdb.shell(
                    "setsid nohup /data/local/tmp/fi64 -e -p " + pid
                  + " -s /data/local/tmp/gbl_extract.js"
                  + " > /data/local/tmp/gblext.log 2>&1 < /dev/null & sleep 3; echo GO");
            flog(this, "高德注入 → pid=" + pid + " " + (r.out == null ? "" : r.out.trim()));
        } catch (Throwable t) {
            flog(this, "高德注入异常: " + t);
        }
    }

    private void startInjectWatchdog() {
        main.postDelayed(new Runnable() {
            @Override public void run() {
                try {
                    if (!nativeMode) {
                        LocalAdb.Result r = LocalAdb.shell("pidof com.baic.icc.bmap");
                        String t = r.out == null ? "" : r.out.trim().replaceAll("[^0-9 ]", "");
                        int pid = 0;
                        try { if (!t.isEmpty()) pid = Integer.parseInt(t.split(" ")[0]); } catch (Throwable ignored) { }
                        boolean fi = false;
                        try {
                            LocalAdb.Result f = LocalAdb.shell("pgrep -f fi64");
                            fi = f.out != null && f.out.trim().length() > 0;
                        } catch (Throwable ignored) { }
                        if (pid > 0 && (!fi || pid != hookedPid)) {
                            flog(HudService.this, "注入看门狗: 元境 pid=" + pid + " hooked=" + hookedPid
                                    + " fi64=" + fi + " → 重新注入");
                            injected = false;
                            injectTry = 0;
                            doInject();
                        }
                    }
                } catch (Throwable ignored) { }
                main.postDelayed(this, 30000);
            }
        }, 30000);
    }


    /** 开机 12 秒后开始尝试，失败每 20 秒重试（元境可能比我们起得晚） */
    private void scheduleAutoInject() {
        main.postDelayed(new Runnable() {
            @Override public void run() {
                if (injected) return;
                doInject();
                injectTry++;
                if (!injected && injectTry < 20) main.postDelayed(this, 10000);
            }
        }, 8000);
    }

    private void doInject() {
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    // 0) 记录「开机后多久 adbd 可用」—— 这是 adbd 是否开机自启的铁证
                    long bootSec = android.os.SystemClock.elapsedRealtime() / 1000L;
                    // 0) adbd 重启后是 shell 身份，先自己提成 root（等价 adb root）
                    if (!LocalAdb.isRoot()) {
                        flog(HudService.this, "自动注入: adbd 非 root，发送 root: 提权");
                        LocalAdb.makeRoot();
                        Thread.sleep(4500);
                        if (!LocalAdb.isRoot()) {
                            flog(HudService.this, "自动注入: 提权失败，本次放弃");
                            if (view != null) view.diagText = "ADB 提权失败";
                            if (view != null) view.diagText = "ADB 提权失败";
                            return;
                        }
                        flog(HudService.this, "自动注入: 已提升为 root（开机后 " + bootSec + " 秒 adbd 可用）");
                    }
                    // ★ 只有 fi64 正在 hook「当前」元境 PID 才算注入有效。
                    //   之前只看进程存在：元境重启后 PID 变了，fi64 还挂着老进程 →
                    //   每次都"已在运行，跳过" → 永远注入不上 → 绿线拿不到数据。
                    LocalAdb.Result pidR = LocalAdb.shell("pidof com.baic.icc.bmap");
                    String bmapPid = pidR.out == null ? "" : pidR.out.trim().replaceAll("\\s+", " ");
                    if (bmapPid.isEmpty()) {
                        flog(HudService.this, "自动注入: 元境未启动，稍后重试");
                        return;
                    }
                    bmapPid = bmapPid.split(" ")[0];
                    LocalAdb.Result ex = LocalAdb.shell("ps -A -o PID,ARGS | grep fi64 | grep -v grep");
                    if (ex.out != null && ex.out.contains("fi64") && ex.out.contains("-p " + bmapPid)) {
                        injected = true;
                        flog(HudService.this, "自动注入: 已 hook 元境 " + bmapPid + "，跳过");
                        return;
                    }
                    if (ex.out != null && ex.out.contains("fi64")) {
                        flog(HudService.this, "自动注入: fi64 没 hook 当前元境(" + bmapPid + ")，杀掉重注");
                        LocalAdb.shell("pkill -f fi64");
                        Thread.sleep(600);
                    }
                    LocalAdb.Result chk = LocalAdb.shell("ls /data/local/tmp/fi64 2>/dev/null");
                    if (!chk.ok || !chk.out.contains("fi64")) {
                        flog(HudService.this, "自动注入: 本机 adb 不可用 / 缺 fi64 -> " + chk);
                        if (view != null) view.diagText = "ADB 未就绪";
                        if (view != null) view.diagText = "ADB 未就绪";
                        return;
                    }
                    LocalAdb.Result pr = LocalAdb.shell("pidof com.baic.icc.bmap");
                    String pid = pr.out.trim();
                    if (pid.contains(" ")) pid = pid.split("\\s+")[0];
                    if (pid.isEmpty()) {
                        flog(HudService.this, "自动注入: 元境进程未就绪");
                        return;
                    }
                    LocalAdb.Result run = LocalAdb.shell(
                            "rm -f /data/local/tmp/fi.log; setsid nohup /data/local/tmp/fi64 -p "
                                    + pid + " -s /data/local/tmp/eagle_seg.js > /data/local/tmp/fi.log 2>&1 & "
                                    // 关键：shell 立刻退出会把后台子进程一起带走，要撑住 2 秒让 setsid 生效
                                    + "sleep 2; echo launched");
                    Thread.sleep(3500);
                    LocalAdb.Result lg = LocalAdb.shell("cat /data/local/tmp/fi.log");
                    flog(HudService.this, "★自动注入 pid=" + pid + " run=" + run.ok
                            + " log=" + lg.out.trim());
                    if (lg.out.contains("hook ok")) {
                        injected = true;
                        try { hookedPid = Integer.parseInt(pid.trim()); } catch (Throwable ignored) { }
                        if (view != null) view.diagText = null;
                        flog(HudService.this, "★注入成功 pid=" + pid + "，导航时 setRouteInfo 会写 route.json");
                    }
                } catch (Throwable t) {
                    flog(HudService.this, "自动注入异常: " + t);
                }
            }
        }, "auto-inject").start();
    }

    /**
     * 大号转向箭头窗口。
     *
     * 为什么要单独开一个窗口：放在地图窗口里面画，箭头必然压在绿线上；
     * 用户明确要求"放到路线图上面，不要和路线图重合"。独立窗口可以摆在地图外面，
     * 而且不参与地图的裁剪和缩放。
     */
    private TurnArrowView turnView = null;
    private WindowManager.LayoutParams turnLp = null;
    private static final int TURN_W = 1000;
    private static final int TURN_H = 196;

    private void showTurnPanel(Context dc) {
        try {
            turnView = new TurnArrowView(dc);
            turnLp = new WindowManager.LayoutParams(
                    TURN_W, TURN_H,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                            | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                            | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                    PixelFormat.TRANSLUCENT);
            turnLp.gravity = Gravity.TOP | Gravity.START;

            int dw = hudDisplay.getWidth();
            int cfgX = getSharedPreferences(PREFS, MODE_PRIVATE).getInt("turn_x", -1);
            int cfgY = getSharedPreferences(PREFS, MODE_PRIVATE).getInt("turn_y", -1);
            if (cfgX >= 0 || cfgY >= 0) {
                turnLp.x = cfgX >= 0 ? cfgX : 0;
                turnLp.y = cfgY >= 0 ? cfgY : 0;
            } else {
                syncTurnPanelPos(dw);
            }

            wm.addView(turnView, turnLp);
            flog(this, "转向箭头窗口 " + TURN_W + "x" + TURN_H
                    + " @" + turnLp.x + "," + turnLp.y);
        } catch (Throwable t) {
            Log.e(TAG, "转向箭头窗口失败", t);
        }
    }

    /** 引导广播里把转向同步给箭头窗口 */
    private void pushTurnPanel() {
        if (turnView == null || view == null) return;
        turnView.setTurn(view.turnIcon, view.segRemainM, view.navActive, view.turnRaw);
    }

    /** 挪箭头窗口（传 -1 表示这一维不动） */
    private void moveTurnPanel(int x, int y) {
        if (turnLp == null) return;
        if (x >= 0) turnLp.x = x;
        if (y >= 0) turnLp.y = y;
        try {
            wm.updateViewLayout(turnView, turnLp);
            getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                    .putInt("turn_x", turnLp.x).putInt("turn_y", turnLp.y).apply();
            flog(this, "转向箭头移到 @" + turnLp.x + "," + turnLp.y);
        } catch (Throwable t) {
            Log.e(TAG, "移动转向箭头失败", t);
        }
    }

    /** 模式切换需要重建副屏 View —— 走一次完整的服务重启 */
    private void restartService() {
        main.post(new Runnable() {
            @Override public void run() {
                stopSelf();
                startService(new Intent(HudService.this, HudService.class));
            }
        });
    }

    // ══════════════════════════════ 副屏显示

    private void showOnHud() {
        DisplayManager dm = (DisplayManager) getSystemService(DISPLAY_SERVICE);
        Display[] all = dm.getDisplays();
        hudDisplay = null;
        for (Display d : all) {
            Log.i(TAG, "display id=" + d.getDisplayId() + " " + d.getWidth() + "x" + d.getHeight()
                    + " name=" + d.getName());
            if (d.getDisplayId() != Display.DEFAULT_DISPLAY
                    && d.getWidth() >= 800 && d.getHeight() >= 300 && d.getHeight() < 700) {
                hudDisplay = d;                     // 1000×400 副屏
            }
        }
        if (hudDisplay == null) { Log.e(TAG, "未找到 HUD 副屏"); return; }

        loadConfig();

        Context dc = createDisplayContext(hudDisplay);
        wm = (WindowManager) dc.getSystemService(WINDOW_SERVICE);
        if (nativeMode) { showNativeOnHud(dc); return; }

        lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                        // 悬浮窗默认走软件渲染，几百条路的 drawPath 全靠 CPU。
                        // 开硬件加速让 GPU 参与合成，帧率能明显上去。
                        | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.START;
        applyToLp();
        try {
            // 注：LAYER_TYPE_HARDWARE 实测帧率提升不明显，却可能带来合成层不稳定，已移除
            wm.addView(view, lp);
            showTurnPanel(dc);          // 大号转向箭头：独立窗口，放在地图之外
            running = true;
            flog(this, "HUD view 已添加 display=" + hudDisplay.getDisplayId()
                    + " 窗口=" + lp.width + "x" + lp.height + " @" + lp.x + "," + lp.y
                    + " 视野=" + HudView.VIEW_METERS + "m 精简=" + HudView.COMPACT);
        } catch (Throwable t) {
            Log.e(TAG, "添加 HUD view 失败", t);
        }
    }

    /**
     * v11 原生模式：在副屏放一个全屏 TextureView，把它的 Surface 交给元境，
     * 由元境自己的高德引擎渲染「鹰眼小地图」（灰底 + 绿色路线 + 白色路网）。
     * 绿线与高德导航 100% 一致，车头朝上由元境处理，全国通用且开机自愈。
     */
    private void showNativeOnHud(Context dc) {
        int dw = hudDisplay.getWidth();
        int dh = hudDisplay.getHeight();
        nativeView = new NativeMapView(dc);
        nativeView.setFill(nativeFill);
        nativeView.setEagle(nativeEagle);
        nativeView.setViewParams(HudView.VIEW_METERS, HudView.TILT);
        nativeView.setDaySource(isDaySource());
        nativeView.setPassthrough(nativePass);
        nativeLp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                        | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                PixelFormat.TRANSLUCENT);
        nativeLp.gravity = Gravity.TOP | Gravity.START;
        applyNativeLp();
        try {
            wm.addView(nativeView, nativeLp);
            running = true;
            flog(this, "════ Eagle3 v11 原生模式 ════ display=" + hudDisplay.getDisplayId()
                    + " 副屏=" + dw + "x" + dh
                    + " 窗口=" + nativeLp.width + "x" + nativeLp.height
                    + " @" + nativeLp.x + "," + nativeLp.y
                    + " 缓冲=" + NativeMapView.BUF_W + "x" + NativeMapView.BUF_H
                    + " 铺满=" + nativeFill + " eagle=" + nativeEagle);
        } catch (Throwable t) {
            Log.e(TAG, "添加原生地图 view 失败", t);
        }
    }

    /** 元境白天是白底、夜里是深底，两套取色规则；native_day: 0=按时段自动 1=白天 2=夜间 */
    private boolean isDaySource() {
        int mode = getSharedPreferences(PREFS, MODE_PRIVATE).getInt("native_day", 0);
        if (mode == 1) return true;
        if (mode == 2) return false;
        int h = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY);
        return h >= 6 && h < 18;
    }

    /** 原生模式的窗口尺寸/位置（与控制台滑块联动） */
    private void applyNativeLp() {
        if (nativeLp == null) return;
        int dw = hudDisplay == null ? 1000 : hudDisplay.getWidth();
        int dh = hudDisplay == null ? 400 : hudDisplay.getHeight();
        nativeLp.width = Math.max(200, Math.min(winW, dw));
        nativeLp.height = Math.max(120, Math.min(winH, dh));
        nativeLp.x = Math.max(0, Math.min(winX, dw - nativeLp.width));
        nativeLp.y = Math.max(0, Math.min(winY, dh - nativeLp.height));
    }

    /** 把当前配置写进 LayoutParams */
    private void applyToLp() {
        int dw = hudDisplay == null ? 1000 : hudDisplay.getWidth();
        int dh = hudDisplay == null ? 400 : hudDisplay.getHeight();
        lp.width = Math.max(120, Math.min(winW, dw));
        lp.height = Math.max(80, Math.min(winH, dh));
        lp.x = Math.max(0, Math.min(winX, dw - lp.width));
        lp.y = Math.max(0, Math.min(winY, dh - lp.height));
        // 地图窗口一被拖动，箭头窗口跟着走，始终保持"在地图上方、不压地图"
        if (turnLp != null && turnView != null && wm != null) {
            boolean custom = getSharedPreferences(PREFS, MODE_PRIVATE).getInt("turn_x", -1) >= 0;
            if (!custom) {
                syncTurnPanelPos(dw);
                try { wm.updateViewLayout(turnView, turnLp); } catch (Throwable ignored) { }
            }
        }
    }

    /** 箭头窗口默认位置：优先地图正上方；上方没空间就退到副屏右上角 */
    private void syncTurnPanelPos(int dw) {
        if (lp == null) return;
        // 面板现在是全宽的：直接铺在副屏顶部，地图在下面，天然不重叠
        turnLp.x = 0;
        turnLp.y = 0;
    }

    /** 重新从 SharedPreferences 读配置并生效 */
    void loadConfig() {
        android.content.SharedPreferences sp = getSharedPreferences(PREFS, MODE_PRIVATE);
        // v11 一次性迁移：老版本存的是自绘小窗（480×200），原生地图要满屏
        if (sp.getInt("cfg_ver", 0) < 11) {
            boolean nat = sp.getBoolean("native_mode", true);
            sp.edit().putInt("cfg_ver", 11)
                    .putInt("w", nat ? 1000 : 500)
                    .putInt("h", nat ? 400 : 200)
                    .putInt("x", nat ? 0 : 250)
                    .putInt("y", nat ? 0 : 100)
                    .apply();
        }
        // v11：默认自绘（v10 观感，绿线靠注入路线）。native_mode=true 可切元境原生通道
        // 原生通道实测：元境给外部屏的只有「北朝上/鹰眼全览」两种视角，没有车头朝上 → 不作为默认
        nativeMode = sp.getBoolean("native_mode", false);
        nativeFill = sp.getBoolean("native_fill", true);
        nativeEagle = sp.getBoolean("native_eagle", true);
        // 直通：原样显示元境渲染的完整地图（黑底路网 + 地名 + 车标）
        nativePass = sp.getBoolean("native_pass", true);
        // 原生地图要铺满副屏，默认全屏；自绘模式保持原来的小窗默认值
        int defW = nativeMode ? 1000 : 500;
        int defH = nativeMode ? 400 : 200;
        winW = sp.getInt("w", defW);
        winH = sp.getInt("h", defH);
        winX = sp.getInt("x", nativeMode ? 0 : 250);
        winY = sp.getInt("y", nativeMode ? 0 : 100);
        HudView.VIEW_METERS = sp.getFloat("view", 450f);
        // 手动车头朝向（停车时 GPS 无方位角，用于校正）
        float manualHd = sp.getFloat("heading", -1f);
        if (manualHd >= 0f && Math.abs(manualHd - view.bearing) > 0.5f) {
            view.bearing = manualHd;
            if (net.loaded && destLat != 0 && view.carLat != 0) requestRoute();   // 朝向变了要重算
        } else if (manualHd < 0f && view.bearing == 0f) {
            // ★ 不要再用上次开机时存的方向（可能是几小时前、甚至另一条路上的 270°）。
            //   宁可从 0 开始等真实数据（GPS 或路线走向），也不要带着错值起步。
            view.bearing = 0f;
        }
        HudView.TILT = sp.getFloat("tilt", 0.8f);
        HudView.COMPACT = sp.getBoolean("compact", true);
        // 转向箭帽的可调项（控制台滑块）
        TurnArrowView.SIZE_SCALE = Math.max(0.3f, Math.min(3f, sp.getFloat("arrow_size", 1.25f)));
        TurnArrowView.SLOPE = Math.max(0f, Math.min(0.45f, sp.getFloat("arrow_tilt", 0.12f)));
        TurnArrowView.SHOW_M = Math.max(0, Math.min(1000, sp.getInt("arrow_show_m", 200)));
        TurnArrowView.SPEED = Math.max(0.2f, Math.min(2f, sp.getFloat("arrow_speed", 0.5f)));
        TurnArrowView.SLIGHT_DEG = Math.max(10, Math.min(75, sp.getInt("slight_deg", 30)));
        flog(this, "配置载入: " + winW + "x" + winH + " @" + winX + "," + winY
                + " view=" + HudView.VIEW_METERS + " tilt=" + HudView.TILT + " compact=" + HudView.COMPACT
                + " 箭帽=" + TurnArrowView.SIZE_SCALE + " 出现=" + TurnArrowView.SHOW_M
                + "m 速度=" + TurnArrowView.SPEED);
    }

    /** 应用配置（尺寸/位置/视野），不重建 View */
    void applyConfig() {
        main.post(new Runnable() {
            @Override public void run() {
                loadConfig();
                if (wm != null && nativeView != null && nativeLp != null) {
                    applyNativeLp();
                    try {
                        wm.updateViewLayout(nativeView, nativeLp);
                        nativeView.setFill(nativeFill);
                        nativeView.setViewParams(HudView.VIEW_METERS, HudView.TILT);
                        nativeView.setDaySource(isDaySource());
                        flog(HudService.this, "原生窗口更新: " + nativeLp.width + "x" + nativeLp.height
                                + " @" + nativeLp.x + "," + nativeLp.y + " 铺满=" + nativeFill
                                + " view=" + HudView.VIEW_METERS + " tilt=" + HudView.TILT);
                    } catch (Throwable t) {
                        flog(HudService.this, "原生窗口更新失败: " + t);
                    }
                }
                if (wm != null && view != null && lp != null) {
                    applyToLp();
                    try { wm.updateViewLayout(view, lp); } catch (Throwable t) { flog(HudService.this, "updateViewLayout 失败: " + t); }
                    flog(HudService.this, "窗口更新: " + lp.width + "x" + lp.height + " @" + lp.x + "," + lp.y
                            + " view=" + HudView.VIEW_METERS);
                }
                lastRoadsLat = 1e9;                 // 视野变了，路网要重取
                refreshNearRoads();
                if (view != null) view.postInvalidate();
            }
        });
    }

    // ══════════════════════════════ 高德广播

    private void registerAmap() {
        IntentFilter f = new IntentFilter(AMAP_ACTION);
        f.setPriority(IntentFilter.SYSTEM_HIGH_PRIORITY);
        try {
            registerReceiver(new BroadcastReceiver() {
                @Override public void onReceive(Context c, Intent it) {
                    try { onAmap(it); } catch (Throwable t) { Log.e(TAG, "onAmap", t); }
                }
            }, f);
            Log.i(TAG, "已注册高德广播");
            startGuidancePoll();
            registerDebugCmd();
        } catch (Throwable t) {
            Log.e(TAG, "注册广播失败", t);
        }
    }

    /**
     * 调试指令通道：adb 发不了 double extra（am broadcast 只有 --ef float），
     * 而高德读的是 getDoubleExtra，所以「模拟导航」这类指令必须由 app 自己发。
     *
     *   adb shell am broadcast -a com.fox.eagle3.CMD --es sim "起经,起纬,终经,终纬,速度"
     *   adb shell am broadcast -a com.fox.eagle3.CMD --ez simstop true
     */
    private void registerDebugCmd() {
        IntentFilter f = new IntentFilter("com.fox.eagle3.CMD");
        try {
            registerReceiver(new BroadcastReceiver() {
                @Override public void onReceive(Context c, Intent it) {
                    try {
                        String sim = it.getStringExtra("sim");
                        if (sim != null) sendSimStart(sim, it.getIntExtra("simtype", 10076));
                        String pr = it.getStringExtra("proto");
                        if (pr != null) {
                            probeProtocol(Integer.parseInt(pr.trim()),
                                    it.getStringExtra("pdata"), it.getStringExtra("paction"));
                        }
                        String pb = it.getStringExtra("probebatch");
                        if (pb != null) probeBatch(pb);
                        int ml = it.getIntExtra("maplevel", -1);
                        if (ml > 0) setExpansionMapLevel(ml);
                        if (it.getBooleanExtra("regcb", false)) registerProtoCallback();
                        if (it.getBooleanExtra("simstop", false)) {
                            Intent i = new Intent(AMAP_RECV);
                            i.putExtra("KEY_TYPE", 10020);
                            sendBroadcast(i);
                            flog(HudService.this, "调试: 已发送 10020 停止模拟导航");
                        }
                    } catch (Throwable t) {
                        flog(HudService.this, "调试指令异常: " + t);
                    }
                }
            }, f);
            flog(this, "调试通道已开: com.fox.eagle3.CMD");
        } catch (Throwable t) {
            Log.e(TAG, "注册调试通道失败", t);
        }
    }

    /**
     * ── 元境内部协议直连（2026-11-02）──────────────────────────────
     *
     * 反编译发现元境有两个对外可 bind 的服务（am startservice 无权限拒绝）：
     *   action "com.kotei.map.IRemoteService"          → protocol.kotei.map.MapProtocolService
     *   action "com.iflytek.autofly.map.jsonprotocol"  → ...protocol.JsonProtocolService
     *
     * 接口 IRemoteService：
     *   transact 1  request(String json, IJsonProtocolReceive cb)
     *   transact 2  registerCallback(IJsonProtocolReceive cb)
     * JSON 体是 JsonProtocolBean：{protocolId, messageType:"request",
     *   requestAuthor:"kotei", versionName:"v_20250320", needResponse:true, data:{...}}
     * protocolId 就是 ProtocolID 那 192 个协议码。
     *
     * 其中 30005 = PROTOCOL_ID_ROUTE_PATH_INFO（路线路径信息）。
     * 如果它能吐点集，就再也不用截图那套了 —— 直接拿高德自己的路线。
     */
    /**
     * 设置「扩展屏」地图层级 —— 这才是控制"显示多少路网"的正确开关。
     * 反编译 com.kotei.protocol.setting.bean.ExpansionScreenMapParaRequestBean（协议 80111）：
     *   externalMapLevel  地图层级（越小范围越大、路网越多）
     *   externalFullView  全览    externalMiniMap 小地图
     * 副作用：元境会重排 viewport，所以发完要重新交一次 Surface 铺回全屏。
     */
    void setExpansionMapLevel(final int level) {
        final String data = "{\"externalEngineId\":6,\"externalMapLevel\":" + level
                + ",\"externalFullView\":0,\"externalMiniMap\":0,\"externalMapMode\":0"
                + ",\"externalDayNightMode\":0,\"externalCrossControl\":0,\"externalConfigMode\":0}";
        flog(this, "设置扩展屏地图层级 level=" + level);
        probeProtocol(80111, data, null);
        main.postDelayed(new Runnable() {
            @Override public void run() {
                if (nativeView != null) {
                    nativeView.rebind();
                    flog(HudService.this, "已重交 Surface，恢复全屏（level=" + level + "）");
                }
            }
        }, 1200);
    }

    private void probeProtocol(final int pid, final String dataJson, final String action) {        Intent it = new Intent(action == null || action.isEmpty()
                ? "com.kotei.map.IRemoteService" : action);
        it.setPackage("com.baic.icc.bmap");
        try {
            boolean ok = bindService(it, new ServiceConnection() {
                @Override public void onServiceConnected(ComponentName n, IBinder b) {
                    flog(HudService.this, "元境服务已连上: " + n);
                    sendProtocol(b, pid, dataJson);
                }
                @Override public void onServiceDisconnected(ComponentName n) {
                    flog(HudService.this, "元境服务断开");
                }
            }, BIND_AUTO_CREATE);
            flog(this, "bindService ok=" + ok + " pid=" + pid);
        } catch (Throwable t) {
            flog(this, "bindService 异常: " + t);
        }
    }

    private void sendProtocol(IBinder b, final int pid, String dataJson) {
        try {
            ensureProtoCb();
            String json = "{\"protocolId\":" + pid
                    + ",\"messageType\":\"request\",\"requestAuthor\":\"kotei\""
                    + ",\"versionName\":\"v_20250320\",\"needResponse\":true"
                    + ",\"message\":\"\",\"responseCode\":\"\",\"requestCode\":\"\""
                    + (dataJson == null ? "" : ",\"data\":" + dataJson) + "}";
            Parcel d = Parcel.obtain(), r = Parcel.obtain();
            d.writeInterfaceToken("protocol.kotei.map.IRemoteService");
            d.writeString(json);
            d.writeStrongBinder(protoCb);
            boolean ok = b.transact(1, d, r, 0);
            r.readException();
            if (!batchRunning) flog(this, "已发协议 pid=" + pid + " transact=" + ok + " json=" + json);
            d.recycle(); r.recycle();
        } catch (Throwable t) {
            flog(this, "协议请求失败 pid=" + pid + ": " + t);
        }
    }

    // ── 批量探测用（一次 bind，连发 319 个码，找哪个返回几何）─────────
    private IBinder protoBinder;
    private Binder protoCb;
    private volatile boolean batchRunning = false;

    private void ensureProtoCb() {
        if (protoCb != null) return;
        protoCb = new Binder() {
            @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
                try {
                    data.enforceInterface("protocol.kotei.map.IJsonProtocolReceive");
                    String s = data.readString();
                    onProtoReply(s);
                    if (code == 2 && reply != null) reply.writeString("");
                } catch (Throwable t) {
                    flog(HudService.this, "协议回调异常: " + t);
                }
                return true;
            }
        };
    }

    private void onProtoReply(String s) {
        if (s == null) return;
        String low = s.toLowerCase();
        // 只要带坐标语义的就单独标出来，完整写日志 —— 这才是我们要的东西
        boolean geo = low.contains("\"lat") || low.contains("\"lng")
                || low.contains("point") || low.contains("coord")
                || low.contains("polyline") || low.contains("geojson");
        int pid = -1;
        try {
            int i = s.indexOf("\"protocolId\":");
            if (i > 0) {
                String sub = s.substring(i + 13, Math.min(s.length(), i + 22));
                sub = sub.replaceAll("[^0-9]", "");
                if (!sub.isEmpty()) pid = Integer.parseInt(sub);
            }
        } catch (Throwable ignored) { }
        if (geo) {
            flog(this, "★★★含坐标 pid=" + pid + " len=" + s.length() + " : " + s);
        } else {
            flog(this, "·响应 pid=" + pid + " len=" + s.length() + " : "
                    + (s.length() > 260 ? s.substring(0, 260) + "…" : s));
        }
    }

    /**
     * 注册协议回调 —— 元境会**主动推送**导航事件给注册过的客户端。
     *
     * 反编译 OutSideGuideManager 发现两个带几何的推送：
     *   60055  sendRouteBroadcast → putExtra("route", List<RouteLabelAutoBean.RouteBean>)
     *   30426  sendManeuverInfo   → IconRoadInfo.setVectorPoints(iconRoad.points)  ← 路口矢量点
     * 这些是「发给外部导航管理器」的，走 MessageDispatcher 分发，
     * 只有 registerCallback 过的 binder 才收得到。
     */
    private void registerProtoCallback() {
        ensureProtoCb();
        Intent it = new Intent("com.kotei.map.IRemoteService");
        it.setPackage("com.baic.icc.bmap");
        try {
            bindService(it, new ServiceConnection() {
                @Override public void onServiceConnected(ComponentName n, IBinder b) {
                    try {
                        Parcel d = Parcel.obtain(), r = Parcel.obtain();
                        d.writeInterfaceToken("protocol.kotei.map.IRemoteService");
                        d.writeStrongBinder(protoCb);
                        boolean ok = b.transact(2, d, r, 0);   // 2 = registerCallback
                        r.readException();
                        d.recycle(); r.recycle();
                        flog(HudService.this, "已注册协议回调 transact=" + ok);
                    } catch (Throwable t) {
                        flog(HudService.this, "注册回调失败: " + t);
                    }
                }
                @Override public void onServiceDisconnected(ComponentName n) { }
            }, BIND_AUTO_CREATE);
        } catch (Throwable t) {
            flog(this, "注册回调 bind 失败: " + t);
        }
    }

    private void probeBatch(final String csv) {
        ensureProtoCb();
        if (protoBinder != null) {
            runBatch(protoBinder, csv);
            return;
        }
        Intent it = new Intent("com.kotei.map.IRemoteService");
        it.setPackage("com.baic.icc.bmap");
        try {
            bindService(it, new ServiceConnection() {
                @Override public void onServiceConnected(ComponentName n, IBinder b) {
                    protoBinder = b;
                    flog(HudService.this, "批量探测: 服务已连上");
                    runBatch(b, csv);
                }
                @Override public void onServiceDisconnected(ComponentName n) { protoBinder = null; }
            }, BIND_AUTO_CREATE);
        } catch (Throwable t) {
            flog(this, "批量绑定失败: " + t);
        }
    }

    private void runBatch(final IBinder b, final String csv) {
        batchRunning = true;
        new Thread(new Runnable() {
            @Override public void run() {
                String[] ids = csv.split(",");
                flog(HudService.this, "批量探测开始，共 " + ids.length + " 个码");
                int sent = 0;
                for (String id : ids) {
                    try {
                        sendProtocol(b, Integer.parseInt(id.trim()), null);
                        sent++;
                        Thread.sleep(120);
                    } catch (Throwable ignored) { }
                }
                batchRunning = false;
                flog(HudService.this, "批量探测结束，已发 " + sent + " 个");
            }
        }, "proto-batch").start();
    }

    /** 发模拟导航指令，参数是逗号分隔的 double */
    private void sendSimStart(String csv, int keyType) {
        String[] p = csv.split(",");
        if (p.length < 5) { flog(this, "模拟导航参数不足: " + csv); return; }
        Intent i = new Intent(AMAP_RECV);
        i.putExtra("KEY_TYPE", keyType);
        i.putExtra("EXTRA_START_X", Double.parseDouble(p[0]));
        i.putExtra("EXTRA_START_Y", Double.parseDouble(p[1]));
        i.putExtra("EXTRA_START_NAME", "");
        i.putExtra("EXTRA_END_X", Double.parseDouble(p[2]));
        i.putExtra("EXTRA_END_Y", Double.parseDouble(p[3]));
        i.putExtra("EXTRA_END_NAME", "");
        i.putExtra("EXTRA_SIMULATE_SPEED", (int) Double.parseDouble(p[4]));
        i.putExtra("EXTRA_NAVI_MODE", 2);
        sendBroadcast(i);
        flog(this, "调试: 已发送模拟导航 KEY_TYPE=" + keyType + " " + csv);
    }

    /**
     * 主动向导航问一次「你现在在导航吗、下一段走哪、多远」。
     *
     * 为什么必须主动问：
     *   元境版只在「位置发生变化」时才发 10001。
     *   车停着不动 → 20~70 秒才来一条；HUD 重启后更是完全收不到，
     *   于是 navActive 一直是 false，整片绿线消失（用户看到的就是"没线"）。
     *
     * 实测：往 AUTONAVI_STANDARD_BROADCAST_RECV 发 KEY_TYPE=10001，
     * 元境会立刻回一条完整的 10001。
     *
     * 5 秒一次，很轻，等于把"被动等"改成"主动问"。
     */
    private void startGuidancePoll() {
        main.postDelayed(new Runnable() {
            @Override public void run() {
                requestGuidance();
                main.postDelayed(this, 5000);
            }
        }, 1500);
    }

    private void requestGuidance() {
        try {
            Intent i = new Intent(AMAP_RECV);
            i.putExtra("KEY_TYPE", 10001);
            sendBroadcast(i);
        } catch (Throwable ignored) { }
    }

    /** 已经登记过的广播类型（每种只打印一次，避免每秒刷屏） */
    private final java.util.HashSet<Integer> seenKeyTypes = new java.util.HashSet<>();

    private void onAmap(Intent it) {
        Bundle ex = it.getExtras();
        if (ex == null) return;
        int keyType = intOf(ex, "KEY_TYPE", -1);
        // 元境的协议表里有 190 多个类型码（30005 路线路径、30424 车道、801xx 外部地图…），
        // 先把「到底收了哪些类型、各带哪些字段」摸清楚，才知道有没有几何可用。
        if (seenKeyTypes.add(keyType)) {
            flog(this, "★新广播 KEY_TYPE=" + keyType + " 字段="
                    + new java.util.ArrayList<>(ex.keySet()));
        }
        if (keyType == 10001) {
            dumpGuidanceOnce(ex);
            handleGuidance(ex);
        }
        else if (keyType == 10019) handleState(ex);
        else dumpUnknown(keyType, ex);
    }

    private final java.util.HashMap<Integer, Integer> seenTypes = new java.util.HashMap<>();
    private int gDumpCount = 0;

    /** 10001 的全字段 dump（前 3 次），用来确认元境版到底给了哪些字段 */
    private void dumpGuidanceOnce(Bundle ex) {
        if (gDumpCount >= 3) return;
        gDumpCount++;
        StringBuilder sb = new StringBuilder("★10001 全字段(" + gDumpCount + "/3) | ");
        for (String k : ex.keySet()) {
            Object v = ex.get(k);
            String sv = String.valueOf(v);
            if (sv.length() > 60) sv = sv.substring(0, 60) + "…";
            sb.append(k).append('=').append(sv).append(" ; ");
        }
        flog(this, sb.toString());
    }

    /**
     * 记录所有协议号（每种前 3 次）。
     *
     * 之前这里有个白名单，只放 10046/13011/12205，把别的全挡掉了。
     * 现在元境版（com.baic.icc.bmap）是前台导航，它可能发和高德车机版
     * 不一样的协议号 —— 不能自己把眼睛蒙上。
     */
    private void dumpUnknown(int keyType, Bundle ex) {
        Integer c0 = seenTypes.get(keyType);
        int c = (c0 == null ? 0 : c0) + 1;
        seenTypes.put(keyType, c);
        if (c > 3) return;
        StringBuilder sb = new StringBuilder("广播 KEY_TYPE=").append(keyType)
                .append(" #").append(c).append(" | ");
        for (String k : ex.keySet()) {
            Object v = ex.get(k);
            sb.append(k).append('=').append(v).append(" ; ");
        }
        Log.i(TAG, "其他广播 " + sb);
    }

    private void handleGuidance(Bundle ex) {
        // ★★ 退出导航后高德仍会继续发「空引导」广播（ICON/SEG_REMAIN_DIS 都是 0），
        //    原来这里无条件 navActive = true，于是刚清掉的绿线又被拉回来 ——
        //    用户看到的就是"没导航却有绿线"。只有带真实转向或距离的广播才算导航开始。
        int gIcon = intOf(ex, "ICON", 0);
        int gSeg = intOf(ex, "SEG_REMAIN_DIS", 0);
        if (!view.navActive && gIcon == 0 && gSeg == 0) {
            // 空广播（没有任何转向/距离）一律不算导航开始。
            // 真导航起步时，第一条广播就带 SEG_REMAIN_DIS，不会误伤。
            return;
        }

        int allD = intOf(ex, "ROUTE_ALL_DIS", 0);
        int remD = intOf(ex, "ROUTE_REMAIN_DIS", 0);

        // ★★ 重新规划检测（2026-11-11，用户提的关键点）：
        //   走错路 / 手动重设目的地时，高德会把整条路线换掉，但 navActive 一直是 true，
        //   原来只判断 !navActive 的分支根本不会进 —— 于是画面继续画上一轮那条线，
        //   表现就是「一重新导航就不是完整绿线」。
        //   判据：总里程变化 >150m，或剩余里程突然跳大 >500m，或新导航起步（剩余≈全程）。
        //   命中后旧路线一律作废，并重新挂一次高德钩子 —— 路线几何只在建路那一刻塞进
        //   native 层，挂晚就抓不到，所以每次重规划都当一次新开局。
        boolean replan = false;
        // ★ 只认「总里程明显变了」：走错路重算后总里程必然变（18883→18848 这种小抖动不算）。
        //   之前还拿"剩余里程跳大 >500m"当判据，结果广播抖动就反复触发，
        //   每 12 秒把 naviStartMs 往后推一次 → 刚抓到的路线立刻被判过期 → 退回广播算路
        //   → 屏幕上只剩"画到下一个路口"的一小段。这是那条小段线的真正来源。
        if (allD > 0 && lastRouteAllM > 0 && Math.abs(allD - lastRouteAllM) > 300) replan = true;
        if (lastRouteRemainM > 0 && remD > lastRouteRemainM + 1000) replan = true;
        // 防抖 30 秒 + app 刚起来第一次见到总量（lastRouteAllM==0）不算重新规划
        if (replan && System.currentTimeMillis() - naviStartMs < 30000L) replan = false;

        if (!view.navActive) {                    // 导航刚开始 → 清掉上一轮的残留
            lastRouteRemainM = -1;
            lastRouteOkMs = 0;
            lastRouteFromLat = 1e9;
            lastRouteFromLng = 1e9;
        }

        if (replan) {
            naviStartMs = System.currentTimeMillis();
            injMs = 0;
            injFileT = 0;
            injPts = null;
            injFull = null;
            injectedActive = false;
            view.routeTrusted = false;
            hookedAmapPid = 0;      // 让看门狗重新注入，抓这一轮的新路线
            amapHookOk = false;
            flog(this, "路线重新规划 → 旧路线作废，重挂高德钩子"
                    + (allD > 0 ? " 全程" + allD + "m" : ""));
        }
        if (allD > 0) lastRouteAllM = allD;
        view.navActive = true;
        lastGuidanceMs = System.currentTimeMillis();

        // ★ 导航一开始就确保注入有效：重启后 app 可能还没注入完用户就出发了，
        //   而元境的 setRouteInfo 只在导航开始时调一次 —— 错过就再也拿不到路线。
        //   这里补一次（脚本会主动轮询 getPathWrap，注入成功即能取到当前路线）。
        if (!AMAP_ONLY && !injected) {
            flog(this, "导航开始但未注入 → 立即补注入");
            doInject();
        }

        // 前两次把 10001 的全部字段吐出来，确认高德到底给了几步转向（调试用，之后自动闭嘴）
        if (guideDumpCount < 8) {
            guideDumpCount++;
            StringBuilder sb = new StringBuilder("GUIDE FULL#" + guideDumpCount + ": ");
            for (String k : ex.keySet()) sb.append(k).append('=').append(ex.get(k)).append(" ; ");
            flog(this, sb.toString());
        }

        String rn = ex.getString("NEXT_ROAD_NAME");
        if (rn != null && !rn.isEmpty()) view.nextRoadName = rn;

        String s1 = ex.getString("SEG_REMAIN_DIS_AUTO");
        String s2 = ex.getString("ROUTE_REMAIN_DIS_AUTO");
        String s3 = ex.getString("ROUTE_REMAIN_TIME_AUTO");
        String s4 = ex.getString("ETA_TEXT");
        if (s2 != null) {
            view.routeRemainText = s2;
            // ★ 高德重算是「静默」的：目的地不变，字段只是突然跳一下。
            //   剩余里程突然变大 = 换了新路线（开错路重规划）→ 立刻重算，别等车开出一公里。
            double rm = parseDistM(s2);
            if (rm > 0) {
                if (lastRouteRemainM > 0 && rm > lastRouteRemainM + 250) {
                    flog(this, "剩余里程 " + Math.round(lastRouteRemainM) + "m → " + Math.round(rm)
                            + "m，判定高德已重算 → 立即重算");
                    requestRoute(true);
                }
                lastRouteRemainM = rm;
            }
        }
        if (s3 != null) view.routeRemainTimeText = s3;
        if (s4 != null) view.etaText = s4;

        int icon = intOf(ex, "NEW_ICON", 0);
        if (icon == 0) icon = intOf(ex, "ICON", 0);
        // ★ 高德的 ICON 码表是内部私有约定，我们只是猜（实测 icon=8 有时是掉头、有时是左转）。
        //   改成"用路线几何反推转向"，码表只作兜底 —— 几何同样来自元境，天然一致。
        int iconMapped = mapIcon(icon);
        int geoTurn = geoTurnIcon(segPreviewM(ex));
        // ★ 用码表，不用几何：已用主屏对照验证过 icon=8 就是掉头（码表没错）；
        //   而路线点太稀（20~50m 一个），几何反推会把 90° 弯磨平、或在掉头后误判，不可靠。
        //   几何结果只写日志，用于以后判断"线是否跟得上"。
        view.turnIcon = iconMapped;
        view.turnRaw = icon;               // 原始码：4 左前 / 5 右前，箭头据此画 Y 形斜臂

        // 高德一次给两步：NEXT_SEG_REMAIN_DIS 是「第一步动作点 → 第二步动作点」的距离，
        // NEXT_NEXT_TURN_ICON 是第二步转向。累积到第二步 = SEG_REMAIN_DIS + NEXT_SEG_REMAIN_DIS。
        int icon2 = intOf(ex, "NEXT_NEXT_TURN_ICON", -1);
        view.turnIcon2 = icon2 < 0 ? -1 : mapIcon(icon2);
        int nseg = intOf(ex, "NEXT_SEG_REMAIN_DIS", -1);
        view.nextSegRemainM = nseg > 0 ? nseg : -1;

        int seg = intOf(ex, "SEG_REMAIN_DIS", 0);
        if (seg > 0) view.segRemainM = seg;
        else if (s1 != null) {
            try { view.segRemainM = (int) Double.parseDouble(s1.replaceAll("[^0-9.]", "")); }
            catch (Throwable ignored) { }
        }
        pushTurnPanel();                 // 转向/距离一变，箭头窗口立刻跟着变

        // 路名：元境版/高德车机版都会给。有了它就能在 OSM 里定位真实道路，
        // 不用靠"车头 + 双向试探"去猜要往哪边开。
        try {
            String nr = ex.getString("NEXT_ROAD_NAME");
            if (nr != null && !nr.isEmpty()) view.amapNextRoad = nr;
            String cr = ex.getString("CUR_ROAD_NAME");
            if (cr != null && !cr.isEmpty()) view.amapCurRoad = cr;
        } catch (Throwable ignored) { }

        // ★ 必须允许归零。原来是 `if (sp > 0) view.curSpeed = sp;` —— 停车时高德给 0，
        //   curSpeed 却保留上一次的 50，于是「停车锁」以为车还在跑：车头不回锚、地图乱转，
        //   看门狗「车在动且 60 秒没广播 = 导航结束」也会误判。字段真没带才保持原值。
        int sp = intOf(ex, "CUR_SPEED", 0);
        if (ex.containsKey("CUR_SPEED")) view.curSpeed = sp;
        view.limitSpeed = intOf(ex, "LIMITED_SPEED", 0);
        // CAR_DIRECTION 只记录备查：实测它不等于车头（用它算路锚定误差从 1m 涨到 173m），
        // 所以不参与算路，也不参与显示。
        int cdir = intOf(ex, "CAR_DIRECTION", -1);
        if (cdir >= 0 && cdir < 360) view.amapCarDir = cdir;
        int cd = intOf(ex, "CAMERA_DIST", 0);
        view.cameraDistM = cd > 0 ? cd : 0;

        // ── 滚动累积高德转向骨架
        int allDis = intOf(ex, "ROUTE_ALL_DIS", 0);
        int remainDis = intOf(ex, "ROUTE_REMAIN_DIS", 0);
        if (allDis > 0 && remainDis > 0 && view.segRemainM >= 0) {
            if (skelAllDis > 0 && Math.abs(allDis - skelAllDis) > 200) {
                skeleton.clear();                     // 高德重新规划 → 骨架作废
                flog(this, "骨架清空（总里程 " + skelAllDis + "→" + allDis + "）");
            }
            skelAllDis = allDis;
            int travelled = allDis - remainDis;
            int a1 = travelled + view.segRemainM;
            skeleton.put(a1 / 10 * 10, view.turnIcon);
            if (view.turnIcon2 >= 0 && view.nextSegRemainM > 0) {
                skeleton.put((a1 + view.nextSegRemainM) / 10 * 10, view.turnIcon2);
            }
            while (skeleton.size() > 400) skeleton.pollFirstEntry();

            // 生成「相对当前位置」的快照给算路用（最多前 6 步，覆盖约 2km）
            int[] tt = new int[6];
            double[] dd = new double[6];
            int n = 0;
            for (java.util.Map.Entry<Integer, Integer> e : skeleton.tailMap(travelled - 25).entrySet()) {
                dd[n] = e.getKey() - travelled;
                tt[n] = e.getValue();
                if (++n >= 6) break;
            }
            if (n > 0) {
                skTurn = java.util.Arrays.copyOf(tt, n);
                skDist = java.util.Arrays.copyOf(dd, n);
            }
        }

        // 目的地（GCJ-02 → WGS-84）变化 → 重算路线
        // 注意：9.5 高德用 arrivePOILatitude/Longitude，原厂 Kotei 用 endPOILatitude/Longitude，两个都要认
        double glat = dblOf(ex, "endPOILatitude", 0);
        double glng = dblOf(ex, "endPOILongitude", 0);
        if (glat == 0) {
            glat = dblOf(ex, "arrivePOILatitude", 0);
            glng = dblOf(ex, "arrivePOILongitude", 0);
            if (glat == 0) {
                glat = dblOf(ex, "arrivePoiLatitude", 0);
                glng = dblOf(ex, "arrivePoiLongitude", 0);
            }
        }
        if (glat != 0 && glng != 0) {
            double[] w = Gcj.gcj2wgs(glat, glng);
            destLat = w[0]; destLng = w[1];
            long key = Math.round(destLat * 1e5) * 100000L + Math.round(destLng * 1e5);
            // 目的地变了要重算；路线为空（导航重开/上次算路失败）也要重算，否则永远没绿线
            boolean needRoute = key != lastRouteKey
                    || (view.route == null && System.currentTimeMillis() - lastRouteTryMs > 2000);
            if (needRoute) {
                lastRouteKey = key;
                requestRoute(true);
            }
        }
        flog(HudService.this, "GUIDE icon=" + icon + "->" + iconMapped + " geo=" + geoTurn
                + " use=" + view.turnIcon + " seg=" + view.segRemainM
                + " | 2nd=" + view.turnIcon2 + "@" + Math.round(view.nextSegRemainM)
                + " road=" + view.nextRoadName + " spd=" + view.curSpeed + " limit=" + view.limitSpeed
                + " dest=" + String.format(java.util.Locale.US, "%.5f,%.5f", destLat, destLng)
                + " remain=" + view.routeRemainText);
        view.postInvalidateOnAnimation();
    }

    private void handleState(Bundle ex) {
        // 10019 只带状态位，导航结束时清理
        int state = intOf(ex, "EXTRA_STATE", -1);
        Object rawSt = ex.get("EXTRA_STATE");
        flog(this, "10019 EXTRA_STATE=" + rawSt + " ("
                + (rawSt == null ? "null" : rawSt.getClass().getSimpleName()) + ") -> " + state);

        // ★ 元境的「导航中」状态是 50（实测）。退出导航时这个值会变，
        //   一旦不是 50 且引导广播也静默了 3 秒 → 立刻清绿线。
        //   之前只判断 state==0，永远不成立，所以退出后绿线一直挂着。
        // 实测：退出导航的时序是 9 → 26 → 27。
        //   ★ 只有 9 是可靠的「退出」信号（导航中不会出现）；
        //     26/27 在导航过程中也会短暂出现，不能用来判结束 ——
        //     否则注入路线刚画出来 1.6 秒就被清掉（踩过）。
        // ★ 只认 state==9 是「退出导航」。其它值（26/27/104...）都是过渡态，
        //   实测 104 出现在正常导航过程中，用「非 50 即结束」会误清（踩过两次）。
        long nowSt = System.currentTimeMillis();
        boolean endBy9 = (state == 9);
        // ★ 高德 9.5 退出导航后，状态位会停在 40（每 10 秒一条）。
        //   只认 9 的话，用户点了「退出」但没收到 9（或者 9 被 40 顶掉）时，
        //   绿线就会一直挂着。40 在导航过程中也可能短暂出现，所以加一个前提：
        //   **引导广播已经静默 6 秒以上**才算真的结束，避免正常导航时误清。
        boolean endBy40 = (state == 40 && view.navActive
                && lastGuidanceMs > 0 && nowSt - lastGuidanceMs > 6000L);
        if (endBy40) flog(this, "10019 state=40 且引导静默 " 
                + ((nowSt - lastGuidanceMs) / 1000) + "s → 判定导航已结束");
        // ★ 删掉了原来「state==50 且 5 秒内有引导就恢复 navActive」那条。
        //   实测高德 9.5 退出导航的时序是 9 → … → 50（18:29:56 收到 9，18:29:59 又来 50），
        //   5 秒窗口正好把刚清掉的导航态又拉回 true，绿线跟着复活。
        //   「导航开始」只认 10001 里带真实转向/距离的广播（handleGuidance 里置 true），足够了。
        if (view.navActive && (endBy9 || endBy40)) {
            flog(this, "导航结束（10019 state=" + state + "）→ 立刻清绿线");
            navEndedMs = System.currentTimeMillis();
            view.navActive = false;
            view.turnIcon = 0;
            view.turnIcon2 = -1;
            view.turnRaw = 0;
            pushTurnPanel();               // 导航结束：箭头窗口一起收起
            view.routeTrusted = false;
            view.route = null;
            view.segRemainM = 0;
            naviStartMs = 0;
            injectedActive = false;
            injMs = 0;
            injPts = null;
            injFull = null;
            lastRouteKey = 0;
            lastRouteRemainM = -1;
            lastRouteOkMs = 0;
            routeBusy = false;
            view.postInvalidateOnAnimation();
            return;
        }
        if (state == 0) {
            navEndedMs = System.currentTimeMillis();
            view.navActive = false;
            view.turnIcon = 0;
            view.turnIcon2 = -1;
            view.turnRaw = 0;
            pushTurnPanel();               // 导航结束：箭头窗口一起收起
            view.routeTrusted = false;
            view.route = null;          // 结束就彻底隐藏，不留旧线
            view.segRemainM = 0;
            routeBusy = false;
            lastRouteKey = 0;
            lastRouteRemainM = -1;
            lastRouteOkMs = 0;
            view.reversing = false;
            reverseUntil = 0;
            // ★ 必须一起清：injectedActive 若残留 true，下次导航里
            //   `if (injectedActive) return` 会把广播算路整段挡掉 → 一条线都画不出来。
            injectedActive = false;
            naviStartMs = 0;
            injMs = 0;
            injPts = null;
            injFull = null;
        }
        view.postInvalidateOnAnimation();
    }

    /** 高德 ICON → 1左 / 2右 / 3掉头 / 0直行 */
    /**
     * 高德车机版 ICON → 内部编码（0直 1左 2右 3掉头）。
     *
     * ★ 之前整张表错了一位：把 2/4/8 当成左转、10/15 当成掉头。
     * 实测（元境版 com.baic.icc.bmap，2026-10-31 17:58）：
     *   高德界面显示「掉头」时广播里是 ICON=8 → 我映射成了「左转」，
     *   于是绿线往左画、箭头也错，用户一眼就看出来不对。
     *
     * 高德车机版的实际编码：
     *   1 直行 / 2 左转 / 3 右转 / 4 左前 5 右前 6 左后 7 右后
     *   8 掉头 / 10 右转掉头 / 13 掉头
     * 无法 100% 确认的（11/12/14/15/21+）先按方向归到左/右，
     * 宁可粗一点，也不要再错位。
     */
    static int mapIcon(int icon) {
        switch (icon) {
            case 2: case 4: case 6: case 11: case 14:
                return 1;                        // 左 / 左前 / 左后
            case 3: case 5: case 7: case 12: case 15:
                return 2;                        // 右 / 右前 / 右后
            case 8: case 10: case 13:
                return 3;                        // 掉头
            default:
                return 0;                        // 直行 / 未知
        }
    }

    // ══════════════════════════════ 算路

    private void requestRoute() { requestRoute(false); }

    // ══════════════════ 注入路线（frida 从元境内部抓的真实 PathInfo）

    /** frida 注入脚本写出的路线文件（毫角秒坐标已换算成经纬度） */
    /** 读取顺序：**私有目录优先**。
     *  /data/local/tmp 的 SELinux 标签是 shell_data_file，app 根本读不到，
     *  但 stat 能成功拿到长度 —— 放第一位会「选中了却打不开」，白丢一次机会。 */
    private static final String[] ROUTE_FILES = {
            "/data/data/com.fox.eagle3/files/route.json",
            "/sdcard/Android/data/com.fox.eagle3/files/route.json",
            "/data/local/tmp/route.json",
    };
    private long injMs = 0;
    /** 路线文件比本次导航还旧（上一轮的残留）→ 只信前 400 米，远处的弯不画 */
    private volatile boolean injStale = false;
    private long injFileT = 0;              // route.json 里的 t（路线生成时间）
    /** 路线来自高德 native 内存（src=gbl）：天然就是当前导航这条，豁免时效校验 */
    private volatile boolean injFromGbl = false;
    private volatile long naviStartMs = 0;  // 本次导航开始时间
    /** 注入路线已生效：本地算路/A* 不得覆盖它（否则全程 324 点会被 6 点短线段盖掉） */
    private volatile boolean injectedActive = false;
    /** GPS 自愈：车机会回收 location 监听，超时要重新注册 */
    private volatile long lastGpsRetryMs = 0;
    // 连续"重注册也拿不到定位"的次数；系统明明有定位却收不到回调时，只能重启服务
    private int gpsDeadRetries = 0;
    private long lastSelfKickMs = 0;
    private List<double[]> injPts = null;      // 锚点（元境给的）
    private List<double[]> injFull = null;     // 路网串联后的完整路线
    private long injLoggedMs = 0;
    private long lastBearingFixMs = 0;
    private long lastEmptyRoadsLogMs = 0;

    private static String fmtLL(double[] p) {
        return String.format(java.util.Locale.US, "%.5f,%.5f", p[0], p[1]);
    }

    private File pickRouteFile() {
        for (String p : ROUTE_FILES) {
            try {
                File f = new File(p);
                if (f.isFile() && f.length() > 32) return f;
            } catch (Throwable ignored) { }
        }
        return null;
    }

    private List<double[]> parseRouteFile(File f) {
        try {
            byte[] buf = new byte[(int) f.length()];
            java.io.FileInputStream in = new java.io.FileInputStream(f);
            int off = 0, r;
            while (off < buf.length && (r = in.read(buf, off, buf.length - off)) > 0) off += r;
            in.close();
            org.json.JSONObject o = new org.json.JSONObject(new String(buf, "UTF-8"));
            injFileT = o.optLong("t", 0);
            injFromGbl = "gbl".equals(o.optString("src", ""));
            org.json.JSONArray arr = o.getJSONArray("pts");
            List<double[]> out = new ArrayList<>();
            // ★ 顺序自适应：内部约定 pts = [lat, lng]。
            //   但外部来源（高德 native 抠出来的）可能是 [lng, lat]，
            //   反了就会整条线跑到几千里外（终点校验会报 9132513m 这种数字）。
            //   中国境内 lat ≤ 60、lng ≥ 70，用第一个点判一下即可。
            boolean swap = false;
            if (arr.length() > 0) {
                org.json.JSONArray p0 = arr.getJSONArray(0);
                if (p0.getDouble(0) > 90 || p0.getDouble(0) < 0) swap = true;
            }
            for (int i = 0; i < arr.length(); i++) {
                org.json.JSONArray p = arr.getJSONArray(i);
                // ★★ 坐标系转换：高德给的是 GCJ-02（火星坐标），
                //    而车机 GPS 和本地路网 roads.bin 都是 WGS-84。
                //    不转的话整条路线平移 474 米 —— 绿线"不贴合、和高德不一致"就是这个。
                //    实测：GPS(29.747525,106.484380) 转 GCJ 后 (29.744905,106.488287)，
                //    与高德路线首点 (29.744900,106.488240) 只差 5 米。
                double a = swap ? p.getDouble(1) : p.getDouble(0);
                double b = swap ? p.getDouble(0) : p.getDouble(1);
                double[] w = Gcj.gcj2wgs(a, b);
                out.add(w);
            }
            return out;
        } catch (Throwable t) {
            flog(this, "注入路线解析失败: " + t);
            return null;
        }
    }

    /** 把稀疏锚点用本地路网串起来，接不上就直连（至少不会断线） */
    private List<double[]> stitchRoute(List<double[]> anchors) {
        if (anchors == null || anchors.size() < 2) return null;
        List<double[]> full = new ArrayList<>();
        int failed = 0;
        for (int i = 1; i < anchors.size(); i++) {
            double[] a = anchors.get(i - 1), b = anchors.get(i);
            List<double[]> seg = null;
            try {
                seg = net.route(a[0], a[1], b[0], b[1], -1, null, null);
            } catch (Throwable t) { seg = null; }
            if (seg == null || seg.size() < 2) {
                failed++;
                flog(this, "段" + (i - 1) + " 接不上(" + (seg == null ? "null" : String.valueOf(seg.size()))
                        + "点) 直连 " + fmtLL(a) + " → " + fmtLL(b));
                if (!full.isEmpty()) full.add(a);
                full.add(b);
            } else {
                int from = full.isEmpty() ? 0 : 1;
                for (int k = from; k < seg.size(); k++) {
                    // ★ 每段最后一点强制用「精确锚点」。
                    //   A* 结束时会吸附到附近车道，实测偏差 30~120 米，
                    //   如果直接接下一段，误差会一路累积（段18 已经偏 123 米），
                    //   绿线就越走越飘 —— 用户看到的"让我飞过去"就是这个。
                    full.add(k == seg.size() - 1 ? b : seg.get(k));
                }
                double dA = RoadNet.dist(a[0], a[1], seg.get(0)[0], seg.get(0)[1]);
                double dB = RoadNet.dist(b[0], b[1], seg.get(seg.size() - 1)[0], seg.get(seg.size() - 1)[1]);
                flog(this, "段" + (i - 1) + " " + seg.size() + "点 起偏" + Math.round(dA)
                        + "m 终偏" + Math.round(dB) + "m");
            }
        }
        if (failed > 0) flog(this, "注入路线: " + failed + " 段接不上，已直连");
        return full;
    }

    /** 把点 (lat,lng) 投影到线段 a-b 上，返回投影点（不够近时返回 b 以外的最近端点） */
    private static double[] projOnSeg(double[] a, double[] b, double lat, double lng) {
        double ax = a[1], ay = a[0], bx = b[1], by = b[0];
        double cx = lng, cy = lat;
        double dx = bx - ax, dy = by - ay;
        double len2 = dx * dx + dy * dy;
        if (len2 < 1e-12) return new double[]{a[0], a[1]};
        double t = ((cx - ax) * dx + (cy - ay) * dy) / len2;
        if (t < 0) t = 0;
        if (t > 1) t = 1;
        return new double[]{ay + dy * t, ax + dx * t};
    }

    /** 广播里的"到下一个动作还有多远"，用于几何反推的定位 */
    private float segPreviewM(Bundle ex) {
        int seg = intOf(ex, "SEG_REMAIN_DIS", -1);
        if (seg > 0) return seg;
        return view.segRemainM;
    }

    /**
     * 用路线几何反推"即将发生的动作"：0 直行 / 1 左 / 2 右 / 3 掉头 / -1 无法判断。
     *
     * 原理：从车当前位置沿路线前进 segRemainM 米找到动作点，
     * 取动作点前后的走向差 —— 这才是"实际要开的走法"，比高德私有 ICON 码表可靠。
     */
    private int geoTurnIcon(float distM) {
        List<double[]> rt;
        synchronized (routeLock) {
            if (view.route == null || view.route.size() < 3) return -1;
            rt = new ArrayList<>(view.route);
        }
        if (view.carLat == 0) return -1;
        int n0 = nearestIdxOf(rt, view.carLat, view.carLng);
        if (n0 < 0) return -1;

        // 找到"距车 distM 米"处最接近的顶点索引
        double acc = 0;
        int mi = n0;
        double target = Math.max(5f, distM);
        while (mi < rt.size() - 2) {
            double step = RoadNet.dist(rt.get(mi)[0], rt.get(mi)[1], rt.get(mi + 1)[0], rt.get(mi + 1)[1]);
            if (acc + step >= target) break;
            acc += step;
            mi++;
        }
        if (mi <= 0 || mi >= rt.size() - 1) return -1;

        // 只用紧邻的两个点算夹角：用 ±2 个点会把 90° 弯"磨平"成直行（实测踩过）
        double sPrev = RoadNet.dist(rt.get(mi - 1)[0], rt.get(mi - 1)[1], rt.get(mi)[0], rt.get(mi)[1]);
        double sNext = RoadNet.dist(rt.get(mi)[0], rt.get(mi)[1], rt.get(mi + 1)[0], rt.get(mi + 1)[1]);
        if (sPrev > 160 || sNext > 160 || sPrev < 3 || sNext < 3) return -1;   // 点太稀/太密，不可信

        double bIn = RoadNet.bearing(rt.get(mi - 1)[0], rt.get(mi - 1)[1], rt.get(mi)[0], rt.get(mi)[1]);
        double bOut = RoadNet.bearing(rt.get(mi)[0], rt.get(mi)[1], rt.get(mi + 1)[0], rt.get(mi + 1)[1]);
        double d = ((bOut - bIn + 540) % 360) - 180;
        if (Math.abs(d) < 20) return 0;
        if (Math.abs(d) > 145) return 3;
        return d > 0 ? 2 : 1;
    }

    /** 注入路线诊断：只在失败分支打，10 秒节流 */
    private long injDiagMs = 0;
    private void injDiag(String why) {
        long now = System.currentTimeMillis();
        if (now - injDiagMs < 10000) return;
        injDiagMs = now;
        flog(this, "注入路线未生效: " + why);
    }

    private int nearestIdxOf(List<double[]> pts, double lat, double lng) {
        int bi = -1;
        double bd = Double.MAX_VALUE;
        for (int i = 0; i < pts.size(); i++) {
            double d = RoadNet.dist(lat, lng, pts.get(i)[0], pts.get(i)[1]);
            if (d < bd) { bd = d; bi = i; }
        }
        return bi;
    }

    /**
     * 尝试用注入路线。成功返回 true（调用方应直接 return，不再走广播算路）。
     * 文件 30 分钟内有效；锚点变化才重新串联（A* 串联有开销）。
     */
    private boolean tryInjectedRoute() {
        // ★★ 非导航态一律不采用注入路线。
        //   高德「退出导航」后并不会把路线从图上撤掉（仍保留预览态），
        //   gbl 钩子会继续抓到这条路线，文件 mtime 一直在更新 —— 于是
        //   「3 分钟内可用」这条规则就把已经退出的导航又画了回来，
        //   用户看到的就是"退出导航后绿线还挂着"（2026-11-22 实测复现）。
        //   导航开始只由 10001 真实引导广播触发（handleGuidance 里置 navActive），
        //   所以这里只认 navActive，最省事也最不容易误判。
        if (!view.navActive) {
            injDiag("非导航态 → 不采用注入路线");
            return false;
        }
        File f = pickRouteFile();
        if (f == null) {
            injDiag("无可用路线文件");
            return false;
        }

        long mt = f.lastModified();
        long ageMs = System.currentTimeMillis() - mt;
        if (view.navActive) {
            // ★ 导航中：只要文件不是特别旧就用。
            //   ★★ 不要在这里把 naviStartMs 设成"现在" —— 那会让 app 重启后
            //      把文件里本条导航的路线判成"过期"，重新导航时又会误判。
            //      naviStartMs 只该由「检测到重新规划」时更新。
            if (ageMs > 30 * 60 * 1000L) return false;
        } else {
            if (ageMs > 3 * 60 * 1000L) return false;   // 非导航时用旧的会画成鬼图
        }

        if (mt != injMs) {
            injPts = parseRouteFile(f);
            // ★★ 时效校验：路线文件必须是「本次导航」生成的。
            //   上一条路线的残留文件如果终点碰巧也在目的地附近（同一起点、同一片区域很常见），
            //   终点校验拦不住 —— 于是「该右转的地方画成左转」。
            //   这种错最难查：数据本身没毛病，只是过期。
            //   ★ 不直接丢弃（那样抓不到新数据时会一条线都没有），改成「只信前 400 米」：
            //     前 400 米是从车现在的位置出发的，和当前导航一致；远处的弯不画就不会错。
            //   ★ 现在 gbl 路线也看时间：重新规划时 naviStartMs 会更新，
            //     比它早 5 秒以上的一律算上一轮的残留（用户要的「重新导航就重新取」）。
            // ★★ gbl 路线不走这条时间判断：高德是「先建路、后发广播」，
            //    agent 写文件天然比我们检测到重新规划早几百毫秒，用时间卡必然误杀。
            //    重新规划时靠 injMs=0 强制重读文件即可 —— agent 一旦抓到新路线，
            //    文件 mtime 变化，下一次读就是新数据。
            if (!injFromGbl && naviStartMs > 0 && injFileT > 0 && injFileT < naviStartMs - 5000L) {
                long lag = (naviStartMs - injFileT) / 1000;
                injDiag("路线文件比本次导航早 " + lag + " 秒 → 丢弃，等新一轮");
                injMs = 0;
                if (view.diagText != null) view.diagText = null;   // 顺手清掉旧红字
                return false;
            }
            injStale = false;
            // ★ 终点校验：addRouteInfo / 部分入口给的是「片段路线」，终点不在目的地附近。
            //   拿它画就会变成"另一条路"。终点离目的地太远就丢弃，退回广播算路。
            //   ★★ gbl（高德 native）豁免这条：它就是高德正在画的那条线，不可能是片段；
            //      而 dest 是高德广播发的，重新规划后它并不会跟着更新（实测仍停在上一轮
            //      的目的地），拿它去拦反而把正确的新路线全拦掉了。
            if (!injFromGbl && injPts != null && injPts.size() > 1 && destLat != 0) {
                double[] e = injPts.get(injPts.size() - 1);
                double dEnd = RoadNet.dist(e[0], e[1], destLat, destLng);
                if (dEnd > 800) {
                    flog(HudService.this, "注入路线终点距目的地 " + Math.round(dEnd)
                            + "m → 判定为片段/旧路线，丢弃");
                    injMs = 0;
                    return false;
                }
            }
            injFull = null;
            // 解析失败（比如权限没放开）不要把 mtime 记住，否则永远不再重试
            injMs = (injPts != null && injPts.size() >= 2) ? mt : 0;
        }
        if (injPts == null || injPts.size() < 2) {
            injDiag("解析后点数不足 (" + (injPts == null ? "null" : injPts.size()) + ")");
            return false;
        }

        if (injFull == null) {
            // ★ 点数够密就直接用，不要串联！
            //   新旧两种抓取方式给的点数差别巨大：
            //     getSegEndPointList()      → 6~20 个段终点（稀疏，必须靠 A* 补细节）
            //     getSegmentInfo(i).getPoints() → 几十到几百个原始点（本身就是完整路线）
            //   把 271 个真实点再拿去 A* 串联，相当于把正确答案重新猜一遍，
            //   实测 5 段接不上直接连、偏差 122 米 —— 越串越歪。
            if (injPts.size() >= 50) {
                injFull = injPts;
                if (System.currentTimeMillis() - injLoggedMs > 5000) {
                    injLoggedMs = System.currentTimeMillis();
                    flog(this, "★注入路线生效(密集点直用): " + injPts.size() + " 点，不串联");
                }
            } else {
                injFull = stitchRoute(injPts);
            }
            if (injFull != null && injFull.size() >= 2 && System.currentTimeMillis() - injLoggedMs > 5000) {
                injLoggedMs = System.currentTimeMillis();
                flog(this, "★注入路线生效: " + injPts.size() + " 锚点 → " + injFull.size() + " 点");
            }
        }
        if (injFull == null || injFull.size() < 2) return false;

        // 车可能在中途：从车附近开始画，别把走过的那段也画出来（否则就是"绿线拖到车尾"）
        // ★★ 但车如果压根不在路线附近（GPS 还没定位 / 刚开导航 / 路线是上一轮的），
        //    就绝不能裁 —— 否则「最近点」会落到路线中段，屏幕上看就只剩一小截绿线。
        //    这正是「一上来不是完整绿线」的第二个成因（第一个是文件压根没同步进来）。
        int ni = -1;
        if (view.carLat != 0 && view.carLng != 0) {
            ni = nearestIdxOf(injFull, view.carLat, view.carLng);
            double dNear = RoadNet.dist(view.carLat, view.carLng,
                    injFull.get(ni)[0], injFull.get(ni)[1]);
            if (dNear > 300) {
                injDiag("车离路线 " + Math.round(dNear) + "m (>300m) → 不裁剪，整条画");
                ni = -1;    // 走不到这段路上，就别按它裁
            }
        }

        // ★ 车头只在「完全没有方向」时才用路线走向初始化。
        //   之前是无条件跟随路线方向（差 >8° 就改），结果车还没转，
        //   路线点已经跨过弯心了 —— 地图比车先转，体感很怪。
        //   正确：行驶中由 GPS bearing 决定（平滑跟随），路线方向只负责"起步时不歪"。
        if (injFull.size() >= 2 && view.bearing == 0f && !view.bearingValid) {
            int from = Math.min(ni, injFull.size() - 2);
            int to = Math.min(injFull.size() - 1, from + 2);
            if (to > from) {
                float brg = (float) RoadNet.bearing(injFull.get(from), injFull.get(to));
                flog(this, "车头初始化(路线走向): 0° → " + Math.round(brg) + "°");
                view.bearing = brg;
                view.bearingLocked = brg;
            }
        }

        // ★ 起点要「插值到车的精确位置」，不能直接用最近的路线点。
        //   路线点间隔 20~60 米，如果从最近点开始画，车已经开过这个点十几米了，
        //   屏幕上就会留一小截绿线尾巴在车头后面（用户反馈的现象）。
        //   做法：在 ni ~ ni+1 这条边上求车的投影点，从投影点开始画。
        List<double[]> show;
        if (ni >= 0 && ni < injFull.size() - 1) {
            double[] a = injFull.get(ni), b = injFull.get(ni + 1);
            double[] p0 = projOnSeg(a, b, view.carLat, view.carLng);
            show = new ArrayList<>();
            show.add(p0);
            for (int i = ni + 1; i < injFull.size(); i++) show.add(injFull.get(i));
        } else if (ni > 0) {
            show = injFull.subList(ni, injFull.size());
        } else {
            show = injFull;
        }
        // ★ 路口转向箭头必须跟着注入路线走。
        //   以前只画在广播算出的路口点（turnPointLat/Lng）上，走注入路线分支时这个点
        //   还是上一次广播分支留下的旧位置 —— 箭头会出现在一个跟路线没关系的地方。
        //   这里直接从路线几何取：沿路线走「高德说的剩余距离」就是下一个转向点。
        int kk = ni < 0 ? 0 : ni;
        double accSeg = 0;
        double segTarget = view.segRemainM;
        if (segTarget > 0) {
            while (kk + 1 < injFull.size() && accSeg < segTarget) {
                accSeg += RoadNet.dist(injFull.get(kk)[0], injFull.get(kk)[1],
                        injFull.get(kk + 1)[0], injFull.get(kk + 1)[1]);
                kk++;
            }
        }
        synchronized (routeLock) {
            // 过期路线只信前 400 米（trustedM 默认值），完整路线不受截断
            view.routeTrusted = !injStale;
            view.route = new ArrayList<>(show);
            injectedActive = true;         // 锁住：后续本地算路不许覆盖
            // 注入路线是全程，别让广播分支算出的"短线视野"（约 200m）把画面压小
            view.autoViewMeters = 0f;
            if (!injStale) view.diagText = null;   // 路线新鲜，撤掉提示
            if (segTarget > 0 && kk < injFull.size() && view.turnIcon > 0) {
                view.turnPointLat = injFull.get(kk)[0];
                view.turnPointLng = injFull.get(kk)[1];
                view.turnArrowDir = view.turnIcon;
            } else {
                view.turnArrowDir = 0;      // 没有可信的转向点就别画箭头
            }
        }
        lastTraceHow = "注入路线(" + injPts.size() + "锚点)";
        return true;
    }

    /**
     * @param force 忽略最小间隔（目的地变化、高德重算等确定性事件用）
     */
    private void requestRoute(boolean force) {
        long now = System.currentTimeMillis();
        if (!force && now - lastRouteTryMs < 250) return;
        lastRouteTryMs = now;
        // 单次算路 3~30ms，忙说明刚刚有一次在跑，直接丢弃本次请求即可（下一帧会再来）
        if (routeBusy) return;
        // 导航已结束就不要再算：高德退出后广播全变成 0，可"剩余里程跳变"这类信号
        // 还会误触发，算出一条 100km 的鬼路线塞进绘制层。
        if (!view.navActive && !simMode) return;

        // ★ v9.0：优先用「注入路线」
        //   frida 在元境内部抓到真实 PathInfo（几百个精确坐标点），比广播那两步可靠得多。
        //   ★ 必须放在 net.loaded 检查之前：注入路线自带完整坐标，压根不需要本地路网。
        //     以前放在后面，路网加载中（7.9MB，开机要几秒）/ 加载失败时，
        //     明明抓到了真实路线，却连一条线都画不出来。
        if (tryInjectedRoute()) return;

        if (!net.loaded) { flog(this, "算路跳过：路网未就绪"); return; }
        if (view.carLat == 0) return;

        // ══ 只读广播，不算路 ═══════════════════════════════════════
        //   第一条：ICON                + SEG_REMAIN_DIS      → 走 d1 转向 t1
        //   第二条：NEXT_NEXT_TURN_ICON + NEXT_SEG_REMAIN_DIS → 再走 d2 转向 t2
        //   方向由「转到那边是否真有路」决定，不用车头去猜。
        double d1 = view.segRemainM;
        if (d1 <= 0 || d1 > 3000) {
            synchronized (routeLock) { view.route = null; }
            return;
        }
        // 车没动就别重算：停车时 GPS 会漂几十厘米到几米，广播每秒刷新，
        // 每帧重算会让绿线端点轻微抖。车不动、画面就不动，看着才稳。
        if (!view.bearingValid && view.route != null && lastRouteFromLat != 0
                && RoadNet.dist(view.carLat, view.carLng, lastRouteFromLat, lastRouteFromLng) < 3.0) {
            return;
        }
        final int t1 = view.turnIcon;
        final int t2 = view.turnIcon2;
        double d2x = (t2 > 0 && view.nextSegRemainM > 0 && view.nextSegRemainM <= 3000)
                ? view.nextSegRemainM : -1;
        // ★ 绝不伪造距离。
        //   之前为了让掉头"看得见"，我把 d1 从 1 米补到 60 米，
        //   结果高德明明说"现在掉头"，HUD 却画了一条 60 米的直行再掉头 ——
        //   用户一眼就看出来"完全不一样"。
        //   高德说 1 米就是 1 米。要看得见，靠掉头之后那段（d2）撑长度，不靠编。
        final double d2 = d2x;

        if (routeBusy) return;
        routeBusy = true;
        final double cLat = view.carLat, cLng = view.carLng;
        final double fD1 = d1, fD2 = d2;
        // ── 车头：三个来源，按可靠度排
        //
        //   ① GPS 位移方向 —— 车在动时唯一的真实观测
        //   ② 上次路线第一段的走向 —— 车停着、刚算过线时最靠谱
        //   ③ SharedPreferences 残留值 —— 最差：可能是几小时前、在另一条路上留下的
        //
        // ★「鬼图」的根源就在这：停车时 GPS 不给 bearing，直接用 ③ 的残留值去判
        //   「朝屏幕上方那侧」，一旦残留值和实际差 180°，绿线就画到车尾去了。
        float useBrg = view.bearing;
        boolean useBrgOk = view.bearingValid;
        String brgFrom = "GPS";
        // 注：高德的 CAR_DIRECTION 也试过，但元境这条字段一直是 0（不管车朝哪），
        //     拿它当车头会把画面直接拧到正北。所以只用 GPS 和「上次线路走向」。
        if (!useBrgOk && lastHeading >= 0) {
            useBrg = lastHeading;
            useBrgOk = true;
            brgFrom = "上次线路走向";
        }
        // ④ 都不可用（刚重启、停车、没有历史）→ 用「车 → 目的地」的大方向
        //
        //   比 SharedPreferences 里的残留值靠谱得多：那个可能是几小时前在另一条路上
        //   留下的 270°，直接决定绿线画到前面还是车尾。长途导航时目的地方向和车头
        //   基本一致；只在掉头场景会偏，而掉头有专门的 t1==3 分支。
        //   注意 useBrgOk 保持 false —— 后面「按线路几何校正车头」还得继续生效。
        if (!useBrgOk && destLat != 0 && cLat != 0) {
            useBrg = (float) RoadNet.bearing(cLat, cLng, destLat, destLng);
            brgFrom = "目的地方向";
        }
        if (!useBrgOk && brgFrom.equals("GPS")) brgFrom = "残留值";
        // 算线用的车头必须和绘制用的车头一致，否则线是斜的
        if (!view.bearingValid && angDiff(useBrg, view.bearing) > 10f) {
            flog(this, "车头取「" + brgFrom + "」："
                    + Math.round(view.bearing) + "° → " + Math.round(useBrg) + "°");
            view.bearing = useBrg;
        }
        final float fBrg = useBrg;
        final boolean fBrgOk = useBrgOk;
        // 高德对「没有正式名字的路」统一叫「无名道路」，OSM 里不存在这个名字。
        // 拿它去路名索引里查是白费劲，还会把失败原因盖成一句误导人的"找不到"。
        String nr = view.amapNextRoad;
        if (nr != null && (nr.length() < 2 || nr.startsWith("无名") || nr.contains("无名道路"))) nr = null;
        final String fNextRoad = nr;
        final RoadNet fNet = net;
        final java.util.concurrent.ExecutorService ex = routeExec;
        if (ex == null) { routeBusy = false; return; }
        ex.execute(new Runnable() {
            @Override public void run() {
                try {
                    // ① 先按高德给的路名在真实路网里定位（最准）
                    //    掉头时不能用 —— 路名指的是「掉头之后要走的路」，
                    //    照它画会变成"往前开"，而高德明明是要你往回走。
                    List<double[]> g = (t1 == 3 || fNextRoad == null) ? null
                            : traceByRoadName(fNet, cLat, cLng, fNextRoad, fD1);
                    if (g == null && t1 != 3 && fNextRoad == null) {
                        lastTraceStop = "路名无效(高德给的是无名道路)";
                    }
                    if (g != null && g.size() > 1) {
                        // ★ 用车头校正方向（解决"重启后绿线画到车尾"）
                        //
                        // 停车时 GPS 的 bearing 是无效的，view.bearing 用的是
                        // SharedPreferences 里上次的残留值 —— 可能几小时前、
                        // 甚至在另一条路上。方向一错，整条线就反了。
                        //
                        // 但 A* 这条线是纯几何的：从车算到"高德说的那条路"的最近点。
                        // 它第一段的方位角，就是车此刻该朝的方向。
                        // 而且长度已经和 SEG_REMAIN_DIS 校验过（对不上早就放弃了），
                        // 所以这个方向是可靠的。
                        //
                        // 掉头（t1==3）不能用来校正 —— 那本来就该朝反方向。
                        if (!fBrgOk && t1 != 3) {
                            float roadBrg = (float) RoadNet.bearing(g.get(0), g.get(1));
                            if (angDiff(roadBrg, view.bearing) > 25f) {
                                flog(HudService.this, "车头校正 "
                                        + Math.round(view.bearing) + "° → "
                                        + Math.round(roadBrg) + "°（按目标路几何）");
                                view.bearing = roadBrg;
                            }
                        }

                        // 到路口之后，继续沿新路走 NEXT_SEG_REMAIN_DIS 米，
                        // 让绿线穿过路口，而不是停在路口断掉。
                        final double turnLat = g.get(g.size() - 1)[0];
                        final double turnLng = g.get(g.size() - 1)[1];
                        java.util.List<double[]> full = new java.util.ArrayList<>(g);
                        // 高德不是每次都发第二步（实测：普通右转 223m 那条广播里
                        // NEXT_SEG_REMAIN_DIS 整个字段都不存在）。
                        // 没有就用一段固定长度把线延伸出去 —— 这是"画面上别断"，
                        // 不是伪造导航指令：真正的转向和距离仍然只认广播。
                        final boolean ext = fD2 <= 0;
                        // 2026-10-31 用户要求：不要自己延伸。
                        // 延伸段是靠转向推出来的方向接路，拐错一次整条线就"对不上"，
                        // 反而让人怀疑前面的绿线也不准。绿线只画高德真正指到的那一段。
                        if (USE_CONTINUE) {
                            float inBrg = (float) RoadNet.bearing(
                                    g.get(Math.max(0, g.size() - 2)), g.get(g.size() - 1));
                            float afterBrg = inBrg;
                            if (t1 == 1) afterBrg = inBrg - 90f;
                            else if (t1 == 2) afterBrg = inBrg + 90f;
                            else if (t1 == 3) afterBrg = inBrg + 180f;
                            continueAlong(fNet, g, ext ? 120 : fD2, afterBrg, full);
                        }
                        if (full.size() > g.size()) g = full;
                        // 记下路口位置，HudView 会在那里画一个白色转向箭头
                        view.turnPointLat = turnLat;
                        view.turnPointLng = turnLng;
                        view.turnArrowDir = t1;
                    }
                    if (g == null || g.size() < 2) {
                        // ② 路名用不上，退回「沿当前路走广播距离 + 按转向接路」
                        g = traceByBroadcast(fNet, cLat, cLng, fBrg, fBrgOk, t1, fD1, t2, fD2);
                    }
                    boolean ok = g.size() >= 2;
                    // ── 方向翻转保护（鬼图的最后一道保险）
                    //
                    // 车几乎没动（<8 米），新算出来的线第一段走向却和老线差了 120° 以上
                    // —— 这不可能是真的掉头，只可能是「朝屏幕上方那侧」判反了。
                    // 这种情况宁可保留旧线，也不要把整条绿线翻到车尾去。
                    if (ok && g.size() >= 2) {
                        List<double[]> oldR = view.route;
                        if (oldR != null && oldR.size() >= 2) {
                            double moved = RoadNet.dist(cLat, cLng, lastRouteFromLat, lastRouteFromLng);
                            float bOld = (float) RoadNet.bearing(oldR.get(0), oldR.get(1));
                            float bNew = (float) RoadNet.bearing(g.get(0), g.get(1));
                            if (moved < 8 && angDiff(bOld, bNew) > 120f) {
                                flog(HudService.this, "方向翻转保护：车没动("
                                        + Math.round(moved) + "m)，新线 " + Math.round(bNew)
                                        + "° vs 旧线 " + Math.round(bOld) + "° → 保留旧线");
                                return;
                            }
                        }
                    }
                    if (injectedActive) { flog(HudService.this, "注入路线优先，跳过本地算路"); return; }
                    synchronized (routeLock) { view.route = ok ? g : null; }
                    view.trustedM = 1e9;          // 全是广播给的，没有推测段
                    view.routeTrusted = ok;
                    view.routeIsGuide = true;     // 末端小圆点，不画终点旗
                    // 视野按「实际画出来的线长」给，1.25 倍刚好让线占满屏幕、
                    // 又留一点余量看到路口。之前用 fD1*1.6，线只占屏幕 40%，
                    // 加上透视压缩，看起来像"只有十几米"。
                    double drew_len = polyLen(g);
                    view.autoViewMeters = (float) Math.max(150.0,
                            Math.min(900.0, drew_len * 1.25));
                    // 车头不参与画线，也不由绿线反推。
                    //
                    // 之前试过「车头跟着绿线走」，结果是：路口处正向/反向
                    // 都能接上时，判定在两者间来回切 → bearing 每次翻 180° →
                    // 整张地图不停打转。这是自找的。
                    //
                    // 车头只认一个来源：车真的在动时，GPS 位移方向。
                    // 不动就保持上次的值（v4.5 的老做法，实测最稳）。
                    lastRouteOkMs = System.currentTimeMillis();
                    lastRouteFromLat = cLat;
                    lastRouteFromLng = cLng;
                    flog(HudService.this, "广播线 " + g.size() + "点"
                            + " | " + turnName(t1) + "@" + Math.round(fD1) + "m"
                            + (fD2 > 0 ? " → " + turnName(t2) + "@" + Math.round(fD2) + "m" : "")
                            + " | 方向:" + lastTraceHow
                            + (fD2 <= 0 ? "(无第二步,延伸120m)" : "")
                            + (lastTraceStop.isEmpty() ? "" : " | 停在:" + lastTraceStop));
                    main.post(new Runnable() {
                        @Override public void run() { view.postInvalidateOnAnimation(); }
                    });
                } catch (Throwable t) {
                    flog(HudService.this, "广播线异常: " + t);
                } finally {
                    routeBusy = false;
                }
            }
        });
        // 注意：这里不能写 return，否则下面的 if (USE_ASTAR) 会被判成不可达语句。
        // 新线走独立线程，主线程到这就可以结束了；USE_ASTAR=false 时下面整块跳过。

        if (USE_ASTAR) {
        // ── 以下走旧的 A* 算路路径（USE_GUIDE_ONLY=false 时才到这）
        final double slat = view.carLat, slng = view.carLng;
        final double dLat = destLat, dLng = destLng;
        // ★ 车头朝向：锁定起点的出发方向，车不能原地掉头，必须"先往前开、到路口再掉头"。
        //   停车时 GPS 不给 bearing，此时 view.bearing 只是上次的残留值，拿它锁方向会把路线带偏
        //   （还会被"路线方向校准"越校越歪）→ 不可靠时不锁，让 A* 自由选。
        final float hd = view.bearingValid ? view.bearing : -1f;
        // 高德的下一步动作 + 距离 → 约束算路落在同一个路口、同一个转向上。
        // 没有几何数据，这是唯一能让绿线跟导航对得上的抓手。
        final int amapTurn = (view.segRemainM >= 0 && view.segRemainM < 3000) ? view.turnIcon : -1;
        final double amapTurnDist = view.segRemainM;
        // 第二步：距离 = 第一步距离 + NEXT_SEG_REMAIN_DIS
        final int amapTurn2 = (view.turnIcon2 >= 0 && view.nextSegRemainM > 0) ? view.turnIcon2 : -1;
        final double amapTurn2Dist = amapTurnDist + view.nextSegRemainM;
        // 优先用滚动骨架（越开越长），退化为当下的两步
        int[] sk1 = skTurn;
        double[] sk2 = skDist;
        if (sk1 == null || sk1.length == 0) {
            sk1 = amapTurn >= 0 ? new int[]{amapTurn, amapTurn2} : null;
            sk2 = amapTurn >= 0 ? new double[]{amapTurnDist, amapTurn2Dist} : null;
        }
        final int[] guideTurns = sk1;
        final double[] guideDists = sk2;
        final long reqMs = now;
        routeBusy = true;

        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    long t0 = System.currentTimeMillis();

                    // ── 长途走快速路径
                    // 8 方向枚举 × 多步锚定 = 十几次 A*。重庆→成都（278km）实测要 12 秒，
                    // 用户会以为死机。长途本来就有导航指路、车头也基本准，没必要枚举。
                    boolean longTrip = RoadNet.dist(slat, slng, dLat, dLng) > 50000;

                    // 第一步：先用「完整锚定」枚举车头方向（停车时才知道车头朝哪）
                    float bestHd = hd;
                    if (hd < 0) {
                        if (longTrip) {
                            // 长途：直接取「车→目的地」的方位角，省掉 8 次 A*
                            bestHd = (float) RoadNet.bearing(slat, slng, dLat, dLng);
                        } else {
                        // 评分顺序很关键：先看「能跟高德对上几步」，再比路线长短。
                        // 只按长短选，会选出一个要掉头的方向 —— 绿线掉头、指令却写右转。
                        int bestSteps = -1;
                        double bestLen = 1e18;
                        float bestA = -1;
                        for (int a = 0; a < 360; a += 45) {
                            List<double[]> cand = net.route(slat, slng, dLat, dLng, a,
                                    guideTurns, guideDists);
                            double L = totalLen(cand, slat, slng);
                            if (L <= 0) continue;
                            int st = net.lastAnchorSteps;
                            if (st > bestSteps || (st == bestSteps && L < bestLen)) {
                                bestSteps = st; bestLen = L; bestA = a;
                            }
                        }
                        if (bestA >= 0) bestHd = bestA;
                        }
                    }

                    // 第二步：锚定几成，由「路线长短」说话。
                    // 高德的路在我们路网里可能走不通（缺路/断头），强行按它锚定就会绕圈 ——
                    // 所以从「不锚定」到「全锚定」都算一遍，取最短的那条。
                    // 路网能走通时锚定版自然最短，跟高德一致；走不通就自动降级，至少不绕。
                    // v4.5：最多锚 6 步（沿途每个转弯都当约束）。
                    // 唯一保留的例外是长途：268km 跑 6 步锚定实测要 12 秒，用户会以为死机。
                    int maxStep = guideTurns == null ? 0
                            : Math.min(guideTurns.length, longTrip ? 1 : 6);
                    List<double[]> r = null;
                    double bestLen2 = 1e18;
                    int chosenK = -1;
                    int chosenSteps = -1;
                    // route() 每调用一次就覆盖 net.anchorPath()（8 方向枚举 + 多步锚定会调很多次），
                    // 所以选中哪一次，就在那一刻把锚定段拷下来，否则拿到的是最后一次调用的结果。
                    java.util.List<double[]> anchorSnap = null;
                    for (int k = 0; k <= maxStep; k++) {
                        int[] tt = null;
                        double[] dd = null;
                        if (k > 0) {
                            tt = java.util.Arrays.copyOf(guideTurns, k);
                            dd = java.util.Arrays.copyOf(guideDists, k);
                        }
                        List<double[]> cand = net.route(slat, slng, dLat, dLng, bestHd, tt, dd);
                        double L = totalLen(cand, slat, slng);
                        if (L <= 0) continue;
                        int st = net.lastAnchorSteps;
                        // v4.5 原规则：锚定步数多的优先；但长度比最优长出 35% 以上就放弃（说明绕圈了）
                        if (r == null || (st > chosenSteps && L < bestLen2 * 1.35) || L < bestLen2 * 0.98) {
                            bestLen2 = Math.min(bestLen2, L);
                            r = cand; chosenK = k; chosenSteps = st;
                            anchorSnap = new java.util.ArrayList<>(net.anchorPath());
                        }
                        if (k == 0 && r == null && cand != null) { r = cand; bestLen2 = L > 0 ? L : 1e18; }
                    }
                    if (r == null) r = net.route(slat, slng, dLat, dLng, bestHd, guideTurns, guideDists);
                    float usedHd = bestHd;
                    long cost = System.currentTimeMillis() - t0;

                    // 路网吸附点离车有 10~40m → 把真实 GPS 位置插到最前面，绿线才从车标出发
                    if (r != null && !r.isEmpty()) r.add(0, new double[]{slat, slng});
                    r = RoadNet.densify(r, 25);          // 25m 加密，绿线才顺滑

                    if (r != null && r.size() > 1) {
                        // ══ v4.5 原版逻辑（用户实测最完美的一版）══════════════
                        // 绿线 = A* 算出的完整路线，只画到「高德确认过的距离」为止。
                        // trustedM = 最后一步距离 + 90 米余量，下限 120 米。
                        // 到点就断，不画虚线、不猜后续。
                        // ★ 合理性检查：本地路网缺路/断头时，A* 会绕出一条 100 公里的"鬼路线"
                        //   （实测 99967m）。长于直线 2.5 倍且超过 5km 就判定不可信，不画。
                        double straightM = RoadNet.dist(slat, slng, dLat, dLng);
                        double routeM = totalLen(r, slat, slng);
                        boolean absurd = routeM > 5000 && routeM > straightM * 2.5;
                        if (absurd) {
                            flog(HudService.this, "路线不可信（直线 " + Math.round(straightM)
                                    + "m / 算出 " + Math.round(routeM) + "m）→ 不画绿线");
                        }
                        if (injectedActive) { flog(HudService.this, "注入路线优先，跳过 A*"); return; }
                        synchronized (routeLock) { view.route = absurd ? null : r; }

                        double trust = 150;
                        if (guideDists != null && guideDists.length > 0) {
                            trust = guideDists[guideDists.length - 1] + 90;
                        } else if (amapTurn2Dist > 0) {
                            trust = amapTurn2Dist + 90;
                        } else if (amapTurnDist > 0) {
                            trust = amapTurnDist + 90;
                        }
                        if (trust < 120) trust = 120;
                        view.trustedM = trust;
                        view.routeTrusted = chosenK > 0;
                        view.routeIsGuide = false;
                        // 路线复杂 → 自动放大视野（v4.4 的行为）
                        view.autoViewMeters = calcAutoView(r);
                        lastRouteOkMs = System.currentTimeMillis();
                        lastRouteFromLat = slat;
                        lastRouteFromLng = slng;
                        // 车头校准（v4.5 原版）：只在「还没校准过」时校一次，之后不再改。
                        //
                        // 只校一次很关键 —— 每次算路都纠一遍的话，路线一换车头就跟着跳，
                        // 视角会像被人掰来掰去。停车时校出来的方向虽然不完美，但至少稳定。
                        if (!view.bearingValid && !view.bearingCalibrated && view.amapCarDir < 0) {
                            float nb = (usedHd >= 0) ? usedHd
                                    : (r.size() >= 3 ? (float) RoadNet.bearing(r.get(1), r.get(2)) : -1f);
                            if (nb >= 0) {
                                view.bearing = nb;
                                view.bearingCalibrated = true;
                            }
                        }
                        flog(HudService.this, "算路 " + cost + "ms " + r.size() + "点"
                                + " | 车头" + Math.round(usedHd) + "°"
                                + " | 高德 " + turnName(amapTurn) + "@" + Math.round(amapTurnDist) + "m"
                                + (amapTurn2 >= 0 ? "→" + turnName(amapTurn2) + "@" + Math.round(amapTurn2Dist) + "m" : "")
                                + " | 绿线 " + describeRouteTurn(r)
                                + (guideTurns != null ? " | 骨架" + guideTurns.length + "步" : "")
                                + " | 采用" + chosenK + "步(锚" + chosenSteps + ") 长度" + Math.round(bestLen2) + "m"
                                + " | 视野" + Math.round(view.autoViewMeters) + "m"
                                + " | " + net.dbgAnchor);
                        main.post(new Runnable() {
                            @Override public void run() { view.postInvalidateOnAnimation(); }
                        });
                    } else {
                        flog(HudService.this, "算路为空 " + cost + "ms，保留旧路线 | dest="
                                + String.format(java.util.Locale.US, "%.5f,%.5f", dLat, dLng));
                    }
                } catch (Throwable t) {
                    flog(HudService.this, "算路失败: " + t);
                } finally {
                    routeBusy = false;
                    // 算路期间目的地又变了（高德连续重算）→ 补算一次，别丢掉最后一版
                    if (Math.abs(destLat - dLat) > 3e-6 || Math.abs(destLng - dLng) > 3e-6) requestRoute(true);
                }
            }
        }, "route").start();
        }
    }

    /**
     * 车标周边路网，低频刷新。
     * 半径要按「窗口横向半宽」算，不能只看 VIEW_METERS —— 窗口是宽扁的，
     * 横向可见范围往往是纵向的 2~3 倍，旧版按 1.2×VIEW_METERS 取会导致左右两侧缺线。
     */
    /**
     * 检查当前所在城市的路网是否可用；不可用就提示下载对应省的离线包。
     *
     * 判断依据：拿当前位置查 2 公里内的路，少于 5 条就认为「本地路网不覆盖这里」。
     * 内置包是重庆的，外地用户装上去看到的就是一片空白 —— 这个提示就是给他们的。
     */
    private void checkCityCoverage(double lat, double lng) {
        try {
            Provinces.P p = Provinces.find(lat, lng);
            if (p == null) return;
            if (MapPack.isActive(this, p.slug)) {
                flog(this, "地图包已就位: " + p.name);
                return;
            }
            if (!net.loaded) {
                flog(this, "路网未加载，跳过城市检测");
                return;
            }
            List<RoadNet.Road> near = net.nearRoads(lat, lng, 2000);
            int n = near == null ? 0 : near.size();
            if (n >= 5) {
                flog(this, "位置在 " + p.name + "，内置路网覆盖正常(" + n + " 条)，无需下载");
                return;
            }
            flog(this, "★当前在 " + p.name + "，内置路网不覆盖（2km 内仅 " + n
                    + " 条路）→ 需要下载 " + p.slug + " 地图包");
            notifyNeedMapPack(p);
        } catch (Throwable t) {
            flog(this, "城市检测异常: " + t);
        }
    }

    /** 提示用户下载地图包（通知点开进控制面板） */
    private void notifyNeedMapPack(Provinces.P p) {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm == null) return;
            // Android 8+ 必须有渠道，否则通知被静默丢弃
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                NotificationChannel ch = new NotificationChannel(
                        CH_MAP, "离线地图包", NotificationManager.IMPORTANCE_DEFAULT);
                ch.setDescription("需要下载当前城市的离线地图");
                nm.createNotificationChannel(ch);
            }
            // Android 8+ 必须有渠道，否则通知被静默丢弃
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                NotificationChannel ch = new NotificationChannel(
                        CH_MAP, "离线地图包", NotificationManager.IMPORTANCE_DEFAULT);
                ch.setDescription("需要下载当前城市的离线地图");
                nm.createNotificationChannel(ch);
            }
            Intent it = new Intent(this, ControlPanel.class);
            it.putExtra("province", p.slug);
            it.putExtra("provinceName", p.name);
            it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            PendingIntent pi = PendingIntent.getActivity(this, 1001, it,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

            Notification.Builder b;
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                b = new Notification.Builder(this, CH_MAP);
            } else {
                b = new Notification.Builder(this);
            }
            b.setSmallIcon(android.R.drawable.stat_sys_download)
                    .setContentTitle("需要下载「" + p.name + "」离线地图")
                    .setContentText("当前位置不在内置地图范围内，点击下载")
                    .setContentIntent(pi)
                    .setAutoCancel(true);
            nm.notify(1001, b.build());
        } catch (Throwable t) {
            flog(this, "提示下载失败: " + t);
        }
    }

    private void refreshNearRoads() {
        if (!net.loaded) return;
        long now = System.currentTimeMillis();
        double lat = view.carLat, lng = view.carLng;
        boolean moved = RoadNet.dist(lat, lng, lastRoadsLat, lastRoadsLng) > 35;
        if (!moved && now - lastRoadsMs < 1200) return;   // 旧版 3s，车一动路网就"跳"
        lastRoadsMs = now;
        lastRoadsLat = lat;
        lastRoadsLng = lng;
        // ★ 必须把坐标捕获成 final 传进线程。
        //   原来线程里又读了一次 view.carLat —— GPS 跳点的那一瞬间（立交桥下、隧道口）
        //   会读到几百米外甚至 0，查询区域里没路 → 返回空列表 → 整个路网被清空。
        //   表现就是「开着开着白线突然全没了」，等下一条 GPS 才恢复。
        final double fLat = lat, fLng = lng;
        if (fLat == 0 || fLng == 0 || Math.abs(fLat) > 90 || Math.abs(fLng) > 180) return;
        new Thread(new Runnable() {
            @Override public void run() {
                int w = view.getWidth() > 0 ? view.getWidth() : 1000;
                int h = view.getHeight() > 0 ? view.getHeight() : 400;
                // 自动视野可能比默认更大，取两者的大的，免得放大后视野边缘没路
                float vm = Math.max(HudView.VIEW_METERS, HudView.autoViewMeters);
                double mpp = vm / (h * 0.78);
                double radius = Math.max(w / 2.0, h * HudView.CAR_Y_RATIO) * mpp * 1.2;
                if (radius < vm) radius = vm;
                List<RoadNet.Road> rs = net.nearRoads(fLat, fLng, radius);
                // ★ 查询为空时保留上一帧的路网，不要清空画面。
                //   真开出路网覆盖范围时旧数据也已经不在视野内，自然看不见，不会画错。
                if (rs == null || rs.isEmpty()) {
                    if (System.currentTimeMillis() - lastEmptyRoadsLogMs > 5000) {
                        lastEmptyRoadsLogMs = System.currentTimeMillis();
                        flog(HudService.this, "路网查询为空 @"
                                + String.format(java.util.Locale.US, "%.5f,%.5f r=%.0fm", fLat, fLng, radius)
                                + " → 保留上次路网");
                    }
                    return;
                }
                view.nearRoads = rs;
                main.post(new Runnable() {
                    @Override public void run() { view.postInvalidateOnAnimation(); }
                });
            }
        }, "near-roads").start();
    }

    // ══════════════════════════════ GPS

    /**
     * 静默补齐定位权限。
     *
     * 车机（这台 Adayo 系统）反复把 COARSE_LOCATION 打回 granted=false，
     * 而系统只要发现"精确已给、大概没给"就会每次启动弹一次授权框 —— 用户每次开 App 都要点一次。
     * manifest 里还声明了 ACCESS_BACKGROUND_LOCATION，Android 11 会为它单独弹窗，已移除。
     *
     * 这里有 root 通道（LocalAdb），直接 pm grant 两个权限，用户就再也不会看到那个框。
     */
    /** 补权限后已经重启过一次服务了吗（防止死循环） */
    private static boolean permRestartDone = false;

    private boolean hasBothLocPerms() {
        return checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION)
                    == android.content.pm.PackageManager.PERMISSION_GRANTED
            && checkSelfPermission(android.Manifest.permission.ACCESS_COARSE_LOCATION)
                    == android.content.pm.PackageManager.PERMISSION_GRANTED;
    }

    /**
     * 开机自补定位权限。
     *
     * 车机每次开机都会把运行时权限重置：FINE 有时留着，COARSE 一定被打回未授权。
     * 少了 COARSE，Android 11 直接拒绝整个定位请求。
     *
     * ★★ 关键坑（2026-11-12 实锤）：
     *   权限缺失时发起过 requestLocationUpdates 的位置请求，会被系统标成
     *   `monitoring location: false` —— **事后把权限补上也不会恢复投递**，
     *   dumpsys 里能看到请求还在、但一帧位置都不给，表现就是永远"等待 GPS"。
     *   只有让进程重新来过才行。所以补到权限后主动重启一次服务。
     *
     * 开机时 adbd 可能还没起来，所以重试 12 次（每次间隔 3 秒）。
     */
    private void ensureLocationPermission() {
        if (hasBothLocPerms()) { permRestartDone = false; return; }
        new Thread(new Runnable() {
            @Override public void run() {
                for (int i = 0; i < 12; i++) {
                    LocalAdb.shell(
                            "pm grant --user 0 com.fox.eagle3 android.permission.ACCESS_FINE_LOCATION; "
                            + "pm grant --user 0 com.fox.eagle3 android.permission.ACCESS_COARSE_LOCATION; "
                            + "appops set com.fox.eagle3 android:fine_location allow; "
                            + "appops set com.fox.eagle3 android:coarse_location allow");
                    if (hasBothLocPerms()) {
                        flog(HudService.this, "★自补定位权限: 成功（第 " + (i + 1) + " 次）");
                        main.post(new Runnable() {
                            @Override public void run() {
                                if (permRestartDone) return;
                                permRestartDone = true;
                                flog(HudService.this,
                                        "★权限已补 → 重启服务，重新注册定位（否则系统不投递）");
                                restartService();
                            }
                        });
                        return;
                    }
                    try { Thread.sleep(3000); } catch (Throwable ignored) { }
                }
                flog(HudService.this, "★自补定位权限: 12 次都没成功（adb 没起来？）");
            }
        }, "perm-fix").start();
    }

    private void startGps() {
        LocationManager lm = (LocationManager) getSystemService(LOCATION_SERVICE);
        if (lm == null) { flog(this, "LocationManager 为 null"); return; }
        // 先解绑再注册，保证"刷新定位"是真的重新请求一次
        try { lm.removeUpdates(this); } catch (Throwable ignored) { }
        for (String p : new String[]{LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER,
                LocationManager.PASSIVE_PROVIDER}) {
            try {
                boolean en = lm.isProviderEnabled(p);
                Location l = null;
                try { l = lm.getLastKnownLocation(p); } catch (Throwable t) { flog(this, "getLast " + p + " 异常: " + t); }
                flog(this, "provider " + p + " enabled=" + en
                        + " last=" + (l == null ? "null" : l.getLatitude() + "," + l.getLongitude()));
                if (!en) continue;
                lm.requestLocationUpdates(p, 200, 0f, this, Looper.getMainLooper());
                flog(this, "  已注册 " + p);
                if (l != null) onLocationChanged(l);
            } catch (Throwable t) {
                flog(this, "GPS " + p + " 失败: " + t);
            }
        }
        // ★★ 这里原来有一段"8 秒无定位就用路网中心占位"的兜底（开发期调试用）。
        //    它会把车画到路网数据的几何中心（重庆北部），用户看到的是完全陌生的地方 —— 这就是"鬼图"。
        //    已删除：无定位时保持 hasFix=false，HudView 会显示"等待 GPS…"，绝不拿假坐标画路网。
    }

    @Override public void onLocationChanged(Location l) {
        if (l == null) return;
        if (simMode) return;                     // 虚拟行驶中，GPS 不覆盖位置
        // ★ 冷启动 / 车库：网络定位会给出几百米误差的点，用它画就是"投影到别处"的鬼图。
        //   精度超过 300m 直接丢弃，宁可显示"等待 GPS"，也不要画错位置。
        if (l.hasAccuracy() && l.getAccuracy() > 300f) return;
        long now = System.currentTimeMillis();
        // ★ 首次定位成功后，检查当前城市的离线地图包是否就位
        if (!cityChecked) {
            cityChecked = true;
            checkCityCoverage(l.getLatitude(), l.getLongitude());
        }
        if (now - lastGpsLogMs > 30000) {        // 心跳日志，不再每条都写（会刷爆文件）
            lastGpsLogMs = now;
            flog(this, "GPS " + String.format(java.util.Locale.US, "%.6f,%.6f", l.getLatitude(), l.getLongitude())
                    + " spd=" + Math.round(view.gpsSpeedMps * 3.6f) + "km/h bearing=" + Math.round(l.getBearing())
                    + " 车头=" + Math.round(view.bearing) + "° route=" + (view.route == null ? 0 : view.route.size()));
        }

        double pLat = view.carLat, pLng = view.carLng;
        boolean hadFix = view.hasFix;

        view.carLat = l.getLatitude();
        view.carLng = l.getLongitude();
        view.gpsSpeedMps = l.hasSpeed() ? l.getSpeed() : 0f;
        // 巡航时高德不广播速度 → 速度栏一直 0，顺便用 GPS 补上
        if (view.curSpeed == 0 && view.gpsSpeedMps > 0.5f) {
            view.curSpeed = Math.round(view.gpsSpeedMps * 3.6f);
        }
        view.fixMs = now;

        // 两次定位之间的实际位移：低速时 GPS 的 bearing 抖动极大（实测能在 109°→208° 之间乱跳），
        // 位移方向反而更可靠，用它作为车头朝向的主来源。
        double mv = hadFix ? RoadNet.dist(pLat, pLng, view.carLat, view.carLng) : 0;
        double moveBrg = mv > 0.8 ? RoadNet.bearing(pLat, pLng, view.carLat, view.carLng) : -1;

        // 停车时 GPS 会抖 3~5m，方向完全随机。若直接拿它当车头，算路会锁错方向，
        // 算出的路线又被用来"校准"车头 —— 越校越歪，地图直接倒过来。
        // 所以位移方向必须「连续几次一致」才算真在移动。
        if (moveBrg >= 0 && mv > 2.0) {
            if (lastMoveBrg >= 0) {
                double d = Math.abs(((moveBrg - lastMoveBrg + 540) % 360) - 180);
                if (d < 50) moveBrgStable++;
                else moveBrgStable = 1;
            } else moveBrgStable = 1;
            lastMoveBrg = moveBrg;
        } else {
            moveBrgStable = 0;
            lastMoveBrg = -1;
        }

        // ── 车头 / 车尾识别
        // GPS 的 bearing 永远等于「位移方向」，倒车时会反 180°，于是车尾被当成车头、整张地图翻转。
        // 判定：低速 + 位移方向与当前车头夹角 > 110° → 当成倒车，车头保持不动，只让位置往回退。
        boolean bv = l.hasBearing() && l.getSpeed() > 1.2f;
        // ★ 停车锁死车头：速度 < 2km/h 时 GPS 只在原地漂，位移方向毫无意义。
        //   原来只要「两次稳定位移」就把 bv 打开，于是停车时车头被反复改写，
        //   画面自己乱转（用户反复反馈的老问题）。
        if (!bv && l.getSpeed() > 2.0f && (moveBrgStable >= 2 || l.hasBearing())) bv = true;
        if (hadFix && moveBrg >= 0 && mv > 1.2 && mv < 45 && l.getSpeed() < 3.5f && moveBrgStable >= 2) {
            double diff = Math.abs(((moveBrg - view.bearing + 540) % 360) - 180);
            if (diff > 110) {
                if (now > reverseUntil) {
                    flog(this, "判定倒车（位移与车头差 " + Math.round(diff) + "°）→ 车头保持 "
                            + Math.round(view.bearing) + "°");
                }
                reverseUntil = now + 2500;
            }
        }
        view.reversing = now < reverseUntil && l.getSpeed() < 3.5f;
        // 真掉头（3 点掉头后往前开）也会长时间反向位移，不能被一直当成倒车 → 速度回升即解除
        if (view.reversing && l.getSpeed() > 3.5f) view.reversing = false;
        if (view.reversing) bv = true;           // 倒车也算朝向有效，只是不更新 bearing

        view.bearingValid = bv;
        if (bv && !view.reversing) {
            // ★ getBearing() 在"没有方位角"时返回 0，而 0° 是正北 —— 会被当成有效值，
            //   车头直接被拉到正北，地图就成了"横着"。必须先用 hasBearing() 判断。
            float nb = -1f;
            if (moveBrg >= 0 && mv >= 3.0) nb = (float) moveBrg;
            else if (l.hasBearing()) nb = l.getBearing();
            if (nb >= 0f && nb < 360f) {
                // 直行/微弯时低通抑制抖动；转弯（>45°）立即跟随。
                // 原来是 >120° 才立即，导致右转/左转之后地图要"磨"好几秒才转过来。
                float dd = Math.abs(((nb - view.bearing + 540) % 360) - 180);
                view.bearing = smoothBearing(view.bearing, nb, dd > 45f ? 1.0f : 0.45f);
                view.bearingCalibrated = true;
                // 记住最后一次有效朝向：停车/重启后 GPS 不再给方位角，靠这个兜底
                getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                        .putFloat("lastBearing", view.bearing).apply();
            }
        }
        view.hasFix = true;
        refreshNearRoads();
        view.postInvalidateOnAnimation();

        // ── 跟随算路
        // v4.0 只在「目的地变化 / 偏航 40m」时重算，而高德重算是静默的（目的地不变），
        // 于是开错路后绿线会一直卡着不动 —— 这就是「要 1 分钟才换新路线」的根因。
        // v4.1 改成持续跟随：车道每移动 30m 或超时 5s 就用当前位置重算，永远贴着导航。
        if (view.navActive && destLat != 0) {
            if (view.route == null || view.route.size() < 2) {
                requestRoute();
            } else {
                double moved = RoadNet.dist(view.carLat, view.carLng, lastRouteFromLat, lastRouteFromLng);
                boolean stale = now - lastRouteOkMs > ROUTE_STALE_MS && view.gpsSpeedMps > 1.2f;
                // 停车时不要按时间定期重算：车没动，路线没理由变，
                // 反复重算反而会因 GPS 抖动换吸附点，让绿线来回跳。
                // 只有「高德的指示变了」（下一步动作或距离变了）才重算。
                long beat = (long) view.turnIcon * 10000000L
                        + (long) (view.segRemainM / 5) * 1000L
                        + (view.turnIcon2 + 1);
                boolean beatChanged = beat != lastBeatKey;
                if (beatChanged) lastBeatKey = beat;
                if (moved > ROUTE_MOVE_M || stale || beatChanged) {
                    requestRoute(true);
                } else {
                    // 绿线现在只是「高德引导段」（通常 200~500m）。拿它算偏航必然误判：
                    // 车一开出引导段就会"离路线 40m 以上"，然后疯狂重算。
                    // 所以只有路线足够长（>25 点 ≈ 600m）时才用这招。
                    if (view.route.size() > 25) {
                        double best = 1e18;
                        for (double[] p : view.route) {
                            double d = RoadNet.dist(view.carLat, view.carLng, p[0], p[1]);
                            if (d < best) best = d;
                        }
                        if (best > 28 && now - lastRouteTryMs > ROUTE_MIN_GAP_MS) {
                            flog(this, "偏航 " + Math.round(best) + "m → 重算");
                            requestRoute(true);
                        }
                    }
                }
            }
        }
    }

    @Override public void onStatusChanged(String p, int s, Bundle e) { }
    @Override public void onProviderEnabled(String p) { }
    @Override public void onProviderDisabled(String p) { }

    // ══════════════════════════════ 工具

    /** 日志同时落文件（logcat 会被广播日志挤掉，调试靠这个） */
    // 日志写文件放后台单线程：主线程每秒 5 次 open/write/close 会直接卡掉渲染
    private static final java.util.concurrent.ExecutorService LOG_EXEC =
            java.util.concurrent.Executors.newSingleThreadExecutor();

    static void flog(final Context ctx, final String s) {
        Log.i(TAG, s);
        final java.io.File dir = ctx.getExternalFilesDir(null);
        if (dir == null) return;
        final String line = new java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US)
                .format(new java.util.Date()) + "  " + s + "\n";
        LOG_EXEC.execute(new Runnable() {
            @Override public void run() {
                try {
                    java.io.File f = new java.io.File(dir, "eagle3.log");
                    if (f.length() > 512 * 1024) f.delete();
                    java.io.FileWriter w = new java.io.FileWriter(f, true);
                    w.write(line);
                    w.close();
                } catch (Throwable ignored) { }
            }
        });
    }

    static int intOf(Bundle b, String k, int def) {
        Object o = b.get(k);
        if (o instanceof Integer) return (Integer) o;
        if (o instanceof Number) return ((Number) o).intValue();   // Long/Short/Byte 都兼容
        if (o instanceof String) { try { return (int) Double.parseDouble((String) o); } catch (Throwable t) { return def; } }
        return def;
    }

    static double dblOf(Bundle b, String k, double def) {
        Object o = b.get(k);
        if (o instanceof Double) return (Double) o;
        if (o instanceof Float) return (Float) o;
        if (o instanceof String) { try { return Double.parseDouble((String) o); } catch (Throwable t) { return def; } }
        return def;
    }

    /** 路线第一个转向的描述（用于和高德指示对比，排查"绿线不跟导航"） */
    static String describeRouteTurn(List<double[]> r) {
        if (r == null || r.size() < 4) return "-";
        // r[0] 是 GPS 点、r[1] 是路网吸附点，这一段是虚接折角，不算真实转向
        double acc = RoadNet.dist(r.get(0)[0], r.get(0)[1], r.get(1)[0], r.get(1)[1]);
        StringBuilder sb = new StringBuilder();
        for (int i = 2; i < r.size() - 1; i++) {
            acc += RoadNet.dist(r.get(i - 1)[0], r.get(i - 1)[1], r.get(i)[0], r.get(i)[1]);
            double b1 = RoadNet.bearing(r.get(i - 1), r.get(i));
            double b2 = RoadNet.bearing(r.get(i), r.get(i + 1));
            double d = ((b2 - b1 + 540) % 360) - 180;
            if (Math.abs(d) > 30) {
                String dir = Math.abs(d) > 150 ? "掉头" : (d > 0 ? "右转" : "左转");
                if (sb.length() > 0) sb.append("→");
                sb.append(dir).append("@").append(Math.round(acc)).append("m");
                if (sb.length() > 40) break;
            }
        }
        return sb.length() == 0 ? "无转向" : sb.toString();
    }

    static String p2s(double lat, double lng) {
        return String.format(java.util.Locale.US, "%.5f,%.5f", lat, lng);
    }

    static String turnName(int t) {
        return t == 1 ? "左" : t == 2 ? "右" : t == 3 ? "掉头" : t == 0 ? "直行" : "?";
    }

    /**
     * 只用高德广播构造绿线 —— 不查路网、不算路。
     *
     * 高德 10001 里只有「转向图标 + 距离」，没有几何。所以画一条示意线：
     *   车位置 → 沿车头方向直行 d1 米 → 按转向角拐 → 再直行 d2 米 → 结束
     *
     * 线不贴合真实道路（毕竟是示意），但它 100% 忠实于广播：
     * 长度就是高德说的距离，拐弯就是高德说的方向。
     * 之前用 A* 算路，即使只截取到确认距离，线的走向仍是本地路网猜的 —— 对不上就是这个原因。
     *
     * @param t1/t2 0 直行 1 左 2 右 3 掉头
     * @param d1/d2 米；d2 <= 0 表示只有一步
     */
    static List<double[]> buildGuideLine(double lat, double lng, float bearing,
                                         int t1, double d1, int t2, double d2) {
        List<double[]> out = new java.util.ArrayList<>();
        out.add(new double[]{lat, lng});
        if (d1 <= 0 || d1 > 5000) return out;

        final double brg = (bearing >= 0 && bearing < 360) ? bearing : 0;
        final double mPerDegLat = 111320.0;
        final double mPerDegLng = 111320.0 * Math.cos(Math.toRadians(lat));

        double turn = 0;
        if (t1 == 1) turn = -90;        // 左
        else if (t1 == 2) turn = 90;    // 右
        else if (t1 == 3) turn = 180;   // 掉头

        boolean hasTurn = turn != 0;
        // 转弯半径：22 米，但要短于两段长度，否则圆弧会超出线段
        double R = 22;
        if (hasTurn) {
            double shorter = (d2 > 0) ? Math.min(d1, d2) : d1;
            R = Math.min(R, shorter * 0.4);
            if (R < 6) { hasTurn = false; R = 0; }
        }

        // 以车位置为原点的米制坐标：x 东、y 北
        double straight1 = hasTurn ? Math.max(0, d1 - R) : d1;
        double x1 = straight1 * Math.sin(Math.toRadians(brg));
        double y1 = straight1 * Math.cos(Math.toRadians(brg));
        out.add(mk(lat, lng, x1, y1, mPerDegLat, mPerDegLng));

        if (hasTurn) {
            double brg2 = (brg + turn + 360) % 360;
            double xT = d1 * Math.sin(Math.toRadians(brg));     // 理论转弯点
            double yT = d1 * Math.cos(Math.toRadians(brg));
            double x2 = xT + R * Math.sin(Math.toRadians(brg2)); // 弧终点
            double y2 = yT + R * Math.cos(Math.toRadians(brg2));

            // 二次贝塞尔过渡：P0=(x1,y1) 控制点=转弯点 P2=(x2,y2)，消除 90° 硬折角
            for (int i = 1; i <= 4; i++) {
                double t = i / 5.0, mt = 1 - t;
                double bx = mt * mt * x1 + 2 * mt * t * xT + t * t * x2;
                double by = mt * mt * y1 + 2 * mt * t * yT + t * t * y2;
                out.add(mk(lat, lng, bx, by, mPerDegLat, mPerDegLng));
            }

            if (d2 > 0 && d2 < 5000) {
                double rest = Math.max(0, d2 - R);
                double x3 = xT + (R + rest) * Math.sin(Math.toRadians(brg2));
                double y3 = yT + (R + rest) * Math.cos(Math.toRadians(brg2));
                out.add(mk(lat, lng, x3, y3, mPerDegLat, mPerDegLng));
            }
        } else if (d2 > 0 && d2 < 5000) {
            // 直行接直行 → 就是继续往前
            double dd = d1 + d2;
            out.add(mk(lat, lng, dd * Math.sin(Math.toRadians(brg)),
                    dd * Math.cos(Math.toRadians(brg)), mPerDegLat, mPerDegLng));
        }
        return out;
    }

    private static double[] mk(double lat, double lng, double xm, double ym,
                               double mPerDegLat, double mPerDegLng) {
        return new double[]{lat + ym / mPerDegLat, lng + xm / mPerDegLng};
    }

    // ═══════════════════════════════════════════════════════════════
    //  按高德广播画线：方向由「距离 + 转向」决定，不由车头决定
    //
    //  高德每秒发两条信息：
    //      ICON                + SEG_REMAIN_DIS       → 走 d1 米后往 t1 转
    //      NEXT_NEXT_TURN_ICON + NEXT_SEG_REMAIN_DIS  → 再走 d2 米后往 t2 转
    //
    //  画法：
    //    1) 车压在哪条路上（只看距离，不看车头）
    //    2) 从车所在位置沿这条路「两个方向」各走 d1 米
    //    3) 哪个方向在 d1 米处真能按 t1 转出去（那里有路），就走那个方向
    //       —— 方向是「广播的转向在那边成立」推出来的，不是车头猜的
    //    4) 转出去之后，沿那条新路走 d2 米，方向同样由 t2 的期望方位定
    //    5) 接不上就停，不猜
    // ═══════════════════════════════════════════════════════════════

    /** 一次「沿路走 N 米」的结果 */
    private static final class Walk {
        final java.util.List<double[]> pts = new java.util.ArrayList<>();
        double[] end;
        float brg;            // 到终点时的行进方向
        boolean complete;     // 是否走满了要求距离（false = 这条路到头了）
    }

    /** 转向图标 → 偏转角 */
    static float turnAngleDeg(int t) {
        switch (t) {
            case 1: return -90f;   // 左
            case 2: return 90f;    // 右
            case 3: return 180f;   // 掉头
            default: return 0f;    // 直行 / 未知
        }
    }

    /**
     * 从 (seg, t) 位置沿路走 meters 米。
     * @param fwd true = 沿点序正向走，false = 反向走
     */
    private static Walk walkRoad(RoadNet.Road r, int seg, double t, boolean fwd, double meters) {
        Walk w = new Walk();
        double ax = r.lat[seg], ay = r.lng[seg];
        double bx = r.lat[seg + 1], by = r.lng[seg + 1];
        double curLat = ax + (bx - ax) * t;
        double curLng = ay + (by - ay) * t;
        w.pts.add(new double[]{curLat, curLng});
        w.end = new double[]{curLat, curLng};

        double[] prev = {curLat, curLng};
        double acc = 0;
        int i = fwd ? seg + 1 : seg;

        while (i >= 0 && i < r.size()) {
            double[] p = {r.lat[i], r.lng[i]};
            double d = RoadNet.dist(prev[0], prev[1], p[0], p[1]);
            if (d <= 0.05) { i += fwd ? 1 : -1; continue; }

            if (acc + d >= meters) {
                double k = (meters - acc) / d;
                double[] e = {prev[0] + (p[0] - prev[0]) * k, prev[1] + (p[1] - prev[1]) * k};
                w.pts.add(e);
                w.brg = (float) RoadNet.bearing(prev, e);
                w.end = e;
                w.complete = true;
                return w;
            }
            acc += d;
            w.pts.add(p);
            w.brg = (float) RoadNet.bearing(prev, p);
            w.end = p;
            prev = p;
            i += fwd ? 1 : -1;
        }
        // 这条路走完了还没到距离
        w.complete = false;
        return w;
    }

    /** 上一次 pickRoadOnce 的方向差（度），配合返回值判断可靠度 */
    private static double lastPickDiff = 999;

    /**
     * 在路口找一条「离开方向接近 wantBrg」的路。半径不够就逐步放宽
     * （OSM 把一条路切成很多短 way，走到头常看不见下一条）。
     */
    private static RoadNet.Road pickRoadAt(RoadNet net, double lat, double lng, float wantBrg,
                                          RoadNet.Road exclude, double radius) {
        RoadNet.Road r = pickRoadOnce(net, lat, lng, wantBrg, exclude, radius);
        if (r == null) r = pickRoadOnce(net, lat, lng, wantBrg, exclude, radius * 2.5);
        if (r == null) r = pickRoadOnce(net, lat, lng, wantBrg, exclude, radius * 4.5);
        return r;
    }

    private static RoadNet.Road pickRoadOnce(RoadNet net, double lat, double lng, float wantBrg,
                                             RoadNet.Road exclude, double radius) {
        java.util.List<RoadNet.Road> cand = net.nearRoads(lat, lng, radius);
        if (cand == null || cand.isEmpty()) return null;

        RoadNet.Road best = null;
        double bestDiff = 999;
        for (RoadNet.Road r : cand) {
            if (r == exclude) continue;
            int bi = nearestIdx(r, lat, lng);
            if (bi < 0) continue;
            if (RoadNet.dist(lat, lng, r.lat[bi], r.lng[bi]) > radius) continue;
            for (int k = -1; k <= 1; k += 2) {
                int j = bi + k;
                if (j < 0 || j >= r.size()) continue;
                float brg = (float) RoadNet.bearing(
                        new double[]{r.lat[bi], r.lng[bi]},
                        new double[]{r.lat[j], r.lng[j]});
                double diff = Math.abs(((brg - wantBrg + 540) % 360) - 180);
                if (diff < bestDiff) { bestDiff = diff; best = r; }
            }
        }
        lastPickDiff = bestDiff;
        // 差超过 75° 基本是别的路（垂直/反向），宁可断也不接错
        if (bestDiff > 75) { lastPickDiff = bestDiff; return null; }
        return best;
    }

    private static int nearestIdx(RoadNet.Road r, double lat, double lng) {
        int bi = -1;
        double bd = 1e18;
        for (int i = 0; i < r.size(); i++) {
            double d = RoadNet.dist(lat, lng, r.lat[i], r.lng[i]);
            if (d < bd) { bd = d; bi = i; }
        }
        return bi;
    }

    /** 从最近顶点出发，选「离开方向最接近 wantBrg」的那一侧 */
    private static int bestStartIdx(RoadNet.Road r, int bi, float wantBrg, boolean[] outFwd) {
        double bestDiff = 1e18;
        int bestJ = -1;
        boolean bestF = true;
        double[] here = {r.lat[bi], r.lng[bi]};
        if (bi + 1 < r.size()) {
            float b = (float) RoadNet.bearing(here, new double[]{r.lat[bi + 1], r.lng[bi + 1]});
            double d = Math.abs(((b - wantBrg + 540) % 360) - 180);
            if (d < bestDiff) { bestDiff = d; bestJ = bi + 1; bestF = true; }
        }
        if (bi - 1 >= 0) {
            float b = (float) RoadNet.bearing(here, new double[]{r.lat[bi - 1], r.lng[bi - 1]});
            double d = Math.abs(((b - wantBrg + 540) % 360) - 180);
            if (d < bestDiff) { bestDiff = d; bestJ = bi - 1; bestF = false; }
        }
        if (outFwd != null) outFwd[0] = bestF;
        return bestJ;
    }

    /**
     * 按「高德说的下一段路名」在真实路网里定位，算出一条到那条路的路线。
     *
     * 这是唯一一条"既贴真实道路、又是高德说的那条路"的路线：
     *   高德广播 NEXT_ROAD_NAME = "嘉瑞大道"
     *   → OSM 里查"嘉瑞大道" → 找离车最近的点
     *   → A* 从车算到那个点
     * 两边说的是同一条真实道路，所以不算猜。
     *
     * 合理性检查：算出的长度要和广播的 SEG_REMAIN_DIS 对得上，
     * 差太远说明 OSM 的同名路不是高德那条（可能分主辅路），放弃。
     *
     * @return null 表示这条路走不通，调用方退回几何画法
     */
    static List<double[]> traceByRoadName(RoadNet net, double lat, double lng,
                                          String name, double expectM) {
        if (net == null || !net.loaded || name == null || name.isEmpty()) return null;
        double[] tgt = net.nearestPointOnNamed(name, lat, lng, 3000);
        if (tgt == null) {
            lastTraceStop = "OSM 里找不到[" + name + "]或太远";
            return null;
        }
        List<double[]> r = net.route(lat, lng, tgt[0], tgt[1], -1, null, null);
        if (r == null || r.size() < 2) {
            lastTraceStop = "算不到[" + name + "]";
            return null;
        }
        double len = polyLen(r);
        if (expectM > 40 && (len > expectM * 2.5 + 150 || len < expectM * 0.35)) {
            lastTraceStop = "长度不符[" + name + "] 算出" + Math.round(len)
                    + "m / 高德说" + Math.round(expectM) + "m";
            return null;
        }
        lastTraceHow = "路名[" + name + "] " + Math.round(len) + "m";
        return r;
    }

    /**
     * 在一条已有路线的末端，沿「进入方向」继续走 meters 米。
     *
     * 用途：绿线原本只画到「下一条路的交汇点」就停了，用户看到的是
     * "还有 400 米左转，绿线画到路口就没了，左转之后一片空白"。
     * 补上转弯之后这段，画面才像一条完整的导航线。
     */
    private static void continueAlong(RoadNet net, List<double[]> r, double meters,
                                      float wantBrg, List<double[]> out) {
        // 只要 2 个点就能定方向（A* 在一条直路上只返回首尾两点）
        if (r == null || r.size() < 2 || meters <= 1) return;
        double[] a = r.get(r.size() - 2);
        double[] b = r.get(r.size() - 1);
        float brg = (float) RoadNet.bearing(a, b);
        // ★ 按「转弯后的方向」接路，不是按当前方向。
        //   之前传 brg：右转 90° 的路和当前方向差 90° > 75°，直接被判成"别的路"，
        //   于是只能接着当前路直着延伸 —— 绿线穿过路口继续走，
        //   高德明明说右转，画面上却是直行，箭头也只能跟着变成直行箭头。
        RoadNet.Road road = pickRoadAt(net, b[0], b[1], wantBrg, null, 30);
        if (road == null) road = pickRoadAt(net, b[0], b[1], brg, null, 30);
        if (road == null) { lastTraceStop = "转弯后接不上路"; return; }
        int bi = nearestIdx(road, b[0], b[1]);
        if (bi < 0) return;
        boolean fwd = chooseSide(road, bi, wantBrg);
        Walk w = walkStraightFromVertex(net, road, bi, fwd, meters);
        for (int i = 1; i < w.pts.size(); i++) out.add(w.pts.get(i));
        if (!w.complete) lastTraceStop = "转弯后只走了" + Math.round(meters) + "m 到头";
    }

    /** 上次为什么停 / 方向怎么定的，写进日志用 */
    static volatile String lastTraceStop = "";
    static volatile String lastTraceHow = "";
    /** 绿线第一段的走向（= 车此刻的实际行进方向）；-1 表示没算出来 */
    static volatile float lastHeading = -1f;
    /** 上次选的方向与位置：车没挪位就沿用，避免路口正反抖动 */
    private static boolean lastPickFwd = true;
    private static boolean hasLastPick = false;
    private static double lastPickLat = 0, lastPickLng = 0;
    private static int lastPickT1 = -99;
    private static long lastPickMs = 0;

    /**
     * 按广播画绿线。
     *
     * @param t1 第一个转向（0直 1左 2右 3掉头）
     * @param d1 到第一个转向的距离（米）
     * @param t2 第二个转向
     * @param d2 第一个转向之后再走多少米到第二个转向（米）；<=0 表示没有
     */
    static List<double[]> traceByBroadcast(RoadNet net, double lat, double lng,
                                           float bearing, boolean bearingValid,
                                           int t1, double d1, int t2, double d2) {
        List<double[]> out = new java.util.ArrayList<>();
        out.add(new double[]{lat, lng});
        // ★ 这里不能清空 lastTraceStop：上游 traceByRoadName 失败的原因会被吃掉，
        //   日志里只剩"取朝屏幕上方那侧"，永远查不出为什么退化到这条路。
        if (lastTraceStop == null) lastTraceStop = "";
        lastTraceHow = "";
        if (net == null || !net.loaded) { lastTraceStop = "路网未就绪"; return out; }
        if (d1 <= 0 || d1 > 3000) { lastTraceStop = "广播距离无效(" + Math.round(d1) + "m)"; return out; }

        // ── 1. 定位当前道路：只看距离最近，完全不看车头
        List<RoadNet.Road> near = net.nearRoads(lat, lng, 45);
        double usedR = 45;
        if (near == null || near.isEmpty()) { near = net.nearRoads(lat, lng, 120); usedR = 120; }
        if (near == null || near.isEmpty()) {
            near = net.nearRoads(lat, lng, 300); usedR = 300;
        }
        if (near == null || near.isEmpty()) {
            lastTraceStop = "车 " + p2s(lat, lng) + " 周边 300m 无路(路网" + net.roadCount() + "条)";
            return out;
        }

        RoadNet.Road road = null;
        int seg = -1;
        double segT = 0, bd = 1e18;
        for (RoadNet.Road r : near) {
            for (int i = 0; i + 1 < r.size(); i++) {
                double d = distToSeg(lat, lng, r.lat[i], r.lng[i], r.lat[i + 1], r.lng[i + 1]);
                if (d < bd) { bd = d; road = r; seg = i; segT = projT(lat, lng, r, i); }
            }
        }
        if (road == null || seg < 0) { lastTraceStop = "定位当前路失败"; return out; }

        // ── 2. 方向：消除「双向道路」的二义性
        //
        // 道路是双向的，同一条路有两个走向，必须选一个。
        // 之前把选择权交给「上次的方向」或「GPS 位移」，结果：
        //   - 停车时 GPS 不给 bearing，用了残留值 → 画到车屁股后面（鬼图）
        //   - 立交桥上两侧都能接 → 每秒翻一次 → 地图打转
        //
        // 唯一稳定的基准是**屏幕朝向本身**：地图永远按 view.bearing 旋转，
        // 车标永远朝屏幕上方。所以绿线第一段必须朝屏幕上方走，
        // 即「与 view.bearing 夹角 < 90°」的那个走向。
        // 这样绿线永远在车头前方，不可能画到后面去。
        double brgAB = RoadNet.bearing(
                new double[]{road.lat[seg], road.lng[seg]},
                new double[]{road.lat[seg + 1], road.lng[seg + 1]});
        boolean fwd = angDiff((float) brgAB, bearing) <= 90;
        lastTraceHow = "取朝屏幕上方(" + Math.round(bearing) + "°)那侧";

        // ── 掉头：往前 d1（高德说多少就是多少，常常 1~5 米）→ 原地回 → 反向走 d2
        //    不能走"按路名找前方道路"那套，因为掉头之后走的是反方向。
        if (t1 == 3) {
            Walk ahead = walkRoad(road, seg, segT, fwd, Math.max(d1, 1.5));
            for (int i = 1; i < ahead.pts.size(); i++) out.add(ahead.pts.get(i));
            double back = (d2 > 0 ? d2 : 80);
            Walk backW = walkStraight(net, road, seg, segT, !fwd, back);
            for (int i = 1; i < backW.pts.size(); i++) out.add(backW.pts.get(i));
            lastHeading = normBrg(backW.brg);
            lastTraceHow = "掉头:前" + Math.round(d1) + "m→反向" + Math.round(back) + "m";
            return out;
        }

        Walk w1 = walkStraight(net, road, seg, segT, fwd, d1);
        lastHeading = normBrg(w1.brg);
        for (int i = 1; i < w1.pts.size(); i++) out.add(w1.pts.get(i));

        // 期望的「转出去」方向
        float want1 = normBrg(w1.brg + turnAngleDeg(t1));

        // ── 3. 在第一个转弯点接上下一条路
        if (d2 <= 0 || d2 > 3000) return out;          // 广播没说第二步，就画到这里

        RoadNet.Road next = pickRoadAt(net, w1.end[0], w1.end[1], want1, road, 30);
        if (next == null) {
            // 兜底：放宽半径再试一次（高速/立交上 d1 米处很可能没有节点）
            next = pickRoadAt(net, w1.end[0], w1.end[1], want1, road, 60);
        }
        if (next == null) { lastTraceStop = "转向处接不上路"; return out; }

        int bi = nearestIdx(next, w1.end[0], w1.end[1]);
        if (bi < 0) { lastTraceStop = "新路定位失败"; return out; }
        // 从路口顶点出发，朝「高德转向后的期望方向」那一侧走
        boolean fwd2 = chooseSide(next, bi, want1);

        // 路口点补上（w1.end 到新路顶点之间可能有几米缝）
        out.add(new double[]{next.lat[bi], next.lng[bi]});

        Walk w2 = walkStraightFromVertex(net, next, bi, fwd2, d2);
        for (int i = 1; i < w2.pts.size(); i++) out.add(w2.pts.get(i));

        if (!w2.complete) lastTraceStop = "第二步走不到 " + Math.round(d2) + "m 路就到头了";
        return out;
    }

    /**
     * 沿「同一条路」连续走 meters 米。
     *
     * OSM 把一条马路切成很多短 way，走 100 米常要跨 2~3 个 way。
     * 所以走到 way 尽头时，按「方向差 < 30°」接同一条路的下一段 ——
     * 这是几何延续，不是选路（转弯是另一回事，由广播里的转向决定）。
     */
    private static Walk walkStraight(RoadNet net, RoadNet.Road r, int seg, double t,
                                     boolean fwd, double meters) {
        Walk all = new Walk();
        RoadNet.Road cur = r;
        int idx;
        boolean f = fwd;
        double remain = meters;

        // 第一跳：从投影点出发
        Walk w = walkRoad(cur, seg, t, f, remain);
        all.pts.addAll(w.pts);
        all.end = w.end;
        all.brg = w.brg;
        if (w.complete) { all.complete = true; return all; }
        remain -= polyLen(w.pts);
        idx = f ? cur.size() - 1 : 0;

        for (int hop = 0; hop < 6 && remain > 1.5; hop++) {
            RoadNet.Road nx = pickRoadAt(net, all.end[0], all.end[1], all.brg, cur, 25);
            if (nx == null || lastPickDiff > 30) break;      // 接不上同方向的路
            int ni = nearestIdx(nx, all.end[0], all.end[1]);
            if (ni < 0) break;
            boolean nf = chooseSide(nx, ni, all.brg);
            // 补上接续点（两段 way 之间可能有几米缝）
            all.pts.add(new double[]{nx.lat[ni], nx.lng[ni]});
            Walk w2 = walkFromVertex(nx, ni, nf, remain);
            for (int i = 1; i < w2.pts.size(); i++) all.pts.add(w2.pts.get(i));
            all.end = w2.end;
            if (w2.brg != 0) all.brg = w2.brg;
            if (w2.complete) { all.complete = true; return all; }
            remain -= polyLen(w2.pts);
            cur = nx;
        }
        all.complete = remain <= 1.5;
        return all;
    }

    /** 从路口顶点出发，沿同一条路连续走（带 way 接续） */
    private static Walk walkStraightFromVertex(RoadNet net, RoadNet.Road r, int bi,
                                               boolean fwd, double meters) {
        Walk all = new Walk();
        all.pts.add(new double[]{r.lat[bi], r.lng[bi]});
        all.end = new double[]{r.lat[bi], r.lng[bi]};

        RoadNet.Road cur = r;
        int idx = bi;
        boolean f = fwd;
        double remain = meters;

        for (int hop = 0; hop < 6 && remain > 1.5; hop++) {
            Walk w = walkFromVertex(cur, idx, f, remain);
            for (int i = 1; i < w.pts.size(); i++) all.pts.add(w.pts.get(i));
            all.end = w.end;
            if (w.brg != 0) all.brg = w.brg;
            if (w.complete) { all.complete = true; return all; }
            remain -= polyLen(w.pts);
            RoadNet.Road nx = pickRoadAt(net, all.end[0], all.end[1], all.brg, cur, 25);
            if (nx == null || lastPickDiff > 30) break;
            int ni = nearestIdx(nx, all.end[0], all.end[1]);
            if (ni < 0) break;
            all.pts.add(new double[]{nx.lat[ni], nx.lng[ni]});
            f = chooseSide(nx, ni, all.brg);
            cur = nx; idx = ni;
        }
        all.complete = remain <= 1.5;
        return all;
    }

    /** 在顶点 bi 处，朝 wantBrg 那一侧走（true=正向） */
    private static boolean chooseSide(RoadNet.Road r, int bi, float wantBrg) {
        if (bi + 1 >= r.size()) return false;
        if (bi - 1 < 0) return true;
        float bF = (float) RoadNet.bearing(new double[]{r.lat[bi], r.lng[bi]},
                new double[]{r.lat[bi + 1], r.lng[bi + 1]});
        float bB = (float) RoadNet.bearing(new double[]{r.lat[bi], r.lng[bi]},
                new double[]{r.lat[bi - 1], r.lng[bi - 1]});
        return angDiff(bF, wantBrg) <= angDiff(bB, wantBrg);
    }

    private static double polyLen(java.util.List<double[]> pts) {
        double t = 0;
        for (int i = 1; i < pts.size(); i++)
            t += RoadNet.dist(pts.get(i - 1)[0], pts.get(i - 1)[1], pts.get(i)[0], pts.get(i)[1]);
        return t;
    }

    /** 从顶点 bi 出发沿路走 meters 米；fwd=true 向 bi+1…，false 向 bi-1… */
    private static Walk walkFromVertex(RoadNet.Road r, int bi, boolean fwd, double meters) {
        Walk w = new Walk();
        double[] prev = {r.lat[bi], r.lng[bi]};
        w.pts.add(prev);
        w.end = prev;
        double acc = 0;
        int i = fwd ? bi + 1 : bi - 1;
        while (i >= 0 && i < r.size()) {
            double[] p = {r.lat[i], r.lng[i]};
            double d = RoadNet.dist(prev[0], prev[1], p[0], p[1]);
            if (d <= 0.05) { i += fwd ? 1 : -1; continue; }
            if (acc + d >= meters) {
                double k = (meters - acc) / d;
                double[] e = {prev[0] + (p[0] - prev[0]) * k, prev[1] + (p[1] - prev[1]) * k};
                w.pts.add(e);
                w.brg = (float) RoadNet.bearing(prev, e);
                w.end = e;
                w.complete = true;
                return w;
            }
            acc += d;
            w.pts.add(p);
            w.brg = (float) RoadNet.bearing(prev, p);
            prev = p;
            w.end = p;
            i += fwd ? 1 : -1;
        }
        w.complete = false;
        return w;
    }

    private static double angDiff(float a, float b) {
        return Math.abs(((a - b + 540) % 360) - 180);
    }

    private static float normBrg(float b) {
        while (b < 0) b += 360;
        while (b >= 360) b -= 360;
        return b;
    }

    private static double projT(double lat, double lng, RoadNet.Road r, int i) {
        double ax = r.lat[i], ay = r.lng[i];
        double bx = r.lat[i + 1], by = r.lng[i + 1];
        double cosLat = Math.cos(Math.toRadians(lat));
        double px = lat - ax, py = (lng - ay) * cosLat;
        double dx = bx - ax, dy = (by - ay) * cosLat;
        double len2 = dx * dx + dy * dy;
        if (len2 <= 1e-16) return 0;
        double t = (px * dx + py * dy) / len2;
        return t < 0 ? 0 : (t > 1 ? 1 : t);
    }

    private static double distToSeg(double lat, double lng, double ax, double ay,
                                    double bx, double by) {
        double cosLat = Math.cos(Math.toRadians(lat));
        double px = lat - ax, py = (lng - ay) * cosLat;
        double dx = bx - ax, dy = (by - ay) * cosLat;
        double len2 = dx * dx + dy * dy;
        if (len2 <= 1e-16) return RoadNet.dist(lat, lng, ax, ay);
        double t = (px * dx + py * dy) / len2;
        if (t < 0) t = 0;
        if (t > 1) t = 1;
        return RoadNet.dist(lat, lng, ax + dx * t, ay + dy * t);
    }

    /**
     * 按路线复杂度算自动视野。
     *
     * 只看前方 700 米：转弯越多、单次转角越大，视野收得越紧。
     * 复杂路口（比如连续三个弯）用 1800m 视野时，几条线会挤在一起看不清；
     * 收到 1000m 左右就分得开了。长直路则保持默认视野，看得到更远。
     *
     * @return 建议视野（米）；0 表示不启用自动
     */
    static float calcAutoView(List<double[]> r) {
        if (r == null || r.size() < 4) return 0f;
        double acc = 0;
        double sumTurn = 0;
        int turns = 0;
        for (int i = 1; i < r.size() - 1; i++) {
            acc += RoadNet.dist(r.get(i - 1)[0], r.get(i - 1)[1], r.get(i)[0], r.get(i)[1]);
            if (acc > 700) break;
            double b1 = RoadNet.bearing(r.get(i - 1), r.get(i));
            double b2 = RoadNet.bearing(r.get(i), r.get(i + 1));
            double d = ((b2 - b1 + 540) % 360) - 180;
            if (Math.abs(d) > 25) { sumTurn += Math.abs(d); turns++; }
        }
        // 前 700m 内：累计转角 540° 或 4 个转弯，就算"满复杂"
        double c1 = Math.min(1.0, sumTurn / 540.0);
        double c2 = Math.min(1.0, turns / 4.0);
        double c = c1 * 0.55 + c2 * 0.45;
        float base = HudView.VIEW_METERS > 0 ? HudView.VIEW_METERS : 1800f;
        // 最复杂时收到 55%，最顺时就是用户设的默认值。
        // 但有下限：视野再小就看不到前方路况了，不能为了"看清细节"把前方砍掉。
        float min = Math.max(200f, base * 0.5f);
        float v = base * (1f - (float) c * 0.45f);
        return Math.max(min, v);
    }

    /** 路线总长（米） */
    static double totalLen(List<double[]> r, double startLat, double startLng) {
        if (r == null || r.size() < 2) return 0;
        double t = 0, plat = startLat, plng = startLng;
        for (int i = 0; i < r.size(); i++) {
            double[] p = r.get(i);
            t += RoadNet.dist(plat, plng, p[0], p[1]);
            plat = p[0]; plng = p[1];
        }
        return t;
    }

    /** 角度低通：从 cur 朝 target 转 k 比例（自动处理 0/360 跨越） */
    static float smoothBearing(float cur, float target, float k) {
        float d = target - cur;
        while (d > 180f) d -= 360f;
        while (d < -180f) d += 360f;
        float r = cur + d * k;
        if (r < 0f) r += 360f;
        if (r >= 360f) r -= 360f;
        return r;
    }

    /** "15公里" / "800米" / "1.2km" → 米 */
    static double parseDistM(String s) {
        if (s == null) return -1;
        String t = s.trim();
        if (t.isEmpty()) return -1;
        boolean km = t.contains("公里") || t.contains("km") || t.contains("KM") || t.contains("Km");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            if ((c >= '0' && c <= '9') || c == '.') sb.append(c);
            else if (sb.length() > 0) break;
        }
        if (sb.length() == 0) return -1;
        try {
            double v = Double.parseDouble(sb.toString());
            return km ? v * 1000.0 : v;
        } catch (Throwable e) {
            return -1;
        }
    }

    private void createChannel() {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            NotificationChannel ch = new NotificationChannel("eagle3", "Eagle3 HUD",
                    NotificationManager.IMPORTANCE_LOW);
            nm.createNotificationChannel(ch);
        } catch (Throwable ignored) { }
    }

    private Notification buildNotification() {
        Notification.Builder b = new Notification.Builder(this, "eagle3");
        b.setContentTitle("Eagle3 鹰眼 HUD").setContentText("导航数据接入中")
                .setSmallIcon(android.R.drawable.ic_menu_mylocation).setOngoing(true);
        return b.build();
    }

    @Override public IBinder onBind(Intent i) { return null; }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        boolean showPanel = intent != null && intent.getBooleanExtra("showPanel", false);
        Log.i(TAG, "onStartCommand showPanel=" + showPanel);
        if (showPanel) {
            main.post(new Runnable() {
                @Override public void run() { ControlPanel.toggle(HudService.this); }
            });
        } else {
            // ★ 默认只给悬浮球（点 app 图标进来就是这么用的）：
            //   以前每次打开都弹控制台，还得手动点「收起」，用户明确不要这个。
            //   面板正开着时点图标 → 收成球；没开 → 直接把球摆出来。
            main.post(new Runnable() {
                @Override public void run() { ControlPanel.collapseToBall(HudService.this); }
            });
        }
        return START_STICKY;
    }

    // ══════════════════════════════ 演示模式（本地路线模拟行驶，用于验证渲染）

    private boolean demoMode = false;
    private double demoS = 0;
    private final Runnable demoStep = new Runnable() {
        @Override public void run() {
            if (!demoMode) return;
            List<double[]> r = net.demoRoute;
            if (r == null || r.size() < 2) { main.postDelayed(this, 500); return; }

            // 累计总长
            double total = 0;
            for (int i = 1; i < r.size(); i++) total += RoadNet.dist(r.get(i - 1)[0], r.get(i - 1)[1], r.get(i)[0], r.get(i)[1]);
            demoS += 22;                       // 每步 22m，500ms 一步 ≈ 160km/h（演示快进）
            if (demoS >= total - 40) demoS = 0; // 到终点回头循环

            double acc = 0;
            double[] pos = r.get(0);
            double brg = 0;
            for (int i = 1; i < r.size(); i++) {
                double d = RoadNet.dist(r.get(i - 1)[0], r.get(i - 1)[1], r.get(i)[0], r.get(i)[1]);
                if (acc + d >= demoS) {
                    double t = d <= 0 ? 0 : (demoS - acc) / d;
                    pos = new double[]{
                            r.get(i - 1)[0] + (r.get(i)[0] - r.get(i - 1)[0]) * t,
                            r.get(i - 1)[1] + (r.get(i)[1] - r.get(i - 1)[1]) * t};
                    brg = RoadNet.bearing(r.get(i - 1), r.get(i));
                    acc += d;
                    break;
                }
                acc += d;
                pos = r.get(i);
                brg = RoadNet.bearing(r.get(i - 1), r.get(i));
            }

            view.carLat = pos[0];
            view.carLng = pos[1];
            view.bearing = (float) brg;
            view.hasFix = true;
            view.navActive = true;
            view.route = r;

            // 找前方第一个转角 >45° 的点
            int turnDir = 0, turnDist = 0;
            double run = 0;
            for (int i = 1; i < r.size() - 1; i++) {
                run += RoadNet.dist(r.get(i - 1)[0], r.get(i - 1)[1], r.get(i)[0], r.get(i)[1]);
                double b1 = RoadNet.bearing(r.get(i - 1), r.get(i));
                double b2 = RoadNet.bearing(r.get(i), r.get(i + 1));
                double dd = ((b2 - b1 + 540) % 360) - 180;
                if (Math.abs(dd) > 45 && run > 25) {
                    turnDir = Math.abs(dd) > 150 ? 3 : (dd > 0 ? 2 : 1);
                    turnDist = (int) Math.round(run - 0);
                    break;
                }
            }
            view.turnIcon = turnDist > 0 ? turnDir : 0;
            view.segRemainM = turnDist > 0 ? turnDist : 0;
            view.nextRoadName = turnDist > 0 ? (turnDir == 1 ? "前方左转" : turnDir == 2 ? "前方右转" : "前方掉头") : "直行";
            view.curSpeed = 46;
            view.limitSpeed = 60;
            view.routeRemainText = String.format(java.util.Locale.US, "%.1f公里", (total - demoS) / 1000f);
            view.routeRemainTimeText = Math.round((total - demoS) / 1000f * 2) + "分钟";
            view.postInvalidateOnAnimation();

            lastRoadsLat = 1e9;
            refreshNearRoads();
            main.postDelayed(this, 500);
        }
    };

    private void startDemo() {
        if (demoMode) return;
        demoMode = true;
        demoS = 0;
        Log.i(TAG, "演示模式启动");
        main.post(demoStep);
    }

    private void stopDemo() {
        demoMode = false;
        main.removeCallbacks(demoStep);
        view.navActive = false;
        Log.i(TAG, "演示模式停止");
    }

    /**
     * 导航结束看门狗：高德结束导航时不一定发 EXTRA_STATE=0，
     * 但只要不再推 10001 引导广播就说明结束了 → 清路线让 HUD 隐藏。
     */
    private final Runnable navWatchdog = new Runnable() {
        @Override public void run() {
            try {

                // ★ GPS 自愈：车机（尤其停车/后台时）会回收 location 监听，
                //   表现就是副屏一直"等待 GPS…"。60 秒最多重注册一次，不刷屏。
                long gpsNow = System.currentTimeMillis();
                if (gpsNow - lastGpsRetryMs > 60000L
                        && (!view.hasFix || gpsNow - view.fixMs > 30000L)) {
                    lastGpsRetryMs = gpsNow;
                    // ★★ 系统自己有定位、我们却一直收不到回调 → 说明注册的那条请求被
                    //   LocationManager 标成了 monitoring=false（定位开关被关、权限刚补上、
                    //   车机重启/黑屏后都会出现），这种请求**永远不会自己恢复**，
                    //   重复 register 也没用，只有重启进程重新注册才行。
                    //   2026-11-28 实测就卡在这里：dumpsys 里 monitoring location: false。
                    boolean systemHasFix = false;
                    try {
                        android.location.LocationManager lm2 =
                                (android.location.LocationManager) getSystemService(LOCATION_SERVICE);
                        systemHasFix = lm2 != null
                                && lm2.getLastKnownLocation(android.location.LocationManager.GPS_PROVIDER) != null;
                    } catch (Throwable ignored) { }
                    if (systemHasFix) gpsDeadRetries++; else gpsDeadRetries = 0;
                    if (gpsDeadRetries >= 2 && gpsNow - lastSelfKickMs > 5 * 60000L) {
                        lastSelfKickMs = gpsNow;
                        gpsDeadRetries = 0;
                        flog(HudService.this, "★系统有定位但收不到回调（monitoring=false）→ 重启服务重新注册");
                        restartService();
                    } else {
                        flog(HudService.this, "GPS 无更新(hasFix=" + view.hasFix
                                + (systemHasFix ? " 系统有定位" : "") + ") → 重新注册定位监听");
                        startGps();
                    }
                }
                // 超时从 3s 收到 2s：高德正常时 1 秒一条广播，2 秒收不到基本就是退出了。
                // 之前 3 秒 + 等 GPS 触发重绘，用户看到的是"退出了绿线还挂着"。
                // ★ 高德 7.1 的 10001 广播是「5 秒一条」，9.5 是「1 秒一条」。
                //   超时设 2 秒的话，7.1 下每 5 秒就被判成"导航结束"，
                //   画面在导航/巡航之间反复跳。取 9 秒 = 两个广播周期还多一点。
                // ★ 停车时不判"导航结束"。
                //
                // 元境版只在位置变化时才发广播 —— 停着不动，20~70 秒才来一条，
                // 9 秒看门狗直接把 navActive 关掉，然后整片绿线消失。
                // 用户停车测试时必然撞上，看起来就是"HUD 没线了"。
                //
                // 所以：只有车在动（速度 > 3km/h）且 60 秒没广播，才算真的结束。
                // ★ v9.1 补一条：停车状态下静默 3 分钟也算结束。
                //   否则停车退出导航时，绿线会一直挂在画面上（用户报过）。
                //   元境停车最多 70 秒一条广播，3 分钟静默足够区分"停车"和"退出"。
                boolean quietEnd = false;
                if (view != null && view.navActive && lastGuidanceMs > 0) {
                    long quiet = System.currentTimeMillis() - lastGuidanceMs;
                    quietEnd = (view.curSpeed > 3 && quiet > 60000) || quiet > 180000;
                }
                if (quietEnd) {
                    view.navActive = false;
                    view.turnIcon = 0;
                    pushTurnPanel();
                    view.routeTrusted = false;
                    view.route = null;
                    lastRouteKey = 0;      // ★ 必须清，否则同目的地重新导航不重算
                    lastRouteRemainM = -1;
                    lastRouteOkMs = 0;
                    view.segRemainM = 0;
                    view.curSpeed = 0;
                    view.reversing = false;
                    view.bearingCalibrated = false;
                    view.amapCarDir = -1;
                    reverseUntil = 0;
                    routeBusy = false;
                    // 和 state=0 一样：不清 injectedActive，下一轮导航会画不出线
                    injectedActive = false;
                    naviStartMs = 0;
                    injMs = 0;
                    injPts = null;
                    injFull = null;
                    skeleton.clear();
                    skelAllDis = -1;
                    skTurn = null;
                    skDist = null;
                    flog(HudService.this, "导航结束（引导广播静默超时）→ 清绿线");
                    view.postInvalidateOnAnimation();
                }
            } catch (Throwable ignored) { }
            main.postDelayed(this, 500);
        }
    };
    /**
     * 导航结束看门狗：高德结束导航时不一定发 EXTRA_STATE=0，
     * 但只要不再推 10001 引导广播就说明结束了 → 清路线让 HUD 隐藏。
     */
    // ══════════════════════════ 虚拟行驶（演示/调参用）
    private Runnable simRunnable = null;

    private void startSimDrive() {
        if (simRunnable != null) return;
        simMode = true;
        final float spd = 15f;                       // 54 km/h
        view.gpsSpeedMps = spd;
        view.bearingValid = true;
        simRunnable = new Runnable() {
            @Override public void run() {
                float br = view.bearing;
                double d = spd * 0.1;
                view.carLat += d * Math.cos(Math.toRadians(br)) / 111320.0;
                view.carLng += d * Math.sin(Math.toRadians(br))
                        / (111320.0 * Math.cos(Math.toRadians(view.carLat)));
                view.gpsSpeedMps = spd;
                view.fixMs = System.currentTimeMillis();
                view.postInvalidateOnAnimation();
                refreshNearRoads();
                main.postDelayed(this, 100);
            }
        };
        main.post(simRunnable);
        flog(this, "虚拟行驶 开启 54km/h");
    }

    private void stopSimDrive() {
        if (simRunnable != null) main.removeCallbacks(simRunnable);
        simRunnable = null;
        simMode = false;
        view.gpsSpeedMps = 0f;
        flog(this, "虚拟行驶 关闭");
    }
    @Override public void onDestroy() {
        if (nativeView != null) {
            nativeView.shutdown();
            try { if (wm != null) wm.removeViewImmediate(nativeView); } catch (Throwable ignored) { }
            nativeView = null;
        }
        try { if (wm != null && view != null) wm.removeView(view); } catch (Throwable ignored) { }
        try { if (wm != null && turnView != null) wm.removeView(turnView); } catch (Throwable ignored) { }
        turnView = null;
        try { ((LocationManager) getSystemService(LOCATION_SERVICE)).removeUpdates(this); } catch (Throwable ignored) { }
        super.onDestroy();
    }
}
