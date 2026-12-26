package com.visionstab.module;

import java.util.ArrayList;

// ------------------------------------------------------------------
// Motion estimator (same block matching as the live tracker, but it
// only integrates the trajectory; smoothing happens offline)
// ------------------------------------------------------------------
class OfflineEstimator {
    static final int TW = 256;
    static final int TH = 144;
    private static final int BLOCK = 16;
    private static final int SEARCH = 10;
    private static final int STEP = 32;
    private static final float MAX_SAD_PER_PIXEL = 22f;

    static final int X = 0;
    static final int Y = 1;
    static final int A = 2;

    private byte[] prev;
    private float curX;
    private float curY;
    private float curA;
    private final ArrayList<Float> xs = new ArrayList<>();
    private final ArrayList<Float> ys = new ArrayList<>();
    private final ArrayList<Float> as = new ArrayList<>();

    int size() {
        return xs.size();
    }

    float[] toArray(int which) {
        ArrayList<Float> src = which == X ? xs : (which == Y ? ys : as);
        float[] out = new float[src.size()];
        for (int i = 0; i < out.length; i++) out[i] = src.get(i);
        return out;
    }

    void accept(byte[] gray) {
        if (prev == null || gray.length != TW * TH) {
            prev = gray;
            xs.add(curX);
            ys.add(curY);
            as.add(curA);
            return;
        }
        float[] motion = estimate(prev, gray);
        prev = gray;
        if (motion != null) {
            curX += motion[0] / TW;
            curY += motion[1] / TH;
            curA += motion[2];
        }
        xs.add(curX);
        ys.add(curY);
        as.add(curA);
    }

    private float[] estimate(byte[] prevImg, byte[] currImg) {
        float[] dxs = new float[64];
        float[] dys = new float[64];
        float[] sads = new float[64];
        int[] cxs = new int[64];
        int[] cys = new int[64];
        int count = 0;
        for (int cy = 24; cy + BLOCK / 2 + SEARCH < TH - 8 && count < dxs.length; cy += STEP) {
            for (int cx = 24; cx + BLOCK / 2 + SEARCH < TW - 8 && count < dxs.length; cx += STEP) {
                float[] m = blockMatch(prevImg, currImg, cx - BLOCK / 2, cy - BLOCK / 2);
                if (m != null) {
                    dxs[count] = m[0];
                    dys[count] = m[1];
                    sads[count] = m[2];
                    cxs[count] = cx;
                    cys[count] = cy;
                    count++;
                }
            }
        }
        if (count < 8) return null;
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
                double rx = cxs[i] - TW / 2.0;
                double ry = cys[i] - TH / 2.0;
                double du = dxs[i] - medX;
                double dv = dys[i] - medY;
                rotNum += wgt * (rx * dv - ry * du);
                rotDen += wgt * (rx * rx + ry * ry);
                inliers++;
            }
        }
        if (inliers < 6) return null;
        float meanSad = (float) (sumSad / inliers);
        if (meanSad > MAX_SAD_PER_PIXEL) return null;
        float dxPix = (float) (sumX / sumW);
        float dyPix = (float) (sumY / sumW);
        float dAng = rotDen > 1.0 ? (float) (rotNum / rotDen) : 0f;
        return new float[]{dxPix, dyPix, dAng};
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
            int prevRow = (prevY + y) * TW + prevX;
            int currRow = (currY + y) * TW + currX;
            for (int x = 0; x < BLOCK; x++) {
                int d = (prevImg[prevRow + x] & 0xff) - (currImg[currRow + x] & 0xff);
                sum += d < 0 ? -d : d;
                if (sum >= limit) return sum;
            }
        }
        return sum;
    }
}
