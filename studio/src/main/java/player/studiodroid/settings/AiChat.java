package player.studiodroid.settings;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Base64;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import player.studiodroid.runtime.Runtime;
import player.studiodroid.runtime.RuntimeService;

/**
 * A conversation with one assistant over the Agent Client Protocol (agentclientprotocol.com): JSON-RPC, one message a
 * line, with the assistant's own program (scripts/assistants.sh chat). It signs in and talks to its maker itself; this
 * only shows what it says. Belongs to the app, not to a screen. Everything but reading and writing is on the main thread.
 */
final class AiChat {
    enum State { OFF, STARTING, SIGN_IN, READY, WORKING, FAILED }

    enum Kind { USER, AGENT, THOUGHT, TOOL, PLAN, PERMISSION, ERROR }

    static final class Item {
        final Kind kind;
        /** Tools: the call's ID. */
        String id, tool = "";
        /** Answers: the message of Claude's that this ends with. */
        private String message = "";
        /** Tools: the call that started the subagent this one belongs to, where the assistant says so. */
        String parent = "";
        /** Tools: starts a subagent, for this. */
        String helper;
        /** That subagent goes on after the call, and counts as at work until then (uptime). */
        private boolean background;
        private long until;
        /** Uptime, 0: not known (an earlier chat). Thoughts, and for what the user said the work on it. */
        long began, ended;
        /** What the user said: they stopped the work on it. */
        boolean stopped;
        /** What the user said: the steps after it, shown (1), hidden (-1) or hidden once it is done (0). Tools: 1 shows
         *  each of the ones in a row that begins with this. */
        int fold;
        final StringBuilder text = new StringBuilder();
        String status = "", input = "", output = "";
        Bitmap image;
        List<AiFiles.Attached> files = new ArrayList<>();
        /** Permission: what can be answered, and the answer. */
        JSONArray options;
        String answer;
        private Object request;
        /** Goes up with every change, for the view. */
        int revision;
        boolean open;
        /** Errors: the account's plan is used up. */
        boolean limit;

        Item(Kind kind) {
            this.kind = kind;
        }
    }

    /** Something about the session the user can choose: the model, the mode, the effort. */
    static final class Choice {
        String id, name, current, method, category = "";
        final List<String> values = new ArrayList<>(), names = new ArrayList<>(), notes = new ArrayList<>();

        String currentName() {
            int i = values.indexOf(current);
            return i >= 0 ? names.get(i) : current;
        }

        /** "Default" or "Off" alone doesn't say of what. */
        String label() {
            String s = currentName().replaceAll(" \\(.*\\)$", "");
            return s.matches("(?i)default|on|off|none|auto") ? name + ": " + s : s;
        }
    }

    private interface Reply {
        void on(JSONObject result, JSONObject error);
    }

    private static final Pattern STUDIO_TOOL = Pattern.compile("(?:.*[^a-z])?roblox[-_]studio[^a-zA-Z0-9]+(\\w+)");
    /** What assistants.sh says when there is nothing to chat with yet. */
    private static final String SETUP = "@setup";
    private static final int PROTOCOL = 1, SIGN_IN_NEEDED = -32000, MAX_DETAIL = 6000, LOOK_EVERY = 2000;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final Map<String, AiChat> CHATS = new HashMap<>();

    final AiAssistantCatalog.Assistant assistant;
    final List<Item> items = new ArrayList<>();
    final List<Choice> choices = new ArrayList<>();
    State state = State.OFF;
    String error = "";
    JSONArray signIns = new JSONArray();
    /** A sign-in is open in the browser. */
    boolean signingIn;
    boolean canList;
    /** The screen that shows it, if one does. */
    Runnable changed = () -> {};
    /** Why the model's maker gave no answer, while the assistant keeps asking it; null: it answers. */
    String retryWhy;
    private boolean helpersRefused;   // (it's only its subagents)
    /** When it asks again (uptime); 0: at the moment. */
    long retryAt;
    /** The last one of all chats that ended its work did so by itself, not stopped or failed. */
    static boolean endedWell;
    /** Told of a change in any chat. */
    static final List<Runnable> LISTENERS = new CopyOnWriteArrayList<>();

    private final Context app;
    private Process process;
    private ExecutorService writer;
    private volatile AiOpenCodeStatus status;
    /** Uptime: when it last said something. */
    private long heard;
    private final Map<Integer, Reply> replies = new HashMap<>();
    private int nextId;
    private String session, waitingPrompt, waitingChat;
    private List<AiFiles.Attached> waitingFiles = new ArrayList<>();
    private boolean waitingVoice;
    private int looking;          // the message that waits for what the user looks at
    private boolean sent = true;  // the last message has gone to the assistant
    /** What its messages may hold besides text. */
    private boolean images, audio, embedded;
    /** Tokens in the conversation and what the model holds, as last reported, and the model that was; 0: not known. */
    private int contextUsed, contextSize;
    private String contextModel;
    /** Its commands ("/compact"), without the slash. */
    private final java.util.Set<String> commands = new java.util.HashSet<>();
    /** A model was picked before there was a session to set it in. */
    private boolean picked;
    private boolean canLoad, canDelete;
    /** Claude opens a conversation without an account and refuses the first message. */
    private boolean signedOut;
    /** The conversation the sign-in ran out in. */
    private String resume;
    /** It says what the account's plan still allows. */
    private boolean quota;
    /** Who is signed in has been looked up since it started. */
    private boolean known;
    /** Stopped while it gets another account. */
    private boolean changing;
    /** The message that waits is ours, for the conversation it continues. */
    private boolean goingOn;
    /** Uptime: when it last changed the account by itself. */
    private static long movedAt;

    private void tell() {
        changed.run();
        for (Runnable r : LISTENERS) r.run();
        AiAvatars.changed(app);
    }

    private AiChat(Context app, AiAssistantCatalog.Assistant a) {
        this.app = app;
        assistant = a;
    }

    static AiChat of(Context ctx, AiAssistantCatalog.Assistant a) {
        return CHATS.computeIfAbsent(a.id, k -> new AiChat(ctx.getApplicationContext(), a));
    }

    static java.util.Collection<AiChat> all() {
        return CHATS.values();
    }

    /** The tool it is using at the moment, or null. Not its subagents', nor the calls that started them. */
    Item toolNow() {
        return toolNow("");
    }

    /** The same for the subagent that the call PARENT started. */
    Item toolNow(String parent) {
        for (int i = items.size() - 1; i >= 0 && items.get(i).kind != Kind.USER; i--) {
            Item t = items.get(i);
            // (At first a subagent's call is only a "task", without what it is for.)
            boolean starts = t.helper != null || t.input.isEmpty() && t.text.toString().matches("(?i)task|agent");
            if (t.kind == Kind.TOOL && !finished(t) && !starts && t.parent.equals(parent)) return t;
        }
        return null;
    }

    /** How many tools went wrong since the user's last message, for the subagent of the call PARENT or itself (""). */
    int fails(String parent) {
        int n = 0;
        for (int i = items.size() - 1; i >= 0 && items.get(i).kind != Kind.USER; i--) {
            Item t = items.get(i);
            if (t.kind == Kind.TOOL && "failed".equals(t.status) && t.helper == null && t.parent.equals(parent)) n++;
        }
        return n;
    }

