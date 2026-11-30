package com.fox.eagle3;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PorterDuff;
import android.graphics.Shader;
import android.util.Log;
import android.view.View;

import java.util.List;

/**
 * HUD 矢量渲染。
 *
 * 性能要点（这版重写的核心）：
 *   1. 投影内联，零对象分配 —— 旧版每帧 new float[2] 上千次，GC 抖动导致卡顿
 *   2. 路网按等级合并成 3 条 Path，3 次 drawPath 画完 —— 旧版每条路一次，几百次调用
 *   3. 绿线全点连续绘制，不做跳点断开 —— 旧版出界即 started=false，线断成几截
 *
 * 视觉：路网三级分色 / 绿线三层（柔光+深描边+主线）/ 起点绿点 / 终点红旗 / 箭头车标
 */
class HudView extends View {

    private static final String TAG = "Eagle3View";

    private float W() { int w = getWidth(); return w > 0 ? w : 1000f; }
    private float H() { int h = getHeight(); return h > 0 ? h : 400f; }

    /** 精简模式：只画路网+绿线+起终点+车标，不画任何文字 */
    static volatile boolean COMPACT = true;

    /**
     * 路口大转向箭头开关。
     * 2026-10-31 关闭：实车上（430×180 窗口）无论如何调都"看不见/像一坨"，
     * 而放大到能看清就会盖住绿线。信息由顶部指令条 + 绿线自身的拐弯承担。
     */
    static final boolean USE_TURN_ARROW = false;

    // ── 可调参数
    static float VIEW_METERS = 1800f;
    /**
     * 自动视野：由路线复杂度算出（0 = 关闭，用固定 VIEW_METERS）。
     * 路线越绕越小（放大显示），越直越接近默认。
     */
    static volatile float autoViewMeters = 0f;
    /** 当前实际使用的视野（逐帧插值，避免复杂度变化时画面突跳） */
    private float curViewM = 0f;
    /** 本帧的目标视野：视野动画没走完时 needAnim() 会持续请求下一帧 */
    private float targetViewM = 0f;
    /** 上一帧时长（秒），视野插值用它做时间驱动，而不是按帧数 */
    private float frameDt = 0.016f;

    // ── 转弯放大（v7.6）
    //
    // ★ 第一版（400m / 0.55）实车完全看不出来，原因不是没实现，是两边抵消了：
    //   基准视野本来就 = 线长×1.25，线越短（= 离路口越近）基准越小，
    //   再乘 0.55 只是"小上加小"，271m 时实测 339 → 288，只差 15%。
    //   现在改成：最后 250m 内收到 40%（2.5 倍），并且下限降到 140，
    //   保证从小基准也能真的推近。
    /** 离路口多远开始推近 */
    static final float TURN_ZOOM_NEAR_M = 250f;
    /** 路口处视野收到基准的多少（0.40 = 放大 2.5 倍） */
    static final float TURN_ZOOM_MIN = 0.40f;
    /** 再近也不能小于这个米数，否则只剩几米，全是糊的 */
    static final float TURN_ZOOM_FLOOR_M = 140f;
    /** 斜面强度 0=纯俯视 1=完整透视（导航那种斜铺） */
    static float TILT = 0.8f;
    static float CAR_Y_RATIO = 0.74f;

    // 路网三级（越粗越亮）
    static final int C_ROAD_MAIN = 0xE0FFFFFF;
    static final int C_ROAD_SEC  = 0x7AFFFFFF;
    static final int C_ROAD_MIN  = 0x30FFFFFF;

    // 绿线
    static final int C_ROUTE      = 0xFF1BE06A;
    static final int C_ROUTE_DEEP = 0xFF06351C;
    static final int C_ROUTE_GLOW = 0x2E1BE06A;
    /**
     * 绿线主线宽 / 外描边宽。
     * ★ 转向箭头的所有尺寸都从这两个值推出来 —— 箭头必须和绿线一个量级，
     *   箭帽宽度上限就是外描边宽，绝对不能比线还粗。
     */
    static final float ROUTE_W      = 8f;
    static final float ROUTE_CASE_W = 11.5f;

    // 路口转向箭头：黄。
    // ★ 不能用白色 —— 路网本身全是白线，白箭头顶在白路上等于隐身。
    static final int C_TURN      = 0xFFFFD400;
    static final int C_TURN_CASE = 0xFF4A3600;

    // 起终点
    static final int C_START = 0xFF1BE06A;
    static final int C_END   = 0xFFFF5257;

    static final int C_TEXT = 0xFFFFFFFF;
    static final int C_LIMIT = 0xFFE53935;

    // ── 数据（由 Service 写入）
    volatile double carLat, carLng;
    volatile float bearing = 0f;
    volatile boolean hasFix = false;
    /** 副屏诊断：只在异常时显示（adb 未就绪 / 注入失败），正常时不打扰 */
    public volatile String diagText = null;
    private final Paint pDiag = new Paint(Paint.ANTI_ALIAS_FLAG);
    volatile float gpsSpeedMps = 0f;
    volatile long fixMs = 0;
    volatile boolean bearingValid = false;
    /** 倒车中：GPS 位移方向与车头相反，位置要往回推算，车头保持不动 */
    volatile boolean reversing = false;
    /** 车头是否已被路线方向校准过（只校准一次，否则每次算路都微调，停车时画面会缓慢旋转） */
    volatile boolean bearingCalibrated = false;
    /** 高德自己算出来的车头朝向（CAR_DIRECTION），停车时 GPS 不给 bearing 就靠它 */
    volatile int amapCarDir = -1;
    /** 高德广播给的路名（用来在 OSM 里定位真实道路） */
    volatile String amapNextRoad = null;
    /** 路口位置 + 转向，用来在路口画一个白色箭头（告诉用户到这里要左转/右转） */
    volatile double turnPointLat = 0, turnPointLng = 0;
    private long turnDbgMs = 0;
    /** 上次「方向自检判定画反」的日志时刻（5 秒一条，别刷屏） */
    private long lastGhostLogMs = 0;
    volatile int turnArrowDir = 0;
    volatile String amapCurRoad = null;
    volatile List<double[]> route;
    volatile List<RoadNet.Road> nearRoads;

    // ── 路网缓存盘
    // 路网是静态背景：每帧重新投影几百条路、重建 3 条 Path 纯属浪费。
    // 缓存到一张 Bitmap，只有「车动了 >1.5 像素 / 转向变了 / 视野变了 / 路网换新」才重建。
    private Bitmap roadBmp;
    private Canvas roadCv;
    private double cacheLat, cacheLng;
    private float cacheBrg = -999f, cacheView;
    private List<RoadNet.Road> cacheRef;
    private int cacheW, cacheH;

    // ── 帧率统计（每 5 秒往 logcat 写一条，用来验证流畅度而不是靠感觉）
    private int fpsCount = 0;
    private long fpsLastMs = 0;
    private int roadRebuilds = 0;
    volatile boolean navActive = false;
    /**
     * 「可信长度」：高德确认过的路线只有前两步那么长，超出这段全是本地 A* 猜的。
     * 只画到这里，越界部分宁可不画 —— 宁可线短，也不要画出一段跟导航不一样的路。
     */
    volatile double trustedM = 400;

    /** 这条绿线是否跟高德对上了。对不上就整条画虚线 —— 不能让人以为这就是导航的路 */
    /** 注入路线（frida 抓的真实 PathInfo）设为 true：完整可信，不受 trustedM 截断 */
    volatile boolean routeTrusted = false;

    /**
     * 停车时锁定的车头。速度 < 2km/h 时 GPS 只在原地漂，
     * 路网吸附/路线校正/GPS bearing 给出的方向全是噪声 ——
     * 一律不许改，保持停车那一刻的朝向。
     * < 0 表示还没锁。
     */
    volatile float bearingLocked = -1f;
    /** 当前绿线是「纯广播示意线」：没有真实终点，末端的红旗要画成"信息到此为止"，不是目的地 */
    volatile boolean routeIsGuide = false;

    volatile int turnIcon = 0;
    /** 高德原始 ICON（未映射）：4=左前 / 5=右前 → 箭头要画成 Y 形斜臂，不是直角弯 */
    volatile int turnRaw = 0;
    volatile int turnIcon2 = -1;        // 高德给的第二步转向
    volatile int nextSegRemainM = -1;   // 第一步动作点到第二步动作点的距离
    volatile int segRemainM = 0;
    volatile String nextRoadName = "";
    volatile String routeRemainText = "";
    volatile String routeRemainTimeText = "";
    volatile String etaText = "";
    volatile int curSpeed = 0;
    volatile int limitSpeed = 0;
    volatile int cameraDistM = 0;
    volatile int trafficLightLeft = -1;

    // ── 画笔（全部复用，禁止每帧 new）
    private final Paint pMain = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pSec  = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pMin  = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pGlow = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pCase = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pRoute = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pFill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pStroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pText = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pGuess = new Paint(Paint.ANTI_ALIAS_FLAG);

