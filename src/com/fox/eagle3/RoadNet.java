package com.fox.eagle3;

import android.content.Context;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

/**
 * 本地路网 + 算路。
 *
 * 数据来自 assets/roads.bin（由 chongqing.osm.pbf 离线提取），坐标全部 WGS-84。
 *
 * v4.1 重写要点：
 *   1. 图改成「有向边」状态（edge-based），不再用节点状态 —— 节点级 Dijkstra 在数学上
 *      禁止回头，所以「前方路口掉头」永远算不出来，绿线只能绕大圈或者干脆没有。
 *      改成有向边后 U-turn 是合法状态转移，只是带罚分。
 *   2. 起点按车头方向锁定第一段：车不能原地掉头，必须「先往前开，到路口再掉头」。
 *      这是绿线方向与导航一致的关键。
 *   3. 起点/终点都吸附到「最近路段」，不是「最近节点」，误差从几百米降到几米。
 *   4. A* 启发 + 预分配缓冲 + 零 GC，单次算路 20~60ms。
 */
final class RoadNet {

    private static final String TAG = "Eagle3Net";

    /** 一条道路：等级 + 点串（lat,lng 分开存，省内存） */
    static final class Road {
        final String type;
        final double[] lat;
        final double[] lng;
        /** OSM 路名（如「嘉瑞大道」）；没名字就是 null。高德广播也报路名，两边能对上 */
        final String name;
        Road(String t, String n, double[] la, double[] lo) { type = t; name = n; lat = la; lng = lo; }
        int size() { return lat.length; }
    }

    final List<Road> roads = new ArrayList<>();
    final List<double[]> signals = new ArrayList<>();
    final List<double[]> crossings = new ArrayList<>();
    final List<double[]> demoRoute = new ArrayList<>();   // 数据内预置路线（演示用）
    double centerLat = 29.7466, centerLng = 106.4835;

    boolean loaded = false;

    // ── 图（有向边 CSR）────────────────────────────────────────────
    private int nNodes = 0;
    private double[] nLat = new double[0], nLng = new double[0];
    private int[] adjStart = new int[1];     // nNodes+1
    private int[] adjTo = new int[0];        // E
    private int[] adjRev = new int[0];       // E，反向边 id
    private float[] adjLen = new float[0];   // E，米
    private float[] adjBrg = new float[0];   // E，方位角

    private int segCount = 0;
    private int[] segU = new int[0], segV = new int[0];
    private int[] segEdge = new int[0];      // 每条路段 u→v 方向的有向边 id

    // 绘制用空间索引：0.02°(≈2km) 网格 → 道路下标
    private final Map<Long, List<Integer>> grid = new HashMap<>();
    private static final double GRID = 0.02;

    // 吸附用路段索引：0.0015°(≈165m) 网格
    // 用「打包 long 数组 + 排序 + 二分」而不是 HashMap<Long,List<Integer>>：
    // 78 万条路段会产生 156 万个装箱 Integer（约 50MB），车机上直接顶到 GC 天花板。
    private static final double SGRID = 0.0015;
    private long[] segIdx = new long[0];
    private int segIdxN = 0;

    // ── 算路缓冲（复用，零分配）
    private double[] gScore = new double[0];
    private int[] gStamp = new int[0];
    private int[] closed = new int[0];
    private int[] prevEdge = new int[0];
    private double[] fScore = new double[0];
    private int[] heap = new int[0];
    private int heapN = 0;
    private int gen = 0;
    private int goalNode = -1;

    // 掉头 / 转向代价（米）
    private static final double PENALTY_UTURN_JUNCTION = 22.0;   // 路口掉头
    private static final double PENALTY_UTURN_MIDROAD = 320.0;   // 路段中间掉头（不允许，重罚）
    private static final double PENALTY_SHARP = 40.0;            // 非原路的急转

    /** 导航明确说要掉头时的中间掉头罚分（放宽，让绿线就近掉头而不是绕一大圈） */
    private double uturnMid = PENALTY_UTURN_MIDROAD;

    // ── 高德引导约束
    // 高德给的下一步动作 + 距离，用来约束本地算路落在「同一个路口、同一个转向」上。
    // 这是目前唯一能拿到的路线信息（广播和 JSON 协议都没有几何），能把
    // 「导航让直行左转、投影却掉头」这类大偏差压下去。
    // 高德引导序列：翻滚累积的转向骨架（0 直行 / 1 左 / 2 右 / 3 掉头）
    private int[] gTurns = null;
    private double[] gDists = null;
    String dbgAnchor = "";           // 最近一次锚定过程（排查用）
    /** 最近一次算路成功锚定了几个引导点（0 = 完全没锚上） */
    int lastAnchorSteps = 0;

    /**
     * 只由高德引导决定的那一段（车位置 → 沿当前路 → 路口按引导转向 → 下一段）。
     *
     * 这是唯一不含猜测的路线：它既走真实路网，又严格按高德的转向走，
     * 后面没有 A* 补的路。绘制绿线时应该用它，而不是 A* 的完整结果 ——
     * 否则「车对不对得上」和「路对不对得上」是两码事。
     */
    private final java.util.List<double[]> anchorPath = new java.util.ArrayList<>();

    java.util.List<double[]> anchorPath() { return anchorPath; }

    private static long gkey(double lat, double lng) {
        return ((long) Math.floor(lat / GRID) << 32) ^ ((long) Math.floor(lng / GRID) & 0xFFFFFFFFL);
    }

