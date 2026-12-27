package player.studiodroid.settings;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.JsonReader;
import android.util.JsonToken;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

import player.studiodroid.runtime.Runtime;

/** A model's limits as OpenCode has them: from its own list of all models, or the user's local ones. */
final class AiOpenCodeLimits {
    private static final Map<String, int[]> KNOWN = new HashMap<>();
    private static final int[] NONE = {0, 0};

    private AiOpenCodeLimits() {}

    /** {input, output}, 0 for what isn't known. Looked up the first time; THEN once that is done. */
    static int[] of(Context app, String model, Runnable then) {
        int[] l = KNOWN.get(model);
        if (l != null) return l;
        KNOWN.put(model, NONE);
        new Thread(() -> {
            int[] found = null;
            int slash = model.indexOf('/');
            File root = new File(Runtime.rootfs(app), "root");
            if (slash > 0) {
                String provider = model.substring(0, slash), id = model.substring(slash + 1);
                found = read(new File(root, ".config/void-studio/local-models.json"), true, provider, id);
                if (found == null) found = read(new File(root, ".cache/opencode/models.json"), false, provider, id);
            }
            if (found == null) return;
            int[] f = found;
            new Handler(Looper.getMainLooper()).post(() -> {
                KNOWN.put(model, f);
                then.run();
            });
        }).start();
        return NONE;
    }

    /** Local models were changed. */
    static void forget() {
        KNOWN.clear();
    }

    /** (Several megabytes: read past everything else.) */
    private static int[] read(File f, boolean config, String provider, String id) {
        if (!f.exists()) return null;
        try (JsonReader r = new JsonReader(new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8))) {
            if (config && !find(r, "provider") || !find(r, provider) || !find(r, "models") || !find(r, id) || !find(r, "limit")) return null;
            int[] l = {0, 0};
            r.beginObject();
            while (r.hasNext()) {
                String name = r.nextName();
                boolean number = r.peek() == JsonToken.NUMBER;
                if (number && name.equals("input")) l[0] = (int) r.nextDouble();
                else if (number && name.equals("output")) l[1] = (int) r.nextDouble();
                else r.skipValue();
            }
            return l;
        } catch (IOException | IllegalStateException e) {
            Log.w("StudioDroid", "model limits: " + e.getMessage());
            return null;
        }
    }

    /** Into the object that comes next, up to the value called NAME. */
    private static boolean find(JsonReader r, String name) throws IOException {
        r.beginObject();
        while (r.hasNext()) {
            if (r.nextName().equals(name)) return true;
            r.skipValue();
        }
        return false;
    }
}
