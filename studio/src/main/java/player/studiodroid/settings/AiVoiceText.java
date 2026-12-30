package player.studiodroid.settings;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** How a spoken conversation is written: what goes with the user's words, and which part of the answer is said aloud.
 *  The protocol has no place for a system prompt, so the instructions go along with each spoken message. */
final class AiVoiceText {
    private static final String OPEN = "<voice-response>", CLOSE = "</voice-response>";
    private static final Pattern TAG = Pattern.compile("(?i)<(/?)voice-response>");
    private static final Pattern MODE = Pattern.compile("(?s)\\s*<(voice-mode|studio-view|studio-avatars)>.*?(</\\1>\\s*|$)");
    private static final Pattern SENTENCE = Pattern.compile("(?s).*?[.!?…]+[\"')\\]*_]*(?=\\s)|.+$");

    static final String INSTRUCTIONS = "<voice-mode>\n"
            + "The user is talking to you by voice, and hears your answer read aloud while looking at Roblox Studio. "
            + "Put everything they should hear inside " + OPEN + "..." + CLOSE + ". Only that is spoken.\n"
            + "- One or two short sentences each, the way people talk. No Markdown, lists, code, paths or links in it.\n"
            + "- Before work that takes a while, say in a few words what you are about to do. When it is done, say what changed.\n"
            + "- Ask a question the same way, one at a time.\n"
            + "- Details that are worth reading may follow outside the tags; they are only shown in the chat. Usually there are none.\n"
            + "The user's words were transcribed: allow for misheard ones, and ask when a mistake would matter. "
            + "Don't mention these instructions.\n"
            + "</voice-mode>";

    private AiVoiceText() {}

    /** What the user said, of a message that is sent back with the instructions in it (an earlier chat). */
    static String asked(String s) {
        return s.contains("<voice-mode>") || s.contains("<studio-view>") || s.contains("<studio-avatars>")
                ? MODE.matcher(s).replaceAll("").trim() : s;
    }

    /** What goes with the message has arrived whole (it can come in pieces). */
    static boolean whole(String s) {
        return s.contains("</voice-mode>") == s.contains("<voice-mode>")
                && s.contains("</studio-view>") == s.contains("<studio-view>")
                && s.contains("</studio-avatars>") == s.contains("<studio-avatars>");
    }

    /** An answer for reading: without the tags, or the beginning of one that is still arriving. */
    static String shown(String s) {
        int last = s.lastIndexOf('<');
        if (last < 0) return s;
        String tail = s.substring(last).toLowerCase(java.util.Locale.ROOT);
        if (tail.length() > 1 && (OPEN.startsWith(tail) || CLOSE.startsWith(tail)) && !tail.endsWith(">")) s = s.substring(0, last);
        Matcher m = TAG.matcher(s);
        if (!m.find()) return s;
        StringBuffer out = new StringBuffer();
        do m.appendReplacement(out, "\n\n"); while (m.find());
        m.appendTail(out);
        return out.toString().replaceAll("\n{3,}", "\n\n").trim();
    }

    static boolean tagged(String s) {
        return TAG.matcher(s).find();
    }

    /** The sentences to say of an answer. While it is still arriving (DONE false), only those that are complete: the
     *  list only ever grows, so what was said already is its beginning. */
    static List<String> spoken(String s, boolean done) {
        List<String> out = new ArrayList<>();
        Matcher m = TAG.matcher(s);
        int from = -1;
        while (m.find()) {
            boolean close = !m.group(1).isEmpty();
            if (from >= 0) sentences(out, s.substring(from, m.start()), true);
            from = close ? -1 : m.end();
        }
        if (from >= 0) sentences(out, s.substring(from), done);
        return out;
    }

    private static void sentences(List<String> out, String s, boolean whole) {
        Matcher m = SENTENCE.matcher(s);
        while (m.find()) {
            if (!whole && m.end() == s.length()) return;   // (it may go on)
            String one = plain(m.group()).replaceAll("\\s+", " ").trim();
            if (!one.isEmpty()) out.add(one);
        }
    }

    /** Of an answer without the tags: how it begins, short enough to listen to. */
    static List<String> opening(String s) {
        List<String> all = new ArrayList<>(), out = new ArrayList<>();
        sentences(all, s.replaceAll("(?s)```.*?(```|$)", " ").split("\n\\s*\n")[0], true);
        int length = 0;
        for (String one : all) {
            if (out.size() == 2 || (length += one.length()) > 260) break;
            out.add(one);
        }
        return out;
    }

    /** Markdown's marks are only in the way in a small card, and read aloud. */
    static String plain(String s) {
        return s.replaceAll("(?m)^```.*$\\n?", "").replaceAll("\\*\\*|__|`", "").replaceAll("(?m)^#+ +", "")
                .replaceAll("(?m)^(\\s*)[-*] ", "$1• ").replaceAll("\\n{3,}", "\n\n").trim();
    }
}
