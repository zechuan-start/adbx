package adbx;

import android.graphics.Rect;
import android.view.accessibility.AccessibilityNodeInfo;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.List;

/**
 * One kept node of a delivered or freshly read tree. The content fields are copied at read time:
 * {@link AccessibilityNodeInfo#refresh()} rewrites {@link #info} in place, so the copies stay the
 * diff baseline.
 */
final class Node {
    /** Identity across reads: equals/hashCode compare only windowId and sourceNodeId. */
    final AccessibilityNodeInfo info;
    final int windowId;
    final Node parent;
    final int depth;
    final String cls;
    /** Own text, or the merged text of its descendants. Empty for passwords. */
    final String text;
    /** The descendants' texts joined into {@link #text}; empty when nothing was merged. */
    final List<String> parts;
    final String desc;
    final String rid;
    final boolean password;
    final List<String> flags;
    /** Screen bounds at read time (clipped to what is visible). */
    final Rect bounds = new Rect();
    String ref;

    Node(AccessibilityNodeInfo info, int windowId, Node parent, int depth, Content c,
            List<String> flags) {
        this.info = info;
        this.windowId = windowId;
        this.parent = parent;
        this.depth = depth;
        this.cls = c.cls;
        this.text = c.text;
        this.parts = c.parts;
        this.desc = c.desc;
        this.rid = c.rid;
        this.password = c.password;
        this.flags = flags;
        info.getBoundsInScreen(bounds);
    }

    /** The element still shows what the snapshot showed; position may differ. */
    boolean shows(Content c) {
        return cls.equals(c.cls) && text.equals(c.text) && desc.equals(c.desc) && rid.equals(c.rid);
    }

    /** Every printed node can be tapped unless a higher window covers it. */
    boolean refEligible() {
        return !flags.contains("covered");
    }

    /** Same visible content; identity and position are checked by the caller. */
    boolean sameContent(Node o) {
        return cls.equals(o.cls) && text.equals(o.text) && desc.equals(o.desc) && rid.equals(o.rid)
                && flags.equals(o.flags);
    }

    boolean sameParent(Node o) {
        if (parent == null || o.parent == null) {
            return parent == null && o.parent == null;
        }
        return parent.info.equals(o.parent.info);
    }

    JSONObject toJson() throws JSONException {
        JSONObject json = new JSONObject();
        if (ref != null) {
            json.put("ref", ref);
        }
        json.put("depth", depth);
        json.put("cls", cls);
        if (!text.isEmpty()) {
            json.put("text", text);
        }
        if (!desc.isEmpty()) {
            json.put("desc", desc);
        }
        if (!rid.isEmpty()) {
            json.put("rid", rid);
        }
        if (!flags.isEmpty()) {
            json.put("flags", new JSONArray(flags));
        }
        return json;
    }

    static String str(CharSequence s) {
        return s == null ? "" : s.toString();
    }
}