    /** 吸附格 key（打包 long 的前半段，不含 segId） */
    private static long skey(double lat, double lng) {
        int cy = (int) Math.floor(lat / SGRID);
        int cx = (int) Math.floor(lng / SGRID);
        return (long) (cy + 10000) * 100000L + (cx + 100000);
    }

    private static long skeyOf(int cy, int cx) {
        return (long) (cy + 10000) * 100000L + (cx + 100000);
    }

    /**
     * 载入二进制路网。
     *
     * 查找顺序：
     *   ① /sdcard/Android/data/<pkg>/files/roads.bin  ← 用户自己放的城市数据（优先）
     *   ② assets/roads.bin                            ← 内置示例（重庆）
     *
     * 为什么不把全国路网打进 APK：全国提取出来 1GB 量级，装都装不下。
     * 所以开源版的做法是「谁用谁给自己城市生成一份」，用 tools/pbf2roads.py，几十秒的事。
     * 另外这样也方便换城市：不用重装 APK，替换文件重启 app 即可。
     */
    boolean load(Context ctx) {
        if (loaded) return true;
        long t0 = System.currentTimeMillis();
        InputStream in = null;
        String src = "内置";
        try {
            // ① 外部优先
            try {
                File ext = new File(ctx.getExternalFilesDir(null), "roads.bin");
                if (ext.isFile() && ext.length() > 4096) {
                    in = new FileInputStream(ext);
                    src = ext.getAbsolutePath();
                }
            } catch (Throwable ignored) { }

            // ② 退回内置
            if (in == null) {
                try { in = ctx.getAssets().open("roads.bin"); }
                catch (Throwable e) { in = null; }
            }
            if (in == null) {
                Log.w(TAG, "没有路网数据：把 roads.bin 放到 "
                        + new File(ctx.getExternalFilesDir(null), "roads.bin").getAbsolutePath());
                return false;
            }
            return loadFrom(in, src, t0);
        } catch (Throwable e) {
            Log.e(TAG, "路网载入失败", e);
            return false;
        }
    }

    /** 从本地文件加载（桌面测试用，手机端也可直接调） */
    boolean load(java.io.File f) {
        if (loaded) return true;
        try {
            return loadFrom(new FileInputStream(f), f.getAbsolutePath(), System.currentTimeMillis());
        } catch (Throwable e) {
            Log.e(TAG, "路网载入失败: " + f, e);
            return false;
        }
    }

