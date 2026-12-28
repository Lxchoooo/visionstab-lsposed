package com.visionstab.module;

import android.hardware.camera2.params.OutputConfiguration;
import android.hardware.camera2.params.SessionConfiguration;
import android.graphics.ImageFormat;
import android.graphics.SurfaceTexture;
import android.media.ImageReader;
import android.media.MediaCodec;
import android.media.MediaRecorder;
import android.view.Surface;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XSharedPreferences;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * VisionStab LSPosed module (phase 2).
 *
 * Strategy: intercept Camera2 at the two points every app (including
 * CameraX, which sits on top of Camera2) must pass through:
 *   1. CaptureRequest.Builder.addTarget/removeTarget  -> targets become proxies
 *   2. CameraDeviceImpl.createCaptureSession*         -> session outputs become proxies
 * Frames produced by the HAL into a proxy SurfaceTexture are rendered by
 * GlProxyRenderer into the app's original Surface with the stabilization
 * transform applied. Streams whose format cannot be rendered through EGL
 * (JPEG / plain YUV ImageReader stills) are passed through untouched.
 *
 * The module is scoped per app in the LSPosed manager; inside the module UI
 * an on/off switch (shared preference "enabled", read through LSPosed's
 * XSharedPreferences) decides whether new camera surfaces are proxied.
 * Surfaces already proxied keep running until their camera session ends.
 */
public class MainHook implements IXposedHookLoadPackage {

    private static final String TAG = "VisionStab";
    static final String MODULE_PKG = "com.visionstab.module";
    static final String PREFS_NAME = "visionstab";
    static final String KEY_ENABLED = "enabled";
    static final String KEY_STRENGTH = "strength";

