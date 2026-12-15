package adbx;

import android.app.UiAutomation;
import android.graphics.Point;
import android.graphics.Rect;
import android.graphics.Region;
import android.os.SystemClock;
import android.util.Log;
import android.view.Display;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction;
import android.view.accessibility.AccessibilityWindowInfo;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Reads windows and pruned trees from UiAutomation. */
final class Screen {
    private final UiAutomation automation;
    private final Display display;

    Screen(UiAutomation automation, Display display) {
        this.automation = automation;
        this.display = display;
    }

    @SuppressWarnings("deprecation")
    Rect size() {
        Point p = new Point();
        display.getRealSize(p);
        return new Rect(0, 0, p.x, p.y);
    }

    /**
     * Milliseconds per frame at the display's highest refresh rate. HyperOS idles at 60 Hz and
     * switches to 120 Hz once touched, so the rate read before a press is too low; at the highest
     * rate no frame goes without a new position, and an app batches extra events into one frame.
     */
    double frameMs() throws AdbxError {
        float best = 0;
        for (Display.Mode mode : display.getSupportedModes()) {
            best = Math.max(best, mode.getRefreshRate());
        }
        if (!(best > 0)) {
            throw new AdbxError("internal", "the display reports no refresh rate");
        }
        return 1000.0 / best;
    }

    /** All windows, top-most first. */
    List<Win> windows() {
        List<Win> wins = new ArrayList<>();
        for (AccessibilityWindowInfo info : automation.getWindows()) {
            wins.add(new Win(info));
        }
        // getWindows() is documented as top-first; sort anyway so the order never depends on it.
        Collections.sort(wins, (a, b) -> Integer.compare(b.info.getLayer(), a.info.getLayer()));
        return wins;
    }

    /** Union of the touchable regions of every window above {@code w}. */
    static Region above(List<Win> all, Win w) {
        Region region = new Region();
        for (Win o : all) {
            if (o == w) {
                break;
            }
            region.op(o.region, Region.Op.UNION);
        }
        return region;
    }

    static Win find(List<Win> all, int windowId) {
        for (Win w : all) {
            if (w.id == windowId) {
                return w;
            }
        }
        return null;
    }

    /**
     * One read of the focused window and the windows above it, without system layers unless
     * {@code systemLayers}. Throws no_focused_window or root_unavailable; the caller decides
     * whether to retry.
     */
    Tree read(boolean systemLayers) throws AdbxError {
        Rect screen = size();
        long start = SystemClock.uptimeMillis();
        List<Win> all = windows();
        long windowsMs = SystemClock.uptimeMillis() - start;
        int focusedIndex = focusedIndex(all);
        Win focused = all.get(focusedIndex);
        List<Win> printed = new ArrayList<>();
        for (int i = focusedIndex; i >= 0; i--) {
            Win w = all.get(i);
            if (systemLayers || !w.systemLayer) {
                printed.add(w);
            }
        }
        Content.Limit limit = new Content.Limit();
        for (Win w : printed) {
            if (w.isIme()) {
                continue;
            }
            AccessibilityNodeInfo root = w.info.getRoot();
            if (root == null) {
                if (w == focused) {
                    throw new AdbxError("root_unavailable", "root node of the focused window is unavailable");
                }
                w.partial = true;
                continue;
            }
            w.pkg = Node.str(root.getPackageName());
            new Walk(w, screen, above(all, w), limit).visit(root, null, 0, 0);
        }
        if (limit.hit) {
            Log.w(Main.TAG, "read stopped at " + Content.Limit.MAX_NODES + " nodes or depth "
                    + Content.Limit.MAX_DEPTH + "; the rest counts as unreadable");
        }
        return new Tree(focused.id, printed, limit.nodes(), windowsMs);
    }

    /**
     * Child {@code i} of {@code n}. Every tree read fetches children through here. The app sends
     * up to 50 descendants along with each child, depth first: the order this walk asks for them,
     * so most later calls are cache hits. Measured against the default (hybrid) order on HyperOS
     * API 36: native pages read 25 to 30% faster, a Chrome page about the same. Adding
     * FLAG_PREFETCH_UNINTERRUPTIBLE was as fast on native pages but 25% slower on the Chrome page
     * (it also fetches off-screen web content the walk skips).
     */
    static AccessibilityNodeInfo child(AccessibilityNodeInfo n, int i) {
        return n.getChild(i, AccessibilityNodeInfo.FLAG_PREFETCH_DESCENDANTS_DEPTH_FIRST);
    }

