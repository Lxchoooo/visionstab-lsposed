package com.visionstab.module;

/**
 * Block-matching motion estimator on 320x180 grayscale frames.
 *
 * The renderer hands in a square-pixel, centre-cropped view of the camera
 * buffer (16:9 FBO), so pixel displacement is isotropic and a rotation of
 * the image is a rotation in pixels.
 *
 * Each frame is matched coarse-to-fine (subsampled SAD over +-SEARCH, then
 * full-resolution refinement and a parabola subpixel step). The block
 * displacements are fitted with a rotation-aware weighted least-squares
 * model (dx = tx - th*ry, dy = ty + th*rx): first with 5 Huber IRLS passes
 * so blur/shutter/zoom-parallax outliers cannot drag the model, then the
 * inliers are re-selected with a motion-adaptive radius (1.5 to 2.5 px) and
 * refitted. Flat blocks (low gradient energy) get a small weight so a
 * featureless sky or wall cannot drag the fit.
 *
 * The trajectory is smoothed with a cascade of two EMA stages, which gives
 * a steeper roll-off than a single EMA at the same pass band: hand shake is
 * removed more completely while slow pans still pass through.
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

    static final int W = 320;
    static final int H = 180;
    private static final int BLOCK = 16;
    private static final int HALF = BLOCK / 2;
    // 12 px at 320x180 = 3.75% of frame width per frame. A 16 px search was
    // tried for 0.3.5 and rejected: in SimStab "fast" it quadrupled the
    // failed frames (12 vs 3 of 180) and nearly doubled the residual
    // rotation (0.0018 vs 0.0009 rad) because wider coarse search picks
    // false correspondences on self-similar texture.
    private static final int SEARCH = 12;
    private static final int REFINE = 2;
    private static final int COARSE_STEP = 2;
    private static final int MAX_BLOCKS = 32;
    // 7x4 block centres, symmetric about the frame centre so the rotation
    // term of the fit is not biased by an off-centre sample cloud. Every
    // centre keeps a HALF+SEARCH+REFINE+1 = 23 px rim inside the frame.
    // (A 20-block / 3 px coarse variant ran ~25% faster but doubled the
    // rotation noise on static scenes: not worth the stability.)
    private static final int GRID_START_X = 28;
    private static final int GRID_STEP_X = 44;
    private static final int GRID_END_X = 292;
    private static final int GRID_START_Y = 30;
    private static final int GRID_STEP_Y = 40;
    private static final int GRID_END_Y = 150;

    private static final float MAX_SHIFT = 0.06f;
    private static final float MAX_ROT = 0.05f;
    private static final float MAX_STEP_SHIFT = 0.05f;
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
    private static final float MIN_INLIER_FRACTION = 0.28f;
    // Huber IRLS on the rigid fit: residuals above HUBER_PX get weight
    // HUBER_PX / r, floored at HUBER_FLOOR so a few bad blocks cannot
    // dominate either. Plain LS let blur / rolling-shutter / zoom-parallax
    // blocks drag the model in 0.3.5; on the two MotoCam clips IRLS cut
    // replay failures 69% -> 18% and 31% -> 17% with no FlatProbe bias.
    private static final float HUBER_PX = 1.0f;
    private static final float HUBER_FLOOR = 0.10f;
    private static final int HUBER_PASSES = 5;

    private final byte[] prevBuf = new byte[W * H];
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
    private final float[] rr = new float[MAX_BLOCKS];

    private boolean hasPrev;
    private float cropFx = 1f;
    private float cropFy = 1f;

    private float posX;
    private float posY;
    private float posA;
    private float smoothX;
    private float smoothY;
    private float smoothA;
    private float smoothX2;
    private float smoothY2;
    private float smoothA2;
    private float panSpeed;
    private long lastNanos;

    /** Diagnostics of the last processed frame (GL thread only). */
    int lastBlocks;
    int lastInliers;
    float lastSad;
    /** Frames that failed matching/fit and eased out, since reset. */
    int failCount;

    /** Drops all history and the current compensation (new camera session). */
    public synchronized void reset() {
        hasPrev = false;
        posX = posY = posA = 0f;
        smoothX = smoothY = smoothA = 0f;
        smoothX2 = smoothY2 = smoothA2 = 0f;
        lastBlocks = 0;
        lastInliers = 0;
        lastSad = 0f;
        failCount = 0;
        panSpeed = 0f;
        lastNanos = 0L;
        motion[0] = motion[1] = motion[2] = 0f;
    }

    /**
     * @param gray 320x180 grayscale frame, row 0 at the top of the cropped view
     * @param timestampNanos frame timestamp in nanoseconds
     * @param cropX fraction of the buffer width covered by the FBO (<= 1)
     * @param cropY fraction of the buffer height covered by the FBO (<= 1)
     * @return the shared {shiftS, shiftT, rot} array, or null on the first
     *         frame and on invalid input
     */
    public synchronized float[] process(byte[] gray, long timestampNanos, float cropX, float cropY) {
        if (gray == null || gray.length != W * H) return null;
        if (!(cropX > 0f)) cropX = 1f;
        if (!(cropY > 0f)) cropY = 1f;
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
            return fadeOut();
        }
        cropFx = cropX;
        cropFy = cropY;

        int count = 0;
        for (int cy = GRID_START_Y; cy <= GRID_END_Y && count < MAX_BLOCKS; cy += GRID_STEP_Y) {
            for (int cx = GRID_START_X; cx <= GRID_END_X && count < MAX_BLOCKS; cx += GRID_STEP_X) {
                float[] m = blockMatch(prevBuf, gray, cx - HALF, cy - HALF);
                if (m == null) continue;
                dxs[count] = m[0];
                dys[count] = m[1];
                sads[count] = m[2];
                float tex = blockTexture(prevBuf, cx - HALF, cy - HALF);
                float tw = tex / (tex + TEX_HALF);
                weights[count] = tw * tw / (1f + m[2] * 0.15f);
                rxs[count] = cx - W * 0.5f;
                rys[count] = cy - H * 0.5f;
                count++;
            }
        }
        System.arraycopy(gray, 0, prevBuf, 0, gray.length);
        lastBlocks = count;
        lastInliers = 0;
        lastSad = 0f;
        if (count < 8) { failCount++; return fadeOut(); }

        for (int i = 0; i < count; i++) rw[i] = 1f;
        if (!fit(count, false, fit)) { failCount++; return fadeOut(); }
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
        // Expected landing error scales with the fitted motion; rotation
        // counts at the 160 px half-diagonal of the 320x180 frame.
        float mag = Math.max(Math.abs(fit[0]),
                Math.max(Math.abs(fit[1]), 160f * Math.abs(fit[2])));
        float grow = (mag - 1.0f) / INLIER_SPAN;
        if (grow < 0f) grow = 0f; else if (grow > 1f) grow = 1f;
        float inlierPx = INLIER_PX + (INLIER_MAX_PX - INLIER_PX) * grow;
        float limit2 = inlierPx * inlierPx;
        float tx = fit[0];
        float ty = fit[1];
        float th = fit[2];
        int inl = 0;
        float inlSad = 0f;
        float inlW = 0f;
        for (int i = 0; i < count; i++) {
            float ex = dxs[i] - (tx - th * rys[i]);
            float ey = dys[i] - (ty + th * rxs[i]);
            boolean ok = ex * ex + ey * ey < limit2;
            inlier[i] = ok;
            if (ok) {
                inl++;
                inlSad += weights[i] * sads[i];
                inlW += weights[i];
            }
        }
        lastInliers = inl;
        lastSad = inlW > 0f ? inlSad / inlW : 0f;
        if (inl < 8 || inl < count * MIN_INLIER_FRACTION) { failCount++; return fadeOut(); }
        if (inl < count) {
            // Final fit is plain LS on the inliers: after trimming there is
            // no Huber bias left to compensate for.
            for (int i = 0; i < count; i++) rw[i] = 1f;
            if (!fit(count, true, fit)) { failCount++; return fadeOut(); }
            tx = fit[0];
            ty = fit[1];
            th = fit[2];
            inl = 0;
            inlSad = 0f;
            inlW = 0f;
            for (int i = 0; i < count; i++) {
                if (!inlier[i]) continue;
                float ex = dxs[i] - (tx - th * rys[i]);
                float ey = dys[i] - (ty + th * rxs[i]);
                if (ex * ex + ey * ey >= limit2) {
                    inlier[i] = false;
                    continue;
                }
                inl++;
                inlSad += weights[i] * sads[i];
                inlW += weights[i];
            }
            lastInliers = inl;
            lastSad = inlW > 0f ? inlSad / inlW : 0f;
            if (inl < 8) { failCount++; return fadeOut(); }
        }
        if (!(inlW > 0f) || inlSad / inlW > MAX_SAD_PER_PIXEL) { failCount++; return fadeOut(); }

        float dS = clamp(tx / W * cropFx, MAX_STEP_SHIFT);
        float dT = clamp(ty / H * cropFy, MAX_STEP_SHIFT);
        float dAng = clamp(th, MAX_STEP_ROT);
        posX += dS;
        posY += dT;
        posA += dAng;

        // The cutoff follows the speed of the smoothed path (real panning),
        // not the frame-to-frame speed, so hand shake does not widen the
        // pass band it is meant to remove.
        float adapt = clamp((panSpeed - 0.08f) * 2.5f, 1f);
        if (adapt < 0f) adapt = 0f;
        float cutoff = CUTOFF_HZ + 1.6f * adapt;
        float alpha = (float) (1.0 - Math.exp(-2.0 * Math.PI * cutoff * dt));
        if (alpha < 0.02f) alpha = 0.02f;
        if (alpha > 0.6f) alpha = 0.6f;
        float rotCutoff = 0.40f + 0.8f * adapt;
        float rotAlpha = (float) (1.0 - Math.exp(-2.0 * Math.PI * rotCutoff * dt));
        if (rotAlpha < 0.015f) rotAlpha = 0.015f;
        if (rotAlpha > 0.45f) rotAlpha = 0.45f;
        float prevSmoothX = smoothX2;
        float prevSmoothY = smoothY2;
        smoothX += alpha * (posX - smoothX);
        smoothY += alpha * (posY - smoothY);
        smoothA += rotAlpha * (posA - smoothA);
        smoothX2 += alpha * (smoothX - smoothX2);
        smoothY2 += alpha * (smoothY - smoothY2);
        smoothA2 += rotAlpha * (smoothA - smoothA2);
        float panNow = (float) Math.hypot(smoothX2 - prevSmoothX, smoothY2 - prevSmoothY) / dt;
        panSpeed += 0.08f * (panNow - panSpeed);
        return output();
    }

    private float[] output() {
        motion[0] = deadband(clamp(posX - smoothX2, MAX_SHIFT), DEADBAND_S);
        motion[1] = deadband(clamp(posY - smoothY2, MAX_SHIFT), DEADBAND_T);
        motion[2] = deadband(clamp(posA - smoothA2, MAX_ROT), DEADBAND_ROT);
        return motion;
    }

    /** Eases the pending compensation towards zero after a cut or a gap. */
    private float[] fadeOut() {
        posX = smoothX2 + (posX - smoothX2) * FADE;
        posY = smoothY2 + (posY - smoothY2) * FADE;
        posA = smoothA2 + (posA - smoothA2) * FADE;
        return output();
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

    private float[] blockMatch(byte[] prevImg, byte[] currImg, int ox, int oy) {
        int bestSad = Integer.MAX_VALUE;
        int bestDx = 0;
        int bestDy = 0;
        for (int dy = -SEARCH; dy <= SEARCH; dy += COARSE_STEP) {
            int cy = oy + dy;
            for (int dx = -SEARCH; dx <= SEARCH; dx += COARSE_STEP) {
                int sad = sadCoarse(prevImg, currImg, ox, oy, ox + dx, cy, bestSad);
                if (sad < bestSad) {
                    bestSad = sad;
                    bestDx = dx;
                    bestDy = dy;
                }
            }
        }
        if (bestSad == Integer.MAX_VALUE) return null;

        int fullBest = Integer.MAX_VALUE;
        int fx = bestDx;
        int fy = bestDy;
        for (int dy = -REFINE; dy <= REFINE; dy++) {
            for (int dx = -REFINE; dx <= REFINE; dx++) {
                int sad = sadFull(prevImg, currImg, ox, oy, ox + bestDx + dx, oy + bestDy + dy, fullBest);
                if (sad < fullBest) {
                    fullBest = sad;
                    fx = bestDx + dx;
                    fy = bestDy + dy;
                }
            }
        }
        if (fullBest == Integer.MAX_VALUE) return null;

        float subX = subpixel(prevImg, currImg, ox, oy, fx, fy, fullBest, true);
        float subY = subpixel(prevImg, currImg, ox, oy, fx, fy, fullBest, false);
        motion[0] = fx + subX;
        motion[1] = fy + subY;
        motion[2] = fullBest / (float) (BLOCK * BLOCK);
        return motion;
    }

    private static float subpixel(byte[] prevImg, byte[] currImg, int ox, int oy,
                                  int dx, int dy, int bestSad, boolean xAxis) {
        int sadMinus = sadFull(prevImg, currImg, ox, oy,
                ox + dx + (xAxis ? -1 : 0), oy + dy + (xAxis ? 0 : -1), Integer.MAX_VALUE);
        int sadPlus = sadFull(prevImg, currImg, ox, oy,
                ox + dx + (xAxis ? 1 : 0), oy + dy + (xAxis ? 0 : 1), Integer.MAX_VALUE);
        int denom = sadMinus - 2 * bestSad + sadPlus;
        if (denom <= 0) return 0f;
        float offset = 0.5f * (sadMinus - sadPlus) / denom;
        if (offset > 0.5f) return 0.5f;
        if (offset < -0.5f) return -0.5f;
        return offset;
    }

    /** SAD on a 4x4 lattice (every 4th pixel) of the 16x16 block. */
    private static int sadCoarse(byte[] prevImg, byte[] currImg,
                                 int prevX, int prevY, int currX, int currY, int limit) {
        int sum = 0;
        for (int y = 1; y < BLOCK; y += 4) {
            int prevRow = (prevY + y) * W + prevX;
            int currRow = (currY + y) * W + currX;
            for (int x = 1; x < BLOCK; x += 4) {
                int d = (prevImg[prevRow + x] & 0xff) - (currImg[currRow + x] & 0xff);
                sum += d < 0 ? -d : d;
                if (sum >= limit) return limit;
            }
        }
        return sum;
    }

    private static int sadFull(byte[] prevImg, byte[] currImg,
                               int prevX, int prevY, int currX, int currY, int limit) {
        int sum = 0;
        for (int y = 0; y < BLOCK; y++) {
            int prevRow = (prevY + y) * W + prevX;
            int currRow = (currY + y) * W + currX;
            for (int x = 0; x < BLOCK; x++) {
                int d = (prevImg[prevRow + x] & 0xff) - (currImg[currRow + x] & 0xff);
                sum += d < 0 ? -d : d;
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
    private static float blockTexture(byte[] img, int ox, int oy) {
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
