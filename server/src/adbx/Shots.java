package adbx;

import android.app.UiAutomation;
import android.content.res.Resources;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.util.Base64;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;

/** Screenshots: taking one, drawing refs on it, and encoding it into a response. Nothing is written to disk. */
final class Shots {
    private static final int BOX_COLOR = 0xFFFF2D55;
    private static final int LABEL_BACKGROUND = 0xD9FF2D55;
    private static final int JPEG_QUALITY = 85;

    private Shots() {}

    static Bitmap take(UiAutomation automation) throws AdbxError {
        Bitmap shot = automation.takeScreenshot();
        if (shot == null) {
            throw new AdbxError("screenshot_failed", "UiAutomation.takeScreenshot returned null");
        }
        return shot;
    }

    /**
     * Draws a box and a ref label on every element that has a ref. Labels sit at the box's top
     * left corner, so nested elements stack their labels there. Frees {@code shot}.
     */
    static Bitmap withRefs(Bitmap shot, Tree tree) throws AdbxError {
        try {
            loadFonts();
        } catch (AdbxError | RuntimeException e) {
            shot.recycle();
            throw e;
        }
        Bitmap out;
        try {
            out = shot.copy(Bitmap.Config.ARGB_8888, true);
        } finally {
            shot.recycle();
        }
        if (out == null) {
            throw new AdbxError("screenshot_failed", "copying the screenshot to draw refs on failed");
        }
        try {
            draw(out, tree);
        } catch (RuntimeException e) {
            out.recycle();
            throw e;
        }
        return out;
    }

    /** Typeface.DEFAULT stays null until the system fonts are loaded; see Hidden.loadSystemFonts. */
    private static void loadFonts() throws AdbxError {
        if (Typeface.DEFAULT != null) {
            return;
        }
        try {
            Hidden.loadSystemFonts();
        } catch (ReflectiveOperationException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            throw new AdbxError("screenshot_failed", "loading the system fonts to draw refs failed: " + cause);
        }
        if (Typeface.DEFAULT == null) {
            throw new AdbxError("screenshot_failed", "no default font after loading the system fonts");
        }
    }

    private static void draw(Bitmap out, Tree tree) {
        float density = Resources.getSystem().getDisplayMetrics().density;
        Paint box = new Paint();
        box.setStyle(Paint.Style.STROKE);
        box.setStrokeWidth(Math.max(1f, density));
        box.setColor(BOX_COLOR);
        Paint background = new Paint();
        background.setColor(LABEL_BACKGROUND);
        Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
        text.setColor(Color.WHITE);
        text.setTypeface(Typeface.DEFAULT_BOLD);
        text.setTextSize(10 * density);
        float pad = 2 * density;
        Canvas canvas = new Canvas(out);
        for (Win w : tree.windows) {
            for (Node n : w.nodes) {
                if (n.ref == null || n.bounds.isEmpty()) {
                    continue;
                }
                canvas.drawRect(n.bounds, box);
                float width = text.measureText(n.ref) + 2 * pad;
                float height = text.getTextSize() + 2 * pad;
                canvas.drawRect(n.bounds.left, n.bounds.top, n.bounds.left + width, n.bounds.top + height, background);
                canvas.drawText(n.ref, n.bounds.left + pad, n.bounds.top + pad - text.ascent(), text);
            }
        }
    }

    /** Puts the image as base64 PNG or JPEG, with its size, and frees the bitmap. */
    static void put(JSONObject json, Bitmap image, String format) throws AdbxError, JSONException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        boolean png = format.equals("png");
        int width = image.getWidth();
        int height = image.getHeight();
        boolean ok;
        try {
            ok = image.compress(png ? Bitmap.CompressFormat.PNG : Bitmap.CompressFormat.JPEG,
                    png ? 100 : JPEG_QUALITY, bytes);
        } finally {
            image.recycle();
        }
        if (!ok) {
            throw new AdbxError("screenshot_failed", "encoding the screenshot as " + format + " failed");
        }
        json.put("image", Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP));
        json.put("width", width);
        json.put("height", height);
    }
}
