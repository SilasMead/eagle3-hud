package com.fox.eagle3;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Matrix;
import android.graphics.PathMeasure;
import android.view.View;

/**
 * 大号转向提示（独立悬浮窗，摆在地图窗口之外，不压路线）。
 *
 * 形态照原厂 AR HUD：**只有箭帽**（一个宽扁的三角头，中间带脊），没有长尾巴，
 * 一次出现**三个**，沿转向轨迹依次飞过去。
 *
 * 轨迹（车在下方，屏幕上方＝前进方向）：
 *   直行  竖直向上
 *   左转  先往上，再向左弯出去
 *   右转  先往上，再向右弯出去
 *   掉头  先往上，再从左侧绕回来向下 —— 倒 U（∩）形
 *
 * 三个箭帽沿同一条轨迹循环飞，头尾淡入淡出。
 */
public class TurnArrowView extends View {

    private static final int W_PX = 1000;
    private static final int H_PX = 196;

    private static final float BASE_PERIOD_MS = 1800f;  // 速度倍率 1.0 时一趟飞完的时间
    private static final int HEADS = 3;               // 三个箭帽
    private static final float HEAD_SIZE = 22f;       // 箭帽尺寸基准（约原来的 1.9 倍）

    /** 箭帽大小倍率（控制台「箭帽大小」滑块，1.0 = 原始） */
    public static float SIZE_SCALE = 1.25f;
    /** 斜面强度（控制台「箭头斜面」滑块，0=平贴屏幕，0.40=很伏） */
    public static float SLOPE = 0.12f;
    /**
     * 出现距离：**离下一个转弯还有多远时才开始飞**（控制台「箭头出现距离」滑块）。
     * 200 = 剩余 200 米内才出现；0 = 不限制（老行为：只要在导航就一直飞）。
     */
    public static int SHOW_M = 200;
    /**
     * 飞行速度倍率（控制台「箭头速度」滑块）。1.0 = 原始速度，0.5 = 慢一倍，
     * 2.0 = 快一倍。周期 = BASE_PERIOD_MS / SPEED。
     */
    public static float SPEED = 0.5f;
    /**
     * 左前/右前那条斜线的倾角（相对竖直方向，度）。控制台「斜行角度」滑块可调。
     * 面板只有 196 高，30° 时轨迹本身就短；想拉长就往大调（角度越大越平、越长）。
     */
    public static float SLIGHT_DEG = 30f;

    private int icon = 0;              // 0 隐藏；1 左；2 右；3 掉头；其它＝直行
    /** 高德原始 ICON：4=左前 / 5=右前。这两种要画成 Y 形斜臂，不是直角弯 */
    private int rawIcon = 0;
    private int distM = 0;
    private long changeMs = 0;
    private int lastIcon = -1;
    private int lastRaw = -1;

    private final Paint pFill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pGlow = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pText = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path track = new Path();
    private final Path head = new Path();
    private final PathMeasure measure = new PathMeasure();
    /** 把箭帽"按到路面上"的透视矩阵：底边不动，越往上越收窄 */
    private final Matrix persp = new Matrix();
    private final float[] srcRect = new float[8];
    private final float[] dstQuad = new float[8];
    private float pathLen = 1f;
    private final float[] pos = new float[2];
    private final float[] tan = new float[2];

    private static final int C_MAIN = 0xFFEAF6FF;
    private static final int C_EDGE = 0xFFC3D8E8;
    private static final int C_GLOW = 0xFF22E0FF;
    private static final int C_TEXT = 0xFFDCEBF7;

    public TurnArrowView(Context c) {
        super(c);
        setLayerType(LAYER_TYPE_NONE, null);
        pFill.setStyle(Paint.Style.FILL);
        pGlow.setStyle(Paint.Style.FILL);
        pText.setTextAlign(Paint.Align.CENTER);
    }

    public void setTurn(int newIcon, int distM, boolean navActive) {
        setTurn(newIcon, distM, navActive, 0);
    }

