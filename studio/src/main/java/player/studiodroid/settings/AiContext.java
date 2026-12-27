package player.studiodroid.settings;

/** How full a chat's context is, and where its assistant sums the chat up to make room ("compacts"). They only report the
 *  tokens used and what the model holds; the point is each one's own rule. (No Android here: see the tests.) */
final class AiContext {
    private AiContext() {}

    /** In tokens; 0: not known for this one. INPUT and OUTPUT: the model's own limits, for OpenCode; 0: not known. */
    static int compactsAt(String assistant, int used, int size, int input, int output) {
        long at;
        switch (assistant) {
            case "opencode": {
                // Room for an answer: the model's longest, 32,000 at most. (session/overflow in its source)
                int answer = output > 0 ? Math.min(output, 32000) : 32000;
                at = input > 0 ? input - Math.min(20000, answer) : size - answer;
                break;
            }
            case "claude": {
                // "Default auto-compact thresholds" in its documentation: about 367K of the 1M models' window, unless the
                // user or their plan set it to all of it. Always 33K before the end.
                int window = size > 400000 && used < 367000 ? 400000 : size;
                at = window - 33000;
                break;
            }
            case "codex":   // 90% of the window, of which it reports 95%
                at = size * 90L / 95;
                break;
            case "kimi":
                at = Math.min(size * 85L / 100, size > 50000 ? size - 50000 : size);
                break;
            case "qwen":
                at = size > 33000 ? Math.min(size * 85L / 100, size - 33000) : size * 85L / 100;
                break;
            default:
                return 0;
        }
        return at > 0 && at <= size ? (int) at : 0;
    }

    /** 0 to 100, of what there is until it compacts, or of all when that isn't known. */
    static int percent(int used, int at, int size) {
        int of = at > 0 ? at : size;
        return of <= 0 ? 0 : (int) Math.max(0, Math.min(100, Math.round(used * 100.0 / of)));
    }

    /** "950", "47K", "1M". Sizes made of 1,024s as people know them: 131,072 is 128K. */
    static String tokens(int n) {
        if (n < 1000) return String.valueOf(n);
        if (n % 1024 == 0 && n >= 1024 * 1024) return trim(n / 1048576.0) + "M";
        if (n >= 999500) return trim(n / 1000000.0) + "M";
        return (n % 1024 == 0 ? n / 1024 : Math.round(n / 1000.0)) + "K";
    }

    private static String trim(double d) {
        long tenths = Math.round(d * 10);
        return tenths % 10 == 0 ? String.valueOf(tenths / 10) : tenths / 10 + "." + tenths % 10;
    }
}
