package player.studiodroid.input;

/** One axis from the first move past touch slop through the end of the fling. */
final class ScriptPan {
    final boolean editor, horizontal;
    private float remainder;

    ScriptPan(boolean editor, float dx, float dy) {
        this.editor = editor;
        horizontal = editor && Math.abs(dx) > Math.abs(dy);
    }

    /** A small dead band around each threshold keeps the preview stable as fingers lift. */
    static int zoomSteps(float start, float span, int current) {
        if (start <= 0 || span <= 0) return current;
        double steps = Math.log(span / start) / Math.log(1.09);
        if (Math.abs(steps - current) < 0.65) return current;
        return Math.max(-8, Math.min(8, (int) Math.round(steps)));
    }

    float along(float x, float y) {
        return horizontal ? x : y;
    }

    /** Preserve subpixel motion when the editor is magnified. */
    int pixels(float distance) {
        remainder += distance;
        int whole = Math.round(remainder);
        remainder -= whole;
        return whole;
    }
}
