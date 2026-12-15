package adbx;

import android.view.accessibility.AccessibilityNodeInfo;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Node-level difference between the delivered tree and a new tree of the same focused window. */
final class Diff {
    private static final class Change {
        final String op;
        final int window;
        final Node node;

        Change(String op, int window, Node node) {
            this.op = op;
            this.window = window;
            this.node = node;
        }
    }

    private final List<Change> changes;

    private Diff(List<Change> changes) {
        this.changes = changes;
    }

    /**
     * Returns null when a diff would mislead and a full snapshot is needed: a window appeared,
     * disappeared or changed its header, a tree is partial, a node moved to another parent or
     * position, or the diff is longer than the new tree.
     */
    static Diff compute(Tree old, Tree cur) {
        if (old.partial() || cur.partial() || old.windows.size() != cur.windows.size()) {
            return null;
        }
        List<Change> all = new ArrayList<>();
        for (int i = 0; i < cur.windows.size(); i++) {
            Win o = old.windows.get(i);
            Win n = cur.windows.get(i);
            if (!o.sameHeader(n)) {
                return null;
            }
            List<Change> changes = window(o, n);
            if (changes == null) {
                return null;
            }
            all.addAll(changes);
        }
        if (all.size() > cur.nodeCount()) {
            return null;
        }
        return new Diff(all);
    }

    private static List<Change> window(Win o, Win n) {
        Map<AccessibilityNodeInfo, Node> oldIndex = index(o);
        Map<AccessibilityNodeInfo, Node> newIndex = index(n);
        List<Node> oldCommon = common(o, newIndex);
        List<Node> newCommon = common(n, oldIndex);
        if (oldCommon.size() != newCommon.size()) {
            // Only when one node identity shows up twice in a window; do not guess.
            return null;
        }
        for (int i = 0; i < newCommon.size(); i++) {
            Node before = oldCommon.get(i);
            Node after = newCommon.get(i);
            if (!before.info.equals(after.info) || !before.sameParent(after) || before.depth != after.depth) {
                return null;
            }
        }
        // Walk both lists in screen order; common nodes are aligned, so removals and additions
        // land where they were or are.
        List<Change> changes = new ArrayList<>();
        int i = 0;
        int j = 0;
        while (i < o.nodes.size() || j < n.nodes.size()) {
            if (i < o.nodes.size() && !newIndex.containsKey(o.nodes.get(i).info)) {
                changes.add(new Change("remove", o.id, o.nodes.get(i++)));
            } else if (j < n.nodes.size() && !oldIndex.containsKey(n.nodes.get(j).info)) {
                changes.add(new Change("add", n.id, n.nodes.get(j++)));
            } else {
                Node before = o.nodes.get(i++);
                Node after = n.nodes.get(j++);
                if (!before.sameContent(after)) {
                    changes.add(new Change("change", n.id, after));
                }
            }
        }
        return changes;
    }

    private static Map<AccessibilityNodeInfo, Node> index(Win w) {
        Map<AccessibilityNodeInfo, Node> map = new HashMap<>();
        for (Node node : w.nodes) {
            map.put(node.info, node);
        }
        return map;
    }

    private static List<Node> common(Win w, Map<AccessibilityNodeInfo, Node> other) {
        List<Node> list = new ArrayList<>();
        for (Node node : w.nodes) {
            if (other.containsKey(node.info)) {
                list.add(node);
            }
        }
        return list;
    }

    JSONArray toJson() throws JSONException {
        JSONArray array = new JSONArray();
        for (Change c : changes) {
            JSONObject json = new JSONObject();
            json.put("op", c.op);
            json.put("window", c.window);
            json.put("node", c.node.toJson());
            array.put(json);
        }
        return array;
    }
}
