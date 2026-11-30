package com.fox.eagle3;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.os.Handler;
import android.os.Looper;
import android.view.Display;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

/**
 * 控制面板（悬浮窗，固定显示在主屏）。
 *
 * 为什么不用 Activity：这台车机会把任何前台 Activity 投到副屏，导致副屏黑屏、原厂 AR HUD 被顶掉。
 * 悬浮窗不参与 Activity 栈，只画在主屏上，对副屏零影响。
 */
final class ControlPanel {

    private static WindowManager wm;
    private static View root;
    private static boolean showing = false;

    /** 收起后变成的悬浮球（可拖动，点一下重新打开控制台） */
    private static View ball;
    private static Context appCtx;
    private static final int BALL_SIZE_DEFAULT = 59;   // px，可在控制台里自己调
    /** 悬浮球直径（读设置，30~220 之间兜底） */
    private static int ballSize(SharedPreferences sp) {
        int v = sp.getInt("ball_size", BALL_SIZE_DEFAULT);
        return Math.max(30, Math.min(220, v));
    }

    static boolean isShowing() { return showing; }

    static void toggle(final Context svc) {
        if (showing) { hide(); return; }
        show(svc);
    }

    static void show(final Context svc) {
        if (showing) return;
        appCtx = svc.getApplicationContext();
        removeBall();                    // 面板出来了，球就收起来
        try {
            DisplayManager dm = (DisplayManager) svc.getSystemService(Context.DISPLAY_SERVICE);
            Display main = dm.getDisplay(Display.DEFAULT_DISPLAY);
            if (main == null) return;
            final Context ctx = svc.createDisplayContext(main);
            wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
            final SharedPreferences sp = svc.getSharedPreferences(HudService.PREFS, Context.MODE_PRIVATE);

            // ══════════ 面板容器：石墨渐变 + 细边 + 圆角（和悬浮球同一套质感）
            LinearLayout box = new LinearLayout(ctx);
            box.setOrientation(LinearLayout.VERTICAL);
            android.graphics.drawable.GradientDrawable panelBg =
                    new android.graphics.drawable.GradientDrawable(
                            android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM,
                            new int[]{0xFF171E26, 0xFF0A0E13});
            panelBg.setCornerRadius(20f);
            panelBg.setStroke(1, 0xFF2C3642);
            box.setBackground(panelBg);
            box.setPadding(26, 18, 26, 20);

            // ══════════ 标题栏（可拖动）
            LinearLayout titleBar = new LinearLayout(ctx);
            titleBar.setOrientation(LinearLayout.HORIZONTAL);
            titleBar.setGravity(Gravity.CENTER_VERTICAL);
            titleBar.setPadding(0, 6, 0, 6);

            View dot = new View(ctx);
            LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(8, 8);
            dotLp.rightMargin = 10;
            dot.setLayoutParams(dotLp);
            android.graphics.drawable.GradientDrawable dotBg =
                    new android.graphics.drawable.GradientDrawable();
            dotBg.setShape(android.graphics.drawable.GradientDrawable.OVAL);
            dotBg.setColor(ACCENT);
            dot.setBackground(dotBg);
            titleBar.addView(dot);

            TextView title = new TextView(ctx);
            title.setText("鹰眼 HUD 控制台");
            title.setTextSize(18f);
            title.setTextColor(0xFFE9F0F7);
            title.setTypeface(null, android.graphics.Typeface.BOLD);
            title.setLetterSpacing(0.04f);
            title.setLayoutParams(new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            titleBar.addView(title);

            TextView close = pill(ctx, "收起", 0xFF1B232C, ACCENT);
            close.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { hide(); }
            });
            titleBar.addView(close);
            box.addView(titleBar);
            box.addView(divider(ctx));

            // ══════════ 维度调节
            final boolean nativeMode = sp.getBoolean("native_mode", false);
            int defW = nativeMode ? 1000 : 430;
            int defH = nativeMode ? 400 : 200;
            int defX = 0, defY = 0;
            addSlider(ctx, box, sp, svc, "窗口宽度", "w", 200, 1000, sp.getInt("w", defW), 10, " px");
            addSlider(ctx, box, sp, svc, "窗口高度", "h", 100, 400, sp.getInt("h", defH), 10, " px");
            addSlider(ctx, box, sp, svc, "水平位置 X", "x", 0, 900, sp.getInt("x", defX), 10, " px");
            addSlider(ctx, box, sp, svc, "垂直位置 Y", "y", 0, 300, sp.getInt("y", defY), 10, " px");
            addSlider(ctx, box, sp, svc, "视野范围", "view", 150, 2000, (int) sp.getFloat("view", 450f), 10, " m");
            addSlider(ctx, box, sp, svc, "斜面强度", "tilt", 0, 100, (int) (sp.getFloat("tilt", 0.8f) * 100), 5, " %");
            // 转向箭帽：大小 / 铺在路面的斜面强度
            addSlider(ctx, box, sp, svc, "箭帽大小", "arrow_size",
                    40, 250, (int) (sp.getFloat("arrow_size", 1.25f) * 100), 10, " %");
            addSlider(ctx, box, sp, svc, "箭头斜面", "arrow_tilt",
                    0, 45, (int) (sp.getFloat("arrow_tilt", 0.12f) * 100), 5, " %");
            // 出现时机 / 飞行速度
            addSlider(ctx, box, sp, svc, "箭头出现距离", "arrow_show_m",
                    50, 500, sp.getInt("arrow_show_m", 200), 10, " m");
            addSlider(ctx, box, sp, svc, "箭头速度", "arrow_speed",
                    20, 200, (int) (sp.getFloat("arrow_speed", 0.5f) * 100), 10, " %");
            // 左前/右前那条斜线的倾角：面板只有 196 高，角度越大轨迹越长越平
            addSlider(ctx, box, sp, svc, "斜行角度", "slight_deg",
                    10, 75, sp.getInt("slight_deg", 30), 5, " °");
            // 悬浮球大小（拖动即时生效，球就在旁边看得见）
            addSlider(ctx, box, sp, svc, "悬浮球大小", "ball_size",
                    30, 220, ballSize(sp), 5, " px");

            box.addView(divider(ctx));

            // ══════════ 功能按钮
            final TextView compact = btn(ctx, sp.getBoolean("compact", true) ? "精简 · 开" : "精简 · 关",
                    sp.getBoolean("compact", true));
            compact.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    boolean now = !sp.getBoolean("compact", true);
                    sp.edit().putBoolean("compact", now).apply();
                    compact.setText(now ? "精简 · 开" : "精简 · 关");
                    tint(compact, now);
                    push(svc, sp);
                }
            });

            TextView refreshGps = btn(ctx, "刷新定位", false);
            refreshGps.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    svc.sendBroadcast(new Intent("com.fox.eagle3.GPSREFRESH"));
                    android.widget.Toast.makeText(svc, "已重新请求定位，等 10~30 秒",
                            android.widget.Toast.LENGTH_SHORT).show();
                }
            });

            // 重新注入：frida 掉了 / 没有绿线时，点一下重新 hook，不用重启 App
            TextView reinject = btn(ctx, "重新注入", false);
            reinject.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    svc.sendBroadcast(new Intent("com.fox.eagle3.REINJECT"));
                    android.widget.Toast.makeText(svc, "正在重新注入，约 10 秒",
                            android.widget.Toast.LENGTH_SHORT).show();
                }
            });

            LinearLayout row1 = new LinearLayout(ctx);
            row1.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams r1lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            r1lp.topMargin = 16;
            row1.setLayoutParams(r1lp);
            addFlex(row1, compact);
            addFlex(row1, refreshGps);
            addFlex(row1, reinject);
            box.addView(row1);

            final TextView mode = btn(ctx, nativeMode ? "模式 · 原生" : "模式 · 自绘", false);
            mode.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    boolean now = !sp.getBoolean("native_mode", false);
                    // ★ 只切模式，窗口宽/高/位置一律保持不变（用户手动调好的，不能被重置）
                    sp.edit().putBoolean("native_mode", now).apply();
                    mode.setText(now ? "模式 · 原生" : "模式 · 自绘");
                    Intent i = new Intent("com.fox.eagle3.CONFIG");
                    i.putExtra("native_mode", now);
                    svc.sendBroadcast(i);
                    hide();
                }
            });

            TextView reset = btn(ctx, "恢复默认", false);
            reset.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    sp.edit().putInt("w", 430).putInt("h", 200).putInt("x", 0).putInt("y", 0)
                            .putFloat("view", 800f).putFloat("tilt", 0.95f).putBoolean("compact", true).apply();
                    hide();
                    push(svc, sp);
                }
            });

            LinearLayout row2 = new LinearLayout(ctx);
            row2.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams r2lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            r2lp.topMargin = 10;
            row2.setLayoutParams(r2lp);
            addFlex(row2, mode);
            addFlex(row2, reset);
            box.addView(row2);

            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    640,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.TOP | Gravity.START;
            lp.x = 120;
            lp.y = 120;

            // 拖动
            titleBar.setOnTouchListener(new View.OnTouchListener() {
                float downX, downY;
                int startX, startY;
                @Override public boolean onTouch(View v, MotionEvent e) {
                    // root 可能在收起后已被置空，而触摸事件还在派发 → 空指针崩溃
                    View r = root;
                    if (r == null) return false;
                    WindowManager.LayoutParams p;
                    try {
                        p = (WindowManager.LayoutParams) r.getLayoutParams();
                    } catch (Throwable t) { return false; }
                    if (p == null) return false;
                    switch (e.getAction()) {
                        case MotionEvent.ACTION_DOWN:
                            downX = e.getRawX(); downY = e.getRawY();
                            startX = p.x; startY = p.y;
                            return true;
                        case MotionEvent.ACTION_MOVE:
                            p.x = startX + (int) (e.getRawX() - downX);
                            p.y = startY + (int) (e.getRawY() - downY);
                            try { wm.updateViewLayout(r, p); } catch (Throwable ignored) { }
                            return true;
                    }
                    return false;
                }
            });

            root = box;
            wm.addView(root, lp);
            showing = true;
            android.util.Log.i("Eagle3Panel", "控制台已显示 display=" + main.getDisplayId()
                    + " " + main.getWidth() + "x" + main.getHeight());
        } catch (Throwable t) {
            android.util.Log.e("Eagle3Panel", "控制台显示失败", t);
        }
    }

    /** 服务启动时调用：常驻一个小球，随时点开控制台，不用再去找 app 图标 */
    static void ensureBall(final Context svc) {
        if (showing || ball != null) return;
        appCtx = svc.getApplicationContext();
        ui().post(new Runnable() {
            @Override public void run() { showBall(); }
        });
    }

    /** 点 app 图标进来时用：只要球，不要面板；面板正开着就收起来 */
    static void collapseToBall(final Context svc) {
        appCtx = svc.getApplicationContext();
        ui().post(new Runnable() {
            @Override public void run() {
                if (showing) hide(); else showBall();
            }
        });
    }

    /** 改完大小：球如果正在显示就立刻改尺寸；面板开着时球是收起的，关面板后按新尺寸出现 */
    static void resizeBall(final Context svc) {
        appCtx = svc.getApplicationContext();
        ui().post(new Runnable() {
            @Override public void run() {
                if (ball == null || wm == null) return;
                try {
                    WindowManager.LayoutParams lp =
                            (WindowManager.LayoutParams) ball.getLayoutParams();
                    if (lp == null) return;
                    SharedPreferences sp = svc.getSharedPreferences(
                            HudService.PREFS, Context.MODE_PRIVATE);
                    int s = ballSize(sp);
                    lp.width = s;
                    lp.height = s;
                    wm.updateViewLayout(ball, lp);
                } catch (Throwable ignored) { }
            }
        });
    }

    static void hide() {
        showing = false;                 // 先置位，防止重复点击
        // 在 onClick 回调里直接 removeView，会打断触摸事件分发，表现为"点一下卡死"。
        // 丢到下一轮消息队列再移除，让点击事件先走完。
        ui().post(new Runnable() {
            @Override public void run() {
                try {
                    if (wm != null && root != null) wm.removeView(root);
                } catch (Throwable ignored) { }
                root = null;
                showBall();              // ★ 收成悬浮球，而不是彻底消失
            }
        });
    }

    /** 收起后的小圆球：可拖动，点一下重新打开控制台 */
    private static void showBall() {
        final Context svc = appCtx;
        if (svc == null || ball != null) return;
        try {
            DisplayManager dm = (DisplayManager) svc.getSystemService(Context.DISPLAY_SERVICE);
            final Display main = dm.getDisplay(Display.DEFAULT_DISPLAY);
            if (main == null) return;
            final Context ctx = svc.createDisplayContext(main);
            final WindowManager w = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
            wm = w;
            final SharedPreferences sp = svc.getSharedPreferences(HudService.PREFS, Context.MODE_PRIVATE);

            final TextView b = new TextView(ctx);
            // 球体用设计稿图标（assets/ball.png，按 SVG 渲染的石墨质感版本）
            boolean iconOk = false;
            try {
                java.io.InputStream is = svc.getAssets().open("ball.png");
                android.graphics.Bitmap bm = android.graphics.BitmapFactory.decodeStream(is);
                is.close();
                if (bm != null) {
                    b.setBackground(new android.graphics.drawable.BitmapDrawable(svc.getResources(), bm));
                    iconOk = true;
                }
            } catch (Throwable t) {
                android.util.Log.e("Eagle3Panel", "球图标加载失败，用纯色兜底", t);
            }
            if (!iconOk) {
                // 兜底：原来的绿色圆
                b.setText("鹰眼");
                b.setTextSize(16f);
                b.setGravity(Gravity.CENTER);
                b.setTypeface(null, android.graphics.Typeface.BOLD);
                b.setTextColor(0xFF04140B);
                android.graphics.drawable.GradientDrawable g =
                        new android.graphics.drawable.GradientDrawable();
                g.setShape(android.graphics.drawable.GradientDrawable.OVAL);
                g.setColor(0xFF19CD64);
                g.setStroke(3, 0xFF0B3D22);
                b.setBackground(g);
            }
            b.setContentDescription("鹰眼控制台");

            final int bs = ballSize(sp);
            final WindowManager.LayoutParams p = new WindowManager.LayoutParams(
                    bs, bs,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT);
            p.gravity = Gravity.TOP | Gravity.START;
            // 默认放右侧偏中（留足右边距：这个窗口的 lp 坐标与实际渲染有固定偏移，贴边会被裁）
            p.x = sp.getInt("ball_x", (int) (main.getWidth() * 0.62) - bs / 2);
            p.y = sp.getInt("ball_y", Math.max(60, main.getHeight() / 3));

            b.setOnTouchListener(new View.OnTouchListener() {
                float downX, downY, lastX, lastY;
                int startX, startY;
                boolean moved;
                @Override public boolean onTouch(View v, MotionEvent e) {
                    switch (e.getAction()) {
                        case MotionEvent.ACTION_DOWN:
                            downX = lastX = e.getRawX();
                            downY = lastY = e.getRawY();
                            startX = p.x; startY = p.y;
                            moved = false;
                            return true;
                        case MotionEvent.ACTION_MOVE: {
                            // 增量式：只按两次事件的差值移动，避免坐标基准不一致时球"跳"到远处
                            float ddx = e.getRawX() - lastX;
                            float ddy = e.getRawY() - lastY;
                            lastX = e.getRawX();
                            lastY = e.getRawY();
                            if (Math.abs(ddx) > 200 || Math.abs(ddy) > 200) return true;  // 异常跳变，丢弃
                            if (Math.abs(e.getRawX() - downX) > 8 || Math.abs(e.getRawY() - downY) > 8) moved = true;
                            p.x = Math.max(0, Math.min(p.x + (int) ddx, main.getWidth() - p.width));
                            p.y = Math.max(0, Math.min(p.y + (int) ddy, main.getHeight() - p.height));
                            try { w.updateViewLayout(v, p); } catch (Throwable ignored) { }
                            return true;
                        }
                        case MotionEvent.ACTION_UP:
                            if (moved) {
                                // 拖动结束：记住位置，下次重启还在原地
                                sp.edit().putInt("ball_x", p.x).putInt("ball_y", p.y).apply();
                            } else {
                                // 没移动 = 点击 → 打开控制台
                                removeBall();
                                show(svc);
                            }
                            return true;
                    }
                    return false;
                }
            });

            w.addView(b, p);
            ball = b;
            android.util.Log.i("Eagle3Panel", "悬浮球已显示 @" + p.x + "," + p.y);
        } catch (Throwable t) {
            android.util.Log.e("Eagle3Panel", "悬浮球显示失败", t);
        }
    }

    private static void removeBall() {
        final View b = ball;
        ball = null;
        if (b == null) return;
        ui().post(new Runnable() {
            @Override public void run() {
                try { if (wm != null) wm.removeView(b); } catch (Throwable ignored) { }
            }
        });
    }

    private static void addSlider(Context ctx, LinearLayout parent, final SharedPreferences sp,
                                  final Context svc, String label, final String key,
                                  int min, int max, int cur, int step, String unit) {
        LinearLayout col = new LinearLayout(ctx);
        col.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams colLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        colLp.topMargin = 16;
        col.setLayoutParams(colLp);

        // 标签 + 当前值
        LinearLayout head = new LinearLayout(ctx);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);

        TextView name = new TextView(ctx);
        name.setText(label);
        name.setTextSize(15f);
        name.setTextColor(0xFF8A99A8);
        name.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        head.addView(name);

        final TextView val = new TextView(ctx);
        val.setText(cur + unit);
        val.setTextSize(15f);
        val.setTextColor(ACCENT);
        val.setTypeface(android.graphics.Typeface.MONOSPACE);
        val.setGravity(Gravity.END);
        head.addView(val);
        col.addView(head);

        SeekBar sb = new SeekBar(ctx);
        sb.setMax((max - min) / step);
        sb.setProgress((cur - min) / step);
        sb.setSplitTrack(false);
        sb.setPadding(9, 0, 9, 0);

        // 轨道：细圆角 + 绿色进度
        android.graphics.drawable.GradientDrawable track = rr(0xFF232C36, 0, 0, 3f);
        android.graphics.drawable.GradientDrawable prog = rr(ACCENT, 0, 0, 3f);
        android.graphics.drawable.LayerDrawable ld =
                new android.graphics.drawable.LayerDrawable(
                        new android.graphics.drawable.Drawable[]{track, prog});
        ld.setId(0, android.R.id.background);
        ld.setId(1, android.R.id.progress);
        ld.setLayerInset(0, 0, 12, 0, 12);
        ld.setLayerInset(1, 0, 12, 0, 12);
        sb.setProgressDrawable(ld);

        // 滑块：白圆 + 绿描边
        android.graphics.drawable.GradientDrawable th =
                new android.graphics.drawable.GradientDrawable();
        th.setShape(android.graphics.drawable.GradientDrawable.OVAL);
        th.setColor(0xFFFFFFFF);
        th.setStroke(3, ACCENT);
        th.setSize(20, 20);
        sb.setThumb(th);
        sb.setThumbOffset(0);

        LinearLayout.LayoutParams sbLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 26);
        sbLp.topMargin = 2;
        sb.setLayoutParams(sbLp);

        final int fmin = min, fstep = step;
        final String funit = unit;
        sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean fromUser) {
                int v = fmin + p * fstep;
                val.setText(v + funit);
                if (!fromUser) return;
                if (key.equals("view")) sp.edit().putFloat(key, v).apply();
                else if (key.equals("tilt")) sp.edit().putFloat("tilt", v / 100f).apply();
                else if (key.equals("arrow_size")) sp.edit().putFloat("arrow_size", v / 100f).apply();
                else if (key.equals("arrow_tilt")) sp.edit().putFloat("arrow_tilt", v / 100f).apply();
                else if (key.equals("arrow_speed")) sp.edit().putFloat("arrow_speed", v / 100f).apply();
                else sp.edit().putInt(key, v).apply();
                push(svc, sp);
                if (key.equals("ball_size")) resizeBall(svc);
            }
            @Override public void onStartTrackingTouch(SeekBar s) { }
            @Override public void onStopTrackingTouch(SeekBar s) { }
        });
        col.addView(sb);
        parent.addView(col);
    }

    // ══════════ 视觉基础件：和悬浮球同一套（石墨底 / 绿点缀 / 圆角）

    private static final int ACCENT = 0xFF4CE8B4;
    private static final int CARD   = 0xFF1B232C;
    private static final int STROKE = 0xFF2A3440;

    private static android.graphics.drawable.GradientDrawable rr(int fill, int stroke,
                                                                 int strokeW, float radius) {
        android.graphics.drawable.GradientDrawable g =
                new android.graphics.drawable.GradientDrawable();
        g.setColor(fill);
        g.setCornerRadius(radius);
        if (strokeW > 0) g.setStroke(strokeW, stroke);
        return g;
    }

    /** 胶囊按钮（标题栏那类小控件） */
    private static TextView pill(Context ctx, String text, int fill, int textColor) {
        TextView t = new TextView(ctx);
        t.setText(text);
        t.setTextSize(13f);
        t.setGravity(Gravity.CENTER);
        t.setTextColor(textColor);
        t.setBackground(rr(fill, 0xFF2A3440, 1, 14f));
        t.setPadding(18, 8, 18, 8);
        t.setClickable(true);
        t.setFocusable(true);
        return t;
    }

    /** 功能按钮：等宽卡片 */
    private static TextView btn(Context ctx, String text, boolean active) {
        TextView b = new TextView(ctx);
        b.setText(text);
        b.setTextSize(14f);
        b.setGravity(Gravity.CENTER);
        b.setTextColor(active ? ACCENT : 0xFFC9D6E2);
        b.setBackground(rr(CARD, active ? 0xFF3A5A4C : STROKE, 1, 12f));
        b.setPadding(8, 14, 8, 14);
        b.setClickable(true);
        b.setFocusable(true);
        return b;
    }

    private static void tint(TextView v, boolean active) {
        v.setTextColor(active ? ACCENT : 0xFFC9D6E2);
        v.setBackground(rr(CARD, active ? 0xFF3A5A4C : STROKE, 1, 12f));
    }

    private static void addFlex(LinearLayout row, View child) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.rightMargin = 8;
        child.setLayoutParams(lp);
        row.addView(child);
    }

    private static View divider(Context ctx) {
        View v = new View(ctx);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 1);
        lp.topMargin = 12;
        v.setLayoutParams(lp);
        v.setBackgroundColor(0xFF1F2832);
        return v;
    }

    /**
     * 全类共用一个 Handler。
     *
     * ★ 之前每次 push() 都 new 一个 Handler，然后在**新 Handler** 上调
     * removeCallbacks(pendingPush) —— 但 pendingPush 是投递在旧 Handler 上的，
     * 取消不掉。结果每次拖滑块都投递一个新 Runnable，全部执行，
     * 一串广播打给 HudService → 反复 loadConfig + 重算 → 主线程卡死。
     */
    private static Handler uiHandler;
    private static Runnable pendingPush = null;

    private static Handler ui() {
        if (uiHandler == null) uiHandler = new Handler(Looper.getMainLooper());
        return uiHandler;
    }

    /**
     * 把当前配置推给 HudService（带防抖）。
     *
     * 之前拖动滑块时每帧都发广播，HudService 收到就 loadConfig + requestRoute，
     * 一路拖下来触发几十次算路，主线程直接卡死。现在 120ms 内只推最后一次。
     */
    private static void push(final Context svc, final SharedPreferences sp) {
        final Handler h = ui();
        if (pendingPush != null) h.removeCallbacks(pendingPush);
        pendingPush = new Runnable() {
            @Override public void run() {
                pendingPush = null;
                try {
                    android.content.Intent i = new android.content.Intent("com.fox.eagle3.CONFIG");
                    boolean nat = sp.getBoolean("native_mode", false);
                    i.putExtra("w", sp.getInt("w", nat ? 1000 : 500));
                    i.putExtra("h", sp.getInt("h", nat ? 400 : 200));
                    i.putExtra("x", sp.getInt("x", nat ? 0 : 250));
                    i.putExtra("y", sp.getInt("y", nat ? 0 : 100));
                    i.putExtra("view", sp.getFloat("view", 450f));
                    i.putExtra("tilt", sp.getFloat("tilt", 0.8f));
                    i.putExtra("compact", sp.getBoolean("compact", true));
                    i.putExtra("arrow_size", sp.getFloat("arrow_size", 1.25f));
                    i.putExtra("arrow_tilt", sp.getFloat("arrow_tilt", 0.12f));
                    i.putExtra("arrow_show_m", sp.getInt("arrow_show_m", 200));
                    i.putExtra("arrow_speed", sp.getFloat("arrow_speed", 0.5f));
                    i.putExtra("slight_deg", sp.getInt("slight_deg", 30));
                    svc.sendBroadcast(i);
                } catch (Throwable ignored) { }
            }
        };
        h.postDelayed(pendingPush, 120);
    }
}
