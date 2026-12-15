package adbx;

import android.app.UiAutomation;
import android.graphics.Point;
import android.graphics.Rect;
import android.graphics.Region;
import android.graphics.RegionIterator;
import android.os.Bundle;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;
import android.view.KeyEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** Handles one request on the request thread. Everything here runs single-threaded. */
final class Commands {
    /** The pruned tree must stay the same this long to count as stable. */
    private static final long STABLE_MS = 500;
    private static final long BUDGET_MS = 5000;
    private static final long SAMPLE_MS = 200;
    /** Below this a swipe cannot move far enough to scroll reliably. */
    private static final int MIN_SWIPE_SPAN = 200;

    /**
     * A response, and what to record once the client has it: the delivered tree (the ref and diff
     * baseline) and the toasts it carried move on only after a successful write.
     */
    static final class Reply {
        final JSONObject json;
        final Runnable onDelivered;

        Reply(JSONObject json, Runnable onDelivered) {
            this.json = json;
            this.onDelivered = onDelivered;
        }
    }

    private static final class Stable {
        final Tree tree;
        final boolean stable;

        Stable(Tree tree, boolean stable) {
            this.tree = tree;
            this.stable = stable;
        }
    }

    /** A vertical line through a region: where a swipe can travel. */
    private static final class Column {
        int x;
        int top;
        int bottom;

        int height() {
            return bottom - top;
        }
    }

    final Refs refs = new Refs();
    private final UiAutomation automation;
    private final Screen screen;
    private final Toasts toasts;
    private final String sha256;
    private int idleSeconds;

    /** Per action: did any input event or ACTION_SET_TEXT possibly reach the app. */
    private Input input;
    private boolean textSet;

    Commands(UiAutomation automation, Screen screen, Toasts toasts, String sha256, int idleSeconds) {
        this.automation = automation;
        this.screen = screen;
        this.toasts = toasts;
        this.sha256 = sha256;
        this.idleSeconds = idleSeconds;
    }

    int idleSeconds() {
        return idleSeconds;
    }

    Reply handle(JSONObject req) throws JSONException {
        Object cmdValue = req.opt("cmd");
        if (!(cmdValue instanceof String)) {
            return new Reply(error("bad_request", "missing string field cmd", null), null);
        }
        String cmd = (String) cmdValue;
        boolean action = cmd.equals("tap") || cmd.equals("scroll") || cmd.equals("fill") || cmd.equals("key");
        input = new Input(automation);
        textSet = false;
        try {
            if (action) {
                // The node cache only follows accessibility events: check targets against
                // current windows and nodes, as a snapshot would.
                automation.clearCache();
            }
            switch (cmd) {
                case "hello":
                    return new Reply(hello(req), null);
                case "snapshot":
                    return snapshot();
                case "tap":
                    return tap(req);
                case "scroll":
                    return scroll(req);
                case "fill":
                    return fill(req);
                case "key":
                    return key(req);
                default:
                    return new Reply(error("unknown_cmd", "unknown cmd: " + cmd, null), null);
            }
        } catch (AdbxError e) {
            return new Reply(error(e.code, e.getMessage(), action ? dispatched() : null), null);
        } catch (RuntimeException | JSONException e) {
            Log.e(Main.TAG, "request failed: " + cmd, e);
            String message = e.getClass().getName() + ": " + e.getMessage();
            return new Reply(error("internal", message, action ? dispatched() : null), null);
        }
    }

    private boolean dispatched() {
        return input.dispatched || textSet;
    }

    static JSONObject error(String code, String message, Boolean dispatched) throws JSONException {
        JSONObject json = new JSONObject();
        json.put("ok", false);
        json.put("code", code);
        json.put("message", message);
        if (dispatched != null) {
            json.put("dispatched", dispatched.booleanValue());
        }
        return json;
    }

    private JSONObject hello(JSONObject req) throws AdbxError, JSONException {
        if (req.has("idle_exit")) {
            int idle = intField(req, "idle_exit");
            if (idle < 0) {
                throw new AdbxError("bad_request", "idle_exit must be >= 0");
            }
            idleSeconds = idle;
        }
        JSONObject json = new JSONObject();
        json.put("ok", true);
        json.put("sha256", sha256);
        json.put("pid", Process.myPid());
        json.put("prefix", refs.prefix);
        json.put("idle_exit", idleSeconds);
        return json;
    }