    /** The calls since the user's last message that started subagents, done ones too. */
    List<Item> helpers() {
        List<Item> found = new ArrayList<>();
        for (int i = items.size() - 1; i >= 0 && items.get(i).kind != Kind.USER; i--)
            if (items.get(i).kind == Kind.TOOL && items.get(i).helper != null) found.add(0, items.get(i));
        return found;
    }

    /** For how many more ms the subagent that the call H started counts as at work; 0: it is done. */
    static long helps(Item h) {
        return !finished(h) ? Long.MAX_VALUE : h.background ? Math.max(0, h.until - SystemClock.elapsedRealtime()) : 0;
    }

    /** A sign of the subagent that the call ID started: it counts as at work for so much longer (ms). */
    private void helped(String id, long lasts) {
        for (int i = items.size() - 1; i >= 0 && items.get(i).kind != Kind.USER; i--) {
            Item h = items.get(i);
            if (h.kind != Kind.TOOL || !id.equals(h.id)) continue;
            h.until = SystemClock.elapsedRealtime() + lasts;
            return;
        }
    }

    /** What Claude's side adds to an update, or empty. */
    private static JSONObject claude(JSONObject update) {
        JSONObject meta = update.optJSONObject("_meta"), claude = meta != null ? meta.optJSONObject("claudeCode") : null;
        return claude != null ? claude : new JSONObject();
    }

    static boolean running(AiAssistantCatalog.Assistant a) {
        AiChat c = CHATS.get(a.id);
        return c != null && c.process != null;
    }

    // ---------------------------------------------------------------- memory: a loaded assistant takes 100 to 500 MB
    /** What one more takes, roughly. */
    static final int ONE_MB = 500;
    /** Without use for so long, one makes room when memory is short; sooner when Android already ends apps. */
    private static final int WATCH_EVERY = 20_000, UNUSED_FOR = 5 * 60_000, UNUSED_SHORT = 60_000;
    private static final Runnable WATCH = AiChat::watch;
    /** On the screen; and that it was since it started (else it only runs for its list of models). */
    private boolean shown, opened;
    /** To be unloaded once it is done. */
    private boolean leaving;
    /** Uptime: since when it has nothing to do. */
    private long idleSince;

    /** To make room now: all that aren't on the screen, but KEPT. */
    static void unloadAllBut(AiAssistantCatalog.Assistant kept) {
        for (AiChat c : CHATS.values()) if (c.assistant != kept) c.unload();
        AiAssistantSessions.unloadAllBut(kept);
    }

    /** Is loaded, and could make room for another. */
    private boolean unloadable() {
        return process != null && !signingIn && !spokenTo() && (items.isEmpty() || canLoad);
    }

    /** Before A opens: THEN, at once unless others have to make room for it. The user is asked about that. */
    static void makeRoom(android.app.Activity activity, AiAssistantCatalog.Assistant a, Runnable then) {
        List<String> others = new ArrayList<>();
        boolean working = false;
        AiChat to = CHATS.get(a.id);
        if (!(to != null && to.process != null && to.opened) && !AiAssistantSessions.running(a) && Runtime.memoryShort(activity, ONE_MB) > 0) {
            for (AiAssistantCatalog.Assistant b : AiAssistantCatalog.ALL) {
                AiChat c = CHATS.get(b.id);
                boolean chat = c != null && c.unloadable();
                if (b == a || !chat && !AiAssistantSessions.running(b)) continue;
                others.add(b.name);
                working |= chat && c.state == State.WORKING;
            }
        }
        if (others.isEmpty()) {
            then.run();
            return;
        }
        String names = others.size() == 1 ? others.get(0)
                : String.join(", ", others.subList(0, others.size() - 1)) + " and " + others.get(others.size() - 1);
        AiUi ui = new AiUi(activity);
        ui.card("Memory is low", ui.text("Opening " + a.name + " will close " + names + " to make room"
                + (working ? ", once the work there is done" : "") + ". Chats are kept and go on when you come back.",
                14, ui.dim, false), "Open " + a.name, () -> {
                    then.run();
                    unloadAllBut(a);
                });
    }

    /** Its process ends, as soon as it isn't working. The conversation stays, and goes on when it is shown or spoken to. */
    void unload() {
        leaving = false;
        if (shown || signingIn || process == null && state != State.STARTING || spokenTo()) return;
        if (state == State.WORKING || state == State.STARTING) {
            leaving = true;
            return;
        }
        // (One that can't take a conversation up again would forget it.)
        if (!items.isEmpty() && !canLoad) return;
        String in = items.isEmpty() || state != State.READY ? resume : session;
        Log.i("StudioDroid", assistant.id + " unloaded");
        stop();
        resume = in;
    }

    /** Its floating voice button is on: it has to be there at once. */
    private boolean spokenTo() {
        return assistant.id.equals(prefs(app).getString("voice", ""));
    }

    void shown(boolean on) {
        shown = on;
        idleSince = SystemClock.elapsedRealtime();
        if (!on) return;
        opened = true;
        leaving = false;
        if (state == State.OFF && resume != null) start();
    }

    /** When memory is short, those not used for a while make room. Otherwise they all stay. */
    static void watch() {
        MAIN.removeCallbacks(WATCH);
        boolean any = false;
        for (AiChat c : CHATS.values()) {
            if (c.process == null) continue;
            any = true;
            long idle = SystemClock.elapsedRealtime() - c.idleSince;
            if (c.shown || c.state != State.READY && c.state != State.SIGN_IN) continue;
            int low = Runtime.memoryShort(c.app, 0);
            if (low > 0 && idle > (low > 1 ? UNUSED_SHORT : UNUSED_FOR)) c.unload();
        }
        any |= AiAssistantSessions.watch(low -> low > 1 ? UNUSED_SHORT : UNUSED_FOR);
        if (any) MAIN.postDelayed(WATCH, WATCH_EVERY);
    }

    /** Ended, and the conversation forgotten. */
    static void close(AiAssistantCatalog.Assistant a) {
        AiChat c = CHATS.get(a.id);
        if (c == null) return;
        c.stop();
        c.resume = null;
        c.items.clear();
        c.tell();
    }

    // ---------------------------------------------------------------- the key an assistant needs here
    private static File keyFile(Context ctx, AiAssistantCatalog.Assistant a) {
        return new File(Runtime.rootfs(ctx), "root/.config/void-studio/" + a.binary + "-key");
    }

    boolean hasKey() {
        return keyFile(app, assistant).length() > 0;
    }

    /** KEY empty: removed. In the app's own storage, readable by nothing else. */
    void saveKey(String key) {
        File f = keyFile(app, assistant);
        try {
            if (key.isEmpty()) {
                Files.deleteIfExists(f.toPath());
                return;
            }
            Files.createDirectories(f.getParentFile().toPath());
            Files.write(f.toPath(), new byte[0]);
            android.system.Os.chmod(f.getPath(), 0600);
            Files.write(f.toPath(), key.getBytes(StandardCharsets.UTF_8));
        } catch (IOException | android.system.ErrnoException e) {
            Log.e("StudioDroid", "assistant key", e);
            error = "Couldn't save the key: " + e.getMessage();
        }
    }

