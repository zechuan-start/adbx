package adbx;

import android.app.UiAutomation;
import android.os.SystemClock;
import android.util.Log;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.MotionEvent;

/** Injects touches and keys for one action and tracks whether anything reached the system. */
final class Input {
    static final long TAP_MS = 50;
    /** A scroll swipe; scroll's distances were tuned with it (see Commands.swipe). */
    static final long SCROLL_MS = 300;
    /**
     * Rest at the end point before the release. Past 40 ms without movement VelocityTracker counts
     * the finger as stopped, so the release never flings; a drag also needs the pause to drop.
     */
    private static final long SWIPE_REST_MS = 100;

    /** Pointer positions, x and y per pointer, at a point {@code p} (0 to 1) along a move. */
    private interface Path {
        int[] at(double p);
    }

    private final UiAutomation automation;
    private final Screen screen;
    /**
     * True once an inject call for this action returned, whatever it returned: false also covers
     * a timed-out wait, after which the event may still reach the app. False means nothing was
     * injected.
     */
    boolean dispatched;
    /** Time spent in inject calls and how many there were, for {@link Timing}. */
    long injectMs;
    int events;

    Input(UiAutomation automation, Screen screen) {
        this.automation = automation;
        this.screen = screen;
    }

    void tap(int x, int y, long holdMs) throws AdbxError {
        long down = SystemClock.uptimeMillis();
        try {
            send(touch(down, down, MotionEvent.ACTION_DOWN, x, y), true);
            SystemClock.sleep(holdMs);
            send(touch(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x, y), true);
        } catch (AdbxError | RuntimeException e) {
            cancel(down, x, y);
            throw e;
        }
    }

    /**
     * One finger from one point to another: press, hold for {@code holdMs} (a drag needs the
     * long press first), move over {@code durationMs}, rest, release.
     */
    void swipe(int fromX, int fromY, int toX, int toY, long holdMs, long durationMs) throws AdbxError {
        long down = SystemClock.uptimeMillis();
        int[] at = {fromX, fromY};
        try {
            send(touch(down, down, MotionEvent.ACTION_DOWN, at), true);
            SystemClock.sleep(holdMs);
            at = move(down, durationMs, p -> new int[] {lerp(fromX, toX, p), lerp(fromY, toY, p)});
            SystemClock.sleep(SWIPE_REST_MS);
            send(touch(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, at), true);
            send(touch(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, at), true);
        } catch (AdbxError | RuntimeException e) {
            cancel(down, at);
            throw e;
        }
    }

    /**
     * Two fingers on a horizontal line through (cx, cy), each moving from {@code fromR} to
     * {@code toR} pixels off the center: apart zooms in, together zooms out.
     */
    void pinch(int cx, int cy, int fromR, int toR, long durationMs) throws AdbxError {
        long down = SystemClock.uptimeMillis();
        int[] both = {cx - fromR, cy, cx + fromR, cy};
        try {
            send(touch(down, down, MotionEvent.ACTION_DOWN, both[0], both[1]), true);
            send(touch(down, SystemClock.uptimeMillis(), pointerAction(MotionEvent.ACTION_POINTER_DOWN), both), true);
            both = move(down, durationMs, p -> {
                int r = lerp(fromR, toR, p);
                return new int[] {cx - r, cy, cx + r, cy};
            });
            SystemClock.sleep(SWIPE_REST_MS);
            send(touch(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, both), true);
            send(touch(down, SystemClock.uptimeMillis(), pointerAction(MotionEvent.ACTION_POINTER_UP), both), true);
            send(touch(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, both[0], both[1]), true);
        } catch (AdbxError | RuntimeException e) {
            cancel(down, both);
            throw e;
        }
    }

