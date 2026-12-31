package com.visionstab.module;

import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.EGLExt;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Process;
import android.os.SystemClock;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.util.Collections;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import de.robv.android.xposed.XposedBridge;

/**
 * Owns a dedicated GL thread, an EGL/GLES2 context and a pool of proxy
 * SurfaceTextures. Real camera frames arrive on a proxy SurfaceTexture;
 * we render them (with the stabilization transform) into the application's
 * original Surface.
 *
 * All render() and trackFrame() work runs on the single GL thread. On the
 * proxy selected as tracking source, each frame is downsampled (full frame
 * centre-cropped to the tracker's square-pixel aspect: 320x180 landscape or
 * 180x320 portrait) into a 320x320 FBO, read back and given to
 * MotionTracker on the same thread, so the compensation computed from a
 * frame is applied to that same frame (no frame delay). Every proxy with
 * the same buffer orientation applies the shared compensation in its
 * fragment shader; coverage is guaranteed by a dynamic zoom derived from
 * the shift and rotation of the current frame.
 *
 * Coordinates: the tracker and the shader compensation work in the tracking
 * buffer's normalised texture coordinates (s right, t down, 0..1 across the
 * buffer). Rotation is applied with the buffer aspect so it stays a true
 * image rotation instead of a shear.
 */
public class GlProxyRenderer {

    public static class Proxy {
        public Surface target;
        public volatile Surface surface;
        public volatile SurfaceTexture surfaceTexture;
        public int texId;
        public EGLSurface eglSurface;
        public boolean failed;
        volatile boolean released;
        /** True once the proxy has been added to the renderer and handed out. */
        volatile boolean published;
        public final float[] matrix = new float[16];
        public boolean loggedGeom;
        public boolean applyFullMatrix = true;
        /** Preview / encoder streams may feed a tracker if their class has no live source. */
        public boolean trackingCandidate;
        /** True for MediaCodec/MediaRecorder input surfaces: forward camera PTS. */
        public boolean isEncoder;
        boolean isSource;
        public int bufW;
        public int bufH;
        /** Last size applied to surfaceTexture, to skip redundant resets. */
        volatile int appliedW;
        volatile int appliedH;
        public float aspect = 1f;
        public boolean landscape = true;
        public boolean mismatchLogged;
        /** System.nanoTime of the last render call for this proxy. */
        long lastRenderNanos;
        /** Retry accounting for EGL surface attach failures. */
        int createFailCount;
        long lastCreateFailLogNanos;
        long lastErrorLogNanos;
        /** Per-encoder clock alignment and monotonic PTS fallback. */
        final EncoderPtsAligner ptsAligner = new EncoderPtsAligner();
        boolean presentationFailedLogged;
    }

    /** Notified on the GL thread when a dead proxy is torn down. */
    public interface ProxyReleaseListener {
        void onProxyReleased(Proxy proxy);
    }

