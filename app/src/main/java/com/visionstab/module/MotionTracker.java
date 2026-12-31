package com.visionstab.module;

/**
 * Block-matching motion estimator on a small square-pixel grayscale frame.
 *
 * Two geometries are supported so portrait video is not tracked through a
 * thin horizontal strip:
 *   - landscape buffers: 320x180 with a 7x4 grid of blocks;
 *   - portrait buffers:  180x320 with a 4x7 grid of blocks.
 * In both cases pixels are square (the renderer centre-crops the buffer to
 * the tracker's aspect ratio) and the supplied gray buffer has exactly
 * width*height bytes, row 0 at the top of the cropped view.
 *
 * Each frame is matched coarse-to-fine (subsampled SAD over +-SEARCH, then
 * full-resolution refinement and a parabola subpixel step). Candidate order
 * is chosen so the early-exit bound becomes tight immediately: the motion
 * predicted from the previous frame is tried first during the coarse pass,
 * and offsets are visited from the centre out during refinement. Early exit
 * is exact (a candidate whose partial SAD already reaches the best can never
 * win), so ordering changes speed, not the search result. Auto-exposure
 * brightness offsets are removed before SAD. The block displacements are
 * fitted with a rotation-aware weighted least-squares model
 * (dx = tx - th*ry, dy = ty + th*rx): first with 5 Huber IRLS passes so
 * blur/shutter/zoom-parallax outliers cannot drag the model, then the
 * inliers are re-selected with a motion-adaptive radius (1.5 to 2.5 px) and
 * refitted. A similarity nuisance fit handles zoom/dolly expansion; an
 * affine nuisance fit also absorbs rolling-shutter row shear and finds
 * rotation from the x-dependent y term (c), which row shear cannot fake.
 * Affine is selected only when it explains at least two more inliers than
 * the rigid/similarity fit. Flat blocks (low gradient energy) get a small
 * weight so a featureless sky or wall cannot drag the fit.
 *
 * Translation follows the camera path with a constant-velocity alpha-beta
 * tracker (steady-state Kalman filter, critically damped): unlike a low-pass
 * cascade it has zero steady-state lag on a constant pan, so an intentional
 * pan does not park against the compensation clamp and keep the crop margin
 * pinned. Its state is projected back inside the clamp budget every frame
 * (black-border constraint), as in online EIS Kalman filtering. Rotation
 * uses the same alpha-beta form with a fixed 0.70 Hz cutoff and a reduced
 * velocity gain (0.25 of the critically damped beta): a steady rotation pan
 * does not build up counter-rotation against the crop clamp, while the lower
 * cutoff and slower velocity state avoid passing the high-frequency jitter
 * that dominates the noisier rotation estimate. Rotation output is also
 * scaled by a slowly adapted texture-confidence gain: on low-texture scenes
 * the rotation fit is noise-dominated, so fading rotation out avoids adding
 * rotation jitter instead of removing it. Its state is projected inside the
 * same clamp budget.
 *
 * Output (buffer fractions, s right and t down; angle in radians in the
 * same sense):
 *   [0] sampling shift along s that cancels the high-pass motion
 *   [1] sampling shift along t
 *   [2] sampling rotation
 * i.e. the stabilised view samples frame(q + shift) rotated by +rot about
 * the buffer centre. Call process() from one thread; the returned array is
 * reused by the next call.
 */
public class MotionTracker {

    public static final int LANDSCAPE_W = 320;
    public static final int LANDSCAPE_H = 180;
    public static final int PORTRAIT_W = 180;
    public static final int PORTRAIT_H = 320;

    private static final int BLOCK = 16;
    private static final int HALF = BLOCK / 2;
    // 18 px at 320x180 = 5.6% of frame width per frame. The 0.4.1 12 px
    // window left 9-14 frame failure bursts on hand-held MotoCam clips when
    // pan speed exceeded 3.75%/frame. Coarse matching now samples every 2 px
    // and refines the two best separated coarse peaks at full resolution, so
    // the wider search does not fall into the nearest false peak.
    private static final int SEARCH = 18;
    private static final int REFINE = 2;
    private static final int COARSE_STEP = 2;
    private static final int MAX_BLOCKS = 32;
    // 7x4 / 4x7 block centres, symmetric about the frame centre so the
    // rotation term of the fit is not biased by an off-centre sample cloud.
    // Every centre keeps at least HALF+SEARCH+REFINE+1 = 29 px rim inside
    // the frame (search + refine + subpixel + half block).
    private final int W;
    private final int H;
    private final int[] gridX;
    private final int[] gridY;
    // Coarse and refine candidate offsets sorted by distance from the centre.
    private static final int[] COARSE_DX = new int[361];
    private static final int[] COARSE_DY = new int[361];
    private static final int[] REFINE_DX = new int[25];
    private static final int[] REFINE_DY = new int[25];

    static {
        int n = 0;
        for (int dy = -SEARCH; dy <= SEARCH; dy += COARSE_STEP) {
            for (int dx = -SEARCH; dx <= SEARCH; dx += COARSE_STEP) {
                COARSE_DX[n] = dx;
                COARSE_DY[n] = dy;
                n++;
            }
        }
        sortByDistanceSquared(COARSE_DX, COARSE_DY, n);
        n = 0;
        for (int dy = -REFINE; dy <= REFINE; dy++) {
            for (int dx = -REFINE; dx <= REFINE; dx++) {
                REFINE_DX[n] = dx;
                REFINE_DY[n] = dy;
                n++;
            }
        }
        sortByDistanceSquared(REFINE_DX, REFINE_DY, n);
    }

    private static void sortByDistanceSquared(int[] dxs, int[] dys, int n) {
        for (int i = 1; i < n; i++) {
            int x = dxs[i];
            int y = dys[i];
            int d2 = x * x + y * y;
            int j = i - 1;
            while (j >= 0) {
                int ex = dxs[j];
                int ey = dys[j];
                if (ex * ex + ey * ey <= d2) break;
                dxs[j + 1] = ex;
                dys[j + 1] = ey;
                j--;
            }
            dxs[j + 1] = x;
            dys[j + 1] = y;
        }
    }

