package adbx;

/**
 * Waits for a stable screen: reads until the result has not changed for {@link #STABLE_MS}, within
 * {@link #BUDGET_MS}. Free of Android classes, so its timing is tested off the device with a fake
 * clock (server/test).
 */
final class Settle<T> {
    /** The pruned tree must stay the same this long to count as stable. */
    static final long STABLE_MS = 500;
    static final long BUDGET_MS = 5000;
    /** Reads start this far apart, or back to back when a read takes longer. */
    static final long SAMPLE_MS = 200;

    interface Source<T> {
        T read() throws AdbxError;

        boolean same(T a, T b);
    }

    interface Clock {
        long now();

        void sleep(long ms);
    }

    static final class Result<T> {
        final T value;
        final boolean stable;

        Result(T value, boolean stable) {
            this.value = value;
            this.stable = stable;
        }
    }

    /** A successful read made just before the wait, used as its first sample. */
    static final class Seed<T> {
        final T value;
        final long start;
        final long end;

        Seed(T value, long start, long end) {
            this.value = value;
            this.start = start;
            this.end = end;
        }
    }

    private final Source<T> source;
    private final Clock clock;

    Settle(Source<T> source, Clock clock) {
        this.source = source;
        this.clock = clock;
    }

    /**
     * Only two successful reads in a row can count as quiet: a failed read drops the comparison
     * base. Out of budget, the latest read is returned as unstable if it succeeded; if it failed,
     * its error is thrown, because an earlier read is no longer the current screen.
     *
     * @param seed a read nothing has acted on since, or null to start with a fresh read
     */
    Result<T> await(Seed<T> seed) throws AdbxError {
        long deadline = clock.now() + BUDGET_MS;
        T base = null;
        long since = -1;
        long start = clock.now();
        if (seed != null) {
            base = seed.value;
            since = seed.end;
            start = nextStart(clock.now(), seed.start, since, seed.end - seed.start);
        }
        while (true) {
            clock.sleep(Math.max(0, start - clock.now()));
            long readStart = clock.now();
            T cur = null;
            AdbxError error = null;
            try {
                cur = source.read();
            } catch (AdbxError e) {
                error = e;
            }
            long now = clock.now();
            if (cur == null) {
                base = null;
                since = -1;
            } else if (base != null && source.same(cur, base)) {
                if (now - since >= STABLE_MS) {
                    return new Result<>(cur, true);
                }
            } else {
                base = cur;
                since = now;
            }
            if (now >= deadline) {
                if (error != null) {
                    throw error;
                }
                return new Result<>(cur, false);
            }
            start = nextStart(now, readStart, since, now - readStart);
        }
    }

    /**
     * When the next read starts. Normally {@link #SAMPLE_MS} after the last one started. When that
     * read would end too early to confirm the quiet run that began at {@code quietSince}, and the
     * read after it would end later than needed, it starts later instead (by at most one interval)
     * so that it ends just past the confirmation point: one read fewer for the same quiet time.
     *
     * @param quietSince when the current unchanged run began, or -1 without a comparison base
     * @param readMs how long the last read took, the estimate for the next one
     */
    static long nextStart(long now, long lastStart, long quietSince, long readMs) {
        long next = Math.max(now, lastStart + SAMPLE_MS);
        if (quietSince < 0) {
            return next;
        }
        long confirmAt = quietSince + STABLE_MS;
        if (next + readMs >= confirmAt) {
            return next;
        }
        long after = Math.max(next + readMs, next + SAMPLE_MS);
        if (after + readMs < confirmAt) {
            return next;
        }
        // A quarter of a read of slack, so a slightly faster read still ends past confirmAt.
        long delayed = confirmAt - readMs + readMs / 4;
        return delayed < after && delayed - next <= SAMPLE_MS ? delayed : next;
    }
}
