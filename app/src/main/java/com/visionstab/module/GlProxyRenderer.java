package com.visionstab.module;

import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.os.Handler;
import android.os.HandlerThread;
import android.view.Surface;

import java.nio.FloatBuffer;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import de.robv.android.xposed.XposedBridge;

/**
 * Owns a dedicated GL thread, an EGL/GLES2 context and a pool of proxy
 * SurfaceTextures. Real camera frames arrive on a proxy SurfaceTexture;
 * we render them (with the stabilization transform) into the application's
 * original Surface.
 *
 * Phase 1 transform: static center crop (zoom). Phase 2 will feed real
 * per-frame translation/rotation from the vision tracker via
 * {@link Proxy#shiftX}/{@link Proxy#shiftY}.
 */
public class GlProxyRenderer {

    public static class Proxy {
        public Surface target;
        public Surface surface;
        public SurfaceTexture surfaceTexture;
        public int texId;
        public EGLSurface eglSurface;
        public boolean failed;
        public final float[] matrix = new float[16];
        public volatile float shiftX = 0f;
        public volatile float shiftY = 0f;
        public boolean loggedGeom;
        public boolean applyFullMatrix = true;
        public boolean isTrackingSource;
    }

    private static final String TAG = "VisionStab/GL";
    private static final float ZOOM = 1.15f;
    private static final int EGL_RECORDABLE_ANDROID = 0x3142;

    private final HandlerThread thread;
    private final Handler handler;
    private final CountDownLatch initLatch = new CountDownLatch(1);
    private volatile boolean initFailed;

    private EGLDisplay display;
    private EGLContext context;
    private EGLConfig config;
    private EGLSurface dummySurface;
    private int program;
    private int attribPos;
    private int uniformTexMatrix;
    private int uniformZoomInv;
    private int uniformShift;
    private int uniformSampler;
    private int uniformSrcSize;
    private int uniformDstSize;
    private int uniformRot;
    private FloatBuffer quadBuffer;

    private int trackFbo;
    private int trackTex;
    private int grayProgram;
    private int grayAttribPos;
    private int grayUniformTexMatrix;
    private int grayUniformSampler;
    private java.nio.ByteBuffer readBuffer;
    private int trackFrameCounter;
    private static volatile float compX;
    private static volatile float compY;
    private static volatile float compRot;
    private static volatile float currentZoomInv = 0.93f;
    private static int compLogCounter;
    private static final MotionTracker tracker = new MotionTracker();
    private static Handler trackerHandler;
    private static boolean trackingClaimed;
    private static final float[] FLIP_Y_MATRIX = {
            1f, 0f, 0f, 0f,
            0f, -1f, 0f, 0f,
            0f, 0f, 1f, 0f,
            0f, 1f, 0f, 1f
    };

    public GlProxyRenderer() {
        thread = new HandlerThread("VisionStabGL");
        thread.start();
        handler = new Handler(thread.getLooper());
        handler.post(() -> {
            try {
                initEgl();
                compileProgram();
            } catch (Throwable t) {
                initFailed = true;
                XposedBridge.log(TAG + " init failed: " + t);
            } finally {
                initLatch.countDown();
            }
        });
    }

    public Proxy createProxy(final Surface target, final boolean applyFullMatrix) {
        return createProxy(target, applyFullMatrix, false);
    }