    private GlProxyRenderer renderer;
    private String currentPackage = "";
    private boolean disabledLogged;
    private boolean prefUnreadableLogged;
    /** Compensation gain 0..1 from the last prefs read, applied to new proxies. */
    private float pendingStrength = 1f;
    private final Map<Surface, Surface> origToProxy =
            Collections.synchronizedMap(new IdentityHashMap<>());
    private final Map<Surface, Surface> proxyToOrig =
            Collections.synchronizedMap(new IdentityHashMap<>());
    private final Map<Surface, GlProxyRenderer.Proxy> origProxyObj =
            Collections.synchronizedMap(new IdentityHashMap<>());
    private final Set<Surface> passthrough =
            Collections.newSetFromMap(Collections.synchronizedMap(new IdentityHashMap<>()));
    private final Map<Surface, Integer> surfaceFormatCache =
            Collections.synchronizedMap(new IdentityHashMap<>());
    private final Map<Surface, Boolean> previewCache =
            Collections.synchronizedMap(new IdentityHashMap<>());
    private final Map<Surface, Boolean> encoderCache =
            Collections.synchronizedMap(new IdentityHashMap<>());
    private boolean surfaceUtilsFailLogged;
    // Default buffer size per original Surface, learned from
    // SurfaceTexture.setDefaultBufferSize / MediaRecorder.setVideoSize /
    // OutputConfiguration sizes. Critical: a proxy SurfaceTexture with a
    // 0x0 default size makes the HAL pick wrong stream sizes and makes
    // getTransformMatrix produce a bogus rotation/scale.
    private final Map<Surface, int[]> surfaceSizes =
            Collections.synchronizedMap(new IdentityHashMap<>());
    private final Map<SurfaceTexture, Surface> textureToSurface =
            Collections.synchronizedMap(new IdentityHashMap<>());
    private final Map<Object, int[]> recorderSizes =
            Collections.synchronizedMap(new IdentityHashMap<>());

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) throws Throwable {
        // Universal: no package whitelist. LSPosed scope selection in the
        // manager decides which apps get injection; hooks only fire when
        // camera APIs are actually used. Skip system_server and ourselves.
        if ("android".equals(lpparam.packageName)
                || "com.visionstab.module".equals(lpparam.packageName)) {
            return;
        }
        currentPackage = lpparam.packageName;
        log("loaded into " + lpparam.packageName);

        ClassLoader cl = lpparam.classLoader;

        // 1) CaptureRequest.Builder.addTarget / removeTarget
        try {
            Class<?> builderCls = XposedHelpers.findClass(
                    "android.hardware.camera2.CaptureRequest$Builder", cl);
            XC_MethodHook surfaceSwap = new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                    if (param.args.length > 0 && param.args[0] instanceof Surface) {
                        try {
                            param.args[0] = proxyFor((Surface) param.args[0]);
                        } catch (Throwable t) {
                            log("builder hook proxy failed, keeping original: " + t);
                        }
                    }
                }
            };
            XposedBridge.hookAllMethods(builderCls, "addTarget", surfaceSwap);
            XposedBridge.hookAllMethods(builderCls, "removeTarget", surfaceSwap);
            log("builder hooks installed");
        } catch (Throwable t) {
            log("builder hook failed: " + t);
        }

        // 1a) Track each Surface's default buffer size so proxies can be
        // created with the same size (see surfaceSizes comment).
        try {
            Class<?> stCls = XposedHelpers.findClass("android.graphics.SurfaceTexture", cl);
            XposedBridge.hookAllMethods(stCls, "setDefaultBufferSize", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                    Surface s = textureToSurface.get((SurfaceTexture) param.thisObject);
                    if (s != null && param.args.length >= 2
                            && param.args[0] instanceof Integer && param.args[1] instanceof Integer) {
                        surfaceSizes.put(s, new int[]{(Integer) param.args[0], (Integer) param.args[1]});
                    }
                }
            });
            XposedBridge.hookAllConstructors(Surface.class, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                    if (param.args.length >= 1 && param.args[0] instanceof SurfaceTexture) {
                        SurfaceTexture tex = (SurfaceTexture) param.args[0];
                        Surface surf = (Surface) param.thisObject;
                        textureToSurface.put(tex, surf);
                        log("diag new Surface from " + tex + " -> " + surf
                                + " thread=" + Thread.currentThread().getName());
                        try {
                            Field wf = SurfaceTexture.class.getDeclaredField("mDefaultWidth");
                            Field hf = SurfaceTexture.class.getDeclaredField("mDefaultHeight");
                            wf.setAccessible(true);
                            hf.setAccessible(true);
                            int w = wf.getInt(tex);
                            int h = hf.getInt(tex);
                            if (w > 0 && h > 0) surfaceSizes.put(surf, new int[]{w, h});
                        } catch (Throwable ignored) {
                        }
                    }
                }
            });
            log("surface size tracking installed");
        } catch (Throwable t) {
            log("surface size tracking failed: " + t);
        }

        try {
            Class<?> recCls = XposedHelpers.findClass("android.media.MediaRecorder", cl);
            XposedBridge.hookAllMethods(recCls, "setVideoSize", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                    if (param.args.length >= 2
                            && param.args[0] instanceof Integer && param.args[1] instanceof Integer) {
                        recorderSizes.put(param.thisObject,
                                new int[]{(Integer) param.args[0], (Integer) param.args[1]});
                    }
                }
            });
            XposedBridge.hookAllMethods(recCls, "getSurface", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                    Object result = param.getResult();
                    int[] sz = recorderSizes.get(param.thisObject);
                    if (result instanceof Surface && sz != null) {
                        surfaceSizes.put((Surface) result, sz);
                    }
                    if (result instanceof Surface) {
                        log("encoder surface (MediaRecorder) created");
                    }
                }
            });
            log("recorder size tracking installed");
        } catch (Throwable t) {
            log("recorder size tracking failed: " + t);
        }

        try {
            Class<?> codecCls = XposedHelpers.findClass("android.media.MediaCodec", cl);
            XposedBridge.hookAllMethods(codecCls, "createInputSurface", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                    Object result = param.getResult();
                    if (result instanceof Surface) {
                        log("encoder surface (MediaCodec) created");
                    }
                }
            });
            log("MediaCodec encoder hook installed");
        } catch (Throwable t) {
            log("MediaCodec hook failed: " + t);
        }

        // 1b) ImageReader surfaces (YUV/JPEG stills and analysis) must never
        // be substituted: a SurfaceTexture proxy negotiates RGBA and the
        // app crashes on format mismatch. Mark them passthrough at creation.
        try {
            Class<?> readerCls = XposedHelpers.findClass("android.media.ImageReader", cl);
            XposedBridge.hookAllMethods(readerCls, "newInstance", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                    Object reader = param.getResult();
                    if (reader == null) return;
                    try {
                        Field f = reader.getClass().getDeclaredField("mSurface");
                        f.setAccessible(true);
                        Object s = f.get(reader);
                        if (s instanceof Surface) {
                            passthrough.add((Surface) s);
                            log("ImageReader surface marked passthrough");
                        }
                    } catch (Throwable t) {
                        log("ImageReader mark failed: " + t);
                    }
                }
            });
            XposedBridge.hookAllMethods(readerCls, "getSurface", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                    Object result = param.getResult();
                    if (result instanceof Surface) {
                        passthrough.add((Surface) result);
                        log("ImageReader getSurface marked passthrough");
                    }
                }
            });
            log("ImageReader hook installed");
        } catch (Throwable t) {
            log("ImageReader hook failed: " + t);
        }

        // 2) CameraDeviceImpl.createCaptureSession* (all overloads)
        try {
            Class<?> implCls = XposedHelpers.findClass(
                    "android.hardware.camera2.impl.CameraDeviceImpl", cl);
            XC_MethodHook sessionHook = new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                    log("session hook: " + param.method.getName());
                    for (int i = 0; i < param.args.length; i++) {
                        Object arg = param.args[i];
                        if (arg instanceof List) {
                            try {
                                param.args[i] = rewireList((List<?>) arg);
                            } catch (Throwable t) {
                                log("session list rewire failed: " + t);
                            }
                        } else if (arg instanceof SessionConfiguration) {
                            processSessionArg(arg);
                        }
                    }
                }
            };
            XposedBridge.hookAllMethods(implCls, "createCaptureSession", sessionHook);
            XposedBridge.hookAllMethods(implCls, "createCaptureSessionByOutputConfigurations", sessionHook);
            XposedBridge.hookAllMethods(implCls, "createCustomCaptureSession", sessionHook);
            // High-speed (slow-motion) and reprocessable (YUV round-trip) sessions.
            XposedBridge.hookAllMethods(implCls, "createConstrainedHighSpeedCaptureSession", sessionHook);
            XposedBridge.hookAllMethods(implCls, "createReprocessableCaptureSession", sessionHook);
            XposedBridge.hookAllMethods(implCls, "createReprocessableCaptureSessionByConfigurations", sessionHook);
            log("session hooks installed");
        } catch (Throwable t) {
            log("session hook failed: " + t);
        }

        // 3) DIAG (temporary, 0.3.3): who connects a window surface, and when
        // the app releases its SurfaceTexture/Surface between camera sessions.
        try {
            Class<?> egl14 = XposedHelpers.findClass("android.opengl.EGL14", cl);
            XposedBridge.hookAllMethods(egl14, "eglCreateWindowSurface", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        if (param.args.length >= 3 && param.args[2] instanceof Surface) {
                            Thread th = Thread.currentThread();
                            if ("VisionStabGL".equals(th.getName())) return;
                            StringBuilder sb = new StringBuilder("diag app eglCreateWindowSurface win=")
                                    .append(param.args[2])
                                    .append(" thread=").append(th.getName());
                            StackTraceElement[] st = th.getStackTrace();
                            for (int i = 0; i < Math.min(st.length, 8); i++) {
                                sb.append(" <- ").append(st[i].getClassName())
                                        .append('.').append(st[i].getMethodName())
                                        .append(':').append(st[i].getLineNumber());
                            }
                            log(sb.toString());
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
            log("diag egl hook installed");
        } catch (Throwable t) {
            log("diag egl hook failed: " + t);
        }
        try {
            Class<?> stCls = XposedHelpers.findClass("android.graphics.SurfaceTexture", cl);
            XposedBridge.hookAllMethods(stCls, "release", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        log("diag st.release " + param.thisObject
                                + " thread=" + Thread.currentThread().getName());
                    } catch (Throwable ignored) {
                    }
                }
            });
            XposedBridge.hookAllMethods(Surface.class, "release", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        log("diag surface.release " + param.thisObject
                                + " thread=" + Thread.currentThread().getName());
                    } catch (Throwable ignored) {
                    }
                }
            });
            log("diag release hooks installed");
        } catch (Throwable t) {
            log("diag release hooks failed: " + t);
        }
    }

    private void processSessionArg(Object arg) {
        try {
            if (arg instanceof SessionConfiguration) {
                List<OutputConfiguration> outputs =
                        ((SessionConfiguration) arg).getOutputConfigurations();
                for (OutputConfiguration oc : outputs) {
                    processOutputConfiguration(oc);
                }
            }
        } catch (Throwable t) {
            log("processSessionArg failed: " + t);
        }
    }

    /**
     * Returns a new list with every Surface replaced by its proxy. The
     * caller's list is left untouched: apps cache the surface list and
     * replay it when switching cameras or retrying a failed session, and a
     * mutated list would hand our own proxies back on the next call.
     */
    private List<Object> rewireList(List<?> src) {
        List<Object> copy = new java.util.ArrayList<>(src.size());
        for (Object e : src) {
            if (e instanceof Surface) {
                copy.add(proxyFor((Surface) e));
            } else {
                if (e instanceof OutputConfiguration) {
                    processOutputConfiguration((OutputConfiguration) e);
                }
                copy.add(e);
            }
        }
        return copy;
    }

    private void processOutputConfiguration(OutputConfiguration oc) {
        try {
            List<Surface> surfaces = ocSurfaces(oc);
            if (surfaces.isEmpty()) return;
            int format = queryFormat(oc);
            boolean passthroughFormat =
                    format == ImageFormat.JPEG || format == ImageFormat.YUV_420_888;
            for (int i = 0; i < surfaces.size(); i++) {
                Surface orig = surfaces.get(i);
                if (orig == null) continue;
                if (passthroughFormat) {
                    passthrough.add(orig);
                    surfaces.set(i, orig);
                } else {
                    surfaces.set(i, proxyFor(orig, ocWidth(oc), ocHeight(oc)));
                }
            }
            if (passthroughFormat) log("passthrough stream format=" + format);
        } catch (Throwable t) {
            log("processOutputConfiguration failed: " + t);
        }
    }

    /**
     * Android 14 OutputConfiguration stores surfaces in an ArrayList field
     * named "mSurfaces" (there is no single "mSurface" field anymore).
     * Mutating that list in place is how the session gets proxy surfaces.
     */
    private List<Surface> ocSurfaces(OutputConfiguration oc) throws Exception {
        try {
            Field f = oc.getClass().getDeclaredField("mSurfaces");
            f.setAccessible(true);
            Object v = f.get(oc);
            if (v instanceof List) {
                @SuppressWarnings("unchecked")
                List<Surface> l = (List<Surface>) v;
                return l;
            }
        } catch (NoSuchFieldException ignored) {
        }
        List<Surface> l = new java.util.ArrayList<>();
        Surface s = oc.getSurface();
        if (s != null) l.add(s);
        return l;
    }

    private int querySurfaceFormat(Surface surface) {
        Integer cached = surfaceFormatCache.get(surface);
        if (cached != null) return cached;
        int format = -1;
        try {
            Class<?> su = XposedHelpers.findClass(
                    "android.hardware.camera2.utils.SurfaceUtils", MainHook.class.getClassLoader());
            Object v = XposedHelpers.callStaticMethod(su, "getSurfaceFormat", surface);
            if (v instanceof Integer) format = (Integer) v;
        } catch (Throwable t) {
            logSurfaceUtilsFail(t);
        }
        surfaceFormatCache.put(surface, format);
        return format;
    }

    private boolean queryIsSurfaceForPreview(Surface surface) {
        Boolean cached = previewCache.get(surface);
        if (cached != null) return cached;
        boolean result = false;
        try {
            Class<?> su = XposedHelpers.findClass(
                    "android.hardware.camera2.utils.SurfaceUtils", MainHook.class.getClassLoader());
            Object v = XposedHelpers.callStaticMethod(su, "isSurfaceForPreview", surface);
            if (v instanceof Boolean) result = (Boolean) v;
        } catch (Throwable t) {
            logSurfaceUtilsFail(t);
        }
        previewCache.put(surface, result);
        return result;
    }

    private boolean queryIsHwVideoEncoder(Surface surface) {
        Boolean cached = encoderCache.get(surface);
        if (cached != null) return cached;
        boolean result = false;
        try {
            Class<?> su = XposedHelpers.findClass(
                    "android.hardware.camera2.utils.SurfaceUtils", MainHook.class.getClassLoader());
            Object v = XposedHelpers.callStaticMethod(su, "isSurfaceForHwVideoEncoder", surface);
            if (v instanceof Boolean) result = (Boolean) v;
        } catch (Throwable t) {
            logSurfaceUtilsFail(t);
        }
        encoderCache.put(surface, result);
        return result;
    }

    private void logSurfaceUtilsFail(Throwable t) {
        if (!surfaceUtilsFailLogged) {
            surfaceUtilsFailLogged = true;
            log("SurfaceUtils query failed: " + t);
        }
    }

    private int ocWidth(OutputConfiguration oc) {
        try {
            Field f = oc.getClass().getDeclaredField("mConfiguredSize");
            f.setAccessible(true);
            Object v = f.get(oc);
            if (v instanceof android.util.Size) return ((android.util.Size) v).getWidth();
        } catch (Throwable ignored) {
        }
        return 0;
    }

    private int ocHeight(OutputConfiguration oc) {
        try {
            Field f = oc.getClass().getDeclaredField("mConfiguredSize");
            f.setAccessible(true);
            Object v = f.get(oc);
            if (v instanceof android.util.Size) return ((android.util.Size) v).getHeight();
        } catch (Throwable ignored) {
        }
        return 0;
    }

    private int queryFormat(OutputConfiguration oc) {
        try {
            Field f = oc.getClass().getDeclaredField("mConfiguredFormat");
            f.setAccessible(true);
            Object v = f.get(oc);
            if (v instanceof Integer && (Integer) v != 0) return (Integer) v;
        } catch (Throwable ignored) {
        }
        for (String name : new String[]{"getFormat", "getSurfaceFormat"}) {
            try {
                Method m = oc.getClass().getMethod(name);
                Object v = m.invoke(oc);
                if (v instanceof Integer) return (Integer) v;
            } catch (Throwable ignored) {
            }
        }
        return -1;
    }

    private boolean isSurfaceTextureBacked(Surface surface) {
        synchronized (textureToSurface) {
            return textureToSurface.containsValue(surface);
        }
    }

    private Surface proxyFor(Surface original) {
        return proxyFor(original, 0, 0);
    }

    private void applySize(GlProxyRenderer.Proxy proxy, Surface original, int widthHint, int heightHint) {
        // Size priority depends on stream type:
        // - Preview streams: the OutputConfiguration size IS the stream
        //   buffer size the HAL will deliver (may be portrait while the
        //   SurfaceTexture registry holds the landscape sensor size).
        // - Other streams: ask the producer (registry, then SurfaceUtils).
        int w = 0;
        int h = 0;
        int[] sz = surfaceSizes.get(original);
        boolean preview = queryIsSurfaceForPreview(original);
        if (preview && widthHint > 0 && heightHint > 0) {
            w = widthHint;
            h = heightHint;
        } else if (sz != null) {
            w = sz[0];
            h = sz[1];
        }
        if (w <= 0 || h <= 0) {
            try {
                Class<?> su = XposedHelpers.findClass(
                        "android.hardware.camera2.utils.SurfaceUtils", MainHook.class.getClassLoader());
                Object szObj = XposedHelpers.callStaticMethod(su, "getSurfaceSize", original);
                if (szObj instanceof android.util.Size) {
                    w = ((android.util.Size) szObj).getWidth();
                    h = ((android.util.Size) szObj).getHeight();
                }
            } catch (Throwable t) {
                logSurfaceUtilsFail(t);
            }
        }
        if (w <= 0 || h <= 0) {
            w = widthHint;
            h = heightHint;
        }
        // addTarget fires for every CaptureRequest; only touch the proxy
        // SurfaceTexture when the resolved stream size actually changed.
        if (w <= 0 || h <= 0 || (w == proxy.appliedW && h == proxy.appliedH)) return;
        log("applySize " + w + "x" + h + " hint=" + widthHint + "x" + heightHint
                + " registry=" + (sz != null ? sz[0] + "x" + sz[1] : "none")
                + " preview=" + preview);
        if (proxy.surfaceTexture != null) {
            try {
                proxy.surfaceTexture.setDefaultBufferSize(w, h);
                proxy.appliedW = w;
                proxy.appliedH = h;
            } catch (Throwable t) {
                log("setDefaultBufferSize failed: " + t);
            }
        }
    }

    /**
     * Reads the module's enabled switch and strength. The module UI stores
     * them in a world-readable preference (LSPosed new XSharedPreferences:
     * the module declares the xposedsharedprefs meta-data). Any failure
     * falls back to enabled/100% so a missing or old UI never silently
     * disables stabilization. Side effect: caches the strength for the
     * proxy being created.
     */
    private boolean moduleEnabled() {
        pendingStrength = 1f;
        try {
            XSharedPreferences pref = new XSharedPreferences(MODULE_PKG, PREFS_NAME);
            if (!pref.getFile().canRead()) {
                if (!prefUnreadableLogged) {
                    prefUnreadableLogged = true;
                    log("module prefs not readable, staying enabled");
                }
                return true;
            }
            pref.reload();
            int s = pref.getInt(KEY_STRENGTH, 100);
            if (s < 0) s = 0;
            if (s > 100) s = 100;
            pendingStrength = s / 100f;
            return pref.getBoolean(KEY_ENABLED, true);
        } catch (Throwable t) {
            return true;
        }
    }

    private Surface proxyFor(Surface original, int widthHint, int heightHint) {
        if (original == null || !original.isValid()) return original;
        // Idempotence: lists are copied and OutputConfigurations are reused
        // by apps across sessions (camera switch, retry), so this can be
        // handed one of our own proxies. Return it as is; wrapping a second
        // proxy around it would turn the session into a nested chain.
        if (proxyToOrig.containsKey(original)) return original;
        // A surface that was already swapped keeps its proxy for the whole
        // session, even after the module is switched off, so addTarget and
        // removeTarget stay consistent.
        synchronized (origToProxy) {
            Surface existing = origToProxy.get(original);
            if (existing != null) {
                GlProxyRenderer.Proxy existingProxy = origProxyObj.get(original);
                if (existingProxy != null) applySize(existingProxy, original, widthHint, heightHint);
                return existing;
            }
        }
        if (!moduleEnabled()) {
            if (!disabledLogged) {
                disabledLogged = true;
                log("disabled in module settings, passing new surfaces through");
            }
            return original;
        }
        synchronized (passthrough) {
            if (passthrough.contains(original)) return original;
        }
        int surfaceFormat = querySurfaceFormat(original);
        if (surfaceFormat == ImageFormat.JPEG || surfaceFormat == ImageFormat.YUV_420_888
                || surfaceFormat == 842094169 || surfaceFormat == 37 || surfaceFormat == 38) {
            passthrough.add(original);
            log("passthrough stream surfaceFormat=" + surfaceFormat);
            return original;
        }
        boolean encoder = queryIsHwVideoEncoder(original);
        boolean preview = queryIsSurfaceForPreview(original);
        log("stream classify preview=" + preview
                + " encoder=" + encoder
                + " stBacked=" + isSurfaceTextureBacked(original)
                + " surfaceFormat=" + surfaceFormat);
        if (renderer == null) {
            renderer = new GlProxyRenderer();
            renderer.setReleaseListener(this::onProxyReleased);
        }
        renderer.setStrength(pendingStrength);
        // TikTok's preview consumer expects raw buffer orientation:
        // flip-Y-only copy (no view rotation) for that app only.
        boolean tikTok = "com.zhiliaoapp.musically".equals(currentPackage);
        // Encoder (recording) streams: buffer-to-buffer flip-Y only, so
        // encoded frames keep sensor orientation. Display streams: full
        // transform matrix. TikTok preview behaves like encoder streams.
        boolean fullMatrix = !tikTok && !encoder;
        // Preview and encoder streams may feed a tracker; the renderer picks
        // one live source per buffer orientation class on the GL thread.
        boolean trackingCandidate = tikTok || preview || encoder;
        GlProxyRenderer.Proxy proxy = renderer.createProxy(original, fullMatrix, trackingCandidate);
        if (proxy == null) {
            log("could not create proxy, passing through");
            return original;
        }
        applySize(proxy, original, widthHint, heightHint);
        synchronized (origToProxy) {
            origToProxy.put(original, proxy.surface);
            proxyToOrig.put(proxy.surface, original);
            origProxyObj.put(original, proxy);
        }
        log("proxy created for target surface fullMatrix=" + proxy.applyFullMatrix
                + " trackingCandidate=" + trackingCandidate
                + " target=" + original + " proxy=" + proxy.surface);
        return proxy.surface;
    }

    /** GL thread callback: forget every mapping that pointed at this proxy. */
    private void onProxyReleased(GlProxyRenderer.Proxy proxy) {
        Surface orig = proxy.target;
        synchronized (origToProxy) {
            Surface ps = proxy.surface;
            if (orig != null && origProxyObj.get(orig) == proxy) {
                origToProxy.remove(orig);
                origProxyObj.remove(orig);
            }
            if (ps != null) {
                Surface mapped = proxyToOrig.remove(ps);
                if (mapped != null && origProxyObj.get(mapped) == proxy) {
                    origProxyObj.remove(mapped);
                    origToProxy.remove(mapped);
                }
            }
        }
        if (orig != null) {
            // Per-surface caches of a camera session whose output is gone.
            surfaceFormatCache.remove(orig);
            previewCache.remove(orig);
            encoderCache.remove(orig);
            surfaceSizes.remove(orig);
            passthrough.remove(orig);
            synchronized (textureToSurface) {
                java.util.Iterator<Map.Entry<SurfaceTexture, Surface>> it =
                        textureToSurface.entrySet().iterator();
                while (it.hasNext()) {
                    if (it.next().getValue() == orig) it.remove();
                }
            }
        }
    }

    private void log(String msg) {
        XposedBridge.log(TAG + ": " + msg);
    }
}
