package adbx;

import android.graphics.Rect;
import android.graphics.Region;
import android.view.accessibility.AccessibilityWindowInfo;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** One accessibility window as read at one moment. */
final class Win {
    final AccessibilityWindowInfo info;
    final int id;
    final int type;
    final String title;
    final boolean focused;
    final Rect bounds = new Rect();
    /** Touchable area in screen coordinates. */
    final Region region = new Region();
    /** Status bar or navigation bar: not printed, but still blocks touches. */
    final boolean bar;

    String pkg = "";
    boolean partial;
    final List<Node> nodes = new ArrayList<>();

    Win(AccessibilityWindowInfo info, Rect screen) {
        this.info = info;
        this.id = info.getId();
        this.type = info.getType();
        this.title = Node.str(info.getTitle());
        this.focused = info.isFocused();
        info.getBoundsInScreen(bounds);
        info.getRegionInScreen(region);
        this.bar = isBar(type, focused, bounds, screen);
    }

    /** A non-focused system window that is a thin strip along the top or bottom edge. */
    private static boolean isBar(int type, boolean focused, Rect bounds, Rect screen) {
        if (type != AccessibilityWindowInfo.TYPE_SYSTEM || focused) {
            return false;
        }
        boolean thin = bounds.height() <= screen.height() / 10;
        boolean atEdge = bounds.top <= screen.top || bounds.bottom >= screen.bottom;
        return thin && atEdge;
    }

    String typeName() {
        switch (type) {
            case AccessibilityWindowInfo.TYPE_APPLICATION:
                return "app";
            case AccessibilityWindowInfo.TYPE_INPUT_METHOD:
                return "ime";
            case AccessibilityWindowInfo.TYPE_SYSTEM:
                return "system";
            default:
                return "other";
        }
    }

    boolean isIme() {
        return type == AccessibilityWindowInfo.TYPE_INPUT_METHOD;
    }

    /** Same window with the same header; nodes are compared separately. */
    boolean sameHeader(Win o) {
        return id == o.id && type == o.type && title.equals(o.title) && pkg.equals(o.pkg)
                && partial == o.partial;
    }

    JSONObject toJson() throws JSONException {
        JSONObject json = new JSONObject();
        json.put("id", id);
        json.put("type", typeName());
        json.put("title", title);
        json.put("pkg", pkg);
        json.put("partial", partial);
        JSONArray array = new JSONArray();
        for (Node node : nodes) {
            array.put(node.toJson());
        }
        json.put("nodes", array);
        return json;
    }
}
