# VisionStab (LSPosed module)

Vision-only video stabilization for Android phones **without a gyroscope**
or electronic stabilization. Instead of relying on IMU data, it estimates
camera motion from the image itself (feature tracking) and compensates it
with a GPU transform, intercepting Camera2 sessions and Camera1 previews
inside each app via LSPosed — so it can apply to WhatsApp, Instagram,
TikTok, the stock camera or any Camera2/CameraX/Camera1 app.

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
      per-frame compensation (shift + aspect-correct rotation + zoom for
      coverage) fed to the shader on the GL thread with zero frame delay.
      Since 0.4.7 the zoom is a fixed 1.25x crop (earlier builds used a
      dynamic zoom). One tracker per buffer orientation class (landscape /
      portrait), so preview and encoder streams of the same app are both
      stabilized. The module UI has an on/off switch and strength slider
      backed by libxposed remote preferences through `XposedService` since
      0.4.7 (earlier builds used LSPosed `XSharedPreferences`); settings
      apply to camera surfaces created after the change (reopen the camera).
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

- [x] Phase 2.1.7 (0.3.7):
      - **Universal coverage.** The module has no package whitelist; the
        LSPosed scope now covers every installed package that requests
        `android.permission.CAMERA` (44 on the test device) instead of
        four hand-picked apps, and `auto_include` (Vector-TS "include new
        apps", one row per module+user) adds newly installed camera apps
        automatically. No app selection in the manager is needed.
      - **Camera1 (`android.hardware.Camera`) preview proxied.**
        `setPreviewDisplay(SurfaceHolder)` is Java: the holder is replaced
        by `ProxySurfaceHolder`, which delegates everything and returns
        the proxy Surface from `getSurface()`. `setPreviewTexture(
        SurfaceTexture)` is native and hooked best-effort: the app's
        SurfaceTexture is wrapped in a target Surface for the renderer and
        the proxy SurfaceTexture is handed to the camera. Preview size
        comes from `SurfaceTexture.setDefaultBufferSize` (tracked for all
        SurfaceTextures now) or `Camera.Parameters.setPreviewSize`. Still
        capture and MediaRecorder recording streams are untouched; on
        Camera1 the recorded file is not stabilized, only the preview.
      - Tracker and zoom are unchanged from 0.3.6. Replay of the new
        15.0 s / 24.5 fps clip (0.3.6 build): fails 57/369 (15%), mean
        inliers 11.7/27.9, zoom min 0.816 mean 0.900 max step 0.0207,
        coverage trim 81/369 meanFit 0.9688. Local probe suite on the
        0.3.7 tree matches 0.3.6: `TrackerChecks` ALL PASS, Fail fast
        0/180, burst 24/180, Ride k=1.3 fails 0 cut 53/63/77, Policy
        k=1.0 residual 1.98/1.31/0.0033 zoom maxDz 0.0070.
      - LSPosed fork on the test device is Vector-TS (`zygisk_vector`
        v1.0, API 102, db `/data/adb/lspd/config/modules_config.db`).
        Scope changes through `/data/adb/lspd/cli` apply to new app
        processes without a reboot; the DB was backed up before the
        wholesale scope change.

- [x] Phase 2.1.8 (0.3.8):
      - **Zoom-aware tracker (similarity nuisance fit).** Store clips
        zoom while panning (1.4-2.8 % scale per frame, measured by the
        independent pixel fit): on a rigid shift+rotation model the
        periphery is 2-4 px off, the inlier count collapses to 4-7 of 28
        and the frame is dropped. The tracker now runs a second Huber
        IRLS pass with a similarity term
        (`dx = tx + a*rx - th*ry`, `dy = ty + th*rx + a*ry`). `a` is a
        nuisance parameter only and is never sent to the renderer (no
        zoom compensation is added). The similarity model is selected
        only when `|a| >= 0.004` (0.64 px at the 160 px half-diagonal)
        and it keeps at least 3 more blocks inside the motion-adaptive
        gate than the rigid model; otherwise the 0.3.7 rigid path runs
        unchanged. `FlatProbe`/`FlatProbeNoSky` keep zero rotation bias
        and `NoiseProbe` is identical.
      - Local probes on the 0.3.8 tree match 0.3.6/0.3.7 on every rigid
        probe: `TrackerChecks` ALL PASS, FailProbe fast/fastnoise 0/180,
        burst 24/180, Ride k=1.0 1.87/1.15/0.0029 fails 0, k=1.3
        2.51/1.68/0.0037 fails 0, k=0.7 1.26/0.72/0.0021, Policy k=1.0
        1.98/1.31/0.0033 zoom min 0.865 maxDz 0.0070, SimStab
        shake/fast/drift/static unchanged.
      - Replay gains (same frames, same zoom policy):
        * new 15.0 s / 24.5 fps clip: fails 57/369 -> 19/369 (5 %),
          mean inliers 11.7 -> 14.5, zoom min 0.816 -> 0.823, mean
          0.900 -> 0.886, max step 0.0207 -> 0.0156, rms step
          0.0031 -> 0.0026, coverage trim 81 -> 75 frames, meanFit
          0.9688 -> 0.9807.
        * 22.5 s / 29.5 fps clip: fails 122/664 -> 88/664 (13 %),
          mean inliers 12.3 -> 14.2, applied zoom mean 0.857 -> 0.854.
        * 19.1 s / 44.2 fps clip: fails 142/847 -> 93/847 (11 %),
          mean inliers 17.7 -> 18.7, applied zoom mean 0.880 -> 0.874.

- [x] Phase 2.1.9 (0.3.9):
      - Electronic image stabilization (EIS) pass. Real EIS estimates the
        global camera path, keeps a smooth virtual camera trajectory
        (Grundmann et al. 2011; Erturk 2002; Jia & Evans 2017 online
        constrained Kalman), warps frames to follow it and crops/zooms to
        hide the borders. The module already had vision motion estimation
        (now similarity, 0.3.8), the warp and the dynamic crop; the missing
        piece was the path smoother.
      - Translation smoothing in `MotionTracker` now uses a
        constant-velocity alpha-beta tracker (steady-state Kalman,
        critically damped, `beta = alpha^2/(2-alpha)`) instead of the
        two-stage EMA cascade, with the state projected back inside the
        +-MAX_SHIFT black-border budget every frame (estimate projection,
        as in constrained online EIS). It has zero steady-state lag on a
        constant pan: panning no longer parks the compensation against the
        clamp, so the clamp stops chopping the shake during pans. Rotation
        keeps the 0.3.8 EMA cascade (steeper high-frequency roll-off, the
        rotation estimate is noisier). `GlProxyRenderer` and `MainHook` are
        unchanged.
      - Local probes (0.3.9 vs 0.3.8): `TrackerChecks` ALL PASS, FailProbe
        fast/fastnoise 0/180, burst 24/180, comp jump rms x 2.34 -> 1.69,
        y 1.48 -> 1.23; Ride k=1.0 1.87/1.15/0.0029 -> 0.97/0.94/0.0028
        (fails 0, sat s/t 36/19 -> 0/0), k=1.3 2.51/1.68/0.0037 ->
        1.41/1.29/0.0035 (sat s/t 43/31 -> 0/4), k=0.7 1.26/0.72/0.0021
        -> 0.67/0.68/0.0021; Policy k=1.0 1.98/1.31/0.0033 -> 1.06/1.04/
        0.0029, zoom min 0.865 -> 0.906, mean 0.892 -> 0.918, sumAbs
        0.29 -> 0.21; NoiseProbe sigma=10 0.034/0.059 px; SimStab
        shake/fast/drift/static zip, clamp samples fast 4172 -> 2816,
        shake 1867 -> 18, at the cost of slightly higher residual on the
        pure high-frequency shake profile (0.45 -> 0.78 px at 320 px).
      - Replays (same frames, same zoom policy), 0.3.9: new clip fails
        19/369, sat s/t/r 0/8/15 (0.3.8: 33/114/19), meanAbs s 0.0066
        t 0.0134 (0.3.8: 0.0243/0.0367), coverage trim active 45/369
        (0.3.8: 75), applied zoom mean 0.931 (0.3.8: 0.886). v35 clip:
        fails 88/664, sat 1/12/157, trim 110/664, zoom mean 0.911. v1243
        clip: fails 93/847, sat 1/44/104, trim 167/847, zoom mean 0.915.
        Independent pixel check (`CompareTracks`): rot hp rms 0.00754 ->
        0.00758, peak 0.03408 -> 0.03289.
      - Universal scope: 44 camera packages added for mid=32 through
        `/data/adb/lspd/cli scope add` (every on-device package declaring
        `android.permission.CAMERA`, user 0) plus the `auto_include` row
        32|0. `auto_include` covers every later install regardless of
        permission: `com.androidcode.app` entered the scope by itself and
        the table now has 45 rows. `scripts/scope_all.sh` reproduces the
        setup on any Vector-TS device.

- [x] Phase 2.2.0 (0.4.0):
      - **Portrait tracking uses the full vertical field.** The tracker now
        has two square-pixel geometries: 320x180 landscape and 180x320
        portrait with a 4x7 block grid. Previously portrait buffers were
        centre-cropped to the landscape 16:9 band (only ~31.6 % of their
        vertical field was tracked). The tracking FBO is allocated 320x320
        and the readback/crop shader adapts to the active geometry
        (aspect-preserving centre crop only when the buffer is not 9:16).
      - **Motion-time and GL-thread performance.**
        * Coarse/refine SAD candidates are ordered centre-out and the motion
          predicted from the previous accepted frame is evaluated first, so
          the exact early-exit bound is tight immediately (same search
          result, fewer pixel comparisons).
        * Auto-exposure brightness drift is removed before SAD via a global
          frame-to-frame bias; blocks with low gradient energy keep a small
          weight.
        * The GL thread runs at `THREAD_PRIORITY_DISPLAY`.
        * `createProxy` timeout/cancellation cannot leave orphan textures;
          stale-proxy teardown is queued on the GL handler instead of
          blocking the caller up to 500 ms, and is ordered before the new
          proxy creation (WhatsApp hot camera flip still works).
        * Callbacks guard against a released proxy and the tracking FBO is
          always unbound in `finally`, so a render error cannot leak FBO
          state into the next draw.
      - **Lifecycle / robustness / universal Camera2 coverage.**
        * All Surface/SurfaceTexture/MediaRecorder/MediaCodec caches in
          `MainHook` are synchronized `WeakHashMap`s with weak back-references
          where values point at keys; renderer-owned proxy
          SurfaceTextures/Surfaces are excluded from size-tracking hooks.
        * `addTarget` may create/look up a proxy; `removeTarget` is
          lookup-only. Creation is serialized so concurrent hooks cannot
          create duplicate proxies.
        * Session hooks no longer mutate the caller's
          `OutputConfiguration` objects. They build copies (hidden copy
          constructor with public/reflection-field fallback) and new
          `SessionConfiguration` objects preserving input configuration,
          session parameters and color space. HDR/dynamic-range output
          configurations and HDR session color spaces pass through untouched
          (unless a proxy already exists for the surface), preserving
          HDR/10-bit behavior.
        * Formats are allow-listed for proxying (PRIVATE, RGBA/RGBX/RGB565,
          plus unknown surfaces only when preview/encoder/Camera1/
          SurfaceTexture-backed). JPEG/YUV/RAW ImageReader outputs and other
          formats pass through.
        * `SurfaceUtils` queries now use the hooked app's class loader
          instead of the module's class loader.
        * `MediaCodec.configure` sizes and `createInputSurface` surfaces are
          tracked; HDR/10-bit encoder surfaces (BT2020, PQ/HLG transfer,
          HDR static/10+ info, `bit-depth > 8`, HEVC/VP9/AV1 10-bit profiles)
          pass through untouched. MediaRecorder surfaces also learn their
          size if `setVideoSize` is called after `getSurface`.
      - **Universal scope automation.** `scripts/scope_all.sh` now supports a
        user id argument, finds the Vector CLI at `/data/adb/lspd/cli` or
        `/data/adb/lspd/bin/cli`, enables the module, batches `scope add`,
        and looks for `sqlite3` in PATH/LSPosed/root-manager/Termux paths
        before writing `auto_include`. The module UI adds an «Aplicar alcance
        universal (root)» button that runs the same script via `su` and shows
        the result. The module version fallback was fixed and Zoom's scope
        package corrected to `us.zoom.videomeetings`.
      - Known limits: Camera1 recording is still not stabilized (preview
        only); HDR/10-bit encoder and HDR camera output streams are passed
        through rather than stabilized; `auto_include` needs a `sqlite3`
        binary available to root (otherwise the current scope is applied
        and the button reports a warning).
      - Verification: all Java sources compile with `javac` (API 34 + Xposed
        API 82). MotionTracker and the zoom/coverage math were exercised with
        a local synthetic probe (landscape/portrait shake, band-mask +
        exposure, pure shake; 71-82% jitter reduction, 0 failed frames; all
        zoom/coverage checks pass). Full Android/Gradle build and on-device
        EGL/camera behavior still need CI and device testing.

- [x] Phase 2.2.1 (0.4.1):
  - **Recording cadence judder fixed (encoder PTS).** Analysis of the latest
    MotoCam clip (`VID_20261229_191617495.mp4`, 651 frames, 21.6 s, mean
    30.14 fps) showed synthetic timestamp jitter: 63/651 intervals >= 38 ms
    (max 59.9 ms) and 21 < 28 ms, yet motion magnitude was independent of
    the reported interval (dt medians were 32.2-32.8 ms in all four motion
    quartiles; the 60 ms gap carried normal 1-frame motion). Pre-module
    MotoCam 60 fps clips (Dec 16-19) show exact 16.7 ms cadence (e.g. 816
    frames, 0 intervals >= 38 ms) and SmoothCam's own 30 fps clip has 33.3 ms
    cadence (only 3/543 >= 38 ms), so the camera capture is steady; the
    module's encoder proxy was stamping frames with
    `eglSwapBuffers` queue time on the shared GL thread. `GlProxyRenderer`
    now captures `SurfaceTexture.getTimestamp()` (camera sensor PTS) after
    `updateTexImage` and forwards it with `EGLExt.eglPresentationTimeANDROID`
    before swapping each encoder proxy (monotonic fallback to `nanoTime` if
    missing; preview/display proxies untouched, HDR/10-bit encoders still
    pass through). MediaCodec now writes the sensor cadence to the MP4
    instead of GL scheduling jitter.
  - **Tracker failures freeze instead of decaying (`MotionTracker.hold()`).**
    During the recording window LSPosed logged 20, 33 and 17 failed matches
    per 90 frames while panning. `fadeOut()` moved the crop by 20 % of the
    pending offset on every failed frame, so a burst of failures drifted the
    virtual camera and each re-acquisition jumped back. Match/fit failures
    now hold the current compensation unchanged; `fadeOut()` remains only for
    real timestamp gaps (`dt <= 0` or `> 0.5 s`). Replaying raw pre-module
    clips and the latest clip against an offline-measured raw camera path:
    residual jitter reduction improved 24.7 -> 43.4 % (1219), -42.3 -> 16.1 %
    (1218), 4.2 -> 16.1 % (SmoothCam) and 25.2 -> 30.3 % (latest clip), with
    0 compensation movement on failed frames.
  - Tracker filter/clamp variants (lower cutoff, larger `MAX_SHIFT`/
    `MAX_ROT`, lower `ZOOM_MIN`) were simulated with the renderer's zoom/
    coverage follower and gave no consistent gain (larger limits worsened
    1218 and barely changed applied residual after coverage trim), so 0.4.0
    smoothing/crop values are kept.
  - Verification: all Java sources compile with `javac -Xlint:all`, the
    synthetic Probe passes all 5 sequences and zoom/coverage checks (0 fails,
    71-82 % jitter reduction). On-device build/EGL behavior is verified via
    CI and a fresh recording after install (the new PTS path cannot be
    exercised without the camera UI).

- [x] Phase 2.2.2 (0.4.2):
  - **Wider, smarter block search eliminates textured failure bursts.**
    Replaying the 0.4.1 clip (`new1229`, 450 frames) showed failed matches at
    frames 296-310 (9 + 5 consecutive) even though those frames had good
    texture/brightness (gradient ~52-62 vs normal 25-60), so the 12 px search
    window was too small for the pan. `SEARCH=18` (5.6 % of frame width per
    frame), coarse sampling every 2 px and full-resolution refinement of the
    **two best separated coarse peaks** remove those bursts: `new1229` goes
    from 19/450 failures (4.2 %) to 0/450. `raw1219` keeps 27/936 failures
    (2.9 %) in genuinely low-texture frames; `raw1218` 4 -> 1 and `raw1217` 0.
    Block grids keep a 29 px rim (`HALF+SEARCH+REFINE+1`), including the
    portrait grid (was 24 px); all grids remain symmetric about the centre.
    Synthetic ground-truth benchmark (same 250-frame sequences):
    `fastpan_s0` fails 15 -> 3, residual jitter reduction 24.0 -> 31.8 % and
    rotation reduction 36.3 -> 56.8 %; `fastpan_s6` fails 26 -> 6, 20.4 ->
    33.7 % / 6.3 -> 29.9 %; `shake_s0` fails 16 -> 0, 38.3 -> 57.5 % /
    17.1 -> 52.6 %; `stress_sharp` 12 -> 1; `stress_blur` 12 -> 3. Replay
    tracker cost is ~4-5 ms/frame in the local JVM (0.4.1 ~2 ms), within the
    33 ms camera budget on the test device.
  - **Affine nuisance fit absorbs rolling-shutter shear (jello).** The
    rotation-aware rigid/similarity fit turns row-dependent rolling-shutter
    displacement during fast pans into biased rotation. A weighted affine
    fit (`dx = tx + a*rx + b*ry`, `dy = ty + c*rx + d*ry`) is now run with
    Huber IRLS and selected only when it explains at least two more inliers
    than the rigid/similarity fit; rotation is read from the x-dependent
    `c` term, which row shear cannot fake, and the scale/shear terms remain
    nuisance parameters (never sent to the renderer). Bounds are tightened
    (scale < 0.12, shear < 0.20/0.25) with similarity/rigid fallback. On
    synthetic tests affine improves skew-0.6 rotation reduction (e.g.
    `fastpan_s6` 29.9 %, `shake_s6` 17.2 %) without hurting skew-0 scenes;
    it is selected on nearly all frames and changes rotation ~0.004 rad
    mean. **Per-row shader rolling-shutter correction was investigated and
    rejected:** without a measured sensor readout time / gyro it would risk
    over-correcting and cannot be verified on this device; the affine fit
    reduces the rotation bias without synthesising unobserved rows.
    Hardware EIS advertised by the camera HAL is left passive (the phone has
    no gyroscope, and the HAL advertises no usable EIS stream).
  - **Bounded failure coasting while tracking is lost.** On the first two
    failed frames the virtual camera now coasts the last accepted velocity
    (decay 1 then 0.5, clamped) before falling back to the 0.4.1 hold.
    Longer bursts still hold; measured synthetic and replay residuals
    improve slightly (e.g. `fastpan_s0` 30.4 -> 31.8 %, `fastpan_s6`
    31.4 -> 33.7 %) with no extra failures.
  - **Zoom hold envelope (`hold05_12`) stops crop pumping.** The old 3/s
    zoom-in follower chased every shake frame, causing repeated zoom
    reversals and coverage trims on 12-22 % of frames. The zoom request now
    has a peak-hold envelope: tighten immediately, hold the tightest request
    for 0.5 s, then release at 0.25/s clamped to the current request; the
    rendered zoom follows at 12/s inward and 1.2246/s outward with
    `coverageFit()` still protecting every frame. Local policy simulation
    with the new tracker across six clips: coverage trim frames
    `new1229` 15.8 -> 1.6 %, `raw1219` 12.0 -> 2.7 %, `raw1218` 22.4 ->
    7.1 %, `raw1217` 13.5 -> 2.6 %, `smoothcam` 16.9 -> 3.1 %, `out1229`
    17.5 -> 3.1 %; zoom reversals roughly 28 -> 16 on `new1229`, with mean
    zoom ~0.86-0.90.
  - **Seamless preview/encoder handoff.** The device LSPosed log confirmed
    the 1280x720 preview claimed the tracking source first and the
    1920x1080 encoder never took over while preview was live. The encoder
    stream is now preferred as soon as it is live; a live handoff preserves
    the filter path, current compensation and zoom state, and resets only
    the template timestamp. Releasing a source proxy preserves state when
    another live tracking candidate of the same orientation exists
    (otherwise it clears). This removes the stabilization jump/reset when
    recording starts or when preview/encoder proxies swap.
  - Verification: all Java sources compile with `javac` (Android API 34 +
    Xposed API 82; only the pre-existing `MainActivity` deprecation
    warnings). Local `Probe` passes all 5 landscape/portrait sequences and
    zoom/coverage checks (0 failed frames, 71-82 % jitter reduction).
    Zoom-envelope reflection test passes hold/clamp checks. Known limits
    unchanged: Camera1 recording is preview-only, HDR/10-bit streams pass
    through, low-texture motion can still defeat matching, and the affine
    fit is not a substitute for per-row rolling-shutter correction.
- [x] Phase 2.2.3 (0.4.3):
  - **Rotation alpha-beta filter stops panning from winding against the
    clamp.** Rotation previously used a cascade of two EMAs whose lag grew
    during a sustained rotation pan, building counter-rotation until the
    crop clamp pinned it. It now uses the same constant-velocity alpha-beta
    form as translation, with a fixed 0.70 Hz cutoff and a reduced velocity
    gain (0.25 of the critically damped beta), projected back inside
    `MAX_ROT` every frame. The lower cutoff and slower velocity pole keep
    high-frequency jitter from the noisier rotation estimate out, while a
    steady rotation pan converges to zero lag instead of saturating the
    clamp.
  - **Offline sweep and replay evidence.** A filter sweep over six real
    device clips and ten synthetic scenes selected the fixed 0.70 Hz /
    0.25-beta configuration with projection. Replaying the full tracker on
    the clips keeps tracker failures and shift reduction unchanged and
    improves rotation jitter reduction on all six: `new1229` 40.9 -> 49.8 %,
    `raw1219` -18.7 -> -15.1 %, `raw1218` 14.6 -> 15.7 %, `raw1217` 14.2 ->
    18.0 %, `smoothcam` -46.6 -> -36.8 %, `out1229` 10.1 -> 15.1 %. On the
    synthetic scenes most improve (`smooth` +8.1, `lowtex` +4.3,
    `stress_blur` +2.3, `shake_s6` +2.3, `fastpan_s6` +1.6 percentage
    points), with small rotation-reduction regressions on `fastpan_s0`
    (-2.5), `shake_s0` (-2.5) and `stress_sharp` (-3.6) and no new failures
    or clamp saturation. The tradeoff gives up some synthetic high-frequency
    rotation smoothing for large real-clip pan gains. This does not change
    translation, zoom, coverage, or failure handling.
  - Verification: all module Java sources compile with `javac` (Android API
    34 + Xposed API 82). Known limits unchanged.
- [x] Phase 2.2.4 (0.4.4):
  - **Fix recordings reporting a ~30 minute duration and failing to play.**
    Since 0.4.1 the module forwards camera sensor timestamps to the encoder
    via `eglPresentationTimeANDROID` to remove GL queue-time cadence jitter.
    On the test device Camera2 reports sensor timestamps in the
    `elapsedRealtime` (`CLOCK_BOOTTIME`) timebase, while EGL and
    MediaRecorder audio use the monotonic timebase. Deep sleep makes the two
    clocks diverge; the MP4 muxer normalizes audio to zero and preserves the
    difference as a leading empty edit on the video track, so a 5-14 s clip
    gets a ~1800 s container duration with the video starting at ~1794 s and
    players refuse to play it.
  - **Evidence.** Six affected Moto gallery trash recordings from 2026-12-30
    21:18-21:25 show normal video/audio stream durations (1.5-15.1 s) but
    format durations of 1796-1810 s, video `start_time` of 1794.54-1794.64 s,
    audio starting at 0, and an MP4 edit list with a ~1794.5 s empty edit on
    the video track.
    Earlier recordings made before 0.4.1 have video and audio starts within
    0-32 ms. At diagnosis the device clocks differed by ~1825 s, matching the
    cumulative deep-sleep skew. The bug is independent of the rotation/filter
    changes and affects both 0.4.2 and 0.4.3.
  - **Fix.** Detect whether the frame sensor timestamp matches monotonic
    `System.nanoTime()` or `SystemClock.elapsedRealtimeNanos()` by comparing
    it against both clocks at the current frame, and convert
    `elapsedRealtime` stamps to the monotonic timebase before forwarding them
    to the encoder. This keeps the exact sensor cadence (the original reason
    for forwarding PTS) while matching the EGL/audio timebase, so the muxer
    produces normal 0-based video timestamps again. The existing fallback and
    strictly-monotonic clamp remain unchanged.
  - Verification: full module Java sources compile with `javac` (Android API
    34 + Xposed API 82); rotation/filter benchmarks are unchanged. Known
    limit: clips already recorded with the skewed edit list need a remux to
    remove the empty edit; the module fix applies to new recordings.

- [x] Phase 2.2.5 (0.4.5):
  - **Universal encoder clock alignment.** `EncoderPtsAligner` replaces the
    one-shot monotonic/elapsedRealtime comparison for encoder input surfaces.
    It maps monotonic and `elapsedRealtime` sensor stamps onto the monotonic
    EGL/MediaRecorder timebase across deep-sleep skew, anchors a vendor-
    specific sensor clock once with a constant offset (keeping the exact
    frame cadence), re-anchors on a clock reset or timebase jump, and falls
    back to render time for missing, duplicate, or backwards stamps without
    injecting a 1 ms-per-frame monotonic clamp.
  - **Texture-confident rotation.** Low-texture scenes made the rotation
    estimate noise-dominated and could increase rotation jitter. Rotation
    output now fades in with a slow average block-texture gain
    (`ROT_TEX_FULL` = 18 on the 0-255 gradient scale): normally textured
    scenes are unchanged, while low-texture scenes reduce noisy rotation
    instead of amplifying it. The gain is slow so it does not modulate
    rotation amplitude from frame to frame.
  - **Offline replay evidence.** Tracker jitter reduction on the real clips
    is unchanged for translation and improves rotation on `smoothcam`
    -36.8 -> +4.7 %, `raw1219` -15.1 -> +0.5 %, `raw1217` 18.0 -> 20.3 %,
    `raw1218` 15.7 -> 16.9 %, with `new1229` (49.8 %) and `out1229` (15.1 %)
    unchanged. Synthetic scenes are unchanged except `lowtex` rotation
    14.3 -> 25.5 %; no new failures or step/clamp saturation. Local `Probe`
    passes all five landscape/portrait sequences and zoom/coverage checks.
  - Verification: full module Java sources compile with `javac` (Android API
    34 + Xposed API 82; only the pre-existing MainActivity deprecation
    warning). The standalone `EncoderPtsAligner` clock cases
    (monotonic, elapsedRealtime, unknown clock, missing/duplicate/backwards
    stamp, reset, jump, deep-sleep gap) all pass. Known limits unchanged:
    Camera1 recording is preview-only, HDR/10-bit streams pass through, and
    low-texture motion can still defeat matching.

- [x] Phase 2.2.6 (0.4.6):
  - **Broader phone / camera-pipeline compatibility (tracker unchanged).**
  - **Persistent MediaCodec input surfaces.** Track encoder/decoder roles
    from `createEncoderByType`, `createDecoderByType` and
    `createByCodecName`, and associate input surfaces passed through
    `configure(format, surface, ...)` or API 34 `setInputSurface()`. Apps
    that reuse persistent input surfaces now get the configured buffer
    size, encoder PTS forwarding, encoder tracking precedence and HDR/10-bit
    passthrough. Decoder output surfaces are never misclassified.
  - **MediaRecorder profile sizes.** Read the video dimensions from
    `setProfile(CamcorderProfile)` and `setVideoProfile(VideoProfile)` as
    well as `setVideoSize()`, so recorders that set size in native code get
    the right proxy geometry, including surfaces handed out before the size
    call.
  - **EGL config fallback.** If an OEM driver rejects the preferred
    RGBA8888 + `EGL_RECORDABLE_ANDROID` config, fall back to RGB888 +
    recordable, RGB888, then RGB565 instead of disabling all stabilization.
    A restricted `Process.setThreadPriority` can no longer abort EGL init.
  - **Geometry / classification fallback.** When hidden
    `SurfaceTexture.getBufferSize()` is blocked or missing, use the applied
    configured camera/encoder buffer size before the target EGL surface
    size, avoiding wrong aspect/buffer orientation from a letterboxed
    preview View. If hidden `SurfaceUtils` classification is missing on
    older ROMs, non-passthrough camera streams remain proxyable and eligible
    as tracking sources, with the encoder still taking over when live.
  - Verification: full module Java sources compile with `javac` (Android
    API 34 + Xposed API 82; only the pre-existing MainActivity deprecation
    warning). `Probe` passes all five landscape/portrait sequences and
    zoom/coverage math; all nine `EncoderPtsAligner` clock cases pass.
    Tracker/filter code is unchanged, so offline real-clip and synthetic
    metrics remain those of 0.4.5. Known limits unchanged: Camera1 recording
    is preview-only, HDR/10-bit streams pass through, and low-texture motion
    can still defeat matching.

- [x] Phase 2.2.7 (0.4.7):
  - **Modern libxposed API 101/100 migration (no legacy Xposed API 82).**
    `MainHook` now extends `io.github.libxposed.api.XposedModule`, with the
    entry declared in `META-INF/xposed/java_init.list` and
    `META-INF/xposed/module.prop` (`minApiVersion=101`,
    `targetApiVersion=101`, `staticScope=false`, `exceptionMode=protective`).
    Removed `assets/xposed_init`, the legacy Xposed manifest metadata
    (`xposedmodule`, `xposedminversion`, `xposedsharedprefs`,
    `xposedscope`) and the unused `xposed_scope` resource array.
    `XpHook` adapts API 101 interceptor chains to the existing
    before/after callback shape, logs callback exceptions protectively and
    enumerates overloaded methods/constructors across the class hierarchy.
    `ModuleLog` routes logs through `XposedInterface.log` (framework module
    log) with an Android `Log` fallback. Hidden `SurfaceUtils` calls use
    `getInvoker(Method)` instead of `XposedHelpers.callStaticMethod`.
  - **Remote preferences through `XposedService` (service 101.0.0).**
    `MainHook.moduleEnabled()` reads the `visionstab` group with
    `getRemotePreferences()` and falls back to enabled/100% if the service
    is unavailable. `MainActivity` registers `XposedServiceHelper` once,
    writes the remote group, migrates existing local `visionstab` values
    when the remote group has none yet, and displays the framework/API and
    service connection status. Local preferences remain a UI fallback, but
    hooked apps only read the framework remote group while the service is
    connected; changes still take effect on newly created camera surfaces.
  - **Build toolchain.** `compileSdk 36`, `buildToolsVersion "36.0.0"`,
    AGP 8.10.1 and Gradle 8.11.1 (required by service 101.0.0's minCompileSdk
    36); `targetSdk` remains 34 and `minSdk` 28. The service AAR contributes
    its `${applicationId}.XposedService` provider to the merged manifest.
    Version 0.4.7 (versionCode 20).
  - **Horizontal wrist-motion stability.** The previous fixed crop work is
    kept as a constant 1.25x center crop (`FIXED_ZOOM_INV = 0.80f`) with
    dynamic zoom state/policy removed; `coverageFit()` remains only as a
    safety clamp. Axis-specific shift/step budgets give horizontal motion
    more room than vertical (`MAX_SHIFT_S=0.08`, `MAX_SHIFT_T=0.06`,
    `MAX_STEP_SHIFT_S=0.075`, `MAX_STEP_SHIFT_T=0.06`, `MAX_ROT=0.05`,
    `MAX_STEP_ROT=0.04`). The gray readback shader now box-downsamples 3x3
    via `uTexel` before block matching to reduce aliasing/noise.
  - **Adaptive SAD acceptance.** Live 0.4.6 logs showed mean SAD 22-28 with
    high inliers (15-22 of 28 blocks) yet 59-83 of 90 frames failing the
    old strict SAD gate. `MotionTracker` keeps `MAX_SAD_PER_PIXEL=20` and
    accepts up to `MAX_SAD_RELAXED=32` only when inliers are at least 50%
    of blocks and slow texture is above half-texture (`TEX_HALF`).
  - Verification: full module Java sources compile with `javac` against
    Android API 34 + libxposed API 101.0.1 + service 101.0.0 + interface
    101.0.0. `Probe` passes the fixed-crop/coverage checks. Offline replay
    (synthetic suite + stored real clips) with the relaxed SAD gate kept
    synthetic failure counts unchanged (fastpan 3/6, shake 0/1, stress 1/3,
    fastpan_blur 2, shake_blur 1, lowtex 10, smooth 149) and translation
    residual within ~1.7 percentage points of baseline; rotation residuals
    were mostly unchanged. `new1444` is the already-stabilized output of the
    previous build, so its second-pass replay is not raw-motion evidence.
  - **Device verification (Moto E7 Plus, Vector-TS 1.0 / API 102).**
    Installed 0.4.7 (versionCode 20); Vector loads `MainHook` through
    `VectorModuleManager` (new module path, no legacy bridge). Logcat shows
    `api=102 framework=Vector 1.0` in Moto camera, WhatsApp and Instagram
    with all hook groups installed. Moto camera created proxies for its
    1280x720 preview and 1920x1080 encoder; `comp[landscape]` logs report
    `zoom=0.8 gain=1.0`, `tex=`, `glUs` ~5-6 ms and `mtUs` ~5.6 ms. The UI
    reports `Servicio Xposed conectado: Vector 1.0 (API 102)`. Toggling the
    switch off made a restarted camera log `disabled in module settings,
    passing new surfaces through`, confirming remote preferences round-trip
    through `XposedService`; the switch was restored to enabled.
    Modern API logs appear in logcat with tags `VisionStab` / `VisionStab/GL`
    (the Vector module log file may only show framework loader lines).
    A fresh horizontal wrist-motion clip is still pending.

- [x] Phase 2.2.8 (0.4.8):
  - **libxposed API 102 migration.** `MainHook` and helpers compile against
    `io.github.libxposed:api:102.0.0` and the app uses
    `io.github.libxposed:service:102.0.0`; `module.prop` declares
    `minApiVersion=102` and `targetApiVersion=102`. API 102 adds optional
    hot-reload and scope service APIs; this module does not opt into hot
    reload and keeps the existing `XposedService` remote-preferences flow.
  - **Build toolchain.** API 102 artifacts require `minCompileSdk 37`, so
    `compileSdk 37`, `buildToolsVersion "37.0.0"`, AGP 9.5.3 and Gradle
    9.6.0; `targetSdk` stays 34 and `minSdk` 28. Version 0.4.8
    (versionCode 21).
  - Verification: full module Java sources compile with `javac` against
    Android API 34 + libxposed API 102.0.0 + service 102.0.0 + interface
    102.0.0. CI run `53019401854` built the APK with `compileSdk 37`,
    AGP 9.5.3 and Gradle 9.6.0. The installed 0.4.8 APK (versionCode 21)
    contains `minApiVersion=102`, `targetApiVersion=102` and the `MainHook`
    entry. On Vector-TS 1.0 (framework API 102), Moto camera services load
    `MainHook` through `VectorModuleManager` and log
    `api=102 framework=Vector 1.0`; preview and encoder proxies are created
    and `comp[landscape]` logs report `zoom=0.8 gain=1.0` with normal
    `glUs`/`mtUs`. The UI reports
    `Servicio Xposed conectado: Vector 1.0 (3146) ... (API 102)`, and
    toggling the switch off made a restarted camera log `disabled in module
    settings, passing new surfaces through`; it was restored to enabled.
    A fresh horizontal wrist-motion clip is still pending.

## Install

1. Install a modern libxposed-compatible framework (recent LSPosed,
   Vector-TS `zygisk_vector`, or another framework implementing libxposed
   API 102 and the `XposedService` provider). Legacy API 82-only and API 101
   frameworks cannot load 0.4.8; 0.4.7 remains the API 101 build. The
   scripted path below is `/data/adb/lspd/cli`.
2. Build `app-debug.apk` (GitHub Actions workflow `build.yml` produces it
   as an artifact) and install it.
3. Enable VisionStab. Scope:
   - LSPosed manager: add every app that uses the camera (or add them one
     by one). The module hooks every Camera2/Camera1 preview target in
     whichever process it is loaded into.
   - Vector / Vector-TS, all camera-capable apps on user 0 (no per-app
     selection):
     * In the VisionStab app, tap **«Aplicar alcance universal (root)»**
       (runs the bundled `scope_all.sh` via `su` and shows the result), or
       run from a root shell:
       ```sh
       su -c 'sh scripts/scope_all.sh'
       # optional user id: su -c 'sh scripts/scope_all.sh 10'
       ```
     The script enables the module, enumerates every package declaring
     `android.permission.CAMERA` for the user, calls
     `/data/adb/lspd/cli scope add` in batches, and writes the
     `auto_include` row (the CLI equivalent of the manager's "include new
     apps" toggle). `auto_include` needs a `sqlite3` binary accessible to
     root (it checks PATH, LSPosed/root-manager dirs and Termux); without
     it the current camera apps are still added and the script/button warns
     that new installs will not be included automatically. Stock LSPosed
     has no CLI: add the camera apps you use manually in the manager's
     scope screen. The module intentionally declares no static scope list
     and never selects all camera apps by itself.
   Force-stop the app (or just reopen it) after it enters the scope;
   scope changes apply to new processes and need no reboot.
4. Open VisionStab and verify the status shows the Xposed service connected
   (`XposedService`); if it shows local fallback, the framework did not
   deliver the service binder and hook settings remain at defaults
   (enabled, 100%). Logs: modern API modules log to logcat with tags
   `VisionStab` and `VisionStab/GL` (`adb logcat -s VisionStab
   VisionStab/GL`); the framework module log file may only show loader lines.

> Warning: hooks modify WhatsApp/TikTok/Instagram in-memory. Use a test
> account first if you scope those apps; anti-abuse detection may react.
> Start with the stock camera / Open Camera to validate.

## Build

Requires JDK 17, Android SDK 37 (`platforms;android-37.0` and build-tools
37.0.0), AGP 9.5.3 and Gradle 9.6.0. `gradle assembleDebug` (or use the
GitHub Actions workflow, which builds the debug APK).