    /**
     * Moves the pointers along {@code path} over {@code durationMs}, one event per display frame
     * (see {@link Motion}), and returns where they ended. Moves are injected without waiting for
     * the app: a synchronous inject returns only once the app has consumed the event, at its next
     * frame, which spaced the events several frames apart. Injected events are dispatched in order
     * and the release after them is synchronous, so the moves are handled before a gesture returns.
     */
    private int[] move(long down, long durationMs, Path path) throws AdbxError {
        Motion motion = new Motion(SystemClock.uptimeMillis(), durationMs, screen.frameMs());
        int[] at;
        long sent;
        do {
            long now = SystemClock.uptimeMillis();
            SystemClock.sleep(motion.next(now) - now);
            sent = SystemClock.uptimeMillis();
            at = path.at(motion.progress(sent));
            send(touch(down, sent, MotionEvent.ACTION_MOVE, at), false);
        } while (!motion.done(sent));
        return at;
    }

    private static int lerp(int from, int to, double p) {
        return (int) Math.round(from + (to - from) * p);
    }

    /** The second pointer (index 1) going down or up. */
    private static int pointerAction(int action) {
        return action | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT);
    }

    void key(int keyCode) throws AdbxError {
        long down = SystemClock.uptimeMillis();
        try {
            send(key(down, down, KeyEvent.ACTION_DOWN, keyCode), true);
            send(key(down, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, keyCode), true);
        } catch (AdbxError | RuntimeException e) {
            if (dispatched) {
                // The key may be held down for the system: release it once more, then report.
                try {
                    send(key(down, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, keyCode), true);
                } catch (AdbxError | RuntimeException retry) {
                    Log.w(Main.TAG, "key up retry failed: " + retry);
                }
            }
            throw e;
        }
    }

    /**
     * Injects and then recycles {@code event}: the caller owns injected events. With {@code sync}
     * the call returns once the event is handled; without, once it is queued, in order with the
     * other injected events.
     */
    private void send(InputEvent event, boolean sync) throws AdbxError {
        boolean ok;
        long start = SystemClock.uptimeMillis();
        try {
            ok = automation.injectInputEvent(event, sync);
        } catch (SecurityException e) {
            // Rejected by the permission check, before anything was injected.
            throw new AdbxError("inject_denied", "input injection denied: " + e.getMessage()
                    + " (on Xiaomi enable \"USB debugging (Security settings)\")");
        } finally {
            injectMs += SystemClock.uptimeMillis() - start;
            events++;
            recycle(event);
        }
        dispatched = true;
        if (!ok) {
            throw new AdbxError("inject_failed", "injectInputEvent returned false (the event may still have been delivered)");
        }
    }

    /**
     * Best effort after a failed gesture, once any event may have reached the system (a denied
     * first press reached nothing). The original failure is what gets reported.
     */
    private void cancel(long down, int... xy) {
        if (!dispatched) {
            return;
        }
        MotionEvent event = touch(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_CANCEL, xy);
        try {
            if (!automation.injectInputEvent(event, true)) {
                Log.w(Main.TAG, "touch cancel returned false");
            }
        } catch (RuntimeException e) {
            Log.w(Main.TAG, "touch cancel failed", e);
        } finally {
            event.recycle();
        }
    }

    private static void recycle(InputEvent event) {
        if (event instanceof MotionEvent) {
            ((MotionEvent) event).recycle();
        }
    }

    /** A touch event with one pointer per (x, y) pair, pointer ids 0, 1, ... */
    private static MotionEvent touch(long downTime, long eventTime, int action, int... xy) {
        int count = xy.length / 2;
        MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[count];
        MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[count];
        for (int i = 0; i < count; i++) {
            props[i] = new MotionEvent.PointerProperties();
            props[i].id = i;
            props[i].toolType = MotionEvent.TOOL_TYPE_FINGER;
            coords[i] = new MotionEvent.PointerCoords();
            coords[i].x = xy[2 * i];
            coords[i].y = xy[2 * i + 1];
            coords[i].pressure = 1f;
            coords[i].size = 1f;
        }
        return MotionEvent.obtain(downTime, eventTime, action, count, props, coords,
                0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0);
    }

    private static KeyEvent key(long downTime, long eventTime, int action, int keyCode) {
        return new KeyEvent(downTime, eventTime, action, keyCode, 0, 0, KeyCharacterMap.VIRTUAL_KEYBOARD,
                0, KeyEvent.FLAG_FROM_SYSTEM, InputDevice.SOURCE_KEYBOARD);
    }
}