    private Reply snapshot() throws AdbxError, JSONException {
        Stable s = waitStable();
        refs.assign(s.tree);
        JSONObject json = ok(s.stable);
        json.put("windows", s.tree.toJson());
        return deliver(json, s.tree);
    }

    private Reply tap(JSONObject req) throws AdbxError, JSONException {
        boolean hasRef = req.has("ref");
        if (hasRef == (req.has("x") || req.has("y"))) {
            throw new AdbxError("bad_request", "tap needs either ref or x and y");
        }
        Object longValue = req.opt("long");
        if (longValue != null && !(longValue instanceof Boolean)) {
            throw new AdbxError("bad_request", "long must be a boolean");
        }
        boolean longPress = Boolean.TRUE.equals(longValue);
        Point point;
        if (hasRef) {
            point = tapPoint(confirm(stringField(req, "ref")));
        } else {
            point = new Point(intField(req, "x"), intField(req, "y"));
            Rect size = screen.size();
            if (!size.contains(point.x, point.y)) {
                throw new AdbxError("bad_request", "point " + point.x + "," + point.y + " is outside the "
                        + size.width() + "x" + size.height() + " screen");
            }
        }
        Tree base = refs.delivered();
        input.tap(point.x, point.y, longPress ? Input.LONG_PRESS_MS : Input.TAP_MS);
        return finish(base, null, null);
    }

    private Reply scroll(JSONObject req) throws AdbxError, JSONException {
        String dir = stringField(req, "dir");
        if (!dir.equals("up") && !dir.equals("down")) {
            throw new AdbxError("bad_request", "dir must be up or down");
        }
        Region region = req.has("ref") ? visibleRegion(confirm(stringField(req, "ref"))) : focusedRegion();
        Column col = tallestColumn(region);
        if (col.height() < MIN_SWIPE_SPAN) {
            throw new AdbxError("not_visible", "visible area is " + col.height() + "px tall, too short to swipe");
        }
        int top = col.top + col.height() / 4;
        int bottom = col.bottom - col.height() / 4;
        Tree base = refs.delivered();
        // "down" shows what is below: the finger moves up.
        if (dir.equals("down")) {
            input.swipe(col.x, bottom, top);
        } else {
            input.swipe(col.x, top, bottom);
        }
        return finish(base, null, null);
    }

