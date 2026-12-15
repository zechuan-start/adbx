package adbx;

import android.os.SystemClock;
import android.util.Log;

import org.json.JSONObject;

/**
 * Where one request's time went, one logcat line per request. Off unless enabled with
 * {@code adb shell setprop log.tag.adbx DEBUG}. Never logs screen text or input.
 */
final class Timing {
    private final String cmd;
    private final long start = SystemClock.uptimeMillis();
    private final StringBuilder reads = new StringBuilder();
    private long windowsMs;
    private int nodes;

    Timing(String cmd) {
        this.cmd = cmd;
    }

    static boolean enabled() {
        return Log.isLoggable(Main.TAG, Log.DEBUG);
    }

    /** One tree read and how long it took; {@code tree} is null when the read failed. */
    void read(long ms, Tree tree) {
        reads.append(reads.length() == 0 ? "" : ",").append(ms);
        if (tree == null) {
            reads.append('x');
            return;
        }
        windowsMs += tree.windowsMs;
        nodes = tree.visited;
    }

    void log(JSONObject reply, Input input) {
        String result = reply.optBoolean("ok") ? "ok" : reply.optString("code");
        Log.d(Main.TAG, "timing " + cmd + " " + result + " total=" + (SystemClock.uptimeMillis() - start)
                + "ms reads=[" + reads + "] windows=" + windowsMs + "ms visited=" + nodes
                + " inject=" + input.injectMs + "ms/" + input.events);
    }
}