    // ---------------------------------------------------------------- the process
    void start() {
        if (changing) {   // (it starts once that is done)
            if (state != State.STARTING) set(State.STARTING);
            return;
        }
        if (process != null || state == State.STARTING) return;
        known = false;
        error = "";
        signIns = new JSONArray();
        set(State.STARTING);
        new Thread(() -> {
            try {
                RuntimeService.installAssets(app, Runtime.rootfs(app));
                AiOpenCodeStatus s = "opencode".equals(assistant.id) ? AiOpenCodeStatus.next() : null;
                ProcessBuilder pb = s == null ? Runtime.script(app, false, "assistants.sh", "chat", assistant.binary)
                        : Runtime.script(app, false, "assistants.sh", "chat", assistant.binary, s.port());
                pb.redirectErrorStream(false);
                Process p = pb.start();
                if (s != null) s.started(p);
                status = s;
                MAIN.post(() -> started(p));
            } catch (Exception e) {
                Log.e("StudioDroid", "assistant chat", e);
                MAIN.post(() -> fail("Couldn't start " + assistant.chatName + ": " + e.getMessage()));
            }
        }).start();
    }

    private void started(Process p) {
        if (state != State.STARTING) {   // (stopped meanwhile)
            AiAssistantJobs.kill(p);
            return;
        }
        process = p;
        MAIN.removeCallbacks(WATCH);
        MAIN.postDelayed(WATCH, WATCH_EVERY);
        writer = Executors.newSingleThreadExecutor();
        StringBuffer said = new StringBuffer();
        Thread errors = new Thread(() -> read(p.getErrorStream(), line -> {
            said.append(line).append('\n');
            if (said.length() > 4000) said.delete(0, said.length() - 4000);
        }));
        errors.start();
        new Thread(() -> {
            read(p.getInputStream(), line -> {
                try {
                    JSONObject m = new JSONObject(line);
                    MAIN.post(() -> {
                        if (process == p) receive(m);
                    });
                } catch (JSONException e) {
                    said.append(line).append('\n');   // (not part of the protocol)
                }
            });
            try {
                p.waitFor();
                errors.join(1000);
            } catch (InterruptedException ignored) {
            }
            MAIN.post(() -> ended(p, said.toString().trim()));
        }).start();

        JSONObject init = json("protocolVersion", PROTOCOL,
                "clientCapabilities", json("fs", json("readTextFile", false, "writeTextFile", false), "terminal", false),
                "clientInfo", json("name", "void-studio", "title", "Void Studio", "version", "1"));
        request("initialize", init, (r, e) -> {
            if (r == null) {
                fail(message(e));
                return;
            }
            JSONObject can = r.optJSONObject("agentCapabilities");
            canLoad = can != null && can.optBoolean("loadSession");
            JSONObject takes = can != null ? can.optJSONObject("promptCapabilities") : null;
            images = takes != null && takes.optBoolean("image");
            audio = takes != null && takes.optBoolean("audio");
            embedded = takes != null && takes.optBoolean("embeddedContext");
            JSONObject sessions = can != null ? can.optJSONObject("sessionCapabilities") : null;
            quota = can != null && can.has("quota");
            canDelete = sessions != null && sessions.has("delete");
            canList = canLoad && sessions != null && sessions.has("list");
            if (r.optJSONArray("authMethods") != null) signIns = r.optJSONArray("authMethods");
            signedOut = false;
            JSONObject auth = can != null ? can.optJSONObject("auth") : null;
            if ("claude".equals(assistant.id) && auth != null && auth.has("status")) request("auth/status", new JSONObject(), (s, no) -> {
                signedOut = s != null && "unauthenticated".equals(s.optString("state"));
                if (signedOut && state == State.READY) signInFirst();
            });
            String id = waitingChat != null ? waitingChat : resume;
            waitingChat = resume = null;
            if (id != null && canLoad) load(id);
            else newSession();
        });
    }

    private interface Line {
        void on(String line);
    }

