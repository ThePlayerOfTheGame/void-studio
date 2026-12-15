package player.studiodroid.overlay;

/** A text field relative to its panel, independent of the panel's place in the X desktop. */
final class FieldAnchor {
    final String tab;
    final int[] panel;
    private final int offset;

    FieldAnchor(String tab, int[] panel, int y) {
        this.tab = tab;
        this.panel = panel;
        offset = y - panel[1];
    }

    FieldAnchor focused(int[] rect) {
        // Qt editors give a real field rectangle. Luau gives the whole panel.
        if (rect == null || rect[3] > 80 || rect[1] < panel[1] - 2
                || rect[1] + rect[3] > panel[1] + panel[3] + 2) return this;
        return new FieldAnchor(tab, panel, rect[1] + rect[3] / 2);
    }

    int center(int[] current) {
        return current[1] + Math.max(0, Math.min(current[3] - 1, offset));
    }

    static int lift(int center, int keyboard, int height, int margin) {
        return Math.min(height, Math.max(0, center + margin - keyboard));
    }
}
