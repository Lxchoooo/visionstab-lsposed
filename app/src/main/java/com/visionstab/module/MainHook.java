package com.visionstab.module;

import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.ImageFormat;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.InputConfiguration;
import android.hardware.camera2.params.OutputConfiguration;
import android.hardware.camera2.params.SessionConfiguration;
import android.media.ImageReader;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaRecorder;
import android.os.Build;
import android.view.Surface;
import android.view.SurfaceHolder;

import java.lang.ref.WeakReference;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface;


/**
 * VisionStab LSPosed module.
 *
 * Strategy: intercept Camera2 at the two points every app (including
 * CameraX, which sits on top of Camera2) must pass through:
 *   1. CaptureRequest.Builder.addTarget/removeTarget: targets become proxies.
 *      removeTarget only looks up existing mappings, it never creates one.
 *   2. CameraDeviceImpl.createCaptureSession*: session outputs become proxies,
 *      using copied OutputConfiguration/SessionConfiguration objects so the
 *      app's cached configurations are never mutated.
 * Frames produced by the HAL into a proxy SurfaceTexture are rendered by
 * GlProxyRenderer into the app's original Surface with the stabilization
 * transform applied. Formats that cannot be consumed through EGL (JPEG/YUV
 * ImageReader, RAW, HEIC, HDR/10-bit encoders, ...) pass through untouched.
 *
 * Camera1 preview (setPreviewDisplay / setPreviewTexture) is proxied too;
 * Camera1 still capture and MediaRecorder recording are not stabilized.
 *
 * All per-surface bookkeeping uses synchronized WeakHashMaps so surfaces
 * released by apps are never kept alive by the module. Renderer-owned proxy
 * SurfaceTextures/Surfaces are excluded from size-tracking hooks.
 */
public class MainHook extends XposedModule {

    private static final String TAG = "VisionStab";
    static final String MODULE_PKG = "com.visionstab.module";
    static final String PREFS_NAME = "visionstab";
    static final String KEY_ENABLED = "enabled";
    static final String KEY_STRENGTH = "strength";

    private GlProxyRenderer renderer;
    private String currentPackage = "";
    private volatile ClassLoader appClassLoader;
    private volatile boolean disabledLogged;
    private volatile boolean prefUnreadableLogged;
    private volatile boolean surfaceUtilsFailLogged;
    private volatile boolean ocCopyFailLogged;
    /** Compensation gain 0..1 from the last prefs read, applied to new proxies. */
    private float pendingStrength = 1f;

    /**
     * Single lock for all weak maps below. Never held across renderer calls
     * that wait on the GL thread (createProxy/releaseProxy), to avoid
     * deadlocks with the GL thread's release callback.
     */
    private final Object mapLock = new Object();
    /** Serializes proxy creation so each original Surface gets one proxy. */
    private final Object creationLock = new Object();

    private final Map<Surface, Surface> origToProxy = new WeakHashMap<>();
    private final Map<Surface, Surface> proxyToOrig = new WeakHashMap<>();
    private final Map<Surface, WeakReference<GlProxyRenderer.Proxy>> origProxyObj = new WeakHashMap<>();
    private final Set<Surface> passthrough =
            Collections.newSetFromMap(new WeakHashMap<Surface, Boolean>());
    private final Map<Surface, Integer> surfaceFormatCache = new WeakHashMap<>();
    private final Map<Surface, Boolean> previewCache = new WeakHashMap<>();
    private final Map<Surface, Boolean> encoderCache = new WeakHashMap<>();
    private final Map<Surface, int[]> surfaceSizes = new WeakHashMap<>();
    private final Map<SurfaceTexture, WeakReference<Surface>> textureToSurface = new WeakHashMap<>();
    private final Map<Surface, WeakReference<SurfaceTexture>> surfaceTextureOf = new WeakHashMap<>();
    private final Map<Object, int[]> recorderSizes = new WeakHashMap<>();
    private final Map<Surface, WeakReference<Object>> recorderSurfaces = new WeakHashMap<>();
    private final Map<Object, int[]> codecSizes = new WeakHashMap<>();
    private final Map<Object, Boolean> codecHdr = new WeakHashMap<>();
    /** Encoder/decoder role from MediaCodec factory methods (weakly keyed). */
    private final Map<Object, Boolean> codecKind = new WeakHashMap<>();
    private final Map<Object, Boolean> codecInputRole = new WeakHashMap<>();
    private final Map<SurfaceTexture, WeakReference<Surface>> camera1Surfaces = new WeakHashMap<>();
    private final Map<SurfaceTexture, int[]> surfaceTextureSizes = new WeakHashMap<>();
    private final Set<SurfaceTexture> proxyTextures =
            Collections.newSetFromMap(new WeakHashMap<SurfaceTexture, Boolean>());
    private volatile int camera1PreviewW;
    private volatile int camera1PreviewH;
    /** True while proxyFor() is called for a Camera1 preview target. */
    private final ThreadLocal<Boolean> camera1PreviewHint = new ThreadLocal<>();

    private static volatile Field sStDefaultWidth;
    private static volatile Field sStDefaultHeight;

    private boolean hooksInstalled;

    @Override
    public void onModuleLoaded(XposedModuleInterface.ModuleLoadedParam param) {
        ModuleLog.attach(this);
        ModuleLog.log(TAG, "module loaded process=" + param.getProcessName()
                + " api=" + getApiVersion()
                + " framework=" + getFrameworkName() + " " + getFrameworkVersion()
                + " props=0x" + Long.toHexString(getFrameworkProperties()));
    }

    @Override
    public void onPackageLoaded(XposedModuleInterface.PackageLoadedParam param) {
        // API 29+: default classloader is ready before the app factory runs.
        // On API 28 this callback is unavailable, so onPackageReady installs.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return;
        ClassLoader cl;
        try {
            cl = param.getDefaultClassLoader();
        } catch (Throwable t) {
            log("default classloader unavailable: " + t);
            return;
        }
        installForPackage(param.getPackageName(), cl, param.isFirstPackage());
    }

    @Override
    public void onPackageReady(XposedModuleInterface.PackageReadyParam param) {
        // Fallback for API 28 and for packages whose default classloader was
        // unavailable earlier. On Q+ onPackageLoaded normally wins.
        if (hooksInstalled) return;
        ClassLoader cl;
        try {
            cl = param.getClassLoader();
        } catch (Throwable t) {
            log("package classloader unavailable: " + t);
            return;
        }
        installForPackage(param.getPackageName(), cl, param.isFirstPackage());
    }

    private void installForPackage(String pkg, ClassLoader cl, boolean firstPackage) {
        // Universal: no package whitelist. LSPosed scope selection decides
        // which apps get injection; hooks only fire when camera APIs are
        // actually used. Skip system_server and ourselves.
        if ("android".equals(pkg) || MODULE_PKG.equals(pkg)) return;
        synchronized (this) {
            if (hooksInstalled) return;
            hooksInstalled = true;
        }
        currentPackage = pkg;
        appClassLoader = cl;
        log("loaded into " + pkg + " firstPackage=" + firstPackage);
        installHooks(cl);
    }

