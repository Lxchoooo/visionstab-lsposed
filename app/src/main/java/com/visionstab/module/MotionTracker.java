package com.visionstab.module;

public class MotionTracker {

    static final int W = 320;
    static final int H = 180;
    private static final int BLOCK = 16;
    private static final int SEARCH = 12;
    private static final int STEP = 32;
    private static final float MAX_SHIFT = 0.06f;
    private static final float MAX_ROT = 0.06f;
    private static final float CUTOFF_HZ = 0.35f;
    private static final float DEADBAND = 0.0032f;
    private static final float DEADBAND_Y = 0.0045f;
    private static final float ROT_DEADBAND = 0.0038f;
    private static final float MAX_SAD_PER_PIXEL = 22f;

    private byte[] prev;
    private float posX;
    private float posY;
    private float posA;
    private float smoothX;
    private float smoothY;
    private float smoothA;
    private float lastShiftX;
    private float lastShiftY;
    private float lastRot;
    private float smoothSpeed;
    private float outShiftX;
    private float outShiftY;
    private float outRot;
    private long lastNanos;

    public synchronized float[] process(byte[] gray, long timestampNanos) {
        if (prev == null || gray.length != W * H) {
            prev = gray;
            lastNanos = timestampNanos;
            return null;
        }
        float dt = (timestampNanos - lastNanos) / 1e9f;
        lastNanos = timestampNanos;
        if (dt <= 0f || dt > 0.5f) {
            prev = gray;
            return null;
        }

        float[] dxs = new float[64];
        float[] dys = new float[64];
        float[] sads = new float[64];
        int[] cxs = new int[64];
        int[] cys = new int[64];
        int count = 0;

        for (int cy = 24; cy + BLOCK / 2 + SEARCH < H - 8 && count < dxs.length; cy += STEP) {
            for (int cx = 24; cx + BLOCK / 2 + SEARCH < W - 8 && count < dxs.length; cx += STEP) {
                float[] motion = blockMatch(prev, gray, cx - BLOCK / 2, cy - BLOCK / 2);
                if (motion != null) {
                    dxs[count] = motion[0];
                    dys[count] = motion[1];
                    sads[count] = motion[2];
                    cxs[count] = cx;
                    cys[count] = cy;
                    count++;
                }
            }
        }
        prev = gray;
        if (count < 8) return decay();

        float medX = median(dxs, count);
        float medY = median(dys, count);

        double sumX = 0, sumY = 0, sumSad = 0, sumW = 0;
        double rotNum = 0, rotDen = 0;
        int inliers = 0;
        for (int i = 0; i < count; i++) {
            if (Math.abs(dxs[i] - medX) <= 2f && Math.abs(dys[i] - medY) <= 2f) {
                double wgt = 1.0 / (1.0 + sads[i] * 0.12);
                sumW += wgt;
                sumX += wgt * dxs[i];
                sumY += wgt * dys[i];
                sumSad += sads[i];
                double rx = cxs[i] - W / 2.0;
                double ry = cys[i] - H / 2.0;
                double du = dxs[i] - medX;
                double dv = dys[i] - medY;
                rotNum += wgt * (rx * dv - ry * du);
                rotDen += wgt * (rx * rx + ry * ry);
                inliers++;
            }
        }
        if (inliers < 6) return decay();

        float meanSadPerPixel = (float) (sumSad / inliers / (BLOCK * BLOCK));
        if (meanSadPerPixel > MAX_SAD_PER_PIXEL) return decay();

        float dxPix = (float) (sumX / sumW);
        float dyPix = (float) (sumY / sumW);
        float dAng = rotDen > 1.0 ? (float) (rotNum / rotDen) : 0f;

        posX += dxPix / W;
        posY += dyPix / H;
        posA += dAng;

        float speed = (float) Math.hypot(dxPix / W, dyPix / H) / dt;
        smoothSpeed += 0.08f * (speed - smoothSpeed);
        float adapt = Math.min(1f, smoothSpeed * 1.5f);
        float cutoff = CUTOFF_HZ + 1.6f * adapt;
        float alpha = (float) (1.0 - Math.exp(-2.0 * Math.PI * cutoff * dt));
        if (alpha < 0.02f) alpha = 0.02f;
        if (alpha > 0.6f) alpha = 0.6f;
        float rotCutoff = 0.30f + 0.8f * adapt;
        float rotAlpha = (float) (1.0 - Math.exp(-2.0 * Math.PI * rotCutoff * dt));
        if (rotAlpha < 0.015f) rotAlpha = 0.015f;
        if (rotAlpha > 0.45f) rotAlpha = 0.45f;
        smoothX += alpha * (posX - smoothX);
        smoothY += alpha * (posY - smoothY);
        smoothA += rotAlpha * (posA - smoothA);

        float shiftX = clamp(posX - smoothX, MAX_SHIFT);
        float shiftY = clamp(smoothY - posY, MAX_SHIFT);
        float rot = clamp(smoothA - posA, MAX_ROT);
        shiftX = softDeadband(shiftX, DEADBAND);
        shiftY = softDeadband(shiftY, DEADBAND_Y);
        rot = softDeadband(rot, ROT_DEADBAND);
        float diffX = shiftX - outShiftX;
        float diffY = shiftY - outShiftY;
        float big = Math.max(Math.abs(diffX), Math.abs(diffY));
        float outAlpha = big > 0.012f ? 0.85f : 0.45f;
        outShiftX += clampStep(diffX * outAlpha, 0.008f);
        outShiftY += clampStep(diffY * outAlpha, 0.008f);
        float diffR = rot - outRot;
        float rotOutAlpha = Math.abs(diffR) > 0.010f ? 0.70f : 0.30f;
        outRot += clampStep(diffR * rotOutAlpha, 0.004f);
        lastShiftX = outShiftX;
        lastShiftY = outShiftY;
        lastRot = outRot;
        return new float[]{outShiftX, outShiftY, outRot};
    }