    /**
     * 纯解析逻辑：从任意 InputStream 读 EG3N 格式。
     * 抽出来是为了让桌面端能直接跑同一份代码做测试，不用改逻辑。
     */
    boolean loadFrom(InputStream in, String src, long t0) {
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream(1500 * 1024);
            byte[] tmp = new byte[16384];
            int rd;
            while ((rd = in.read(tmp)) > 0) bos.write(tmp, 0, rd);
            in.close();
            ByteBuffer b = ByteBuffer.wrap(bos.toByteArray()).order(ByteOrder.LITTLE_ENDIAN);

            byte[] magic = new byte[4];
            b.get(magic);
            if (magic[0] != 'E' || magic[1] != 'G' || magic[2] != '3' || magic[3] != 'N')
                throw new IllegalStateException("roads.bin 格式不对");

            centerLat = b.getFloat();
            centerLng = b.getFloat();

            int rc = b.getInt();
            int nameCount = b.getInt();
            String[] namePool = new String[nameCount];
            for (int i = 0; i < nameCount; i++) {
                int len = b.getInt();
                byte[] nb = new byte[len];
                b.get(nb);
                namePool[i] = new String(nb, "UTF-8");
            }
            for (int i = 0; i < rc; i++) {
                int typeId = b.get() & 0xFF;
                int nameIdx = b.getInt();
                int pc = b.getInt();
                double[] la = new double[pc], lo = new double[pc];
                for (int k = 0; k < pc; k++) { la[k] = b.getFloat(); lo[k] = b.getFloat(); }
                String nm = (nameIdx >= 0 && nameIdx < nameCount) ? namePool[nameIdx] : null;
                Road r = new Road(typeName(typeId), nm, la, lo);
                roads.add(r);
                int idx = roads.size() - 1;
                HashSet<Long> seen = new HashSet<>();
                for (int k = 0; k < pc; k++) {
                    long gk = gkey(la[k], lo[k]);
                    if (seen.add(gk)) {
                        List<Integer> lst = grid.get(gk);
                        if (lst == null) { lst = new ArrayList<>(); grid.put(gk, lst); }
                        lst.add(idx);
                    }
                }
            }
            readBin(b, signals);
            readBin(b, crossings);
            readBin(b, demoRoute);

            buildGraph();

            loaded = true;
            Log.i(TAG, "路网载入: " + roads.size() + " 条 / " + nNodes + " 节点 / "
                    + (segCount * 2) + " 有向边 / " + (System.currentTimeMillis() - t0) + "ms");
            return true;
        } catch (Throwable e) {
            Log.e(TAG, "路网载入失败", e);
            return false;
        }
    }

    private static void readBin(ByteBuffer b, List<double[]> out) {
        int n = b.getInt();
        for (int i = 0; i < n; i++) out.add(new double[]{b.getFloat(), b.getFloat()});
    }

    private static String typeName(int id) {
        switch (id) {
            case 0: return "motorway";
            case 1: return "trunk";
            case 2: return "primary";
            case 3: return "secondary";
            case 4: return "tertiary";
            case 5: return "residential";
            case 6: return "unclassified";
            case 7: return "living_street";
            case 8: return "service";
            default: return "other";
        }
    }

    // ══════════════════════════ 建图

    private void buildGraph() {
        HashMap<Long, Integer> idx = new HashMap<>(1 << 20);
        double[] la = new double[1 << 20], lo = new double[1 << 20];
        int n = 0;
        int[] su = new int[1 << 20], sv = new int[1 << 20];
        int nSeg = 0;

        for (int ri = 0; ri < roads.size(); ri++) {
            Road r = roads.get(ri);
            int pc = r.size();
            int prevId = -1;
            for (int k = 0; k < pc; k++) {
                long key = ((long) Math.round(r.lat[k] * 1e5) << 32)
                        | (Math.round(r.lng[k] * 1e5) & 0xFFFFFFFFL);
                Integer id = idx.get(key);
                int nid;
                if (id == null) {
                    if (n == la.length) {
                        la = Arrays.copyOf(la, n + (n >> 1));
                        lo = Arrays.copyOf(lo, n + (n >> 1));
                    }
                    nid = n;
                    la[n] = r.lat[k]; lo[n] = r.lng[k];
                    n++;
                    idx.put(key, nid);
                } else nid = id;
                if (prevId >= 0 && prevId != nid) {
                    if (nSeg == su.length) {
                        su = Arrays.copyOf(su, nSeg + (nSeg >> 1));
                        sv = Arrays.copyOf(sv, nSeg + (nSeg >> 1));
                    }
                    su[nSeg] = prevId; sv[nSeg] = nid;
                    nSeg++;
                }
                prevId = nid;
            }
        }

        nNodes = n;
        nLat = Arrays.copyOf(la, n);
        nLng = Arrays.copyOf(lo, n);
        segCount = nSeg;

        adjStart = new int[nNodes + 1];
        for (int i = 0; i < segCount; i++) {
            adjStart[su[i] + 1]++;
            adjStart[sv[i] + 1]++;
        }
        for (int i = 0; i < nNodes; i++) adjStart[i + 1] += adjStart[i];

        int E = adjStart[nNodes];
        adjTo = new int[E];
        adjRev = new int[E];
        adjLen = new float[E];
        adjBrg = new float[E];
        segU = new int[segCount];
        segV = new int[segCount];
        segEdge = new int[segCount];

        int[] cur = Arrays.copyOf(adjStart, nNodes);
        for (int i = 0; i < segCount; i++) {
            int u = su[i], v = sv[i];
            float len = (float) dist(nLat[u], nLng[u], nLat[v], nLng[v]);
            float brg = (float) bearing(nLat[u], nLng[u], nLat[v], nLng[v]);
            int ea = cur[u]++;
            adjTo[ea] = v; adjLen[ea] = len; adjBrg[ea] = brg;
            int eb = cur[v]++;
            adjTo[eb] = u; adjLen[eb] = len;
            adjBrg[eb] = (float) ((brg + 180f) % 360f);
            adjRev[ea] = eb;
            adjRev[eb] = ea;
            segU[i] = u; segV[i] = v; segEdge[i] = ea;
        }

        // ── 路段吸附索引：打包 (格key << 20 | segId) 排序，二分查找
        segIdx = new long[segCount * 2];
        segIdxN = 0;
        for (int i = 0; i < segCount; i++) {
            int u = su[i], v = sv[i];
            long k1 = skey(nLat[u], nLng[u]);
            segIdx[segIdxN++] = (k1 << 21) | (i & 0x1FFFFFL);
            long k2 = skey(nLat[v], nLng[v]);
            if (k2 != k1) segIdx[segIdxN++] = (k2 << 21) | (i & 0x1FFFFFL);
        }
        Arrays.sort(segIdx, 0, segIdxN);

        // 临时结构立刻释放：760 万级数据建图时峰值能到 300MB，不主动放手会直接 OOM
        su = null; sv = null; la = null; lo = null; cur = null;
        idx.clear();
        idx = null;
        System.gc();

        gScore = new double[E];
        gStamp = new int[E];
        closed = new int[E];
        prevEdge = new int[E];
        fScore = new double[E];
        heap = new int[E * 3 + 8];
    }

    // ══════════════════════════ 距离 / 方位

    /** 两点球面距离（米），小范围用平面近似足够 */
    static double dist(double lat1, double lng1, double lat2, double lng2) {
        double dy = (lat2 - lat1) * 111320.0;
        double dx = (lng2 - lng1) * 111320.0 * Math.cos(Math.toRadians((lat1 + lat2) / 2));
        return Math.hypot(dx, dy);
    }

    /** 方位角（度，正北=0，顺时针） */
    static double bearing(double lat1, double lng1, double lat2, double lng2) {
        double dy = (lat2 - lat1) * 111320.0;
        double dx = (lng2 - lng1) * 111320.0 * Math.cos(Math.toRadians((lat1 + lat2) / 2));
        return (Math.toDegrees(Math.atan2(dx, dy)) + 360) % 360;
    }

    static double bearing(double[] a, double[] b) {
        return bearing(a[0], a[1], b[0], b[1]);
    }

    /** 两个方位角的夹角（0~180） */
    private static double angDiff(double a, double b) {
        return Math.abs(((a - b + 540) % 360) - 180);
    }

    /** 点到线段距离（米） */
    private static double segDistM(double lat, double lng, double lat1, double lng1, double lat2, double lng2) {
        double c = Math.cos(Math.toRadians(lat));
        double ax = (lng1 - lng) * 111320.0 * c, ay = (lat1 - lat) * 111320.0;
        double bx = (lng2 - lng) * 111320.0 * c, by = (lat2 - lat) * 111320.0;
        double dx = bx - ax, dy = by - ay;
        double l2 = dx * dx + dy * dy;
        double t = l2 == 0 ? 0 : -(ax * dx + ay * dy) / l2;
        if (t < 0) t = 0; else if (t > 1) t = 1;
        double ex = ax + t * dx, ey = ay + t * dy;
        return Math.hypot(ex, ey);
    }

    /** 参数 t：点在线段上的投影位置（0=起点，1=终点） */
    private static double segParam(double lat, double lng, double lat1, double lng1, double lat2, double lng2) {
        double c = Math.cos(Math.toRadians(lat));
        double ax = (lng1 - lng) * 111320.0 * c, ay = (lat1 - lat) * 111320.0;
        double bx = (lng2 - lng) * 111320.0 * c, by = (lat2 - lat) * 111320.0;
        double dx = bx - ax, dy = by - ay;
        double l2 = dx * dx + dy * dy;
        double t = l2 == 0 ? 0 : -(ax * dx + ay * dy) / l2;
        if (t < 0) t = 0; else if (t > 1) t = 1;
        return t;
    }

    // ══════════════════════════ 吸附

    /**
     * 找离 (lat,lng) 最近的路段。
     * @param out out[0]=路段下标，out[1]=参数 t，out[2]=吸附点纬度，out[3]=吸附点经度
     * @return false 表示 150m 内没有路段
     */
    private boolean snapSeg(double lat, double lng, double[] out) {
        int cy = (int) Math.floor(lat / SGRID), cx = (int) Math.floor(lng / SGRID);
        double best = 1e18;
        int bestSeg = -1;
        double bestT = 0;
        // 由近及远扩半径（1 格 ≈165m，最多 2 格）
        for (int span = 1; span <= 2; span++) {
            for (int dy = -span; dy <= span; dy++) {
                for (int dx = -span; dx <= span; dx++) {
                    if (span > 1 && Math.abs(dx) != span && Math.abs(dy) != span) continue;
                    long base = skeyOf(cy + dy, cx + dx) << 21;
                    int lo = lowerBound(segIdx, segIdxN, base);
                    int hi = lowerBound(segIdx, segIdxN, base + (1L << 21));
                    for (int i = lo; i < hi; i++) {
                        int si = (int) (segIdx[i] & 0x1FFFFFL);
                        if (si >= segCount) continue;
                        int u = segU[si], v = segV[si];
                        double d = segDistM(lat, lng, nLat[u], nLng[u], nLat[v], nLng[v]);
                        if (d < best) {
                            best = d;
                            bestSeg = si;
                            bestT = segParam(lat, lng, nLat[u], nLng[u], nLat[v], nLng[v]);
                        }
                    }
                }
            }
            if (bestSeg >= 0 && best < 40) break;      // 够近了，不再扩大
        }
        if (bestSeg < 0 || best > 150) return false;
        int u = segU[bestSeg], v = segV[bestSeg];
        out[0] = bestSeg;
        out[1] = bestT;
        out[2] = nLat[u] + (nLat[v] - nLat[u]) * bestT;
        out[3] = nLng[u] + (nLng[v] - nLng[u]) * bestT;
        return true;
    }

    private static int lowerBound(long[] a, int n, long key) {
        int lo = 0, hi = n;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (a[mid] < key) lo = mid + 1; else hi = mid;
        }
        return lo;
    }

    /** 找离给定坐标最近的图节点 */
    int nearest(double lat, double lng) {
        int best = -1;
        double bd = 1e18;
        for (int i = 0; i < nNodes; i++) {
            double d = dist(lat, lng, nLat[i], nLng[i]);
            if (d < bd) { bd = d; best = i; }
        }
        return best;
    }

    // ══════════════════════════ 算路

    List<double[]> route(double fromLat, double fromLng, double toLat, double toLng) {
        return route(fromLat, fromLng, toLat, toLng, -1, -1, -1);
    }

    List<double[]> route(double fromLat, double fromLng, double toLat, double toLng, double headingDeg) {
        return route(fromLat, fromLng, toLat, toLng, headingDeg, -1, -1);
    }

    List<double[]> route(double fromLat, double fromLng, double toLat, double toLng,
                         double headingDeg, boolean uturnAssist) {
        return route(fromLat, fromLng, toLat, toLng, headingDeg, uturnAssist ? 3 : -1, -1);
    }

    /**
     * A* 算路（有向边状态）。
     *
     * @param headingDeg 车头朝向。>=0 时锁定起点的出发方向 —— 车不能原地掉头，
     *                   必须先沿车头方向开，掉头只能发生在路口。这是绿线与导航一致的关键。
     * @param amapTurn    高德下一步动作（0 直行 / 1 左 / 2 右 / 3 掉头），-1 表示不约束
     * @param amapTurnDist 到该动作的距离（米）
     * @return 点串（lat,lng），失败返回空 List
     */
    List<double[]> route(double fromLat, double fromLng, double toLat, double toLng,
                         double headingDeg, int amapTurn, double amapTurnDist) {
        return route(fromLat, fromLng, toLat, toLng, headingDeg, amapTurn, amapTurnDist, -1, -1);
    }

    List<double[]> route(double fromLat, double fromLng, double toLat, double toLng,
                         double headingDeg, int t1, double d1, int t2, double d2) {
        return route(fromLat, fromLng, toLat, toLng, headingDeg,
                t1 < 0 ? null : new int[]{t1, t2},
                t1 < 0 ? null : new double[]{d1, d2});
    }

    /**
     * @param turns 高德引导序列（相对当前位置的距离，按顺序）
     * @param dists 每个动作对应的距离（米），与 turns 等长
     */
    List<double[]> route(double fromLat, double fromLng, double toLat, double toLng,
                         double headingDeg, int[] turns, double[] dists) {
        gTurns = (turns != null && dists != null && turns.length > 0
                && turns.length == dists.length) ? turns : null;
        gDists = gTurns != null ? dists : null;
        // 高德说要掉头 → 放宽中间掉头罚分，让绿线就近折返而不是绕几公里找掉头口
        boolean anyUturn = false;
        if (gTurns != null) for (int t : gTurns) if (t == 3) anyUturn = true;
        uturnMid = anyUturn ? 35.0 : PENALTY_UTURN_MIDROAD;
        List<double[]> out = new ArrayList<>();
        if (!loaded || nNodes == 0) return out;

        double[] sf = new double[4], st = new double[4];
        if (!snapSeg(fromLat, fromLng, sf) || !snapSeg(toLat, toLng, st)) {
            // 离路网太远 → 退回最近节点，保证总有结果
            int s = nearest(fromLat, fromLng), g = nearest(toLat, toLng);
            if (s < 0 || g < 0) return out;
            goalNode = g;
            int e = adjStart[s] < adjStart[s + 1] ? adjStart[s] : -1;
            if (e < 0) return out;
            return routeFromEdge(e, fromLat, fromLng, toLat, toLng);
        }

        int sSeg = (int) sf[0];
        double sT = sf[1];
        int tSeg = (int) st[0];
        double tT = st[1];

        int gu = segU[tSeg], gv = segV[tSeg];
        goalNode = tT < 0.5 ? gu : gv;
        goalLat = st[2]; goalLng = st[3];

        int ea = segEdge[sSeg];        // u → v
        int eb = adjRev[ea];           // v → u
        double dToV = (1.0 - sT) * adjLen[ea];    // 吸附点 → v
        double dToU = sT * adjLen[ea];            // 吸附点 → u

        // ── 高德引导锚定（支持两步）
        // 高德 10001 一次给两步：SEG_REMAIN_DIS/ICON 是第一步，
        // NEXT_SEG_REMAIN_DIS/NEXT_NEXT_TURN_ICON 是第二步（累计距离 = 两者相加）。
        // 这里先按导航顺序走到每个动作点附近的路口、在路口做对的转向，之后才交给 A* 补到终点。
        //
        // 关键细节：本地路网节点间距能到 400m（OSM 只保留形状点），
        // 所以不能"走到 143m 就停"（会冲过 132m 那个真路口），必须扫「离目标最近的路口」。
        ArrayList<Integer> straight = new ArrayList<>();
        int anchorEdge = -1;
        int anchorStepsUsed = 0;
        double anchorCost = 0;
        dbgAnchor = "skip";
        lastAnchorSteps = 0;
        if (gTurns != null && gDists[0] >= 0 && gDists[0] < 2200) {
            double refBrg = (headingDeg >= 0 && headingDeg < 360)
                    ? headingDeg : bearing(fromLat, fromLng, toLat, toLng);
            int fwd = angDiff(adjBrg[ea], refBrg) <= angDiff(adjBrg[eb], refBrg) ? ea : eb;
            int cur = fwd;
            double acc = (fwd == ea) ? dToV : dToU;
            straight.add(adjTo[cur]);

            StringBuilder dbg = new StringBuilder("ref=" + Math.round(refBrg));
            int nSteps = gTurns.length;
            for (int step = 0; step < nSteps; step++) {
                int stepTurn = gTurns[step];
                double stepDist = gDists[step];
                if (stepTurn < 0 || stepDist < 0 || stepDist > 2600) break;
                int segStart = straight.size();
                int bestV = -1, bestCur = -1, bestSize = 0;
                double bestAcc = 0, bestDiff = 1e9;
                int scan = cur;
                double scanAcc = acc;
                int guard = 0;
                while (guard++ < 900) {
                    int v = adjTo[scan];
                    int deg = adjStart[v + 1] - adjStart[v];
                    if (deg >= 3) {
                        double diff = Math.abs(scanAcc - stepDist);
                        if (diff < bestDiff) {
                            bestDiff = diff; bestV = v; bestCur = scan;
                            bestAcc = scanAcc; bestSize = straight.size();
                        }
                    }
                    if (scanAcc >= stepDist + 90) break;
                    int next = -1;
                    if (deg <= 2) {
                        for (int i = adjStart[v], e2 = adjStart[v + 1]; i < e2; i++) {
                            if (i != adjRev[scan]) { next = i; break; }
                        }
                    } else {
                        double bestAng = 999;
                        for (int i = adjStart[v], e2 = adjStart[v + 1]; i < e2; i++) {
                            if (i == adjRev[scan]) continue;
                            double d = Math.abs(angDiffSigned(adjBrg[i], adjBrg[scan]));
                            if (d < bestAng) { bestAng = d; next = i; }
                        }
                        if (bestAng > 55) next = -1;
                    }
                    if (next < 0) break;
                    scanAcc += adjLen[next];
                    scan = next;
                    straight.add(adjTo[scan]);
                }

                if (bestV < 0 || bestDiff > 220) {
                    while (straight.size() > segStart) straight.remove(straight.size() - 1);
                    dbg.append(" 第").append(step + 1).append("步 ✗无路口");
                    break;
                }
                while (straight.size() > bestSize) straight.remove(straight.size() - 1);

                int turnEdge = -1;
                if (stepTurn == 3) {
                    turnEdge = adjRev[bestCur];                  // 掉头 = 沿来路折返
                } else {
                    double bestScore = 1e9;
                    for (int i = adjStart[bestV], e2 = adjStart[bestV + 1]; i < e2; i++) {
                        if (i == adjRev[bestCur]) continue;
                        double d = angDiffSigned(adjBrg[i], adjBrg[bestCur]);
                        int dir = Math.abs(d) < 25 ? 0 : (Math.abs(d) > 145 ? 3 : (d > 0 ? 2 : 1));
                        if (dir != stepTurn) continue;
                        double score = Math.abs(Math.abs(d) - 90);
                        if (score < bestScore) { bestScore = score; turnEdge = i; }
                    }
                }
                dbg.append(" 第").append(step + 1).append("步 ").append(turnNameOf(stepTurn))
                        .append("@").append(Math.round(stepDist)).append("m→路口")
                        .append(Math.round(bestAcc)).append("m(差").append(Math.round(bestDiff)).append(")");
                if (turnEdge < 0) {
                    // 这一步失败：保留上一步的锚定结果
                    dbg.append("✗无该方向出口");
                    break;
                }
                anchorEdge = turnEdge;
                anchorStepsUsed = step + 1;
                anchorCost = bestAcc + adjLen[turnEdge];
                straight.add(adjTo[turnEdge]);
                cur = turnEdge;
                acc = anchorCost;
                dbg.append("✓");
            }
            dbgAnchor = dbg.toString();
        }
        if (anchorEdge >= 0) lastAnchorSteps = anchorStepsUsed;

        // 把锚定路段落成坐标。绘制绿线时直接用这个，不再用 A* 的结果：
        // A* 会为了到终点在锚定之后自己选路，那段全是猜的。
        anchorPath.clear();
        if (anchorEdge >= 0 && !straight.isEmpty()) {
            anchorPath.add(new double[]{fromLat, fromLng});
            anchorPath.add(new double[]{sf[2], sf[3]});
            for (int i = 0; i < straight.size(); i++) {
                int id = straight.get(i);
                anchorPath.add(new double[]{nLat[id], nLng[id]});
            }
        }

        resetSearch();

        // 起始边：锚定优先；其次按车头锁方向；都不行就两个方向都放开
        boolean useAnchor = anchorEdge >= 0;
        if (useAnchor) {
            push(anchorEdge, anchorCost, -1);
        } else if (headingDeg >= 0 && headingDeg < 360) {
            double dA = angDiff(adjBrg[ea], headingDeg);
            double dB = angDiff(adjBrg[eb], headingDeg);
            if (dA <= dB) push(ea, dToV, -1);
            else push(eb, dToU, -1);
        } else {
            push(ea, dToV, -1);
            push(eb, dToU, -1);
        }

        int found = astar();
        if (found < 0) {
            // 锚定/锁方向导致无解（断头路 / 数据缺口）→ 完全放开再算一次
            resetSearch();
            push(ea, dToV, -1);
            push(eb, dToU, -1);
            found = astar();
            if (found >= 0) useAnchor = false;      // 没走锚定就别拼直行段
        }
        if (found < 0) return out;

        ArrayList<Integer> path = new ArrayList<>();
        int e = found;
        while (e >= 0) {
            path.add(adjTo[e]);
            e = prevEdge[e];
        }
        Collections.reverse(path);

        out.add(new double[]{sf[2], sf[3]});
        if (useAnchor) {
            for (int i = 0; i < straight.size(); i++) {
                int id = straight.get(i);
                out.add(new double[]{nLat[id], nLng[id]});
            }
        }
        for (int i = 0; i < path.size(); i++) {
            int v = path.get(i);
            out.add(new double[]{nLat[v], nLng[v]});
        }
        out.add(new double[]{st[2], st[3]});
        return simple(out);
    }

    /** 兜底：直接从某条边出发（吸附失败时用） */
    private List<double[]> routeFromEdge(int e, double fromLat, double fromLng, double toLat, double toLng) {
        List<double[]> out = new ArrayList<>();
        goalLat = toLat; goalLng = toLng;
        resetSearch();
        push(e, 0, -1);
        int found = astar();
        if (found < 0) return out;
        ArrayList<Integer> path = new ArrayList<>();
        int cur = found;
        while (cur >= 0) {
            path.add(adjTo[cur]);
            cur = prevEdge[cur];
        }
        Collections.reverse(path);
        out.add(new double[]{fromLat, fromLng});
        for (int i = 0; i < path.size(); i++) out.add(new double[]{nLat[path.get(i)], nLng[path.get(i)]});
        out.add(new double[]{toLat, toLng});
        return simple(out);
    }

    private double goalLat, goalLng;

    private void resetSearch() {
        heapN = 0;
        gen++;
        if (gen == Integer.MAX_VALUE) {          // 防御性回绕
            Arrays.fill(gStamp, 0);
            Arrays.fill(closed, 0);
            gen = 1;
        }
    }

    private double h(int e) {
        int v = adjTo[e];
        return dist(nLat[v], nLng[v], goalLat, goalLng);
    }

    private void push(int e, double gv, int from) {
        if (gStamp[e] == gen && gv >= gScore[e]) return;
        gStamp[e] = gen;
        gScore[e] = gv;
        prevEdge[e] = from;
        fScore[e] = gv + h(e);
        if (heapN >= heap.length) return;
        heap[heapN] = e;
        siftUp(heapN++);
    }

    private void siftUp(int i) {
        int e = heap[i];
        double f = fScore[e];
        while (i > 0) {
            int p = (i - 1) >> 1;
            if (fScore[heap[p]] <= f) break;
            heap[i] = heap[p];
            i = p;
        }
        heap[i] = e;
    }

    private int pop() {
        int top = heap[0];
        int last = heap[--heapN];
        if (heapN > 0) {
            int i = 0;
            double f = fScore[last];
            while (true) {
                int c = (i << 1) + 1;
                if (c >= heapN) break;
                if (c + 1 < heapN && fScore[heap[c + 1]] < fScore[heap[c]]) c++;
                if (fScore[heap[c]] >= f) break;
                heap[i] = heap[c];
                i = c;
            }
            heap[i] = last;
        }
        return top;
    }

    private int astar() {
        while (heapN > 0) {
            int e = pop();
            if (closed[e] == gen) continue;
            closed[e] = gen;
            if (adjTo[e] == goalNode) return e;
            double ge = gScore[e];
            int v = adjTo[e];
            int from = adjStart[v], to = adjStart[v + 1];
            for (int i = from; i < to; i++) {
                if (closed[i] == gen) continue;
                double seg = adjLen[i];
                double ng = ge + seg + turnCost(e, i, v, ge + seg);
                push(i, ng, e);
            }
        }
        return -1;
    }

    private static String turnNameOf(int t) {
        return t == 1 ? "左" : t == 2 ? "右" : t == 3 ? "掉头" : t == 0 ? "直行" : "?";
    }

    /** 带符号的方位角差（-180..180，正=右转，负=左转） */
    private static double angDiffSigned(double a, double b) {
        return ((a - b + 540) % 360) - 180;
    }

    /**
     * 转向代价。除了「掉头贵、直行免费」，还叠加高德引导约束：
     * 在高德说要做动作的那个距离附近，做对方向就大减价、做反方向就大加价。
     */
    private double turnCost(int from, int to, int atNode, double distSoFar) {
        boolean uturn = (to == adjRev[from]);
        double base;
        int dir;
        if (uturn) {
            int deg = adjStart[atNode + 1] - adjStart[atNode];
            base = deg >= 3 ? PENALTY_UTURN_JUNCTION : uturnMid;
            // 高德没让掉头 → 直接封杀掉头。这是「让直行左转、投影却掉头」最常见的原因
            if (gTurns != null && gTurns[0] != 3) base = 600.0;
            dir = 3;
        } else {
            double d = angDiffSigned(adjBrg[to], adjBrg[from]);
            if (Math.abs(d) < 25) return 0;          // 直行不算转向
            dir = d > 0 ? 2 : 1;                     // 正=右转，负=左转
            double ad = Math.abs(d);
            // 转向代价按角度算。旧版 3.0+0.13ad 太便宜：40° 转弯只罚 8 米，
            // A* 宁可在一个路口连拐两下抄近路，绿线就在路口"打结"
            // （实测日志：左转@32m → 左转@67m → 右转@344m → 右转@362m）。
            // 提到 8.0+0.25ad：90° 约 30 米，逼它尽量走直路。
            base = ad > 145 ? PENALTY_SHARP : (8.0 + ad * 0.25);
        }

        if (gTurns != null) {
            // 找离当前里程最近的那个引导点
            int bestI = -1;
            double bestDelta = 1e9;
            for (int i = 0; i < gTurns.length; i++) {
                double d0 = Math.abs(distSoFar - gDists[i]);
                if (d0 < bestDelta) { bestDelta = d0; bestI = i; }
            }
            if (bestI >= 0 && bestDelta < 130) {
                if (dir == gTurns[bestI]) base *= 0.35;
                else base *= 3.0;
            }
        }
        return base;
    }

    /**
     * 去重 + 去掉共线的冗余点。
     *
     * 必须先去掉重复点：锚定段结尾和 A* 段开头接在同一个节点上，
     * 重复点算方位角会得到 0°，被误判成「急转」，日志上就会出现假的
     * 「左转@397m → 右转@397m」，看着像绿线在路口打结。
     */
    private static List<double[]> simple(List<double[]> pts) {
        if (pts == null || pts.size() < 2) return pts;
        List<double[]> uniq = new ArrayList<>(pts.size());
        uniq.add(pts.get(0));
        for (int i = 1; i < pts.size(); i++) {
            double[] p = pts.get(i);
            double[] last = uniq.get(uniq.size() - 1);
            if (dist(last[0], last[1], p[0], p[1]) < 0.6) continue;
            uniq.add(p);
        }
        if (uniq.size() < 3) return uniq;
        List<double[]> out = new ArrayList<>();
        out.add(uniq.get(0));
        for (int i = 1; i < uniq.size() - 1; i++) {
            double[] a = out.get(out.size() - 1), b = uniq.get(i), c = uniq.get(i + 1);
            double d = angDiff(bearing(b, c), bearing(a, b));
            if (d > 3.0) out.add(b);          // 转角 >3° 才保留
        }
        out.add(uniq.get(uniq.size() - 1));
        return out;
    }

    /** 按固定间距插值加密（A* 出来的点 100~200m 一个，画线会顿挫） */
    static List<double[]> densify(List<double[]> pts, double stepM) {
        if (pts == null || pts.size() < 2) return pts;
        List<double[]> out = new ArrayList<>(pts.size() * 4);
        out.add(pts.get(0));
        for (int i = 1; i < pts.size(); i++) {
            double[] a = pts.get(i - 1), b = pts.get(i);
            double d = dist(a[0], a[1], b[0], b[1]);
            int n = (int) Math.ceil(d / stepM);
            if (n < 1) n = 1;
            for (int k = 1; k <= n; k++) {
                double t = (double) k / n;
                out.add(new double[]{a[0] + (b[0] - a[0]) * t, a[1] + (b[1] - a[1]) * t});
            }
        }
        return out;
    }

    /** 取车周边一定范围内的道路（画白路网用）—— 网格索引 + 线段距离过滤 */
    /** 已载入的道路条数（诊断用） */
    int roadCount() { return roads == null ? -1 : roads.size(); }

    // ── 路名索引 ────────────────────────────────────────────────
    private java.util.Map<String, java.util.List<Road>> nameIndex;

    private void ensureNameIndex() {
        if (nameIndex != null) return;
        nameIndex = new java.util.HashMap<>(4096);
        for (Road r : roads) {
            if (r.name == null || r.name.isEmpty()) continue;
            java.util.List<Road> l = nameIndex.get(r.name);
            if (l == null) { l = new java.util.ArrayList<>(2); nameIndex.put(r.name, l); }
            l.add(r);
        }
        Log.i(TAG, "路名索引: " + nameIndex.size() + " 个名字");
    }

    /**
     * 按路名找「离车最近的那条同名道路上的点」。
     *
     * 为什么这条路靠谱：高德广播里直接给出 NEXT_ROAD_NAME（比如"嘉瑞大道"），
     * 而 OSM 里也有"嘉瑞大道"。两边说的是同一条真实道路，
     * 所以「车 → 这条路的最近点」这一小段，就是高德要走的路线。
     * 这不是猜，是拿高德给的路名去查真实路网。
     *
     * @return {lat,lng} 或 null（没这个名字 / 太远）
     */
    double[] nearestPointOnNamed(String name, double lat, double lng, double maxMeters) {
        if (name == null) return null;
        String key = name.trim();
        if (key.isEmpty() || key.equals("无名道路") || key.equals("无名路")) return null;
        ensureNameIndex();

        java.util.List<Road> list = nameIndex.get(key);
        if (list == null) {
            // 放宽一点：可能高德叫"嘉瑞大道"，OSM 叫"嘉瑞大道辅路"
            for (java.util.Map.Entry<String, java.util.List<Road>> e : nameIndex.entrySet()) {
                if (e.getKey().contains(key) || key.contains(e.getKey())) {
                    list = e.getValue();
                    break;
                }
            }
        }
        if (list == null) return null;

        double best = 1e18;
        double[] out = null;
        for (Road r : list) {
            for (int i = 0; i < r.size(); i++) {
                double d = dist(lat, lng, r.lat[i], r.lng[i]);
                if (d < best) { best = d; out = new double[]{r.lat[i], r.lng[i]}; }
            }
        }
        if (out == null || best > maxMeters) return null;
        return out;
    }

    List<Road> nearRoads(double lat, double lng, double radiusM) {
        List<Road> out = new ArrayList<>();
        int span = (int) Math.ceil(radiusM / (GRID * 111320.0));
        if (span < 1) span = 1;
        int cy = (int) Math.floor(lat / GRID), cx = (int) Math.floor(lng / GRID);
        HashSet<Integer> ids = new HashSet<>();
        for (int dy = -span; dy <= span; dy++) {
            for (int dx = -span; dx <= span; dx++) {
                long k = ((long) (cy + dy) << 32) ^ ((long) (cx + dx) & 0xFFFFFFFFL);
                List<Integer> l = grid.get(k);
                if (l != null) ids.addAll(l);
            }
        }
        double c = Math.cos(Math.toRadians(lat));
        double r2 = radiusM * radiusM;
        for (int i : ids) {
            Road r = roads.get(i);
            if (segNear(lat, lng, c, r, r2)) out.add(r);
        }
        return out;
    }

    private static boolean segNear(double lat, double lng, double cosLat, Road r, double r2) {
        int n = r.size();
        if (n == 1) {
            double ax = (r.lng[0] - lng) * 111320.0 * cosLat;
            double ay = (r.lat[0] - lat) * 111320.0;
            return ax * ax + ay * ay <= r2;
        }
        for (int i = 0; i < n - 1; i++) {
            double ax = (r.lng[i] - lng) * 111320.0 * cosLat;
            double ay = (r.lat[i] - lat) * 111320.0;
            double bx = (r.lng[i + 1] - lng) * 111320.0 * cosLat;
            double by = (r.lat[i + 1] - lat) * 111320.0;
            double dx = bx - ax, dy = by - ay;
            double l2 = dx * dx + dy * dy;
            double t = l2 == 0 ? 0 : -(ax * dx + ay * dy) / l2;
            if (t < 0) t = 0; else if (t > 1) t = 1;
            double ex = ax + t * dx, ey = ay + t * dy;
            if (ex * ex + ey * ey <= r2) return true;
        }
        return false;
    }
}
