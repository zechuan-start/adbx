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
    /** One move event per step: 300 ms moves in 10 steps. */
    private static final long STEP_MS = 30;
    /** Rest at the end point so the release carries no fling velocity, and a drag can drop. */
    private static final long SWIPE_REST_MS = 100;

    private final UiAutomation automation;
    /**
     * True once an inject call for this action returned, whatever it returned: false also covers
     * a timed-out wait, after which the event may still reach the app. False means nothing was
     * injected.
     */
    boolean dispatched;
    /** Time spent in inject calls and how many there were, for {@link Timing}. */
    long injectMs;
    int events;

    Input(UiAutomation automation) {
        this.automation = automation;
    }

    void tap(int x, int y, long holdMs) throws AdbxError {
        long down = SystemClock.uptimeMillis();
        try {
            send(touch(down, down, MotionEvent.ACTION_DOWN, x, y));
            SystemClock.sleep(holdMs);
            send(touch(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x, y));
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
        int x = fromX;
        int y = fromY;
        try {
            send(touch(down, down, MotionEvent.ACTION_DOWN, fromX, fromY));
            SystemClock.sleep(holdMs);
            int steps = steps(durationMs);
            for (int i = 1; i <= steps; i++) {
                SystemClock.sleep(durationMs / steps);
                x = fromX + (toX - fromX) * i / steps;
                y = fromY + (toY - fromY) * i / steps;
                send(touch(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, x, y));
            }
            SystemClock.sleep(SWIPE_REST_MS);
            send(touch(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, x, y));
            send(touch(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x, y));
        } catch (AdbxError | RuntimeException e) {
            cancel(down, x, y);
            throw e;
        }
    }

    /**
     * Two fingers on a horizontal line through (cx, cy), each moving from {@code fromR} to
     * {@code toR} pixels off the center: apart zooms in, together zooms out.
     */
    void pinch(int cx, int cy, int fromR, int toR, long durationMs) throws AdbxError {
        long down = SystemClock.uptimeMillis();
        int r = fromR;
        int[] both = {cx - r, cy, cx + r, cy};
        try {
            send(touch(down, down, MotionEvent.ACTION_DOWN, cx - r, cy));
            send(touch(down, SystemClock.uptimeMillis(), pointerAction(MotionEvent.ACTION_POINTER_DOWN), both));
            int steps = steps(durationMs);
            for (int i = 1; i <= steps; i++) {
                SystemClock.sleep(durationMs / steps);
                r = fromR + (toR - fromR) * i / steps;
                both = new int[] {cx - r, cy, cx + r, cy};
                send(touch(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, both));
            }
            SystemClock.sleep(SWIPE_REST_MS);
            send(touch(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, both));
            send(touch(down, SystemClock.uptimeMillis(), pointerAction(MotionEvent.ACTION_POINTER_UP), both));
            send(touch(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, cx - r, cy));
        } catch (AdbxError | RuntimeException e) {
            cancel(down, both);
            throw e;
        }
    }

    private static int steps(long durationMs) {
        return (int) Math.max(1, durationMs / STEP_MS);
    }

    /** The second pointer (index 1) going down or up. */
    private static int pointerAction(int action) {
        return action | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT);
    }

    void key(int keyCode) throws AdbxError {
        long down = SystemClock.uptimeMillis();
        try {
            send(key(down, down, KeyEvent.ACTION_DOWN, keyCode));
            send(key(down, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, keyCode));
        } catch (AdbxError | RuntimeException e) {
            if (dispatched) {
                // The key may be held down for the system: release it once more, then report.
                try {
                    send(key(down, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, keyCode));
                } catch (AdbxError | RuntimeException retry) {
                    Log.w(Main.TAG, "key up retry failed: " + retry);
                }
            }
            throw e;
        }
    }

    /** Injects and then recycles {@code event}: the caller owns injected events. */
    private void send(InputEvent event) throws AdbxError {
        boolean ok;
        long start = SystemClock.uptimeMillis();
        try {
            ok = automation.injectInputEvent(event, true);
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