    public Proxy createProxy(final Surface target, final boolean applyFullMatrix, final boolean trackingSource) {
        try {
            if (!initLatch.await(2, TimeUnit.SECONDS) || initFailed) {
                log("EGL init failed or timed out");
                return null;
            }
        } catch (InterruptedException e) {
            return null;
        }

        final Proxy[] holder = new Proxy[1];
        final CountDownLatch latch = new CountDownLatch(1);
        handler.post(() -> {
            try {
                Proxy p = new Proxy();
                p.target = target;
                p.applyFullMatrix = applyFullMatrix;
                p.isTrackingSource = trackingSource;

                int[] tex = new int[1];
                GLES20.glGenTextures(1, tex, 0);
                p.texId = tex[0];
                GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, p.texId);
                GLES20.glTexParameterf(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                        GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
                GLES20.glTexParameterf(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                        GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
                GLES20.glTexParameterf(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                        GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
                GLES20.glTexParameterf(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                        GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);

                @SuppressWarnings("deprecation")
                SurfaceTexture st = new SurfaceTexture(p.texId);
                p.surfaceTexture = st;
                p.surface = new Surface(st);
                st.setOnFrameAvailableListener(surfaceTexture -> render(p), handler);
                holder[0] = p;
            } catch (Throwable t) {
                log("createProxy failed: " + t);
                holder[0] = null;
            } finally {
                latch.countDown();
            }
        });
        try {
            if (!latch.await(500, TimeUnit.MILLISECONDS)) {
                log("createProxy timed out");
                return null;
            }
        } catch (InterruptedException e) {
            return null;
        }
        return holder[0];
    }

    private void render(Proxy p) {
        if (p.failed || initFailed) return;
        try {
            p.surfaceTexture.updateTexImage();
            if (p.applyFullMatrix) {
                p.surfaceTexture.getTransformMatrix(p.matrix);
            } else {
                java.util.Arrays.fill(p.matrix, 0f);
                p.matrix[0] = 1f;
                p.matrix[5] = -1f;
                p.matrix[10] = 1f;
                p.matrix[13] = 1f;
                p.matrix[15] = 1f;
            }
            float srcW = 0f;
            float srcH = 0f;
            Object bsObj = null;
            try {
                bsObj = p.surfaceTexture.getClass().getMethod("getBufferSize").invoke(p.surfaceTexture);
                if (bsObj != null) {
                    Object wv = bsObj.getClass().getMethod("getWidth").invoke(bsObj);
                    Object hv = bsObj.getClass().getMethod("getHeight").invoke(bsObj);
                    if (wv instanceof Integer) srcW = ((Integer) wv).floatValue();
                    if (hv instanceof Integer) srcH = ((Integer) hv).floatValue();
                }
            } catch (Throwable ignored) {
            }
            if (!p.loggedGeom) {
                p.loggedGeom = true;
                log("geom fullMatrix=" + p.applyFullMatrix + " srcBuffer=" + bsObj
                        + " matrix=[" + p.matrix[0] + "," + p.matrix[1] + ","
                        + p.matrix[4] + "," + p.matrix[5] + ","
                        + p.matrix[12] + "," + p.matrix[13] + "]");
            }
            if (p.isTrackingSource) {
                trackFrame(p);
            }

            if (p.eglSurface == null) {
                EGLSurface surf = EGL14.eglCreateWindowSurface(display, config, p.target,
                        new int[]{EGL14.EGL_NONE}, 0);
                int err = EGL14.eglGetError();
                if (surf == null || surf == EGL14.EGL_NO_SURFACE || err != EGL14.EGL_SUCCESS) {
                    p.failed = true;
                    log("eglCreateWindowSurface failed err=0x" + Integer.toHexString(err)
                            + " target=" + p.target);
                    return;
                }
                p.eglSurface = surf;
            }

            if (!EGL14.eglMakeCurrent(display, p.eglSurface, p.eglSurface, context)) {
                p.failed = true;
                log("eglMakeCurrent failed err=0x" + Integer.toHexString(EGL14.eglGetError()));
                return;
            }

            int[] value = new int[1];
            int w = 1280, h = 720;
            if (EGL14.eglQuerySurface(display, p.eglSurface, EGL14.EGL_WIDTH, value, 0) && value[0] > 0) w = value[0];
            if (EGL14.eglQuerySurface(display, p.eglSurface, EGL14.EGL_HEIGHT, value, 0) && value[0] > 0) h = value[0];

            GLES20.glViewport(0, 0, w, h);
            GLES20.glClearColor(0f, 0f, 0f, 1f);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);

            GLES20.glUseProgram(program);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, p.texId);
            GLES20.glUniform1i(uniformSampler, 0);
            GLES20.glUniformMatrix4fv(uniformTexMatrix, 1, false, p.matrix, 0);
            GLES20.glUniform1f(uniformZoomInv, currentZoomInv);
            GLES20.glUniform2f(uniformShift, compX, compY);
            GLES20.glUniform1f(uniformRot, compRot);
            GLES20.glUniform2f(uniformSrcSize, w, h);
            GLES20.glUniform2f(uniformDstSize, w, h);

            GLES20.glEnableVertexAttribArray(attribPos);
            GLES20.glVertexAttribPointer(attribPos, 2, GLES20.GL_FLOAT, false, 0, quadBuffer);
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
            GLES20.glDisableVertexAttribArray(attribPos);

            EGL14.eglSwapBuffers(display, p.eglSurface);
        } catch (Throwable t) {
            log("render failed: " + t);
            p.failed = true;
        } finally {
            if (display != null && dummySurface != null) {
                EGL14.eglMakeCurrent(display, dummySurface, dummySurface, context);
            }
        }
    }