    // Fixed 1.25x crop (zoomInv = 0.80 in GlProxyRenderer) leaves roughly 9%
    // per side after rotation in landscape. Horizontal wrist shake is much
    // larger than vertical (about 7.3% vs 4.0% of frame width in the 14:44
    // clip), so the axis budgets differ; in landscape both fit the fixed
    // margin even at maximum rotation. In portrait coverageFit() remains the
    // safety clamp for the rare simultaneous full-horizontal + max-rotation
    // case. The horizontal step budget covers the full 18 px search range
    // (18/320 = 0.056) so fast sideways motion is not clipped.
    private static final float MAX_SHIFT_S = 0.08f;
    private static final float MAX_SHIFT_T = 0.06f;
    private static final float MAX_ROT = 0.05f;
    private static final float MAX_STEP_SHIFT_S = 0.075f;
    private static final float MAX_STEP_SHIFT_T = 0.06f;
    private static final float MAX_STEP_ROT = 0.04f;
    private static final float CUTOFF_HZ = 0.45f;
    /** Gradient energy (0..255 scale) at which a block reaches half texture weight. */
    private static final float TEX_HALF = 8f;
    private static final float FADE = 0.8f;
    // Output deadbands: residual shake below these magnitudes is left
    // uncompensated so tracker noise on a still shot is not itself applied.
    // These are the 0.3.0 values. 0.3.1 halved them (0.0004/0.0006/0.0005)
    // and every build from 0.3.1 to 0.3.4 was reported on MotoCam as
    // "estabiliza menos / se desestabiliza más": below the tracker noise
    // floor the soft deadband leaks sign-alternating noise that reads as
    // constant trembling. Keep 0.3.0 here.
    private static final float DEADBAND_S = 0.0008f;
    private static final float DEADBAND_T = 0.0012f;
    private static final float DEADBAND_ROT = 0.0010f;
    private static final float MAX_SAD_PER_PIXEL = 20f;
    // Raw camera input during fast horizontal motion is blurred and noisy:
    // a coherent fit with most blocks on the model can still average SAD
    // 22-28 even though the displacement is correct. Rejecting those frames
    // made the 14:44 clip drop ~80% of frames exactly while the wrist moved
    // sideways. Keep the tight 20 SAD gate for uncertain fits, but allow up
    // to 32 when a clear majority of blocks are inliers and the scene has real
    // texture; low-texture / random-noise scenes still fail as before.
    private static final float MAX_SAD_RELAXED = 32f;
    private static final float HIGH_SAD_MIN_INLIER_FRACTION = 0.5f;
    private static final float HIGH_SAD_MIN_TEX = TEX_HALF;
    // Inlier radius grows with the fitted motion: near rest the tight gate
    // rejects sensor noise, in fast motion / blur / depth expansion the
    // blocks really land up to INLIER_MAX_PX off the rigid model. 0.3.5 kept
    // 1.5 px and a 0.35 floor, which threw away most of a fast or zoomy
    // frame; the 0.28 floor is safe because the IRLS fit below rejects the
    // outliers instead of averaging them in.
    private static final float INLIER_PX = 1.5f;
    private static final float INLIER_MAX_PX = 2.5f;
    private static final float INLIER_SPAN = 4.0f;
    private static final float GAP_DT = 0.5f;
    private static final int COAST_FRAMES = 2;
    private static final float COAST_DECAY = 0.5f;
    private static final float MIN_INLIER_FRACTION = 0.28f;
    // Huber IRLS on the rigid fit: residuals above HUBER_PX get weight
    // HUBER_PX / r, floored at HUBER_FLOOR so a few bad blocks cannot
    // dominate either. Plain LS let blur / rolling-shutter / zoom-parallax
    // blocks drag the model in 0.3.5; on the two MotoCam clips IRLS cut
    // replay failures 69% -> 18% and 31% -> 17% with no FlatProbe bias.
    private static final float HUBER_PX = 1.0f;
    private static final float HUBER_FLOOR = 0.10f;
    private static final int HUBER_PASSES = 5;
    // Digital zoom, dolly motion and rolling-shutter shear bend the block
    // displacement field radially; the rigid model cannot explain them, so
    // on zooming frames the rigid inlier count collapsed (5/28) and the
    // frame was dropped. A similarity term (scale a) is fitted alongside
    // translation/rotation as a nuisance parameter only: it is never sent
    // to the renderer. It is selected when the scale is large enough to
    // matter at the frame half-diagonal (SIM_MIN_SCALE * 160 px) and the
    // similarity fit explains at least SIM_INLIER_MARGIN more blocks.
    // Flat/noisy scenes stay on the rigid path untouched.
    private static final float SIM_MIN_SCALE = 0.004f;
    private static final int SIM_INLIER_MARGIN = 3;
    // Affine nuisance fit: generalises the similarity fit with independent
    // x/y scale and shear. Rolling shutter makes each row lag by a different
    // fraction of the readout, which adds a row-dependent shift during fast
    // pans that rigid/similarity fits turn into biased rotation. Rotation is
    // read from the x-dependent dy term (c), which row shear cannot fake.
    private static final int AFFINE_INLIER_MARGIN = 2;

    private final byte[] prevBuf;
    private final float[] dxs = new float[MAX_BLOCKS];
    private final float[] dys = new float[MAX_BLOCKS];
    private final float[] sads = new float[MAX_BLOCKS];
    private final float[] weights = new float[MAX_BLOCKS];
    private final float[] rxs = new float[MAX_BLOCKS];
    private final float[] rys = new float[MAX_BLOCKS];
    private final boolean[] inlier = new boolean[MAX_BLOCKS];
    private final float[] motion = new float[3];
    private final float[] fit = new float[3];
    private final float[] rw = new float[MAX_BLOCKS];
    private final float[] rwS = new float[MAX_BLOCKS];
    private final float[] rr = new float[MAX_BLOCKS];
    private final float[] fitSim = new float[4];
    private final float[] fitAff = new float[6];
    private final float[] rwA = new float[MAX_BLOCKS];
    private final double[] normal = new double[4 * 5];
    private final double[] normalAff = new double[6 * 7];

