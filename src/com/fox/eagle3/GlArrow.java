package com.fox.eagle3;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES20;
import android.opengl.GLUtils;
import android.opengl.Matrix;
import android.util.Log;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.List;

/**
 * 原厂 ARHUD 那颗 3D 箭头的实时还原。
 *
 * 素材取自 /system/app/ARHUD/ARHUD.apk：
 *   assets/arrow/arrow.obj   68 顶点 / 132 面 / 带 vn 法线
 *   assets/arrow/arrow .png  贴图
 *
 * 原厂效果不是"原地转一下"，而是**带透视从远处飞出来**：
 * 箭头从屏幕深处（z 很远）飞向眼前，近大远小，同时渐显、回正。
 * 所以这里用**透视投影**，并按「方向 × 飞入进度」预渲染帧：
 *
 *   DIRS   = 4   方向（上 / 右 / 下 / 左）
 *   STAGES = 12  飞入阶段（z 从 -1100 移到 0）
 *
 * 4×12 = 48 张 96×96 的帧，绘制时按 (方向, 进度) 直接取，
 * 播放动画零开销，也不会卡主线程。
 */
public final class GlArrow {

    private static final String TAG = "Eagle3Gl";
    private static final int SIZE = 112;       // 单帧分辨率
    private static final int DIRS = 4;         // 上/右/下/左
    private static final int STAGES = 12;      // 飞入阶段
    private static final float TILT = -14f;    // 绕 X 倾斜，露出厚度
    private static final float Z_FAR = -2400f; // 起飞位置（离相机很远，飞过来才有明显放大）
    private static final float CAM_Z = 400f;   // 相机位置

    private static Bitmap[][] sFrames;         // [dir][stage]
    private static volatile boolean sReady = false;
    private static volatile boolean sStarted = false;
    private static volatile boolean sFailed = false;

    private GlArrow() { }

