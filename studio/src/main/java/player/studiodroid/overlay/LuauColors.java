package player.studiodroid.overlay;

import android.text.Editable;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/** Colours Luau in the Command Bar the way Studio's script editor does (its default dark and light themes). */
final class LuauColors {
    /** Longer text stays plain: colouring it on every key would make typing lag. */
    static final int MAX_CHARS = 20_000;

    private static final Set<String> KEYWORDS = new HashSet<>(Arrays.asList(
            "and", "break", "continue", "do", "else", "elseif", "end", "export", "for", "function", "if", "in", "local",
            "not", "or", "repeat", "return", "then", "type", "until", "while"));
    private static final Set<String> CONSTANTS = new HashSet<>(Arrays.asList("true", "false", "nil"));
    private static final Set<String> BUILT_IN = new HashSet<>(Arrays.asList(
            "assert", "bit32", "buffer", "collectgarbage", "coroutine", "debug", "delay", "error", "game", "getfenv",
            "getmetatable", "ipairs", "loadstring", "math", "newproxy", "next", "os", "pairs", "pcall", "plugin", "print",
            "rawequal", "rawget", "rawlen", "rawset", "require", "script", "select", "setfenv", "setmetatable", "shared",
            "spawn", "string", "table", "task", "tick", "time", "tonumber", "tostring", "typeof", "unpack", "utf8",
            "vector", "wait", "warn", "workspace", "xpcall", "_G", "_VERSION", "Axes", "BrickColor", "CFrame", "Color3",
            "ColorSequence", "ColorSequenceKeypoint", "DateTime", "Enum", "Faces", "Font", "Instance", "NumberRange",
            "NumberSequence", "NumberSequenceKeypoint", "OverlapParams", "PhysicalProperties", "Random", "Ray",
            "RaycastParams", "Rect", "Region3", "TweenInfo", "UDim", "UDim2", "Vector2", "Vector3"));

    /** Our own span class: the keyboard's spans on the text are not ours to remove. */
    private static final class Colour extends ForegroundColorSpan {
        Colour(int color) { super(color); }
    }

    private LuauColors() {}

    static void apply(Editable text, boolean dark) {
        for (Colour old : text.getSpans(0, text.length(), Colour.class)) text.removeSpan(old);
        int n = text.length();
        if (n > MAX_CHARS) return;
        int keyword = dark ? 0xFFF86D7C : 0xFF0000FF, builtIn = dark ? 0xFF84D6F7 : 0xFF006ADC;
        int string = dark ? 0xFFADF195 : 0xFFA31515, number = dark ? 0xFFFFC600 : 0xFF098658;
        int comment = dark ? 0xFF7F848E : 0xFF007F00;
        String s = text.toString();
        for (int i = 0; i < n; ) {
            char ch = s.charAt(i);
            int end, color = 0;
            if (s.startsWith("--", i)) {
                end = longBracket(s, i + 2);
                if (end < 0) end = lineEnd(s, i);
                color = comment;
            } else if (ch == '"' || ch == '\'' || ch == '`') {
                end = quoted(s, i);
                color = string;
            } else if (ch == '[' && (end = longBracket(s, i)) > 0) {
                color = string;
            } else if (ch >= '0' && ch <= '9') {
                end = i + 1;
                while (end < n && (word(s.charAt(end)) || (s.charAt(end) == '.' && !s.startsWith("..", end)))) end++;
                color = number;
            } else if (word(ch)) {
                end = i + 1;
                while (end < n && word(s.charAt(end))) end++;
                String w = s.substring(i, end);
                boolean member = i > 0 && (s.charAt(i - 1) == '.' || s.charAt(i - 1) == ':');
                if (KEYWORDS.contains(w)) color = keyword;
                else if (CONSTANTS.contains(w)) color = number;
                else if (!member && BUILT_IN.contains(w)) color = builtIn;
            } else {
                end = i + 1;
            }
            if (color != 0) text.setSpan(new Colour(color), i, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            i = end;
        }
    }

    private static boolean word(char c) {
        return c == '_' || (c >= '0' && c <= '9') || (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
    }

    private static int lineEnd(String s, int from) {
        int nl = s.indexOf('\n', from);
        return nl < 0 ? s.length() : nl;
    }

    private static int quoted(String s, int start) {
        char q = s.charAt(start);
        int i = start + 1;
        while (i < s.length()) {
            char c = s.charAt(i);
            if (c == '\\') { i += 2; continue; }
            if (c == q) return i + 1;
            if (c == '\n' && q != '`') return i;
            i++;
        }
        return s.length();
    }

    /** The end of a [[long]] or [==[long]==] bracket opening at START (the end of the text while unclosed), or -1. */
    private static int longBracket(String s, int start) {
        if (start >= s.length() || s.charAt(start) != '[') return -1;
        int i = start + 1;
        while (i < s.length() && s.charAt(i) == '=') i++;
        if (i >= s.length() || s.charAt(i) != '[') return -1;
        String close = "]" + s.substring(start + 1, i) + "]";
        int end = s.indexOf(close, i + 1);
        return end < 0 ? s.length() : end + close.length();
    }
}