    private float[] decay() {
        outShiftX *= 0.85f;
        outShiftY *= 0.85f;
        outRot *= 0.85f;
        if (Math.abs(outShiftX) < 0.001f) outShiftX = 0f;
        if (Math.abs(outShiftY) < 0.001f) outShiftY = 0f;
        if (Math.abs(outRot) < 0.001f) outRot = 0f;
        lastShiftX = outShiftX;
        lastShiftY = outShiftY;
        lastRot = outRot;
        return new float[]{lastShiftX, lastShiftY, lastRot};
    }

    private static float clamp(float v, float max) {
        if (v > max) return max;
        if (v < -max) return -max;
        return v;
    }

    private static float softDeadband(float v, float db) {
        float a = Math.abs(v);
        if (a <= db) return 0f;
        return (v > 0f ? 1f : -1f) * (a - db);
    }

    private static float clampStep(float v, float maxStep) {
        if (v > maxStep) return maxStep;
        if (v < -maxStep) return -maxStep;
        return v;
    }

    private static float median(float[] values, int count) {
        float[] copy = new float[count];
        System.arraycopy(values, 0, copy, 0, count);
        java.util.Arrays.sort(copy);
        return copy[count / 2];
    }

    private float[] blockMatch(byte[] prevImg, byte[] currImg, int ox, int oy) {
        int bestSad = Integer.MAX_VALUE;
        int bestDx = 0;
        int bestDy = 0;
        for (int dy = -SEARCH; dy <= SEARCH; dy++) {
            for (int dx = -SEARCH; dx <= SEARCH; dx++) {
                int sad = sad(prevImg, currImg, ox, oy, ox + dx, oy + dy, bestSad);
                if (sad < bestSad) {
                    bestSad = sad;
                    bestDx = dx;
                    bestDy = dy;
                }
            }
        }
        if (bestSad == Integer.MAX_VALUE) return null;
        float fx = subpixel(prevImg, currImg, ox, oy, bestDx, bestDy, bestSad, true);
        float fy = subpixel(prevImg, currImg, ox, oy, bestDx, bestDy, bestSad, false);
        return new float[]{bestDx + fx, bestDy + fy, bestSad / (float) (BLOCK * BLOCK)};
    }

    private float subpixel(byte[] prevImg, byte[] currImg, int ox, int oy,
                           int dx, int dy, int bestSad, boolean xAxis) {
        int sadMinus = sad(prevImg, currImg, ox, oy,
                ox + dx + (xAxis ? -1 : 0), oy + dy + (xAxis ? 0 : -1), Integer.MAX_VALUE);
        int sadPlus = sad(prevImg, currImg, ox, oy,
                ox + dx + (xAxis ? 1 : 0), oy + dy + (xAxis ? 0 : 1), Integer.MAX_VALUE);
        int denom = sadMinus - 2 * bestSad + sadPlus;
        if (denom <= 0) return 0f;
        float offset = 0.5f * (sadMinus - sadPlus) / denom;
        if (offset > 0.5f) return 0.5f;
        if (offset < -0.5f) return -0.5f;
        return offset;
    }

    private int sad(byte[] prevImg, byte[] currImg, int prevX, int prevY,
                    int currX, int currY, int limit) {
        int sum = 0;
        for (int y = 0; y < BLOCK; y++) {
            int prevRow = (prevY + y) * W + prevX;
            int currRow = (currY + y) * W + currX;
            for (int x = 0; x < BLOCK; x++) {
                int d = (prevImg[prevRow + x] & 0xff) - (currImg[currRow + x] & 0xff);
                sum += d < 0 ? -d : d;
                if (sum >= limit) return sum;
            }
        }
        return sum;
    }
}
