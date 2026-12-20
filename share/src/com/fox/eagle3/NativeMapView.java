package com.fox.eagle3;

import android.content.Context;
import android.graphics.SurfaceTexture;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.opengl.GLSurfaceView;
import android.opengl.Matrix;
import android.util.Log;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.opengles.GL10;

/**
 * 元境原生鹰眼地图 → HUD 极简配色（复刻 v10 观感）。
 *
 * 元境原生出的是浅灰底 + 白路网 + 绿线，直接显示太亮、挡视线。
 * 这里把元境渲染到离屏 SurfaceTexture（520×400），再用 GL 逐帧重映射：
 *   底色（灰 0.6）        → 全透明（露出副屏底层，和 v10 一样只画线）
 *   路网（白 0.75~1.0）   → 白色
 *   路线（绿）            → #1BE06A（v10 同色）
 *   终点（红）            → #FF5257（v10 同色）
 * 最后把 520×400 拉伸铺到 1000×400 副屏。
 */
public class NativeMapView extends GLSurfaceView implements GLSurfaceView.Renderer {
    private static final String TAG = "Eagle3Native";
    /** 直接向元境要副屏原生尺寸：实测元境能按 1000×400 出完整地图，比 520 视野更宽 */
    public static int BUF_W = 1000;
    public static int BUF_H = 400;

    private static final String VS =
            "attribute vec4 aPos;\n" +
            "attribute vec4 aTex;\n" +
            "uniform mat4 uMat;\n" +
            "uniform vec2 uUvScale;\n" +
            "uniform vec2 uUvOffset;\n" +
            "uniform float uTilt;\n" +
            "varying vec2 vTex;\n" +
            "void main() {\n" +
            "  vec4 p = aPos;\n" +
            "  float fy = (p.y + 1.0) * 0.5;\n" +          // 0=底 1=顶
            "  p.x *= (1.0 - uTilt * fy);\n" +             // 上方收窄 → 透视斜面
            "  gl_Position = p;\n" +
            "  vec2 uv = (uMat * aTex).xy;\n" +
            "  vTex = uv * uUvScale + uUvOffset;\n" +
            "}\n";

    private static final String FS =
            "#extension GL_OES_EGL_image_external : require\n" +
            "precision mediump float;\n" +
            "varying vec2 vTex;\n" +
            "uniform samplerExternalOES uTex;\n" +
            "uniform float uDay;\n" +                    // 0=夜间源 1=白天源
            "uniform float uPass;\n" +                   // 1=直通（原样显示元境地图）
            "void main() {\n" +
            // 视野拉远时元境只给了 520×400，超出范围要输出透明，不能拉成黑边
            "  if (vTex.x < 0.001 || vTex.x > 0.999 || vTex.y < 0.001 || vTex.y > 0.999) {\n" +
            "    gl_FragColor = vec4(0.0);\n" +
            "    return;\n" +
            "  }\n" +
            "  vec4 c0 = texture2D(uTex, vTex);\n" +
            "  if (uPass > 0.5) { gl_FragColor = vec4(c0.rgb, 1.0); return; }\n" +
            "  vec4 c = c0;\n" +
            "  float lum = max(max(c.r, c.g), c.b);\n" +
            "  float mn = min(min(c.r, c.g), c.b);\n" +
            "  float sat = (lum - mn) / max(lum, 0.001);\n" +
            // 强绿 = 导航路线；强红 = 终点
            "  float gap = c.g - max(c.r, c.b);\n" +
            "  float routeG = smoothstep(0.20, 0.30, gap);\n" +
            "  float redAmt = smoothstep(0.20, 0.30, c.r - max(c.g, c.b));\n" +
            // 夜间源：灰底 0.60 → 0，白路网 0.68~0.85 → 1
            "  float nLine = smoothstep(0.655, 0.800, lum);\n" +
            // 白天源：只留绿色系像素（路网是浅绿），白底/灰字饱和度为 0 自动丢掉
            "  float greenish = step(max(c.r, c.b) - 0.02, c.g);\n" +
            "  float dLine = greenish * smoothstep(0.03, 0.12, sat)\n" +
            "              * smoothstep(0.60, 0.75, lum) * (1.0 - smoothstep(0.90, 0.97, lum));\n" +
            "  float line = mix(nLine, dLine, uDay);\n" +
            "  vec3 col = vec3(line * mix(1.0, 0.85, uDay));\n" +
            "  float alpha = line;\n" +
            // 绿色路线 #1BE06A
            "  col = mix(col, vec3(0.106, 0.878, 0.416), routeG);\n" +
            "  alpha = max(alpha, routeG);\n" +
            // 红色终点 #FF5257
            "  col = mix(col, vec3(1.0, 0.322, 0.341), redAmt);\n" +
            "  alpha = max(alpha, redAmt);\n" +
            "  gl_FragColor = vec4(col, alpha * 0.95);\n" +
            "}\n";

