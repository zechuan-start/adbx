package adbx;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Tests {@link Settle} with a fake clock: each scripted read takes a set time and returns a value
 * or fails. Run by scripts/build.sh with plain java, no Android classes.
 */
public final class SettleTest {
    private static final class Clock implements Settle.Clock {
        long now;

        @Override
        public long now() {
            return now;
        }

        @Override
        public void sleep(long ms) {
            now += ms;
        }
    }

    /** One scripted read: a value, or null for a failed read, taking {@code ms}. */
    private static final class Read {
        final String value;
        final long ms;

        Read(String value, long ms) {
            this.value = value;
            this.ms = ms;
        }
    }

    private static final class Script implements Settle.Source<String> {
        final Clock clock;
        final ArrayDeque<Read> reads;
        /** The last scripted read repeats once the script runs out. */
        Read last;
        final List<Long> starts = new ArrayList<>();

        Script(Clock clock, Read... reads) {
            this.clock = clock;
            this.reads = new ArrayDeque<>(Arrays.asList(reads));
        }

        @Override
        public String read() throws AdbxError {
            if (!reads.isEmpty()) {
                last = reads.removeFirst();
            }
            starts.add(clock.now);
            clock.now += last.ms;
            if (last.value == null) {
                throw new AdbxError("root_unavailable", "scripted failure");
            }
            return last.value;
        }

        @Override
        public boolean same(String a, String b) {
            return a.equals(b);
        }
    }

    private static int failures;

    public static void main(String[] args) throws Exception {
        slowReadsNeedTwoReads();
        fastReadsNeedThreeReads();
        changeRestartsTheQuietRun();
        failedReadDropsTheBase();
        neverStableReturnsLatestAsUnstable();
        finalReadFailureIsThrown();
        seedCountsAsFirstSample();
        seedThatDiffersIsReplaced();
        nextStartKeepsCadenceWithoutBase();
        if (failures > 0) {
            System.err.println(failures + " SettleTest check(s) failed");
            System.exit(1);
        }
        System.out.println("SettleTest ok");
    }

    /** 400 ms reads: 0-400, then 600-1000 confirms. Sampling back to back took three reads, to 1200. */
    private static void slowReadsNeedTwoReads() throws AdbxError {
        Clock clock = new Clock();
        Script s = new Script(clock, new Read("a", 400));
        Settle.Result<String> r = new Settle<>(s, clock).await(null);
        check("slow: stable", r.stable);
        check("slow: reads " + s.starts, s.starts.equals(Arrays.asList(0L, 600L)));
        check("slow: ends at " + clock.now, clock.now == 1000);
    }

    /** 20 ms reads: 0, 200, then 505 instead of 600. */
    private static void fastReadsNeedThreeReads() throws AdbxError {
        Clock clock = new Clock();
        Script s = new Script(clock, new Read("a", 20));
        Settle.Result<String> r = new Settle<>(s, clock).await(null);
        check("fast: stable", r.stable);
        check("fast: reads " + s.starts, s.starts.equals(Arrays.asList(0L, 200L, 505L)));
        check("fast: quiet long enough", clock.now - 20 >= Settle.STABLE_MS);
    }

    private static void changeRestartsTheQuietRun() throws AdbxError {
        Clock clock = new Clock();
        Script s = new Script(clock, new Read("a", 100), new Read("b", 100), new Read("b", 100));
        Settle.Result<String> r = new Settle<>(s, clock).await(null);
        check("change: value", r.value.equals("b") && r.stable);
        // "b" first seen at 300: no read may confirm before 800.
        check("change: ends at " + clock.now, clock.now >= 800);
    }

    private static void failedReadDropsTheBase() throws AdbxError {
        Clock clock = new Clock();
        Script s = new Script(clock, new Read("a", 100), new Read(null, 100), new Read("a", 100));
        Settle.Result<String> r = new Settle<>(s, clock).await(null);
        check("failed read: stable", r.stable);
        // The run restarts after the failure: the read at 400-500 is the new base.
        check("failed read: ends at " + clock.now, clock.now >= 1000);
    }

    private static void neverStableReturnsLatestAsUnstable() throws AdbxError {
        Clock clock = new Clock();
        Read[] reads = new Read[60];
        for (int i = 0; i < reads.length; i++) {
            reads[i] = new Read("v" + i, 100);
        }
        Script s = new Script(clock, reads);
        Settle.Result<String> r = new Settle<>(s, clock).await(null);
        check("unstable: not stable", !r.stable);
        check("unstable: latest value " + r.value, r.value.equals("v" + (s.starts.size() - 1)));
        check("unstable: within budget", clock.now <= Settle.BUDGET_MS + 100);
    }

    private static void finalReadFailureIsThrown() {
        Clock clock = new Clock();
        Read[] reads = new Read[60];
        for (int i = 0; i < reads.length; i++) {
            // Changing values, then only failures from 4 s on.
            reads[i] = new Read(i < 20 ? "v" + i : null, 200);
        }
        Script s = new Script(clock, reads);
        try {
            new Settle<>(s, clock).await(null);
            check("final failure: thrown", false);
        } catch (AdbxError e) {
            check("final failure: code " + e.code, e.code.equals("root_unavailable"));
        }
    }

    /** A 400 ms read just before the wait: one more read, ending at 1000, confirms it. */
    private static void seedCountsAsFirstSample() throws AdbxError {
        Clock clock = new Clock();
        clock.now = 400;
        Script s = new Script(clock, new Read("a", 400));
        Settle.Result<String> r = new Settle<>(s, clock).await(new Settle.Seed<>("a", 0, 400));
        check("seed: stable", r.stable);
        check("seed: reads " + s.starts, s.starts.equals(Arrays.asList(600L)));
    }

    private static void seedThatDiffersIsReplaced() throws AdbxError {
        Clock clock = new Clock();
        clock.now = 400;
        Script s = new Script(clock, new Read("b", 400));
        Settle.Result<String> r = new Settle<>(s, clock).await(new Settle.Seed<>("a", 0, 400));
        check("seed differs: value", r.value.equals("b") && r.stable);
        check("seed differs: reads " + s.starts, s.starts.size() == 2);
    }

    private static void nextStartKeepsCadenceWithoutBase() {
        check("no base", Settle.nextStart(100, 0, -1, 100) == 200);
        check("no base, slow read", Settle.nextStart(400, 0, -1, 400) == 400);
        // The next read can confirm: no change.
        check("can confirm", Settle.nextStart(300, 200, 0, 100) == 400);
    }

    private static void check(String what, boolean ok) {
        if (!ok) {
            failures++;
            System.err.println("FAIL " + what);
        }
    }
}