    private boolean hasPrev;
    private float cropFx = 1f;
    private float cropFy = 1f;

    private float posX;
    private float posY;
    private float posA;
    /** Alpha-beta path estimate for translation (the smooth virtual camera). */
    private float smoothX;
    private float smoothY;
    private float velX;
    private float velY;
    /** Alpha-beta path estimate and velocity for rotation. */
    private float smoothA;
    private float velA;
    private float panSpeed;
    private long lastNanos;
    // Last accepted motion in FBO pixels (used only to order the SAD search
    // candidates; every candidate is still evaluated so the result is
    // identical to an unordered search).
    private float lastTx;
    private float lastTy;
    private float lastTh;
    private float lastSc;
    private boolean hasLastMotion;
    private int failStreak;
    private float stepVelS;
    private float stepVelT;
    private float stepVelA;

    /** Diagnostics of the last processed frame (GL thread only). */
    int lastBlocks;
    int lastInliers;
    float lastSad;
    // Scene texture drives rotation confidence: rotation is the noisy term
    // when a frame has little spatial texture, so its output gain fades in
    // with a slow average texture rather than switching per frame (which
    // would itself modulate the rotation amplitude as jitter).
    float lastTex;
    private float texSlow = -1f;
    private float rotGain = 1f;
    private static final float ROT_TEX_FULL = 18f;
    private static final float TEX_SLOW_RATE = 0.05f;
    /** Frames that failed matching/fit, since reset. */
    int failCount;

    public MotionTracker() {
        this(false);
    }

    public MotionTracker(boolean portrait) {
        if (portrait) {
            W = PORTRAIT_W;
            H = PORTRAIT_H;
            gridX = new int[]{29, 70, 110, 151}; // symmetric about 90, 29 px rim
            gridY = new int[]{29, 72, 116, 160, 204, 248, 291}; // symmetric about 160, 29 px rim
        } else {
            W = LANDSCAPE_W;
            H = LANDSCAPE_H;
            gridX = new int[]{29, 72, 116, 160, 204, 248, 291}; // symmetric about 160, 29 px rim
            gridY = new int[]{29, 70, 110, 151}; // symmetric about 90
        }
        prevBuf = new byte[W * H];
    }

    public int width() {
        return W;
    }

    public int height() {
        return H;
    }

    /** Drops all history and the current compensation (new camera session). */
    public synchronized void reset() {
        hasPrev = false;
        posX = posY = posA = 0f;
        smoothX = smoothY = smoothA = 0f;
        velX = velY = velA = 0f;
        lastBlocks = 0;
        lastInliers = 0;
        lastSad = 0f;
        failCount = 0;
        panSpeed = 0f;
        lastNanos = 0L;
        lastTx = lastTy = lastTh = lastSc = 0f;
        hasLastMotion = false;
        failStreak = 0;
        stepVelS = stepVelT = stepVelA = 0f;
        lastTex = 0f;
        texSlow = -1f;
        rotGain = 1f;
        motion[0] = motion[1] = motion[2] = 0f;
    }

    /**
     * Drops the previous frame template and timestamp but keeps the filter
     * path, velocity and current compensation. Used for a live source
     * handoff (preview -> encoder or a replacement proxy) so stabilization
     * continues without a jump while matching starts fresh on the new stream.
     */
    public synchronized void resetTemplate() {
        hasPrev = false;
        lastNanos = 0L;
        lastTx = lastTy = lastTh = lastSc = 0f;
        hasLastMotion = false;
        lastBlocks = 0;
        lastInliers = 0;
        lastSad = 0f;
    }

