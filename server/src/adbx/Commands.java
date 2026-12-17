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

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Handles one request on the request thread. Everything here runs single-threaded. */
final class Commands {
    /** Below this a swipe cannot move far enough to scroll reliably. */
    private static final int MIN_SWIPE_SPAN = 200;
    /** wait polls at most this long; with the stable wait after it, it fits the client's 30 s. */
    private static final int WAIT_MAX_MS = 20_000;
    /**
     * scroll --until and --to-end stop after max_swipes swipes (default 10, at most 50) or out of
     * time, whichever comes first. Each swipe allowed past 10 adds 2 s to the 20 s budget; the
     * client's timeout grows by the same amount.
     */
    private static final int UNTIL_DEFAULT_SWIPES = 10;
    private static final int UNTIL_MAX_SWIPES = 50;
    private static final long UNTIL_MS_PER_SWIPE = 2_000;
    /** Longest press or gesture: hold plus move plus the stable wait stay inside the client's 30 s. */
    private static final int MAX_GESTURE_MS = 10_000;
    private static final long PINCH_MS = 500;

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

    /** A node to act on, and how the request named it (@ref or selector) for messages. */
    private static final class Target {
        final Node node;
        final String label;

        Target(Node node, String label) {
            this.node = node;
            this.label = label;
        }
    }

    /** A straight line through a region along which a swipe can travel. */
    private static final class Track {
        /** x of a vertical track, y of a horizontal one. */
        int cross;
        /** Top and bottom, or left and right. */
        int start;
        int end;

        int length() {
            return end - start;
        }
    }

    final Refs refs = new Refs();
    private final UiAutomation automation;
    private final Screen screen;
    private final Toasts toasts;
    private final String sha256;
    private int idleSeconds;
    private final Settle<Tree> settle = new Settle<>(new Settle.Source<Tree>() {
        @Override
        public Tree read() throws AdbxError {
            return Commands.this.read();
        }

        @Override
        public boolean same(Tree a, Tree b) {
            return a.sameAs(b);
        }
    }, new Settle.Clock() {
        @Override
        public long now() {
            return SystemClock.uptimeMillis();
        }

        @Override
        public void sleep(long ms) {
            SystemClock.sleep(ms);
        }
    });

