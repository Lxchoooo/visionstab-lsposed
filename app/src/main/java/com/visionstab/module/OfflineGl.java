package com.visionstab.module;

import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.nio.FloatBuffer;

// ------------------------------------------------------------------
// Minimal EGL/GLES2 helper (own context, off the live module path)
// ------------------------------------------------------------------
class OfflineGl {
    static final int TW = 256;
    static final int TH = 144;

    EGLDisplay display;
    private EGLContext context;
    private EGLConfig config;
    private EGLSurface dummySurface;
    EGLSurface windowSurface;
    private int program;
    private int attribPos;
    private int uniformSampler;
    private int uniformTexMatrix;
    private int uniformZoomInv;
    private int uniformShift;
    private int uniformRot;
    private int uniformSrcSize;
    private int uniformDstSize;
    private FloatBuffer quadBuffer;
    private int trackFbo;
    private int trackTex;
    private ByteBuffer readBuffer;

    void init() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        if (display == EGL14.EGL_NO_DISPLAY) throw new IllegalStateException("no EGL display");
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
                0x3142, 1, // EGL_RECORDABLE_ANDROID
                EGL14.EGL_NONE
        };
        EGL14.EGLConfig[] configs = new EGL14.EGLConfig[1];
        int[] numConfigs = new int[1];
        if (!EGL14.eglChooseConfig(display, configAttribs, 0, configs, 0, 1, numConfigs, 0)
                || numConfigs[0] < 1) {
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
            throw new IllegalStateException("cannot make context current");
        }
        float[] quad = {-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f};
        quadBuffer = ByteBuffer.allocateDirect(quad.length * 4)
                .order(java.nio.ByteOrder.nativeOrder()).asFloatBuffer();
        quadBuffer.put(quad).position(0);
        compileProgram();
        createRenderTarget();
        readBuffer = ByteBuffer.allocateDirect(TW * TH * 4);
    }

    private void createRenderTarget() {
        int[] tex = new int[1];
        GLES20.glGenTextures(1, tex, 0);
        trackTex = tex[0];
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, trackTex);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, TW, TH,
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
            throw new IllegalStateException("tracking FBO incomplete: "
                    + Integer.toHexString(status));
        }
    }

    int createOesTexture() {
        int[] tex = new int[1];
        GLES20.glGenTextures(1, tex, 0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, tex[0]);
        GLES20.glTexParameterf(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameterf(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameterf(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameterf(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        return tex[0];
    }

    void bindFramebuffer(int w, int h) {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, trackFbo);
        GLES20.glViewport(0, 0, w, h);
        GLES20.glClearColor(0f, 0f, 0f, 1f);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
    }

    void draw(int texId, float[] texMatrix, float zoomInv, float shiftX, float shiftY, float rot) {
        GLES20.glUseProgram(program);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId);
        GLES20.glUniform1i(uniformSampler, 0);
        GLES20.glUniformMatrix4fv(uniformTexMatrix, 1, false, texMatrix, 0);
        GLES20.glUniform1f(uniformZoomInv, zoomInv);
        GLES20.glUniform2f(uniformShift, shiftX, shiftY);
        GLES20.glUniform1f(uniformRot, rot);
        // Aspect-fit neutralized on purpose (source and destination
        // share the same coded aspect in both passes).
        GLES20.glUniform2f(uniformSrcSize, 1f, 1f);
        GLES20.glUniform2f(uniformDstSize, 1f, 1f);
        GLES20.glEnableVertexAttribArray(attribPos);
        GLES20.glVertexAttribPointer(attribPos, 2, GLES20.GL_FLOAT, false, 0, quadBuffer);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        GLES20.glDisableVertexAttribArray(attribPos);
    }

    byte[] readGray() {
        readBuffer.position(0);
        GLES20.glReadPixels(0, 0, TW, TH, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, readBuffer);
        byte[] gray = new byte[TW * TH];
        for (int y = 0; y < TH; y++) {
            int srcRow = TH - 1 - y; // GL readback is bottom-up; tracker wants row 0 = top
            int srcBase = srcRow * TW * 4;
            int dstBase = y * TW;
            for (int x = 0; x < TW; x++) {
                gray[dstBase + x] = readBuffer.get(srcBase + x * 4 + 1); // G channel
            }
        }
        return gray;
    }

    void makeCurrentForWindow(Surface surface) {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        windowSurface = EGL14.eglCreateWindowSurface(display, config, surface,
                new int[]{EGL14.EGL_NONE}, 0);
        if (windowSurface == null || windowSurface == EGL14.EGL_NO_SURFACE) {
            throw new IllegalStateException("eglCreateWindowSurface failed err=0x"
                    + Integer.toHexString(EGL14.eglGetError()));
        }
        if (!EGL14.eglMakeCurrent(display, windowSurface, windowSurface, context)) {
            throw new IllegalStateException("eglMakeCurrent(window) failed");
        }
        int[] value = new int[2];
        EGL14.eglQuerySurface(display, windowSurface, EGL14.EGL_WIDTH, value, 0);
        EGL14.eglQuerySurface(display, windowSurface, EGL14.EGL_HEIGHT, value, 1);
        GLES20.glViewport(0, 0, value[0], value[1]);
        GLES20.glClearColor(0f, 0f, 0f, 1f);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
    }

    void makeCurrentDummy() {
        if (windowSurface != null && windowSurface != EGL14.EGL_NO_SURFACE) {
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_CONTEXT);
            EGL14.eglDestroySurface(display, windowSurface);
            windowSurface = null;
        }
        EGL14.eglMakeCurrent(display, dummySurface, dummySurface, context);
    }

    void destroy() {
        try {
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_CONTEXT);
            if (windowSurface != null && windowSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(display, windowSurface);
            }
            if (dummySurface != null && dummySurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(display, dummySurface);
            }
            if (context != null && context != EGL14.EGL_NO_CONTEXT) {
                EGL14.eglDestroyContext(display, context);
            }
            if (display != null && display != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglTerminate(display);
            }
        } catch (Throwable ignored) {
        }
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
            throw new IllegalStateException("program link failed: "
                    + GLES20.glGetProgramInfoLog(program));
        }
        attribPos = GLES20.glGetAttribLocation(program, "aPos");
        uniformSampler = GLES20.glGetUniformLocation(program, "uSampler");
        uniformTexMatrix = GLES20.glGetUniformLocation(program, "uTexMatrix");
        uniformZoomInv = GLES20.glGetUniformLocation(program, "uZoomInv");
        uniformShift = GLES20.glGetUniformLocation(program, "uShift");
        uniformRot = GLES20.glGetUniformLocation(program, "uRot");
        uniformSrcSize = GLES20.glGetUniformLocation(program, "uSrcSize");
        uniformDstSize = GLES20.glGetUniformLocation(program, "uDstSize");
    }

    private static int compileShader(int type, String source) {
        int shader = GLES20.glCreateShader(type);
        GLES20.glShaderSource(shader, source);
        GLES20.glCompileShader(shader);
        int[] status = new int[1];
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0);
        if (status[0] == 0) {
            throw new IllegalStateException("shader compile failed: "
                    + GLES20.glGetShaderInfoLog(shader));
        }
        return shader;
    }
}
