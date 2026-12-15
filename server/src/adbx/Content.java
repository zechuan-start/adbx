package adbx;

import android.view.accessibility.AccessibilityNodeInfo;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * What one node shows. Snapshots and the pre-action check both read it through {@link #of}, so a
 * ref is confirmed by exactly the rules that produced it.
 */
final class Content {
    private static final List<String> NO_PARTS = Collections.emptyList();

    final String cls;
    /** Own text, or the merged text of the subtree. Empty for passwords. */
    final String text;
    /** The texts that were joined into {@link #text}, in order; empty when nothing was merged. */
    final List<String> parts;
    final String desc;
    final String rid;
    final boolean interactive;
    final boolean password;
    /** The subtree was folded into this node (possibly into empty text): children are not printed. */
    final boolean coversChildren;
    /** A child could not be read while merging. */
    final boolean partial;

    private Content(AccessibilityNodeInfo n, String text, List<String> parts, boolean coversChildren,
            boolean partial) {
        this.cls = shortClass(n);
        this.text = text;
        this.parts = parts;
        this.desc = Node.str(n.getContentDescription());
        this.rid = shortRid(n);
        this.interactive = isInteractive(n);
        this.password = n.isPassword();
        this.coversChildren = coversChildren;
        this.partial = partial;
    }

    /**
     * Bounds one read, so a huge or cyclic tree cannot exhaust the server: past either limit the
     * rest is not fetched and counts as unreadable ({@code partial}), as a null child does.
     */
    static final class Limit {
        /** Far deeper than real view hierarchies; a cycle reaches it quickly. */
        static final int MAX_DEPTH = 256;
        static final int MAX_NODES = 10_000;
        private int nodes;
        boolean hit;

        /** Counts one more node to fetch at {@code depth}; false once a limit is passed. */
        boolean take(int depth) {
            if (depth > MAX_DEPTH || ++nodes > MAX_NODES) {
                hit = true;
                return false;
            }
            return true;
        }

        int nodes() {
            return nodes;
        }
    }

    static Content of(AccessibilityNodeInfo n, Limit limit) {
        String own = ownText(n);
        String desc = Node.str(n.getContentDescription());
        if (!mergeable(n, own, desc)) {
            return new Content(n, own, NO_PARTS, false, false);
        }
        Merge merge = new Merge(limit);
        if (!merge.collect(n, 1)) {
            return new Content(n, own, NO_PARTS, false, merge.partial);
        }
        if (merge.parts.isEmpty()) {
            return new Content(n, own, NO_PARTS, true, merge.partial);
        }
        List<String> parts = Collections.unmodifiableList(merge.parts);
        return new Content(n, String.join(" | ", parts), parts, true, merge.partial);
    }

    /** Kept in the snapshot: interactive, or shows text or a description. */
    boolean kept() {
        return interactive || !text.isEmpty() || !desc.isEmpty();
    }

    private static boolean isInteractive(AccessibilityNodeInfo n) {
        return n.isClickable() || n.isLongClickable() || n.isEditable() || n.isCheckable()
                || n.isScrollable();
    }

    /** Clickable with no text of its own: its descendants' text may be merged into it. */
    private static boolean mergeable(AccessibilityNodeInfo n, String text, String desc) {
        return (n.isClickable() || n.isLongClickable()) && !n.isEditable() && !n.isScrollable()
                && text.isEmpty() && desc.isEmpty();
    }

    /** Text as shown to the agent: never the content of a password field. */
    static String ownText(AccessibilityNodeInfo n) {
        return n.isPassword() ? "" : Node.str(n.getText());
    }

    private static String shortClass(AccessibilityNodeInfo n) {
        String name = Node.str(n.getClassName());
        int dot = name.lastIndexOf('.');
        return dot >= 0 ? name.substring(dot + 1) : name;
    }

    private static String shortRid(AccessibilityNodeInfo n) {
        String id = Node.str(n.getViewIdResourceName());
        int slash = id.indexOf(":id/");
        return slash >= 0 ? id.substring(slash + 4) : id;
    }

    /** Collects visible descendants' text; stops at the first interactive descendant. */
    private static final class Merge {
        final List<String> parts = new ArrayList<>();
        final Limit limit;
        boolean partial;

        Merge(Limit limit) {
            this.limit = limit;
        }

        boolean collect(AccessibilityNodeInfo node, int depth) {
            int count = node.getChildCount();
            for (int i = 0; i < count; i++) {
                if (!limit.take(depth)) {
                    partial = true;
                    return true;
                }
                AccessibilityNodeInfo child = Screen.child(node, i);
                if (child == null) {
                    partial = true;
                    continue;
                }
                if (!child.isVisibleToUser()) {
                    continue;
                }
                if (isInteractive(child)) {
                    return false;
                }
                String text = ownText(child);
                String desc = Node.str(child.getContentDescription());
                if (!text.isEmpty()) {
                    parts.add(text);
                } else if (!desc.isEmpty()) {
                    parts.add(desc);
                }
                if (!collect(child, depth + 1)) {
                    return false;
                }
            }
            return true;
        }
    }
}