    private volatile boolean closed;
    private KoteiWidgetClient client;
    private boolean eagle = true;
    /** true = 铺满（等比放大裁剪，线条不变形）；false = 等比居中留白 */
    private boolean fill = true;
    private int viewW = 1000, viewH = 400;
    private float viewMeters = 450f;
    private float tiltPct = 0.8f;
    private float uvS = 1f, uvOff = 0f, tiltVal = 0f;
    private boolean daySource = false;
    /** 直通：原样显示元境渲染的完整地图（不走任何取色滤镜） */
    private volatile boolean passthrough = true;

    private int texId = 0;
    private SurfaceTexture st;
    private Surface surface;
    private int prog, aPos, aTex, uMat, uTex, uUvScale, uUvOffset, uTilt, uDay, uPass;
    private FloatBuffer quadPos, quadTex;
    private final float[] mtx = new float[16];

    public NativeMapView(Context c) {
        super(c);
        setEGLContextClientVersion(2);
        setEGLConfigChooser(8, 8, 8, 8, 16, 0);
        // 透明背景 + 置顶：只画线条，副屏底层（ADAS 车道/仪表）透出来 —— 和 v10 一样
        setZOrderOnTop(true);
        getHolder().setFormat(android.graphics.PixelFormat.TRANSLUCENT);
        setRenderer(this);
        setRenderMode(RENDERMODE_WHEN_DIRTY);
        onResume();
    }

    public void setStretch(boolean s) { fill = s; requestViewport(); }

    /** 铺满 / 等比 */
    public void setFill(boolean f) { fill = f; requestViewport(); }

    /** 视野范围（米）与斜面强度（0~1），对应 v10 控制台的两个滑块 */
    public void setViewParams(float meters, float tilt) {
        viewMeters = meters;
        tiltPct = tilt;
        requestViewport();
    }

    private void requestViewport() {
        queueEvent(() -> {
            applyViewport();
            requestRender();
        });
    }

    private void applyViewport() {
        if (viewW <= 0 || viewH <= 0) return;
        if (passthrough) {
            // 直通：1:1 原样铺满，不做缩放也不做透视（文字会扭曲）
            GLES20.glViewport(0, 0, viewW, viewH);
            if (fill) {
                uvS = 1f; uvOff = 0f;
            } else {
                float base = Math.min((float) viewW / BUF_W, (float) viewH / BUF_H);
                int w = Math.round(BUF_W * base), h = Math.round(BUF_H * base);
                GLES20.glViewport((viewW - w) / 2, (viewH - h) / 2, w, h);
                uvS = 1f; uvOff = 0f;
            }
            tiltVal = 0f;
            return;
        }
        // 视野范围：450m 为 1:1，视野越小放得越大
        float zoom = 450f / Math.max(150f, viewMeters);
        zoom = Math.max(0.40f, Math.min(2.5f, zoom));
        // 斜面：上方收窄做透视
        tiltVal = Math.max(0f, Math.min(1f, tiltPct)) * 0.45f;
        if (tiltVal > 0.01f) zoom *= (1f + tiltVal * 0.35f);   // 收窄后补一点，别露边

        if (fill) {
            GLES20.glViewport(0, 0, viewW, viewH);
        } else {
            float base = Math.min((float) viewW / BUF_W, (float) viewH / BUF_H);
            int w = Math.round(BUF_W * base), h = Math.round(BUF_H * base);
            GLES20.glViewport((viewW - w) / 2, (viewH - h) / 2, w, h);
        }
        // 0.988 内缩：裁掉元境画面最右侧那条 1~2px 的白边
        uvS = (1f / zoom) * 0.988f;
        uvOff = (1f - uvS) / 2f;
    }

    public void setEagle(boolean e) { eagle = e; }

    /** 元境白天模式是白底浅色路网，需要另一套提取规则 */
    public void setDaySource(boolean day) {
        daySource = day;
        requestRender();
    }

    /** 直通模式：原样显示元境渲染的完整地图（黑底路网 + 地名 + 车标），不取色不降维 */
    public void setPassthrough(boolean p) {
        passthrough = p;
        requestViewport();
    }

    /** 元境被 80111 改过层级后 viewport 会被重置，重新交一次 Surface 让它铺回来 */
    public void rebind() {
        if (client != null && surface != null) {
            client.attach(surface, BUF_W, BUF_H, eagle, getContext().getPackageName());
        }
    }

    public void shutdown() {
        closed=true;
        if (client != null) { client.release(); client = null; }
        queueEvent(() -> {
            if (st != null) { st.release(); st = null; }
            if (surface != null) { surface.release(); surface = null; }
            if (texId != 0) { GLES20.glDeleteTextures(1, new int[]{texId}, 0); texId = 0; }
        });
    }

