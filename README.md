# VisionStab (LSPosed module)

Vision-only video stabilization for Android phones **without a gyroscope**
or electronic stabilization. Instead of relying on IMU data, it estimates
camera motion from the image itself (feature tracking) and compensates it
with a GPU transform, intercepting Camera2 sessions inside each app via
LSPosed — so it can apply to WhatsApp, Instagram, TikTok, the stock camera
or any Camera2/CameraX app.

## Status

- [x] Offline proof: FFmpeg `vidstab` two-pass stabilization produced a
      clean result on a Moto E7 Plus (no gyro hardware) — see project notes.
- [x] Phase 1: LSPosed module that substitutes Camera2 output surfaces with
      proxy `SurfaceTexture`s and renders frames to the app's original
      surface through EGL/GLES2, applying a static center crop. Proved
      surface interception works in real apps.
- [x] Phase 2: causal vision tracker on a 320x180 grayscale readback
      (coarse-to-fine block matching, weighted least-squares translation +
      rotation fit with outlier trimming), trajectory smoothing, and
      per-frame compensation (shift + aspect-correct rotation + dynamic
      zoom for coverage) fed to the shader on the GL thread with zero
      frame delay. One tracker per buffer orientation class (landscape /
      portrait), so preview and encoder streams of the same app are both
      stabilized. The module UI has an on/off switch backed by shared
      preferences read through LSPosed `XSharedPreferences`; it applies to
      camera surfaces created after the change (reopen the camera).
- [x] Phase 2.1 (0.3.0):
      - Block weights scaled by reference-block gradient energy, so flat
        regions (sky, walls) stop pulling the fit.
      - Trajectory smoothed with a cascade of two EMAs per axis: stronger
        hand-shake rejection while slow pans still pass through, at a
        cost of a slightly tighter dynamic crop.
      - UI strength slider (0-100%, default 100) stored in the same shared
        preferences; the gain scales shift/rotation before the dynamic
        zoom is computed. Read when a new camera surface is created.
      - Extra Camera2 session hooks (constrained high-speed and
        reprocessable sessions).
      - Dead proxies (camera closed, target surface invalid) are reaped
        periodically to avoid leaking EGL surfaces/textures across camera
        sessions.
      - Tracker diagnostics (inliers/blocks, mean SAD) in the periodic
        `VisionStab/GL` log line.
- [x] Phase 2.1.1 (0.3.1):
      - Output deadbands halved (shift 0.0004/0.0006, rotation 0.0005 rad):
        cuts the residual corner micro-jitter (~1.1 px at 1080p from the
        old rotation deadband) while static-scene noise tests keep
        self-induced jitter well under a pixel.
      - `fails=` counter in the periodic log line (failed matches/fits in
        the last window) to correlate visible blips with tracker dropouts.
- [x] Phase 2.1.2 (0.3.2):
      - Zoom follower eases in both directions (`ZOOM_IN_RATE=3.0`,
        `ZOOM_OUT_RATE=0.9` per second, dt-based) instead of snapping in
        and creeping back; the part of the shift/rotation the current zoom
        cannot cover yet is scaled back before sampling (`allowedRot` +
        `allowedShift`), so edges never clamp and the picture stops pumping
        during shake. Matching stops entirely at 0% strength.
      - Frame-cost telemetry appended to the periodic `comp[...]` log line:
        `glUs=avg/max`, `mtUs=avg/max`, `dtUs` (tracked frame interval).
        Used to tell readback/GPU sync cost from block-matching cost on
        the device before choosing further optimisations.
      - Session hooks no longer mutate the caller's `List<Surface>`; a
        rewritten copy is passed to Camera2. `proxyFor` is idempotent for
        surfaces that are already proxies (reused OutputConfigurations and
        retried sessions no longer get a nested proxy chain).
