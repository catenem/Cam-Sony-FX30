package com.manualcam.app;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.SurfaceTexture;
import android.media.ExifInterface;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.opengl.GLUtils;
import android.opengl.Matrix;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.view.Surface;

import java.io.ByteArrayInputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.HashMap;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Pipeline OpenGL ES 2.0: recebe os quadros da câmera (textura externa), aplica o look
 * (color grading) e desenha no preview, no encoder de vídeo e em fotos processadas.
 *
 * Os quadros da câmera chegam na orientação nativa do sensor. O preview gira pela
 * orientação do sensor; o vídeo é gravado na orientação nativa (com orientation hint).
 */
public final class GlPipeline {
    private static final String TAG = "GlPipeline";

    public interface HistogramListener { void onHistogram(float[] bins); }
    public interface ErrorListener { void onError(String msg); }
    public interface PhotoCallback { void onPhoto(Bitmap bmp); }

    private static final int HIST_W = 64, HIST_H = 36, HIST_BINS = 64;

    /** Matriz de textura: só inverte o eixo vertical (origem do buffer é o topo). */
    private static final float[] TEX_FLIP = {
            1f, 0f, 0f, 0f,
            0f, -1f, 0f, 0f,
            0f, 0f, 1f, 0f,
            0f, 1f, 0f, 1f};
    private static final float[] IDENT = new float[16];
    static { Matrix.setIdentityM(IDENT, 0); }

    private static final float[] VERTS = {-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f};
    private static final float[] UVS = {0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f};

    private static final String VERTEX_SRC =
            "uniform mat4 uMVP;\n" +
            "uniform mat4 uTexM;\n" +
            "attribute vec4 aPos;\n" +
            "attribute vec2 aUV;\n" +
            "varying vec2 vUV;\n" +
            "varying vec2 vPos;\n" +
            "void main() {\n" +
            "  gl_Position = uMVP * aPos;\n" +
            "  vUV = (uTexM * vec4(aUV, 0.0, 1.0)).xy;\n" +
            "  vPos = aUV;\n" +
            "}\n";

