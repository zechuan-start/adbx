package adbx;

import android.view.accessibility.AccessibilityNodeInfo;

import java.util.ArrayList;
import java.util.List;

/**
 * What one node shows. Snapshots and the pre-action check both read it through {@link #of}, so a
 * ref is confirmed by exactly the rules that produced it.
 */
final class Content {
    final String cls;
    /** Own text, or the merged text of the subtree. Empty for passwords. */
    final String text;
    final String desc;
    final String rid;
    final boolean interactive;
    final boolean password;
    /** The subtree was folded into this node (possibly into empty text): children are not printed. */
    final boolean coversChildren;
    /** A child could not be read while merging. */
    final boolean partial;

    private Content(AccessibilityNodeInfo n, String text, boolean coversChildren, boolean partial) {
        this.cls = shortClass(n);
        this.text = text;
        this.desc = Node.str(n.getContentDescription());
        this.rid = shortRid(n);
        this.interactive = isInteractive(n);
        this.password = n.isPassword();
        this.coversChildren = coversChildren;
        this.partial = partial;
    }

    static Content of(AccessibilityNodeInfo n) {
        String own = ownText(n);
        String desc = Node.str(n.getContentDescription());
        if (!mergeable(n, own, desc)) {
            return new Content(n, own, false, false);
        }
        Merge merge = new Merge();
        if (!merge.collect(n)) {
            return new Content(n, own, false, merge.partial);
        }
        String text = String.join(" | ", merge.parts);
        return new Content(n, text.isEmpty() ? own : text, true, merge.partial);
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
        boolean partial;

        boolean collect(AccessibilityNodeInfo node) {
            int count = node.getChildCount();
            for (int i = 0; i < count; i++) {
                AccessibilityNodeInfo child = node.getChild(i);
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
                if (!collect(child)) {
                    return false;
                }
            }
            return true;
        }
    }
}