    /** Per action: did any input event or ACTION_SET_TEXT possibly reach the app. */
    private Input input;
    private boolean textSet;
    private Timing timing;
    /** snapshot --all: this request's reads include system layers. */
    private boolean systemLayers;
    /**
     * The read this request matched selectors on: a second selector uses the same read, and so
     * can the first stable wait while nothing has been injected yet.
     */
    private Settle.Seed<Tree> selectorRead;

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
        input = new Input(automation, screen);
        textSet = false;
        selectorRead = null;
        systemLayers = false;
        timing = Timing.enabled() ? new Timing(cmd) : null;
        Reply reply = run(cmd, req);
        if (timing != null) {
            timing.log(reply.json, input);
        }
        return reply;
    }

    private Reply run(String cmd, JSONObject req) throws JSONException {
        boolean action = cmd.equals("tap") || cmd.equals("scroll") || cmd.equals("fill") || cmd.equals("key")
                || cmd.equals("swipe") || cmd.equals("pinch") || cmd.equals("hide_keyboard");
        try {
            if (!cmd.equals("hello")) {
                // hello is how the client finds out the version; everything else must match it.
                checkVersion(req);
            }
            switch (cmd) {
                case "hello":
                    return new Reply(hello(req), null);
                case "snapshot":
                    return snapshot(req);
                case "tap":
                    return tap(req);
                case "scroll":
                    return scroll(req);
                case "fill":
                    return fill(req);
                case "key":
                    return key(req);
                case "swipe":
                    return swipe(req);
                case "pinch":
                    return pinch(req);
                case "keyboard":
                    return keyboard();
                case "hide_keyboard":
                    return hideKeyboard();
                case "wait":
                    return waitFor(req);
                case "screenshot":
                    return screenshot(req);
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

    /**
     * A request from a client built with another dex could carry fields this server does not
     * know and would ignore, so it is refused before anything runs.
     */
    private void checkVersion(JSONObject req) throws AdbxError {
        Object value = req.opt("sha256");
        if (!sha256.equals(value)) {
            throw new AdbxError("version_mismatch", "adbx and the running server are different versions;"
                    + " run adbx open");
        }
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

    private Reply snapshot(JSONObject req) throws AdbxError, JSONException {
        systemLayers = boolField(req, "all");
        Settle.Result<Tree> s = settle.await(null);
        refs.assign(s.value);
        JSONObject json = ok(s.stable);
        json.put("windows", s.value.toJson());
        return deliver(json, s.value);
    }

    private Reply tap(JSONObject req) throws AdbxError, JSONException {
        long hold = req.has("hold_ms") ? rangeField(req, "hold_ms", 1, MAX_GESTURE_MS) : Input.TAP_MS;
        Point point = point(req, "tap");
        Tree base = refs.delivered();
        FocusedInput before = FocusedInput.read(windows());
        input.tap(point.x, point.y, hold);
        Settle.Result<Tree> s = settle.await(null);
        Reply reply = respond(base, s, null, null, null);
        FocusedInput after = FocusedInput.read(windows());
        if (after.broughtUpSince(before)) {
            after.putIfHidden(reply.json, s.value, screen.size());
        }
        return reply;
    }

    /**
     * One finger from one end to the other: a swipe, or with hold_ms a drag (press and hold, then
     * move). Both ends are resolved and checked before anything is injected.
     */
    private Reply swipe(JSONObject req) throws AdbxError, JSONException {
        Point from = point(objField(req, "from"), "from");
        Point to = point(objField(req, "to"), "to");
        long hold = rangeField(req, "hold_ms", 0, MAX_GESTURE_MS);
        long duration = rangeField(req, "duration_ms", 1, MAX_GESTURE_MS);
        Tree base = refs.delivered();
        input.swipe(from.x, from.y, to.x, to.y, hold, duration);
        return finish(base, null, null);
    }

    /** Where to touch: x and y on the screen, or the tap point of the element named by ref or sel. */
    private Point point(JSONObject spec, String what) throws AdbxError {
        if (namesTarget(spec) == (spec.has("x") || spec.has("y"))) {
            throw new AdbxError("bad_request", what + " needs ref, sel, or x and y");
        }
        if (namesTarget(spec)) {
            return tapPoint(target(spec));
        }
        Point point = new Point(intField(spec, "x"), intField(spec, "y"));
        Rect size = screen.size();
        if (!size.contains(point.x, point.y)) {
            throw new AdbxError("bad_request", "point " + point.x + "," + point.y + " is outside the "
                    + size.width() + "x" + size.height() + " screen");
        }
        return point;
    }

    /**
     * Two fingers around the center of the target's visible area (or the focused window's):
     * "out" spreads them from a tenth to two fifths of the shorter side (zoom in), "in" the reverse.
     */
    private Reply pinch(JSONObject req) throws AdbxError, JSONException {
        String dir = stringField(req, "dir");
        if (!dir.equals("in") && !dir.equals("out")) {
            throw new AdbxError("bad_request", "dir must be in or out");
        }
        Rect area = largest(scrollRegion(namesTarget(req) ? target(req) : null));
        int span = Math.min(area.width(), area.height());
        if (span < MIN_SWIPE_SPAN) {
            throw new AdbxError("not_visible", "visible area is " + area.width() + "x" + area.height()
                    + "px, too small to pinch");
        }
        int near = span / 10;
        int far = span * 2 / 5;
        boolean out = dir.equals("out");
        Tree base = refs.delivered();
        input.pinch(area.centerX(), area.centerY(), out ? near : far, out ? far : near, PINCH_MS);
        return finish(base, null, null);
    }

    private Reply scroll(JSONObject req) throws AdbxError, JSONException {
        String dir = stringField(req, "dir");
        if (!dir.equals("up") && !dir.equals("down") && !dir.equals("left") && !dir.equals("right")) {
            throw new AdbxError("bad_request", "dir must be up, down, left or right");
        }
        Selector until = req.has("until") ? Selector.from(req, "until") : null;
        boolean toEnd = boolField(req, "to_end");
        if (until != null && toEnd) {
            throw new AdbxError("bad_request", "give until or to_end, not both");
        }
        if (req.has("max_swipes") && until == null && !toEnd) {
            throw new AdbxError("bad_request", "max_swipes needs until or to_end");
        }
        int maxSwipes = req.has("max_swipes")
                ? rangeField(req, "max_swipes", 1, UNTIL_MAX_SWIPES) : UNTIL_DEFAULT_SWIPES;
        Target container = namesTarget(req) ? target(req) : null;
        Tree base = refs.delivered();
        if (until == null && !toEnd) {
            swipe(scrollRegion(container), dir);
            return finish(base, null, null);
        }
        // Nothing injected yet: the read that found the container can start the first wait.
        return scrollUntil(base, container, dir, until, maxSwipes, selectorRead);
    }

    /**
     * Swipes until the selector matches, the content stops moving, the page changes, or the swipe
     * or time limit is hit. Without a selector (to_end) the content stopping is the goal. Every
     * check is made on a stable tree: right after a swipe the list may still bounce (MIUI
     * overscroll), and a moving list never reads the same twice.
     */
    private Reply scrollUntil(Tree base, Target container, String dir, Selector until, int maxSwipes,
            Settle.Seed<Tree> seed) throws AdbxError, JSONException {
        long budget = Math.max(maxSwipes, UNTIL_DEFAULT_SWIPES) * UNTIL_MS_PER_SWIPE;
        long deadline = SystemClock.uptimeMillis() + budget;
        Settle.Result<Tree> cur = settle.await(seed);
        for (int swipes = 0; ; swipes++) {
            if (until != null && !until.find(cur.value).isEmpty()) {
                return respond(base, cur, null, null, until);
            }
            if (swipes == maxSwipes || SystemClock.uptimeMillis() >= deadline) {
                // A partly read screen cannot show that the content stopped moving.
                String partial = cur.value.partial() ? " (part of the screen could not be read, so the end"
                        + " of the content could not be detected)" : "";
                String more = "; not at the end yet: run the command again, or allow more swipes with --max";
                if (until == null) {
                    throw new AdbxError("scroll_limit", "the screen still changed after " + count(swipes, "swipe")
                            + partial + more);
                }
                throw new AdbxError("not_found", until + " not found after " + count(swipes, "swipe")
                        + partial + more);
            }
            Region region;
            if (container != null) {
                // Re-check and re-measure after every wait: a collapsing toolbar can move the list.
                region = visibleRegion(check(container));
            } else {
                region = focusedRegion(cur.value.focusedId);
            }
            swipe(region, dir);
            Settle.Result<Tree> after = settle.await(null);
            if (after.value.focusedId != cur.value.focusedId) {
                // Never keep swiping on a page the agent has not seen (a dialog, another app).
                throw new AdbxError("page_changed", "the focused window changed after "
                        + count(swipes + 1, "swipe") + " while looking for " + until + "; run snapshot");
            }
            if (unmoved(cur, after)) {
                if (until == null) {
                    return respond(base, after, null, null, null);
                }
                throw new AdbxError("not_found", until + " not found: the screen did not change after "
                        + count(swipes + 1, "swipe") + " (the end of the content, or a view whose scrolling"
                        + " does not show in the accessibility tree)");
            }
            cur = after;
        }
    }

    /**
     * Nothing moved: the same nodes in the same places, on two stable and complete reads. An
     * unstable read cannot show it, nor can two partial reads that miss the same nodes.
     */
    private static boolean unmoved(Settle.Result<Tree> before, Settle.Result<Tree> after) {
        return before.stable && after.stable && !before.value.partial() && !after.value.partial()
                && after.value.sameAs(before.value) && after.value.samePlaces(before.value);
    }

    private Region scrollRegion(Target container) throws AdbxError {
        return container != null ? visibleRegion(container) : focusedRegion();
    }

    /**
     * One swipe along the longest line of the region. Vertically it covers the middle half, so
     * consecutive views of a list overlap. Horizontal content is mostly paged (banners, tabs, the
     * launcher), and without a fling a pager turns only past about 60% of a page (ViewPager; a 50%
     * drag left the MIUI launcher in place), so it covers the middle two thirds. "down" and
     * "right" show what comes next: the finger moves toward the start.
     */
    private void swipe(Region region, String dir) throws AdbxError {
        boolean vertical = dir.equals("up") || dir.equals("down");
        Track t = vertical ? tallestColumn(region) : widestRow(region);
        if (t.length() < MIN_SWIPE_SPAN) {
            throw new AdbxError("not_visible", "visible area is " + t.length() + "px "
                    + (vertical ? "tall" : "wide") + ", too short to swipe");
        }
        int margin = vertical ? t.length() / 4 : t.length() / 6;
        int near = t.start + margin;
        int far = t.end - margin;
        boolean next = dir.equals("down") || dir.equals("right");
        int from = next ? far : near;
        int to = next ? near : far;
        if (vertical) {
            input.swipe(t.cross, from, t.cross, to, 0, Input.SCROLL_MS);
        } else {
            input.swipe(from, t.cross, to, t.cross, 0, Input.SCROLL_MS);
        }
    }

    private Reply fill(JSONObject req) throws AdbxError, JSONException {
        if (!namesTarget(req)) {
            throw new AdbxError("bad_request", "fill needs ref or sel");
        }
        Object text = req.opt("text");
        if (!(text instanceof String)) {
            throw new AdbxError("bad_request", "fill needs text (use \"\" to clear)");
        }
        Target t = target(req);
        Node node = t.node;
        // ACTION_SET_TEXT needs no touch, so the field may be scrolled off or under the keyboard,
        // but it must belong to the page the agent is looking at.
        targetWindow(t, windows());
        if (!node.info.isEditable() || !Screen.hasAction(node.info, AccessibilityAction.ACTION_SET_TEXT)) {
            throw new AdbxError("not_editable", t.label + " is not editable");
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

    private Reply keyboard() throws AdbxError, JSONException {
        JSONObject json = new JSONObject();
        json.put("ok", true);
        json.put("keyboard", imeShown() ? "shown" : "hidden");
        return new Reply(json, null);
    }

    /**
     * Presses back only while a keyboard window is up: without one, back would leave the page.
     * The keyboard must then be gone from the stable screen.
     */
    private Reply hideKeyboard() throws AdbxError, JSONException {
        Tree base = refs.delivered();
        if (imeShown()) {
            input.key(KeyEvent.KEYCODE_BACK);
        }
        Settle.Result<Tree> s = settle.await(null);
        for (Win w : s.value.windows) {
            if (w.isIme()) {
                throw new AdbxError("keyboard_shown", "the keyboard is still shown"
                        + (input.dispatched ? " after back" : "") + "; run snapshot");
            }
        }
        return respond(base, s, null, null, null);
    }

    /** A keyboard window among the windows a snapshot prints: the focused one and those above. */
    private boolean imeShown() throws AdbxError {
        List<Win> all = windows();
        int focused = Screen.focusedIndex(all);
        for (int i = 0; i <= focused; i++) {
            if (all.get(i).isIme()) {
                return true;
            }
        }
        return false;
    }

    /**
     * The screen as an image. With refs it is a snapshot as well: the stable tree gets refs, is
     * delivered, and each ref is drawn on its element, so image and text name the same things.
     */
    private Reply screenshot(JSONObject req) throws AdbxError, JSONException {
        String format = stringField(req, "format");
        if (!format.equals("png") && !format.equals("jpeg")) {
            throw new AdbxError("bad_request", "format must be png or jpeg");
        }
        if (!boolField(req, "refs")) {
            JSONObject json = new JSONObject();
            json.put("ok", true);
            Shots.put(json, Shots.take(automation), format);
            return new Reply(json, null);
        }
        Settle.Result<Tree> s = settle.await(null);
        refs.assign(s.value);
        JSONObject json = ok(s.stable);
        json.put("windows", s.value.toJson());
        Shots.put(json, Shots.withRefs(Shots.take(automation), s.value), format);
        return deliver(json, s.value);
    }

    /**
     * Polls until the selector matches (or, with gone, until it matches nothing or the element a
     * ref names is no longer on screen), then waits for a stable tree on which the condition must
     * still hold. Injects nothing.
     */
    private Reply waitFor(JSONObject req) throws AdbxError, JSONException {
        boolean gone = boolField(req, "gone");
        Lookup want = waited(req, gone);
        int timeout = rangeField(req, "timeout_ms", 1, WAIT_MAX_MS);
        Tree base = refs.delivered();
        long deadline = SystemClock.uptimeMillis() + timeout;
        String last;
        while (true) {
            long readStart = SystemClock.uptimeMillis();
            try {
                Tree cur = read();
                last = unmet(want, gone, cur);
                if (last == null) {
                    // The condition must still hold once the screen settles; the read that met it
                    // is the first sample of that wait.
                    Settle.Result<Tree> s = settle.await(new Settle.Seed<>(cur, readStart, SystemClock.uptimeMillis()));
                    last = unmet(want, gone, s.value);
                    if (last == null) {
                        return respond(base, s, null, null, gone ? null : want);
                    }
                }
            } catch (AdbxError e) {
                // Unknown, not met: keep polling, and say so if time runs out.
                last = e.code + ": " + e.getMessage();
            }
            long now = SystemClock.uptimeMillis();
            if (now >= deadline) {
                throw new AdbxError("wait_timeout", want + " after " + timeout + " ms: " + last);
            }
            // The last read starts no later than the deadline.
            SystemClock.sleep(Math.max(0, Math.min(readStart + Settle.SAMPLE_MS, deadline) - now));
        }
    }

    /**
     * What a wait looks for: the nodes a selector matches, or, only with gone, the element a ref
     * names. The element is found by identity, as the diff does: it is gone when the diff would
     * list it as removed, not when its text changes.
     */
    private Lookup waited(JSONObject req, boolean gone) throws AdbxError {
        if (!req.has("ref")) {
            return Selector.from(req, "sel");
        }
        if (req.has("sel")) {
            throw new AdbxError("bad_request", "give ref or sel, not both");
        }
        if (!gone) {
            throw new AdbxError("bad_request", "ref needs gone: an element from the last output"
                    + " is on screen already");
        }
        String ref = stringField(req, "ref");
        Node node = refs.lookup(ref);
        Win win = Screen.find(refs.delivered().windows, node.windowId);
        if (win.systemLayer) {
            // wait never reads system layers: the element would count as gone at once.
            throw new AdbxError("bad_request", "@" + ref + " is in a system layer, which wait does not read");
        }
        return new Lookup() {
            @Override
            public List<Node> find(Tree tree) {
                Node now = tree.index().get(node.info);
                return now == null ? Collections.<Node>emptyList() : Collections.singletonList(now);
            }

            @Override
            public String toString() {
                return "@" + ref;
            }
        };
    }

    /** Why the wait condition fails on this tree, or null when it holds. */
    private static String unmet(Lookup want, boolean gone, Tree tree) {
        boolean found = !want.find(tree).isEmpty();
        if (!gone) {
            return found ? null : "not on screen";
        }
        if (found) {
            return "still on screen";
        }
        // In a partial read a missing node may just be unreadable.
        return tree.partial() ? "screen only partly readable" : null;
    }

    /** After an action: wait for a stable tree, then answer with a diff or a full snapshot. */
    private Reply finish(Tree base, Node filled, String requested) throws AdbxError, JSONException {
        return respond(base, settle.await(null), filled, requested, null);
    }

    /**
     * Answers with a diff against {@code base} or a full snapshot of the stable tree, plus the
     * nodes {@code matched} finds in it (with their refs).
     */
    private Reply respond(Tree base, Settle.Result<Tree> s, Node filled, String requested, Lookup matched)
            throws JSONException {
        Tree tree = s.value;
        refs.assign(tree);
        JSONObject json = ok(s.stable);
        if (filled != null && !filled.password) {
            putFillResult(json, tree, filled, requested);
        }
        if (matched != null) {
            JSONArray nodes = new JSONArray();
            for (Node n : matched.find(tree)) {
                nodes.put(n.toJson());
            }
            json.put("matches", nodes);
        }
        Diff diff = null;
        if (base == null) {
            json.put("view", "full");
        } else if (base.focusedId != tree.focusedId) {
            json.put("view", "page_changed");
        } else {
            diff = Diff.compute(base, tree);
            json.put("view", diff == null ? "full" : "diff");
        }
        if (diff != null) {
            json.put("changes", diff.toJson());
        } else {
            json.put("windows", tree.toJson());
        }
        return deliver(json, tree);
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
     * The node cache is only invalidated by accessibility events, which may arrive late or not at
     * all, so every read starts from an empty cache. See docs/design.md "界面稳定的判定" for the cost.
     */
    private Tree read() throws AdbxError {
        clearCache();
        long start = SystemClock.uptimeMillis();
        Tree tree = null;
        try {
            tree = screen.read(systemLayers);
            return tree;
        } finally {
            if (timing != null) {
                timing.read(SystemClock.uptimeMillis() - start, tree);
            }
        }
    }

    /**
     * Empties the node and window cache. It returns false only when this connection has no cache
     * at all, and then every query already goes to the app, so there is nothing stale to drop.
     */
    private void clearCache() {
        automation.clearCache();
    }

    /** The current windows, top-most first; the window list is cached like nodes. */
    private List<Win> windows() {
        clearCache();
        return screen.windows();
    }

    private static boolean namesTarget(JSONObject req) {
        return req.has("ref") || req.has("sel");
    }

    /** The confirmed node a request names by ref or by selector. */
    private Target target(JSONObject req) throws AdbxError {
        if (req.has("ref") && req.has("sel")) {
            throw new AdbxError("bad_request", "give ref or sel, not both");
        }
        if (req.has("sel")) {
            return find(Selector.from(req, "sel"));
        }
        String ref = stringField(req, "ref");
        return check(new Target(refs.lookup(ref), "@" + ref));
    }

    /**
     * A selector is matched on a fresh read, not the delivered tree, so no snapshot is needed
     * first. Only a single match is acted on; there is no guessing among several.
     */
    private Target find(Selector sel) throws AdbxError {
        if (selectorRead == null) {
            long start = SystemClock.uptimeMillis();
            Tree read = read();
            selectorRead = new Settle.Seed<>(read, start, SystemClock.uptimeMillis());
        }
        Tree tree = selectorRead.value;
        List<Node> found = sel.find(tree);
        // Part of a partial tree could not be read: a match there is unknown.
        String partial = tree.partial() ? " (part of the screen could not be read)" : "";
        if (found.isEmpty()) {
            throw new AdbxError("not_found", sel + " matches nothing on screen" + partial);
        }
        if (found.size() > 1) {
            throw new AdbxError("ambiguous", sel + " matches " + found.size()
                    + " elements; use a more specific selector, or an @ref from snapshot");
        }
        if (tree.partial()) {
            throw new AdbxError("ambiguous", sel + " matches 1 element, but part of the screen could not"
                    + " be read and may hold another; use an @ref from snapshot");
        }
        return check(new Target(found.get(0), sel.toString()));
    }

    /**
     * Re-checks a target before acting on it, by the same rules that printed it: still on screen,
     * same content, enabled.
     */
    private Target check(Target t) throws AdbxError {
        // refresh() bypasses the cache only for this node; merged children come from the cache,
        // which the read that found the target has just filled.
        clearCache();
        AccessibilityNodeInfo info = t.node.info;
        if (!info.refresh()) {
            throw new AdbxError("stale_ref", t.label + " is no longer on screen; run snapshot again");
        }
        Content c = Content.of(info, new Content.Limit());
        if (c.partial || !t.node.shows(c)) {
            throw new AdbxError("target_changed", t.label + " content changed since it was read; run snapshot again");
        }
        // Same rule as the [disabled] flag: enabled means nothing on a plain text node.
        if (c.interactive && !info.isEnabled()) {
            throw new AdbxError("disabled", t.label + " is disabled");
        }
        return t;
    }

    /**
     * The target's window, which must still exist and be the focused window or one above it: the
     * windows the agent sees. A window that dropped behind a newly focused one counts as covered.
     */
    private static Win targetWindow(Target t, List<Win> all) throws AdbxError {
        int focused = Screen.focusedIndex(all);
        for (int i = 0; i < all.size(); i++) {
            Win w = all.get(i);
            if (w.id != t.node.windowId) {
                continue;
            }
            if (i > focused) {
                throw new AdbxError("covered", t.label + " is behind the focused window; run snapshot again");
            }
            return w;
        }
        throw new AdbxError("stale_ref", t.label + " window is gone; run snapshot again");
    }

    private Point tapPoint(Target t) throws AdbxError {
        Region region = visibleRegion(t);
        Rect bounds = new Rect();
        t.node.info.getBoundsInScreen(bounds);
        if (region.contains(bounds.centerX(), bounds.centerY())) {
            return new Point(bounds.centerX(), bounds.centerY());
        }
        Rect largest = largest(region);
        return new Point(largest.centerX(), largest.centerY());
    }

    /** Visible region of a confirmed target with current window positions; never empty. */
    private Region visibleRegion(Target t) throws AdbxError {
        Rect size = screen.size();
        List<Win> all = windows();
        Win win = targetWindow(t, all);
        AccessibilityNodeInfo info = t.node.info;
        if (!info.isVisibleToUser()) {
            throw new AdbxError("not_visible", t.label + " is not visible");
        }
        Rect bounds = new Rect();
        info.getBoundsInScreen(bounds);
        Region region = Screen.visible(bounds, win, all, size);
        if (region.isEmpty()) {
            if (Screen.inWindow(bounds, win, size).isEmpty()) {
                throw new AdbxError("not_visible", t.label + " has no visible area");
            }
            throw new AdbxError("covered", t.label + " is covered by another window");
        }
        return region;
    }

    /** Visible region of the focused window, for a scroll without a target. */
    private Region focusedRegion() throws AdbxError {
        return focusedRegion(null);
    }

    /** As {@link #focusedRegion()}; with {@code expectId}, the focused window must still be it. */
    private Region focusedRegion(Integer expectId) throws AdbxError {
        Rect size = screen.size();
        List<Win> all = windows();
        Win w = all.get(Screen.focusedIndex(all));
        if (expectId != null && w.id != expectId) {
            throw new AdbxError("page_changed", "the focused window changed before the next swipe; run snapshot");
        }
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
    private static Track tallestColumn(Region region) {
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
        Track best = new Track();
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
                if (bottom - top > best.length()) {
                    best.cross = x;
                    best.start = top;
                    best.end = bottom;
                }
            }
        }
        return best;
    }

    /**
     * The widest piece of the region. Pieces in one band never touch (the region merges them), so
     * a horizontal line stays inside one piece.
     */
    private static Track widestRow(Region region) {
        Track best = new Track();
        RegionIterator it = new RegionIterator(region);
        Rect r = new Rect();
        while (it.next(r)) {
            if (r.width() > best.length()) {
                best.cross = r.centerY();
                best.start = r.left;
                best.end = r.right;
            }
        }
        return best;
    }

    private static String count(int n, String noun) {
        return n + " " + noun + (n == 1 ? "" : "s");
    }

    private static String stringField(JSONObject req, String name) throws AdbxError {
        Object value = req.opt(name);
        if (!(value instanceof String) || ((String) value).isEmpty()) {
            throw new AdbxError("bad_request", "missing string field " + name);
        }
        return (String) value;
    }

    private static boolean boolField(JSONObject req, String name) throws AdbxError {
        Object value = req.opt(name);
        if (value == null) {
            return false;
        }
        if (!(value instanceof Boolean)) {
            throw new AdbxError("bad_request", name + " must be a boolean");
        }
        return (Boolean) value;
    }

    private static int rangeField(JSONObject req, String name, int min, int max) throws AdbxError {
        int value = intField(req, name);
        if (value < min || value > max) {
            throw new AdbxError("bad_request", name + " must be " + min + " to " + max);
        }
        return value;
    }

    private static JSONObject objField(JSONObject req, String name) throws AdbxError {
        Object value = req.opt(name);
        if (!(value instanceof JSONObject)) {
            throw new AdbxError("bad_request", "missing object field " + name);
        }
        return (JSONObject) value;
    }

    private static int intField(JSONObject req, String name) throws AdbxError {
        Object value = req.opt(name);
        if (!(value instanceof Integer)) {
            throw new AdbxError("bad_request", "missing integer field " + name);
        }
        return (Integer) value;
    }
}