    private void initEgl() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        if (display == EGL14.EGL_NO_DISPLAY) throw new IllegalStateException("no display");

        int[] version = new int[2];
        if (!EGL14.eglInitialize(display, version, 0, version, 1)) {
            throw new IllegalStateException("eglInitialize failed");
        }

        int[] configAttribs = {
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL_RECORDABLE_ANDROID, 1,
                EGL14.EGL_NONE
        };
        EGLConfig[] configs = new EGLConfig[1];
        int[] numConfigs = new int[1];
        if (!EGL14.eglChooseConfig(display, configAttribs, 0, configs, 0, configs.length, numConfigs, 0) || numConfigs[0] < 1) {
            throw new IllegalStateException("no EGL config");
        }
        config = configs[0];

        int[] contextAttribs = {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE};
        context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, contextAttribs, 0);
        if (context == null || context == EGL14.EGL_NO_CONTEXT) {
            throw new IllegalStateException("no EGL context");
        }

        int[] pbufferAttribs = {EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE};
        dummySurface = EGL14.eglCreatePbufferSurface(display, config, pbufferAttribs, 0);
        if (dummySurface == null || dummySurface == EGL14.EGL_NO_SURFACE) {
            throw new IllegalStateException("no dummy surface");
        }
        if (!EGL14.eglMakeCurrent(display, dummySurface, dummySurface, context)) {
            throw new IllegalStateException("cannot make dummy current");
        }

        float[] quad = {-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f};
        quadBuffer = java.nio.ByteBuffer.allocateDirect(quad.length * 4)
                .order(java.nio.ByteOrder.nativeOrder()).asFloatBuffer();
        quadBuffer.put(quad).position(0);
        initTracking();
    }

    private void initTracking() {
        try {
            int[] tex = new int[1];
            GLES20.glGenTextures(1, tex, 0);
            trackTex = tex[0];
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, trackTex);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, MotionTracker.W, MotionTracker.H,
                    0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null);
            int[] fb = new int[1];
            GLES20.glGenFramebuffers(1, fb, 0);
            trackFbo = fb[0];
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, trackFbo);
            GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
                    GLES20.GL_TEXTURE_2D, trackTex, 0);
            int status = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER);
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
            if (status != GLES20.GL_FRAMEBUFFER_COMPLETE) {
                log("tracking FBO incomplete status=0x" + Integer.toHexString(status));
                trackFbo = 0;
                return;
            }
            String vertexShader =
                    "attribute vec2 aPos;\n" +
                    "varying vec2 vUv;\n" +
                    "void main() {\n" +
                    "  vUv = aPos * 0.5 + 0.5;\n" +
                    "  gl_Position = vec4(aPos, 0.0, 1.0);\n" +
                    "}\n";
            String grayFragment =
                    "#extension GL_OES_EGL_image_external : require\n" +
                    "precision mediump float;\n" +
                    "varying vec2 vUv;\n" +
                    "uniform samplerExternalOES uSampler;\n" +
                    "uniform mat4 uTexMatrix;\n" +
                    "void main() {\n" +
                    "  vec4 tc = uTexMatrix * vec4(vUv, 0.0, 1.0);\n" +
                    "  float l = dot(texture2D(uSampler, tc.xy).rgb, vec3(0.299, 0.587, 0.114));\n" +
                    "  gl_FragColor = vec4(l, l, l, 1.0);\n" +
                    "}\n";
            int vs = compileShader(GLES20.GL_VERTEX_SHADER, vertexShader);
            int fs = compileShader(GLES20.GL_FRAGMENT_SHADER, grayFragment);
            grayProgram = GLES20.glCreateProgram();
            GLES20.glAttachShader(grayProgram, vs);
            GLES20.glAttachShader(grayProgram, fs);
            GLES20.glBindAttribLocation(grayProgram, 0, "aPos");
            GLES20.glLinkProgram(grayProgram);
            int[] linkStatus = new int[1];
            GLES20.glGetProgramiv(grayProgram, GLES20.GL_LINK_STATUS, linkStatus, 0);
            if (linkStatus[0] == 0) {
                log("gray program link failed");
                trackFbo = 0;
                return;
            }
            grayAttribPos = GLES20.glGetAttribLocation(grayProgram, "aPos");
            grayUniformTexMatrix = GLES20.glGetUniformLocation(grayProgram, "uTexMatrix");
            grayUniformSampler = GLES20.glGetUniformLocation(grayProgram, "uSampler");
            readBuffer = java.nio.ByteBuffer.allocateDirect(MotionTracker.W * MotionTracker.H * 4)
                    .order(java.nio.ByteOrder.nativeOrder());
            if (trackerHandler == null) {
                HandlerThread t = new HandlerThread("VisionStabTrack");
                t.start();
                trackerHandler = new Handler(t.getLooper());
            }
            log("tracking initialized");
        } catch (Throwable t) {
            log("initTracking failed: " + t);
            trackFbo = 0;
        }
    }

    private void trackFrame(Proxy p) {
        if (trackFbo == 0 || grayProgram == 0) return;
        if ((++trackFrameCounter & 1) != 0) return;
        try {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, trackFbo);
            GLES20.glViewport(0, 0, MotionTracker.W, MotionTracker.H);
            GLES20.glUseProgram(grayProgram);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, p.texId);
            GLES20.glUniform1i(grayUniformSampler, 0);
            GLES20.glUniformMatrix4fv(grayUniformTexMatrix, 1, false, FLIP_Y_MATRIX, 0);
            GLES20.glEnableVertexAttribArray(grayAttribPos);
            GLES20.glVertexAttribPointer(grayAttribPos, 2, GLES20.GL_FLOAT, false, 0, quadBuffer);
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
            GLES20.glDisableVertexAttribArray(grayAttribPos);
            readBuffer.rewind();
            GLES20.glReadPixels(0, 0, MotionTracker.W, MotionTracker.H,
                    GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, readBuffer);
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
            final byte[] rgba = new byte[MotionTracker.W * MotionTracker.H * 4];
            readBuffer.rewind();
            readBuffer.get(rgba);
            final long ts = System.nanoTime();
            trackerHandler.post(() -> {
                byte[] gray = toGrayFlipped(rgba);
                float[] comp = tracker.process(gray, ts);
                if (comp != null) {
                    compX = comp[0];
                    compY = comp[1];
                    compRot = comp[2];
                    float need = Math.max(Math.max(Math.abs(compX), Math.abs(compY)), Math.abs(compRot) * 0.7f);
                    float targetZoomInv = need < 0.006f ? 0.95f : 1f - 2f * need * 1.15f;
                    if (targetZoomInv < 0.84f) targetZoomInv = 0.84f;
                    if (targetZoomInv > 0.95f) targetZoomInv = 0.95f;
                    currentZoomInv += 0.02f * (targetZoomInv - currentZoomInv);
                    if ((++compLogCounter % 90) == 0) {
                        log("comp x=" + compX + " y=" + compY + " rot=" + compRot + " zoomInv=" + currentZoomInv);
                    }
                }
            });
        } catch (Throwable t) {
            log("trackFrame failed: " + t);
        }
    }

    private static byte[] toGrayFlipped(byte[] rgba) {
        int w = MotionTracker.W;
        int h = MotionTracker.H;
        byte[] gray = new byte[w * h];
        for (int y = 0; y < h; y++) {
            int srcRow = (h - 1 - y) * w * 4;
            int dstRow = y * w;
            for (int x = 0; x < w; x++) {
                gray[dstRow + x] = rgba[srcRow + x * 4];
            }
        }
        return gray;
    }
    private void compileProgram() {
        String vertexShader =
                "attribute vec2 aPos;\n" +
                "varying vec2 vUv;\n" +
                "void main() {\n" +
                "  vUv = aPos * 0.5 + 0.5;\n" +
                "  gl_Position = vec4(aPos, 0.0, 1.0);\n" +
                "}\n";

        String fragmentShader =
                "#extension GL_OES_EGL_image_external : require\n" +
                "precision mediump float;\n" +
                "varying vec2 vUv;\n" +
                "uniform samplerExternalOES uSampler;\n" +
                "uniform mat4 uTexMatrix;\n" +
                "uniform float uZoomInv;\n" +
                "uniform vec2 uShift;\n" +
                "uniform float uRot;\n" +
                "uniform vec2 uSrcSize;\n" +
                "uniform vec2 uDstSize;\n" +
                "void main() {\n" +
                "  vec2 uv = vUv;\n" +
                "  float srcAsp = uSrcSize.x / uSrcSize.y;\n" +
                "  float dstAsp = uDstSize.x / uDstSize.y;\n" +
                "  if (srcAsp > dstAsp) { uv.x = (uv.x - 0.5) * (dstAsp / srcAsp) + 0.5; }\n" +
                "  else { uv.y = (uv.y - 0.5) * (srcAsp / dstAsp) + 0.5; }\n" +
                "  uv = (uv - 0.5) * uZoomInv + 0.5;\n" +
                "  uv = clamp(uv, 0.001, 0.999);\n" +
                "  vec4 tc = uTexMatrix * vec4(uv, 0.0, 1.0);\n" +
                "  vec2 cRot = tc.xy - 0.5;\n" +
                "  float ca = cos(uRot);\n" +
                "  float sa = sin(uRot);\n" +
                "  tc.xy = 0.5 + mat2(ca, sa, -sa, ca) * cRot;\n" +
                "  tc.xy += uShift;\n" +
                "  gl_FragColor = texture2D(uSampler, tc.xy);\n" +
                "}\n";
        int vs = compileShader(GLES20.GL_VERTEX_SHADER, vertexShader);
        int fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fragmentShader);
        program = GLES20.glCreateProgram();
        GLES20.glAttachShader(program, vs);
        GLES20.glAttachShader(program, fs);
        GLES20.glBindAttribLocation(program, 0, "aPos");
        GLES20.glLinkProgram(program);

        int[] linkStatus = new int[1];
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linkStatus, 0);
        if (linkStatus[0] == 0) {
            throw new IllegalStateException("program link failed: " + GLES20.glGetProgramInfoLog(program));
        }
        attribPos = GLES20.glGetAttribLocation(program, "aPos");
        uniformTexMatrix = GLES20.glGetUniformLocation(program, "uTexMatrix");
        uniformZoomInv = GLES20.glGetUniformLocation(program, "uZoomInv");
        uniformShift = GLES20.glGetUniformLocation(program, "uShift");
        uniformSampler = GLES20.glGetUniformLocation(program, "uSampler");
        uniformSrcSize = GLES20.glGetUniformLocation(program, "uSrcSize");
        uniformDstSize = GLES20.glGetUniformLocation(program, "uDstSize");
        uniformRot = GLES20.glGetUniformLocation(program, "uRot");
    }

    private int compileShader(int type, String source) {
        int shader = GLES20.glCreateShader(type);
        GLES20.glShaderSource(shader, source);
        GLES20.glCompileShader(shader);
        int[] status = new int[1];
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0);
        if (status[0] == 0) {
            throw new IllegalStateException("shader compile failed: " + GLES20.glGetShaderInfoLog(shader));
        }
        return shader;
    }

    private void log(String msg) {
        XposedBridge.log(TAG + ": " + msg);
    }
}