    /**
     * @param gray width()*height() grayscale frame, row 0 at the top of the
     *             cropped view
     * @param timestampNanos frame timestamp in nanoseconds
     * @param cropX fraction of the buffer width covered by the tracking FBO (<= 1)
     * @param cropY fraction of the buffer height covered by the tracking FBO (<= 1)
     * @return the shared {shiftS, shiftT, rot} array, or null on the first
     *         frame and on invalid input
     */
    public synchronized float[] process(byte[] gray, long timestampNanos, float cropX, float cropY) {
        if (gray == null || gray.length != W * H) return null;
        if (!(cropX > 0f) || cropX > 1f) cropX = 1f;
        if (!(cropY > 0f) || cropY > 1f) cropY = 1f;
        if (!hasPrev) {
            System.arraycopy(gray, 0, prevBuf, 0, gray.length);
            hasPrev = true;
            cropFx = cropX;
            cropFy = cropY;
            lastNanos = timestampNanos;
            return null;
        }
        float dt = (timestampNanos - lastNanos) / 1e9f;
        lastNanos = timestampNanos;
        if (dt <= 0f || dt > GAP_DT) {
            System.arraycopy(gray, 0, prevBuf, 0, gray.length);
            cropFx = cropX;
            cropFy = cropY;
            panSpeed *= 0.5f;
            velX = 0f;
            velY = 0f;
            velA = 0f;
            hasLastMotion = false;
            failStreak = 0;
            stepVelS = stepVelT = stepVelA = 0f;
            return fadeOut();
        }
        cropFx = cropX;
        cropFy = cropY;
        // Auto-exposure changes brightness between frames when the phone
        // moves; removing the global frame-to-frame brightness offset keeps
        // SAD focused on geometry instead of exposure.
        int bias = brightnessBias(prevBuf, gray);

        float texSum = 0f;
        int count = 0;
        for (int iy = 0; iy < gridY.length && count < MAX_BLOCKS; iy++) {
            int cy = gridY[iy];
            for (int ix = 0; ix < gridX.length && count < MAX_BLOCKS; ix++) {
                int cx = gridX[ix];
                float rx = cx - W * 0.5f;
                float ry = cy - H * 0.5f;
                float[] m = blockMatch(prevBuf, gray, cx - HALF, cy - HALF, bias, rx, ry);
                if (m == null) continue;
                dxs[count] = m[0];
                dys[count] = m[1];
                sads[count] = m[2];
                float tex = blockTexture(prevBuf, cx - HALF, cy - HALF);
                texSum += tex;
                float tw = tex / (tex + TEX_HALF);
                weights[count] = tw * tw / (1f + m[2] * 0.15f);
                rxs[count] = rx;
                rys[count] = ry;
                count++;
            }
        }
        System.arraycopy(gray, 0, prevBuf, 0, gray.length);
        lastBlocks = count;
        lastInliers = 0;
        lastSad = 0f;
        lastTex = count > 0 ? texSum / count : 0f;
        if (count < 8) { failCount++; return failStep(dt); }

        for (int i = 0; i < count; i++) rw[i] = 1f;
        if (!fit(count, false, fit)) { failCount++; return failStep(dt); }
        for (int pass = 0; pass < HUBER_PASSES; pass++) {
            for (int i = 0; i < count; i++) {
                float ex = dxs[i] - (fit[0] - fit[2] * rys[i]);
                float ey = dys[i] - (fit[1] + fit[2] * rxs[i]);
                rr[i] = (float) Math.sqrt(ex * ex + ey * ey);
            }
            for (int i = 0; i < count; i++) {
                float r = rr[i];
                rw[i] = r > HUBER_PX ? Math.max(HUBER_FLOOR, HUBER_PX / r) : 1f;
            }
            if (!fit(count, false, fit)) break;
        }
        // Similarity Huber IRLS for the scale nuisance term.
        for (int i = 0; i < count; i++) rwS[i] = 1f;
        boolean simOk = fitSim(count, false, fitSim);
        for (int pass = 0; simOk && pass < HUBER_PASSES; pass++) {
            for (int i = 0; i < count; i++) {
                float ex = dxs[i] - (fitSim[0] + fitSim[3] * rxs[i] - fitSim[2] * rys[i]);
                float ey = dys[i] - (fitSim[1] + fitSim[2] * rxs[i] + fitSim[3] * rys[i]);
                rr[i] = (float) Math.sqrt(ex * ex + ey * ey);
            }
            for (int i = 0; i < count; i++) {
                float r = rr[i];
                rwS[i] = r > HUBER_PX ? Math.max(HUBER_FLOOR, HUBER_PX / r) : 1f;
            }
            if (!fitSim(count, false, fitSim)) { simOk = false; }
        }
        // Expected landing error scales with the fitted motion: translation,
        // rotation at the 160 px half-diagonal and (for similarity) radial
        // scale at the same radius.
        float magR = Math.max(Math.abs(fit[0]),
                Math.max(Math.abs(fit[1]), 160f * Math.abs(fit[2])));
        float limit = inlierLimit(magR);
        float limit2 = limit * limit;
        int inlR = 0;
        for (int i = 0; i < count; i++) {
            if (res2(i, fit[0], fit[1], fit[2], 0f) < limit2) inlR++;
        }
        float tx = fit[0];
        float ty = fit[1];
        float th = fit[2];
        float sc = 0f;
        boolean useSim = false;
        int inlS = inlR;
        if (simOk && Math.abs(fitSim[3]) >= SIM_MIN_SCALE) {
            float magS = Math.max(magR, Math.max(160f * Math.abs(fitSim[3]),
                    Math.max(Math.abs(fitSim[0]),
                            Math.max(Math.abs(fitSim[1]), 160f * Math.abs(fitSim[2])))));
            float limS = inlierLimit(magS);
            float limS2 = limS * limS;
            inlS = 0;
            for (int i = 0; i < count; i++) {
                if (res2(i, fitSim[0], fitSim[1], fitSim[2], fitSim[3]) < limS2) inlS++;
            }
            if (inlS >= inlR + SIM_INLIER_MARGIN) {
                useSim = true;
                tx = fitSim[0];
                ty = fitSim[1];
                th = fitSim[2];
                sc = fitSim[3];
                limit2 = limS2;
            }
        }
        // Affine Huber IRLS (dx = tx + a*rx + b*ry, dy = ty + c*rx + d*ry):
        // rolling shutter makes each row lag differently, which a rigid or
        // similarity fit turns into biased rotation and lost inliers. The
        // affine nuisance absorbs shear/scale while rotation is read from
        // the x-dependent dy term, which planar row shear cannot contaminate.
        for (int i = 0; i < count; i++) rwA[i] = 1f;
        boolean affOk = fitAffine(count, false, fitAff);
        for (int pass = 0; affOk && pass < HUBER_PASSES; pass++) {
            for (int i = 0; i < count; i++) {
                float r = (float) Math.sqrt(res2Aff(i, fitAff));
                rwA[i] = r > HUBER_PX ? Math.max(HUBER_FLOOR, HUBER_PX / r) : 1f;
            }
            if (!fitAffine(count, false, fitAff)) { affOk = false; }
        }
        int inl = 0;
        float inlSad = 0f;
        float inlW = 0f;
        boolean useAff = false;
        if (affOk && Math.abs(fitAff[2]) < 0.12f && Math.abs(fitAff[5]) < 0.12f
                && Math.abs(fitAff[3]) < 0.20f && Math.abs(fitAff[4]) < 0.25f) {
            float magA = Math.max(magR, Math.max(Math.abs(fitAff[0]),
                    Math.max(Math.abs(fitAff[1]), Math.max(160f * Math.abs(fitAff[4]),
                            70f * Math.abs(fitAff[3])))));
            float limA = inlierLimit(magA);
            float limA2 = limA * limA;
            int inlA = 0;
            for (int i = 0; i < count; i++) {
                if (res2Aff(i, fitAff) < limA2) inlA++;
            }
            int baseInl = useSim ? inlS : inlR;
            if (inlA >= baseInl + AFFINE_INLIER_MARGIN) {
                useAff = true;
                useSim = false;
                tx = fitAff[0];
                ty = fitAff[1];
                th = fitAff[4];
                sc = (fitAff[2] + fitAff[5]) * 0.5f;
                limit2 = limA2;
            }
        }
        for (int i = 0; i < count; i++) {
            boolean ok = useAff ? (res2Aff(i, fitAff) < limit2) : (res2(i, tx, ty, th, sc) < limit2);
            inlier[i] = ok;
            if (ok) {
                inl++;
                inlSad += weights[i] * sads[i];
                inlW += weights[i];
            }
        }
        lastInliers = inl;
        lastSad = inlW > 0f ? inlSad / inlW : 0f;
        if (inl < 8 || inl < count * MIN_INLIER_FRACTION) { failCount++; return failStep(dt); }
        if (inl < count) {
            // Final fit is plain LS on the inliers: after trimming there is
            // no Huber bias left to compensate for.
            if (useAff) {
                for (int i = 0; i < count; i++) rwA[i] = 1f;
                if (!fitAffine(count, true, fitAff)) { failCount++; return failStep(dt); }
                tx = fitAff[0];
                ty = fitAff[1];
                th = fitAff[4];
                sc = (fitAff[2] + fitAff[5]) * 0.5f;
            } else if (useSim) {
                for (int i = 0; i < count; i++) rwS[i] = 1f;
                if (!fitSim(count, true, fitSim)) { failCount++; return failStep(dt); }
                tx = fitSim[0];
                ty = fitSim[1];
                th = fitSim[2];
                sc = fitSim[3];
            } else {
                for (int i = 0; i < count; i++) rw[i] = 1f;
                if (!fit(count, true, fit)) { failCount++; return failStep(dt); }
                tx = fit[0];
                ty = fit[1];
                th = fit[2];
            }
            inl = 0;
            inlSad = 0f;
            inlW = 0f;
            for (int i = 0; i < count; i++) {
                if (!inlier[i]) continue;
                boolean ok = useAff ? (res2Aff(i, fitAff) < limit2) : (res2(i, tx, ty, th, sc) < limit2);
                if (!ok) {
                    inlier[i] = false;
                    continue;
                }
                inl++;
                inlSad += weights[i] * sads[i];
                inlW += weights[i];
            }
            lastInliers = inl;
            lastSad = inlW > 0f ? inlSad / inlW : 0f;
            if (inl < 8) { failCount++; return failStep(dt); }
        }
        float meanInlSad = inlW > 0f ? inlSad / inlW : 0f;
        boolean sadAccepted = inlW > 0f && meanInlSad <= MAX_SAD_PER_PIXEL;
        if (!sadAccepted && inlW > 0f && meanInlSad <= MAX_SAD_RELAXED
                && inl >= count * HIGH_SAD_MIN_INLIER_FRACTION
                && lastTex >= HIGH_SAD_MIN_TEX) {
            sadAccepted = true;
        }
        if (!sadAccepted) { failCount++; return failStep(dt); }

        // Remember the accepted rigid/similarity motion for the next frame's
        // search ordering (prediction only; it does not alter the fit).
        lastTx = tx;
        lastTy = ty;
        lastTh = th;
        lastSc = sc;
        hasLastMotion = true;
        if (texSlow < 0f) texSlow = lastTex;
        else texSlow += TEX_SLOW_RATE * (lastTex - texSlow);
        rotGain = texSlow >= ROT_TEX_FULL ? 1f
                : (texSlow <= 0f ? 0f : texSlow / ROT_TEX_FULL);

        float dS = clamp(tx / W * cropFx, MAX_STEP_SHIFT_S);
        float dT = clamp(ty / H * cropFy, MAX_STEP_SHIFT_T);
        float dAng = clamp(th, MAX_STEP_ROT);
        posX += dS;
        posY += dT;
        posA += dAng;

        failStreak = 0;
        stepVelS += 0.5f * (dS / dt - stepVelS);
        stepVelT += 0.5f * (dT / dt - stepVelT);
        stepVelA += 0.5f * (dAng / dt - stepVelA);
        return advance(dt);
    }