- [x] Phase 2.1.3 (0.3.3):
      - Zoom follower retuned: zoom-in `15/s` (was `3/s`), zoom-out `0.6/s`
        with a `0.02` deadband. Coverage for a shake peak arrives in about
        two frames at 30 fps instead of 100-150 ms of clipped compensation;
        the crop still eases out and no longer breathes with the shake.
        Local simulation (320x180, 30 fps): shake residual 0.51/0.20 px ->
        0.41/0.11 px, rotation 0.00070 -> 0.00043 rad, coverage clamps 0,
        zoom travel 0.079 -> 0.065.
      - EGL attach failures are retried instead of killing the proxy:
        `render()` no longer sets `failed=true` when `eglCreateWindowSurface`
        or `eglMakeCurrent` fails (or when a render throws while a target is
        being renegotiated); it retries on later frames while the target is
        valid, logging at most once per second (`attempts=`, `targetValid=`,
        `recovered after N attempts`). Targets the app released are still
        reaped by `sweepProxies`.
      - Temporary diagnostics (0.3.3 only) for the WhatsApp hot-flip
        `EGL_BAD_ALLOC` (`BufferQueueProducer: already connected (cur=1
        req=1)`): logs every app-side `EGL14.eglCreateWindowSurface`,
        `SurfaceTexture.release` and `Surface.release`, the new `Surface`
        created from a `SurfaceTexture`, and target/proxy identity on proxy
        create/release.
- [x] Phase 2.1.4 (0.3.4):
      - **WhatsApp hot-flip fixed (root cause confirmed from 0.3.3 logs).**
        WhatsApp re-wraps the same preview `SurfaceTexture` in a new
        `Surface` on every flip (12:23:36–42: `SurfaceTexture@5891a5c`
        proxied, target surface released, new `Surface` from the same ST
        handed to Camera2). The old proxy's EGLWindowSurface stayed
        connected to that BufferQueue (`api:1`), so the new proxy's
        `eglCreateWindowSurface` failed every frame with 0x3003
        (`cur=1 req=1`) and the preview froze. Two bugs together:
        1. `sweepProxies` was scheduled with `postDelayed(this,
           SWEEP_PERIOD_NANOS)` — Handler takes milliseconds, so the sweep
           period was 5e9 ms (~58 days) and **no proxy was ever reaped**
           since 0.3.0 (zero `proxy released` lines in the whole LSPosed
           log). Fixed with `SWEEP_PERIOD_MS = 5000`.
        2. `proxyFor` now detects a new `Surface` wrapping a
           `SurfaceTexture` that already has a proxy
           (`surfaceTextureOf` reverse map) and calls
           `renderer.releaseProxySync(old)` (EGL thread, waits) before
           creating the new proxy, so `eglDestroySurface` disconnects the
           queue first. Logs `releasing stale proxy for reused
           SurfaceTexture ...`.
      - Removed the temporary 0.3.3 EGL/release diagnostic hooks.
      - **MotoCam zoom policy reverted to 0.3.1 semantics**: zoom-in is
        immediate again (`target < current` returns the target on the same
        frame; coverage always exists, so `allowedRot`/`allowedShift` no
        longer trim compensation); zoom-out is eased at `1.2/s` dt-based
        (0.3.1: 4% per frame at 30 fps). 0.3.2/0.3.3 eased the zoom-in and
        clipped the shift/rotation until the crop caught up; on the phone
        that read as "estabiliza menos" plus jerks/catch-up. Local sim:
        shake residual 0.41/0.11 px, rotation 0.00045 rad, 0 coverage
        clamps.
- [x] Phase 2.1.5 (0.3.5):
      - **MotoCam regression traced to the 0.3.1 deadband halving.**
        User report on 0.3.4: WhatsApp flips fine, MotoCam "se desestabiliza
        más" than the previous evening's build (0.3.0). Between 0.3.0 and
        0.3.4 the only persistent difference in the stabilization path is
        the output deadband (0.0008/0.0012/0.0010 -> 0.0004/0.0006/0.0005);
        zoom policy is back to 0.3.0 semantics and the rest is EGL/surface
        lifecycle. MotoCam's preview runs noisy (6-90 failed matches per
        window, 0-22/28 inliers), and below the tracker noise floor the
        smaller deadband leaks sign-alternating noise that reads as
        constant trembling. Deadbands restored to 0.3.0 values.
      - Stabilization path is now 0.3.0 byte-for-byte in behaviour
        (`MotionTracker` identical except the `failCount` tally);
        `GlProxyRenderer` keeps the 0.3.4 WhatsApp/EGL fixes (sweep in ms,
        stale-proxy release, per-frame EGL retry) and makes the 0.3.0
        zoom-out follower (4% of the gap per frame at 30 fps) dt-based:
        `-ln(0.96) * 30 = 1.2246/s`. Zoom-in stays immediate, and the
        0.3.2-0.3.4 secondary clamp is gone with it.
      - Two "improvements" were tried locally and rejected on metrics:
        `SEARCH=16` px (to catch stronger shake) quadrupled failed frames
        in `SimStab fast` (12 vs 3 of 180) and nearly doubled residual
        rotation (0.0018 vs 0.0009 rad) by picking false matches on
        self-similar texture; holding the last compensation for 2 failed
        frames did not reduce fails and raised the peak compensation jump
        in the heavy-noise burst probe (5.96 vs 5.59 px).
      - Local numbers (320x180 sims, 0.3.5 vs 0.3.4): heavy-noise comp
        RMS 10 sigma: 0.028/0.016 px, rot 0.00033 vs 0.065/0.038 px, rot
        0.00054; flat-sky probe no longer invents t/rot compensation
        (0/0.0000 vs -0.00012/0.00051); compensation jump RMS slightly
        lower (2.33/1.47 vs 2.35/1.48 px); clean-shake residual 0.44/0.20
        px, rot 0.00107 vs 0.43/0.18 px, rot 0.00066. `TrackerChecks`
        ALL PASS.
      - `failCount` kept for the periodic `fails=` log field.