    private Reply fill(JSONObject req) throws AdbxError, JSONException {
        String ref = stringField(req, "ref");
        Object text = req.opt("text");
        if (!(text instanceof String)) {
            throw new AdbxError("bad_request", "fill needs text (use \"\" to clear)");
        }
        Node node = confirm(ref);
        // ACTION_SET_TEXT needs no touch, so the field may be scrolled off or under the keyboard,
        // but it must belong to the page the agent is looking at.
        targetWindow(node, screen.windows(screen.size()));
        if (!node.info.isEditable() || !Screen.hasAction(node.info, AccessibilityAction.ACTION_SET_TEXT)) {
            throw new AdbxError("not_editable", "@" + ref + " is not editable");
        }
        Tree base = refs.delivered();
        Bundle args = new Bundle();
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, (String) text);
        textSet = true;
        if (!node.info.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
            throw new AdbxError("set_text_failed", "ACTION_SET_TEXT returned false");
        }
        return finish(base, node, (String) text);
    }

    private Reply key(JSONObject req) throws AdbxError, JSONException {
        String name = stringField(req, "key");
        int code;
        switch (name) {
            case "back":
                code = KeyEvent.KEYCODE_BACK;
                break;
            case "enter":
                code = KeyEvent.KEYCODE_ENTER;
                break;
            case "home":
                code = KeyEvent.KEYCODE_HOME;
                break;
            default:
                throw new AdbxError("bad_request", "key must be back, enter or home");
        }
        Tree base = refs.delivered();
        input.key(code);
        return finish(base, null, null);
    }

    /** After an action: wait for a stable tree, then answer with a diff or a full snapshot. */
    private Reply finish(Tree base, Node filled, String requested) throws AdbxError, JSONException {
        Stable s = waitStable();
        refs.assign(s.tree);
        JSONObject json = ok(s.stable);
        if (filled != null && !filled.password) {
            putFillResult(json, s.tree, filled, requested);
        }
        Diff diff = null;
        if (base == null) {
            json.put("view", "full");
        } else if (base.focusedId != s.tree.focusedId) {
            json.put("view", "page_changed");
        } else {
            diff = Diff.compute(base, s.tree);
            json.put("view", diff == null ? "full" : "diff");
        }
        if (diff != null) {
            json.put("changes", diff.toJson());
        } else {
            json.put("windows", s.tree.toJson());
        }
        return deliver(json, s.tree);
    }

    /**
     * Reads the field back from the stable tree, so the check sees what the agent will see. A
     * field that left the tree (off screen, page changed) cannot be checked.
     */
    private static void putFillResult(JSONObject json, Tree tree, Node filled, String requested)
            throws JSONException {
        Node now = tree.index().get(filled.info);
        if (now == null) {
            json.put("fill_unverified", true);
            return;
        }
        String actual = now.flags.contains("hint") ? "" : now.text;
        if (!actual.equals(requested)) {
            json.put("fill_actual", actual);
        }
    }

    private JSONObject ok(boolean stable) throws JSONException {
        JSONObject json = new JSONObject();
        json.put("ok", true);
        json.put("stable", stable);
        return json;
    }

    private Reply deliver(JSONObject json, Tree tree) throws JSONException {
        Toasts.Batch batch = toasts.putInto(json);
        return new Reply(json, () -> {
            refs.deliver(tree);
            toasts.delivered(batch);
        });
    }

    /**
     * Reads until the pruned tree has not changed for STABLE_MS, or the budget runs out. Only two
     * successful reads in a row can count as quiet: a failed read drops the comparison base. Out of
     * budget, the latest successful read is returned as unstable; with none at all, the last
     * read's error is thrown.
     */
    private Stable waitStable() throws AdbxError {
        long deadline = SystemClock.uptimeMillis() + BUDGET_MS;
        Tree base = null;
        Tree latest = null;
        long since = 0;
        AdbxError lastError = null;
        while (true) {
            long readStart = SystemClock.uptimeMillis();
            Tree cur = null;
            try {
                cur = read();
            } catch (AdbxError e) {
                lastError = e;
            }
            long now = SystemClock.uptimeMillis();
            if (cur == null) {
                base = null;
            } else {
                latest = cur;
                if (base != null && cur.sameAs(base)) {
                    if (now - since >= STABLE_MS) {
                        return new Stable(cur, true);
                    }
                } else {
                    base = cur;
                    since = now;
                }
            }
            if (now >= deadline) {
                if (latest != null) {
                    return new Stable(latest, false);
                }
                throw lastError;
            }
            SystemClock.sleep(Math.max(0, readStart + SAMPLE_MS - now));
        }
    }

    /**
     * The node cache is only invalidated by accessibility events, which may arrive late or not at
     * all, so every read starts from an empty cache. See README "界面稳定的判定" for the cost.
     */
    private Tree read() throws AdbxError {
        automation.clearCache();
        return screen.read();
    }

    /**
     * Re-checks a ref before acting on it, by the same rules that printed it: still on screen,
     * same content, enabled.
     */
    private Node confirm(String ref) throws AdbxError {
        Node node = refs.lookup(ref);
        AccessibilityNodeInfo info = node.info;
        if (!info.refresh()) {
            throw new AdbxError("stale_ref", "@" + ref + " is no longer on screen; run snapshot again");
        }
        Content c = Content.of(info);
        if (c.partial || !node.shows(c)) {
            throw new AdbxError("target_changed", "@" + ref + " content changed since last snapshot; run snapshot again");
        }
        // Same rule as the [disabled] flag: enabled means nothing on a plain text node.
        if (c.interactive && !info.isEnabled()) {
            throw new AdbxError("disabled", "@" + ref + " is disabled");
        }
        return node;
    }

    /**
     * The ref's window, which must still exist and be the focused window or one above it: the
     * windows the agent sees. A window that dropped behind a newly focused one counts as covered.
     */
    private static Win targetWindow(Node node, List<Win> all) throws AdbxError {
        int focused = Screen.focusedIndex(all);
        for (int i = 0; i < all.size(); i++) {
            Win w = all.get(i);
            if (w.id != node.windowId) {
                continue;
            }
            if (i > focused) {
                throw new AdbxError("covered", "@" + node.ref + " is behind the focused window; run snapshot again");
            }
            return w;
        }
        throw new AdbxError("stale_ref", "@" + node.ref + " window is gone; run snapshot again");
    }

    private Point tapPoint(Node node) throws AdbxError {
        Region region = visibleRegion(node);
        Rect bounds = new Rect();
        node.info.getBoundsInScreen(bounds);
        if (region.contains(bounds.centerX(), bounds.centerY())) {
            return new Point(bounds.centerX(), bounds.centerY());
        }
        Rect largest = largest(region);
        return new Point(largest.centerX(), largest.centerY());
    }

    /** Visible region of a confirmed node with current window positions; never empty. */
    private Region visibleRegion(Node node) throws AdbxError {
        Rect size = screen.size();
        List<Win> all = screen.windows(size);
        Win win = targetWindow(node, all);
        if (!node.info.isVisibleToUser()) {
            throw new AdbxError("not_visible", "@" + node.ref + " is not visible");
        }
        Rect bounds = new Rect();
        node.info.getBoundsInScreen(bounds);
        Region region = Screen.visible(bounds, win, all, size);
        if (region.isEmpty()) {
            if (Screen.inWindow(bounds, win, size).isEmpty()) {
                throw new AdbxError("not_visible", "@" + node.ref + " has no visible area");
            }
            throw new AdbxError("covered", "@" + node.ref + " is covered by another window");
        }
        return region;
    }

    /** Visible region of the focused window, for a scroll without a ref. */
    private Region focusedRegion() throws AdbxError {
        Rect size = screen.size();
        List<Win> all = screen.windows(size);
        Win w = all.get(Screen.focusedIndex(all));
        return Screen.visible(w.bounds, w, all, size);
    }

    private static Rect largest(Region region) {
        Rect best = new Rect();
        Rect r = new Rect();
        RegionIterator it = new RegionIterator(region);
        while (it.next(r)) {
            if ((long) r.width() * r.height() > (long) best.width() * best.height()) {
                best.set(r);
            }
        }
        return best;
    }

    /**
     * The longest unbroken vertical line through the region. A region is a stack of bands sorted
     * by top; a floating button splits a band, so no single rectangle may span the list, but a
     * line beside the button can. Candidates are the region's center x, then each piece's center.
     */
    private static Column tallestColumn(Region region) {
        List<Rect> pieces = new ArrayList<>();
        RegionIterator it = new RegionIterator(region);
        Rect r = new Rect();
        while (it.next(r)) {
            pieces.add(new Rect(r));
        }
        List<Integer> xs = new ArrayList<>();
        xs.add(region.getBounds().centerX());
        for (Rect p : pieces) {
            xs.add(p.centerX());
        }
        Column best = new Column();
        for (int x : xs) {
            int top = 0;
            int bottom = Integer.MIN_VALUE;
            for (Rect p : pieces) {
                if (x < p.left || x >= p.right) {
                    continue;
                }
                if (p.top != bottom) {
                    top = p.top;
                }
                bottom = p.bottom;
                if (bottom - top > best.height()) {
                    best.x = x;
                    best.top = top;
                    best.bottom = bottom;
                }
            }
        }
        return best;
    }

    private static String stringField(JSONObject req, String name) throws AdbxError {
        Object value = req.opt(name);
        if (!(value instanceof String) || ((String) value).isEmpty()) {
            throw new AdbxError("bad_request", "missing string field " + name);
        }
        return (String) value;
    }

    private static int intField(JSONObject req, String name) throws AdbxError {
        Object value = req.opt(name);
        if (!(value instanceof Integer)) {
            throw new AdbxError("bad_request", "missing integer field " + name);
        }
        return (Integer) value;
    }
}