    private float[] advance(float dt) {
        // The cutoff follows the speed of the smoothed path (real panning),
        // not the frame-to-frame speed, so hand shake does not widen the
        // pass band it is meant to remove.
        float adapt = clamp((panSpeed - 0.08f) * 2.5f, 1f);
        if (adapt < 0f) adapt = 0f;
        float cutoff = CUTOFF_HZ + 1.6f * adapt;
        float alpha = (float) (1.0 - Math.exp(-2.0 * Math.PI * cutoff * dt));
        if (alpha < 0.02f) alpha = 0.02f;
        if (alpha > 0.6f) alpha = 0.6f;
        // Constant-velocity alpha-beta step (steady-state Kalman with white
        // acceleration noise), critically damped: beta = alpha^2 / (2-alpha).
        // A constant pan has zero steady-state position error.
        float beta = alpha * alpha / (2f - alpha);
        float prevSmoothX = smoothX;
        float prevSmoothY = smoothY;
        float predX = smoothX + velX * dt;
        float predY = smoothY + velY * dt;
        float ex = posX - predX;
        float ey = posY - predY;
        smoothX = predX + alpha * ex;
        smoothY = predY + alpha * ey;
        velX += beta * ex / dt;
        velY += beta * ey / dt;
        // Black-border constraint: project the path estimate so the applied
        // compensation stays inside the clamp budget. The velocity state is
        // left alone so the filter keeps converging on the pan.
        if (posX - smoothX > MAX_SHIFT_S) smoothX = posX - MAX_SHIFT_S;
        else if (posX - smoothX < -MAX_SHIFT_S) smoothX = posX + MAX_SHIFT_S;
        if (posY - smoothY > MAX_SHIFT_T) smoothY = posY - MAX_SHIFT_T;
        else if (posY - smoothY < -MAX_SHIFT_T) smoothY = posY + MAX_SHIFT_T;
        // Rotation alpha-beta, fixed 0.70 Hz cutoff. The 0.25 beta scale
        // gives a slower velocity pole (less high-frequency gain) while a
        // steady rotation pan still converges to zero lag. Project the state
        // back inside MAX_ROT so it cannot wind up against the output clamp.
        float rotCutoff = 0.70f;
        float rotAlpha = (float) (1.0 - Math.exp(-2.0 * Math.PI * rotCutoff * dt));
        if (rotAlpha < 0.015f) rotAlpha = 0.015f;
        if (rotAlpha > 0.45f) rotAlpha = 0.45f;
        float rotBeta = 0.25f * rotAlpha * rotAlpha / (2f - rotAlpha);
        float predA = smoothA + velA * dt;
        float errA = posA - predA;
        smoothA = predA + rotAlpha * errA;
        velA += rotBeta * errA / dt;
        if (posA - smoothA > MAX_ROT) smoothA = posA - MAX_ROT;
        else if (posA - smoothA < -MAX_ROT) smoothA = posA + MAX_ROT;
        float panNow = (float) Math.hypot(smoothX - prevSmoothX, smoothY - prevSmoothY) / dt;
        panSpeed += 0.08f * (panNow - panSpeed);
        return output();
    }