    /** Index of the focused window in a top-first list. The printed windows are 0..index. */
    static int focusedIndex(List<Win> all) throws AdbxError {
        for (int i = 0; i < all.size(); i++) {
            if (all.get(i).focused) {
                return i;
            }
        }
        throw new AdbxError("no_focused_window", "no window has input focus");
    }

    static boolean hasAction(AccessibilityNodeInfo n, AccessibilityAction action) {
        for (AccessibilityAction a : n.getActionList()) {
            if (a.getId() == action.getId()) {
                return true;
            }
        }
        return false;
    }

    /** Visible part of {@code bounds} in window {@code w}: screen, touchable region, minus windows above. */
    static Region visible(Rect bounds, Win w, List<Win> all, Rect screen) {
        Region region = inWindow(bounds, w, screen);
        region.op(above(all, w), Region.Op.DIFFERENCE);
        return region;
    }

    static Region inWindow(Rect bounds, Win w, Rect screen) {
        Region region = new Region(bounds);
        region.op(screen, Region.Op.INTERSECT);
        region.op(w.region, Region.Op.INTERSECT);
        return region;
    }

    /** Depth-first walk of one window that keeps interactive or text-bearing nodes. */
    private static final class Walk {
        private final Win win;
        private final Rect screen;
        private final Region above;
        private final Content.Limit limit;

        Walk(Win win, Rect screen, Region above, Content.Limit limit) {
            this.win = win;
            this.screen = screen;
            this.above = above;
            this.limit = limit;
        }

        /** {@code depth} is the printed depth (kept ancestors), {@code level} the real one. */
        void visit(AccessibilityNodeInfo n, Node parent, int depth, int level) {
            if (!n.isVisibleToUser()) {
                return;
            }
            Content c = Content.of(n, limit);
            if (c.partial) {
                win.partial = true;
            }
            Node kept = null;
            if (c.kept()) {
                kept = new Node(n, win.id, parent, depth, c, flags(n, c.interactive));
                win.nodes.add(kept);
                if (c.coversChildren) {
                    return;
                }
            }
            int count = n.getChildCount();
            for (int i = 0; i < count; i++) {
                if (!limit.take(level + 1)) {
                    win.partial = true;
                    return;
                }
                AccessibilityNodeInfo child = child(n, i);
                if (child == null) {
                    win.partial = true;
                    continue;
                }
                visit(child, kept != null ? kept : parent, kept != null ? depth + 1 : depth, level + 1);
            }
        }

        private List<String> flags(AccessibilityNodeInfo n, boolean interactive) {
            List<String> flags = new ArrayList<>();
            if (n.isCheckable() && n.isChecked()) {
                flags.add("checked");
            }
            if (n.isSelected()) {
                flags.add("selected");
            }
            if (n.isFocused()) {
                flags.add("focused");
            }
            if (interactive && !n.isEnabled()) {
                flags.add("disabled");
            }
            if (covered(n)) {
                flags.add("covered");
            }
            boolean hint = n.isShowingHintText();
            if (n.isPassword()) {
                flags.add("password");
                if (hint || Node.str(n.getText()).isEmpty()) {
                    flags.add("empty");
                }
            } else if (hint) {
                flags.add("hint");
            }
            if (n.isLongClickable()) {
                flags.add("long");
            }
            if (n.isScrollable()) {
                flags.add(scrollFlag(n));
            }
            return flags;
        }

        /** Visible on its own, but every visible pixel is under a higher window. */
        private boolean covered(AccessibilityNodeInfo n) {
            Rect bounds = new Rect();
            n.getBoundsInScreen(bounds);
            Region region = inWindow(bounds, win, screen);
            if (region.isEmpty()) {
                return false;
            }
            region.op(above, Region.Op.DIFFERENCE);
            return region.isEmpty();
        }
    }

    /** Only the explicit up/down actions give a direction; forward/backward may be horizontal. */
    private static String scrollFlag(AccessibilityNodeInfo n) {
        boolean up = hasAction(n, AccessibilityAction.ACTION_SCROLL_UP);
        boolean down = hasAction(n, AccessibilityAction.ACTION_SCROLL_DOWN);
        if (up && down) {
            return "scroll:up,down";
        }
        if (up) {
            return "scroll:up";
        }
        if (down) {
            return "scroll:down";
        }
        return "scroll";
    }
}