    /**
     * @param rawAmap 高德原始 ICON：4=左前、5=右前 → 画 Y 形斜臂；
     *                其余按映射后的 icon 画（左/右/掉头/直行）。
     */
    public void setTurn(int newIcon, int distM, boolean navActive, int rawAmap) {
        int ic = navActive ? newIcon : 0;
        // 还没进入「出现距离」→ 收起。distM<=0 表示这一帧没拿到距离，按显示处理（宁可多显示）
        if (ic != 0 && SHOW_M > 0 && distM > SHOW_M) ic = 0;
        int raw = ic == 0 ? 0 : rawAmap;

        boolean changed = ic != lastIcon || raw != lastRaw;
        this.icon = ic;                     // 必须先赋值，buildTrack() 依赖它
        this.rawIcon = raw;
        this.distM = distM;
        if (changed) {
            lastIcon = ic;
            lastRaw = raw;
            changeMs = System.currentTimeMillis();
            buildTrack();
            // 留一条日志，方便判断「为什么没出现」：是没进 200m，还是压根没引导
            HudService.flog(getContext(), ic == 0
                    ? "转向箭头收起（剩余 " + distM + "m，出现阈值 " + SHOW_M + "m）"
                    : "转向箭头出现 icon=" + ic + " raw=" + raw + (raw == 4 ? "（左前·斜线）"
                      : raw == 5 ? "（右前·斜线）" : "") + " 剩余 " + distM + "m（阈值 " + SHOW_M
                      + "m，速度 " + Math.round(SPEED * 100) + "%）");
        }
        if (ic != 0) postInvalidateOnAnimation();
        else if (changed) invalidate();      // 收起来时也要刷一帧，否则残影留在副屏上
    }

    @Override protected void onMeasure(int wSpec, int hSpec) {
        setMeasuredDimension(W_PX, H_PX);
    }

    /** 按当前转向类型生成轨迹 */
    private void buildTrack() {
        float cx = W_PX / 2f, cy = H_PX / 2f - 4f;
        track.reset();
        // 纵向只用下半程，横向几乎铺满整块 → 轨迹被拉长到原来的 3 倍左右
        // 竖直段尽量吃满面板高度：从最底下一直冲到接近顶部才转弯，
        // "先往前冲、再拐"的感觉才明显（之前只走一半就拐了，看着很局促）
        float topTurn = cy - 68;               // 转弯发生的水平线（≈ y=26）
        // ★ 左前 / 右前（ICON=4/5）：**一条纯斜线，偏离竖直 30°**（用户 2026-11-28 指定）。
        //   不要"先竖着上去再拐"的直角感：斜线整条就是斜的，没有竖直段。
        if (rawIcon == 4 || rawIcon == 5) {
            float dy = 100f + 80f;                      // 纵向跨度（吃满面板高度）
            float dx = (float) (dy * Math.tan(Math.toRadians(
                    Math.max(8f, Math.min(75f, SLIGHT_DEG)))));
            float sx = (rawIcon == 4) ? cx + 20 : cx - 20;            // 起点略偏离中心
            float ex = (rawIcon == 4) ? sx - dx : sx + dx;            // 左前向左，右前向右
            track.moveTo(sx, cy + 100);
            track.lineTo(ex, cy - 80);
        } else if (icon == 1) {                 // 左转：先往上，再向左长长地弯出去
            track.moveTo(cx + 10, cy + 98);
            track.lineTo(cx + 10, cy - 26);
            track.quadTo(cx + 10, topTurn, cx - 430, topTurn);
        } else if (icon == 2) {                // 右转：先往上，再向右长长地弯出去
            track.moveTo(cx - 10, cy + 98);
            track.lineTo(cx - 10, cy - 26);
            track.quadTo(cx - 10, topTurn, cx + 430, topTurn);
        } else if (icon == 3) {                // 掉头：上 → 横跨到左侧 → 回来向下（∩）
            // 掉头弧不能拉太宽，否则三条箭帽全趴在横线上，看不出"掉头"
            track.moveTo(cx + 92, cy + 98);
            track.lineTo(cx + 92, cy - 40);
            track.quadTo(cx + 92, cy - 68, cx - 92, cy - 68);
            track.lineTo(cx - 92, cy + 62);
        } else {                               // 直行：竖直向上
            track.moveTo(cx, cy + 98);
            track.lineTo(cx, cy - 68);
        }
        measure.setPath(track, false);
        pathLen = Math.max(1f, measure.getLength());
    }