    /**
     * Match/fit failure: briefly coast the last accepted velocity (two frames,
     * halved then zero) so a single dropped frame does not visibly freeze
     * compensation mid-shake; longer failures still hold the current
     * compensation to avoid drifting away from the real camera path.
     */
    private float[] failStep(float dt) {
        failStreak++;
        if (failStreak <= COAST_FRAMES) {
            float decay = failStreak == 1 ? 1f : COAST_DECAY;
            posX += clamp(stepVelS * dt * decay, MAX_STEP_SHIFT_S);
            posY += clamp(stepVelT * dt * decay, MAX_STEP_SHIFT_T);
            posA += clamp(stepVelA * dt * decay, MAX_STEP_ROT);
            return advance(dt);
        }
        return hold();
    }

    private float[] output() {
        motion[0] = deadband(clamp(posX - smoothX, MAX_SHIFT_S), DEADBAND_S);
        motion[1] = deadband(clamp(posY - smoothY, MAX_SHIFT_T), DEADBAND_T);
        motion[2] = deadband(clamp(posA - smoothA, MAX_ROT), DEADBAND_ROT) * rotGain;
        return motion;
    }

    /**
     * Match/fit failure (motion blur, low texture, a fast pan leaving the
     * search window): freeze the virtual camera instead of decaying the
     * compensation. fadeOut() moved the crop by up to 20 % of the pending
     * offset on every failed frame, so a burst of failures during movement
     * added an artificial drift and each re-acquisition jumped back - visible
     * as stutter while panning. Holding the current compensation keeps the
     * frame sequence continuous; the path filter relaxes it once tracking
     * resumes. A real timestamp gap (> GAP_DT) still eases out via fadeOut().
     */
    private float[] hold() {
        return output();
    }

    /** Eases the pending compensation towards zero after a cut or a gap. */
    private float[] fadeOut() {
        posX = smoothX + (posX - smoothX) * FADE;
        posY = smoothY + (posY - smoothY) * FADE;
        posA = smoothA + (posA - smoothA) * FADE;
        velX *= FADE;
        velY *= FADE;
        velA *= FADE;
        return output();
    }

    private static float inlierLimit(float mag) {
        float grow = (mag - 1.0f) / INLIER_SPAN;
        if (grow < 0f) grow = 0f; else if (grow > 1f) grow = 1f;
        return INLIER_PX + (INLIER_MAX_PX - INLIER_PX) * grow;
    }

    private float res2(int i, float tx, float ty, float th, float sc) {
        float ex = dxs[i] - (tx + sc * rxs[i] - th * rys[i]);
        float ey = dys[i] - (ty + th * rxs[i] + sc * rys[i]);
        return ex * ex + ey * ey;
    }

    private boolean fit(int count, boolean useInliers, float[] out) {
        double sw = 0, srx = 0, sry = 0, srr = 0, rdx = 0, rdy = 0, rterm = 0;
        for (int i = 0; i < count; i++) {
            if (useInliers && !inlier[i]) continue;
            double w = weights[i] * rw[i];
            double rx = rxs[i];
            double ry = rys[i];
            double dx = dxs[i];
            double dy = dys[i];
            sw += w;
            srx += w * rx;
            sry += w * ry;
            srr += w * (rx * rx + ry * ry);
            rdx += w * dx;
            rdy += w * dy;
            rterm += w * (rx * dy - ry * dx);
        }
        if (sw < 1e-6) return false;
        double d2 = srr - sry * sry / sw;
        double det = sw * d2 - srx * srx;
        if (det < 1e-6) return false;
        double b2 = rterm + sry * rdx / sw;
        double ty = (rdy * d2 - srx * b2) / det;
        double th = (sw * b2 - srx * rdy) / det;
        double tx = (rdx + sry * th) / sw;
        out[0] = (float) tx;
        out[1] = (float) ty;
        out[2] = (float) th;
        return true;
    }

    /**
     * Weighted similarity fit: dx = tx + a*rx - th*ry, dy = ty + th*rx + a*ry.
     * Unknown order: [tx, ty, th, a]. Weight is weights[i] * rwS[i].
     */
    private boolean fitSim(int count, boolean useInliers, float[] out) {
        double[] nm = normal;
        java.util.Arrays.fill(nm, 0.0);
        for (int i = 0; i < count; i++) {
            if (useInliers && !inlier[i]) continue;
            double w = weights[i] * rwS[i];
            double rx = rxs[i];
            double ry = rys[i];
            double dx = dxs[i];
            double dy = dys[i];
            // dx row: [1, 0, -ry, rx]; dy row: [0, 1, rx, ry]
            double x0 = 1.0, x1 = 0.0, x2 = -ry, x3 = rx;
            double y0 = 0.0, y1 = 1.0, y2 = rx, y3 = ry;
            nm[0] += w * (x0 * x0 + y0 * y0);
            nm[1] += w * (x0 * x1 + y0 * y1);
            nm[2] += w * (x0 * x2 + y0 * y2);
            nm[3] += w * (x0 * x3 + y0 * y3);
            nm[4] += w * (x0 * dx + y0 * dy);
            nm[6] += w * (x1 * x1 + y1 * y1);
            nm[7] += w * (x1 * x2 + y1 * y2);
            nm[8] += w * (x1 * x3 + y1 * y3);
            nm[9] += w * (x1 * dx + y1 * dy);
            nm[12] += w * (x2 * x2 + y2 * y2);
            nm[13] += w * (x2 * x3 + y2 * y3);
            nm[14] += w * (x2 * dx + y2 * dy);
            nm[18] += w * (x3 * x3 + y3 * y3);
            nm[19] += w * (x3 * dx + y3 * dy);
        }
        double sw = nm[0];
        if (sw < 1e-6) return false;
        nm[5] = nm[1];
        nm[10] = nm[2];
        nm[11] = nm[7];
        nm[15] = nm[3];
        nm[16] = nm[8];
        nm[17] = nm[13];
        // Gauss-Jordan with partial pivoting.
        for (int c = 0; c < 4; c++) {
            int piv = c;
            for (int r = c + 1; r < 4; r++) {
                if (Math.abs(nm[r * 5 + c]) > Math.abs(nm[piv * 5 + c])) piv = r;
            }
            if (Math.abs(nm[piv * 5 + c]) < 1e-9) return false;
            if (piv != c) {
                for (int k = 0; k < 5; k++) {
                    double tmp = nm[c * 5 + k];
                    nm[c * 5 + k] = nm[piv * 5 + k];
                    nm[piv * 5 + k] = tmp;
                }
            }
            double diag = nm[c * 5 + c];
            for (int k = c; k < 5; k++) nm[c * 5 + k] /= diag;
            for (int r = 0; r < 4; r++) {
                if (r == c) continue;
                double f = nm[r * 5 + c];
                if (f == 0.0) continue;
                for (int k = c; k < 5; k++) nm[r * 5 + k] -= f * nm[c * 5 + k];
            }
        }
        out[0] = (float) nm[4];
        out[1] = (float) nm[9];
        out[2] = (float) nm[14];
        out[3] = (float) nm[19];
        return true;
    }