    private static final String TAG = "VisionStab/GL";
    private static final int EGL_RECORDABLE_ANDROID = 0x3142;
    // SurfaceTextures created by this renderer; surface lifecycle hooks in
    // MainHook must ignore the Surface wrapper we create around them.
    private static final Set<SurfaceTexture> INTERNAL_TEXTURES =
            Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));

    public static boolean isInternalTexture(SurfaceTexture tex) {
        return tex != null && INTERNAL_TEXTURES.contains(tex);
    }
    /** Zoom when no compensation is needed (1.0 = no crop). */
    private static final float ZOOM_BASE = 0.95f;
    /** Hard lower bound for zoomInv (1/1.25). */
    private static final float ZOOM_MIN = 0.80f;
    /**
     * 0.4.2 zoom policy (hold05_12): the tightest required crop is held for
     * 0.5 s and then released at 0.25/s (clamped to the current request), while
     * the rendered zoom follows at 12/s inward and 4%/frame outward (at 30 fps:
     * -ln(0.96) * 30 = 1.2246/s). Previously target zoom moved with every shake
     * frame at 3/s, causing repeated zoom reversals and coverageFit() trims on
     * 11-22% of frames; the hold removed most of that crop pumping. While the
     * follower is still closing, coverageFit() trims the applied shift/rotation
     * just enough to stay inside the buffer (allowed overshoot COVERAGE_EPS).
     */
    private static final float ZOOM_IN_RATE = 12.0f;
    private static final float ZOOM_OUT_RATE = 1.2246f;
    private static final float ZOOM_RELEASE_RATE = 0.25f;
    private static final long ZOOM_HOLD_NANOS = 500_000_000L;
    /**
     * Buffer fraction of coverage allowed to overshoot while the eased
     * zoom catches up (bisection tolerance). 0.004 = up to ~5 px of clamped
     * border at 1280 px on the worst transition frame, mean ~1 px.
     */
    static final float COVERAGE_EPS = 0.004f;

    private final HandlerThread thread;
    private final Handler handler;
    private volatile Thread glThread;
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
    private int uniformRot;
    private int uniformAspect;
    private FloatBuffer quadBuffer;

    private int trackFbo;
    private int trackTex;
    private int grayProgram;
    private int grayAttribPos;
    private int grayUniformSampler;
    private int grayUniformCrop;
    private ByteBuffer readBuffer;
    private byte[] rgbaScratch;
    private byte[] grayScratchLandscape;
    private byte[] grayScratchPortrait;
    private static final int MAX_TRACK_DIM = 320;

    // Cached reflection for SurfaceTexture.getBufferSize() (hidden API);
    // GL thread only.
    private final int[] bufferSizeScratch = new int[2];
    private final int[] eglValueScratch = new int[1];
    private java.lang.reflect.Method getBufferSizeMethod;
    private java.lang.reflect.Method sizeGetWidthMethod;
    private java.lang.reflect.Method sizeGetHeightMethod;
    private boolean bufferSizeReflectFailed;

    // Tracking state, one per buffer orientation class; GL thread only.
    // A landscape (sensor-oriented) stream and a portrait (rotated) stream
    // of the same app never share axes, so each class has its own tracker.
    private static final long SOURCE_IDLE_NANOS = 1_500_000_000L;
    // Dead proxy reaping: a proxy whose target surface is no longer valid
    // (camera closed) or that failed is released after it stops rendering.
    // Handler.postDelayed takes MILLISECONDS: the 5e9 "nanos" constant used
    // until 0.3.3 meant the sweep ran every 58 days, so no proxy was ever
    // reaped and a stale EGL surface kept the app's SurfaceTexture queue
    // connected (WhatsApp hot-flip EGL_BAD_ALLOC, cur=1 req=1).
    private static final long SWEEP_PERIOD_MS = 5_000L;
    private static final long PROXY_IDLE_RELEASE_NANOS = 2_000_000_000L;

    /** Compensation gain from the module settings, 0..1. */
    private volatile float strength = 1f;
    private volatile ProxyReleaseListener releaseListener;
    private final java.util.ArrayList<Proxy> proxies = new java.util.ArrayList<>();
    private boolean sweepScheduled;
    private final int[] deleteTexScratch = new int[1];

    // GL thread; periodically reaps dead proxies even when no proxy renders.
    private final Runnable sweepTask = new Runnable() {
        @Override
        public void run() {
            sweepProxies(System.nanoTime());
            if (proxies.isEmpty()) {
                sweepScheduled = false;
            } else {
                handler.postDelayed(this, SWEEP_PERIOD_MS);
            }
        }
    };
    private final TrackingState landscapeState = new TrackingState("landscape", false);
    private final TrackingState portraitState = new TrackingState("portrait", true);

    private static final class TrackingState {
        final String name;
        final boolean portrait;
        final MotionTracker tracker;
        Proxy source;
        boolean known;
        float s;
        float t;
        float rot;
        float aspect = 1f;
        float zoom = ZOOM_BASE;
        float zoomEnv = ZOOM_BASE;
        long zoomHoldStart;
        long lastZoomNanos;
        /** System.nanoTime of the last rendered frame, 0 if none. */
        long lastFrameNanos;
        int logCounter;
        int lastFailSeen;
        // Per-window timings for the periodic log line.
        long glNanosSum;
        long glNanosMax;
        long matchNanosSum;
        long matchNanosMax;
        long windowStartNanos;
        int perfFrames;

        TrackingState(String name, boolean portrait) {
            this.name = name;
            this.portrait = portrait;
            this.tracker = new MotionTracker(portrait);
        }

        void clear() {
            tracker.reset();
            known = false;
            s = 0f;
            t = 0f;
            rot = 0f;
            zoom = ZOOM_BASE;
            zoomEnv = ZOOM_BASE;
            zoomHoldStart = 0L;
            lastZoomNanos = 0L;
            lastFrameNanos = 0L;
            lastFailSeen = 0;
            glNanosSum = 0L;
            glNanosMax = 0L;
            matchNanosSum = 0L;
            matchNanosMax = 0L;
            windowStartNanos = 0L;
            perfFrames = 0;
        }

        /** Keeps filter path, compensation and zoom; restarts only the template. */
        void handoff() {
            tracker.resetTemplate();
        }

        /**
         * hold05_12: tighten to the current coverage request immediately,
         * hold the tightest request for 0.5 s, then release it at 0.25/s while
         * clamping the envelope to the current request. The rendered zoom
         * follows with nextZoom() (12/s in, 1.2246/s out).
         */
        void updateZoom(float target, long nowNanos) {
            if (!(target > 0f)) target = ZOOM_BASE;
            if (target > ZOOM_BASE) target = ZOOM_BASE;
            if (target < ZOOM_MIN) target = ZOOM_MIN;
            if (!(zoomEnv >= ZOOM_MIN) || zoomEnv > ZOOM_BASE) zoomEnv = ZOOM_BASE;
            long dtNs = lastZoomNanos == 0L ? 33_333_333L : nowNanos - lastZoomNanos;
            if (dtNs < 0L) dtNs = 0L;
            if (dtNs > 100_000_000L) dtNs = 100_000_000L;
            float dtSec = dtNs / 1e9f;
            lastZoomNanos = nowNanos;
            if (target < zoomEnv) {
                zoomEnv = target;
                zoomHoldStart = nowNanos;
            } else if (zoomEnv < ZOOM_BASE) {
                if (nowNanos - zoomHoldStart >= ZOOM_HOLD_NANOS) {
                    zoomEnv = Math.min(ZOOM_BASE, zoomEnv + ZOOM_RELEASE_RATE * dtSec);
                }
            } else {
                zoomEnv = ZOOM_BASE;
            }
            if (zoomEnv > target) zoomEnv = target;
            zoom = nextZoom(zoom, zoomEnv, dtSec);
        }
    }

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
            glThread = Thread.currentThread();
            // Camera preview is latency sensitive; keep the GL/tracking thread
            // above ordinary background work so UI/main-thread load cannot
            // starve frame rendering on low-end phones. Some OEM policies
            // restrict thread priority; never let that abort EGL init.
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY);
            } catch (Throwable t) {
                XposedBridge.log(TAG + " setThreadPriority failed (continuing): " + t);
            }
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

    public Proxy createProxy(final Surface target, final boolean applyFullMatrix,
                             final boolean trackingCandidate, final boolean encoder) {
        try {
            if (!initLatch.await(2, TimeUnit.SECONDS) || initFailed) {
                log("EGL init failed or timed out");
                return null;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }

        final Object createLock = new Object();
        final Proxy[] holder = new Proxy[1];
        final boolean[] done = new boolean[1];
        final boolean[] cancelled = new boolean[1];
        final CountDownLatch latch = new CountDownLatch(1);
        handler.post(() -> {
            Proxy p = null;
            boolean publish = false;
            try {
                synchronized (createLock) {
                    if (cancelled[0]) return;
                }
                p = new Proxy();
                final Proxy fp = p;
                p.target = target;
                p.applyFullMatrix = applyFullMatrix;
                p.trackingCandidate = trackingCandidate;
                p.isEncoder = encoder;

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
                INTERNAL_TEXTURES.add(st);
                p.surfaceTexture = st;
                p.surface = new Surface(st);
                st.setOnFrameAvailableListener(surfaceTexture -> render(fp), handler);

                synchronized (createLock) {
                    if (!cancelled[0]) {
                        p.published = true;
                        proxies.add(p);
                        holder[0] = p;
                        done[0] = true;
                        publish = true;
                    }
                }
                if (publish && !sweepScheduled) {
                    sweepScheduled = true;
                    handler.postDelayed(sweepTask, SWEEP_PERIOD_MS);
                }
            } catch (Throwable t) {
                log("createProxy failed: " + t);
                if (p != null) releaseProxy(p);
                p = null;
            } finally {
                if (!publish && p != null) {
                    // Caller timed out while the proxy was being built: never
                    // leave an orphan EGL texture/SurfaceTexture behind.
                    log("discarding cancelled proxy for " + target);
                    releaseProxy(p);
                }
                synchronized (createLock) {
                    if (!publish) done[0] = true;
                }
                latch.countDown();
            }
        });
        try {
            if (!latch.await(800, TimeUnit.MILLISECONDS)) {
                synchronized (createLock) {
                    if (!done[0]) {
                        cancelled[0] = true;
                        log("createProxy timed out");
                        return null;
                    }
                    return holder[0];
                }
            }
        } catch (InterruptedException e) {
            Proxy orphan = null;
            synchronized (createLock) {
                cancelled[0] = true;
                if (done[0] && holder[0] != null) {
                    orphan = holder[0];
                    holder[0] = null;
                }
            }
            if (orphan != null) {
                final Proxy toRelease = orphan;
                handler.post(() -> {
                    if (proxies.remove(toRelease)) releaseProxy(toRelease);
                });
            }
            Thread.currentThread().interrupt();
            return null;
        }
        return holder[0];
    }

    /** Sets how much of the tracker's compensation is applied (0..1). */
    public void setStrength(float s) {
        if (!(s >= 0f)) s = 0f;
        if (s > 1f) s = 1f;
        strength = s;
    }

    public void setReleaseListener(ProxyReleaseListener l) {
        releaseListener = l;
    }

    /**
     * Queues teardown of one proxy on the GL thread without blocking the
     * caller. Used when the app wraps the same SurfaceTexture in a new
     * Surface (WhatsApp camera flip): the old EGL window surface keeps that
     * BufferQueue connected as EGL (api 1), so a new eglCreateWindowSurface
     * on it fails with 0x3003 EGL_BAD_ALLOC ("already connected (cur=1
     * req=1)") until the old surface is destroyed. The GL handler is FIFO,
     * so posting this release before the next createProxy task guarantees
     * the old EGL surface is destroyed first without blocking camera/UI
     * threads (which caused frame stalls on slow devices).
     */
    public boolean releaseProxyAsync(final Proxy p) {
        if (p == null) return false;
        if (Thread.currentThread() == glThread) {
            if (proxies.remove(p)) releaseProxy(p);
            return true;
        }
        handler.post(() -> {
            if (proxies.remove(p)) releaseProxy(p);
        });
        return true;
    }

    /**
     * Frees proxies whose target surface was torn down (camera closed) or
     * that failed, so long-lived apps do not accumulate EGL surfaces and
     * textures across camera sessions. GL thread only. A proxy that fails
     * while its target is still valid is skipped so a live stream that is
     * merely renegotiating its surface is not torn down mid-session; it is
     * reaped once the target becomes invalid or it stops rendering.
     */
    private void sweepProxies(long now) {
        java.util.Iterator<Proxy> it = proxies.iterator();
        while (it.hasNext()) {
            Proxy q = it.next();
            boolean targetDead = q.target == null || !q.target.isValid();
            if (!targetDead) continue;
            if (now - q.lastRenderNanos < PROXY_IDLE_RELEASE_NANOS) continue;
            it.remove();
            releaseProxy(q);
        }
    }

    /**
     * Clears state for a released source unless another live tracking
     * candidate of the same orientation can take over. In that case keep the
     * compensation and zoom; the next candidate performs a template-reset
     * handoff instead of restarting stabilization from zero.
     */
    private void releaseFromState(TrackingState state, Proxy q, long now) {
        if (state.source != q) return;
        state.source = null;
        if (hasLiveTrackingCandidate(state, q, now)) {
            log("preserving " + state.name + " tracking state across proxy handoff");
        } else {
            state.clear();
        }
    }

    private boolean hasLiveTrackingCandidate(TrackingState state, Proxy except, long now) {
        for (Proxy o : proxies) {
            if (o == except || o.released || o.failed || !o.trackingCandidate) continue;
            if ((o.landscape ? landscapeState : portraitState) != state) continue;
            if (o.target == null || !o.target.isValid()) continue;
            if (o.lastRenderNanos != 0L && now - o.lastRenderNanos > SOURCE_IDLE_NANOS) continue;
            return true;
        }
        return false;
    }

    private void releaseProxy(Proxy q) {
        if (q == null || q.released) return;
        long now = System.nanoTime();
        q.released = true;
        SurfaceTexture pst = q.surfaceTexture;
        Surface ps = q.surface;
        log("proxy released target=" + q.target + " failed=" + q.failed);
        if (q.published) {
            ProxyReleaseListener l = releaseListener;
            if (l != null) {
                try {
                    l.onProxyReleased(q);
                } catch (Throwable t) {
                    log("release listener failed: " + t);
                }
            }
        }
        if (pst != null) INTERNAL_TEXTURES.remove(pst);
        releaseFromState(landscapeState, q, now);
        releaseFromState(portraitState, q, now);
        q.isSource = false;
        try {
            if (display != null && dummySurface != null && context != null) {
                EGL14.eglMakeCurrent(display, dummySurface, dummySurface, context);
            }
            if (q.eglSurface != null && display != null) {
                EGL14.eglDestroySurface(display, q.eglSurface);
                q.eglSurface = null;
            }
            if (q.texId != 0) {
                deleteTexScratch[0] = q.texId;
                GLES20.glDeleteTextures(1, deleteTexScratch, 0);
                q.texId = 0;
            }
            if (ps != null) {
                ps.release();
            }
            if (pst != null) {
                pst.setOnFrameAvailableListener((SurfaceTexture.OnFrameAvailableListener) null);
                pst.release();
            }
            q.surface = null;
            q.surfaceTexture = null;
        } catch (Throwable t) {
            log("releaseProxy failed: " + t);
        }
    }

    private void render(Proxy p) {
        if (p == null || p.released || p.failed || initFailed) return;
        SurfaceTexture pst = p.surfaceTexture;
        if (pst == null) return;
        long now = System.nanoTime();
        try {
            pst.updateTexImage();
            // Camera sensor timestamp of this frame (System.nanoTime timebase).
            // Kept for the tracker and forwarded to encoder input surfaces so
            // MediaCodec writes sensor PTS instead of GL queue-time jitter.
            long frameStamp = pst.getTimestamp();
            if (p.applyFullMatrix) {
                pst.getTransformMatrix(p.matrix);
            } else {
                System.arraycopy(FLIP_Y_MATRIX, 0, p.matrix, 0, 16);
            }
            int geomW = 0;
            int geomH = 0;
            if (queryBufferSize(pst, bufferSizeScratch)
                    && bufferSizeScratch[0] > 0 && bufferSizeScratch[1] > 0) {
                geomW = bufferSizeScratch[0];
                geomH = bufferSizeScratch[1];
            } else {
                // Hidden getBufferSize() can be blocked or missing on some
                // ROMs. The configured camera/encoder size applied through
                // SurfaceTexture.setDefaultBufferSize is still authoritative
                // and, unlike the target EGL surface, does not depend on the
                // preview View's screen geometry or letterboxing.
                int aw = p.appliedW;
                int ah = p.appliedH;
                if (aw > 0 && ah > 0) {
                    geomW = aw;
                    geomH = ah;
                }
            }
            if (geomW > 0 && geomH > 0) {
                p.bufW = geomW;
                p.bufH = geomH;
                p.aspect = (float) geomW / (float) geomH;
                p.landscape = geomW >= geomH;
            }
            if (!p.loggedGeom) {
                p.loggedGeom = true;
                log("geom fullMatrix=" + p.applyFullMatrix + " encoder=" + p.isEncoder
                        + " buffer=" + p.bufW + "x" + p.bufH
                        + " aspect=" + p.aspect + " matrix=[" + p.matrix[0] + "," + p.matrix[1] + ","
                        + p.matrix[4] + "," + p.matrix[5] + ","
                        + p.matrix[12] + "," + p.matrix[13] + "]");
            }

            if (p.eglSurface == null) {
                if (p.target == null || !p.target.isValid()) return;
                // A previous failure must not be permanent: WhatsApp on a hot
                // camera flip briefly had the new SurfaceTexture's queue
                // already EGL-connected (eglCreateWindowSurface err 0x3003,
                // BufferQueueProducer "already connected (cur=1 req=1)"), and
                // marking the proxy dead left the preview frozen for the whole
                // session. Retry on every frame while the target is alive;
                // logs are throttled to one line per second per proxy.
                EGL14.eglGetError(); // drain any stale error on this thread
                EGLSurface surf = EGL14.eglCreateWindowSurface(display, config, p.target,
                        new int[]{EGL14.EGL_NONE}, 0);
                int err = EGL14.eglGetError();
                if (surf == null || surf == EGL14.EGL_NO_SURFACE) {
                    p.createFailCount++;
                    if (now - p.lastCreateFailLogNanos > 1_000_000_000L) {
                        p.lastCreateFailLogNanos = now;
                        log("eglCreateWindowSurface failed err=0x" + Integer.toHexString(err)
                                + " attempts=" + p.createFailCount
                                + " targetValid=" + p.target.isValid()
                                + " target=" + p.target);
                    }
                    return;
                }
                if (err != EGL14.EGL_SUCCESS) {
                    log("eglCreateWindowSurface ok with err=0x" + Integer.toHexString(err)
                            + " target=" + p.target);
                }
                if (p.createFailCount > 0) {
                    log("eglCreateWindowSurface recovered after " + p.createFailCount
                            + " attempts target=" + p.target);
                    p.createFailCount = 0;
                }
                p.eglSurface = surf;
            }

            if (!EGL14.eglMakeCurrent(display, p.eglSurface, p.eglSurface, context)) {
                int err = EGL14.eglGetError();
                EGL14.eglDestroySurface(display, p.eglSurface);
                p.eglSurface = null;
                p.createFailCount++;
                if (now - p.lastCreateFailLogNanos > 1_000_000_000L) {
                    p.lastCreateFailLogNanos = now;
                    log("eglMakeCurrent failed err=0x" + Integer.toHexString(err)
                            + " attempts=" + p.createFailCount
                            + " target=" + p.target);
                }
                return;
            }

            int[] value = eglValueScratch;
            int w = 1280, h = 720;
            if (EGL14.eglQuerySurface(display, p.eglSurface, EGL14.EGL_WIDTH, value, 0) && value[0] > 0) w = value[0];
            if (EGL14.eglQuerySurface(display, p.eglSurface, EGL14.EGL_HEIGHT, value, 0) && value[0] > 0) h = value[0];
            if (p.bufW <= 0 || p.bufH <= 0) {
                p.bufW = w;
                p.bufH = h;
                p.aspect = (float) w / (float) h;
                p.landscape = w >= h;
            }

            TrackingState ts = p.landscape ? landscapeState : portraitState;
            boolean sourceLive = ts.source != null && !ts.source.failed && !ts.source.released
                    && ts.lastFrameNanos != 0L
                    && now - ts.lastFrameNanos <= SOURCE_IDLE_NANOS;
            boolean idle = ts.source == null || ts.source.failed || ts.source.released
                    || (ts.lastFrameNanos != 0L && now - ts.lastFrameNanos > SOURCE_IDLE_NANOS);
            // The encoder stream is preferred once it is live: it is the exact
            // output that is recorded, so preview-only tracking cannot leave the
            // encoded file with different stabilization than the preview.
            boolean encoderTakeover = p.trackingCandidate && p.isEncoder
                    && ts.source != p && sourceLive && !ts.source.isEncoder;
            if (p.trackingCandidate && ts.source != p && (idle || encoderTakeover)) {
                boolean preserve = (ts.source != null && !ts.source.failed && !ts.source.released)
                        || (ts.lastFrameNanos != 0L && now - ts.lastFrameNanos <= SOURCE_IDLE_NANOS);
                if (ts.source != null) ts.source.isSource = false;
                ts.source = p;
                p.isSource = true;
                if (preserve) ts.handoff(); else ts.clear();
                log("tracking source (" + ts.name + "): " + (preserve ? "handoff" : "fresh")
                        + " buffer " + p.bufW + "x" + p.bufH + " encoder=" + p.isEncoder);
            }
            boolean isSourceFrame = p.isSource && ts.source == p;
            if (isSourceFrame) {
                trackFrame(p, ts, now, frameStamp);
            } else if (idle && ts.known) {
                // The stream that fed this orientation class went silent; do
                // not keep a frozen offset on a stream that is still live.
                ts.known = false;
                ts.s = 0f;
                ts.t = 0f;
                ts.rot = 0f;
            }

            float aspect = p.aspect > 0f ? p.aspect : 1f;
            float useS = 0f;
            float useT = 0f;
            float useRot = 0f;
            float targetZoom = ZOOM_BASE;
            if (ts.known) {
                float gain = strength;
                useS = ts.s * gain;
                useT = ts.t * gain;
                useRot = ts.rot * gain;
                targetZoom = zoomTargetFor(useS, useT, useRot, aspect);
            }
            if (isSourceFrame) {
                ts.updateZoom(targetZoom, now);
            } else if (!ts.known) {
                ts.updateZoom(ZOOM_BASE, now);
            }
            float zoomInv = ts.zoom;
            // While the zoom follower is still closing, scale the applied
            // compensation back along the same ray (s, t, rot together,
            // direction preserved) until the sampled region fits the current
            // crop within COVERAGE_EPS; the trim returns to 1 as it arrives.
            float fit = coverageFit(zoomInv, useS, useT, useRot, aspect, COVERAGE_EPS);
            useS *= fit;
            useT *= fit;
            useRot *= fit;

            GLES20.glViewport(0, 0, w, h);
            GLES20.glClearColor(0f, 0f, 0f, 1f);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);

            GLES20.glUseProgram(program);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, p.texId);
            GLES20.glUniform1i(uniformSampler, 0);
            GLES20.glUniformMatrix4fv(uniformTexMatrix, 1, false, p.matrix, 0);
            GLES20.glUniform1f(uniformZoomInv, zoomInv);
            GLES20.glUniform2f(uniformShift, useS, useT);
            GLES20.glUniform1f(uniformRot, useRot);
            GLES20.glUniform1f(uniformAspect, aspect);

            GLES20.glEnableVertexAttribArray(attribPos);
            GLES20.glVertexAttribPointer(attribPos, 2, GLES20.GL_FLOAT, false, 0, quadBuffer);
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
            GLES20.glDisableVertexAttribArray(attribPos);

            if (p.isEncoder) {
                // MediaCodec uses the buffer timestamp as the video PTS. Without
                // this, the encoder surface stamps each frame with the moment
                // our GL thread calls eglSwapBuffers, so tracking/render
                // scheduling jitter becomes visible cadence judder in the file
                // (measured on 0.4.0: 63/651 frame gaps >=38 ms around a 33 ms
                // mean, while content motion stayed a steady 30 fps). Forward
                // the camera timestamp captured above, keeping it strictly
                // monotonic for MediaCodec. The aligner converts known sensor
                // clocks (monotonic or elapsedRealtime across deep sleep) to
                // the EGL/MediaRecorder monotonic base, anchors vendor-specific
                // clock bases once, and falls back to render time when a stamp
                // is missing or invalid, so other devices cannot recreate the
                // skewed-edit duration bug or a 1 ms-per-frame clamp.
                long pts = p.ptsAligner.align(frameStamp, now,
                        SystemClock.elapsedRealtimeNanos());
                if (!EGLExt.eglPresentationTimeANDROID(display, p.eglSurface, pts)
                        && !p.presentationFailedLogged) {
                    p.presentationFailedLogged = true;
                    log("eglPresentationTimeANDROID failed err=0x"
                            + Integer.toHexString(EGL14.eglGetError())
                            + " target=" + p.target);
                }
            }

            if (EGL14.eglSwapBuffers(display, p.eglSurface)) {
                p.lastRenderNanos = now;
            }
        } catch (Throwable t) {
            // Transient (surface being renegotiated, buffer abandoned on a
            // camera switch): keep the proxy alive and try again on the next
            // frame instead of freezing the stream permanently.
            if (now - p.lastErrorLogNanos > 1_000_000_000L) {
                p.lastErrorLogNanos = now;
                log("render failed (retrying): " + t);
            }
        } finally {
            if (display != null && dummySurface != null) {
                EGL14.eglMakeCurrent(display, dummySurface, dummySurface, context);
            }
        }
    }

    /**
     * Reads SurfaceTexture.getBufferSize() through cached reflection. Marks
     * the path unavailable on the first failure so the caller falls back to
     * the configured buffer size (or the EGL surface size) instead of paying
     * a thrown exception per frame.
     */
    private boolean queryBufferSize(SurfaceTexture st, int[] out) {
        if (bufferSizeReflectFailed) return false;
        try {
            if (getBufferSizeMethod == null) {
                getBufferSizeMethod = SurfaceTexture.class.getMethod("getBufferSize");
            }
            Object size = getBufferSizeMethod.invoke(st);
            if (size == null) return false;
            if (sizeGetWidthMethod == null) {
                Class<?> c = size.getClass();
                sizeGetWidthMethod = c.getMethod("getWidth");
                sizeGetHeightMethod = c.getMethod("getHeight");
            }
            Object wv = sizeGetWidthMethod.invoke(size);
            Object hv = sizeGetHeightMethod.invoke(size);
            if (wv instanceof Integer && hv instanceof Integer) {
                out[0] = (Integer) wv;
                out[1] = (Integer) hv;
                return true;
            }
            return false;
        } catch (Throwable t) {
            bufferSizeReflectFailed = true;
            log("getBufferSize unavailable, using configured/EGL surface size: " + t);
            return false;
        }
    }

    /** Runs on the GL thread right after updateTexImage, before the main draw. */
    private void trackFrame(Proxy p, TrackingState state, long nowNanos, long frameStamp) {
        // Liveness is recorded even when tracking is unavailable, otherwise
        // every candidate proxy would keep re-claiming the source slot.
        state.lastFrameNanos = nowNanos;
        if (trackFbo == 0 || grayProgram == 0) return;
        if (strength <= 0f) return;
        SurfaceTexture st = p.surfaceTexture;
        if (st == null || p.released) return;
        try {
            long glStart = System.nanoTime();
            // Track the whole frame in the natural orientation: 320x180 for
            // landscape buffers and 180x320 for portrait buffers. Portrait
            // video is the dominant use case and the old 16:9 centre crop
            // threw away ~68% of its vertical field, leaving the tracker with
            // only a thin middle band.
            int tw = state.tracker.width();
            int th = state.tracker.height();
            float aspect = p.aspect > 0f ? p.aspect : 1f;
            float targetAspect = (float) tw / (float) th;
            float fx = 1f;
            float fy = 1f;
            if (aspect > targetAspect) {
                fx = targetAspect / aspect;
            } else {
                fy = aspect / targetAspect;
            }
            if (!(fx > 0.02f) || fx > 1f) fx = 1f;
            if (!(fy > 0.02f) || fy > 1f) fy = 1f;
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, trackFbo);
            GLES20.glViewport(0, 0, tw, th);
            GLES20.glUseProgram(grayProgram);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, p.texId);
            GLES20.glUniform1i(grayUniformSampler, 0);
            GLES20.glUniform2f(grayUniformCrop, fx, fy);
            GLES20.glEnableVertexAttribArray(grayAttribPos);
            GLES20.glVertexAttribPointer(grayAttribPos, 2, GLES20.GL_FLOAT, false, 0, quadBuffer);
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
            GLES20.glDisableVertexAttribArray(grayAttribPos);
            int bytes = tw * th * 4;
            readBuffer.rewind();
            GLES20.glReadPixels(0, 0, tw, th,
                    GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, readBuffer);
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
            readBuffer.rewind();
            readBuffer.get(rgbaScratch, 0, bytes);
            byte[] grayScratch = state.portrait ? grayScratchPortrait : grayScratchLandscape;
            toGrayFlipped(rgbaScratch, grayScratch, tw, th);
            long stamp = frameStamp > 0L ? frameStamp : nowNanos;
            long glEnd = System.nanoTime();
            float[] comp = state.tracker.process(grayScratch, stamp, fx, fy);
            long matchEnd = System.nanoTime();
            long glNs = glEnd - glStart;
            long matchNs = matchEnd - glEnd;
            state.glNanosSum += glNs;
            if (glNs > state.glNanosMax) state.glNanosMax = glNs;
            state.matchNanosSum += matchNs;
            if (matchNs > state.matchNanosMax) state.matchNanosMax = matchNs;
            state.perfFrames++;
            if (state.windowStartNanos == 0L) state.windowStartNanos = nowNanos;
            if (comp == null) return;
            state.s = comp[0];
            state.t = comp[1];
            state.rot = comp[2];
            state.aspect = aspect;
            state.known = true;
            if ((++state.logCounter % 90) == 0) {
                int fails = state.tracker.failCount - state.lastFailSeen;
                state.lastFailSeen = state.tracker.failCount;
                int pf = Math.max(state.perfFrames, 1);
                long spanNs = Math.max(nowNanos - state.windowStartNanos, 1L);
                log("comp[" + state.name + "] s=" + state.s + " t=" + state.t + " rot=" + state.rot
                        + " A=" + aspect + " inl=" + state.tracker.lastInliers + "/" + state.tracker.lastBlocks
                        + " sad=" + state.tracker.lastSad + " gain=" + strength + " fails=" + fails
                        + " glUs=" + (state.glNanosSum / pf / 1000L) + "/" + (state.glNanosMax / 1000L)
                        + " mtUs=" + (state.matchNanosSum / pf / 1000L) + "/" + (state.matchNanosMax / 1000L)
                        + " dtUs=" + (spanNs / pf / 1000L));
                state.glNanosSum = 0L;
                state.glNanosMax = 0L;
                state.matchNanosSum = 0L;
                state.matchNanosMax = 0L;
                state.windowStartNanos = 0L;
                state.perfFrames = 0;
            }
        } catch (Throwable t) {
            log("trackFrame failed: " + t);
        } finally {
            // Never leave the tracking FBO bound: the next main draw assumes
            // framebuffer 0 and would otherwise render off-screen.
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        }
    }

    /**
     * Smallest zoomInv that keeps the whole sampled region inside the
     * buffer for the given shift and rotation (aspect-corrected sampling).
     * The rotated sample for a corner of the zoomed view grows by
     * 0.5*zoomInv*(|ca| + |sa|/A) along s and 0.5*zoomInv*(|sa|*A + |ca|)
     * along t, and the shift adds on top; both must stay within +-0.5.
     */
    static float zoomTargetFor(float s, float t, float rot, float aspect) {
        if (!(aspect > 0f)) return ZOOM_BASE;
        float sa = Math.abs((float) Math.sin(rot));
        float ca = Math.abs((float) Math.cos(rot));
        float ds = ca + sa / aspect;
        float dt = sa * aspect + ca;
        float limS = (1f - 2f * Math.abs(s)) / Math.max(ds, 1e-3f);
        float limT = (1f - 2f * Math.abs(t)) / Math.max(dt, 1e-3f);
        float lim = Math.min(limS, limT);
        float target = ZOOM_BASE;
        if (lim < target) target = lim * 0.99f;
        if (target < ZOOM_MIN) target = ZOOM_MIN;
        if (target > ZOOM_BASE) target = ZOOM_BASE;
        return target;
    }

    /**
     * Eased zoom follower, frame-rate independent via dtSec: ZOOM_IN_RATE
     * when the target needs a tighter crop, ZOOM_OUT_RATE when it relaxes.
     */
    static float nextZoom(float current, float target, float dtSec) {
        if (!(current > 0f)) current = ZOOM_BASE;
        if (!(target > 0f)) target = ZOOM_BASE;
        if (!(dtSec > 0f)) dtSec = 1f / 30f;
        if (dtSec > 0.1f) dtSec = 0.1f;
        float rate = target < current ? ZOOM_IN_RATE : ZOOM_OUT_RATE;
        float k = 1f - (float) Math.exp(-rate * dtSec);
        float v = current + k * (target - current);
        if (v > ZOOM_BASE) v = ZOOM_BASE;
        if (v < ZOOM_MIN) v = ZOOM_MIN;
        return v;
    }

    /**
     * Largest f in [0,1] such that sampling with shift (f*s, f*t) and
     * rotation f*rot still covers the whole view at zoomInv z, allowing
     * 2*eps of overshoot in buffer units. Bisection: the feasible set is
     * an interval starting at 0 because both extents grow with f.
     */
    static float coverageFit(float z, float s, float t, float rot, float aspect, float eps) {
        if (!(aspect > 0f)) return 1f;
        // No trim at all when full compensation already fits: the bisection
        // would otherwise return 1 - 2^-14 and shave the motion slightly.
        float sa1 = Math.abs((float) Math.sin(rot));
        float ca1 = Math.abs((float) Math.cos(rot));
        if (z * (ca1 + sa1 / aspect) + 2f * Math.abs(s) - 1f <= 2f * eps
                && z * (sa1 * aspect + ca1) + 2f * Math.abs(t) - 1f <= 2f * eps) {
            return 1f;
        }
        float lo = 0f, hi = 1f;
        for (int it = 0; it < 14; it++) {
            float f = 0.5f * (lo + hi);
            float r = rot * f;
            float sa = Math.abs((float) Math.sin(r));
            float ca = Math.abs((float) Math.cos(r));
            float ds = ca + sa / aspect;
            float dt = sa * aspect + ca;
            float eS = z * ds + 2f * Math.abs(s * f) - 1f;
            float eT = z * dt + 2f * Math.abs(t * f) - 1f;
            if (eS <= 2f * eps && eT <= 2f * eps) lo = f; else hi = f;
        }
        return lo;
    }

    private static void toGrayFlipped(byte[] rgba, byte[] gray, int w, int h) {
        int srcStride = w * 4;
        for (int y = 0; y < h; y++) {
            int src = (h - 1 - y) * srcStride;
            int dst = y * w;
            for (int x = 0; x < w; x++) {
                gray[dst + x] = rgba[src];
                src += 4;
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

        // Preferred config is RGBA8888 + RECORDABLE_ANDROID (required by most
        // encoder input surfaces). Some OEM EGL drivers reject alpha or the
        // recordable flag on the first match; fall back instead of disabling
        // stabilization completely on those phones.
        int[][] configAttempts = {
                {
                        EGL14.EGL_RED_SIZE, 8,
                        EGL14.EGL_GREEN_SIZE, 8,
                        EGL14.EGL_BLUE_SIZE, 8,
                        EGL14.EGL_ALPHA_SIZE, 8,
                        EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                        EGL_RECORDABLE_ANDROID, 1,
                        EGL14.EGL_NONE
                },
                {
                        EGL14.EGL_RED_SIZE, 8,
                        EGL14.EGL_GREEN_SIZE, 8,
                        EGL14.EGL_BLUE_SIZE, 8,
                        EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                        EGL14.EGL_SURFACE_TYPE,
                        EGL14.EGL_WINDOW_BIT | EGL14.EGL_PBUFFER_BIT,
                        EGL_RECORDABLE_ANDROID, 1,
                        EGL14.EGL_NONE
                },
                {
                        EGL14.EGL_RED_SIZE, 8,
                        EGL14.EGL_GREEN_SIZE, 8,
                        EGL14.EGL_BLUE_SIZE, 8,
                        EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                        EGL14.EGL_SURFACE_TYPE,
                        EGL14.EGL_WINDOW_BIT | EGL14.EGL_PBUFFER_BIT,
                        EGL14.EGL_NONE
                },
                {
                        EGL14.EGL_RED_SIZE, 5,
                        EGL14.EGL_GREEN_SIZE, 6,
                        EGL14.EGL_BLUE_SIZE, 5,
                        EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                        EGL14.EGL_SURFACE_TYPE,
                        EGL14.EGL_WINDOW_BIT | EGL14.EGL_PBUFFER_BIT,
                        EGL14.EGL_NONE
                }
        };
        EGLConfig[] configs = new EGLConfig[1];
        int[] numConfigs = new int[1];
        config = null;
        for (int i = 0; i < configAttempts.length; i++) {
            EGL14.eglGetError(); // drain stale error from a failed attempt
            if (EGL14.eglChooseConfig(display, configAttempts[i], 0,
                    configs, 0, configs.length, numConfigs, 0)
                    && numConfigs[0] >= 1) {
                config = configs[0];
                if (i > 0) log("EGL config fallback level " + i);
                break;
            }
        }
        if (config == null) {
            throw new IllegalStateException("no EGL config");
        }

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
        quadBuffer = ByteBuffer.allocateDirect(quad.length * 4)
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
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, MAX_TRACK_DIM, MAX_TRACK_DIM,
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
            // vUv is GL style (y up); raw camera texture coords are s right,
            // t down, so raw = (vUv.x, 1 - vUv.y). Centre-crop to the active
            // tracker's aspect (320x180 or 180x320) with uCrop = fractions of
            // the buffer covered, so pixels are square in both orientations.
            String grayFragment =
                    "#extension GL_OES_EGL_image_external : require\n" +
                    "precision mediump float;\n" +
                    "varying vec2 vUv;\n" +
                    "uniform samplerExternalOES uSampler;\n" +
                    "uniform vec2 uCrop;\n" +
                    "void main() {\n" +
                    "  vec2 raw = vec2(vUv.x, 1.0 - vUv.y);\n" +
                    "  vec2 tc = 0.5 + (raw - 0.5) * uCrop;\n" +
                    "  float l = dot(texture2D(uSampler, tc).rgb, vec3(0.299, 0.587, 0.114));\n" +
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
                grayProgram = 0;
                return;
            }
            grayAttribPos = GLES20.glGetAttribLocation(grayProgram, "aPos");
            grayUniformSampler = GLES20.glGetUniformLocation(grayProgram, "uSampler");
            grayUniformCrop = GLES20.glGetUniformLocation(grayProgram, "uCrop");
            int maxBytes = MAX_TRACK_DIM * MAX_TRACK_DIM * 4;
            readBuffer = ByteBuffer.allocateDirect(maxBytes)
                    .order(java.nio.ByteOrder.nativeOrder());
            rgbaScratch = new byte[maxBytes];
            grayScratchLandscape = new byte[MotionTracker.LANDSCAPE_W * MotionTracker.LANDSCAPE_H];
            grayScratchPortrait = new byte[MotionTracker.PORTRAIT_W * MotionTracker.PORTRAIT_H];
            log("tracking initialized (landscape 320x180, portrait 180x320)");
        } catch (Throwable t) {
            log("initTracking failed: " + t);
            trackFbo = 0;
            grayProgram = 0;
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

        // Zoom around the view centre, map to buffer coords, undo the
        // tracked rotation with aspect correction, then translate. The
        // final clamp only bites if the zoom lagged a sudden shake step.
        String fragmentShader =
                "#extension GL_OES_EGL_image_external : require\n" +
                "precision mediump float;\n" +
                "varying vec2 vUv;\n" +
                "uniform samplerExternalOES uSampler;\n" +
                "uniform mat4 uTexMatrix;\n" +
                "uniform float uZoomInv;\n" +
                "uniform vec2 uShift;\n" +
                "uniform float uRot;\n" +
                "uniform float uAspect;\n" +
                "void main() {\n" +
                "  vec2 uv = (vUv - 0.5) * uZoomInv + 0.5;\n" +
                "  vec4 tcm = uTexMatrix * vec4(uv, 0.0, 1.0);\n" +
                "  vec2 tc = tcm.xy;\n" +
                "  float A = max(uAspect, 0.01);\n" +
                "  vec2 q = vec2((tc.x - 0.5) * A, tc.y - 0.5);\n" +
                "  float ca = cos(uRot);\n" +
                "  float sa = sin(uRot);\n" +
                "  q = vec2(ca * q.x - sa * q.y, sa * q.x + ca * q.y);\n" +
                "  tc = vec2(0.5 + q.x / A, 0.5 + q.y) + uShift;\n" +
                "  tc = clamp(tc, 0.001, 0.999);\n" +
                "  gl_FragColor = texture2D(uSampler, tc);\n" +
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
        uniformRot = GLES20.glGetUniformLocation(program, "uRot");
        uniformAspect = GLES20.glGetUniformLocation(program, "uAspect");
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
