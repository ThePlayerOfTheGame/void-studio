package player.studiodroid.overlay;

import android.graphics.Rect;
import org.json.JSONArray;
import org.json.JSONObject;

/** Arrange live regions of Studio's QColorDialog. All controls and state belong to Qt. */
final class ColorTab {
    private ColorTab() {}

    static int[] regions(JSONObject dialog, int[] src, Rect room) {
        JSONArray picker = dialog.optJSONArray("picker");
        JSONArray buttons = dialog.optJSONArray("buttons");
        if (picker == null || buttons == null || room.isEmpty()) return null;
        int x = src[0], y = src[1], w = src[2], h = src[3];
        int split = picker.optInt(0) - 3, line = picker.optInt(1) + 3;
        int end = 0;
        for (int i = 0; i < buttons.length(); i++) {
            JSONObject button = buttons.optJSONObject(i);
            JSONArray rect = button == null ? null : button.optJSONArray("rect");
            if (rect != null && rect.optInt(0) - x < split)
                end = Math.max(end, rect.optInt(1) - y + rect.optInt(3) + 5);
        }
        // Unknown Qt layout: show the intact client instead of cutting through controls.
        if (split < 100 || w - split < 120 || line < 100 || h - line < 80 || end < 150 || end > h) return null;
        int[] regions = new int[24];
        int l = room.left, t = room.top, rw = room.width(), rh = room.height();
        if (rw > rh * 2) {
            // One scale for both text groups. The color plane can use the extra
            // height, but keep its width within Qt's original aspect ratio.
            float scale = Math.min(rh / (float) Math.max(end, h - line), rw / (float) (2 * w - split));
            int wells = Math.round(split * scale);
            int fields = Math.round((w - split) * scale);
            int mid = Math.min(rw - wells - fields, Math.round(rh * (w - split) / (float) line));
            l += (rw - wells - mid - fields) / 2;
            int wellsHeight = Math.round(end * scale);
            int fieldHeight = Math.round((h - line) * scale);
            region(regions, 0, x, y, split, end, l, t + (rh - wellsHeight) / 2, wells, wellsHeight);
            region(regions, 8, x + split, y, w - split, line, l + wells, t, mid, rh);
            region(regions, 16, x + split, y + line, w - split, h - line,
                    l + wells + mid, t + (rh - fieldHeight) / 2, fields, fieldHeight);
        } else if (rw >= rh) {
            // Keep Qt's proportions beside Properties, even when the viewport
            // is wider than the dialog. The wells have less blank space below.
            float scale = Math.min(rw / (float) w, rh / (float) h);
            int wells = Math.round(split * scale);
            int right = Math.round(w * scale) - wells;
            int height = Math.round(h * scale);
            int mid = Math.round(line * scale);
            int wellsHeight = Math.round(end * scale);
            l += (rw - wells - right) / 2;
            region(regions, 0, x, y, split, end, l, t + (rh - wellsHeight) / 2, wells, wellsHeight);
            t += (rh - height) / 2;
            region(regions, 8, x + split, y, w - split, line, l + wells, t, right, mid);
            region(regions, 16, x + split, y + line, w - split, h - line,
                    l + wells, t + mid, right, height - mid);
        } else {
            // The two groups with labels share a scale. Only the continuous color
            // plane can stretch to use the remaining space without distorting text.
            float scale = Math.min(rw / (float) Math.max(split, w - split), .75f * rh / (end + h - line));
            int fieldHeight = Math.round((h - line) * scale);
            int fields = Math.round((w - split) * scale);
            int wells = Math.round(end * scale);
            int mid = rh - fieldHeight - wells;
            int wellsWidth = Math.round(split * scale);
            region(regions, 0, x, y, split, end, l + (rw - wellsWidth) / 2, t + mid, wellsWidth, wells);
            int planeWidth = Math.min(rw, Math.round(mid * (w - split) / (float) line));
            region(regions, 8, x + split, y, w - split, line, l + (rw - planeWidth) / 2, t, planeWidth, mid);
            region(regions, 16, x + split, y + line, w - split, h - line,
                    l + (rw - fields) / 2, t + mid + wells, fields, fieldHeight);
        }
        return regions;
    }

    private static void region(int[] a, int i, int x, int y, int w, int h, int dx, int dy, int dw, int dh) {
        a[i] = x;
        a[i+1] = y;
        a[i+2] = w;
        a[i+3] = h;
        a[i+4] = dx;
        a[i+5] = dy;
        a[i+6] = dw;
        a[i+7] = dh;
    }

    static float[] planePoint(int[] a, float x, float y, boolean captured) {
        // The second region contains both continuous Qt controls.
        if (a[14] <= 0 || a[15] <= 0) return null;
        if (!captured && (x < a[12] || x >= a[12] + a[14] || y < a[13] || y >= a[13] + a[15])) return null;
        return new float[] {
                a[8] + Math.max(0, Math.min(a[10] - 1, (x - a[12]) * a[10] / a[14])),
                a[9] + Math.max(0, Math.min(a[11] - 1, (y - a[13]) * a[11] / a[15]))};
    }

    static float[] map(int[] a, float x, float y) {
        for (int i = 0; i < a.length; i += 8) {
            float dx = x - a[i+4], dy = y - a[i+5];
            if (dx >= 0 && dy >= 0 && dx < a[i+6] && dy < a[i+7])
                return new float[]{a[i] + dx * a[i+2] / a[i+6], a[i+1] + dy * a[i+3] / a[i+7]};
        }
        return null;
    }
}
