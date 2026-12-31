package com.visionstab.module;

/**
 * Maps camera sensor timestamps onto the monotonic timebase used by EGL and
 * MediaRecorder audio, preserving the sensor cadence that avoids GL queue
 * jitter in the output file.
 *
 * Camera2 sensor timestamps are normally either {@code System.nanoTime()}
 * (monotonic) or {@code SystemClock.elapsedRealtimeNanos()} (boottime, which
 * keeps counting during deep sleep). Vendors may use another clock base, an
 * invalid/zero timestamp, or reset the sensor clock. The aligner identifies
 * the two standard clocks when they match the current frame time, anchors an
 * unknown clock to the first frame once (constant offset, so cadence stays
 * exact), and falls back to render time only for invalid or duplicate stamps.
 * A timebase jump or reset re-anchors to the current frame instead of
 * injecting a huge offset or a 1 ms-per-frame monotonic clamp.
 */
final class EncoderPtsAligner {
    /** A sensor stamp this close to a known clock is trusted as that clock. */
    private static final long CLOCK_MATCH_TOLERANCE_NANOS = 2_000_000_000L;
    /** A backward jump larger than this is a sensor clock reset, not jitter. */
    private static final long CLOCK_RESET_TOLERANCE_NANOS = 1_000_000_000L;
    /** Re-anchor an already aligned clock if it drifts this far from now. */
    private static final long MAX_TIMEBASE_DRIFT_NANOS = 5_000_000_000L;
    /** Minimum PTS spacing accepted by MediaCodec/muxers. */
    private static final long MIN_FRAME_STEP_NANOS = 1_000_000L;

    private boolean hasSensor;
    private long sensorOffsetNanos;
    private long lastSensorStamp;
    private long lastPts;

    /** Drops all timing history (new proxy / camera session). */
    void reset() {
        hasSensor = false;
        sensorOffsetNanos = 0L;
        lastSensorStamp = 0L;
        lastPts = 0L;
    }

    /**
     * @param frameStamp raw SurfaceTexture timestamp in nanoseconds (0 if absent)
     * @param monoNow current System.nanoTime()
     * @param bootNow current SystemClock.elapsedRealtimeNanos()
     * @return a strictly increasing presentation timestamp in the monotonic timebase
     */
    long align(long frameStamp, long monoNow, long bootNow) {
        if (frameStamp > 0L) {
            if (!hasSensor) {
                anchor(frameStamp, monoNow, bootNow);
                return submitSensor(frameStamp);
            }
            if (frameStamp > lastSensorStamp) {
                long predicted = frameStamp + sensorOffsetNanos;
                if (absDiff(predicted, monoNow) > MAX_TIMEBASE_DRIFT_NANOS) {
                    // The sensor clock jumped or the offset no longer maps
                    // onto monotonic time; re-anchor on this frame.
                    sensorOffsetNanos = monoNow - frameStamp;
                }
                return submitSensor(frameStamp);
            }
            if (lastSensorStamp - frameStamp > CLOCK_RESET_TOLERANCE_NANOS) {
                // Large backwards jump: the camera pipeline reset its sensor
                // clock. Keep the exact new cadence, aligned to now.
                sensorOffsetNanos = monoNow - frameStamp;
                lastSensorStamp = frameStamp;
                return submitSensor(frameStamp);
            }
            // Duplicate or tiny backwards jitter: not useful for cadence.
        }
        return fallback(monoNow);
    }

    private void anchor(long stamp, long monoNow, long bootNow) {
        long errMono = absDiff(stamp, monoNow);
        long errBoot = absDiff(stamp, bootNow);
        if (errMono <= CLOCK_MATCH_TOLERANCE_NANOS && errMono <= errBoot) {
            // Monotonic sensor clock: forward as-is.
            sensorOffsetNanos = 0L;
        } else if (errBoot <= CLOCK_MATCH_TOLERANCE_NANOS) {
            // elapsedRealtime includes deep sleep; subtract the current sleep
            // skew so the mapped stamp shares the monotonic/EGL/audio base.
            sensorOffsetNanos = -(bootNow - monoNow);
        } else {
            // Vendor-specific clock base: align this frame to now and keep a
            // constant offset so subsequent frame deltas remain exact.
            sensorOffsetNanos = monoNow - stamp;
        }
        hasSensor = true;
    }

    private long submitSensor(long stamp) {
        long pts = stamp + sensorOffsetNanos;
        if (lastPts > 0L && pts <= lastPts) {
            long shift = lastPts + MIN_FRAME_STEP_NANOS - pts;
            sensorOffsetNanos += shift;
            pts += shift;
        } else if (pts <= 0L) {
            long shift = MIN_FRAME_STEP_NANOS - pts;
            sensorOffsetNanos += shift;
            pts += shift;
        }
        lastSensorStamp = stamp;
        lastPts = pts;
        return pts;
    }

    private long fallback(long monoNow) {
        long pts = monoNow;
        if (lastPts > 0L && pts <= lastPts) {
            pts = lastPts + MIN_FRAME_STEP_NANOS;
        } else if (pts <= 0L) {
            pts = lastPts > 0L ? lastPts + MIN_FRAME_STEP_NANOS : MIN_FRAME_STEP_NANOS;
        }
        lastPts = pts;
        return pts;
    }

    private static long absDiff(long a, long b) {
        long d = a >= b ? a - b : b - a;
        return d < 0L ? Long.MAX_VALUE : d;
    }
}
