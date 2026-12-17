package adbx;

import android.graphics.Rect;
import android.graphics.Region;
import android.view.accessibility.AccessibilityNodeInfo;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.Collections;
import java.util.List;

/**
 * The editable field with input focus in the focused window, and the keyboard over that window.
 * A tap on an input field must leave the field in full view above the keyboard; a page that does
 * not scroll it up is easy to miss in a test, so tap reports it (see docs/design.md "键盘").
 */
final class FocusedInput {
    final Win window;
    /** Union of the keyboard windows over the focused window; empty when no keyboard is up. */
    final Region keyboard;
    /** Null when no editable node has input focus. */
    final AccessibilityNodeInfo field;

    private FocusedInput(Win window, Region keyboard, AccessibilityNodeInfo field) {
        this.window = window;
        this.keyboard = keyboard;
        this.field = field;
    }

    /** Reads it from fresh windows, top-most first (the caller clears the cache). */
    static FocusedInput read(List<Win> all) throws AdbxError {
        int focused = Screen.focusedIndex(all);
        Region keyboard = new Region();
        for (int i = 0; i <= focused; i++) {
            Win w = all.get(i);
            if (w.isIme()) {
                keyboard.op(w.region, Region.Op.UNION);
            }
        }
        Win win = all.get(focused);
        AccessibilityNodeInfo root = win.info.getRoot();
        if (root == null) {
            throw new AdbxError("root_unavailable", "root node of the focused window is unavailable");
        }
        AccessibilityNodeInfo focus = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        return new FocusedInput(win, keyboard, focus != null && focus.isEditable() ? focus : null);
    }

    /**
     * The tap brought up the keyboard or moved input focus to a field: what tapping an input field
     * does. A tap elsewhere while the keyboard stays up and focus stays put is not checked, so a
     * field the agent scrolled away on purpose is not reported.
     */
    boolean broughtUpSince(FocusedInput before) {
        if (keyboard.isEmpty() || field == null) {
            return false;
        }
        return before.keyboard.isEmpty() || !field.equals(before.field);
    }

    /**
     * Adds input_hidden when the field shows less than its full height. Only the keyboard and
     * clipping count; other windows and overlays drawn inside the window are not looked at.
     */
    void putIfHidden(JSONObject json, Tree tree, Rect screen) throws JSONException {
        int height = fullHeight();
        int visible = visibleHeight(screen);
        if (visible >= height) {
            return;
        }
        Node node = tree.index().get(field);
        if (node == null) {
            // Not in the tree: scrolled wholly out of view, so it has no ref.
            node = new Node(field, window.id, null, 0, Content.of(field, new Content.Limit()),
                    Collections.<String>emptyList());
        }
        JSONObject hidden = new JSONObject();
        hidden.put("node", node.toJson());
        hidden.put("visible_px", visible);
        hidden.put("height_px", height);
        json.put("input_hidden", hidden);
    }

    /**
     * getBoundsInParent is the view's drawing rect, which is never clipped, so its height is the
     * field's own height. Screen bounds are clipped to the parents and cannot give it.
     */
    @SuppressWarnings("deprecation")
    private int fullHeight() {
        Rect own = new Rect();
        field.getBoundsInParent(own);
        return own.height();
    }

    /**
     * Height of the part that shows: screen bounds (clipped to the parents, so a field scrolled
     * partly out of a list that shrank for the keyboard comes back shorter) within its window,
     * minus the keyboard (a window that does not shrink stays under it).
     */
    private int visibleHeight(Rect screen) {
        if (!field.isVisibleToUser()) {
            return 0;
        }
        Rect bounds = new Rect();
        field.getBoundsInScreen(bounds);
        Region region = Screen.inWindow(bounds, window, screen);
        region.op(keyboard, Region.Op.DIFFERENCE);
        return region.isEmpty() ? 0 : region.getBounds().height();
    }
}