    private static void read(InputStream in, Line each) {
        try (BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) if (!line.isEmpty()) each.on(line);
        } catch (IOException ignored) {
            // (killed)
        }
    }

    private void ended(Process p, String said) {
        if (process != p) return;
        Log.w("StudioDroid", assistant.id + " chat ended: " + said);
        if (said.contains(SETUP)) {
            stop();
            set(State.SIGN_IN);
            return;
        }
        String[] lines = said.split("\n");
        String last = String.join("\n", java.util.Arrays.asList(lines).subList(Math.max(0, lines.length - 6), lines.length));
        fail(assistant.chatName + " stopped." + (last.isEmpty() ? "" : "\n" + last));
    }

    private void fail(String why) {
        AiLog.add(app, assistant.id + " chat", why);
        stop();
        error = why;
        set(State.FAILED);
    }

    void stop() {
        if (state == State.WORKING) endedWell = false;
        opened = shown;
        Process p = process;
        process = null;
        if (p != null) {
            writer.shutdownNow();
            new Thread(() -> AiAssistantJobs.kill(p)).start();
        }
        worked();
        replies.clear();
        choices.clear();
        session = waitingChat = null;
        signingIn = false;
        for (Item i : items) {
            if (i.kind == Kind.PERMISSION && i.answer == null) answered(i, "Cancelled");
            if (i.kind == Kind.TOOL && !finished(i)) status(i, "failed");
        }
        set(State.OFF);
    }

    /** For settings it only reads when it starts. The chat on screen comes back, if the assistant can take it up again. */
    void restart() {
        String in = items.isEmpty() || !canLoad ? null : session;
        stop();
        prefs(app).edit().remove("models." + assistant.id).apply();
        items.clear();
        resume = in;
        start();
    }

    static boolean finished(Item i) {
        return "completed".equals(i.status) || "failed".equals(i.status);
    }

    private void set(State s) {
        state = s;
        idleSince = SystemClock.elapsedRealtime();
        if (leaving && (s == State.READY || s == State.SIGN_IN)) MAIN.post(() -> {
            if (leaving) unload();
        });
        tell();
    }

    // ---------------------------------------------------------------- the protocol
    private void send(JSONObject message) {
        Process p = process;
        if (p == null) return;
        byte[] line;
        try {
            line = (message.put("jsonrpc", "2.0") + "\n").getBytes(StandardCharsets.UTF_8);
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
        writer.execute(() -> {
            try {
                OutputStream out = p.getOutputStream();
                out.write(line);
                out.flush();
            } catch (IOException e) {
                Log.w("StudioDroid", "assistant chat: " + e.getMessage());   // (ended() tells the user)
            }
        });
    }

    private void request(String method, JSONObject params, Reply reply) {
        int id = ++nextId;
        replies.put(id, reply);
        send(json("id", id, "method", method, "params", params));
    }

    private void receive(JSONObject m) {
        String method = m.optString("method");
        if (method.isEmpty()) {
            Reply r = replies.remove(m.optInt("id", -1));
            if (r != null) {
                JSONObject error = m.optJSONObject("error"), result = m.optJSONObject("result");
                r.on(error != null ? null : result != null ? result : new JSONObject(), error);
            }
            return;
        }
        JSONObject params = m.optJSONObject("params");
        if (params == null) params = new JSONObject();
        if ("session/update".equals(method)) {
            JSONObject u = params.optJSONObject("update");
            if (u != null && params.optString("sessionId").equals(session)) update(u);
        } else if ("quota/status_update".equals(method)) {
            usage(params);
        } else if ("session/request_permission".equals(method)) {
            permission(m.opt("id"), params);
        } else if (m.has("id")) {
            send(json("id", m.opt("id"), "error", json("code", -32601, "message", "Method not found")));
        }
        tell();
    }

    private JSONObject place() {
        JSONArray servers = new JSONArray();
        if (assistant.mcpOverChat)
            servers.put(json("name", "roblox-studio", "command", "/usr/bin/python3",
                    "args", new JSONArray().put("/opt/studio-droid/scripts/studio-mcp.py"), "env", new JSONArray()));
        // What Claude's subagents say, too. It isn't shown: it tells when one may be done (AiHelper).
        return json("cwd", "/root/studio-assistant", "mcpServers", servers, "_meta", !"claude".equals(assistant.id) ? null
                : json("claudeCode", json("options", json("forwardSubagentText", true))));
    }

    /** A new conversation (the one on screen goes; the assistant keeps its own copy, see past()). */
    void newSession() {
        resume = null;
        recallContext(null);
        items.clear();
        choices.clear();
        session = null;
        if (process == null) {
            start();
            return;
        }
        set(State.STARTING);
        request("session/new", place(), (r, e) -> opened(r, e, null));
    }

    private void opened(JSONObject r, JSONObject e, String id) {
        if (r == null) {
            if (e.optInt("code") != SIGN_IN_NEEDED) {
                if (goingOn) waitingPrompt = null;
                goingOn = false;
                fail(message(e));
                return;
            }
            JSONObject data = e.optJSONObject("data");
            if (data != null && data.optJSONArray("authMethods") != null) signIns = data.optJSONArray("authMethods");
            prefs(app).edit().remove("models." + assistant.id).apply();   // (maybe another account's next)
            if (id != null) resume = id;
            AiAccounts.lost(app, assistant);
            set(State.SIGN_IN);
            return;
        }
        session = id != null ? id : r.optString("sessionId");
        choices(r);
        // An earlier chat keeps the model it had, unless one was just picked.
        if (id != null && !picked) ready();
        else applyModel(this::ready);
    }

    private void ready() {
        if (signedOut) {
            signInFirst();
            return;
        }
        goingOn = false;
        set(State.READY);
        if (!known && AiAccounts.takes(assistant)) {
            known = true;
            AiAccounts.load(app, java.util.Collections.singletonList(assistant), this::tell);
        }
        askUsage();
        if (waitingPrompt != null) {
            String text = waitingPrompt;
            waitingPrompt = null;
            List<AiFiles.Attached> files = waitingFiles;
            waitingFiles = new ArrayList<>();
            prompt(text, files, waitingVoice);
        }
    }

    private void signInFirst() {
        AiAccounts.lost(app, assistant);
        if (canLoad && !items.isEmpty()) resume = session;
        set(State.SIGN_IN);
    }

    // ---------------------------------------------------------------- the account
    private void askUsage() {
        if (quota) request("quota/status", new JSONObject(), (r, e) -> {
            if (r != null) usage(r);
        });
    }

    private void usage(JSONObject status) {
        AiAccounts.usage(app, assistant, status);
        if (state == State.READY) moveEarly();
    }

    /** If the user wants that: to another account before this one's limit ends the work, between two messages. */
    private void moveEarly() {
        AiAccounts.Account now = AiAccounts.current(assistant);
        if (!AiAccounts.auto(app) || now == null || waitingPrompt != null || !canLoad && !items.isEmpty()) return;
        double used = now.used(System.currentTimeMillis());
        if (used < AiLimits.NEARLY || movedAt > 0 && SystemClock.elapsedRealtime() - movedAt < 5 * 60_000) return;
        AiAccounts.Account to = AiAccounts.next(assistant, used - AiLimits.EMPTIER);
        if (to != null) move(to, false);
    }

    /** The plan of the account in use is used up. */
    private void limited(JSONObject data) {
        items.get(items.size() - 1).limit = true;
        AiAccounts.full(app, assistant, data);
        AiAccounts.Account to = AiAccounts.auto(app) && canLoad ? AiAccounts.next(assistant, 100) : null;
        if (to != null) MAIN.post(() -> {
            if (state == State.READY) move(to, true);
        });
    }

    /** By itself. */
    private void move(AiAccounts.Account to, boolean goOn) {
        movedAt = SystemClock.elapsedRealtime();
        Log.i("StudioDroid", assistant.id + " changes its account" + (goOn ? " at the limit" : " before the limit"));
        changeAccount(goOn, why -> android.widget.Toast.makeText(app, why != null ? why
                : assistant.chatName + " now uses " + to.title(), android.widget.Toast.LENGTH_LONG).show(), "switch", assistant.binary, to.id);
    }

    boolean canGoOn() {
        return canLoad && !items.isEmpty();
    }

    boolean changing() {
        return changing;
    }

    /**
     * ai-accounts.py ARGS while the assistant is stopped: it would write its sign-in back. Then it goes on in the same
     * conversation. GO_ON: also with the work a limit ended. THEN: with what went wrong, or null.
     */
    void changeAccount(boolean goOn, java.util.function.Consumer<String> then, String... args) {
        if (changing) return;
        // (Nothing on screen while it waits for a sign-in: RESUME has it.)
        String in = !items.isEmpty() && canLoad && session != null ? session : resume;
        boolean wasOn = process != null || state != State.OFF || shown;
        Process p = process;
        int terminal = AiAssistantSessions.pid(assistant);
        stop();
        AiAssistantSessions.stop(assistant);
        resume = in;
        changing = true;
        if (wasOn) set(State.STARTING);
        new Thread(() -> {
            try {
                if (p != null) {
                    AiAssistantJobs.kill(p);
                    p.waitFor(10, java.util.concurrent.TimeUnit.SECONDS);
                }
                for (int i = 0; terminal > 0 && i < 50 && new File("/proc/" + terminal).exists(); i++) Thread.sleep(100);
                Thread.sleep(200);   // (what it had started ends a moment later)
            } catch (InterruptedException ignored) {
            }
            JSONObject r = AiAccounts.run(app, args);
            MAIN.post(() -> {
                changing = false;
                String why = AiAccounts.took(app, r);
                if (why == null) prefs(app).edit().remove("models." + assistant.id).apply();
                if (!r.optBoolean("chats", true)) resume = null;   // (an API key's are kept apart)
                if (state == State.STARTING) {
                    state = State.OFF;
                    items.clear();
                    goingOn = goOn && why == null && resume != null && waitingPrompt == null;
                    if (goingOn) {
                        waitingPrompt = "Continue where you left off.";
                        waitingFiles = new ArrayList<>();
                        waitingVoice = false;
                    }
                    start();
                } else {
                    tell();
                }
                then.accept(why);
            });
        }).start();
    }

    boolean takesImages() {
        return images;
    }

    /** Voice messages: the assistant passes sound on, and the model in use can hear. */
    boolean hears() {
        return audio && AiModels.hears(assistant.id, modelNow());
    }

    interface Past {
        void on(List<AiChatHistory.Entry> chats);
    }

    /** What the conversation is called: how it began. */
    String title() {
        for (Item i : items) {
            if (i.kind != Kind.USER) continue;
            String s = i.text.toString().trim().split("\n")[0];
            if (s.isEmpty() && !i.files.isEmpty()) s = i.files.get(0).name;
            return s.length() > 80 ? s.substring(0, 80) + "…" : s;
        }
        return "";
    }

    /** What the user called it, or how it began. */
    String name() {
        String s = session == null ? null : AiChatHistory.name(app, assistant, session);
        return s != null ? s : title();
    }

    /** Something about it changed outside of it. */
    void told() {
        tell();
    }

    boolean canDelete() {
        return process != null && canDelete;
    }

    void delete(String id) {
        request("session/delete", json("sessionId", id), (r, e) -> {
            if (r == null) Log.w("StudioDroid", "assistant chat not deleted: " + message(e));
        });
    }

    boolean has(String id) {
        return id.equals(session);
    }

    /** It can be left for a new one, and found again among the earlier chats. */
    boolean canLeave() {
        return state != State.WORKING && (canLoad || process == null);
    }

    /** An earlier conversation, or the one it is in. */
    void open(String id) {
        if (has(id)) return;
        resume = null;
        cancel();
        if (process != null && state != State.STARTING) {
            load(id);
            return;
        }
        stop();
        items.clear();
        waitingChat = id;
        start();
    }

    void past(Past then) {
        request("session/list", json("cwd", "/root/studio-assistant"), (r, e) -> {
            List<AiChatHistory.Entry> found = new ArrayList<>();
            JSONArray all = r != null ? r.optJSONArray("sessions") : null;
            for (int i = 0; all != null && i < all.length(); i++) {
                JSONObject s = all.optJSONObject(i);
                if (s == null) continue;
                // (OpenCode's name for one nothing was said in: every time the chat opens)
                if (s.optString("title").matches("New session - \\d{4}-.*")) continue;
                long at = 0;
                try {
                    at = java.time.Instant.parse(s.optString("updatedAt")).toEpochMilli();
                } catch (java.time.format.DateTimeParseException ignored) {
                }
                found.add(new AiChatHistory.Entry(assistant, s.optString("sessionId"),
                        s.isNull("title") || s.optString("title").isEmpty() ? "Untitled" : s.optString("title"), at));
            }
            then.on(found);
        });
    }

    void load(String id) {
        items.clear();
        choices.clear();
        session = id;   // (its messages arrive before the answer)
        recallContext(id);
        set(State.STARTING);
        try {
            request("session/load", place().put("sessionId", id), (r, e) -> opened(r, e, id));
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    /** METHOD of signIns; KEY for one that takes an API key. */
    void signIn(JSONObject method, String key) {
        if (key != null && !"codex".equals(assistant.id)) {   // from its environment
            saveKey(key);
            stop();
            start();
            return;
        }
        signingIn = true;
        error = "";
        tell();
        JSONObject params = json("methodId", method.optString("id"));
        if (key != null) params = json("methodId", method.optString("id"), "_meta", json("api-key", json("apiKey", key)));
        request("authenticate", params, (r, e) -> {
            signingIn = false;
            if (r != null) {
                AiAccounts.signedIn(app, assistant);
                String id = resume;
                resume = null;
                if (id != null) load(id);
                else newSession();
            } else {
                error = message(e);
                tell();
            }
        });
    }

    void prompt(String text, List<AiFiles.Attached> files) {
        prompt(text, files, false);
    }

    /** VOICE: spoken, and the answer is too (AiVoiceText). */
    void prompt(String text, List<AiFiles.Attached> files, boolean voice) {
        waitingVoice = voice;
        if (state == State.OFF || state == State.FAILED) {
            waitingPrompt = text;
            waitingFiles = files;
            start();
            return;
        }
        if (state == State.STARTING) {   // (a voice message, spoken meanwhile)
            waitingPrompt = text;
            waitingFiles = files;
            return;
        }
        if (state != State.READY) return;
        Item said = add(Kind.USER);
        said.text.append(text);
        said.files = files;
        said.began = SystemClock.elapsedRealtime();
        retryWhy = null;
        JSONArray parts = new JSONArray();
        if (!text.isEmpty()) parts.put(json("type", "text", "text", text));
        for (AiFiles.Attached f : files) parts.put(f.block(images, audio, embedded));
        if (canLoad) AiChatHistory.used(app, assistant, session, title());
        set(State.WORKING);
        String in = session;
        int n = ++looking;
        // What the user looks at, as they send it. (Not with a command: it has to stay as it is.)
        AiStudioView.now(text.startsWith("/"), view -> MAIN.post(() -> {
            if (n != looking || state != State.WORKING || !in.equals(session)) return;   // (stopped, or another conversation)
            looking++;
            if (!view.isEmpty()) parts.put(aside(view));
            if (AiAvatars.on(app)) parts.put(aside(AiAvatars.promptContext()));
            if (voice) parts.put(aside(AiVoiceText.INSTRUCTIONS));
            sent = true;
            send(in, parts, said, text, files, voice);
            heard = SystemClock.elapsedRealtime();
            if (status != null) MAIN.postDelayed(() -> look(said), LOOK_EVERY);
        }));
        sent = false;
    }

    /** For the assistant only: it isn't the user's words (some make the chat's title of those). */
    private static JSONObject aside(String text) {
        return json("type", "text", "text", text, "annotations", json("audience", new JSONArray().put("assistant")));
    }

    private void send(String in, JSONArray parts, Item said, String text, List<AiFiles.Attached> files, boolean voice) {
        request("session/prompt", json("sessionId", session,
                "prompt", parts), (r, e) -> {
            if (!in.equals(session)) return;   // (another conversation by now)
            worked();
            endedWell = r != null && "end_turn".equals(r.optString("stopReason"));
            for (Item i : items) {
                if (i.kind == Kind.PERMISSION && i.answer == null) answered(i, "Cancelled");
                if (i.kind == Kind.TOOL && !finished(i)) status(i, r == null ? "failed" : "completed");
            }
            if (r == null && e.optInt("code") == SIGN_IN_NEEDED) {
                // Sent again once signed in.
                items.remove(said);
                resume = items.isEmpty() || !canLoad ? null : in;
                waitingPrompt = text;
                waitingFiles = files;
                waitingVoice = voice;
                AiAccounts.lost(app, assistant);
                set(State.SIGN_IN);
                return;
            }
            String why = retryWhy;
            retryWhy = null;
            if (endedWell && why == null) AiAccounts.worked(app, assistant);
            if (r == null && AiRefusal.is(assistant.id, message(e))) {
                AiLog.add(app, assistant.id + " chat", message(e));
                add(Kind.ERROR).text.append(AiRefusal.COPILOT + "\n" + AiRefusal.COPILOT_HELP + "\n" + AiRefusal.COPILOT_SETTINGS);
            } else if (r == null) {
                failed(message(e));
                if (AiLimits.is(e.optInt("code"), message(e))) limited(e.optJSONObject("data"));
            }
            else if (why != null)
                add(Kind.ERROR).text.append(assistant.chatName).append(" got no answer from this model: ").append(why)
                        .append("\nYou can pick another model.");
            else if ("max_tokens".equals(r.optString("stopReason")) || "max_turn_requests".equals(r.optString("stopReason")))
                add(Kind.ERROR).text.append("It stopped at its limit. Send “continue” to go on.");
            else if ("refusal".equals(r.optString("stopReason")))
                add(Kind.ERROR).text.append(assistant.chatName + " declined to answer this.");
            set(State.READY);
            moveEarly();
        });
    }

    /** Claude says why it stops (a used up limit) as its answer and as the error: shown once, as the error. */
    private void failed(String why) {
        Item last = items.isEmpty() ? null : items.get(items.size() - 1);
        if (last != null && last.kind == Kind.AGENT) {
            String rest = AiSteps.before(last.text.toString(), why);
            if (rest.isEmpty()) items.remove(last);
            else if (rest.length() < last.text.length()) {
                last.text.setLength(rest.length());
                last.revision++;
            }
        }
        add(Kind.ERROR).text.append(why);
    }

    void cancel() {
        if (state != State.WORKING) return;
        for (Item i : items) if (i.kind == Kind.USER && i.began > 0 && i.ended == 0) i.stopped = true;
        if (!sent) {   // (not on its way yet)
            looking++;
            worked();
            endedWell = false;
            set(State.READY);
            return;
        }
        for (Item i : items) {
            if (i.kind != Kind.PERMISSION || i.answer != null) continue;
            send(json("id", i.request, "result", json("outcome", json("outcome", "cancelled"))));
            answered(i, "Cancelled");
        }
        send(json("method", "session/cancel", "params", json("sessionId", session)));
        tell();
    }

    // ---------------------------------------------------------------- what the assistant says
    /** The last one is over, if it was a thought. */
    private void thought() {
        Item last = items.isEmpty() ? null : items.get(items.size() - 1);
        if (last != null && last.kind == Kind.THOUGHT && last.began > 0 && last.ended == 0) last.ended = SystemClock.elapsedRealtime();
    }

    private void worked() {
        thought();
        for (Item i : items) if (i.kind == Kind.USER && i.began > 0 && i.ended == 0) i.ended = SystemClock.elapsedRealtime();
    }

    private Item add(Kind kind) {
        thought();
        Item i = new Item(kind);
        if (state == State.WORKING) i.began = SystemClock.elapsedRealtime();
        items.add(i);
        return i;
    }

    private void append(Kind kind, JSONObject u) {
        JSONObject c = u.optJSONObject("content");
        String text = c == null ? "" : c.optString("text");
        if (text.isEmpty()) return;
        Item last = items.isEmpty() ? null : items.get(items.size() - 1);
        Item i = last != null && last.kind == kind ? last : add(kind);
        String message = "claude".equals(assistant.id) && kind == Kind.AGENT ? u.optString("messageId") : "";
        // (While its subagents work it says a few things, one after another.)
        if (!message.equals(i.message) && !i.message.isEmpty() && !message.isEmpty()) i.text.append("\n\n");
        i.message = message;
        i.text.append(text);
        if (kind == Kind.USER && AiVoiceText.whole(i.text.toString())) {   // (an earlier chat: what went with the words)
            String asked = AiVoiceText.asked(i.text.toString());
            i.text.setLength(0);
            i.text.append(asked);
        }
        i.revision++;
    }

    /** OpenCode 1 doesn't say in the chat why nothing comes: looked up for as long as it is quiet. */
    private void look(Item said) {
        AiOpenCodeStatus now = status;
        String in = session;
        if (now == null || in == null || state != State.WORKING || said.ended != 0) return;
        if (SystemClock.elapsedRealtime() - heard < LOOK_EVERY) {
            MAIN.postDelayed(() -> look(said), LOOK_EVERY);
            return;
        }
        new Thread(() -> {
            JSONObject s = now.of(in);
            MAIN.post(() -> {
                if (now != status || !in.equals(session) || state != State.WORKING || said.ended != 0) return;
                if ("retry".equals(s.optString("type"))) {
                    retry(s.optString("message"), s.optLong("next"));
                    helpersRefused = s.optBoolean("helper");
                } else if ("busy".equals(s.optString("type"))) {
                    retryAt = 0;
                    if (helpersRefused) retryWhy = null;
                    helpersRefused = false;
                }
                tell();
                MAIN.postDelayed(() -> look(said), LOOK_EVERY);
            });
        }).start();
    }

    /** The model's maker refused (a free model's limit) or failed, and is asked again at NEXT (ms since 1970). */
    private void retry(String why, long next) {
        retryWhy = why.trim().isEmpty() ? "Something went wrong" : cut(why.trim());
        retryAt = SystemClock.elapsedRealtime() + Math.max(0, next - System.currentTimeMillis());
    }

    /** OpenCode 2 does say it. */
    private void retry(JSONObject u) {
        JSONObject meta = u.optJSONObject("_meta");
        if (meta == null || !meta.has("opencode/retry") || state != State.WORKING) return;
        retryAt = 0;
        JSONObject r = meta.optJSONObject("opencode/retry");
        if (r == null) return;   // (asking now: how that goes comes next)
        JSONObject e = r.optJSONObject("error");
        String why = e == null ? "" : e.optString("message");
        retry(why, 0);
        try {
            retry(why, java.time.Instant.parse(r.optString("nextRetryAt")).toEpochMilli());
        } catch (java.time.format.DateTimeParseException x) {
            Log.w("StudioDroid", "assistant chat: " + x.getMessage());
        }
    }

    private void update(JSONObject u) {
        String what = u.optString("sessionUpdate");
        heard = SystemClock.elapsedRealtime();
        if (what.startsWith("agent_") || what.startsWith("tool_call")) retryWhy = null;   // (it answers again)
        String from = what.endsWith("_chunk") ? claude(u).optString("parentToolUseId") : "";
        if (!from.isEmpty()) {   // (what a subagent says is for the one that asked it)
            helped(from, "agent_message_chunk".equals(what) ? AiHelper.SAYS : AiHelper.WORKS);
            return;
        }
        switch (what) {
            case "session_info_update": retry(u); break;
            case "user_message_chunk":
                // Also sent back while a prompt runs, by some: that one is already there.
                if (state != State.WORKING) append(Kind.USER, u);
                break;
            case "agent_message_chunk":
                // (Pi begins by listing its version and extensions)
                if (!title().isEmpty()) append(Kind.AGENT, u);
                break;
            case "agent_thought_chunk": append(Kind.THOUGHT, u); break;
            case "tool_call":
            case "tool_call_update": tool(u); break;
            case "plan": {
                Item plan = null;
                for (int i = items.size() - 1; i >= 0 && items.get(i).kind != Kind.USER; i--)
                    if (items.get(i).kind == Kind.PLAN) plan = items.get(i);
                if (plan == null) plan = add(Kind.PLAN);
                plan.text.setLength(0);
                JSONArray all = u.optJSONArray("entries");
                for (int i = 0; all != null && i < all.length(); i++) {
                    JSONObject e = all.optJSONObject(i);
                    if (e == null) continue;
                    String s = e.optString("status");
                    plan.text.append(plan.text.length() > 0 ? "\n" : "")
                            .append("completed".equals(s) ? "✓  " : "in_progress".equals(s) ? "→  " : "○  ").append(e.optString("content"));
                }
                plan.revision++;
                break;
            }
            case "current_mode_update":
                for (Choice c : choices)
                    if ("session/set_mode".equals(c.method)) c.current = u.optString("currentModeId");
                break;
            case "config_option_update": choices(u); break;
            case "usage_update":
                if (u.optInt("size") <= 0) break;
                contextUsed = u.optInt("used");
                contextSize = u.optInt("size");
                contextModel = modelNow();
                keepContext();
                break;
            case "available_commands_update": {
                commands.clear();
                JSONArray all = u.optJSONArray("availableCommands");
                for (int i = 0; all != null && i < all.length(); i++) {
                    JSONObject c = all.optJSONObject(i);
                    if (c != null) commands.add(c.optString("name").replaceFirst("^/", ""));
                }
                break;
            }
            default:
        }
    }

    // ---------------------------------------------------------------- how full its context is
    /** What the model holds; 0: not known (yet), or another model was picked since. */
    int contextSize() {
        return contextSize > 0 && java.util.Objects.equals(contextModel, modelNow()) ? contextSize : 0;
    }

    int contextUsed() {
        return contextUsed;
    }

    /** Where it compacts, in tokens; 0: not known. */
    int compactsAt() {
        int[] limits = "opencode".equals(assistant.id) && contextModel != null
                ? AiOpenCodeLimits.of(app, contextModel, this::tell) : new int[2];
        return AiContext.compactsAt(assistant.id, contextUsed, contextSize, limits[0], limits[1]);
    }

    /** To send for it to compact now; null: it can't, or not at the moment. */
    String compactCommand() {
        if (state != State.READY || items.isEmpty()) return null;
        for (String c : new String[] {"compact", "compress"}) if (commands.contains(c)) return "/" + c;
        return "opencode".equals(assistant.id) ? "/compact" : null;   // (it has it, but doesn't list it)
    }

    /** Most only report it after an answer, not when an earlier chat is opened again. */
    private void keepContext() {
        try {
            JSONObject all = new JSONObject(prefs(app).getString("context", "{}"));
            all.remove(session);   // (last again)
            all.put(session, json("used", contextUsed, "size", contextSize, "model", contextModel));
            while (all.length() > 40) all.remove(all.keys().next());
            prefs(app).edit().putString("context", all.toString()).apply();
        } catch (JSONException e) {
            prefs(app).edit().remove("context").apply();
        }
    }

    private void recallContext(String id) {
        contextUsed = contextSize = 0;
        contextModel = null;
        if (id == null) return;
        try {
            JSONObject o = new JSONObject(prefs(app).getString("context", "{}")).optJSONObject(id);
            if (o == null) return;
            contextUsed = o.optInt("used");
            contextSize = o.optInt("size");
            contextModel = o.has("model") ? o.optString("model") : null;
        } catch (JSONException ignored) {
        }
    }

    private Item toolItem(JSONObject call) {
        String id = call.optString("toolCallId");
        for (int i = items.size() - 1; i >= 0; i--)
            if (items.get(i).kind == Kind.TOOL && id.equals(items.get(i).id)) return items.get(i);
        Item item = add(Kind.TOOL);
        item.id = id;
        item.status = "pending";
        return item;
    }

    private void tool(JSONObject call) {
        Item i = toolItem(call);
        if (!call.isNull("title") && !call.optString("title").isEmpty()) {
            i.text.setLength(0);
            i.text.append(title(call.optString("title")));
        }
        if (!call.isNull("kind") && !call.optString("kind").isEmpty()) i.tool = call.optString("kind");
        if (!call.isNull("status")) i.status = call.optString("status", i.status);
        JSONObject claude = claude(call), did = claude.optJSONObject("toolResponse"), given = call.optJSONObject("rawInput");
        if (!claude.optString("parentToolUseId").isEmpty()) i.parent = claude.optString("parentToolUseId");
        if (!i.parent.isEmpty()) helped(i.parent, AiHelper.lasts(claude.optString("toolName")));
        if (AiHelper.starts(claude.optString("toolName"), given != null && given.has("subagent_type"))) {
            String what = given == null ? "" : given.optString("description");
            if (!what.isEmpty() || i.helper == null) i.helper = what.isEmpty() ? "Helping" : what;
        }
        if (i.helper != null && did != null && did.optBoolean("isAsync")) {
            i.background = true;
            i.until = SystemClock.elapsedRealtime() + AiHelper.WORKS;
        }
        // (OpenCode asks for permission with an empty one, after it has sent the real one)
        String input = input(call.opt("rawInput"));
        if (!input.isEmpty()) i.input = input;
        StringBuilder out = new StringBuilder();
        JSONArray content = call.optJSONArray("content");
        for (int n = 0; content != null && n < content.length(); n++) {
            JSONObject c = content.optJSONObject(n);
            if (c == null) continue;
            if ("diff".equals(c.optString("type"))) {
                out.append(c.optString("path")).append('\n').append(c.optString("newText")).append('\n');
            } else if (c.optJSONObject("content") != null) {
                JSONObject b = c.optJSONObject("content");
                if ("image".equals(b.optString("type"))) i.image = image(b.optString("data"));
                else out.append(b.optString("text")).append('\n');
            }
        }
        if (out.length() == 0 && call.opt("rawOutput") instanceof String) out.append(call.optString("rawOutput"));
        if (out.length() > 0) i.output = cut(out.toString().trim());
        i.revision++;
    }

    /** Studio's tools by their own name: every assistant writes them differently ("mcp__roblox-studio__execute_luau"). */
    static String title(String s) {
        Matcher m = STUDIO_TOOL.matcher(s);
        return m.matches() ? AiSteps.STUDIO + m.group(1).replace('_', ' ') : s;
    }

    /** What a tool was given: the code or command as it is, anything else as JSON. */
    private static String input(Object raw) {
        if (!(raw instanceof JSONObject)) return raw instanceof String ? cut((String) raw) : "";
        JSONObject o = (JSONObject) raw;
        JSONObject inner = o.optJSONObject("arguments");   // (Codex: the server and tool around them)
        if (inner != null) o = inner;
        for (String key : new String[] {"code", "command"})
            if (o.opt(key) instanceof String) return cut(o.optString(key));
        try {
            return o.length() == 0 ? "" : cut(o.toString(2).replace("\\/", "/"));
        } catch (JSONException e) {
            return "";
        }
    }

    private static String cut(String s) {
        return s.length() > MAX_DETAIL ? s.substring(0, MAX_DETAIL) + "\n…" : s;
    }

    private static Bitmap image(String data) {
        try {
            byte[] b = Base64.decode(data, Base64.DEFAULT);
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(b, 0, b.length, o);
            o.inSampleSize = 1;
            while (o.outWidth / o.inSampleSize > 1200) o.inSampleSize *= 2;
            o.inJustDecodeBounds = false;
            return BitmapFactory.decodeByteArray(b, 0, b.length, o);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static void status(Item i, String s) {
        i.status = s;
        i.revision++;
    }

    private void permission(Object id, JSONObject params) {
        JSONObject call = params.optJSONObject("toolCall");
        String title = "Continue?", input = "";
        if (call != null) {
            tool(call);
            Item t = toolItem(call);
            title = t.text.length() > 0 ? t.text.toString() : "Use a tool";
            input = t.input;
        }
        Item i = add(Kind.PERMISSION);
        i.text.append(title);
        i.input = input;
        i.request = id;
        i.options = params.optJSONArray("options");
        if (i.options == null) i.options = new JSONArray();
    }

    void answer(Item i, JSONObject option) {
        if (i.answer != null) return;
        send(json("id", i.request, "result", json("outcome",
                json("outcome", "selected", "optionId", option.optString("optionId")))));
        answered(i, option.optString("name"));
        tell();
    }

    private static void answered(Item i, String answer) {
        i.answer = answer;
        i.revision++;
    }

    /** Is it the user's turn to allow something? */
    boolean asking() {
        for (Item i : items) if (i.kind == Kind.PERMISSION && i.answer == null) return true;
        return false;
    }

    // ---------------------------------------------------------------- model, mode, effort
    /** configOptions is the protocol's newer form of modes and models: those only where it doesn't cover them. */
    private void choices(JSONObject r) {
        JSONArray config = r.optJSONArray("configOptions");
        boolean mode = false, model = false;
        if (config != null) {
            choices.removeIf(c -> "session/set_config_option".equals(c.method));
            for (int i = 0; i < config.length(); i++) {
                JSONObject o = config.optJSONObject(i);
                if (o == null || !"select".equals(o.optString("type"))) continue;
                Choice c = new Choice();
                c.method = "session/set_config_option";
                c.id = o.optString("id");
                c.name = o.optString("name");
                c.category = o.optString("category", c.id);
                c.current = o.optString("currentValue");
                values(c, o.optJSONArray("options"), "value");
                if (c.values.isEmpty()) continue;
                choices.add(c);
                mode |= "mode".equals(o.optString("category")) || "mode".equals(c.id);
                model |= "model".equals(o.optString("category")) || "model".equals(c.id);
            }
        }
        JSONObject models = r.optJSONObject("models"), modes = r.optJSONObject("modes");
        if (models != null && !model) {
            Choice c = new Choice();
            c.method = "session/set_model";
            c.name = "Model";
            c.category = "model";
            c.current = models.optString("currentModelId");
            values(c, models.optJSONArray("availableModels"), "modelId");
            if (!c.values.isEmpty()) choices.add(0, c);
        }
        if (modes != null && !mode) {
            Choice c = new Choice();
            c.method = "session/set_mode";
            c.name = "Mode";
            c.current = modes.optString("currentModeId");
            values(c, modes.optJSONArray("availableModes"), "id");
            // (Pi has its thinking levels in both)
            boolean twice = false;
            for (Choice other : choices) twice |= other.values.equals(c.values);
            if (!c.values.isEmpty() && !twice) choices.add(c);
        }
        Choice now = model();
        if (now != null) prefs(app).edit().putString("models." + assistant.id, json("values", new JSONArray(now.values),
                "names", new JSONArray(now.names), "notes", new JSONArray(now.notes)).toString()).apply();
    }

    private static void values(Choice c, JSONArray all, String key) {
        for (int i = 0; all != null && i < all.length(); i++) {
            JSONObject o = all.optJSONObject(i);
            if (o == null) continue;
            if (o.optJSONArray("options") != null) {   // (a group)
                values(c, o.optJSONArray("options"), key);
                continue;
            }
            c.values.add(o.optString(key));
            c.names.add(o.optString("name", o.optString(key)));
            c.notes.add(o.isNull("description") ? "" : o.optString("description"));
        }
    }

    void choose(Choice c, String value) {
        choose(c, value, () -> {});
    }

    private void choose(Choice c, String value, Runnable then) {
        String before = c.current, in = session;
        c.current = value;
        JSONObject params = "session/set_mode".equals(c.method) ? json("sessionId", session, "modeId", value)
                : "session/set_model".equals(c.method) ? json("sessionId", session, "modelId", value)
                : json("sessionId", session, "configId", c.id, "value", value);
        request(c.method, params, (r, e) -> {
            if (in == null || !in.equals(session)) return;
            if (r != null) {
                choices(r);
            } else {
                c.current = before;
                if (c == model()) prefs(app).edit().remove("model." + assistant.id).apply();
                add(Kind.ERROR).text.append(message(e));
            }
            then.run();
            tell();
        });
        tell();
    }

    static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences("ai_assistants", Context.MODE_PRIVATE);
    }

    Choice model() {
        for (Choice c : choices) if ("model".equals(c.category)) return c;
        return null;
    }

    Choice effort() {
        for (Choice c : choices) if ("thought_level".equals(c.category) && c.values.size() > 1) return c;
        return null;
    }

    /** What it offers, or did when it last ran; null: not known yet. */
    List<AiModels.Model> models() {
        Choice c = model();
        if (c != null) return AiModels.of(c.values, c.names, c.notes);
        String saved = prefs(app).getString("models." + assistant.id, null);
        if (saved == null) return null;
        try {
            JSONObject o = new JSONObject(saved);
            return AiModels.of(strings(o.getJSONArray("values")), strings(o.getJSONArray("names")), strings(o.getJSONArray("notes")));
        } catch (JSONException e) {
            return null;
        }
    }

    private static List<String> strings(JSONArray a) {
        List<String> l = new ArrayList<>();
        for (int i = 0; i < a.length(); i++) l.add(a.optString(i));
        return l;
    }

    /** The value of the model in use, or the one it will start with; null: its own default. */
    String modelNow() {
        Choice c = model();
        return c != null && !picked ? c.current : prefs(app).getString("model." + assistant.id, null);
    }

    /** This model from now on, in new chats too. */
    void pickModel(String value) {
        prefs(app).edit().putString("model." + assistant.id, value).apply();
        picked = true;
        if (state == State.READY || state == State.WORKING) applyModel(() -> {});
        else tell();
    }

    void pickEffort(String value) {
        prefs(app).edit().putString("effort." + assistant.id, value).apply();
        Choice c = effort();
        if (c != null && !value.equals(c.current)) choose(c, value);
    }

    /** The model, then the effort: a model has its own levels and starts at its own default. */
    private void applyModel(Runnable then) {
        picked = false;
        Runnable effort = () -> apply(effort(), "effort.", then);
        apply(model(), "model.", effort);
    }

    private void apply(Choice c, String key, Runnable then) {
        String v = prefs(app).getString(key + assistant.id, null);
        if (c == null || v == null || v.equals(c.current) || !c.values.contains(v)) then.run();
        else choose(c, v, then);
    }

    // ---------------------------------------------------------------- JSON
    private static JSONObject json(Object... pairs) {
        JSONObject o = new JSONObject();
        try {
            for (int i = 0; i < pairs.length; i += 2) o.put((String) pairs[i], pairs[i + 1]);
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
        return o;
    }

    private static String message(JSONObject e) {
        String m = e.optString("message", "Something went wrong");
        Object data = e.opt("data");
        if (data instanceof JSONObject) {
            JSONObject d = (JSONObject) data;
            String more = d.optString("details", d.optString("message"));
            if (!more.isEmpty() && !m.contains(more)) m += "\n" + more;
        } else if (data instanceof String && !m.contains((String) data)) {
            m += "\n" + data;
        }
        return cut(m);
    }
}
