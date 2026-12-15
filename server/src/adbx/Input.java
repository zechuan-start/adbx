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
    /** Above the default long-press timeout (400 ms) and the "medium" accessibility setting. */
    static final long LONG_PRESS_MS = 1000;
    private static final long SWIPE_MS = 300;
    private static final int SWIPE_STEPS = 10;
    /** Rest at the end point so the release carries no fling velocity. */
    private static final long SWIPE_REST_MS = 100;

    private final UiAutomation automation;
    /**
     * True once an inject call for this action returned, whatever it returned: false also covers
     * a timed-out wait, after which the event may still reach the app. False means nothing was
     * injected.
     */
    boolean dispatched;

    Input(UiAutomation automation) {
        this.automation = automation;
    }

    void tap(int x, int y, long holdMs) throws AdbxError {
        long down = SystemClock.uptimeMillis();
        send(touch(down, down, MotionEvent.ACTION_DOWN, x, y));
        try {
            SystemClock.sleep(holdMs);
            send(touch(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x, y));
        } catch (AdbxError | RuntimeException e) {
            cancel(down, x, y);
            throw e;
        }
    }

    void swipe(int fromX, int fromY, int toX, int toY) throws AdbxError {
        long down = SystemClock.uptimeMillis();
        send(touch(down, down, MotionEvent.ACTION_DOWN, fromX, fromY));
        int x = fromX;
        int y = fromY;
        try {
            for (int i = 1; i <= SWIPE_STEPS; i++) {
                SystemClock.sleep(SWIPE_MS / SWIPE_STEPS);
                x = fromX + (toX - fromX) * i / SWIPE_STEPS;
                y = fromY + (toY - fromY) * i / SWIPE_STEPS;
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

    void key(int keyCode) throws AdbxError {
        long down = SystemClock.uptimeMillis();
        send(key(down, down, KeyEvent.ACTION_DOWN, keyCode));
        KeyEvent up = key(down, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, keyCode);
        try {
            send(up);
        } catch (AdbxError | RuntimeException e) {
            // The key may still be held down for the system: release it once more, then report.
            try {
                send(up);
            } catch (AdbxError | RuntimeException retry) {
                Log.w(Main.TAG, "key up retry failed: " + retry);
            }
            throw e;
        }
    }

    private void send(InputEvent event) throws AdbxError {
        boolean ok;
        try {
            ok = automation.injectInputEvent(event, true);
        } catch (SecurityException e) {
            // Rejected by the permission check, before anything was injected.
            throw new AdbxError("inject_denied", "input injection denied: " + e.getMessage()
                    + " (on Xiaomi enable \"USB debugging (Security settings)\")");
        }
        dispatched = true;
        if (!ok) {
            throw new AdbxError("inject_failed", "injectInputEvent returned false (the event may still have been delivered)");
        }
    }

    /** Best effort after a failure mid-gesture; the original failure is what gets reported. */
    private void cancel(long down, int x, int y) {
        try {
            MotionEvent event = touch(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_CANCEL, x, y);
            if (!automation.injectInputEvent(event, true)) {
                Log.w(Main.TAG, "touch cancel returned false");
            }
        } catch (RuntimeException e) {
            Log.w(Main.TAG, "touch cancel failed", e);
        }
    }

    private static MotionEvent touch(long downTime, long eventTime, int action, int x, int y) {
        MotionEvent.PointerProperties props = new MotionEvent.PointerProperties();
        props.id = 0;
        props.toolType = MotionEvent.TOOL_TYPE_FINGER;
        MotionEvent.PointerCoords coords = new MotionEvent.PointerCoords();
        coords.x = x;
        coords.y = y;
        coords.pressure = 1f;
        coords.size = 1f;
        return MotionEvent.obtain(downTime, eventTime, action, 1,
                new MotionEvent.PointerProperties[] {props}, new MotionEvent.PointerCoords[] {coords},
                0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0);
    }

    private static KeyEvent key(long downTime, long eventTime, int action, int keyCode) {
        return new KeyEvent(downTime, eventTime, action, keyCode, 0, 0, KeyCharacterMap.VIRTUAL_KEYBOARD,
                0, KeyEvent.FLAG_FROM_SYSTEM, InputDevice.SOURCE_KEYBOARD);
    }
}