    private float res2Aff(int i, float[] f) {
        float ex = dxs[i] - (f[0] + f[2] * rxs[i] + f[3] * rys[i]);
        float ey = dys[i] - (f[1] + f[4] * rxs[i] + f[5] * rys[i]);
        return ex * ex + ey * ey;
    }

    /** Weighted affine fit: dx = tx + a*rx + b*ry, dy = ty + c*rx + d*ry.
     *  Output order: [tx, ty, a, b, c, d]. Weight is weights[i] * rwA[i]. */
    private boolean fitAffine(int count, boolean useInliers, float[] out) {
        double[] nm = normalAff;
        java.util.Arrays.fill(nm, 0.0);
        double[] row = new double[6];
        for (int i = 0; i < count; i++) {
            if (useInliers && !inlier[i]) continue;
            double w = weights[i] * rwA[i];
            if (w == 0.0) continue;
            double rx = rxs[i], ry = rys[i];
            java.util.Arrays.fill(row, 0.0);
            row[0] = 1.0; row[2] = rx; row[3] = ry;
            for (int a = 0; a < 6; a++) {
                double ra = row[a];
                if (ra == 0.0) continue;
                double wra = w * ra;
                int base = a * 7;
                for (int b = 0; b < 6; b++) nm[base + b] += wra * row[b];
                nm[base + 6] += wra * dxs[i];
            }
            java.util.Arrays.fill(row, 0.0);
            row[1] = 1.0; row[4] = rx; row[5] = ry;
            for (int a = 0; a < 6; a++) {
                double ra = row[a];
                if (ra == 0.0) continue;
                double wra = w * ra;
                int base = a * 7;
                for (int b = 0; b < 6; b++) nm[base + b] += wra * row[b];
                nm[base + 6] += wra * dys[i];
            }
        }
        if (nm[0] < 1e-6) return false;
        for (int c = 0; c < 6; c++) {
            int piv = c;
            for (int r = c + 1; r < 6; r++) {
                if (Math.abs(nm[r * 7 + c]) > Math.abs(nm[piv * 7 + c])) piv = r;
            }
            if (Math.abs(nm[piv * 7 + c]) < 1e-9) return false;
            if (piv != c) {
                for (int k = c; k < 7; k++) {
                    double tmp = nm[c * 7 + k];
                    nm[c * 7 + k] = nm[piv * 7 + k];
                    nm[piv * 7 + k] = tmp;
                }
            }
            double diag = nm[c * 7 + c];
            for (int k = c; k < 7; k++) nm[c * 7 + k] /= diag;
            for (int r = 0; r < 6; r++) {
                if (r == c) continue;
                double f = nm[r * 7 + c];
                if (f == 0.0) continue;
                for (int k = c; k < 7; k++) nm[r * 7 + k] -= f * nm[c * 7 + k];
            }
        }
        for (int i = 0; i < 6; i++) out[i] = (float) nm[i * 7 + 6];
        return true;
    }

    /**
     * Mean brightness difference (curr - prev) sampled on a coarse lattice.
     * Adding this to (prev - curr) before taking abs() removes global
     * auto-exposure drift between frames.
     */
    private int brightnessBias(byte[] prev, byte[] curr) {
        long diff = 0;
        int n = 0;
        for (int i = 0; i < prev.length; i += 8) {
            diff += (curr[i] & 0xff) - (prev[i] & 0xff);
            n++;
        }
        if (n == 0) return 0;
        long bias = Math.round((double) diff / (double) n);
        if (bias > 127) bias = 127;
        if (bias < -127) bias = -127;
        return (int) bias;
    }

