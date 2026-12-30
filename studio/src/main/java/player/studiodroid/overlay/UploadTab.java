package player.studiodroid.overlay;

import android.graphics.Rect;
import com.termux.x11.LorieView;

/** Display Studio's preview, scrollable fields and footer together at phone scale.
 * Each region is also its touch transform. Dimensions below are Studio pixels at 96 DPI. */
final class UploadTab {
    private static final int PREVIEW = 244, FOOTER = 60;
    private static int[] regions;
    private static int bodyTop, maxOffset;
    private static float offset;

    static void clear() {
        regions = null;
        offset = 0;
    }

    static int[] layout(int[] src, Rect room, int gap) {
        int x = src[0], y = src[1], w = src[2], h = src[3];
        if (w < 900 || h < 500 || room.width() < 320 || room.height() < 300) {
            clear();
            return null;
        }
        boolean wide = room.width() > room.height();
        int formW = w - PREVIEW;
        int previewW = wide ? room.width() / 6 : room.width() / 3;
        int left = wide ? room.left + previewW : room.left;
        float scale = (room.right - left) / (float) formW;
        // Keep the two button groups at the form scale. The center of the
        // footer is a spacer, so it can shrink without shrinking the buttons.
        int groupW = Math.min(320, Math.round(room.width() / (2 * scale)));
        int footerH = Math.round(FOOTER * scale);
        int groupWidth = Math.round(groupW * scale);
        int bottom = room.bottom - gap - footerH;
        int previewH = wide ? bottom - room.top : Math.round(previewW * 270f / PREVIEW);
        int top = wide ? room.top : room.top + previewH;
        if (bottom - top < 160) {
            clear();
            return null;
        }
        int shown = Math.min(h - FOOTER, Math.round((bottom - top) / scale));
        maxOffset = h - FOOTER - shown;
        offset = Math.min(offset, maxOffset);
        bodyTop = y;
        // The preview is at the top of its column. Only the empty space below it
        // is omitted in portrait.
        int previewSrcH = wide ? Math.min(h - FOOTER, Math.round(previewH * (float) PREVIEW / previewW)) : 270;
        int previewLeft = wide ? room.left : room.centerX() - previewW / 2;
        regions = new int[] {
            x + PREVIEW, y + Math.round(offset), formW, shown,
            left, top, room.right - left, Math.min(bottom - top, Math.round(shown * scale)),
            x, y, PREVIEW, previewSrcH,
            previewLeft, room.top, previewW, Math.round(previewSrcH * (float) previewW / PREVIEW),
            x, y + h - FOOTER, groupW, FOOTER,
            room.left, bottom, groupWidth, footerH,
            x + w - groupW, y + h - FOOTER, groupW, FOOTER,
            room.right - groupWidth, bottom, groupWidth, footerH
        };
        return regions;
    }

    static float[] map(float x, float y) {
        return regions == null ? null : ColorTab.map(regions, x, y);
    }

    static boolean active() { return regions != null; }

    // Reveal the rest of the native scroll area first. At its edge Studio
    // receives normal wheel input for the remaining fields.
    static boolean pan(LorieView view, float x, float y, float dy) {
        int[] r = regions;
        if (r == null || x < r[4] || x >= r[4] + r[6] || y < r[5] || y >= r[5] + r[7]) return false;
        float next = Math.min(maxOffset, Math.max(0, offset - dy * r[3] / r[7]));
        if (offset == next) return false;
        offset = next;
        r[1] = bodyTop + Math.round(offset);
        view.setRegions(r);
        return true;
    }
}
