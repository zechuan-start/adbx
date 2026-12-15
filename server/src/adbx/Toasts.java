package adbx;

import android.app.UiAutomation;
import android.os.SystemClock;
import android.view.accessibility.AccessibilityEvent;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/**
 * Toasts seen since the last delivered response. Fed on the accessibility callback thread, which
 * must never block; read on the request thread, and removed only once the response carrying them
 * was written.
 */
final class Toasts implements UiAutomation.OnAccessibilityEventListener {
    private static final int MAX = 20;
    private static final String TOAST_CLASS = "android.widget.Toast";

    private static final class Toast {
        final long seq;
        final String text;
        final String pkg;
        final long at;

        Toast(long seq, String text, String pkg, long at) {
            this.seq = seq;
            this.text = text;
            this.pkg = pkg;
            this.at = at;
        }
    }

    /** What one response carried, to remove once it was delivered. */
    static final class Batch {
        private final long lastSeq;
        private final int dropped;

        private Batch(long lastSeq, int dropped) {
            this.lastSeq = lastSeq;
            this.dropped = dropped;
        }
    }

    private final ArrayDeque<Toast> queue = new ArrayDeque<>();
    private long nextSeq;
    private int dropped;

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event.getEventType() != AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED
                || !TOAST_CLASS.equals(Node.str(event.getClassName()))) {
            return;
        }
        List<String> parts = new ArrayList<>();
        for (CharSequence s : event.getText()) {
            if (s != null && s.length() > 0) {
                parts.add(s.toString());
            }
        }
        String text = String.join(" | ", parts);
        String pkg = Node.str(event.getPackageName());
        long now = SystemClock.uptimeMillis();
        synchronized (this) {
            if (queue.size() == MAX) {
                queue.removeFirst();
                dropped++;
            }
            queue.addLast(new Toast(nextSeq++, text, pkg, now));
        }
    }

    /** Puts the pending toasts into a response without removing them. */
    synchronized Batch putInto(JSONObject response) throws JSONException {
        long now = SystemClock.uptimeMillis();
        JSONArray array = new JSONArray();
        long lastSeq = -1;
        for (Toast t : queue) {
            JSONObject json = new JSONObject();
            json.put("text", t.text);
            json.put("pkg", t.pkg);
            json.put("ago_ms", now - t.at);
            array.put(json);
            lastSeq = t.seq;
        }
        response.put("toasts", array);
        response.put("toasts_dropped", dropped);
        return new Batch(lastSeq, dropped);
    }

    /**
     * Removes what a delivered response carried. Toasts that arrived after it stay. (Overflow
     * between building and writing a response would need 20 toasts within milliseconds.)
     */
    synchronized void delivered(Batch batch) {
        while (!queue.isEmpty() && queue.peekFirst().seq <= batch.lastSeq) {
            queue.removeFirst();
        }
        dropped -= batch.dropped;
    }
}
