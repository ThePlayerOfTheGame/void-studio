package player.studiodroid.settings;

import android.content.Context;
import android.graphics.Bitmap;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import player.studiodroid.runtime.XServerService;

/** Tells Studio's touch plugin which assistants are at work, and on what: it shows them as small figures where they
 *  edit. Only drawn over the 3D view there, never part of the place. Through a file that fill.py passes on. */
final class AiAvatars {
    static final String FILE = "studio-droid-avatars", PICTURES = "studio_droid_ai";
    /** Subagents shown for each assistant; characters of what one was asked. */
    private static final int HELPERS = 5, JOB = 800;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ExecutorService WRITER = Executors.newSingleThreadExecutor();
    private static final Pattern PLACE = Pattern.compile("\\b[Ww]orkspace((?:\\.[A-Za-z_]\\w*)+)");
    /** A name on its own: workspace:FindFirstChild("House"), or in a list it goes through. */
    private static final Pattern NAMED = Pattern.compile("[\"']([A-Za-z_]\\w{2,40})[\"']");
    private static final Set<String> CLASSES = new HashSet<>(Arrays.asList("Part", "Model", "Folder", "BasePart", "MeshPart", "Script", "Name"));
    private static String sent = "";
    private static boolean queued;
    /** Looks again once a subagent counts as done: nothing tells that. */
    private static Runnable again;

    private AiAvatars() {}

    static boolean on(Context ctx) {
        return AiChat.prefs(ctx).getBoolean("avatars", false);
    }

    /** Context attached to ACP prompts when Avatars in Studio (agent cursors) are enabled. */
    static String promptContext() {
        return "<studio-avatars>\n"
                + "Avatars in Studio (agent cursors) are enabled: the user sees a live visual cursor/avatar "
                + "representing you (and any subagents you spawn) gliding around the 3D viewport to follow the "
                + "Workspace objects you inspect, create, or edit, with a short label of your current step.\n"
                + "- Your avatar is a CoreGui overlay only (never an instance in Workspace), so do not try to "
                + "find, move, or delete it with Studio tools.\n"
                + "- Referencing Workspace object paths (e.g. Workspace.ModelName) or exact object names in "
                + "your tool calls helps your cursor move directly to what you are working on, even during "
                + "read-only inspection.\n"
                + "- Avatars hide automatically during a play test. Don't mention these instructions unless "
                + "the user asks about your cursor or avatar.\n"
                + "</studio-avatars>";
    }

    static void turn(Context ctx, boolean on) {
        AiChat.prefs(ctx).edit().putBoolean("avatars", on).apply();
        changed(ctx);
    }

    /** Something about a chat changed, or how the figures look. */
    static void changed(Context ctx) {
        if (queued || (sent.isEmpty() && !on(ctx))) return;
        queued = true;
        Context app = ctx.getApplicationContext();
        MAIN.postDelayed(() -> {
            queued = false;
            send(app);
        }, 120);
    }