    @Override protected void onDraw(Canvas cv) {
        if (icon == 0) return;                  // 不导航就什么都不画（窗口本身透明）

        long now = System.currentTimeMillis();
        float fly = Math.min(1f, (now - changeMs) / 420f);
        float ease = 1f - (float) Math.pow(1f - fly, 3);
        // 速度倍率来自控制台：周期越短飞得越快
        float period = Math.max(200f, BASE_PERIOD_MS / Math.max(0.2f, SPEED));
        long cyc = (long) period;
        float base = ((now - changeMs) % cyc) / period;

        // ── 透视：和路线图一样"斜铺在路面上"。
        //   底边（车头脚下）保持原宽，顶端左右各内收 → 梯形的透视收窄；
        //   箭帽本身也跟着被压扁、拉斜，看起来就像贴在路面上而不是贴在挡风玻璃上。
        float slope = Math.max(0f, Math.min(0.45f, SLOPE));
        float inset = W_PX * slope;                 // 顶端左右各收 slope*宽度
        float bottom = H_PX - 4f;                   // 下沿几乎到底（不再给文字留位置）
        float v = Math.max(0.45f, 1f - slope * 1.2f);   // 纵向压缩：斜面越强压得越扁
        float bandBot = bottom;
        float bandTop = bottom - bottom * v;        // 底边锚定，只往上收
        srcRect[0] = 0;      srcRect[1] = 0;
        srcRect[2] = W_PX;   srcRect[3] = 0;
        srcRect[4] = 0;      srcRect[5] = H_PX;
        srcRect[6] = W_PX;   srcRect[7] = H_PX;
        dstQuad[0] = inset;        dstQuad[1] = bandTop;
        dstQuad[2] = W_PX - inset; dstQuad[3] = bandTop;
        dstQuad[4] = 0;            dstQuad[5] = bandBot;
        dstQuad[6] = W_PX;         dstQuad[7] = bandBot;
        persp.setPolyToPoly(srcRect, 0, dstQuad, 0, 4);

        cv.save();
        cv.concat(persp);

        for (int k = 0; k < HEADS; k++) {
            float t = base + k / (float) HEADS;
            t = t - (float) Math.floor(t);

            float d = t * pathLen;
            if (!measure.getPosTan(d, pos, tan)) continue;

            // 朝向：屏幕里"朝上"是 0°，用 atan2(dx, -dy)
            float ang = (float) Math.toDegrees(Math.atan2(tan[0], -tan[1]));

            // 头尾淡入淡出，中间最亮
            float a = 1f;
            if (t < 0.12f) a = t / 0.12f;
            else if (t > 0.80f) a = (1f - t) / 0.20f;
            if (a <= 0.02f) continue;

            drawHead(cv, pos[0], pos[1], ang, HEAD_SIZE * SIZE_SCALE, (int) (255 * a * ease));
        }
        cv.restore();          // 距离文字不参与透视，保持正着写

        postInvalidateOnAnimation();
    }

    /** 一个箭帽：宽扁三角 + 中间那道脊（左右两半明暗不同），外加一圈青色辉光 */
    private void drawHead(Canvas cv, float x, float y, float angleDeg, float size, int alpha) {
        int a = Math.max(0, Math.min(255, alpha));

        cv.save();
        cv.rotate(angleDeg, x, y);

        float tipY = y - size * 1.20f;          // 尖朝前
        float baseY = y + size * 0.60f;         // 底边在后
        float halfW = size * 1.15f;             // 宽扁

        // 辉光（放大一圈、低透明度）
        head.reset();
        head.moveTo(x, tipY - 3f);
        head.lineTo(x - halfW - 3f, baseY + 3f);
        head.lineTo(x + halfW + 3f, baseY + 3f);
        head.close();
        pGlow.setColor(((int) (a * 0.32f) << 24) | (C_GLOW & 0x00FFFFFF));
        cv.drawPath(head, pGlow);

        // 左半（略暗）与右半（亮）—— 中间那道脊就是这么来的
        head.reset();
        head.moveTo(x, tipY);
        head.lineTo(x - halfW, baseY);
        head.lineTo(x, baseY - size * 0.16f);
        head.close();
        pFill.setColor((a << 24) | (C_EDGE & 0x00FFFFFF));
        cv.drawPath(head, pFill);

        head.reset();
        head.moveTo(x, tipY);
        head.lineTo(x, baseY - size * 0.16f);
        head.lineTo(x + halfW, baseY);
        head.close();
        pFill.setColor((a << 24) | (C_MAIN & 0x00FFFFFF));
        cv.drawPath(head, pFill);

        cv.restore();
    }
}