    // ══════════════════ Renderer

    @Override public void onSurfaceCreated(GL10 gl, EGLConfig config) {
        Log.i(TAG, "GL surface created");
        prog = build();
        aPos = GLES20.glGetAttribLocation(prog, "aPos");
        aTex = GLES20.glGetAttribLocation(prog, "aTex");
        uMat = GLES20.glGetUniformLocation(prog, "uMat");
        uTex = GLES20.glGetUniformLocation(prog, "uTex");
        uUvScale = GLES20.glGetUniformLocation(prog, "uUvScale");
        uUvOffset = GLES20.glGetUniformLocation(prog, "uUvOffset");
        uTilt = GLES20.glGetUniformLocation(prog, "uTilt");
        uDay = GLES20.glGetUniformLocation(prog, "uDay");
        uPass = GLES20.glGetUniformLocation(prog, "uPass");

        float[] p = { -1f, -1f,  1f, -1f,  -1f, 1f,  1f, 1f };
        float[] t = {  0f,  0f,  1f,  0f,   0f, 1f,   1f, 1f };
        quadPos = buf(p);
        quadTex = buf(t);

        int[] ids = new int[1];
        GLES20.glGenTextures(1, ids, 0);
        texId = ids[0];
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);

        st = new SurfaceTexture(texId);
        st.setDefaultBufferSize(BUF_W, BUF_H);
        st.setOnFrameAvailableListener(s -> requestRender());
        surface = new Surface(st);

        final Surface created=surface;
        post(()->{
            if(closed||created!=surface||!created.isValid())return;
            if(client==null)client=new KoteiWidgetClient(getContext());
            client.attach(created,BUF_W,BUF_H,eagle,getContext().getPackageName());
        });
    }

    @Override public void onSurfaceChanged(GL10 gl, int w, int h) {
        viewW = w;
        viewH = h;
        Log.i(TAG, "GL viewport " + w + "x" + h + " fill=" + fill
                + " view=" + viewMeters + "m tilt=" + tiltPct);
        applyViewport();
    }

    @Override public void onDrawFrame(GL10 gl) {
        GLES20.glClearColor(0f, 0f, 0f, 0f);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        if (st == null) return;
        try {
            st.updateTexImage();
            st.getTransformMatrix(mtx);
        } catch (Throwable t) {
            Log.e(TAG, "updateTexImage: " + t);
            return;
        }
        GLES20.glEnable(GLES20.GL_BLEND);
        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA);
        GLES20.glUseProgram(prog);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId);
        GLES20.glUniform1i(uTex, 0);
        GLES20.glUniformMatrix4fv(uMat, 1, false, mtx, 0);
        GLES20.glUniform2f(uUvScale, uvS, uvS);
        GLES20.glUniform2f(uUvOffset, uvOff, uvOff);
        GLES20.glUniform1f(uTilt, tiltVal);
        GLES20.glUniform1f(uDay, daySource ? 1f : 0f);
        GLES20.glUniform1f(uPass, passthrough ? 1f : 0f);

        quadPos.position(0);
        GLES20.glEnableVertexAttribArray(aPos);
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, quadPos);
        quadTex.position(0);
        GLES20.glEnableVertexAttribArray(aTex);
        GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 0, quadTex);

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);

        GLES20.glDisableVertexAttribArray(aPos);
        GLES20.glDisableVertexAttribArray(aTex);
        GLES20.glDisable(GLES20.GL_BLEND);
    }

    // ══════════════════ GL 工具

    private static FloatBuffer buf(float[] a) {
        FloatBuffer b = ByteBuffer.allocateDirect(a.length * 4)
                .order(ByteOrder.nativeOrder()).asFloatBuffer();
        b.put(a).position(0);
        return b;
    }

    private static int build() {
        int vs = shader(GLES20.GL_VERTEX_SHADER, VS);
        int fs = shader(GLES20.GL_FRAGMENT_SHADER, FS);
        int p = GLES20.glCreateProgram();
        GLES20.glAttachShader(p, vs);
        GLES20.glAttachShader(p, fs);
        GLES20.glLinkProgram(p);
        int[] ok = new int[1];
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0);
        if (ok[0] == 0) Log.e(TAG, "link: " + GLES20.glGetProgramInfoLog(p));
        return p;
    }

    private static int shader(int type, String src) {
        int s = GLES20.glCreateShader(type);
        GLES20.glShaderSource(s, src);
        GLES20.glCompileShader(s);
        int[] ok = new int[1];
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0);
        if (ok[0] == 0) Log.e(TAG, "compile: " + GLES20.glGetShaderInfoLog(s));
        return s;
    }
}