    /** 转向箭头贴图：原厂 ARHUD 的 assets/arrow/arrow.obj 投影出来的，蓝色带中脊 */
    private android.graphics.Bitmap bmpArrow;
    private final Paint pImg = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);

    private void loadArrowTex() {
        if (bmpArrow != null) return;
        try {
            java.io.InputStream in = getContext().getAssets().open("arrow.png");
            bmpArrow = android.graphics.BitmapFactory.decodeStream(in);
            in.close();
        } catch (Throwable t) {
            Log.w(TAG, "箭头贴图加载失败: " + t);
            bmpArrow = null;
        }
    }

    // ── 路径（复用）
    private final Path pathMain = new Path();
    private final Path pathSec = new Path();
    private final Path pathMin = new Path();
    private final Path pathRoute = new Path();
    private final Path pathGuess = new Path();     // 高德没确认过的「推测段」
    private final Path tmp = new Path();

    // ── 投影参数
    private double mpp, cosLat, rotCos, rotSin, mLng, cx, cx0;
    private double tiltA, tiltDh, tiltMin;
    private float carY;
    private double px, py;          // project() 输出（避免分配）

    // ── 平滑渲染状态
    private double renderLat, renderLng;
    private float renderBearing;
    private boolean animInit = false;
    private long lastFrameMs = 0;
    private Shader routeShader;
    private int shaderKey = 0;

    HudView(Context c) {
        super(c);
        // 透明叠加层上硬件层反而多一次离屏合成，Path 每帧都变也吃不到缓存
        setLayerType(LAYER_TYPE_NONE, null);
        // 3D 箭头提前预渲染：不依赖导航，View 一创建就跑，
        // 免得"第一次转弯才现渲染"导致头几百毫秒出不来
        GlArrow.prepare(c.getApplicationContext());

        pMain.setStyle(Paint.Style.STROKE);
        pMain.setColor(C_ROAD_MAIN);
        pMain.setStrokeWidth(3.4f);
        pMain.setStrokeCap(Paint.Cap.ROUND);
        pMain.setStrokeJoin(Paint.Join.ROUND);

        pSec.setStyle(Paint.Style.STROKE);
        pSec.setColor(C_ROAD_SEC);
        pSec.setStrokeWidth(2.1f);
        pSec.setStrokeCap(Paint.Cap.ROUND);
        pSec.setStrokeJoin(Paint.Join.ROUND);

        pMin.setStyle(Paint.Style.STROKE);
        pMin.setColor(C_ROAD_MIN);
        pMin.setStrokeWidth(1.3f);
        pMin.setStrokeCap(Paint.Cap.ROUND);
        pMin.setStrokeJoin(Paint.Join.ROUND);

        pGlow.setStyle(Paint.Style.STROKE);
        pGlow.setColor(C_ROUTE_GLOW);
        pGlow.setStrokeWidth(ROUTE_W * 2.1f);
        pGlow.setStrokeCap(Paint.Cap.ROUND);
        pGlow.setStrokeJoin(Paint.Join.ROUND);

        pCase.setStyle(Paint.Style.STROKE);
        pCase.setColor(C_ROUTE_DEEP);
        pCase.setStrokeWidth(ROUTE_CASE_W);
        pCase.setStrokeCap(Paint.Cap.ROUND);
        pCase.setStrokeJoin(Paint.Join.ROUND);

        pRoute.setStyle(Paint.Style.STROKE);
        pRoute.setColor(C_ROUTE);
        pRoute.setStrokeWidth(ROUTE_W);
        pRoute.setStrokeCap(Paint.Cap.ROUND);
        pRoute.setStrokeJoin(Paint.Join.ROUND);

        pFill.setStyle(Paint.Style.FILL);
        pStroke.setStyle(Paint.Style.STROKE);
        pStroke.setStrokeWidth(2.4f);
        pStroke.setColor(Color.WHITE);

        pGuess.setStyle(Paint.Style.STROKE);
        pGuess.setColor(0x991BE06A);
        pGuess.setStrokeWidth(5f);
        pGuess.setStrokeCap(Paint.Cap.ROUND);
        pGuess.setPathEffect(new android.graphics.DashPathEffect(new float[]{13f, 11f}, 0f));

        pText.setColor(C_TEXT);
        pText.setTextAlign(Paint.Align.CENTER);
        pText.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
    }

    // ══════════════════════════ 动画（1Hz GPS 也要连续滑动）
    private void stepAnim() {
        long now = System.currentTimeMillis();
        float dt = lastFrameMs == 0 ? 0.016f : (now - lastFrameMs) / 1000f;
        lastFrameMs = now;
        if (dt <= 0f || dt > 0.4f) dt = 0.016f;
        frameDt = dt;

        if (!animInit) {
            renderLat = carLat; renderLng = carLng; renderBearing = bearing;
            animInit = true;
            return;
        }
        double tLat = carLat, tLng = carLng;
        if (gpsSpeedMps > 1.0f && bearingValid) {
            float age = (now - fixMs) / 1000f;
            if (age > 0f) {
                double d = gpsSpeedMps * Math.min(age, 1.2f);
                if (reversing) d = -d;           // 倒车：沿车头反方向回退，而不是往前冲
                double rad = Math.toRadians(bearing);
                tLat += d * Math.cos(rad) / 111320.0;
                tLng += d * Math.sin(rad) / (111320.0 * Math.cos(Math.toRadians(carLat)));
            }
        }
        float k = Math.min(1f, dt * 9f);
        renderLat += (tLat - renderLat) * k;
        renderLng += (tLng - renderLng) * k;

        float db = bearing - renderBearing;
        while (db > 180f) db -= 360f;
        while (db < -180f) db += 360f;
        // 只有接近反向（>150°）才直接跳，其余一律平滑跟随：
        // 转弯/掉头时用户要看到"车转多少、地图跟着转多少"，
        // 提前跳过去会有"车还没转、地图已经转完"的违和感。
        if (Math.abs(db) > 150f) {
            renderBearing = bearing;
        } else {
            renderBearing += db * Math.min(1f, dt * 8f);
        }
        if (renderBearing < 0f) renderBearing += 360f;
        if (renderBearing >= 360f) renderBearing -= 360f;
    }

    private boolean needAnim() {
        if (!hasFix) return false;
        // 视野还在推近 / 缩回的途中，必须继续出帧，否则动画半路停住
        if (targetViewM > 0f && Math.abs(targetViewM - curViewM) > 1f) return true;
        // ★ 车速一有就持续出帧，不要求 navActive —— 巡航时地图也要跟着车头转
        if (gpsSpeedMps > 0.4f) return true;
        // 转向卡片动画：箭头还在转 / 刚切换要弹入 / 快到路口在呼吸
        if (Math.abs(angleOf(turnIcon) - arrowAngle) > 0.5f) return true;
        if (System.currentTimeMillis() - iconChangeMs < 620L) return true;
        if (navActive && segRemainM > 0) return true;   // 转向卡片在做微动，必须持续出帧
        if (!navActive) return false;
        return Math.abs(carLat - renderLat) > 1.5e-7
                || Math.abs(carLng - renderLng) > 1.5e-7
                || Math.abs(bearing - renderBearing) > 0.5f;
    }

    private void prepare() {
        float h = H();
        // ── 视野：基准 + 转弯推近
        //
        // 基准来自「这条绿线到底多长」（autoViewMeters，Service 每次算完线写一次）；
        // 再叠加一层「离下一个动作点还有多远」的推近效果：
        // 越接近路口视野越小（画面放大），过了路口距离重新变大，视野自己缩回去。
        // 插值按时间走（不是按帧），所以放慢车速时也是同样舒缓，不会一帧跳到位。
        // ★ 用户设的 VIEW_METERS 是下限：自动视野只能放大不能缩小。
        //   之前是 `autoViewMeters > 0 ? autoViewMeters : VIEW_METERS`，
        //   广播分支把 autoViewMeters 算成 163*1.25≈204m 之后，注入的整条 19km 路线
        //   只画出 204 米就断在路口 —— 看起来就是"绿线只有一小截"。
        float base = Math.max(autoViewMeters, VIEW_METERS);
        float target = base;
        int dm = segRemainM;
        if (navActive && turnArrowDir > 0 && dm > 0 && dm < TURN_ZOOM_NEAR_M) {
            // 400m 外：原视野；越接近路口越推近，到路口收到基准的 55%
            float k = TURN_ZOOM_MIN + (1f - TURN_ZOOM_MIN) * (dm / TURN_ZOOM_NEAR_M);
            float near = Math.max(TURN_ZOOM_FLOOR_M, base * k);
            if (near < target) target = near;
        }
        if (target < TURN_ZOOM_FLOOR_M) target = TURN_ZOOM_FLOOR_M;
        targetViewM = target;

        if (curViewM <= 0f) curViewM = target;
        // 时间常数 ≈ 0.8 秒，整体一秒多走完 —— "慢慢放大 / 慢慢缩回"，
        // 按时间插值（frameDt），所以帧率高低不影响动画快慢
        float kv = Math.min(1f, frameDt * 1.2f);
        curViewM += (target - curViewM) * kv;
        if (Math.abs(target - curViewM) < 1.2f) curViewM = target;
        float vm = curViewM;

        mpp = vm / (h * 0.78);
        cx = W() / 2.0;
        carY = h * CAR_Y_RATIO;
        cosLat = Math.cos(Math.toRadians(renderLat));
        mLng = 111320.0 * cosLat;
        // 斜面参数：tiltA = 压缩到一半的距离，tiltDh = 车标到地平线的像素高
        tiltA = vm * 0.48;
        tiltDh = carY - h * 0.13;
        tiltMin = tiltA * 0.12;
        double th = -Math.toRadians(renderBearing);
        rotCos = Math.cos(th);
        rotSin = Math.sin(th);

        // 绿线近处亮、远处淡：按屏幕纵向做渐变（尺寸变化才重建）
        int key = (int) (h * 31 + carY * 7 + vm);
        if (routeShader == null || key != shaderKey) {
            shaderKey = key;
            routeShader = new LinearGradient(0f, carY, 0f, carY - (float) (h * 0.95),
                    0xFF2BEB78, 0x881BE06A, Shader.TileMode.CLAMP);
            pRoute.setShader(routeShader);
        }
    }

    /** 经纬度 → 屏幕坐标，结果写 px/py（零分配） */
    private void project(double lat, double lng) {
        double dx = (lng - renderLng) * mLng;
        double dy = (lat - renderLat) * 111320.0;
        double rx = dx * rotCos + dy * rotSin;
        double ry = -dx * rotSin + dy * rotCos;      // 前方为正（米）

        double flatX = cx + rx / mpp;
        double flatY = carY - ry / mpp;              // 纯俯视
        if (TILT < 0.02f) { px = flatX; py = flatY; return; }

        // 透视：远处横向收窄、纵向压向地平线（标准导航斜铺观感）
        double den = ry + tiltA;
        if (den < tiltMin) den = tiltMin;
        double perX = cx + (rx / mpp) * (tiltA / den);
        double perY = carY - tiltDh * ry / den;

        px = flatX + (perX - flatX) * TILT;
        py = flatY + (perY - flatY) * TILT;
    }

    // ══════════════════════════ 绘制
    @Override
    protected void onDraw(Canvas cv) {
        // ★★ 停车锁车头（放在最前，任何绘制/计算之前）
        //   停车时 GPS 原地漂几十厘米就能算出任意方向，路网吸附、路线校正也会动 bearing。
        //   用户反馈"一停下来方向就乱偏"就是这些噪声。这里直接锁死：停车期间 bearing 不许变。
        // ★ 停车锁车头的阈值从 2m/s(7.2km/h) 降到 1m/s(3.6km/h)：
        //   原来 5~7km/h 慢慢挪（拥堵/巡航）时被判成"停车"，bearing 被锁死不动，
        //   表现就是"车在走但地图不跟着转，横着走"。
        // ★★ 关键修复：curSpeed 只在「导航时」由高德广播写入，巡航时永远是 0。
        //    原来这里只看 curSpeed，于是巡航全程都被判成"停车"，每帧把 bearing 拽回锁定值 ——
        //    表现就是"车在走，地图横着不动"。这里改用 GPS 速度兜底（取两者较大值）。
        float kmh = Math.max((float) curSpeed, gpsSpeedMps * 3.6f);
        if (kmh >= 3.0f) {
            bearingLocked = bearing;      // 行驶中持续记录最后朝向
        } else if (bearing == 0f && bearingLocked > 0f) {
            // ★★ 只有「完全没有方向（0°）」时才用上一次的朝向兜底。
            //    原来是无条件 bearing = bearingLocked：
            //    启动时 bearingLocked 被记成 0，之后 GPS 算出 283° 也会被立刻拽回 0 ——
            //    表现就是「车在走、地图始终不转」。停车时保持现值即可，不必回拽。
            bearing = bearingLocked;
        }

        // 帧率统计：每 5 秒一条日志，用数字判断流畅度，别靠"感觉卡"
        fpsCount++;
        long nowMs = System.currentTimeMillis();
        if (fpsLastMs == 0) fpsLastMs = nowMs;
        if (nowMs - fpsLastMs >= 5000) {
            int fps = (int) (fpsCount * 1000L / (nowMs - fpsLastMs));
            Log.i(TAG, "fps=" + fps + " 路网重建=" + roadRebuilds + " 视野=" + Math.round(curViewM) + "m"
                    + " bearing=" + Math.round(bearing) + " render=" + Math.round(renderBearing)
                    + " kmh=" + Math.round(Math.max((float) curSpeed, gpsSpeedMps * 3.6f))
                    + " bv=" + bearingValid);
            fpsCount = 0; fpsLastMs = nowMs; roadRebuilds = 0;
        }
        try {
            cv.drawColor(0x00000000);
            if (!hasFix) {
                drawNoFix(cv);
                // ★ 这里 return 会跳过末尾那句 postInvalidate —— 无定位时画面就再也不刷新了，
                //   "等待 GPS…" 的呼吸动画也冻住。自己补一次。
                if (needAnim()) postInvalidateOnAnimation();
                return;
            }

            stepAnim();
            prepare();

            if (!navActive) {
                // 巡航：没有导航也在，只画路网 + 车标，不出绿线。
                // 这样平时开车也有鹰眼视图，不用等导航开始。
                drawRoadsCached(cv);
                drawCar(cv);
                if (!COMPACT) { drawTopBar(cv); drawSpeedColumn(cv); }
                if (needAnim()) postInvalidateOnAnimation();
                return;
            }

            drawRoadsCached(cv);
            drawArLanes(cv);          // 绿色 AR 车道投影（原厂那种"从远处流过来"的观感）
            drawRoute(cv);
            drawEndpoints(cv);
            drawTurnPoint(cv);        // 路口画一个白色转向箭头（告诉用户到这儿要左/右转）
            drawCar(cv);

            // 转向提示已经移到独立的悬浮窗（TurnArrowView），这里不再画圆形仪表 ——
            // 画在地图里必然压住绿线，用户明确要求"不要和路线图重合"。
            if (!COMPACT) {
                drawTopBar(cv);
                drawSpeedColumn(cv);
            }
            if (diagText != null) drawDiag(cv);
        } catch (Throwable t) {
            Log.e(TAG, "onDraw", t);
        }
        if (needAnim()) postInvalidateOnAnimation();
    }

    /**
     * 绿色 AR 车道投影。
     *
     * 原厂 HUD 中间那组会"从远处飞过来"的东西，其实是 AR 车道识别投影：
     * 沿路面延伸的车道边线 + 一排 V 形箭头，靠透视（近大远小）+ 滚动产生飞驰感。
     * 这里按它的观感做纯视觉复刻，不是真实车道数据。
     */
    private void drawArLanes(Canvas cv) {
        // 沿绿线流动的箭头：像赛车游戏的行车线
        //   —— 比凭空画"车道走廊"靠谱，因为它天然贴着高德给的真实路线走
        List<double[]> rt = route;
        if (rt == null || rt.size() < 4) return;

        int near = routeNearIndex(rt);
        int n = rt.size() - near;
        if (n < 3) return;

        // ── 把路线点投影到屏幕，按等步长采样（最多 96 个，控制每帧开销）
        int step = Math.max(1, n / 96);
        int m = 0;
        for (int i = near; i < rt.size() && m < FLOW_MAX; i += step) {
            project(rt.get(i)[0], rt.get(i)[1]);
            flowX[m] = (float) px;
            flowY[m] = (float) py;
            m++;
        }
        if (m < 3) return;

        // ── 累计屏幕弧长（用屏幕长度排布，间距看起来才均匀）
        flowS[0] = 0f;
        for (int i = 1; i < m; i++) {
            float dx = flowX[i] - flowX[i - 1];
            float dy = flowY[i] - flowY[i - 1];
            flowS[i] = flowS[i - 1] + (float) Math.hypot(dx, dy);
        }
        float total = flowS[m - 1];
        if (total < 30f) return;

        // ── 流动相位：车速越快箭头上移越快；停车也慢慢流
        float kmh = Math.max(4f, gpsSpeedMps * 3.6f);
        float pxPerSec = 26f + kmh * 1.1f;
        float offset = (System.currentTimeMillis() % 1000000L) / 1000f * pxPerSec;

        final float GAP = 30f;
        pStroke.setStyle(Paint.Style.STROKE);
        pStroke.setStrokeCap(Paint.Cap.ROUND);
        pStroke.setStrokeJoin(Paint.Join.ROUND);

        int seg = 1;
        for (float sTarget = offset % GAP; sTarget < total; sTarget += GAP) {
            while (seg < m - 1 && flowS[seg] < sTarget) seg++;
            int i = Math.max(1, seg);
            float t = (sTarget - flowS[i - 1]) / Math.max(1f, flowS[i] - flowS[i - 1]);
            if (t < 0f) t = 0f;
            if (t > 1f) t = 1f;
            float x = flowX[i - 1] + (flowX[i] - flowX[i - 1]) * t;
            float y = flowY[i - 1] + (flowY[i] - flowY[i - 1]) * t;

            // 方向：屏幕坐标系里"朝上"是前进，所以用 atan2(dx, -dy)
            float dx = flowX[i] - flowX[i - 1];
            float dy = flowY[i] - flowY[i - 1];
            if (Math.abs(dx) < 0.01f && Math.abs(dy) < 0.01f) continue;
            float rot = (float) Math.toDegrees(Math.atan2(dx, -dy));

            // 近处大而亮，远处小而淡
            float dCar = (float) Math.hypot(x - W() / 2f, y - carY);
            float k = Math.max(0f, 1f - dCar / (H() * 1.5f));
            float sz = 5.4f + 5.0f * k;
            int alpha = (int) (70 + 185 * k);

            pStroke.setStrokeWidth(Math.max(1.2f, 1.6f + 1.8f * k));
            pStroke.setColor((alpha << 24) | 0x39F07A);

            cv.save();
            cv.rotate(rot, x, y);
            tmp.reset();
            tmp.moveTo(x - sz, y + sz * 0.62f);
            tmp.lineTo(x, y - sz * 0.82f);
            tmp.lineTo(x + sz, y + sz * 0.62f);
            cv.drawPath(tmp, pStroke);
            cv.restore();
        }
    }

    private static final int FLOW_MAX = 96;
    private final float[] flowX = new float[FLOW_MAX];
    private final float[] flowY = new float[FLOW_MAX];
    private final float[] flowS = new float[FLOW_MAX];

    /** 副屏诊断文字（右下角红字）：让车机上不用 adb 也能看到注入卡在哪 */
    private void drawDiag(Canvas cv) {
        String t = diagText;
        if (t == null) return;
        pDiag.setColor(0xFFFF5257);
        pDiag.setTextSize(22f);
        pDiag.setTextAlign(Paint.Align.RIGHT);
        cv.drawText(t, W() - 16, H() - 10, pDiag);
    }

    /** 路网：三级合并成 3 条 Path，3 次 drawPath 画完 */
    private void drawRoads(Canvas cv) {
        List<RoadNet.Road> rs = nearRoads;
        if (rs == null || rs.isEmpty()) return;

        pathMain.reset(); pathSec.reset(); pathMin.reset();
        float w = W(), h = H();
        final float margin = 40f;

        for (int ri = 0, n = rs.size(); ri < n; ri++) {
            RoadNet.Road r = rs.get(ri);
            Path p = levelPath(r.type);
            boolean started = false;
            for (int i = 0, m = r.size(); i < m; i++) {
                project(r.lat[i], r.lng[i]);
                if (px < -margin || px > w + margin || py < -margin || py > h + margin) {
                    started = false;                 // 出界的点断开（路网不需要跨屏连）
                    continue;
                }
                if (!started) { p.moveTo((float) px, (float) py); started = true; }
                else p.lineTo((float) px, (float) py);
            }
        }
        cv.drawPath(pathMin, pMin);
        cv.drawPath(pathSec, pSec);
        cv.drawPath(pathMain, pMain);
    }

    /**
     * 带缓存的路网绘制。
     *
     * 重建条件：
     *  - 窗口尺寸变了 / 路网数据换了新的一份
     *  - 车移动超过 1.5 像素（1 像素≈1 米，再小肉眼看不出差别）
     *  - 转向变化 >0.6° 或视野变化 >2 米（整个投影都变了）
     *
     * 效果：车慢行或停着时，绝大多数帧直接贴图，省掉几百条路的投影与 Path 构建。
     */
    private void drawRoadsCached(Canvas cv) {
        float w = W(), h = H();
        boolean need = roadBmp == null
                || cacheW != (int) w || cacheH != (int) h
                || cacheRef != nearRoads
                || Math.abs(renderBearing - cacheBrg) > 1.5f
                // 视野阈值按比例给：转弯推近时视野是连续变化的，
                // 固定 10m 会让缓存每帧重建（背景路网疯狂重画 → 掉帧）
                || Math.abs(curViewM - cacheView) > Math.max(14f, curViewM * 0.05f);

        if (!need) {
            double dLat = (renderLat - cacheLat) * 111320.0;
            double dLng = (renderLng - cacheLng) * mLng;
            double dPix = Math.sqrt(dLat * dLat + dLng * dLng) / Math.max(0.1, mpp);
            need = dPix > 1.5;
        }
        if (!need) {
            cv.drawBitmap(roadBmp, 0, 0, null);
            return;
        }

        roadRebuilds++;
        if (roadBmp == null || cacheW != (int) w || cacheH != (int) h) {
            roadBmp = Bitmap.createBitmap((int) Math.max(1, w), (int) Math.max(1, h),
                    Bitmap.Config.ARGB_8888);
            roadCv = new Canvas(roadBmp);
        }
        if (roadCv == null) roadCv = new Canvas(roadBmp);
        roadCv.drawColor(0, PorterDuff.Mode.CLEAR);
        drawRoads(roadCv);

        cacheLat = renderLat; cacheLng = renderLng;
        cacheBrg = renderBearing; cacheView = curViewM;
        cacheRef = nearRoads;
        cacheW = (int) w; cacheH = (int) h;

        cv.drawBitmap(roadBmp, 0, 0, null);
    }

    private Path levelPath(String t) {
        if ("motorway".equals(t) || "trunk".equals(t) || "primary".equals(t)) return pathMain;
        if ("secondary".equals(t) || "tertiary".equals(t)) return pathSec;
        return pathMin;
    }

    /**
     * 找「车在路线上的位置」。
     *
     * 不能用全局最近点！掉头路线是 U 形的：返程会从车旁边经过，
     * 全局最近点会落在返程那段上，于是前半段（真正的路口掉头）被整段裁掉，
     * 画面上就变成「绿线直接从车尾向后伸」，看不到掉头 —— 这就是掉头不显示的直接原因。
     *
     * 正确做法：沿路线从头走，取第一个「距离局部最小」的点，也就是车在路线上的投影。
     */
    private int routeNearIndex(List<double[]> rt) {
        int n = rt.size();
        if (n < 2) return 0;

        if (rt != lastRouteRef) {       // 路线换了（重新导航/重新同步）→ 索引归零
            lastRouteRef = rt;
            lastNearIdx = 0;
        }

        // ★★ 两个要点（2026-11-11）：
        // ① 用**真实 GPS 位置**找投影点，不用 renderLat。
        //    renderLat 是"上次定位 + 速度×时间"推算出来的平滑位置，比真实位置慢半拍；
        //    拿它找最近点，算出来永远落在车身后一点点 —— 屏幕上就是走过的那段不消失、留尾巴。
        // ② 索引**只进不退**。走过的路段一旦越过就再也不回来，
        //    这样即便偶尔算偏，也不会把车后的线重新画出来。
        int idx = nearIndexRaw(rt);
        if (idx > lastNearIdx) {
            lastNearIdx = idx;
        } else if (idx < lastNearIdx - 5 && Math.sqrt(hDistReal(rt.get(idx))) < 80) {
            // 唯一的例外：倒车 / 掉头回来，车**真的**回到路线前段（离得很近才算）
            lastNearIdx = idx;
        }
        return lastNearIdx;
    }

    /** 沿路线从头走，取第一个「距离局部最小」的点（掉头 U 形路线必须这么找） */
    private int nearIndexRaw(List<double[]> rt) {
        int n = rt.size();
        double d0 = hDistReal(rt.get(0));
        if (d0 <= hDistReal(rt.get(1))) return 0;
        double dPrev = d0;
        for (int i = 1; i < n - 1; i++) {
            double dCur = hDistReal(rt.get(i));
            double dNext = hDistReal(rt.get(i + 1));
            if (dCur <= dPrev && dCur <= dNext) {
                return (Math.sqrt(dCur) < 300) ? i : 0;
            }
            dPrev = dCur;
        }
        return 0;
    }

    /** 到车"真实"位置的距离平方（不是平滑推算位置） */
    private double hDistReal(double[] p) {
        double dy = (p[0] - carLat) * 111320.0;
        double dx = (p[1] - carLng) * mLng;
        return dx * dx + dy * dy;
    }

    private int lastNearIdx = 0;
    private List<double[]> lastRouteRef = null;

    /** 转向箭头动画状态（原厂那颗 3D 箭头是直模型 + 旋转，我们也这么做） */
    private int lastDrawIcon = -2;
    private long iconChangeMs = 0;
    private float arrowAngle = 0f;
    private long lastGuideLogMs = 0;

    private double hDist(double[] p) {
        double dy = (p[0] - renderLat) * 111320.0;
        double dx = (p[1] - renderLng) * mLng;
        return dx * dx + dy * dy;
    }

    /**
     * 绿线：整条连续画，不跳点。
     * 旧版遇到出界点就 started=false，导致线被切成几段 —— 这是"绿线断掉"的主因。
     */
    /**
     * 绿线：只画高德广播确认过的那一段，超出一米都不画。
     *
     * 之前的做法是「超出部分画虚线」，但虚线也是线 —— 用户看到的仍然是一条
     * 伸向远方的路，心里默认它能走。现在改成到点就断，
     * 线有多长完全等于「高德告诉我们的距离」，一眼就知道信息到哪为止。
     */
    private void drawRoute(Canvas cv) {
        List<double[]> rt = route;
        if (rt == null || rt.size() < 2) return;

        int near = routeNearIndex(rt);

        // ══ 方向自检：绿线不能画到车标下面去 ══
        //
        // 前面修的是数据链路（车头来源、翻转保护、无名道路），但任何一环以后出问题，
        // 画面还是会翻。所以渲染层再放一道闸：真正画之前，先看绿线主体在车标的哪一侧。
        // 车头永远朝屏幕上方，所以正常路线的绝大部分点都在 carY 之上。
        // 掉头（turnIcon==3）例外 —— 它本来就要往回走。
        // ★ 注入路线（routeTrusted）不做方向自检：
        //   那条线是高德内部 PathInfo 直接给的，本来就是权威数据，
        //   而 renderBearing 是平滑插值，刚从 270° 切到 55° 的那几秒
        //   路线必然被投影到车标下方 → 自检拦住 → 永远画不出来（死锁）。
        if (!routeTrusted && turnIcon != 3) {
            int below = 0, total = 0;
            for (int i = near; i < rt.size(); i++) {
                project(rt.get(i)[0], rt.get(i)[1]);
                total++;
                if (py > carY + 24) below++;
            }
            if (total > 4 && below > total * 0.75) {
                if (System.currentTimeMillis() - lastGhostLogMs > 5000) {
                    lastGhostLogMs = System.currentTimeMillis();
                    Log.w(TAG, "方向自检：绿线 " + below + "/" + total
                            + " 个点落在车标下方 → 判定画反，本帧不画");
                }
                return;
            }
        }

        pathRoute.reset();
        boolean started = false;
        double accM = 0;
        double[] prevPt = near > 0 ? rt.get(near - 1) : null;
        for (int i = near, n = rt.size(); i < n; i++) {
            double[] p = rt.get(i);
            if (prevPt != null) accM += RoadNet.dist(prevPt[0], prevPt[1], p[0], p[1]);
            prevPt = p;
            if (!routeTrusted && accM > trustedM) break;   // 高德就说到这儿，不猜了

            project(p[0], p[1]);
            if (!started) {
                // 第一段从车标拉过去：偏航时绿线也不会和车"断开"
                pathRoute.moveTo(W() / 2, carY);
                pathRoute.lineTo((float) px, (float) py);
                started = true;
            } else {
                pathRoute.lineTo((float) px, (float) py);
            }
        }

        if (!started) return;
        cv.drawPath(pathRoute, pGlow);
        cv.drawPath(pathRoute, pCase);
        cv.drawPath(pathRoute, pRoute);
    }

    /** 顶部「高德指令条」：转向箭头 + 距离。这是整套 HUD 里唯一 100% 准确的信息 */
    private void drawGuidance(Canvas cv) {
        int dir = turnIcon;
        int dist = segRemainM;
        if (dir == 0 && dist <= 0) return;

        long nowMs = System.currentTimeMillis();

        // ── 转向角度平滑逼近（OpenGL 逆时针为正，这里统一用屏幕顺时针）
        float targetA = angleOf(dir);
        if (dir != lastDrawIcon) {
            lastDrawIcon = dir;
            iconChangeMs = nowMs;
        }
        float da = targetA - arrowAngle;
        while (da > 180f) da -= 360f;
        while (da < -180f) da += 360f;
        arrowAngle += da * 0.20f;
        if (Math.abs(da) < 0.5f) arrowAngle = targetA;

        // ── 动画参数
        float flyP = Math.min(1f, (nowMs - iconChangeMs) / 780f);      // 飞入进度
        long cyc = nowMs % 2200L;
        float ph = cyc / 2200f * 6.2831853f;
        float idleScale = 1f + 0.10f * (float) Math.sin(ph);           // 呼吸
        float idleDy = 2.6f * (float) Math.sin(ph + 1.1f);             // 上下浮
        float sway = 4.0f * (float) Math.sin(ph * 0.62f + 0.4f);       // 摇摆

        // ══ 圆形仪表：放右上角空白区，避开中间那条绿线
        float R = 31f;
        float cx = W() - R - 6f, cy = R + 6f;

        pFill.setColor(0x8C000000);   // 55% 黑，别把底下的绿线完全盖死
        cv.drawCircle(cx, cy, R, pFill);
        pStroke.setStrokeWidth(2.2f);
        pStroke.setColor(0x46FFFFFF);
        cv.drawCircle(cx, cy, R, pStroke);
        pStroke.setStrokeWidth(1f);
        pStroke.setColor(0x20FFFFFF);
        cv.drawCircle(cx, cy, R - 5.5f, pStroke);

        // ══ 主箭头：照原厂 ARHUD 的样子画 —— 两个并排的粗笔画 L 形箭头
        //   （原厂实际效果是纯蓝 #0A84FF、圆角、一大一小，不是 3D 模型）
        float breathe = 0.92f + 0.08f * idleScale;      // 0.92~1.02 轻微呼吸
        float flyS = 0.55f + 0.45f * flyP;              // 飞入时由小变大
        float baseS = breathe * flyS;
        cv.save();
        cv.rotate(sway * 0.5f, cx, cy + idleDy);
        drawTurnL(cv, cx - 10f, cy - 3f + idleDy, 0.80f * baseS, dir);
        drawTurnL(cv, cx + 10f, cy - 3f + idleDy, 1.00f * baseS, dir);
        cv.restore();

        // ══ 外圈弧线：沿转弯方向依次点亮的小箭头，像赛车游戏那样"往前推"
        {
            float base = angleOf(dir);
            for (int k = 0; k < 3; k++) {
                double deg = base + (k - 1) * 30.0;
                double rad = Math.toRadians(deg);
                float d = R + 10f;
                float px2 = cx + (float) (Math.sin(rad) * d);
                float py2 = cy - (float) (Math.cos(rad) * d);
                float p2 = ((nowMs % 800L) / 800f) + k * 0.22f;
                p2 = p2 - (float) Math.floor(p2);
                int al = (int) (60 + 195 * Math.sin(p2 * Math.PI));
                pFill.setColor((al << 24) | 0x0A84FF);
                cv.drawCircle(px2, py2, 4.2f, pFill);
            }
        }

        // ══ 距离数字：圆下方
        String txt = dist >= 1000
                ? String.format(java.util.Locale.US, "%.1f km", dist / 1000f)
                : dist + " m";
        pText.setColor(0xFFFFFFFF);
        pText.setTextSize(17f);
        pText.setTextAlign(Paint.Align.CENTER);
        cv.drawText(txt, cx, cy + R - 6f, pText);   // 收进圆内底部
        pText.setColor(C_TEXT);

        if (nowMs - lastGuideLogMs > 3000L) {
            lastGuideLogMs = nowMs;
            Log.i(TAG, "转向仪表 dir=" + dir + " fly=" + String.format(java.util.Locale.US, "%.2f", flyP)
                    + " ang=" + Math.round(arrowAngle));
        }
    }

    /**
     * 画原厂那种 L 形转弯箭头：粗笔画 + 圆角 + 蓝色实心三角头。
     * k 是缩放（1.0 约 26px 高），dir 同 turnIcon：1 左 / 2 右 / 3 掉头 / 其他直行
     */
    private void drawTurnL(Canvas cv, float cx, float cy, float k, int dir) {
        final int BLUE = 0xFF0A84FF;
        pStroke.setStyle(Paint.Style.STROKE);
        pStroke.setStrokeWidth(6.2f * k);
        pStroke.setStrokeCap(Paint.Cap.ROUND);
        pStroke.setStrokeJoin(Paint.Join.ROUND);
        pStroke.setColor(BLUE);
        pFill.setColor(BLUE);

        tmp.reset();
        if (dir == 2) {                    // 右转
            tmp.moveTo(cx - 6 * k, cy + 11 * k);
            tmp.lineTo(cx - 6 * k, cy - 1 * k);
            tmp.quadTo(cx - 6 * k, cy - 8 * k, cx + 1 * k, cy - 8 * k);
            tmp.lineTo(cx + 4 * k, cy - 8 * k);
            cv.drawPath(tmp, pStroke);
            Path h = tmpp();
            h.reset();
            h.moveTo(cx + 10 * k, cy - 8 * k);
            h.lineTo(cx + 2 * k, cy - 14 * k);
            h.lineTo(cx + 2 * k, cy - 2 * k);
            h.close();
            cv.drawPath(h, pFill);
        } else if (dir == 1) {             // 左转
            tmp.moveTo(cx + 6 * k, cy + 11 * k);
            tmp.lineTo(cx + 6 * k, cy - 1 * k);
            tmp.quadTo(cx + 6 * k, cy - 8 * k, cx - 1 * k, cy - 8 * k);
            tmp.lineTo(cx - 4 * k, cy - 8 * k);
            cv.drawPath(tmp, pStroke);
            Path h = tmpp();
            h.reset();
            h.moveTo(cx - 10 * k, cy - 8 * k);
            h.lineTo(cx - 2 * k, cy - 14 * k);
            h.lineTo(cx - 2 * k, cy - 2 * k);
            h.close();
            cv.drawPath(h, pFill);
        } else if (dir == 3) {             // 掉头
            tmp.moveTo(cx + 6 * k, cy + 11 * k);
            tmp.lineTo(cx + 6 * k, cy - 3 * k);
            tmp.quadTo(cx + 6 * k, cy - 11 * k, cx - 5 * k, cy - 11 * k);
            tmp.lineTo(cx - 5 * k, cy + 3 * k);
            cv.drawPath(tmp, pStroke);
            Path h = tmpp();
            h.reset();
            h.moveTo(cx - 5 * k, cy + 11 * k);
            h.lineTo(cx - 11 * k, cy + 3 * k);
            h.lineTo(cx + 1 * k, cy + 3 * k);
            h.close();
            cv.drawPath(h, pFill);
        } else {                           // 直行
            tmp.moveTo(cx, cy + 11 * k);
            tmp.lineTo(cx, cy - 7 * k);
            cv.drawPath(tmp, pStroke);
            Path h = tmpp();
            h.reset();
            h.moveTo(cx, cy - 14 * k);
            h.lineTo(cx - 6 * k, cy - 5 * k);
            h.lineTo(cx + 6 * k, cy - 5 * k);
            h.close();
            cv.drawPath(h, pFill);
        }
        pStroke.setStrokeWidth(2.2f);
    }

    /** 转向图标 → 箭头旋转角度（车头朝上，顺时针为正） */
    private float angleOf(int dir) {
        if (dir == 1) return -90f;    // 左转
        if (dir == 2) return 90f;     // 右转
        if (dir == 3) return 180f;    // 掉头
        return 0f;                    // 直行
    }

    /** 起点绿点 / 终点红旗 */
    private void drawEndpoints(Canvas cv) {
        List<double[]> rt = route;
        if (rt == null || rt.size() < 2) return;

        // 起点：取「车在路线上的投影点」，不是 route[0]（那是算路时的旧位置，车一动就飘后面去了）
        int nearIdx = routeNearIndex(rt);
        double[] s = rt.get(nearIdx);
        project(s[0], s[1]);
        float sx = (float) px, sy = (float) py;
        // 离车标太近就不画（车标本身就是起点，画了也被盖住）
        // 注入路线也不画：车标已经在那了，多一个绿点只会让人以为那是个"锚点"
        boolean farEnough = !routeTrusted && Math.hypot(sx - W() / 2, sy - carY) > 18f;
        if (farEnough && inView(sx, sy, 30f)) {
            pFill.setColor(C_START);
            cv.drawCircle(sx, sy, 6.5f, pFill);
            pStroke.setColor(0xFFFFFFFF);
            pStroke.setStrokeWidth(2.6f);
            cv.drawCircle(sx, sy, 6.5f, pStroke);
        }

        // 示意线没有真实终点：末端只是"高德的信息到此为止"，
        // 画一面红旗会被理解成目的地，反而不对。改成画一个小圆点。
        if (routeIsGuide) {
            double[] ee = rt.get(rt.size() - 1);
            project(ee[0], ee[1]);
            float tx = (float) px, ty = (float) py;
            if (inView(tx, ty, 20f)) {
                pFill.setColor(0xCC1BE06A);
                cv.drawCircle(tx, ty, 3.6f, pFill);
            }
            return;
        }

        // 终点超出高德确认的距离就不画。
        // 绿线本来只到那儿就断了，再冒出一个红旗或边缘箭头，
        // 会让人以为"路线还有这么长、只是没画出来"，反而误导。
        double toEnd = 0;
        for (int i = nearIdx + 1; i < rt.size(); i++) {
            toEnd += RoadNet.dist(rt.get(i - 1)[0], rt.get(i - 1)[1], rt.get(i)[0], rt.get(i)[1]);
            if (toEnd > trustedM) break;
        }
        if (toEnd > trustedM) return;

        // 终点：在视野内画旗子；在视野外画边缘指示器（否则长途导航根本看不到终点）
        double[] e = rt.get(rt.size() - 1);
        project(e[0], e[1]);
        float ex = (float) px, ey = (float) py;
        if (inView(ex, ey, 26f)) {
            pStroke.setColor(0xFFFFFFFF);
            pStroke.setStrokeWidth(2.6f);
            cv.drawLine(ex, ey, ex, ey - 20f, pStroke);

            tmp.reset();
            tmp.moveTo(ex, ey - 20f);
            tmp.lineTo(ex + 13f, ey - 15.5f);
            tmp.lineTo(ex, ey - 11f);
            tmp.close();
            pFill.setColor(C_END);
            cv.drawPath(tmp, pFill);

            pFill.setColor(0xFFFFFFFF);
            cv.drawCircle(ex, ey, 3.2f, pFill);
        } else {
            drawEdgePointer(cv, ex, ey);
        }
    }

    /** 终点在视野外：在窗口边缘画一个指向终点的三角标 */
    private void drawEdgePointer(Canvas cv, float tx, float ty) {
        float cx = W() / 2f, cy = carY;
        float dx = tx - cx, dy = ty - cy;
        float len = (float) Math.sqrt(dx * dx + dy * dy);
        if (len < 1f) return;
        dx /= len; dy /= len;

        float m = 16f;
        float t1 = Math.abs(dx) < 1e-4f ? Float.MAX_VALUE : ((dx > 0 ? W() - m : m) - cx) / dx;
        float t2 = Math.abs(dy) < 1e-4f ? Float.MAX_VALUE : ((dy > 0 ? H() - m : m) - cy) / dy;
        float t = Math.min(Math.abs(t1), Math.abs(t2));
        float ox = cx + dx * t, oy = cy + dy * t;

        cv.save();
        cv.translate(ox, oy);
        cv.rotate((float) Math.toDegrees(Math.atan2(dy, dx)) + 90f);
        tmp.reset();
        tmp.moveTo(0f, -10f);
        tmp.lineTo(7f, 7f);
        tmp.lineTo(0f, 3f);
        tmp.lineTo(-7f, 7f);
        tmp.close();
        pFill.setColor(C_END);
        cv.drawPath(tmp, pFill);
        pStroke.setColor(0xFFFFFFFF);
        pStroke.setStrokeWidth(1.8f);
        cv.drawPath(tmp, pStroke);
        cv.restore();
    }

    /**
     * 路口转向箭头：沿绿线的真实走向贴着画，宽度 = 绿线宽度，颜色用黄色。
     *
     * 两个关键点（v7.5）：
     *   ① 形状不再是固定 L 型。之前 arm 是固定 7px 横向，遇到 30°/45° 的斜路口，
     *      拐过去那一段就和绿线分叉了。现在按绿线在路口的「进入方向 / 出去方向」
     *      现场构造：进入方向一段 + 圆角 + 出去方向一段 + 箭帽，
     *      转弯后那段必然和绿线重合。
     *   ② 颜色改黄色。路网本来就是白线，白箭头顶在白路上直接看不见了。
     */
    private void drawTurnPoint(Canvas cv) {
        // 2026-10-31 用户实车测试：这个箭头在 430×180 的小窗里还是不够明显，
        // 而且再大就会盖住绿线。直接不画了，转向信息靠顶部指令条 + 绿线的拐弯本身表达。
        if (!USE_TURN_ARROW) return;
        if (turnPointLat == 0 || turnArrowDir <= 0) return;
        project(turnPointLat, turnPointLng);
        float tx = (float) px, ty = (float) py;
        if (!inView(tx, ty, 40f)) return;

        float[] d = turnScreenDirs();
        cv.save();
        cv.translate(tx, ty);
        if (d != null) {
            cv.rotate(d[0] + 90f);                 // 让「进入方向」朝上
            float rel = d[1] - d[0];
            while (rel > 180f) rel -= 360f;
            while (rel < -180f) rel += 360f;
            drawTurnArrowRel(cv, rel);
        } else {
            drawTurnArrowBig(cv, 0f, 0f, turnArrowDir);   // 拿不到方向就退回固定形状
        }
        cv.restore();
    }

    /**
     * 路口处在绿线上的「进入方向 / 出去方向」（屏幕角度，度；0=向右 -90=向上）。
     * 拿不到可靠方向返回 null。
     */
    private float[] turnScreenDirs() {
        List<double[]> rt = route;
        if (rt == null || rt.size() < 3) return null;
        int idx = -1;
        double best = Double.MAX_VALUE;
        for (int i = 0; i < rt.size(); i++) {
            double[] p = rt.get(i);
            double d = RoadNet.dist(p[0], p[1], turnPointLat, turnPointLng);
            if (d < best) { best = d; idx = i; }
        }
        if (idx <= 0 || best > 60) return null;

        // 进入方向：往回退十几米取，避免路口附近点太密导致角度乱抖
        int j = idx;
        double acc = 0;
        while (j > 0 && acc < 12) {
            double[] a = rt.get(j - 1), b = rt.get(j);
            acc += RoadNet.dist(a[0], a[1], b[0], b[1]);
            j--;
        }
        float inDeg = screenDeg(rt.get(j), rt.get(idx));
        if (Float.isNaN(inDeg)) return null;

        // 出去方向：往前走十米；路线到路口就断了的话按转向类型推
        int k = idx;
        acc = 0;
        while (k < rt.size() - 1 && acc < 10) {
            double[] a = rt.get(k), b = rt.get(k + 1);
            acc += RoadNet.dist(a[0], a[1], b[0], b[1]);
            k++;
        }
        float outDeg = k > idx ? screenDeg(rt.get(idx), rt.get(k)) : Float.NaN;
        if (Float.isNaN(outDeg)) {
            outDeg = inDeg + (turnArrowDir == 1 ? -90f : turnArrowDir == 2 ? 90f : 180f);
        }
        turnDirs[0] = inDeg;
        turnDirs[1] = outDeg;
        return turnDirs;
    }

    private final float[] turnDirs = new float[2];

    /** 两点在屏幕上的方向（度）。太近返回 NaN */
    private float screenDeg(double[] a, double[] b) {
        project(a[0], a[1]);
        float ax = (float) px, ay = (float) py;
        project(b[0], b[1]);
        float bx = (float) px, by = (float) py;
        if (Math.hypot(bx - ax, by - ay) < 1.2f) return Float.NaN;
        return (float) Math.toDegrees(Math.atan2(by - ay, bx - ax));
    }

    /**
     * 按「出去方向相对进入方向的角度」构造箭头。
     * 局部坐标：进入方向朝上（-Y），出口方向 = (sin rel, -cos rel)。
     */
    private void drawTurnArrowRel(Canvas cv, float relDeg) {
        final float back  = 16f;     // 箭尾长度：太短会缩成拐角处"一坨"，拉长才像个箭头
        final float fwd   = 12f;     // 转弯后沿新方向伸出的长度（贴着绿线拐过去）
        final float headLen  = 11f;
        final float headHalf = ROUTE_W * 0.65f;   // 箭帽全宽 13 < 绿线外沿 14（再宽就压不住了）

        tmp.reset();
        float hx, hy, hb;
        if (Math.abs(relDeg) > 150f) {            // 掉头：绕半圈回来
            tmp.moveTo(0f, back);
            tmp.lineTo(0f, -3f);
            tmp.quadTo(0f, -9f, -5f, -9f);
            tmp.lineTo(-5f, -1f);
            hx = -5f; hy = 1f; hb = 180f;
        } else {
            double rr = Math.toRadians(relDeg);
            float ox = (float) Math.sin(rr), oy = -(float) Math.cos(rr);
            tmp.moveTo(0f, back);
            tmp.lineTo(0f, -3f);
            tmp.quadTo(0f, 0f, ox * 3.5f, oy * 3.5f);
            tmp.lineTo(ox * fwd, oy * fwd);
            hx = ox * fwd; hy = oy * fwd;
            hb = (float) Math.toDegrees(Math.atan2(ox, -oy));
        }
        drawArrowBody(cv, hx, hy, hb, headLen, headHalf);
    }

    /**
     * 固定形状的转向箭头（拿不到绿线方向时的兜底）。
     * 尺寸规则同 v7.4：箭杆 = 绿线宽，箭帽 11 < 绿线外沿 14。
     */
    private void drawTurnArrowBig(Canvas cv, float cx, float cy, int dir) {
        final float headHalf = ROUTE_W * 0.65f;
        final float headLen  = 11f;
        final float armX  = 7f;
        final float up    = 14f;
        final float bend  = 7.5f;

        tmp.reset();
        float hx, hy, hb;
        if (dir == 1) {
            tmp.moveTo(cx, cy + up);
            tmp.lineTo(cx, cy - 2f);
            tmp.quadTo(cx, cy - bend, cx - armX, cy - bend);
            tmp.lineTo(cx - armX - 1f, cy - bend);
            hx = cx - armX - 1f; hy = cy - bend; hb = 270f;
        } else if (dir == 2) {
            tmp.moveTo(cx, cy + up);
            tmp.lineTo(cx, cy - 2f);
            tmp.quadTo(cx, cy - bend, cx + armX, cy - bend);
            tmp.lineTo(cx + armX + 1f, cy - bend);
            hx = cx + armX + 1f; hy = cy - bend; hb = 90f;
        } else if (dir == 3) {
            tmp.moveTo(cx + 4.5f, cy + up);
            tmp.lineTo(cx + 4.5f, cy - 2f);
            tmp.quadTo(cx + 4.5f, cy - bend - 1.5f, cx - 2f, cy - bend - 1.5f);
            tmp.lineTo(cx - 4.5f, cy - bend - 1.5f);
            tmp.lineTo(cx - 4.5f, cy - 1f);
            hx = cx - 4.5f; hy = cy + 1f; hb = 180f;
        } else {
            tmp.moveTo(cx, cy + up);
            tmp.lineTo(cx, cy - 3f);
            hx = cx; hy = cy - 3f; hb = 0f;
        }
        drawArrowBody(cv, hx, hy, hb, headLen, headHalf);
    }

    /** 统一的箭头绘制：黄色主体 + 深黄描边（先描边后主体） */
    private void drawArrowBody(Canvas cv, float hx, float hy, float hb,
                               float headLen, float headHalf) {
        pStroke.setStyle(Paint.Style.STROKE);
        pStroke.setStrokeWidth(ROUTE_CASE_W);
        pStroke.setColor(C_TURN_CASE);
        cv.drawPath(tmp, pStroke);
        drawTri(cv, hx, hy, hb, headLen + 1.2f, headHalf + 1.2f, C_TURN_CASE);

        pStroke.setStrokeWidth(ROUTE_W);
        pStroke.setColor(C_TURN);
        cv.drawPath(tmp, pStroke);
        drawTri(cv, hx, hy, hb, headLen, headHalf, C_TURN);
    }

    /**
     * 实心三角（brg: 0朝上 90朝右 180朝下 270朝左）。
     * len = 根点到尖端；halfW = 底边半宽（底边总宽 = 2×halfW）。
     *
     * ★ 必须用独立的 Path：共用 tmp 会把外面正在用的箭杆路径冲掉，
     *   表现为「深色箭杆画出来了、白色箭杆消失」。
     */
    private void drawTri(Canvas cv, float x, float y, float brg,
                         float len, float halfW, int color) {
        double rad = Math.toRadians(brg);
        double ux = Math.sin(rad), uy = -Math.cos(rad);
        double nx = -uy, ny = ux;
        pathTri.reset();
        pathTri.moveTo((float) (x + ux * len), (float) (y + uy * len));
        pathTri.lineTo((float) (x - ux * len * 0.2 + nx * halfW),
                       (float) (y - uy * len * 0.2 + ny * halfW));
        pathTri.lineTo((float) (x - ux * len * 0.2 - nx * halfW),
                       (float) (y - uy * len * 0.2 - ny * halfW));
        pathTri.close();
        pFill.setStyle(Paint.Style.FILL);
        pFill.setColor(color);
        cv.drawPath(pathTri, pFill);
    }

    private final Path pathTri = new Path();

    private boolean inView(float x, float y, float m) {
        return x > -m && x < W() + m && y > -m && y < H() + m;
    }

    private void drawNoFix(Canvas cv) {
        pText.setColor(0xFF8899AA);
        pText.setTextSize(22f);
        cv.drawText("等待 GPS…", W() / 2, H() / 2, pText);
        pGuess.setStyle(Paint.Style.STROKE);
        pGuess.setColor(0x991BE06A);
        pGuess.setStrokeWidth(5f);
        pGuess.setStrokeCap(Paint.Cap.ROUND);
        pGuess.setPathEffect(new android.graphics.DashPathEffect(new float[]{13f, 11f}, 0f));

        pText.setColor(C_TEXT);
    }

    /** 车标：白色实心箭头 + 投影，随透视压扁，像一辆车贴在路面上 */
    private void drawCar(Canvas cv) {
        float cx = W() / 2, cy = carY;
        float k = 11.6f;

        cv.save();
        cv.scale(1f, 0.86f, cx, cy);

        // 落地阴影（让车标"贴"在路上，而不是浮着）
        carPath(cx, cy + 2.6f, k);
        pFill.setColor(0x4D000000);
        cv.drawPath(tmp, pFill);

        // 白色主体
        carPath(cx, cy, k);
        pFill.setColor(0xFFFFFFFF);
        cv.drawPath(tmp, pFill);

        // 极细深色边，勾出轮廓
        pStroke.setColor(0xB30A1016);
        pStroke.setStrokeWidth(1.1f);
        pStroke.setStrokeJoin(Paint.Join.ROUND);
        cv.drawPath(tmp, pStroke);

        cv.restore();

        // 倒车提示：车尾方向三根短线
        if (reversing) {
            pStroke.setColor(0xFFFFC53D);
            pStroke.setStrokeWidth(2.0f);
            float y0 = cy + k * 1.20f, y1 = y0 + 5.5f;
            cv.drawLine(cx - 6f, y0, cx - 6f, y1, pStroke);
            cv.drawLine(cx, y0, cx, y1, pStroke);
            cv.drawLine(cx + 6f, y0, cx + 6f, y1, pStroke);
            pStroke.setColor(0xFFFFFFFF);
        }
    }

    private void carPath(float cx, float cy, float k) {
        tmp.reset();
        tmp.moveTo(cx, cy - k * 1.30f);
        tmp.lineTo(cx + k * 0.92f, cy + k * 0.98f);
        tmp.lineTo(cx, cy + k * 0.44f);
        tmp.lineTo(cx - k * 0.92f, cy + k * 0.98f);
        tmp.close();
    }

    /**
     * 转弯处的大白色指示箭头（学高德）：只画「下一个转弯」，一个大箭头压在弯道上，
     * 指向转弯后的行进方向。不是沿路撒一排小箭头。
     */
    private void drawTurnMarker(Canvas cv) {
        List<double[]> rt = route;
        if (rt == null || rt.size() < 6) return;
        int near = routeNearIndex(rt);

        // 车在路线上的累计里程（不能从 near 之后才开始找转弯：
        // 车标常常落在路线中段，真正的转弯在它后面，会被直接跳过）
        double carAcc = 0;
        for (int i = 1; i <= near && i < rt.size(); i++) {
            carAcc += RoadNet.dist(rt.get(i - 1)[0], rt.get(i - 1)[1], rt.get(i)[0], rt.get(i)[1]);
        }

        double acc = 0;
        int hit = -1;
        for (int i = 1; i < rt.size() - 1; i++) {
            acc += RoadNet.dist(rt.get(i - 1)[0], rt.get(i - 1)[1], rt.get(i)[0], rt.get(i)[1]);
            if (acc < carAcc + 18) continue;              // 车身后 / 脚下 的转弯不标
            if (acc > carAcc + Math.max(200.0, trustedM)) break;

            double b1 = RoadNet.bearing(rt.get(i - 1), rt.get(i));
            double b2 = RoadNet.bearing(rt.get(i), rt.get(i + 1));
            double d = ((b2 - b1 + 540) % 360) - 180;
            if (Math.abs(d) < 20) continue;

            project(rt.get(i)[0], rt.get(i)[1]);
            float x = (float) px, y = (float) py;
            if (x < -40 || x > W() + 40 || y < -40 || y > H() + 40) continue;

            int j = Math.min(i + 2, rt.size() - 1);
            project(rt.get(j)[0], rt.get(j)[1]);
            float dx = (float) px - x, dy = (float) py - y;
            float len = (float) Math.hypot(dx, dy);
            if (len < 1.2f) continue;
            dx /= len; dy /= len;

            drawBigArrow(cv, x, y, dx, dy, acc - carAcc);
            return;                                        // 只标下一个转弯
        }
    }

    /** 白色箭头：尖头 + 收腰 + 短尾，尺寸随远近轻微缩放 */
    private void drawBigArrow(Canvas cv, float x, float y, float dx, float dy, double dist) {
        float t = (carY - y) / Math.max(1f, carY);
        if (t < 0f) t = 0f;
        if (t > 1f) t = 1f;
        float s = 22f - 7.5f * t;            // 近 22，远 14.5
        float nx = -dy, ny = dx;

        tmp.reset();
        tmp.moveTo(x + dx * s * 0.95f, y + dy * s * 0.95f);                    // 尖端
        tmp.lineTo(x - dx * s * 0.12f - nx * s * 0.60f, y - dy * s * 0.12f - ny * s * 0.60f);
        tmp.lineTo(x - dx * s * 0.58f - nx * s * 0.24f, y - dy * s * 0.58f - ny * s * 0.24f);
        tmp.lineTo(x - dx * s * 0.58f + nx * s * 0.24f, y - dy * s * 0.58f + ny * s * 0.24f);
        tmp.lineTo(x - dx * s * 0.12f + nx * s * 0.60f, y - dy * s * 0.12f + ny * s * 0.60f);
        tmp.close();

        pFill.setColor(0x33000000);
        cv.save();
        cv.translate(0f, 1.6f);
        cv.drawPath(tmp, pFill);
        cv.restore();

        pFill.setColor(0xFFFFFFFF);
        cv.drawPath(tmp, pFill);
    }

    // ══════════════════════════ 文字层（COMPACT 关闭时才画）
    private void drawTopBar(Canvas cv) {
        float cy = 54f;
        drawTurnArrow(cv, 90f, cy, 20f, turnIcon);
        pText.setTextAlign(Paint.Align.LEFT);
        pText.setTextSize(40f);
        cv.drawText(segRemainM > 0 ? (segRemainM >= 1000
                ? String.format(java.util.Locale.US, "%.1f", segRemainM / 1000f)
                : String.valueOf(segRemainM)) : "--", 128f, cy + 14f, pText);
        pText.setTextSize(18f);
        cv.drawText(segRemainM >= 1000 ? "公里" : "米", 206f, cy + 12f, pText);
        if (nextRoadName != null && !nextRoadName.isEmpty()) {
            pText.setTextSize(26f);
            cv.drawText(nextRoadName, 250f, cy + 8f, pText);
        }
        pText.setTextAlign(Paint.Align.RIGHT);
        pText.setTextSize(18f);
        String remain = routeRemainText == null ? "" : routeRemainText;
        if (routeRemainTimeText != null && !routeRemainTimeText.isEmpty()) {
            remain = remain.isEmpty() ? routeRemainTimeText : (remain + " · " + routeRemainTimeText);
        }
        if (!remain.isEmpty()) cv.drawText(remain, W() - 24f, cy - 4f, pText);
        if (etaText != null && !etaText.isEmpty()) {
            pText.setTextSize(15f);
            pText.setColor(0xFFB8C6D4);
            cv.drawText(etaText.contains("到达") ? etaText : (etaText + " 到达"), W() - 24f, cy + 20f, pText);
            pGuess.setStyle(Paint.Style.STROKE);
        pGuess.setColor(0x991BE06A);
        pGuess.setStrokeWidth(5f);
        pGuess.setStrokeCap(Paint.Cap.ROUND);
        pGuess.setPathEffect(new android.graphics.DashPathEffect(new float[]{13f, 11f}, 0f));

        pText.setColor(C_TEXT);
        }
        pText.setTextAlign(Paint.Align.CENTER);
    }

    private void drawTurnArrow(Canvas cv, float cx, float cy, float r, int dir) {
        pStroke.setStrokeWidth(4.2f);
        pStroke.setColor(Color.WHITE);
        float k = r / 20f;
        tmp.reset();
        if (dir == 1) {
            tmp.moveTo(cx + 6 * k, cy + 16 * k);
            tmp.lineTo(cx + 6 * k, cy - 4 * k);
            tmp.quadTo(cx + 6 * k, cy - 14 * k, cx - 4 * k, cy - 14 * k);
            tmp.lineTo(cx - 9 * k, cy - 14 * k);
            cv.drawPath(tmp, pStroke);
            arrowHead(cv, cx - 12 * k, cy - 14 * k, -90f, 8 * k);
        } else if (dir == 2) {
            tmp.moveTo(cx - 6 * k, cy + 16 * k);
            tmp.lineTo(cx - 6 * k, cy - 4 * k);
            tmp.quadTo(cx - 6 * k, cy - 14 * k, cx + 4 * k, cy - 14 * k);
            tmp.lineTo(cx + 9 * k, cy - 14 * k);
            cv.drawPath(tmp, pStroke);
            arrowHead(cv, cx + 12 * k, cy - 14 * k, 90f, 8 * k);
        } else if (dir == 3) {
            // 掉头：右下起笔 → 向上 → 半圆绕回左侧 → 向下，箭头朝下
            tmp.moveTo(cx + 5 * k, cy + 15 * k);
            tmp.lineTo(cx + 5 * k, cy - 3 * k);
            tmp.quadTo(cx + 5 * k, cy - 13 * k, cx - 6 * k, cy - 13 * k);
            tmp.lineTo(cx - 6 * k, cy + 3 * k);
            cv.drawPath(tmp, pStroke);
            arrowHead(cv, cx - 6 * k, cy + 9 * k, 180f, 9 * k);
        } else {
            tmp.moveTo(cx, cy + 16 * k);
            tmp.lineTo(cx, cy - 12 * k);
            cv.drawPath(tmp, pStroke);
            arrowHead(cv, cx, cy - 16 * k, 0f, 9 * k);
        }
    }

    private void arrowHead(Canvas cv, float x, float y, float deg, float size) {
        cv.save();
        cv.rotate(deg, x, y);
        Path h = tmpp();
        h.reset();
        h.moveTo(x, y);
        h.lineTo(x - size * 0.62f, y + size);
        h.lineTo(x + size * 0.62f, y + size);
        h.close();
        pFill.setColor(Color.WHITE);
        cv.drawPath(h, pFill);
        cv.restore();
    }

    private Path tmpp() { return pathArrow; }
    private final Path pathArrow = new Path();

    private void drawSpeedColumn(Canvas cv) {
        float x = 34f, y = H() - 96f;
        pText.setTextAlign(Paint.Align.LEFT);
        pText.setTextSize(52f);
        cv.drawText(String.valueOf(curSpeed), x, y + 44f, pText);
        pText.setTextSize(16f);
        pText.setColor(0xFF9FB0BF);
        cv.drawText("km/h", x + 2f, y + 66f, pText);
        pGuess.setStyle(Paint.Style.STROKE);
        pGuess.setColor(0x991BE06A);
        pGuess.setStrokeWidth(5f);
        pGuess.setStrokeCap(Paint.Cap.ROUND);
        pGuess.setPathEffect(new android.graphics.DashPathEffect(new float[]{13f, 11f}, 0f));

        pText.setColor(C_TEXT);
        if (limitSpeed > 0) {
            float ccx = x + 122f, ccy = y + 28f, r = 27f;
            pStroke.setColor(C_LIMIT);
            pStroke.setStrokeWidth(3.6f);
            cv.drawCircle(ccx, ccy, r, pStroke);
            pText.setTextAlign(Paint.Align.CENTER);
            pText.setTextSize(26f);
            cv.drawText(String.valueOf(limitSpeed), ccx, ccy + 9f, pText);
        }
        if (cameraDistM > 0) {
            float ccx = x + 178f, ccy = y + 28f;
            tmp.reset();
            tmp.moveTo(ccx, ccy - 13f);
            tmp.lineTo(ccx + 13f, ccy + 6f);
            tmp.lineTo(ccx - 13f, ccy + 6f);
            tmp.close();
            pFill.setColor(0xFFFFC53D);
            cv.drawPath(tmp, pFill);
            pText.setTextAlign(Paint.Align.LEFT);
            pText.setTextSize(17f);
            pText.setColor(0xFFFFC53D);
            cv.drawText(cameraDistM >= 1000
                    ? String.format(java.util.Locale.US, "%.1fkm", cameraDistM / 1000f)
                    : cameraDistM + "m", ccx + 20f, ccy + 8f, pText);
            pGuess.setStyle(Paint.Style.STROKE);
        pGuess.setColor(0x991BE06A);
        pGuess.setStrokeWidth(5f);
        pGuess.setStrokeCap(Paint.Cap.ROUND);
        pGuess.setPathEffect(new android.graphics.DashPathEffect(new float[]{13f, 11f}, 0f));

        pText.setColor(C_TEXT);
        }
        pText.setTextAlign(Paint.Align.CENTER);
    }
}
