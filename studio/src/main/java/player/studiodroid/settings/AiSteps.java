package player.studiodroid.settings;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** What an assistant did on its way to an answer, in few words. */
final class AiSteps {
    static final String STUDIO = "Studio: ";

    private AiSteps() {}

    /** "34s", "2m 5s", "1h 2m". */
    static String time(long ms) {
        long s = Math.max(1, Math.round(ms / 1000.0));
        if (s < 60) return s + "s";
        if (s < 3600) return s / 60 + "m" + (s % 60 == 0 ? "" : " " + s % 60 + "s");
        return s / 3600 + "h" + (s / 60 % 60 == 0 ? "" : " " + s / 60 % 60 + "m");
    }

    /** An answer without the error it ends with, when that is the same words. An error can have its kind before them. */
    static String before(String answer, String error) {
        String a = answer.trim(), e = error.trim();
        if (a.isEmpty() || e.isEmpty()) return answer;
        if (a.equals(e) || e.endsWith("\n" + a) || e.endsWith(": " + a)) return "";
        if (!a.endsWith("\n" + e)) return answer;
        int end = answer.lastIndexOf(e);
        while (end > 0 && Character.isWhitespace(answer.charAt(end - 1))) end--;
        return answer.substring(0, end);
    }

    /** The model gave no answer, and is asked again IN ms; 0: now. */
    static String retry(String why, long in) {
        return why + "\n" + (in <= 0 ? "Trying again" : "Trying again in " + time(in) + (in > 60000 ? ". You can stop and pick another model." : ""));
    }

    /** A tool's title on its own: "Studio: inspect instance" is "Inspect instance". */
    static String title(String title) {
        if (title.equals(STUDIO + "execute luau")) return "Run code";
        return upper(title.startsWith(STUDIO) ? title.substring(STUDIO.length()) : title);
    }

    /** "Searched the game, inspected 2 instances and ran code". KINDS are the protocol's: read, edit, execute… */
    static String summary(List<String> titles, List<String> kinds) {
        Map<String, Integer> said = new LinkedHashMap<>();
        for (int i = 0; i < titles.size(); i++) said.merge(words(titles.get(i), kinds.get(i)), 1, Integer::sum);
        // One nobody has words for says it best itself.
        if (titles.size() == 1 && said.containsKey(OTHER)) return title(titles.get(0));
        StringBuilder out = new StringBuilder();
        int n = 0, shown = said.size() > 3 ? 2 : said.size(), rest = 0;
        for (Map.Entry<String, Integer> e : said.entrySet()) {
            if (n++ >= shown) {
                rest += e.getValue();
                continue;
            }
            out.append(n == 1 ? "" : n == said.size() ? " and " : ", ").append(count(e.getKey(), e.getValue()));
        }
        if (rest > 0) out.append(" and used ").append(rest).append(" more tools");
        return upper(out.toString());
    }

    private static final String OTHER = "used a tool|used %d tools";

    private static String count(String words, int n) {
        int bar = words.indexOf('|');
        if (bar < 0) return words;
        return n == 1 ? words.substring(0, bar) : words.substring(bar + 1).replace("%d", String.valueOf(n));
    }

    /** For one, and after the bar for several; without one it is the same however often. */
    private static String words(String title, String kind) {
        if (title.startsWith(STUDIO)) {
            String s = title.substring(STUDIO.length());
            if (s.startsWith("generate ")) return "generated an asset|generated %d assets";
            switch (s) {
                case "list roblox studios":
                case "get studio state": return "checked Studio";
                case "get best practices":
                case "get roblox skill":
                case "list roblox skills": return "read Roblox's guides";
                case "search game tree": return "searched the game";
                case "inspect instance": return "inspected an instance|inspected %d instances";
                case "script search":
                case "script grep": return "searched the scripts";
                case "script read": return "read a script|read %d scripts";
                case "import script": return "added a script|added %d scripts";
                case "multi edit": return "edited a script|made %d script edits";
                case "execute luau": return "ran code|ran code %d times";
                case "get console output": return "read the output";
                case "screen capture": return "took a screenshot|took %d screenshots";
                case "search asset": return "searched the Toolbox";
                case "insert asset": return "inserted an asset|inserted %d assets";
                default: return "used a Studio tool|used %d Studio tools";
            }
        }
        switch (kind) {
            case "read": return "read a file|read %d files";
            case "edit": return "edited a file|made %d file edits";
            case "delete": return "deleted a file|deleted %d files";
            case "move": return "moved a file|moved %d files";
            case "search": return "searched the files";
            case "execute": return "ran a command|ran %d commands";
            case "fetch": return "opened a web page|opened %d web pages";
            default: return OTHER;
        }
    }

    private static String upper(String s) {
        return s.isEmpty() ? s : s.substring(0, 1).toUpperCase(java.util.Locale.ROOT) + s.substring(1);
    }
}