    private static final String FRAGMENT_TEMPLATE =
            "%EXT%" +
            "precision highp float;\n" +
            "varying vec2 vUV;\n" +
            "varying vec2 vPos;\n" +
            "uniform %SAMPLER% uTex;\n" +
            "uniform sampler2D uLut;\n" +
            "uniform float uLutOn;\n" +
            "uniform float uLutSize;\n" +
            "uniform float uLookOn;\n" +
            "uniform float uContrast;\n" +
            "uniform float uBlacks;\n" +
            "uniform float uShoulder;\n" +
            "uniform float uSat;\n" +
            "uniform float uHiDesat;\n" +
            "uniform float uTemp;\n" +
            "uniform float uTint;\n" +
            "uniform float uShadowTint;\n" +
            "uniform float uHiTint;\n" +
            "uniform float uMidWarm;\n" +
            "uniform float uLutAmt;\n" +
            "uniform float uGrain;\n" +
            "uniform float uVig;\n" +
            "uniform float uTime;\n" +
            "uniform vec2 uGrainRes;\n" +
            "uniform float uZebra;\n" +
            "const vec3 LUMA = vec3(0.2126, 0.7152, 0.0722);\n" +
            "\n" +
            "float hash(vec2 p) {\n" +
            "  vec3 p3 = fract(vec3(p.xyx) * 0.1031);\n" +
            "  p3 += dot(p3, p3.yzx + 33.33);\n" +
            "  return fract((p3.x + p3.y) * p3.z);\n" +
            "}\n" +
            "\n" +
            "vec3 applyLut(vec3 c) {\n" +
            "  float n = uLutSize;\n" +
            "  c = clamp(c, 0.0, 1.0) * (n - 1.0);\n" +
            "  float b0 = floor(c.b);\n" +
            "  float b1 = min(b0 + 1.0, n - 1.0);\n" +
            "  float fb = c.b - b0;\n" +
            "  vec2 uv0 = vec2((b0 * n + c.r + 0.5) / (n * n), (c.g + 0.5) / n);\n" +
            "  vec2 uv1 = vec2((b1 * n + c.r + 0.5) / (n * n), (c.g + 0.5) / n);\n" +
            "  return mix(texture2D(uLut, uv0).rgb, texture2D(uLut, uv1).rgb, fb);\n" +
            "}\n" +
            "\n" +
            "void main() {\n" +
            "  vec3 c = texture2D(uTex, vUV).rgb;\n" +
            "  if (uLookOn > 0.5) {\n" +
            "    c *= vec3(1.0 + 0.15 * uTemp, 1.0 - 0.08 * uTint, 1.0 - 0.15 * uTemp);\n" +
            "    c = clamp(c, 0.0, 1.0);\n" +
            "    c = c * (1.0 - uBlacks) + uBlacks;\n" +
            "    vec3 s = c * c * (3.0 - 2.0 * c);\n" +
            "    c = mix(c, s, uContrast);\n" +
            "    float knee = 1.0 - 0.5 * uShoulder;\n" +
            "    float kr = max(1.0 - knee, 0.001);\n" +
            "    vec3 over = max(c - knee, vec3(0.0));\n" +
            "    c = c - over + kr * (1.0 - exp(-over / kr));\n" +
            "    float l = dot(c, LUMA);\n" +
            "    c = mix(vec3(l), c, uSat);\n" +
            "    c = mix(c, vec3(l), uHiDesat * smoothstep(0.55, 1.0, l));\n" +
            "    l = dot(c, LUMA);\n" +
            "    float shM = 1.0 - smoothstep(0.0, 0.55, l);\n" +
            "    float hiM = smoothstep(0.45, 1.0, l);\n" +
            "    float miM = smoothstep(0.12, 0.45, l) * (1.0 - smoothstep(0.55, 0.9, l));\n" +
            "    c += shM * uShadowTint * vec3(-0.035, 0.005, 0.045);\n" +
            "    c += hiM * uHiTint * vec3(0.045, 0.015, -0.035);\n" +
            "    c += miM * uMidWarm * vec3(0.03, 0.008, -0.022);\n" +
            "    c = clamp(c, 0.0, 1.0);\n" +
            "    if (uLutOn > 0.5) c = mix(c, applyLut(c), uLutAmt);\n" +
            "    vec2 d = (vPos - 0.5) * 2.0;\n" +
            "    c *= 1.0 - uVig * smoothstep(0.35, 1.35, length(d));\n" +
            "    float nz = hash(floor(vPos * uGrainRes) + uTime) - 0.5;\n" +
            "    float w = 1.0 - abs(dot(c, LUMA) - 0.5) * 1.4;\n" +
            "    c += nz * uGrain * 0.14 * w;\n" +
            "  }\n" +
            "  c = clamp(c, 0.0, 1.0);\n" +
            "  if (uZebra > 0.5) {\n" +
            "    float zl = dot(c, LUMA);\n" +
            "    if (zl > 0.96 && mod(gl_FragCoord.x + gl_FragCoord.y, 24.0) < 12.0) {\n" +
            "      c = mix(c, vec3(1.0, 0.15, 0.15), 0.8);\n" +
            "    }\n" +
            "  }\n" +
            "  gl_FragColor = vec4(c, 1.0);\n" +
            "}\n";

    private static final class Prog {
        int id, aPos, aUV;
        final HashMap<String, Integer> locs = new HashMap<>();
        int loc(String name) {
            Integer l = locs.get(name);
            if (l == null) {
                l = GLES20.glGetUniformLocation(id, name);
                locs.put(name, l);
            }
            return l;
        }
    }

    private final HistogramListener histListener;
    private final ErrorListener errListener;

    private HandlerThread thread;
    private Handler h;

    private EGLDisplay dpy = EGL14.EGL_NO_DISPLAY;
    private EGLContext ctx = EGL14.EGL_NO_CONTEXT;
    private EGLConfig cfg;
    private EGLSurface pbuf = EGL14.EGL_NO_SURFACE;
    private EGLSurface prevSurf = EGL14.EGL_NO_SURFACE;
    private EGLSurface encSurf = EGL14.EGL_NO_SURFACE;

    private int oesTex, lutTex;
    private SurfaceTexture camSt;
    private Surface camSurface;
    private Prog oesProg, texProg;
    private int histFbo, histTex;
    private ByteBuffer histBuf;
    private final FloatBuffer vbuf, tbuf;