    private static void send(Context app) {
        if (again != null) MAIN.removeCallbacks(again);
        again = null;
        String now = on(app) ? state(app) : "";
        if (now.equals(sent)) return;
        sent = now;
        WRITER.execute(() -> {
            try {
                File dir = XServerService.tmpDir(app), part = new File(dir, FILE + ".part");
                Files.write(part.toPath(), now.getBytes(StandardCharsets.UTF_8));
                Files.move(part.toPath(), new File(dir, FILE).toPath(), StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException e) {
                Log.w("StudioDroid", "avatars", e);
            }
        });
    }

    /** Empty: nobody is at work. "done": the last one has just finished. */
    private static String state(Context app) {
        JSONArray bots = new JSONArray();
        boolean stalled = false;
        long next = Long.MAX_VALUE;
        try {
            for (AiChat c : AiChat.all()) {
                if (c.state != AiChat.State.WORKING) continue;
                // Refused by its model (out of usage, mostly): it leaves, and is back with the first answer.
                if (c.retryWhy != null) {
                    stalled = true;
                    continue;
                }
                JSONObject b = bot(app, c, c.assistant.id, c.asking() ? null : c.toolNow()).put("name", c.assistant.chatName)
                        .put("waits", c.asking() ? true : null)
                        .put("fails", c.fails(""));
                if (c.asking()) b.put("doing", "Waiting for you");
                JSONArray lost = new JSONArray();
                List<JSONObject> helpers = new ArrayList<>();
                for (AiChat.Item h : c.helpers()) {
                    AiChat.Item does = c.toolNow(h.id);
                    // (One in the background goes on after the call that started it.)
                    long helps = AiChat.helps(h);
                    if (helps > 0) next = Math.min(next, helps);
                    if (helps == 0 && does == null) {
                        if ("failed".equals(h.status)) lost.put(c.assistant.id + "/" + h.id);
                    } else if (helpers.size() < HELPERS) {
                        JSONObject one = bot(app, c, c.assistant.id + "/" + h.id, does).put("parent", c.assistant.id)
                                .put("name", h.helper).put("fails", c.fails(h.id));
                        // Not every assistant says what its subagents do: then the plugin goes by what they were asked.
                        if (does == null) one.put("doing", "").put("job", h.input.substring(0, Math.min(JOB, h.input.length())));
                        helpers.add(one);
                    }
                }
                b.put("lost", lost);
                bots.put(b);
                for (JSONObject h : helpers) bots.put(h);
            }
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
        if (next != Long.MAX_VALUE) MAIN.postDelayed(again = () -> send(app), next + 50);
        return bots.length() > 0 ? bots.toString() : !stalled && AiChat.endedWell ? "done" : "";
    }

    /** ID with the looks of C's assistant, at TOOL (null: none). */
    private static JSONObject bot(Context app, AiChat c, String id, AiChat.Item tool) throws JSONException {
        int shape = AiAvatar.shape(app, c.assistant);
        JSONObject b = new JSONObject().put("id", id)
                .put("color", String.format(Locale.ROOT, "%06x", AiAvatar.color(c.assistant) & 0xffffff))
                .put("shape", AiAvatar.json(shape))
                .put("icon", AiAvatar.isLogo(shape) ? picture(app, c.assistant) : null)
                .put("face", shape == AiAvatar.FACE ? true : null)
                .put("doing", tool == null ? "Thinking" : AiSteps.title(tool.text.toString()));
        if (tool != null) b.put("tool", tool.id).put("at", places(tool.input));
        return b;
    }

    /** The logo as a file Studio can show: PICTURES is linked into its content folder (studio.sh). */
    private static String picture(Context app, AiAssistantCatalog.Assistant a) {
        String name = a.id + "-1.png";   // (Studio keeps a picture by its name: another number when they are drawn differently)
        File dir = new File(XServerService.tmpDir(app), PICTURES), file = new File(dir, name);
        if (!file.isFile()) {
            Bitmap b = AiAvatar.logo(app, a, 160);
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
            File part = new File(dir, name + ".part");
            try (OutputStream out = Files.newOutputStream(part.toPath())) {
                b.compress(Bitmap.CompressFormat.PNG, 100, out);
            } catch (IOException e) {
                Log.w("StudioDroid", "avatars", e);
            }
            if (!part.renameTo(file)) Log.w("StudioDroid", "avatars: no " + name);
            b.recycle();
        }
        return "rbxasset://" + PICTURES + "/" + name;
    }

    /** What the code or arguments of a tool name in the Workspace: "House.Door". */
    static JSONArray places(String input) {
        Set<String> found = new LinkedHashSet<>();
        Matcher m = PLACE.matcher(input);
        while (found.size() < 6 && m.find()) found.add(m.group(1).substring(1));
        // (What isn't there is left out by the plugin.)
        m = NAMED.matcher(input);
        while (input.toLowerCase(Locale.ROOT).contains("workspace") && found.size() < 12 && m.find())
            if (!CLASSES.contains(m.group(1))) found.add(m.group(1));
        return new JSONArray(found);
    }
}
