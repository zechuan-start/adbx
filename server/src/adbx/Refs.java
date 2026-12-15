package adbx;

import android.view.accessibility.AccessibilityNodeInfo;

import java.security.SecureRandom;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

/**
 * The last tree delivered to the client and its refs. Only that tree is kept; a node that is not
 * in it has no ref.
 */
final class Refs {
    final String prefix;
    private int seq;
    private Tree delivered;
    private final Map<String, Node> byRef = new HashMap<>();

    Refs() {
        SecureRandom random = new SecureRandom();
        char[] letters = new char[3];
        for (int i = 0; i < letters.length; i++) {
            letters[i] = (char) ('a' + random.nextInt(26));
        }
        prefix = new String(letters);
    }

    Tree delivered() {
        return delivered;
    }

    /** Gives refs to a freshly read tree, reusing the delivered tree's ref for the same node. */
    void assign(Tree tree) {
        Map<AccessibilityNodeInfo, Node> old = delivered == null
                ? Collections.<AccessibilityNodeInfo, Node>emptyMap() : delivered.index();
        for (Win w : tree.windows) {
            for (Node n : w.nodes) {
                if (!n.refEligible()) {
                    continue;
                }
                Node prev = old.get(n.info);
                n.ref = prev != null && prev.ref != null ? prev.ref : prefix + (++seq);
            }
        }
    }

    void deliver(Tree tree) {
        delivered = tree;
        byRef.clear();
        for (Win w : tree.windows) {
            for (Node n : w.nodes) {
                if (n.ref != null) {
                    byRef.put(n.ref, n);
                }
            }
        }
    }

    Node lookup(String ref) throws AdbxError {
        if (!ref.startsWith(prefix)) {
            throw new AdbxError("stale_ref", "@" + ref + " is from another server instance; run snapshot again");
        }
        Node node = byRef.get(ref);
        if (node == null) {
            throw new AdbxError("stale_ref", "@" + ref + " is not in the last snapshot; run snapshot again");
        }
        return node;
    }
}
