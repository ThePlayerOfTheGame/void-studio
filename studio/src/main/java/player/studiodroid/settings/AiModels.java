package player.studiodroid.settings;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** The models an assistant offers, made alike: each one names them its own way. (No Android here: see the tests.) */
final class AiModels {
    static final class Model {
        /** Whose it is, for assistants that work with several providers; else empty. */
        final String provider;
        final String name;
        /** Effort levels that are models of their own (Antigravity): level to value. */
        final Map<String, String> levels = new LinkedHashMap<>();
        /** What stands for it, the one to choose first. */
        final List<String> values = new ArrayList<>();
        boolean isDefault;

        Model(String provider, String name) {
            this.provider = provider;
            this.name = name;
        }

        /** To choose it, keeping LEVEL if it has that. */
        String value(String level) {
            if (levels.containsKey(level)) return levels.get(level);
            return levels.containsKey("Medium") ? levels.get("Medium") : values.get(0);
        }

        String level(String value) {
            for (Map.Entry<String, String> e : levels.entrySet()) if (e.getValue().equals(value)) return e.getKey();
            return null;
        }
    }

    private static final List<String> EFFORTS = Arrays.asList("default", "auto", "off", "none", "minimal", "low", "medium",
            "high", "xhigh", "max", "ultra");
    private static final Pattern LEVEL = Pattern.compile("(.+) \\((minimal|low|medium|high|xhigh|max)\\)", Pattern.CASE_INSENSITIVE);

    private AiModels() {}

    /** VALUES, NAMES and NOTES (descriptions) as the assistant sent them. */
    static List<Model> of(List<String> values, List<String> names, List<String> notes) {
        Map<String, Model> all = new LinkedHashMap<>();
        for (int i = 0; i < values.size(); i++) {
            String value = values.get(i), name = names.get(i).trim(), provider = "", level = null;
            // "Default (recommended)", with the model it is as its description
            boolean isDefault = name.toLowerCase(Locale.ROOT).startsWith("default");
            if (isDefault && !notes.get(i).isEmpty() && notes.get(i).length() < 40) name = notes.get(i);
            int slash = value.indexOf('/');
            if (slash > 0) {
                provider = value.substring(0, slash);
                String id = value.substring(slash + 1);
                int in = name.indexOf('/');
                if (name.endsWith(" (" + provider + ")")) {
                    name = name.substring(0, name.length() - provider.length() - 3);
                } else if (in > 0 && !id.contains(name)) {   // ("OpenCode/Big Pickle", but not "deepseek/deepseek-v4")
                    provider = name.substring(0, in).trim();
                    name = name.substring(in + 1).trim();
                }
            }
            Matcher m = LEVEL.matcher(name);
            if (m.matches()) {
                name = m.group(1);
                level = effortName(m.group(2));
            }
            Model model = all.get(provider + "\n" + name);
            if (model == null) all.put(provider + "\n" + name, model = new Model(provider, name));
            else if (level == null && !model.isDefault && !isDefault) {   // two of one name: told apart by what they are
                all.put(provider + "\n" + value, model = new Model(provider, name + " · " + value.substring(slash + 1)));
            }
            // (the default and the same model by name are one: by name it stays what it is)
            if (model.isDefault) model.values.add(0, value);
            else model.values.add(value);
            model.isDefault |= isDefault;
            if (level != null) model.levels.put(level, value);
        }
        for (Model m : all.values()) {
            List<String> order = new ArrayList<>(m.levels.keySet());
            order.sort((a, b) -> rank(a) - rank(b));
            for (String l : order) m.levels.put(l, m.levels.remove(l));
        }
        return new ArrayList<>(all.values());
    }

    static Model with(List<Model> models, String value) {
        for (Model m : models) if (m.values.contains(value)) return m;
        return null;
    }

    /** Of an assistant that takes sound: does this model? Antigravity has others' models too, which don't. */
    static boolean hears(String assistant, String model) {
        return !assistant.equals("agy") || model == null || model.startsWith("gemini");
    }

    /** From least to most; one it doesn't know comes last. */
    static int rank(String effort) {
        int i = EFFORTS.indexOf(effort.toLowerCase(Locale.ROOT));
        return i < 0 ? EFFORTS.size() : i;
    }

    /** "Thinking: high" and "Xhigh" as "High" and "XHigh". */
    static String effortName(String s) {
        s = s.replaceFirst("(?i)^thinking: *", "").trim();
        if (s.equalsIgnoreCase("xhigh")) return "XHigh";
        return s.isEmpty() ? s : Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }

    /** Is every word of QUERY in what the row says? */
    static boolean matches(String query, String... texts) {
        String all = String.join(" ", texts).toLowerCase(Locale.ROOT);
        for (String w : query.toLowerCase(Locale.ROOT).trim().split("\\s+")) if (!all.contains(w)) return false;
        return true;
    }
}