    private final float[] mvpPreview = new float[16];
    private int encW, encH;
    private volatile boolean encActive;
    private volatile int camW = 1920, camH = 1080;

    private volatile float[] look = LookSettings.NEUTRAL.clone();
    private volatile boolean lookOn = true;
    private volatile boolean zebra = false;
    private volatile boolean histOn = false;
    private volatile boolean lutOn = false;
    private volatile int lutSize = 2;

    private long frameCount;
    private volatile boolean released;
    private int errorsReported;

    public GlPipeline(HistogramListener hl, ErrorListener el) {
        histListener = hl;
        errListener = el;
        vbuf = ByteBuffer.allocateDirect(VERTS.length * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
        vbuf.put(VERTS).position(0);
        tbuf = ByteBuffer.allocateDirect(UVS.length * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
        tbuf.put(UVS).position(0);
    }

    // ------------------------------------------------------------ API pública

    /** Inicia a thread de GL (bloqueia até terminar). Retorna false em caso de falha. */
    public boolean start(final SurfaceTexture previewSt, final int sensorOrientation) {
        thread = new HandlerThread("gl-pipeline");
        thread.start();
        h = new Handler(thread.getLooper());
        Boolean ok = runSync(new Callable<Boolean>() {
            @Override public Boolean call() { return init(previewSt, sensorOrientation); }
        }, 5000);
        return ok != null && ok;
    }

    public Surface getCameraSurface() { return camSurface; }

    public void setCameraBufferSize(int w, int hgt) {
        camW = w;
        camH = hgt;
        if (camSt != null) camSt.setDefaultBufferSize(w, hgt);
    }

    public void setLook(float[] values, boolean on) {
        look = values.clone();
        lookOn = on;
    }

    public void setZebra(boolean on) { zebra = on; }
    public void setHistogram(boolean on) { histOn = on; }

    /** Define a LUT (faixa RGB de N*N por N). Passe null para remover. */
    public void setLut(final byte[] strip, final int size) {
        if (h == null) return;
        h.post(new Runnable() {
            @Override public void run() {
                if (released) return;
                try {
                    makeCurrent(prevSurf != EGL14.EGL_NO_SURFACE ? prevSurf : pbuf);
                    if (strip == null) {
                        lutOn = false;
                        return;
                    }
                    ByteBuffer bb = ByteBuffer.allocateDirect(strip.length);
                    bb.put(strip).position(0);
                    GLES20.glActiveTexture(GLES20.GL_TEXTURE1);
                    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, lutTex);
                    GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1);
                    GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGB, size * size, size, 0,
                            GLES20.GL_RGB, GLES20.GL_UNSIGNED_BYTE, bb);
                    lutSize = size;
                    lutOn = true;
                    GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
                } catch (Throwable t) {
                    error(t);
                }
            }
        });
    }

    /** Cria a superfície EGL do encoder (a Surface do MediaRecorder). */
    public boolean startEncoder(final Surface s, final int w, final int hgt) {
        Boolean ok = runSync(new Callable<Boolean>() {
            @Override public Boolean call() {
                EGLSurface es = EGL14.eglCreateWindowSurface(dpy, cfg, s, new int[]{EGL14.EGL_NONE}, 0);
                if (es == null || es == EGL14.EGL_NO_SURFACE) return false;
                encSurf = es;
                encW = w;
                encH = hgt;
                encActive = false;
                return true;
            }
        }, 3000);
        return ok != null && ok;
    }

    /** Liga/desliga o envio de quadros ao encoder (chamar depois de recorder.start()). */
    public void setEncoding(boolean on) { encActive = on; }

    /** Destrói a superfície do encoder (chamar antes de recorder.stop()). */
    public void stopEncoder() {
        encActive = false;
        if (h == null) return;
        runSync(new Callable<Boolean>() {
            @Override public Boolean call() {
                makeCurrent(prevSurf != EGL14.EGL_NO_SURFACE ? prevSurf : pbuf);
                if (encSurf != EGL14.EGL_NO_SURFACE) {
                    EGL14.eglDestroySurface(dpy, encSurf);
                    encSurf = EGL14.EGL_NO_SURFACE;
                }
                return true;
            }
        }, 3000);
    }

    /** Aplica o look numa foto JPEG e devolve um Bitmap já na orientação correta. */
    public void processPhoto(final byte[] jpeg, final float[] lookVals, final boolean on, final PhotoCallback cb) {
        if (h == null) { cb.onPhoto(null); return; }
        h.post(new Runnable() {
            @Override public void run() {
                Bitmap out = null;
                try {
                    out = renderPhoto(jpeg, lookVals, on);
                } catch (Throwable t) {
                    error(t);
                }
                cb.onPhoto(out);
            }
        });
    }

    public void stop() {
        if (h == null) return;
        runSync(new Callable<Boolean>() {
            @Override public Boolean call() { release(); return true; }
        }, 4000);
        thread.quitSafely();
        try { thread.join(1500); } catch (InterruptedException ignored) { }
        thread = null;
        h = null;
    }

    // ------------------------------------------------------------- inicializar

    private boolean init(SurfaceTexture previewSt, int sensorOrientation) {
        dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        int[] ver = new int[2];
        if (!EGL14.eglInitialize(dpy, ver, 0, ver, 1)) throw new RuntimeException("eglInitialize falhou");
        cfg = chooseConfig(true);
        if (cfg == null) cfg = chooseConfig(false);
        if (cfg == null) throw new RuntimeException("Nenhuma configuração EGL compatível");

        ctx = EGL14.eglCreateContext(dpy, cfg, EGL14.EGL_NO_CONTEXT,
                new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
        if (ctx == null || ctx == EGL14.EGL_NO_CONTEXT) throw new RuntimeException("eglCreateContext falhou");

        pbuf = EGL14.eglCreatePbufferSurface(dpy, cfg,
                new int[]{EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE}, 0);
        prevSurf = EGL14.eglCreateWindowSurface(dpy, cfg, previewSt, new int[]{EGL14.EGL_NONE}, 0);
        if (prevSurf == null || prevSurf == EGL14.EGL_NO_SURFACE) throw new RuntimeException("Superfície do preview inválida");
        makeCurrent(prevSurf);

        int[] t = new int[2];
        GLES20.glGenTextures(2, t, 0);
        oesTex = t[0];
        lutTex = t[1];

        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);

        // LUT "vazia" de 1x1 só para a textura estar completa
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, lutTex);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1);
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGB, 1, 1, 0, GLES20.GL_RGB,
                GLES20.GL_UNSIGNED_BYTE, ByteBuffer.allocateDirect(3));
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);

        oesProg = buildProgram(true);
        texProg = buildProgram(false);

        // FBO pequeno para o histograma
        int[] ht = new int[1], hf = new int[1];
        GLES20.glGenTextures(1, ht, 0);
        histTex = ht[0];
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, histTex);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, HIST_W, HIST_H, 0, GLES20.GL_RGBA,
                GLES20.GL_UNSIGNED_BYTE, null);
        GLES20.glGenFramebuffers(1, hf, 0);
        histFbo = hf[0];
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, histFbo);
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
                GLES20.GL_TEXTURE_2D, histTex, 0);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        histBuf = ByteBuffer.allocateDirect(HIST_W * HIST_H * 4).order(ByteOrder.nativeOrder());

        Matrix.setRotateM(mvpPreview, 0, -sensorOrientation, 0f, 0f, 1f);

        camSt = new SurfaceTexture(oesTex);
        camSt.setDefaultBufferSize(camW, camH);
        camSurface = new Surface(camSt);
        camSt.setOnFrameAvailableListener(new SurfaceTexture.OnFrameAvailableListener() {
            @Override public void onFrameAvailable(SurfaceTexture st) { drawFrame(); }
        }, h);
        return true;
    }

    private EGLConfig chooseConfig(boolean recordable) {
        int[] attr = recordable
                ? new int[]{
                        EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                        EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                        EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT | EGL14.EGL_PBUFFER_BIT,
                        EGLExt.EGL_RECORDABLE_ANDROID, 1,
                        EGL14.EGL_NONE}
                : new int[]{
                        EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                        EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                        EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT | EGL14.EGL_PBUFFER_BIT,
                        EGL14.EGL_NONE};
        EGLConfig[] configs = new EGLConfig[1];
        int[] num = new int[1];
        if (!EGL14.eglChooseConfig(dpy, attr, 0, configs, 0, 1, num, 0) || num[0] <= 0) return null;
        return configs[0];
    }

    private Prog buildProgram(boolean oes) {
        String frag = FRAGMENT_TEMPLATE
                .replace("%EXT%", oes ? "#extension GL_OES_EGL_image_external : require\n" : "")
                .replace("%SAMPLER%", oes ? "samplerExternalOES" : "sampler2D");
        int vs = compile(GLES20.GL_VERTEX_SHADER, VERTEX_SRC);
        int fs = compile(GLES20.GL_FRAGMENT_SHADER, frag);
        Prog p = new Prog();
        p.id = GLES20.glCreateProgram();
        GLES20.glAttachShader(p.id, vs);
        GLES20.glAttachShader(p.id, fs);
        GLES20.glLinkProgram(p.id);
        int[] ok = new int[1];
        GLES20.glGetProgramiv(p.id, GLES20.GL_LINK_STATUS, ok, 0);
        if (ok[0] == 0) {
            String log = GLES20.glGetProgramInfoLog(p.id);
            throw new RuntimeException("Link do shader falhou: " + log);
        }
        GLES20.glDeleteShader(vs);
        GLES20.glDeleteShader(fs);
        p.aPos = GLES20.glGetAttribLocation(p.id, "aPos");
        p.aUV = GLES20.glGetAttribLocation(p.id, "aUV");
        return p;
    }

    private static int compile(int type, String src) {
        int s = GLES20.glCreateShader(type);
        GLES20.glShaderSource(s, src);
        GLES20.glCompileShader(s);
        int[] ok = new int[1];
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0);
        if (ok[0] == 0) {
            String log = GLES20.glGetShaderInfoLog(s);
            GLES20.glDeleteShader(s);
            throw new RuntimeException("Shader não compilou: " + log);
        }
        return s;
    }

    // ----------------------------------------------------------------- desenho

    private void drawFrame() {
        if (released || camSt == null) return;
        try {
            makeCurrent(prevSurf != EGL14.EGL_NO_SURFACE ? prevSurf : pbuf);
            camSt.updateTexImage();
            long ts = camSt.getTimestamp();
            frameCount++;

            float[] lk = look;
            boolean on = lookOn;
            float time = (frameCount % 240) * 1.37f;
            float gx = 1920f, gy = 1920f * camH / Math.max(1, camW);

            if (prevSurf != EGL14.EGL_NO_SURFACE) {
                int[] w = new int[1], hh = new int[1];
                EGL14.eglQuerySurface(dpy, prevSurf, EGL14.EGL_WIDTH, w, 0);
                EGL14.eglQuerySurface(dpy, prevSurf, EGL14.EGL_HEIGHT, hh, 0);
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
                GLES20.glViewport(0, 0, w[0], hh[0]);
                drawQuad(oesProg, true, oesTex, mvpPreview, TEX_FLIP, lk, on, zebra ? 1f : 0f, time, gx, gy);
                EGL14.eglSwapBuffers(dpy, prevSurf);
            }

            if (encActive && encSurf != EGL14.EGL_NO_SURFACE) {
                makeCurrent(encSurf);
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
                GLES20.glViewport(0, 0, encW, encH);
                drawQuad(oesProg, true, oesTex, IDENT, TEX_FLIP, lk, on, 0f, time, gx, gy);
                EGLExt.eglPresentationTimeANDROID(dpy, encSurf, ts);
                EGL14.eglSwapBuffers(dpy, encSurf);
            }

            if (histOn && histListener != null && frameCount % 3 == 0) {
                makeCurrent(prevSurf != EGL14.EGL_NO_SURFACE ? prevSurf : pbuf);
                computeHistogram(lk, on, time, gx, gy);
            }
        } catch (Throwable t) {
            error(t);
        }
    }

    private void drawQuad(Prog p, boolean oes, int tex, float[] mvp, float[] texM, float[] lk, boolean on,
                          float zebraFlag, float time, float gx, float gy) {
        GLES20.glUseProgram(p.id);
        GLES20.glUniformMatrix4fv(p.loc("uMVP"), 1, false, mvp, 0);
        GLES20.glUniformMatrix4fv(p.loc("uTexM"), 1, false, texM, 0);

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(oes ? GLES11Ext.GL_TEXTURE_EXTERNAL_OES : GLES20.GL_TEXTURE_2D, tex);
        GLES20.glUniform1i(p.loc("uTex"), 0);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, lutTex);
        GLES20.glUniform1i(p.loc("uLut"), 1);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);

        GLES20.glUniform1f(p.loc("uLutOn"), lutOn ? 1f : 0f);
        GLES20.glUniform1f(p.loc("uLutSize"), lutSize);
        GLES20.glUniform1f(p.loc("uLookOn"), on ? 1f : 0f);
        for (int i = 0; i < LookSettings.N; i++) {
            GLES20.glUniform1f(p.loc(LookSettings.UNIFORMS[i]), lk[i]);
        }
        GLES20.glUniform1f(p.loc("uTime"), time);
        GLES20.glUniform2f(p.loc("uGrainRes"), gx, gy);
        GLES20.glUniform1f(p.loc("uZebra"), zebraFlag);

        GLES20.glEnableVertexAttribArray(p.aPos);
        GLES20.glVertexAttribPointer(p.aPos, 2, GLES20.GL_FLOAT, false, 0, vbuf);
        GLES20.glEnableVertexAttribArray(p.aUV);
        GLES20.glVertexAttribPointer(p.aUV, 2, GLES20.GL_FLOAT, false, 0, tbuf);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        GLES20.glDisableVertexAttribArray(p.aPos);
        GLES20.glDisableVertexAttribArray(p.aUV);
    }

    private void computeHistogram(float[] lk, boolean on, float time, float gx, float gy) {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, histFbo);
        GLES20.glViewport(0, 0, HIST_W, HIST_H);
        drawQuad(oesProg, true, oesTex, IDENT, TEX_FLIP, lk, on, 0f, time, gx, gy);
        histBuf.rewind();
        GLES20.glReadPixels(0, 0, HIST_W, HIST_H, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, histBuf);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);

        int[] counts = new int[HIST_BINS];
        histBuf.rewind();
        for (int i = 0; i < HIST_W * HIST_H; i++) {
            int r = histBuf.get() & 0xFF;
            int g = histBuf.get() & 0xFF;
            int b = histBuf.get() & 0xFF;
            histBuf.get();
            float l = (0.2126f * r + 0.7152f * g + 0.0722f * b) / 255f;
            int bin = Math.min(HIST_BINS - 1, (int) (l * HIST_BINS));
            counts[bin]++;
        }
        int max = 1;
        for (int c : counts) if (c > max) max = c;
        float[] out = new float[HIST_BINS];
        for (int i = 0; i < HIST_BINS; i++) out[i] = (float) Math.sqrt(counts[i] / (float) max);
        histListener.onHistogram(out);
    }

    // -------------------------------------------------------------------- foto

    private Bitmap renderPhoto(byte[] jpeg, float[] lk, boolean on) {
        makeCurrent(pbuf);
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inPreferredConfig = Bitmap.Config.ARGB_8888;
        Bitmap src = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, o);
        if (src == null) throw new RuntimeException("Não foi possível decodificar a foto");

        int ang = exifDegrees(jpeg);
        int sw = src.getWidth(), sh = src.getHeight();
        boolean swap = ang == 90 || ang == 270;
        int ow = swap ? sh : sw, oh = swap ? sw : sh;

        int[] tex = new int[1], ft = new int[1], fb = new int[1];
        GLES20.glGenTextures(1, tex, 0);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex[0]);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, src, 0);
        src.recycle();

        GLES20.glGenTextures(1, ft, 0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, ft[0]);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, ow, oh, 0, GLES20.GL_RGBA,
                GLES20.GL_UNSIGNED_BYTE, null);
        GLES20.glGenFramebuffers(1, fb, 0);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fb[0]);
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
                GLES20.GL_TEXTURE_2D, ft[0], 0);

        Bitmap out = null;
        try {
            if (GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER) != GLES20.GL_FRAMEBUFFER_COMPLETE) {
                throw new RuntimeException("Framebuffer da foto incompleto (" + ow + "x" + oh + ")");
            }
            GLES20.glViewport(0, 0, ow, oh);
            float[] mvp = new float[16];
            Matrix.setRotateM(mvp, 0, ang, 0f, 0f, 1f);
            drawQuad(texProg, false, tex[0], mvp, IDENT, lk, on, 0f, 0f, 1920f, 1920f * sh / sw);

            ByteBuffer bb = ByteBuffer.allocateDirect(ow * oh * 4).order(ByteOrder.nativeOrder());
            GLES20.glReadPixels(0, 0, ow, oh, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, bb);
            bb.rewind();
            out = Bitmap.createBitmap(ow, oh, Bitmap.Config.ARGB_8888);
            out.copyPixelsFromBuffer(bb);
        } finally {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
            GLES20.glDeleteFramebuffers(1, fb, 0);
            GLES20.glDeleteTextures(1, ft, 0);
            GLES20.glDeleteTextures(1, tex, 0);
        }
        return out;
    }

    private static int exifDegrees(byte[] jpeg) {
        try {
            ExifInterface ei = new ExifInterface(new ByteArrayInputStream(jpeg));
            int o = ei.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
            switch (o) {
                case ExifInterface.ORIENTATION_ROTATE_90: return 90;
                case ExifInterface.ORIENTATION_ROTATE_180: return 180;
                case ExifInterface.ORIENTATION_ROTATE_270: return 270;
                default: return 0;
            }
        } catch (Exception e) {
            return 0;
        }
    }

    // ----------------------------------------------------------------- suporte

    private void makeCurrent(EGLSurface s) {
        if (!EGL14.eglMakeCurrent(dpy, s, s, ctx)) {
            throw new RuntimeException("eglMakeCurrent falhou: 0x" + Integer.toHexString(EGL14.eglGetError()));
        }
    }

    @SuppressWarnings("unchecked")
    private <T> T runSync(final Callable<T> c, long timeoutMs) {
        if (h == null) return null;
        final Object[] res = new Object[1];
        final CountDownLatch latch = new CountDownLatch(1);
        h.post(new Runnable() {
            @Override public void run() {
                try {
                    res[0] = c.call();
                } catch (Throwable t) {
                    error(t);
                }
                latch.countDown();
            }
        });
        try {
            latch.await(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ignored) { }
        return (T) res[0];
    }

    private void release() {
        released = true;
        try {
            if (camSt != null) camSt.setOnFrameAvailableListener(null);
            if (dpy != EGL14.EGL_NO_DISPLAY && ctx != EGL14.EGL_NO_CONTEXT && pbuf != EGL14.EGL_NO_SURFACE) {
                EGL14.eglMakeCurrent(dpy, pbuf, pbuf, ctx);
                if (oesProg != null) GLES20.glDeleteProgram(oesProg.id);
                if (texProg != null) GLES20.glDeleteProgram(texProg.id);
                GLES20.glDeleteTextures(3, new int[]{oesTex, lutTex, histTex}, 0);
                GLES20.glDeleteFramebuffers(1, new int[]{histFbo}, 0);
            }
            if (camSurface != null) { camSurface.release(); camSurface = null; }
            if (camSt != null) { camSt.release(); camSt = null; }
            if (dpy != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
                if (encSurf != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(dpy, encSurf);
                if (prevSurf != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(dpy, prevSurf);
                if (pbuf != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(dpy, pbuf);
                if (ctx != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(dpy, ctx);
                EGL14.eglTerminate(dpy);
            }
        } catch (Throwable t) {
            Log.e(TAG, "release", t);
        }
        encSurf = prevSurf = pbuf = EGL14.EGL_NO_SURFACE;
        ctx = EGL14.EGL_NO_CONTEXT;
        dpy = EGL14.EGL_NO_DISPLAY;
    }

    private void error(Throwable t) {
        Log.e(TAG, "erro no pipeline", t);
        if (errListener != null && errorsReported < 3) {
            errorsReported++;
            errListener.onError(t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }
}