    private float[] blockMatch(byte[] prevImg, byte[] currImg, int ox, int oy,
                               int bias, float rx, float ry) {
        int predDx = 0;
        int predDy = 0;
        if (hasLastMotion) {
            predDx = evenOffset(lastTx + lastSc * rx - lastTh * ry);
            predDy = evenOffset(lastTy + lastTh * rx + lastSc * ry);
        }
        int bestSad = Integer.MAX_VALUE;
        int bestDx = 0;
        int bestDy = 0;
        // Evaluate the predicted offset first so the early-exit threshold is
        // tight from the first candidate. Ordering does not change the result:
        // a candidate whose partial SAD already reaches the current best can
        // never win.
        int first = sadCoarse(prevImg, currImg, ox, oy, ox + predDx, oy + predDy,
                Integer.MAX_VALUE, bias);
        if (first < bestSad) { bestSad = first; bestDx = predDx; bestDy = predDy; }
        int secondSad = Integer.MAX_VALUE, secondDx = 0, secondDy = 0;
        for (int k = 0; k < COARSE_DX.length; k++) {
            int dx = COARSE_DX[k], dy = COARSE_DY[k];
            if (dx == predDx && dy == predDy) continue;
            int sad = sadCoarse(prevImg, currImg, ox, oy, ox + dx, oy + dy, secondSad, bias);
            if (sad < bestSad) {
                if (Math.abs(dx - bestDx) >= 4 || Math.abs(dy - bestDy) >= 4) {
                    secondSad = bestSad; secondDx = bestDx; secondDy = bestDy;
                }
                bestSad = sad; bestDx = dx; bestDy = dy;
            } else if (sad < secondSad && (Math.abs(dx - bestDx) >= 4 || Math.abs(dy - bestDy) >= 4)) {
                secondSad = sad; secondDx = dx; secondDy = dy;
            }
        }
        if (bestSad == Integer.MAX_VALUE) return null;
        int fullBest = Integer.MAX_VALUE;
        int fx = bestDx, fy = bestDy;
        int best1Full = Integer.MAX_VALUE, fx1 = bestDx, fy1 = bestDy;
        for (int k = 0; k < REFINE_DX.length; k++) {
            int dx = REFINE_DX[k], dy = REFINE_DY[k];
            int sad = sadFull(prevImg, currImg, ox, oy, ox + bestDx + dx, oy + bestDy + dy, best1Full, bias);
            if (sad < best1Full) { best1Full = sad; fx1 = bestDx + dx; fy1 = bestDy + dy; }
        }
        fullBest = best1Full; fx = fx1; fy = fy1;
        if (secondSad < Integer.MAX_VALUE) {
            for (int k = 0; k < REFINE_DX.length; k++) {
                int dx = REFINE_DX[k], dy = REFINE_DY[k];
                int sad = sadFull(prevImg, currImg, ox, oy, ox + secondDx + dx, oy + secondDy + dy, fullBest, bias);
                if (sad < fullBest) { fullBest = sad; fx = secondDx + dx; fy = secondDy + dy; }
            }
        }
        if (fullBest == Integer.MAX_VALUE) return null;

        float subX = subpixel(prevImg, currImg, ox, oy, fx, fy, fullBest, true, bias);
        float subY = subpixel(prevImg, currImg, ox, oy, fx, fy, fullBest, false, bias);
        motion[0] = fx + subX;
        motion[1] = fy + subY;
        motion[2] = fullBest / (float) (BLOCK * BLOCK);
        return motion;
    }

    private static int evenOffset(float v) {
        if (Float.isNaN(v)) return 0;
        int r = Math.round(v / COARSE_STEP);
        int off = r * COARSE_STEP;
        if (off > SEARCH) off = SEARCH;
        if (off < -SEARCH) off = -SEARCH;
        return off;
    }

    private float subpixel(byte[] prevImg, byte[] currImg, int ox, int oy,
                                  int dx, int dy, int bestSad, boolean xAxis, int bias) {
        int sadMinus = sadFull(prevImg, currImg, ox, oy,
                ox + dx + (xAxis ? -1 : 0), oy + dy + (xAxis ? 0 : -1), Integer.MAX_VALUE, bias);
        int sadPlus = sadFull(prevImg, currImg, ox, oy,
                ox + dx + (xAxis ? 1 : 0), oy + dy + (xAxis ? 0 : 1), Integer.MAX_VALUE, bias);
        int denom = sadMinus - 2 * bestSad + sadPlus;
        if (denom <= 0) return 0f;
        float offset = 0.5f * (sadMinus - sadPlus) / denom;
        if (offset > 0.5f) return 0.5f;
        if (offset < -0.5f) return -0.5f;
        return offset;
    }

    private int sadCoarse(byte[] prevImg, byte[] currImg,
                          int prevX, int prevY, int currX, int currY, int limit, int bias) {
        int sum = 0;
        for (int y = 0; y < BLOCK; y += 2) {
            int prevRow = (prevY + y) * W + prevX;
            int currRow = (currY + y) * W + currX;
            for (int x = 0; x < BLOCK; x += 2) {
                int d = (prevImg[prevRow + x] & 0xff) - (currImg[currRow + x] & 0xff) + bias;
                d = d < 0 ? -d : d;
                sum += d;
                if (sum >= limit) return limit;
            }
        }
        return sum;
    }

    private int sadFull(byte[] prevImg, byte[] currImg,
                        int prevX, int prevY, int currX, int currY, int limit, int bias) {
        int sum = 0;
        for (int y = 0; y < BLOCK; y++) {
            int prevRow = (prevY + y) * W + prevX;
            int currRow = (currY + y) * W + currX;
            for (int x = 0; x < BLOCK; x++) {
                int d = (prevImg[prevRow + x] & 0xff) - (currImg[currRow + x] & 0xff) + bias;
                d = d < 0 ? -d : d;
                sum += d;
            }
            if (sum >= limit) return limit;
        }
        return sum;
    }

    /**
     * Mean absolute central gradient over a subsampled 16x16 block of the
     * reference frame (0..255 scale). Flat surfaces give near-zero values,
     * textured ones tens; used to down-weight unreliable matches.
     */
    private float blockTexture(byte[] img, int ox, int oy) {
        int sum = 0;
        int n = 0;
        for (int y = 0; y < BLOCK; y += 2) {
            int row = (oy + y) * W + ox;
            int row2 = (oy + y + 1) * W + ox;
            for (int x = 0; x < BLOCK; x += 2) {
                int a = img[row + x] & 0xff;
                int gx = (img[row + x + 1] & 0xff) - a;
                int gy = (img[row2 + x] & 0xff) - a;
                sum += (gx < 0 ? -gx : gx) + (gy < 0 ? -gy : gy);
                n++;
            }
        }
        return sum / (float) n;
    }

    private static float clamp(float v, float max) {
        if (v > max) return max;
        if (v < -max) return -max;
        return v;
    }

    private static float deadband(float v, float db) {
        float a = Math.abs(v);
        if (a <= db) return 0f;
        return (v > 0f ? 1f : -1f) * (a - db);
    }
}
