package adbx;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Tests {@link Motion} by playing a move against a fake clock in which each send takes a set
 * time. Run by scripts/build.sh with plain java, no Android classes.
 */
public final class MotionTest {
    private static int failures;

    public static void main(String[] args) {
        oneEventPerFrame();
        slowSendsSkipMissedFrames();
        shortMoveEndsOnTime();
        easesInAndOut();
        if (failures > 0) {
            System.err.println(failures + " MotionTest check(s) failed");
            System.exit(1);
        }
        System.out.println("MotionTest ok");
    }

    /** Send times of a move from 0, as Input.move runs it, with each send taking {@code sendMs}. */
    private static List<Long> play(long durationMs, double frameMs, long sendMs) {
        Motion m = new Motion(0, durationMs, frameMs);
        List<Long> sent = new ArrayList<>();
        long now = 0;
        do {
            now = m.next(now);
            sent.add(now);
            now += sendMs;
        } while (!m.done(sent.get(sent.size() - 1)));
        return sent;
    }

    private static void oneEventPerFrame() {
        // 120 Hz: a 50 ms move is six frames, the last one at the end.
        List<Long> sent = play(50, 1000.0 / 120, 0);
        check("120 Hz: " + sent, sent.equals(Arrays.asList(9L, 17L, 25L, 34L, 42L, 50L)));
        // A 300 ms scroll at 120 Hz: 36 events, none more than one frame apart.
        sent = play(300, 1000.0 / 120, 1);
        check("scroll: " + sent.size() + " events", sent.size() == 36);
        for (int i = 1; i < sent.size(); i++) {
            check("scroll: gap at " + sent.get(i), sent.get(i) - sent.get(i - 1) <= 9);
        }
    }

    private static void slowSendsSkipMissedFrames() {
        // A send that takes 20 ms at 60 Hz: the next event goes at the next frame boundary, not
        // in a burst for the frames that went by; once the end has passed, the last goes at once.
        List<Long> sent = play(100, 1000.0 / 60, 20);
        check("slow: " + sent, sent.equals(Arrays.asList(17L, 50L, 84L, 104L)));
    }

    private static void shortMoveEndsOnTime() {
        // Shorter than a frame: one event, at the end.
        List<Long> sent = play(5, 1000.0 / 60, 0);
        check("short: " + sent, sent.equals(Arrays.asList(5L)));
    }

    private static void easesInAndOut() {
        Motion m = new Motion(1000, 300, 8);
        check("ease: starts at 0", m.progress(1000) == 0);
        check("ease: ends at 1", m.progress(1300) == 1 && m.progress(1400) == 1);
        check("ease: half way at the middle", Math.abs(m.progress(1150) - 0.5) < 1e-9);
        double prev = 0;
        double first = m.progress(1010);
        double middle = m.progress(1160) - m.progress(1150);
        for (long t = 1000; t <= 1300; t += 10) {
            double p = m.progress(t);
            check("ease: never goes back at " + t, p >= prev);
            prev = p;
        }
        // Slow at the ends: the first 10 ms cover far less than 10 ms in the middle.
        check("ease: slow start " + first + " vs " + middle, first < middle / 5);
    }

    private static void check(String what, boolean ok) {
        if (!ok) {
            failures++;
            System.err.println("FAIL " + what);
        }
    }
}
