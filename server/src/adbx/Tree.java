package adbx;

import android.view.accessibility.AccessibilityNodeInfo;

import org.json.JSONArray;
import org.json.JSONException;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** The pruned tree of the printed windows: the focused window first, then the ones above it. */
final class Tree {
    final int focusedId;
    final List<Win> windows;
    /** Nodes fetched to build it and the time getWindows took, for {@link Timing}. */
    final int visited;
    final long windowsMs;

    Tree(int focusedId, List<Win> windows, int visited, long windowsMs) {
        this.focusedId = focusedId;
        this.windows = windows;
        this.visited = visited;
        this.windowsMs = windowsMs;
    }

    boolean partial() {
        for (Win w : windows) {
            if (w.partial) {
                return true;
            }
        }
        return false;
    }

    int nodeCount() {
        int count = 0;
        for (Win w : windows) {
            count += w.nodes.size();
        }
        return count;
    }

    Map<AccessibilityNodeInfo, Node> index() {
        Map<AccessibilityNodeInfo, Node> map = new HashMap<>();
        for (Win w : windows) {
            for (Node n : w.nodes) {
                map.put(n.info, n);
            }
        }
        return map;
    }

    /** Same windows, same nodes in the same places with the same content. */
    boolean sameAs(Tree o) {
        if (focusedId != o.focusedId || windows.size() != o.windows.size()) {
            return false;
        }
        for (int i = 0; i < windows.size(); i++) {
            Win a = windows.get(i);
            Win b = o.windows.get(i);
            if (!a.sameHeader(b) || a.nodes.size() != b.nodes.size()) {
                return false;
            }
            for (int j = 0; j < a.nodes.size(); j++) {
                Node x = a.nodes.get(j);
                Node y = b.nodes.get(j);
                if (!x.info.equals(y.info) || x.depth != y.depth || !x.sameContent(y)) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * Same screen positions, for trees that are {@link #sameAs} each other. Stability ignores
     * positions; telling whether a swipe moved anything does not.
     */
    boolean samePlaces(Tree o) {
        for (int i = 0; i < windows.size(); i++) {
            List<Node> a = windows.get(i).nodes;
            List<Node> b = o.windows.get(i).nodes;
            for (int j = 0; j < a.size(); j++) {
                if (!a.get(j).bounds.equals(b.get(j).bounds)) {
                    return false;
                }
            }
        }
        return true;
    }

    JSONArray toJson() throws JSONException {
        JSONArray array = new JSONArray();
        for (Win w : windows) {
            array.put(w.toJson());
        }
        return array;
    }
}