    private void installHooks(ClassLoader cl) {

        // 1) CaptureRequest.Builder.addTarget / removeTarget
        try {
            Class<?> builderCls = XpHook.findClass(
                    "android.hardware.camera2.CaptureRequest$Builder", cl);
            XpHook.Callback addHook = new XpHook.Callback() {
                @Override
                protected void beforeHookedMethod(XpHook.Param param) throws Throwable {
                    if (param.args.length > 0 && param.args[0] instanceof Surface) {
                        try {
                            param.args[0] = proxyFor((Surface) param.args[0], 0, 0);
                        } catch (Throwable t) {
                            log("builder addTarget hook failed, keeping original: " + t);
                        }
                    }
                }
            };
            XpHook.Callback removeHook = new XpHook.Callback() {
                @Override
                protected void beforeHookedMethod(XpHook.Param param) throws Throwable {
                    if (param.args.length > 0 && param.args[0] instanceof Surface) {
                        try {
                            param.args[0] = lookupProxyForRemove((Surface) param.args[0]);
                        } catch (Throwable t) {
                            log("builder removeTarget hook failed, keeping original: " + t);
                        }
                    }
                }
            };
            XpHook.hookAllMethods(this, builderCls, "addTarget", addHook);
            XpHook.hookAllMethods(this, builderCls, "removeTarget", removeHook);
            log("builder hooks installed");
        } catch (Throwable t) {
            log("builder hook failed: " + t);
        }

        // 1a) Track each Surface's default buffer size so proxies can be
        // created with the same size. Renderer-owned proxy surfaces are
        // excluded so applySize does not feed back into these maps.
        try {
            Class<?> stCls = XpHook.findClass("android.graphics.SurfaceTexture", cl);
            XpHook.hookAllMethods(this, stCls, "setDefaultBufferSize", new XpHook.Callback() {
                @Override
                protected void afterHookedMethod(XpHook.Param param) throws Throwable {
                    if (param.args.length < 2
                            || !(param.args[0] instanceof Integer)
                            || !(param.args[1] instanceof Integer)) return;
                    int w = (Integer) param.args[0];
                    int h = (Integer) param.args[1];
                    if (w <= 0 || h <= 0) return;
                    SurfaceTexture tex = (SurfaceTexture) param.thisObject;
                    if (GlProxyRenderer.isInternalTexture(tex)) return;
                    recordSurfaceTextureSize(tex, w, h);
                }
            });
            XpHook.hookAllConstructors(this, Surface.class, new XpHook.Callback() {
                @Override
                protected void afterHookedMethod(XpHook.Param param) throws Throwable {
                    if (param.args.length < 1 || !(param.args[0] instanceof SurfaceTexture)) return;
                    SurfaceTexture tex = (SurfaceTexture) param.args[0];
                    if (GlProxyRenderer.isInternalTexture(tex)) return;
                    Surface surf = (Surface) param.thisObject;
                    synchronized (mapLock) {
                        putWeak(textureToSurface, tex, surf);
                        putWeak(surfaceTextureOf, surf, tex);
                    }
                    int[] size = readDefaultTextureSize(tex);
                    if (size != null) {
                        synchronized (mapLock) {
                            surfaceSizes.put(surf, size);
                            surfaceTextureSizes.put(tex, size);
                        }
                    }
                }
            });
            log("surface size tracking installed");
        } catch (Throwable t) {
            log("surface size tracking failed: " + t);
        }

        // 1a-bis) MediaRecorder sizes and encoder classification.
        try {
            Class<?> recCls = XpHook.findClass("android.media.MediaRecorder", cl);
            XpHook.hookAllMethods(this, recCls, "setVideoSize", new XpHook.Callback() {
                @Override
                protected void afterHookedMethod(XpHook.Param param) throws Throwable {
                    if (param.args.length >= 2
                            && param.args[0] instanceof Integer && param.args[1] instanceof Integer) {
                        recordRecorderSize(param.thisObject,
                                (Integer) param.args[0], (Integer) param.args[1]);
                    }
                }
            });
            // CamcorderProfile / EncoderProfiles.VideoProfile set the video
            // size inside native code without calling Java setVideoSize() on
            // some releases. Record the size from the profile object so the
            // proxy is created with the real recording dimensions on those
            // phones as well.
            try {
                XpHook.hookAllMethods(this, recCls, "setProfile", new XpHook.Callback() {
                    @Override
                    protected void afterHookedMethod(XpHook.Param param) throws Throwable {
                        if (param.args.length < 1 || param.args[0] == null) return;
                        Object profile = param.args[0];
                        int w = getIntMember(profile, "videoFrameWidth", "getVideoFrameWidth");
                        int h = getIntMember(profile, "videoFrameHeight", "getVideoFrameHeight");
                        recordRecorderSize(param.thisObject, w, h);
                    }
                });
            } catch (Throwable t) {
                log("recorder setProfile hook failed: " + t);
            }
            try {
                XpHook.hookAllMethods(this, recCls, "setVideoProfile", new XpHook.Callback() {
                    @Override
                    protected void afterHookedMethod(XpHook.Param param) throws Throwable {
                        if (param.args.length < 1 || param.args[0] == null) return;
                        Object profile = param.args[0];
                        int w = getIntMember(profile, "getWidth", "width");
                        int h = getIntMember(profile, "getHeight", "height");
                        recordRecorderSize(param.thisObject, w, h);
                    }
                });
            } catch (Throwable t) {
                log("recorder setVideoProfile hook failed: " + t);
            }
            XpHook.hookAllMethods(this, recCls, "getSurface", new XpHook.Callback() {
                @Override
                protected void afterHookedMethod(XpHook.Param param) throws Throwable {
                    Object result = param.getResult();
                    if (!(result instanceof Surface)) return;
                    Surface s = (Surface) result;
                    synchronized (mapLock) {
                        int[] sz = recorderSizes.get(param.thisObject);
                        if (sz != null) surfaceSizes.put(s, sz);
                        putWeak(recorderSurfaces, s, param.thisObject);
                        encoderCache.put(s, true);
                    }
                    log("encoder surface (MediaRecorder) created");
                }
            });
            log("recorder size tracking installed");
        } catch (Throwable t) {
            log("recorder size tracking failed: " + t);
        }

        // 1a-ter) MediaCodec: sizes from configure(), and HDR/10-bit encoder
        // input surfaces pass through untouched so 10-bit/HDR recording is
        // not downgraded through the 8-bit EGL proxy.
        try {
            Class<?> codecCls = XpHook.findClass("android.media.MediaCodec", cl);
            // Remember whether each instance is an encoder or decoder so the
            // Surface passed to configure() by a decoder (its output/display
            // surface) is never mistaken for an encoder input surface.
            try {
                XpHook.hookAllMethods(this, codecCls, "createEncoderByType", new XpHook.Callback() {
                    @Override
                    protected void afterHookedMethod(XpHook.Param param) throws Throwable {
                        if (param.getResult() != null) {
                            synchronized (mapLock) {
                                codecKind.put(param.getResult(), Boolean.TRUE);
                            }
                        }
                    }
                });
                XpHook.hookAllMethods(this, codecCls, "createDecoderByType", new XpHook.Callback() {
                    @Override
                    protected void afterHookedMethod(XpHook.Param param) throws Throwable {
                        if (param.getResult() != null) {
                            synchronized (mapLock) {
                                codecKind.put(param.getResult(), Boolean.FALSE);
                            }
                        }
                    }
                });
                XpHook.hookAllMethods(this, codecCls, "createByCodecName", new XpHook.Callback() {
                    @Override
                    protected void afterHookedMethod(XpHook.Param param) throws Throwable {
                        if (param.getResult() == null) return;
                        String name = param.args.length > 0 && param.args[0] != null
                                ? String.valueOf(param.args[0]) : "";
                        String lower = name.toLowerCase(java.util.Locale.ROOT);
                        boolean looksEncoder = lower.contains("encoder")
                                || lower.contains(".enc") || lower.contains("_enc");
                        boolean looksDecoder = lower.contains("decoder")
                                || lower.contains(".dec") || lower.contains("_dec");
                        if (looksEncoder || looksDecoder) {
                            synchronized (mapLock) {
                                codecKind.put(param.getResult(), looksEncoder);
                            }
                        }
                    }
                });
            } catch (Throwable t) {
                log("MediaCodec role hooks failed: " + t);
            }
            XpHook.hookAllMethods(this, codecCls, "configure", new XpHook.Callback() {
                @Override
                protected void afterHookedMethod(XpHook.Param param) throws Throwable {
                    MediaFormat format = null;
                    Surface inputSurface = null;
                    for (Object arg : param.args) {
                        if (arg instanceof MediaFormat) {
                            format = (MediaFormat) arg;
                        } else if (arg instanceof Surface) {
                            inputSurface = (Surface) arg;
                        }
                    }
                    int w = format != null ? getFormatInt(format, MediaFormat.KEY_WIDTH, 0) : 0;
                    int h = format != null ? getFormatInt(format, MediaFormat.KEY_HEIGHT, 0) : 0;
                    boolean hdr = isHdrOr10BitFormat(format);
                    int[] sz;
                    boolean effectiveHdr;
                    boolean inputRole;
                    synchronized (mapLock) {
                        Boolean knownRole = codecKind.get(param.thisObject);
                        if (format != null) {
                            sz = new int[]{w, h};
                            effectiveHdr = hdr;
                            inputRole = knownRole != null
                                    ? knownRole : formatLooksLikeEncoder(format);
                            codecSizes.put(param.thisObject, sz);
                            codecHdr.put(param.thisObject, effectiveHdr);
                            codecInputRole.put(param.thisObject, inputRole);
                        } else {
                            sz = codecSizes.get(param.thisObject);
                            effectiveHdr = Boolean.TRUE.equals(codecHdr.get(param.thisObject));
                            Boolean prevRole = codecInputRole.get(param.thisObject);
                            inputRole = prevRole != null
                                    ? prevRole : Boolean.TRUE.equals(knownRole);
                        }
                    }
                    if (inputSurface != null && inputRole) {
                        registerCodecInputSurface(inputSurface, sz, effectiveHdr,
                                "configure");
                    }
                    if (effectiveHdr && inputRole) {
                        log("MediaCodec configured HDR/10-bit; input surface will pass through");
                    }
                }
            });
            XpHook.hookAllMethods(this, codecCls, "createInputSurface", new XpHook.Callback() {
                @Override
                protected void afterHookedMethod(XpHook.Param param) throws Throwable {
                    Object result = param.getResult();
                    if (!(result instanceof Surface)) return;
                    registerCodecInputSurface((Surface) result,
                            codecSizeFor(param.thisObject), codecIsHdr(param.thisObject),
                            "createInputSurface");
                }
            });
            // API 34+: configure() may omit the surface and setInputSurface()
            // attaches an existing surface later (common with persistent
            // input surfaces reused across encoder sessions).
            try {
                XpHook.hookAllMethods(this, codecCls, "setInputSurface", new XpHook.Callback() {
                    @Override
                    protected void afterHookedMethod(XpHook.Param param) throws Throwable {
                        if (param.args.length < 1 || !(param.args[0] instanceof Surface)) return;
                        boolean inputRole;
                        synchronized (mapLock) {
                            Boolean role = codecInputRole.get(param.thisObject);
                            if (role == null) role = codecKind.get(param.thisObject);
                            inputRole = Boolean.TRUE.equals(role);
                        }
                        if (!inputRole) return;
                        registerCodecInputSurface((Surface) param.args[0],
                                codecSizeFor(param.thisObject), codecIsHdr(param.thisObject),
                                "setInputSurface");
                    }
                });
            } catch (Throwable t) {
                log("MediaCodec setInputSurface hook failed: " + t);
            }
            log("MediaCodec encoder hook installed");
        } catch (Throwable t) {
            log("MediaCodec hook failed: " + t);
        }

        // 1b) ImageReader surfaces (YUV/JPEG stills and analysis) must never
        // be substituted: a SurfaceTexture proxy negotiates RGBA/PRIVATE and
        // the app crashes or never receives images. Mark them passthrough.
        try {
            Class<?> readerCls = XpHook.findClass("android.media.ImageReader", cl);
            XpHook.hookAllMethods(this, readerCls, "newInstance", new XpHook.Callback() {
                @Override
                protected void afterHookedMethod(XpHook.Param param) throws Throwable {
                    Object reader = param.getResult();
                    if (reader == null) return;
                    try {
                        Field f = ImageReader.class.getDeclaredField("mSurface");
                        f.setAccessible(true);
                        Object s = f.get(reader);
                        if (s instanceof Surface) {
                            markPassthroughSurface((Surface) s);
                            log("ImageReader surface marked passthrough");
                        }
                    } catch (Throwable t) {
                        log("ImageReader mark failed: " + t);
                    }
                }
            });
            XpHook.hookAllMethods(this, readerCls, "getSurface", new XpHook.Callback() {
                @Override
                protected void afterHookedMethod(XpHook.Param param) throws Throwable {
                    Object result = param.getResult();
                    if (result instanceof Surface) {
                        markPassthroughSurface((Surface) result);
                        log("ImageReader getSurface marked passthrough");
                    }
                }
            });
            log("ImageReader hook installed");
        } catch (Throwable t) {
            log("ImageReader hook failed: " + t);
        }

        // 1c) Camera1 preview (android.hardware.Camera). Still capture and
        // MediaRecorder recording streams are not touched.
        try {
            Class<?> cam1Cls = XpHook.findClass("android.hardware.Camera", cl);
            XpHook.Callback previewDisplayHook = new XpHook.Callback() {
                @Override
                protected void beforeHookedMethod(XpHook.Param param) throws Throwable {
                    if (param.args.length < 1 || !(param.args[0] instanceof SurfaceHolder)) return;
                    try {
                        SurfaceHolder holder = (SurfaceHolder) param.args[0];
                        Surface orig = holder.getSurface();
                        if (orig == null || !orig.isValid()) return;
                        Surface proxy;
                        camera1PreviewHint.set(Boolean.TRUE);
                        try {
                            proxy = proxyFor(orig, camera1PreviewW, camera1PreviewH);
                        } finally {
                            camera1PreviewHint.remove();
                        }
                        if (proxy != null && proxy != orig) {
                            param.args[0] = new ProxySurfaceHolder(holder, proxy);
                            log("camera1 preview display proxied");
                        }
                    } catch (Throwable t) {
                        log("camera1 setPreviewDisplay hook failed, keeping original: " + t);
                    }
                }
            };
            XpHook.hookAllMethods(this, cam1Cls, "setPreviewDisplay", previewDisplayHook);
            XpHook.Callback previewTextureHook = new XpHook.Callback() {
                @Override
                protected void beforeHookedMethod(XpHook.Param param) throws Throwable {
                    if (param.args.length < 1 || !(param.args[0] instanceof SurfaceTexture)) return;
                    try {
                        SurfaceTexture appTex = (SurfaceTexture) param.args[0];
                        synchronized (mapLock) {
                            if (proxyTextures.contains(appTex)) return;
                        }
                        Surface target = camera1SurfaceFor(appTex);
                        if (target == null) return;
                        int[] hint = camera1PreviewSize(appTex);
                        Surface proxy;
                        camera1PreviewHint.set(Boolean.TRUE);
                        try {
                            proxy = proxyFor(target, hint[0], hint[1]);
                        } finally {
                            camera1PreviewHint.remove();
                        }
                        GlProxyRenderer.Proxy p;
                        synchronized (mapLock) {
                            p = getWeak(origProxyObj, target);
                        }
                        if (proxy != null && proxy != target
                                && p != null && !p.released && p.surfaceTexture != null) {
                            synchronized (mapLock) {
                                proxyTextures.add(p.surfaceTexture);
                            }
                            param.args[0] = p.surfaceTexture;
                            log("camera1 preview texture proxied " + hint[0] + "x" + hint[1]);
                        }
                    } catch (Throwable t) {
                        log("camera1 setPreviewTexture hook failed, keeping original: " + t);
                    }
                }
            };
            XpHook.hookAllMethods(this, cam1Cls, "setPreviewTexture", previewTextureHook);
            Class<?> camParamsCls = XpHook.findClass(
                    "android.hardware.Camera$Parameters", cl);
            XpHook.hookAllMethods(this, camParamsCls, "setPreviewSize", new XpHook.Callback() {
                @Override
                protected void afterHookedMethod(XpHook.Param param) throws Throwable {
                    if (param.args.length >= 2
                            && param.args[0] instanceof Integer && param.args[1] instanceof Integer) {
                        int w = (Integer) param.args[0];
                        int h = (Integer) param.args[1];
                        if (w > 0 && h > 0) {
                            camera1PreviewW = w;
                            camera1PreviewH = h;
                        }
                    }
                }
            });
            log("camera1 hooks installed");
        } catch (Throwable t) {
            log("camera1 hook failed: " + t);
        }

        // 2) CameraDeviceImpl.createCaptureSession* (all overloads)
        try {
            Class<?> implCls = XpHook.findClass(
                    "android.hardware.camera2.impl.CameraDeviceImpl", cl);
            XpHook.Callback sessionHook = new XpHook.Callback() {
                @Override
                protected void beforeHookedMethod(XpHook.Param param) throws Throwable {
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
                            try {
                                param.args[i] = rewireSession((SessionConfiguration) arg);
                            } catch (Throwable t) {
                                log("session config rewire failed: " + t);
                            }
                        }
                    }
                }
            };
            XpHook.hookAllMethods(this, implCls, "createCaptureSession", sessionHook);
            XpHook.hookAllMethods(this, implCls, "createCaptureSessionByOutputConfigurations", sessionHook);
            XpHook.hookAllMethods(this, implCls, "createCustomCaptureSession", sessionHook);
            XpHook.hookAllMethods(this, implCls, "createConstrainedHighSpeedCaptureSession", sessionHook);
            XpHook.hookAllMethods(this, implCls, "createReprocessableCaptureSession", sessionHook);
            XpHook.hookAllMethods(this, implCls, "createReprocessableCaptureSessionByConfigurations", sessionHook);
            try {
                XpHook.hookAllMethods(this, implCls, "updateOutputConfiguration", new XpHook.Callback() {
                    @Override
                    protected void beforeHookedMethod(XpHook.Param param) throws Throwable {
                        for (int i = 0; i < param.args.length; i++) {
                            if (param.args[i] instanceof OutputConfiguration) {
                                try {
                                    param.args[i] = rewireOutputConfiguration(
                                            (OutputConfiguration) param.args[i]);
                                } catch (Throwable t) {
                                    log("updateOutputConfiguration rewire failed: " + t);
                                }
                            }
                        }
                    }
                });
            } catch (Throwable t) {
                log("updateOutputConfiguration hook failed: " + t);
            }
            log("session hooks installed");
        } catch (Throwable t) {
            log("session hook failed: " + t);
        }
    }

    // ------------------------------------------------------------------
    // Weak-map helpers
    // ------------------------------------------------------------------

    private static <K, V> void putWeak(Map<K, WeakReference<V>> map, K key, V value) {
        if (key != null && value != null) map.put(key, new WeakReference<>(value));
    }

    private static <K, V> V getWeak(Map<K, WeakReference<V>> map, K key) {
        if (key == null) return null;
        WeakReference<V> ref = map.get(key);
        V value = ref != null ? ref.get() : null;
        if (ref != null && value == null) map.remove(key);
        return value;
    }

    private void markPassthroughSurface(Surface s) {
        if (s == null) return;
        synchronized (mapLock) {
            passthrough.add(s);
        }
    }

    private void markPassthrough(List<Surface> surfaces) {
        synchronized (mapLock) {
            for (Surface s : surfaces) {
                if (s != null) passthrough.add(s);
            }
        }
    }

    private void recordSurfaceTextureSize(SurfaceTexture tex, int w, int h) {
        synchronized (mapLock) {
            surfaceTextureSizes.put(tex, new int[]{w, h});
            Surface s = getWeak(textureToSurface, tex);
            if (s != null) surfaceSizes.put(s, new int[]{w, h});
        }
    }

    private static int[] readDefaultTextureSize(SurfaceTexture tex) {
        try {
            Field wf = sStDefaultWidth;
            Field hf = sStDefaultHeight;
            if (wf == null || hf == null) {
                wf = SurfaceTexture.class.getDeclaredField("mDefaultWidth");
                hf = SurfaceTexture.class.getDeclaredField("mDefaultHeight");
                wf.setAccessible(true);
                hf.setAccessible(true);
                sStDefaultWidth = wf;
                sStDefaultHeight = hf;
            }
            int w = wf.getInt(tex);
            int h = hf.getInt(tex);
            if (w > 0 && h > 0) return new int[]{w, h};
        } catch (Throwable ignored) {
        }
        return null;
    }

    // ------------------------------------------------------------------
    // Session / OutputConfiguration rewriting
    // ------------------------------------------------------------------

    /**
     * Returns a new list with every Surface replaced by its proxy and every
     * OutputConfiguration replaced by a copy with proxied surfaces. The
     * caller's list and OutputConfiguration objects are never mutated.
     */
    private List<Object> rewireList(List<?> src) {
        List<Object> copy = new ArrayList<>(src.size());
        for (Object e : src) {
            if (e instanceof Surface) {
                copy.add(proxyFor((Surface) e, 0, 0));
            } else if (e instanceof OutputConfiguration) {
                copy.add(rewireOutputConfiguration((OutputConfiguration) e));
            } else {
                copy.add(e);
            }
        }
        return copy;
    }

    private OutputConfiguration rewireOutputConfiguration(OutputConfiguration oc) {
        if (oc == null) return null;
        try {
            List<Surface> srcSurfaces = getOutputSurfaces(oc);
            if (srcSurfaces.isEmpty()) return oc;
            if (isHdrOutputConfiguration(oc)) {
                if (!anyAlreadyProxied(srcSurfaces)) {
                    markPassthrough(srcSurfaces);
                    log("HDR/dynamic-range output config passthrough");
                    return oc;
                }
                log("HDR/dynamic-range output config already proxied; preserving fields");
            }
            int format = queryFormat(oc);
            if (!isProxySafeFormat(format)) {
                if (!anyAlreadyProxied(srcSurfaces)) {
                    markPassthrough(srcSurfaces);
                    log("passthrough output format=" + format);
                    return oc;
                }
                log("non-proxy output format=" + format + " already proxied; keeping consistency");
            }
            int w = ocWidth(oc);
            int h = ocHeight(oc);
            List<Surface> newSurfaces = new ArrayList<>(srcSurfaces.size());
            boolean changed = false;
            for (Surface orig : srcSurfaces) {
                if (orig == null) {
                    newSurfaces.add(null);
                    continue;
                }
                Surface ns = proxyFor(orig, w, h);
                newSurfaces.add(ns);
                if (ns != orig) changed = true;
            }
            if (!changed) return oc;
            OutputConfiguration copy = copyOutputConfiguration(oc, newSurfaces);
            if (copy != null) return copy;
            log("OutputConfiguration copy unavailable; mutating in place as fallback");
            if (replaceOutputSurfacesInPlace(oc, srcSurfaces, newSurfaces)) return oc;
            return oc;
        } catch (Throwable t) {
            log("rewireOutputConfiguration failed: " + t);
            return oc;
        }
    }

    private SessionConfiguration rewireSession(SessionConfiguration src) {
        if (src == null) return null;
        try {
            List<OutputConfiguration> srcOutputs = src.getOutputConfigurations();
            Object colorSpace = null;
            try {
                Method m = src.getClass().getMethod("getColorSpace");
                colorSpace = m.invoke(src);
            } catch (Throwable ignored) {
            }
            if (colorSpace != null && isHdrColorSpace(colorSpace)
                    && !anyOutputsProxied(srcOutputs)) {
                markOutputsPassthrough(srcOutputs);
                log("HDR session color space (" + colorSpace + ") passthrough");
                return src;
            }
            List<OutputConfiguration> dstOutputs = new ArrayList<>(srcOutputs.size());
            boolean changed = false;
            for (OutputConfiguration oc : srcOutputs) {
                OutputConfiguration nc = rewireOutputConfiguration(oc);
                dstOutputs.add(nc);
                if (nc != oc) changed = true;
            }
            if (!changed) return src;
            SessionConfiguration dst = new SessionConfiguration(
                    src.getSessionType(), dstOutputs, src.getExecutor(), src.getStateCallback());
            try {
                InputConfiguration input = src.getInputConfiguration();
                if (input != null) dst.setInputConfiguration(input);
            } catch (Throwable t) {
                log("session input config copy failed: " + t);
            }
            try {
                CaptureRequest params = src.getSessionParameters();
                if (params != null) dst.setSessionParameters(params);
            } catch (Throwable t) {
                log("session parameters copy failed: " + t);
            }
            copySessionColorSpace(src, dst);
            return dst;
        } catch (Throwable t) {
            log("rewireSession failed: " + t);
            return src;
        }
    }

    private void markOutputsPassthrough(List<OutputConfiguration> outputs) {
        for (OutputConfiguration oc : outputs) {
            try {
                markPassthrough(getOutputSurfaces(oc));
            } catch (Throwable ignored) {
            }
        }
    }

    private boolean anyOutputsProxied(List<OutputConfiguration> outputs) {
        for (OutputConfiguration oc : outputs) {
            try {
                if (anyAlreadyProxied(getOutputSurfaces(oc))) return true;
            } catch (Throwable ignored) {
            }
        }
        return false;
    }

    /**
     * Reads an OutputConfiguration's surfaces through the private field
     * first (API 28+), then the public getter, so older releases missing
     * getSurfaces() do not break session rewriting.
     */
    @SuppressWarnings("unchecked")
    private List<Surface> getOutputSurfaces(OutputConfiguration oc) {
        try {
            Field f = OutputConfiguration.class.getDeclaredField("mSurfaces");
            f.setAccessible(true);
            Object v = f.get(oc);
            if (v instanceof List) {
                return new ArrayList<>((List<Surface>) v);
            }
        } catch (Throwable ignored) {
        }
        try {
            Method m = OutputConfiguration.class.getMethod("getSurfaces");
            Object v = m.invoke(oc);
            if (v instanceof List) {
                return new ArrayList<>((List<Surface>) v);
            }
        } catch (Throwable ignored) {
        }
        List<Surface> out = new ArrayList<>();
        try {
            Surface s = oc.getSurface();
            if (s != null) out.add(s);
        } catch (Throwable ignored) {
        }
        return out;
    }

    private boolean anyAlreadyProxied(List<Surface> surfaces) {
        synchronized (mapLock) {
            for (Surface s : surfaces) {
                if (s != null && (proxyToOrig.containsKey(s) || origToProxy.containsKey(s))) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean isHdrOutputConfiguration(OutputConfiguration oc) {
        long profile = 0L;
        try {
            Method m = oc.getClass().getMethod("getDynamicRangeProfile");
            Object v = m.invoke(oc);
            if (v instanceof Long) profile = (Long) v;
        } catch (Throwable ignored) {
            try {
                Field f = OutputConfiguration.class.getDeclaredField("mDynamicRangeProfile");
                f.setAccessible(true);
                Object v = f.get(oc);
                if (v instanceof Number) profile = ((Number) v).longValue();
            } catch (Throwable ignored2) {
            }
        }
        // DynamicRangeProfiles.STANDARD == 1L; 0 is unknown/older API.
        if (profile != 0L && profile != 1L) return true;
        try {
            Field f = OutputConfiguration.class.getDeclaredField("mColorSpace");
            f.setAccessible(true);
            int cs = f.getInt(oc);
            if (cs >= 0 && isHdrColorSpaceOrdinal(cs)) return true;
        } catch (Throwable ignored) {
        }
        return false;
    }

    /**
     * Classifies a ColorSpace.Named ordinal as HDR. Standard SDR spaces
     * (sRGB, BT709, Display P3, ...) stay proxyable; if the enum cannot be
     * inspected, stay conservative and pass the stream through.
     */
    private static boolean isHdrColorSpaceOrdinal(int ordinal) {
        try {
            Class<?> namedCls = Class.forName("android.graphics.ColorSpace$Named");
            Object[] values = namedCls.getEnumConstants();
            if (values != null && ordinal >= 0 && ordinal < values.length) {
                String name = String.valueOf(values[ordinal])
                        .toUpperCase(java.util.Locale.ROOT);
                return name.contains("HDR")
                        || name.contains("2020_HLG")
                        || name.contains("2020_PQ");
            }
        } catch (Throwable ignored) {
        }
        return true;
    }

    private static boolean isHdrColorSpace(Object colorSpace) {
        if (colorSpace == null) return false;
        try {
            Method m = colorSpace.getClass().getMethod("getName");
            Object nameObj = m.invoke(colorSpace);
            String name = String.valueOf(nameObj).toUpperCase(java.util.Locale.ROOT);
            if (name.contains("2020_HLG") || name.contains("2020_PQ") || name.contains("HDR")) {
                return true;
            }
        } catch (Throwable ignored) {
        }
        String s = String.valueOf(colorSpace).toUpperCase(java.util.Locale.ROOT);
        return s.contains("2020_HLG") || s.contains("2020_PQ");
    }

    private void copySessionColorSpace(SessionConfiguration src, SessionConfiguration dst) {
        try {
            Field f = SessionConfiguration.class.getDeclaredField("mColorSpace");
            f.setAccessible(true);
            int idx = f.getInt(src);
            f.setInt(dst, idx);
            if (idx >= 0) {
                try {
                    Class<?> namedCls = Class.forName("android.graphics.ColorSpace$Named");
                    Object[] values = namedCls.getEnumConstants();
                    if (values != null && idx < values.length) {
                        Method m = dst.getClass().getMethod("setColorSpace", namedCls);
                        m.invoke(dst, values[idx]);
                    }
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private OutputConfiguration copyOutputConfiguration(OutputConfiguration src,
                                                        List<Surface> newSurfaces) {
        if (newSurfaces == null || newSurfaces.isEmpty()) return src;
        // Preferred: hidden public copy constructor (copies all fields incl.
        // HDR/dynamic range/color space/rotation/group). It shares mSurfaces
        // with src, so replace that list with our own copy.
        try {
            Constructor<OutputConfiguration> ctor =
                    OutputConfiguration.class.getDeclaredConstructor(OutputConfiguration.class);
            ctor.setAccessible(true);
            OutputConfiguration copy = ctor.newInstance(src);
            Field sf = OutputConfiguration.class.getDeclaredField("mSurfaces");
            sf.setAccessible(true);
            sf.set(copy, new ArrayList<>(newSurfaces));
            try {
                Field pf = OutputConfiguration.class.getDeclaredField("mSensorPixelModesUsed");
                pf.setAccessible(true);
                Object modes = pf.get(src);
                if (modes instanceof List) {
                    pf.set(copy, new ArrayList<>((List<?>) modes));
                }
            } catch (Throwable ignored) {
            }
            return copy;
        } catch (Throwable copyErr) {
            // Public-API / reflection-field fallback below.
        }
        try {
            int groupId = src.getSurfaceGroupId();
            Surface first = newSurfaces.get(0);
            OutputConfiguration dst = new OutputConfiguration(groupId, first);
            boolean surfacesSet = false;
            for (Field f : OutputConfiguration.class.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers())) continue;
                String name = f.getName();
                try {
                    if ("mSurfaces".equals(name)) {
                        f.setAccessible(true);
                        f.set(dst, new ArrayList<>(newSurfaces));
                        surfacesSet = true;
                    } else if ("mSurface".equals(name)) {
                        // Android 9 single-surface field: keep our replacement.
                        f.setAccessible(true);
                        f.set(dst, first);
                    } else if ("mSensorPixelModesUsed".equals(name)) {
                        f.setAccessible(true);
                        Object modes = f.get(src);
                        if (modes instanceof List) {
                            f.set(dst, new ArrayList<>((List<?>) modes));
                        }
                    } else {
                        f.setAccessible(true);
                        Object value = f.get(src);
                        f.set(dst, value);
                    }
                } catch (Throwable ignored) {
                }
            }
            if (!surfacesSet) {
                try {
                    if (src.getMaxSharedSurfaceCount() > 1) dst.enableSurfaceSharing();
                } catch (Throwable ignored) {
                }
                for (int i = 1; i < newSurfaces.size(); i++) {
                    try {
                        dst.addSurface(newSurfaces.get(i));
                    } catch (Throwable t) {
                        log("addSurface copy fallback failed: " + t);
                        break;
                    }
                }
            }
            copyOptionalMethod(src, dst, "getDynamicRangeProfile", "setDynamicRangeProfile");
            copyOptionalMethod(src, dst, "getStreamUseCase", "setStreamUseCase");
            copyOptionalMethod(src, dst, "getTimestampBase", "setTimestampBase");
            copyOptionalMethod(src, dst, "getMirrorMode", "setMirrorMode");
            copyOptionalMethod(src, dst, "isReadoutTimestampEnabled", "setReadoutTimestampEnabled");
            return dst;
        } catch (Throwable t) {
            if (!ocCopyFailLogged) {
                ocCopyFailLogged = true;
                log("OutputConfiguration copy failed: " + t);
            }
            return null;
        }
    }

    private static void copyOptionalMethod(Object src, Object dst, String getter, String setter) {
        try {
            Method gm = src.getClass().getMethod(getter);
            Object value = gm.invoke(src);
            if (value == null) return;
            for (Method m : dst.getClass().getMethods()) {
                if (!m.getName().equals(setter) || m.getParameterCount() != 1) continue;
                Class<?> pt = m.getParameterTypes()[0];
                if ((pt == int.class && value instanceof Integer)
                        || (pt == long.class && value instanceof Long)
                        || (pt == boolean.class && value instanceof Boolean)
                        || pt.isInstance(value)) {
                    m.invoke(dst, value);
                    return;
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private boolean replaceOutputSurfacesInPlace(OutputConfiguration oc,
                                                 List<Surface> oldSurfaces,
                                                 List<Surface> newSurfaces) {
        try {
            Field f = OutputConfiguration.class.getDeclaredField("mSurfaces");
            f.setAccessible(true);
            Object v = f.get(oc);
            if (v instanceof List) {
                @SuppressWarnings("unchecked")
                List<Surface> list = (List<Surface>) v;
                list.clear();
                list.addAll(newSurfaces);
                return true;
            }
        } catch (Throwable ignored) {
        }
        try {
            for (int i = 0; i < oldSurfaces.size(); i++) {
                Surface oldS = oldSurfaces.get(i);
                Surface newS = newSurfaces.get(i);
                if (oldS == newS) continue;
                try {
                    oc.removeSurface(oldS);
                } catch (Throwable ignored) {
                }
                try {
                    oc.addSurface(newS);
                } catch (Throwable t) {
                    log("OutputConfiguration in-place addSurface failed: " + t);
                }
            }
            return true;
        } catch (Throwable t) {
            log("OutputConfiguration in-place fallback failed: " + t);
            return false;
        }
    }

    // ------------------------------------------------------------------
    // Surface classification / sizing
    // ------------------------------------------------------------------

    private int ocWidth(OutputConfiguration oc) {
        try {
            Field f = OutputConfiguration.class.getDeclaredField("mConfiguredSize");
            f.setAccessible(true);
            Object v = f.get(oc);
            if (v instanceof android.util.Size) return ((android.util.Size) v).getWidth();
        } catch (Throwable ignored) {
        }
        return 0;
    }

    private int ocHeight(OutputConfiguration oc) {
        try {
            Field f = OutputConfiguration.class.getDeclaredField("mConfiguredSize");
            f.setAccessible(true);
            Object v = f.get(oc);
            if (v instanceof android.util.Size) return ((android.util.Size) v).getHeight();
        } catch (Throwable ignored) {
        }
        return 0;
    }

    private int queryFormat(OutputConfiguration oc) {
        try {
            Field f = OutputConfiguration.class.getDeclaredField("mConfiguredFormat");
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

    private static boolean isProxySafeFormat(int format) {
        if (format <= 0) return true; // unknown: per-surface classification decides
        return format == ImageFormat.PRIVATE
                || format == PixelFormat.RGBA_8888
                || format == PixelFormat.RGBX_8888
                || format == PixelFormat.RGB_565
                || format == MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface;
    }

    private ClassLoader classLoader() {
        ClassLoader cl = appClassLoader;
        return cl != null ? cl : MainHook.class.getClassLoader();
    }

    private int querySurfaceFormat(Surface surface) {
        synchronized (mapLock) {
            Integer cached = surfaceFormatCache.get(surface);
            if (cached != null) return cached;
        }
        int format = -1;
        try {
            Class<?> su = XpHook.findClass(
                    "android.hardware.camera2.utils.SurfaceUtils", classLoader());
            Object v = callStaticMethod(su, "getSurfaceFormat", surface);
            if (v instanceof Integer) format = (Integer) v;
        } catch (Throwable t) {
            logSurfaceUtilsFail(t);
        }
        synchronized (mapLock) {
            surfaceFormatCache.put(surface, format);
        }
        return format;
    }

    private boolean queryIsSurfaceForPreview(Surface surface) {
        synchronized (mapLock) {
            Boolean cached = previewCache.get(surface);
            if (cached != null) return cached;
        }
        boolean result = false;
        try {
            Class<?> su = XpHook.findClass(
                    "android.hardware.camera2.utils.SurfaceUtils", classLoader());
            Object v = callStaticMethod(su, "isSurfaceForPreview", surface);
            if (v instanceof Boolean) result = (Boolean) v;
        } catch (Throwable t) {
            logSurfaceUtilsFail(t);
        }
        synchronized (mapLock) {
            previewCache.put(surface, result);
        }
        return result;
    }

    private boolean queryIsHwVideoEncoder(Surface surface) {
        synchronized (mapLock) {
            Boolean cached = encoderCache.get(surface);
            if (cached != null) return cached;
        }
        boolean result = false;
        try {
            Class<?> su = XpHook.findClass(
                    "android.hardware.camera2.utils.SurfaceUtils", classLoader());
            Object v = callStaticMethod(su, "isSurfaceForHwVideoEncoder", surface);
            if (v instanceof Boolean) result = (Boolean) v;
        } catch (Throwable t) {
            logSurfaceUtilsFail(t);
        }
        synchronized (mapLock) {
            encoderCache.put(surface, result);
        }
        return result;
    }

    private void logSurfaceUtilsFail(Throwable t) {
        if (!surfaceUtilsFailLogged) {
            surfaceUtilsFailLogged = true;
            log("SurfaceUtils query failed: " + t);
        }
    }

    private boolean isSurfaceTextureBacked(Surface surface) {
        synchronized (mapLock) {
            return getWeak(surfaceTextureOf, surface) != null;
        }
    }

    // ------------------------------------------------------------------
    // Encoder metadata helpers (MediaRecorder / MediaCodec)
    // ------------------------------------------------------------------

    private void recordRecorderSize(Object recorder, int w, int h) {
        if (recorder == null || w <= 0 || h <= 0) return;
        synchronized (mapLock) {
            recorderSizes.put(recorder, new int[]{w, h});
            // Apps may call getSurface() before setVideoSize()/setProfile().
            // Update any surface already handed out for this recorder.
            Iterator<Map.Entry<Surface, WeakReference<Object>>> it =
                    recorderSurfaces.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<Surface, WeakReference<Object>> e = it.next();
                Object rec = e.getValue() != null ? e.getValue().get() : null;
                if (rec == null) {
                    it.remove();
                } else if (rec == recorder) {
                    surfaceSizes.put(e.getKey(), new int[]{w, h});
                }
            }
        }
    }

    private static int getIntMember(Object obj, String... names) {
        if (obj == null) return 0;
        for (String name : names) {
            if (name == null) continue;
            try {
                if (name.startsWith("get")) {
                    Method m = obj.getClass().getMethod(name);
                    Object v = m.invoke(obj);
                    if (v instanceof Integer) return (Integer) v;
                }
                Field f = obj.getClass().getField(name);
                Object v = f.get(obj);
                if (v instanceof Integer) return (Integer) v;
            } catch (Throwable ignored) {
            }
        }
        return 0;
    }

    private int[] codecSizeFor(Object codec) {
        synchronized (mapLock) {
            return codecSizes.get(codec);
        }
    }

    private boolean codecIsHdr(Object codec) {
        synchronized (mapLock) {
            return Boolean.TRUE.equals(codecHdr.get(codec));
        }
    }

    private void registerCodecInputSurface(Surface surface, int[] sz, boolean hdr,
                                           String origin) {
        if (surface == null) return;
        int w = sz != null ? sz[0] : 0;
        int h = sz != null ? sz[1] : 0;
        synchronized (mapLock) {
            encoderCache.put(surface, true);
            if (w > 0 && h > 0) {
                surfaceSizes.put(surface, new int[]{w, h});
            }
            if (hdr) passthrough.add(surface);
        }
        log("encoder surface (MediaCodec) " + origin
                + (w > 0 && h > 0 ? " " + w + "x" + h : "")
                + (hdr ? " (HDR/10-bit passthrough)" : ""));
    }

    // ------------------------------------------------------------------
    // MediaFormat helpers
    // ------------------------------------------------------------------

    private static int getFormatInt(MediaFormat format, String key, int def) {
        if (format == null) return def;
        try {
            if (format.containsKey(key)) return format.getInteger(key);
        } catch (Throwable ignored) {
        }
        return def;
    }

    private static boolean formatLooksLikeEncoder(MediaFormat format) {
        if (format == null) return false;
        try {
            return format.containsKey(MediaFormat.KEY_BIT_RATE)
                    || format.containsKey(MediaFormat.KEY_FRAME_RATE)
                    || format.containsKey(MediaFormat.KEY_I_FRAME_INTERVAL)
                    || format.containsKey(MediaFormat.KEY_COLOR_FORMAT);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean isHdrOr10BitFormat(MediaFormat format) {
        if (format == null) return false;
        try {
            if (format.containsKey("bit-depth")
                    && getFormatInt(format, "bit-depth", 8) > 8) return true;
            if (format.containsKey(MediaFormat.KEY_HDR_STATIC_INFO)
                    || format.containsKey(MediaFormat.KEY_HDR10_PLUS_INFO)) return true;
            int standard = getFormatInt(format, MediaFormat.KEY_COLOR_STANDARD, -1);
            int transfer = getFormatInt(format, MediaFormat.KEY_COLOR_TRANSFER, -1);
            if (standard == MediaFormat.COLOR_STANDARD_BT2020) return true;
            if (transfer == MediaFormat.COLOR_TRANSFER_ST2084
                    || transfer == MediaFormat.COLOR_TRANSFER_HLG) return true;
            int profile = getFormatInt(format, MediaFormat.KEY_PROFILE, -1);
            if (profile >= 0) {
                if (profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10
                        || profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10
                        || profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus
                        || profile == MediaCodecInfo.CodecProfileLevel.VP9Profile2
                        || profile == MediaCodecInfo.CodecProfileLevel.VP9Profile2HDR
                        || profile == MediaCodecInfo.CodecProfileLevel.VP9Profile2HDR10Plus
                        || profile == MediaCodecInfo.CodecProfileLevel.AV1ProfileMain10
                        || profile == MediaCodecInfo.CodecProfileLevel.AV1ProfileMain10HDR10
                        || profile == MediaCodecInfo.CodecProfileLevel.AV1ProfileMain10HDR10Plus) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    // ------------------------------------------------------------------
    // Proxy lifecycle
    // ------------------------------------------------------------------

    private Surface lookupProxyForRemove(Surface original) {
        if (original == null) return null;
        synchronized (mapLock) {
            if (proxyToOrig.containsKey(original)) return original;
            Surface existing = origToProxy.get(original);
            return existing != null ? existing : original;
        }
    }

    private void applySize(GlProxyRenderer.Proxy proxy, Surface original,
                           int widthHint, int heightHint) {
        if (proxy == null || original == null || proxy.released) return;
        synchronized (proxy) {
            if (proxy.released) return;
            int[] sz;
            synchronized (mapLock) {
                sz = surfaceSizes.get(original);
            }
            boolean preview = queryIsSurfaceForPreview(original);
            boolean camera1 = Boolean.TRUE.equals(camera1PreviewHint.get());
            int w = 0;
            int h = 0;
            if ((preview || camera1) && widthHint > 0 && heightHint > 0) {
                w = widthHint;
                h = heightHint;
            } else if (sz != null) {
                w = sz[0];
                h = sz[1];
            }
            if (w <= 0 || h <= 0) {
                try {
                    Class<?> su = XpHook.findClass(
                            "android.hardware.camera2.utils.SurfaceUtils", classLoader());
                    Object szObj = callStaticMethod(su, "getSurfaceSize", original);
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
            if (w <= 0 || h <= 0 || (w == proxy.appliedW && h == proxy.appliedH)) return;
            log("applySize " + w + "x" + h + " hint=" + widthHint + "x" + heightHint
                    + " registry=" + (sz != null ? sz[0] + "x" + sz[1] : "none")
                    + " preview=" + preview);
            SurfaceTexture pst = proxy.surfaceTexture;
            if (pst != null) {
                try {
                    pst.setDefaultBufferSize(w, h);
                    proxy.appliedW = w;
                    proxy.appliedH = h;
                } catch (Throwable t) {
                    log("setDefaultBufferSize failed: " + t);
                }
            }
        }
    }

    /**
     * Reads the module's enabled switch and strength from the libxposed
     * remote preferences written by MainActivity through XposedService. Any
     * failure (old framework without remote prefs, service not bound yet)
     * falls back to enabled/100% so stabilization never silently disables.
     * Caller holds creationLock.
     */
    private boolean moduleEnabled() {
        pendingStrength = 1f;
        try {
            SharedPreferences pref = getRemotePreferences(PREFS_NAME);
            int s = pref.getInt(KEY_STRENGTH, 100);
            if (s < 0) s = 0;
            if (s > 100) s = 100;
            pendingStrength = s / 100f;
            return pref.getBoolean(KEY_ENABLED, true);
        } catch (Throwable t) {
            if (!prefUnreadableLogged) {
                prefUnreadableLogged = true;
                log("remote prefs unavailable, staying enabled: " + t);
            }
            return true;
        }
    }

    private Object callStaticMethod(Class<?> cls, String name, Object... args) throws Throwable {
        Method match = null;
        for (Method m : cls.getDeclaredMethods()) {
            if (!m.getName().equals(name) || !Modifier.isStatic(m.getModifiers())) continue;
            Class<?>[] types = m.getParameterTypes();
            if (types.length != args.length) continue;
            boolean ok = true;
            for (int i = 0; i < types.length; i++) {
                if (args[i] == null) {
                    if (types[i].isPrimitive()) { ok = false; break; }
                } else if (!wrapType(types[i]).isInstance(args[i])) {
                    ok = false;
                    break;
                }
            }
            if (ok) { match = m; break; }
        }
        if (match == null) throw new NoSuchMethodException(cls.getName() + "." + name);
        try {
            return getInvoker(match).invoke(null, args);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            throw cause != null ? cause : e;
        }
    }

    private static Class<?> wrapType(Class<?> c) {
        if (!c.isPrimitive()) return c;
        if (c == int.class) return Integer.class;
        if (c == long.class) return Long.class;
        if (c == boolean.class) return Boolean.class;
        if (c == float.class) return Float.class;
        if (c == double.class) return Double.class;
        if (c == byte.class) return Byte.class;
        if (c == short.class) return Short.class;
        if (c == char.class) return Character.class;
        return c;
    }

    private Surface proxyFor(Surface original, int widthHint, int heightHint) {
        if (original == null || !original.isValid()) return original;

        // Fast path: already a proxy, or this original already has one.
        GlProxyRenderer.Proxy existingProxy = null;
        Surface existingSurface = null;
        synchronized (mapLock) {
            if (proxyToOrig.containsKey(original)) return original;
            Surface existing = origToProxy.get(original);
            if (existing != null) {
                existingProxy = getWeak(origProxyObj, original);
                if (existingProxy != null && existingProxy.released) {
                    // The GL thread is tearing this proxy down. Forget the
                    // stale mapping now so the new session gets a fresh one.
                    origProxyObj.remove(original);
                    origToProxy.remove(original);
                    if (proxyToOrig.get(existing) == original) {
                        proxyToOrig.remove(existing);
                    }
                    existingProxy = null;
                } else if (existingProxy == null) {
                    return existing;
                } else {
                    existingSurface = existing;
                }
            } else if (passthrough.contains(original)) {
                return original;
            }
        }
        if (existingProxy != null) {
            applySize(existingProxy, original, widthHint, heightHint);
            if (!existingProxy.released) {
                Surface s = existingProxy.surface;
                return s != null ? s : existingSurface;
            }
            // Became released during applySize: fall through to creationLock,
            // which drops the stale mapping and builds a fresh proxy.
        }

        // Serialize creation so concurrent addTarget/session hooks cannot
        // create two proxies for the same Surface.
        synchronized (creationLock) {
            synchronized (mapLock) {
                if (proxyToOrig.containsKey(original)) return original;
                Surface existing = origToProxy.get(original);
                if (existing != null) {
                    existingProxy = getWeak(origProxyObj, original);
                    if (existingProxy != null && existingProxy.released) {
                        origProxyObj.remove(original);
                        origToProxy.remove(original);
                        if (proxyToOrig.get(existing) == original) {
                            proxyToOrig.remove(existing);
                        }
                        existingProxy = null;
                    } else if (existingProxy == null) {
                        return existing;
                    } else {
                        existingSurface = existing;
                    }
                } else {
                    existingProxy = null;
                    if (passthrough.contains(original)) return original;
                }
            }
            if (existingProxy != null) {
                applySize(existingProxy, original, widthHint, heightHint);
                if (!existingProxy.released) {
                    Surface s = existingProxy.surface;
                    return s != null ? s : existingSurface;
                }
                synchronized (mapLock) {
                    origProxyObj.remove(original);
                    origToProxy.remove(original);
                    Surface oldS = existingProxy.surface;
                    if (oldS != null && proxyToOrig.get(oldS) == original) {
                        proxyToOrig.remove(oldS);
                    }
                }
            }

            if (!moduleEnabled()) {
                if (!disabledLogged) {
                    disabledLogged = true;
                    log("disabled in module settings, passing new surfaces through");
                }
                return original;
            }

            int surfaceFormat = querySurfaceFormat(original);
            boolean preview = queryIsSurfaceForPreview(original);
            boolean encoder = queryIsHwVideoEncoder(original);
            boolean stBacked = isSurfaceTextureBacked(original);
            boolean camera1Hint = Boolean.TRUE.equals(camera1PreviewHint.get());
            boolean formatSafe = surfaceFormat == ImageFormat.PRIVATE
                    || surfaceFormat == PixelFormat.RGBA_8888
                    || surfaceFormat == PixelFormat.RGBX_8888
                    || surfaceFormat == PixelFormat.RGB_565
                    || surfaceFormat == MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
                    || (surfaceFormat <= 0
                    && (preview || encoder || stBacked || camera1Hint
                    || surfaceUtilsFailLogged));
            if (!formatSafe) {
                synchronized (mapLock) {
                    passthrough.add(original);
                }
                log("passthrough stream surfaceFormat=" + surfaceFormat
                        + " preview=" + preview + " encoder=" + encoder
                        + " stBacked=" + stBacked);
                return original;
            }

            if (renderer == null) {
                renderer = new GlProxyRenderer();
                renderer.setReleaseListener(this::onProxyReleased);
            }
            renderer.setStrength(pendingStrength);

            // Reused SurfaceTexture (WhatsApp camera flip): the old proxy's
            // EGL window surface is still connected to that BufferQueue, so
            // queue its release before creating the new proxy. The GL handler
            // is FIFO, so the release task runs before the create task.
            SurfaceTexture st;
            synchronized (mapLock) {
                st = getWeak(surfaceTextureOf, original);
            }
            if (st != null) {
                List<GlProxyRenderer.Proxy> stale = new ArrayList<>();
                synchronized (mapLock) {
                    for (Map.Entry<Surface, WeakReference<GlProxyRenderer.Proxy>> e
                            : origProxyObj.entrySet()) {
                        Surface oldOrig = e.getKey();
                        if (oldOrig == null || oldOrig == original) continue;
                        GlProxyRenderer.Proxy op = e.getValue() != null ? e.getValue().get() : null;
                        if (op == null || op.released) continue;
                        SurfaceTexture oldSt = getWeak(surfaceTextureOf, oldOrig);
                        if (oldSt == st) stale.add(op);
                    }
                }
                for (GlProxyRenderer.Proxy op : stale) {
                    log("releasing stale proxy for reused SurfaceTexture " + st
                            + " target=" + op.target);
                    renderer.releaseProxyAsync(op);
                }
            }

            // TikTok's preview consumer expects raw buffer orientation:
            // flip-Y-only copy (no view rotation) for that app only. Encoder
            // streams also use flip-Y-only so encoded frames keep sensor
            // orientation. Display streams use the full transform matrix.
            boolean tikTok = "com.zhiliaoapp.musically".equals(currentPackage);
            boolean fullMatrix = !tikTok && !encoder;
            // Any proxied (non-passthrough) camera stream can feed the tracker
            // when classification helpers are unavailable on older ROMs; an
            // encoder stream still takes over as source once it is live.
            boolean trackingCandidate = true;
            GlProxyRenderer.Proxy proxy = renderer.createProxy(
                    original, fullMatrix, trackingCandidate, encoder);
            if (proxy == null) {
                log("could not create proxy, passing through");
                return original;
            }
            applySize(proxy, original, widthHint, heightHint);
            Surface psurface = proxy.surface;
            if (psurface == null || proxy.released) {
                log("proxy surface missing or released, passing through");
                return original;
            }
            synchronized (mapLock) {
                if (proxy.released || proxy.surface == null) {
                    log("proxy released before registration, passing through");
                    return original;
                }
                origToProxy.put(original, psurface);
                proxyToOrig.put(psurface, original);
                putWeak(origProxyObj, original, proxy);
            }
            log("proxy created for target surface fullMatrix=" + proxy.applyFullMatrix
                    + " trackingCandidate=" + trackingCandidate + " encoder=" + proxy.isEncoder
                    + " target=" + original + " proxy=" + psurface);
            return psurface;
        }
    }

    /** GL thread callback: forget every mapping/cache that pointed at this proxy. */
    private void onProxyReleased(GlProxyRenderer.Proxy proxy) {
        if (proxy == null) return;
        Surface orig = proxy.target;
        Surface ps = proxy.surface;
        SurfaceTexture pst = proxy.surfaceTexture;
        synchronized (mapLock) {
            boolean ownsOrig = false;
            if (orig != null) {
                GlProxyRenderer.Proxy mapped = getWeak(origProxyObj, orig);
                if (mapped == proxy) {
                    ownsOrig = true;
                    origProxyObj.remove(orig);
                    origToProxy.remove(orig);
                }
            }
            if (ps != null) {
                Surface mappedOrig = proxyToOrig.remove(ps);
                if (mappedOrig != null) {
                    GlProxyRenderer.Proxy mp = getWeak(origProxyObj, mappedOrig);
                    if (mp == proxy) {
                        origProxyObj.remove(mappedOrig);
                        origToProxy.remove(mappedOrig);
                    }
                }
                removeCachesLocked(ps);
                removeSurfaceEntriesLocked(textureToSurface, ps);
            }
            // If a new proxy already replaced this one for the same original
            // Surface, keep the original's metadata/mappings intact.
            if (orig != null && ownsOrig) {
                removeCachesLocked(orig);
                surfaceTextureOf.remove(orig);
                removeSurfaceEntriesLocked(textureToSurface, orig);
                removeSurfaceEntriesLocked(camera1Surfaces, orig);
            }
            if (pst != null) proxyTextures.remove(pst);
        }
    }

    private void removeCachesLocked(Surface s) {
        surfaceFormatCache.remove(s);
        previewCache.remove(s);
        encoderCache.remove(s);
        surfaceSizes.remove(s);
        passthrough.remove(s);
    }

    private static void removeSurfaceEntriesLocked(
            Map<SurfaceTexture, WeakReference<Surface>> map, Surface target) {
        if (target == null) return;
        Iterator<Map.Entry<SurfaceTexture, WeakReference<Surface>>> it = map.entrySet().iterator();
        while (it.hasNext()) {
            WeakReference<Surface> ref = it.next().getValue();
            Surface s = ref != null ? ref.get() : null;
            if (s == null || s == target) it.remove();
        }
    }

    /** Wraps a Camera1 SurfaceTexture in a target Surface for the renderer. */
    private Surface camera1SurfaceFor(SurfaceTexture tex) {
        if (tex == null) return null;
        Surface existing;
        synchronized (mapLock) {
            existing = getWeak(camera1Surfaces, tex);
        }
        if (existing != null && existing.isValid()) return existing;
        Surface s = new Surface(tex);
        synchronized (mapLock) {
            putWeak(camera1Surfaces, tex, s);
        }
        return s;
    }

    /**
     * Buffer size for a Camera1 preview SurfaceTexture: what the app set on
     * the texture, else the last Parameters.setPreviewSize, else unknown.
     */
    private int[] camera1PreviewSize(SurfaceTexture tex) {
        int[] sz;
        synchronized (mapLock) {
            sz = surfaceTextureSizes.get(tex);
        }
        if (sz != null && sz[0] > 0 && sz[1] > 0) return sz;
        int w = camera1PreviewW;
        int h = camera1PreviewH;
        if (w > 0 && h > 0) return new int[]{w, h};
        return new int[]{0, 0};
    }

    /**
     * Camera1's Java setPreviewDisplay(holder) only calls holder.getSurface()
     * and hands that to the native camera, so the holder is replaced by a
     * delegating one whose getSurface() returns the proxy surface.
     */
    @SuppressWarnings("deprecation")
    private static final class ProxySurfaceHolder implements SurfaceHolder {
        private final SurfaceHolder delegate;
        private final Surface proxy;

        ProxySurfaceHolder(SurfaceHolder delegate, Surface proxy) {
            this.delegate = delegate;
            this.proxy = proxy;
        }

        @Override public void addCallback(Callback callback) { delegate.addCallback(callback); }
        @Override public void removeCallback(Callback callback) { delegate.removeCallback(callback); }
        @Override public boolean isCreating() { return delegate.isCreating(); }
        @Override public void setType(int type) { delegate.setType(type); }
        @Override public void setFixedSize(int width, int height) { delegate.setFixedSize(width, height); }
        @Override public void setSizeFromLayout() { delegate.setSizeFromLayout(); }
        @Override public void setFormat(int format) { delegate.setFormat(format); }
        @Override public void setKeepScreenOn(boolean screenOn) { delegate.setKeepScreenOn(screenOn); }
        @Override public Canvas lockCanvas() { return delegate.lockCanvas(); }
        @Override public Canvas lockCanvas(Rect dirty) { return delegate.lockCanvas(dirty); }
        @Override public void unlockCanvasAndPost(Canvas canvas) { delegate.unlockCanvasAndPost(canvas); }
        @Override public Rect getSurfaceFrame() { return delegate.getSurfaceFrame(); }
        @Override public Surface getSurface() { return proxy; }
    }

    private void log(String msg) {
        ModuleLog.log(TAG, msg);
    }
}
