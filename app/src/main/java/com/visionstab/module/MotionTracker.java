package com.visionstab.module;

public class MotionTracker {

    static final int W = 256;
    static final int H = 144;
    private static final int BLOCK = 16;
    private static final int SEARCH = 7;
    private static final int STEP = 32;
    private static final float MAX_SHIFT = 0.06f;
    private static final float CUTOFF_HZ = 0.8f;

    private byte[] prev;
    private float posX;
    private float posY;
    private float smoothX;
    private float smoothY;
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
        int count = 0;

        for (int cy = 24; cy + BLOCK / 2 + SEARCH < H - 8 && count < dxs.length; cy += STEP) {
            for (int cx = 24; cx + BLOCK / 2 + SEARCH < W - 8 && count < dxs.length; cx += STEP) {
                int[] motion = blockMatch(prev, gray, cx - BLOCK / 2, cy - BLOCK / 2);
                if (motion != null) {
                    dxs[count] = motion[0];
                    dys[count] = motion[1];
                    count++;
                }
            }
        }
        prev = gray;
        if (count < 8) return null;

        float medX = median(dxs, count);
        float medY = median(dys, count);

        double sumX = 0, sumY = 0;
        int inliers = 0;
        for (int i = 0; i < count; i++) {
            if (Math.abs(dxs[i] - medX) <= 2f && Math.abs(dys[i] - medY) <= 2f) {
                sumX += dxs[i];
                sumY += dys[i];
                inliers++;
            }
        }
        if (inliers < 6) return null;

        float dxPix = (float) (sumX / inliers);
        float dyPix = (float) (sumY / inliers);

        posX += dxPix / W;
        posY += dyPix / H;

        float alpha = (float) (1.0 - Math.exp(-2.0 * Math.PI * CUTOFF_HZ * dt));
        if (alpha < 0.02f) alpha = 0.02f;
        if (alpha > 0.6f) alpha = 0.6f;
        smoothX += alpha * (posX - smoothX);
        smoothY += alpha * (posY - smoothY);

        float shiftX = clamp(smoothX - posX);
        float shiftY = clamp(posY - smoothY);
        return new float[]{shiftX, shiftY};
    }

    private static float clamp(float v) {
        if (v > MAX_SHIFT) return MAX_SHIFT;
        if (v < -MAX_SHIFT) return -MAX_SHIFT;
        return v;
    }

    private static float median(float[] values, int count) {
        float[] copy = new float[count];
        System.arraycopy(values, 0, copy, 0, count);
        java.util.Arrays.sort(copy);
        return copy[count / 2];
    }

    private int[] blockMatch(byte[] prevImg, byte[] currImg, int ox, int oy) {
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
        return new int[]{bestDx, bestDy};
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
