package adbx;

/**
 * When and where a gesture's move events go: one per display frame, timed from the start of the
 * move so a slow inject does not stretch the gesture, each at the eased position for the moment it
 * is sent. No Android classes, so server/test runs it with plain java.
 */
final class Motion {
    private final long start;
    private final long durationMs;
    private final double frameMs;

    Motion(long start, long durationMs, double frameMs) {
        this.start = start;
        this.durationMs = durationMs;
        this.frameMs = frameMs;
    }

    /**
     * When to send the next move after {@code now}: the next frame boundary, the last one at the
     * end of the move, or {@code now} once that end has passed. Frames already missed are skipped,
     * not sent in a burst.
     */
    long next(long now) {
        long frames = (long) Math.floor((now - start) / frameMs) + 1;
        long at = Math.min(start + durationMs, start + (long) Math.ceil(frames * frameMs));
        return Math.max(now, at);
    }

    /**
     * How far along the path the pointers are at {@code now}, 0 to 1: slow at both ends
     * (smoothstep), so the finger eases in and comes to rest at the end point.
     */
    double progress(long now) {
        double t = Math.min(1, Math.max(0, (now - start) / (double) durationMs));
        return t * t * (3 - 2 * t);
    }

    boolean done(long now) {
        return now - start >= durationMs;
    }
}
