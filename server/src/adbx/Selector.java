package adbx;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/**
 * Names nodes by what the snapshot prints instead of by ref: one term, matched against the kept
 * nodes of a tree. See docs/design.md "选择器".
 */
final class Selector implements Lookup {
    private final String key;
    private final String value;

    private Selector(String key, String value) {
        this.key = key;
        this.value = value;
    }

    /** Parses {"text":...}, {"text_contains":...} or {"id":...} from field {@code name}. */
    static Selector from(JSONObject req, String name) throws AdbxError {
        Object raw = req.opt(name);
        if (!(raw instanceof JSONObject)) {
            throw new AdbxError("bad_request", name + " must be an object");
        }
        JSONObject sel = (JSONObject) raw;
        if (sel.length() != 1) {
            throw new AdbxError("bad_request", name + " needs exactly one of text, text_contains, id");
        }
        Iterator<String> keys = sel.keys();
        String key = keys.next();
        if (!key.equals("text") && !key.equals("text_contains") && !key.equals("id")) {
            throw new AdbxError("bad_request", name + " has unknown key " + key);
        }
        Object value = sel.opt(key);
        if (!(value instanceof String) || ((String) value).isEmpty()) {
            throw new AdbxError("bad_request", name + "." + key + " must be a non-empty string");
        }
        return new Selector(key, (String) value);
    }

    /**
     * Text is what the snapshot shows in quotes: the node's text, or its description. Exact match
     * also takes one merged part, so a field reads the same whether a page shows it as its own
     * node or folded into a list item.
     */
    boolean matches(Node n) {
        switch (key) {
            case "text":
                return n.text.equals(value) || n.desc.equals(value) || n.parts.contains(value);
            case "text_contains":
                return n.text.contains(value) || n.desc.contains(value);
            default:
                return n.rid.equals(value);
        }
    }

    @Override
    public List<Node> find(Tree tree) {
        List<Node> found = new ArrayList<>();
        for (Win w : tree.windows) {
            for (Node n : w.nodes) {
                if (matches(n)) {
                    found.add(n);
                }
            }
        }
        return found;
    }

    /** The command-line spelling, with the value JSON-quoted so a message stays on one line. */
    @Override
    public String toString() {
        String op = key.equals("text_contains") ? "text~=" : key + "=";
        return op + JSONObject.quote(value);
    }
}
