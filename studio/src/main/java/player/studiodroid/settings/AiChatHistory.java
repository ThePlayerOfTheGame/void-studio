package player.studiodroid.settings;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** The chats begun here, of all assistants. Only which and what they are called: the assistants keep the chats. */
final class AiChatHistory {
    private static final int MAX = 100;

    static final class Entry {
        final AiAssistantCatalog.Assistant assistant;
        final String id, title;
        final long at;
        /** The user named it; or took it off the list, which the assistant may still have it on. */
        final boolean named, hidden;

        Entry(AiAssistantCatalog.Assistant assistant, String id, String title, long at) {
            this(assistant, id, title, at, false, false);
        }

        private Entry(AiAssistantCatalog.Assistant assistant, String id, String title, long at, boolean named, boolean hidden) {
            this.assistant = assistant;
            this.id = id;
            this.title = title;
            this.at = at;
            this.named = named;
            this.hidden = hidden;
        }

        boolean same(Entry o) {
            return assistant == o.assistant && id.equals(o.id);
        }
    }

    private static List<Entry> cache;

    private AiChatHistory() {}

    /** Newest first, with FOUND, which an assistant listed itself. Those of removed assistants wait for them to come back. */
    static List<Entry> all(Context ctx, List<Entry> found) {
        List<Entry> l = new ArrayList<>(read(ctx));
        for (Entry e : found) if (l.stream().noneMatch(e::same)) l.add(e);
        l.removeIf(e -> e.hidden || !AiAssistantCatalog.isInstalled(ctx, e.assistant));
        l.sort((x, y) -> Long.compare(y.at, x.at));
        return l;
    }

    /** What the user called it; null: nothing. */
    static String name(Context ctx, AiAssistantCatalog.Assistant a, String id) {
        for (Entry e : read(ctx)) if (e.named && e.assistant == a && e.id.equals(id)) return e.title;
        return null;
    }

    static void rename(Context ctx, Entry e, String title) {
        put(ctx, new Entry(e.assistant, e.id, title, e.at, true, false), false);
    }

    static void hide(Context ctx, Entry e) {
        put(ctx, new Entry(e.assistant, e.id, "", e.at, false, true), false);
    }

    private static List<Entry> read(Context ctx) {
        if (cache != null) return cache;
        List<Entry> l = new ArrayList<>();
        try {
            JSONArray a = new JSONArray(AiChat.prefs(ctx).getString("chats", "[]"));
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.getJSONObject(i);
                AiAssistantCatalog.Assistant who = AiAssistantCatalog.byId(o.getString("assistant"));
                if (who != null) l.add(new Entry(who, o.getString("id"), o.getString("title"), o.getLong("at"),
                        o.optBoolean("named"), o.optBoolean("hidden")));
            }
        } catch (JSONException e) {
            l.clear();
        }
        return cache = l;
    }

    static void used(Context ctx, AiAssistantCatalog.Assistant a, String id, String title) {
        String name = name(ctx, a, id);
        put(ctx, new Entry(a, id, name != null ? name : title, System.currentTimeMillis(), name != null, false), true);
    }

    private static void put(Context ctx, Entry now, boolean first) {
        List<Entry> l = new ArrayList<>(read(ctx));
        int at = 0;
        while (at < l.size() && !l.get(at).same(now)) at++;
        l.removeIf(now::same);
        l.add(first ? 0 : Math.min(at, l.size()), now);
        while (l.size() > MAX) l.remove(l.size() - 1);
        cache = l;
        JSONArray out = new JSONArray();
        try {
            for (Entry e : l)
                out.put(new JSONObject().put("assistant", e.assistant.id).put("id", e.id).put("title", e.title).put("at", e.at)
                        .put("named", e.named).put("hidden", e.hidden));
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
        AiChat.prefs(ctx).edit().putString("chats", out.toString()).apply();
    }
}