    public static void prepare(final Context ctx) {
        if (sStarted) return;
        sStarted = true;
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    sFrames = renderAll(ctx.getApplicationContext());
                    sReady = sFrames != null;
                    Log.i(TAG, "箭头预渲染完成: " + (sReady ? (DIRS * STAGES) + " 帧" : "失败"));
                } catch (Throwable e) {
                    sFailed = true;
                    Log.w(TAG, "箭头 GL 渲染失败: " + e);
                }
            }
        }, "gl-arrow");
        t.setDaemon(true);
        t.start();
    }

    public static boolean failed() { return sFailed; }
    public static boolean ready() { return sReady; }

    /**
     * @param angleDeg 屏幕角度（顺时针，0=上，90=右，180=下，-90=左）
     * @param progress 飞入进度 0..1（0=刚起飞很远，1=已经停在眼前）
     */
    public static Bitmap frame(float angleDeg, float progress) {
        if (!sReady || sFrames == null) return null;
        int dir = dirIndex(angleDeg);
        if (progress < 0f) progress = 0f;
        if (progress > 1f) progress = 1f;
        int st = Math.round(progress * (STAGES - 1));
        if (st < 0) st = 0;
        if (st >= STAGES) st = STAGES - 1;
        return sFrames[dir][st];
    }

    /** 任意角度 → 最近的四个方向之一 */
    private static int dirIndex(float angleDeg) {
        float a = (-angleDeg) % 360f;      // 取反：OpenGL 逆时针为正，Canvas 顺时针为正
        if (a < 0) a += 360f;
        int d = Math.round(a / 90f) % 4;   // 0=上 1=右 2=下 3=左
        return d;
    }

    // ══════════════════════════ 渲染

    private static Bitmap[][] renderAll(Context ctx) throws Exception {
        FloatBuffer vbo = buildMesh(ctx);

        EGLDisplay dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        int[] ver = new int[2];
        if (!EGL14.eglInitialize(dpy, ver, 0, ver, 1)) throw new RuntimeException("eglInitialize 失败");

        int[] cfgAttr = {
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_DEPTH_SIZE, 16,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_NONE};
        EGLConfig[] cfgs = new EGLConfig[1];
        int[] num = new int[1];
        if (!EGL14.eglChooseConfig(dpy, cfgAttr, 0, cfgs, 0, 1, num, 0) || num[0] == 0) {
            throw new RuntimeException("eglChooseConfig 失败");
        }
        int[] pbAttr = {EGL14.EGL_WIDTH, SIZE, EGL14.EGL_HEIGHT, SIZE, EGL14.EGL_NONE};
        EGLSurface surface = EGL14.eglCreatePbufferSurface(dpy, cfgs[0], pbAttr, 0);
        int[] ctxAttr = {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE};
        EGLContext ectx = EGL14.eglCreateContext(dpy, cfgs[0], EGL14.EGL_NO_CONTEXT, ctxAttr, 0);
        if (!EGL14.eglMakeCurrent(dpy, surface, surface, ectx)) {
            throw new RuntimeException("eglMakeCurrent 失败");
        }

        int prog = buildProgram();
        int aPos = GLES20.glGetAttribLocation(prog, "aPos");
        int aNrm = GLES20.glGetAttribLocation(prog, "aNrm");
        int aUV = GLES20.glGetAttribLocation(prog, "aUV");
        int uMVP = GLES20.glGetUniformLocation(prog, "uMVP");
        int uModel = GLES20.glGetUniformLocation(prog, "uModel");
        int uLight = GLES20.glGetUniformLocation(prog, "uLight");
        int uTex = GLES20.glGetUniformLocation(prog, "uTex");
        int uAlpha = GLES20.glGetUniformLocation(prog, "uAlpha");

        int tex = loadTexture(ctx);

        // 透视投影：fov 42°，近大远小就靠它
        float[] proj = new float[16];
        Matrix.perspectiveM(proj, 0, 42f, 1f, 1f, 4000f);
        // bottom/top 反向 → 抵消 glReadPixels 左下原点 vs Bitmap 左上原点
        float[] flip = new float[16];
        Matrix.setIdentityM(flip, 0);
        flip[5] = -1f;
        float[] projF = new float[16];
        Matrix.multiplyMM(projF, 0, flip, 0, proj, 0);

        float[] view = new float[16];
        Matrix.setLookAtM(view, 0, 0, 0, CAM_Z, 0, 0, 0, 0, 1, 0);
        float[] vp = new float[16];
        Matrix.multiplyMM(vp, 0, projF, 0, view, 0);

        int triCount = vbo.capacity() / 8 / 3;
        ByteBuffer pix = ByteBuffer.allocateDirect(SIZE * SIZE * 4);
        pix.order(ByteOrder.LITTLE_ENDIAN);

        Bitmap[][] out = new Bitmap[DIRS][STAGES];
        float[] model = new float[16];
        float[] mvp = new float[16];

        GLES20.glUseProgram(prog);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex);
        GLES20.glUniform1i(uTex, 0);
        GLES20.glUniform3f(uLight, -0.32f, 0.42f, 0.85f);
        GLES20.glEnable(GLES20.GL_DEPTH_TEST);
        GLES20.glEnable(GLES20.GL_BLEND);
        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA);
        GLES20.glViewport(0, 0, SIZE, SIZE);

        for (int d = 0; d < DIRS; d++) {
            for (int s = 0; s < STAGES; s++) {
                float t = STAGES <= 1 ? 1f : s / (float) (STAGES - 1);   // 0..1
                // 缓出：先快后慢，停下来时稳稳的
                float e = 1f - (1f - t) * (1f - t) * (1f - t);
                float z = Z_FAR * (1f - e);
                float rotZ = d * 90f;
                // 起飞时稍微歪一点，飞到位回正 —— "飞出来"的动感主要来自这个
                float roll = (1f - e) * 42f;

                Matrix.setIdentityM(model, 0);
                Matrix.translateM(model, 0, 0, 0, z);
                Matrix.rotateM(model, 0, rotZ, 0, 0, 1);
                Matrix.rotateM(model, 0, TILT, 1, 0, 0);
                Matrix.rotateM(model, 0, roll, 0, 0, 1);
                // 远处小一点再来点位移，视觉上像从深处冲出来
                Matrix.multiplyMM(mvp, 0, vp, 0, model, 0);

                GLES20.glClearColor(0f, 0f, 0f, 0f);
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT | GLES20.GL_DEPTH_BUFFER_BIT);
                GLES20.glUniformMatrix4fv(uMVP, 1, false, mvp, 0);
                GLES20.glUniformMatrix4fv(uModel, 1, false, model, 0);
                GLES20.glUniform1f(uAlpha, 0.25f + 0.75f * e);

                vbo.position(0);
                int stride = 8 * 4;
                GLES20.glEnableVertexAttribArray(aPos);
                GLES20.glVertexAttribPointer(aPos, 3, GLES20.GL_FLOAT, false, stride, vbo);
                vbo.position(3);
                GLES20.glEnableVertexAttribArray(aNrm);
                GLES20.glVertexAttribPointer(aNrm, 3, GLES20.GL_FLOAT, false, stride, vbo);
                vbo.position(6);
                GLES20.glEnableVertexAttribArray(aUV);
                GLES20.glVertexAttribPointer(aUV, 2, GLES20.GL_FLOAT, false, stride, vbo);
                GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, triCount * 3);

                pix.clear();
                GLES20.glReadPixels(0, 0, SIZE, SIZE, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pix);
                Bitmap b = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888);
                pix.rewind();
                b.copyPixelsFromBuffer(pix);
                out[d][s] = b;
            }
        }

        GLES20.glDeleteTextures(1, new int[]{tex}, 0);
        GLES20.glDeleteProgram(prog);
        EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
        EGL14.eglDestroySurface(dpy, surface);
        EGL14.eglDestroyContext(dpy, ectx);
        EGL14.eglTerminate(dpy);
        return out;
    }

    private static FloatBuffer buildMesh(Context ctx) throws Exception {
        List<float[]> vs = new ArrayList<>();
        List<float[]> vts = new ArrayList<>();
        List<float[]> vns = new ArrayList<>();
        List<int[]> faces = new ArrayList<>();

        InputStream in = ctx.getAssets().open("arrow.obj");
        BufferedReader br = new BufferedReader(new InputStreamReader(in, "UTF-8"));
        String line;
        while ((line = br.readLine()) != null) {
            line = line.trim();
            if (line.isEmpty() || line.charAt(0) == '#') continue;
            String[] p = line.split("\\s+");
            if (p[0].equals("v") && p.length >= 4) {
                vs.add(new float[]{f(p[1]), f(p[2]), f(p[3])});
            } else if (p[0].equals("vt") && p.length >= 3) {
                vts.add(new float[]{f(p[1]), f(p[2])});
            } else if (p[0].equals("vn") && p.length >= 4) {
                vns.add(new float[]{f(p[1]), f(p[2]), f(p[3])});
            } else if (p[0].equals("f") && p.length >= 4) {
                int[] idx = new int[(p.length - 1) * 3];
                for (int i = 1; i < p.length; i++) {
                    String[] t = p[i].split("/");
                    idx[(i - 1) * 3] = Integer.parseInt(t[0]) - 1;
                    idx[(i - 1) * 3 + 1] = t.length > 1 && !t[1].isEmpty() ? Integer.parseInt(t[1]) - 1 : 0;
                    idx[(i - 1) * 3 + 2] = t.length > 2 && !t[2].isEmpty() ? Integer.parseInt(t[2]) - 1 : 0;
                }
                if (p.length == 4) {
                    faces.add(new int[]{idx[0], idx[1], idx[2], idx[3], idx[4], idx[5], idx[6], idx[7], idx[8]});
                } else {
                    for (int i = 1; i + 1 < p.length - 1; i++) {
                        faces.add(new int[]{
                                idx[0], idx[1], idx[2],
                                idx[i * 3], idx[i * 3 + 1], idx[i * 3 + 2],
                                idx[(i + 1) * 3], idx[(i + 1) * 3 + 1], idx[(i + 1) * 3 + 2]});
                    }
                }
            }
        }
        br.close();

        float[] data = new float[faces.size() * 3 * 8];
        int w = 0;
        for (int[] fe : faces) {
            for (int k = 0; k < 3; k++) {
                int vi = fe[k * 3], ti = fe[k * 3 + 1], ni = fe[k * 3 + 2];
                float[] v = vs.get(clamp(vi, vs.size()));
                float[] t = vts.isEmpty() ? new float[]{0, 0} : vts.get(clamp(ti, vts.size()));
                float[] nm = vns.isEmpty() ? new float[]{0, 0, 1} : vns.get(clamp(ni, vns.size()));
                data[w++] = v[0]; data[w++] = v[1]; data[w++] = v[2];
                data[w++] = nm[0]; data[w++] = nm[1]; data[w++] = nm[2];
                data[w++] = t[0]; data[w++] = t[1];
            }
        }
        FloatBuffer fb = ByteBuffer.allocateDirect(data.length * 4)
                .order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer();
        fb.put(data);
        fb.position(0);
        return fb;
    }

    private static int clamp(int i, int n) {
        if (i < 0) return 0;
        if (i >= n) return n - 1;
        return i;
    }

    private static float f(String s) {
        try { return Float.parseFloat(s); } catch (Throwable t) { return 0f; }
    }

    private static int loadTexture(Context ctx) {
        int[] t = new int[1];
        GLES20.glGenTextures(1, t, 0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t[0]);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        try {
            InputStream in = ctx.getAssets().open("arrow_tex.png");
            Bitmap b = BitmapFactory.decodeStream(in);
            in.close();
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, b, 0);
            b.recycle();
        } catch (Throwable e) {
            Log.w(TAG, "贴图加载失败: " + e);
            ByteBuffer px = ByteBuffer.allocateDirect(16);
            for (int i = 0; i < 4; i++) {
                px.put((byte) 0x5A); px.put((byte) 0xB4);
                px.put((byte) 0xF0); px.put((byte) 0xFF);
            }
            px.position(0);
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, 2, 2, 0,
                    GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, px);
        }
        return t[0];
    }

    private static int buildProgram() {
        String vs =
                "uniform mat4 uMVP;\n" +
                "uniform mat4 uModel;\n" +
                "attribute vec3 aPos;\n" +
                "attribute vec3 aNrm;\n" +
                "attribute vec2 aUV;\n" +
                "varying vec3 vN;\n" +
                "varying vec2 vUV;\n" +
                "void main() {\n" +
                "  gl_Position = uMVP * vec4(aPos, 1.0);\n" +
                "  vN = mat3(uModel[0].xyz, uModel[1].xyz, uModel[2].xyz) * aNrm;\n" +
                "  vUV = aUV;\n" +
                "}\n";

        String fs =
                "precision mediump float;\n" +
                "varying vec3 vN;\n" +
                "varying vec2 vUV;\n" +
                "uniform sampler2D uTex;\n" +
                "uniform vec3 uLight;\n" +
                "uniform float uAlpha;\n" +
                "void main() {\n" +
                "  vec3 N = normalize(vN);\n" +
                "  vec3 L = normalize(uLight);\n" +
                "  float d = max(dot(N, L), 0.0);\n" +
                "  float amb = 0.48;\n" +
                "  float rim = 0.22 * (1.0 - abs(N.z));\n" +
                "  vec4 tex = texture2D(uTex, vUV);\n" +
                "  vec3 col = tex.rgb * (amb + 0.58 * d) + vec3(0.10, 0.18, 0.26) * rim;\n" +
                "  gl_FragColor = vec4(col, tex.a * uAlpha);\n" +
                "}\n";

        int v = compile(GLES20.GL_VERTEX_SHADER, vs);
        int f = compile(GLES20.GL_FRAGMENT_SHADER, fs);
        int p = GLES20.glCreateProgram();
        GLES20.glAttachShader(p, v);
        GLES20.glAttachShader(p, f);
        GLES20.glLinkProgram(p);
        int[] ok = new int[1];
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0);
        if (ok[0] == 0) Log.w(TAG, "链接失败: " + GLES20.glGetProgramInfoLog(p));
        GLES20.glDeleteShader(v);
        GLES20.glDeleteShader(f);
        return p;
    }

    private static int compile(int type, String src) {
        int s = GLES20.glCreateShader(type);
        GLES20.glShaderSource(s, src);
        GLES20.glCompileShader(s);
        int[] ok = new int[1];
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0);
        if (ok[0] == 0) Log.w(TAG, "着色器编译失败: " + GLES20.glGetShaderInfoLog(s));
        return s;
    }
}