- [x] Phase 2.1.6 (0.3.6):
      - Tracker: Huber IRLS on the rigid fit (`HUBER_PX=1.0`,
        `HUBER_FLOOR=0.10`, 5 passes), motion-adaptive inlier radius (1.5
        to 2.5 px over a 4 px motion span, rotation counted at the 160 px
        half-diagonal) and a relaxed inlier floor (0.35 -> 0.28). On the
        two MotoCam clips the replay failure rate falls from 461/664 (69%)
        to 122/664 (18%) and from 259/847 (31%) to 142/847 (17%); mean
        inliers 6.7 -> 12.3 and 14.9 -> 17.7; `RideProbe` at k=1.3 goes
        from 21 failed frames (cut 37/47/60%) to 0 (53/63/77%).
      - Zoom-in is eased at 3/s (`ZOOM_IN_RATE`) instead of snapping;
        both directions share the same exponential follower. While the
        zoom catches up, `coverageFit()` scales the applied shift/rotation
        back along the same ray just enough to keep the sampled region
        inside the buffer within `COVERAGE_EPS=0.004` (~5 px of clamped
        border at 1280 px on the worst transition frame, ~1 px mean)
        instead of leaving a hard clamp.
      - Local policy probe (Ride k=1.0, 30 fps), 0.3.6 vs 0.3.5: zoom step
        per frame max 0.0070 vs 0.0389, total zoom travel 0.29 vs 0.56,
        zoom min 0.865 vs 0.829, 0 vs 3 failed frames; shake-band residual
        1.98/1.31/0.0033 vs 1.98/1.15/0.0033 (the trim gives back ~5
        points of y cut while the eased zoom catches up; x and rotation
        unchanged). At k=1.3: 0 vs 21 failed frames, cut 52/58/73% vs
        37/47/60%. On the 0.3.5 clip applied zoom maxStep 0.0823 -> 0.0092
        and rmsStep 0.0076 -> 0.0023; on the 0.3.4 clip 0.0556 -> 0.0137
        and 0.0053 -> 0.0019.
      - A 4-DOF similarity fit (scale) in the tracker was measured and
        kept out: it saved some replay frames but introduced a systematic
        rotation bias on flat scenes (FlatProbe rot -0.0007..-0.0020 rad)
        and left the heavy-noise floor higher; the IRLS rigid tracker has
        zero bias there. `TrackerChecks` ALL PASS (new checks: eased
        zoom-in, dt equivalence on both directions, min clamp, coverage
        trim fits the crop).

## Install

1. Install LSPosed (Magisk).
2. Build `app-debug.apk` (GitHub Actions workflow `build.yml` produces it
   as an artifact) and install it.
3. In the LSPosed manager, enable VisionStab and select its scope
   (camera apps). Force-stop the target app after changing scope.
4. Logs: `adb logcat | grep VisionStab` (tag `Xposed`).

> Warning: hooks modify WhatsApp/TikTok/Instagram in-memory. Use a test
> account first if you scope those apps; anti-abuse detection may react.
> Start with the stock camera / Open Camera to validate.

## Build

Requires JDK 17 and Android SDK 34. `./gradlew assembleDebug`
