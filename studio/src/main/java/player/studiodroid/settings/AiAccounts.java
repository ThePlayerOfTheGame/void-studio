package player.studiodroid.settings;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import player.studiodroid.runtime.Runtime;
import player.studiodroid.runtime.RuntimeService;

/**
 * The accounts of each assistant, one of them in use. Keeping their sign-ins is ai-accounts.py's; this knows who they
 * are and what their plans still allow. That comes from the assistants themselves while they run, so for an account that
 * isn't in use it is as of the last time it was.
 */
final class AiAccounts {
    static final class Meter {
        final String label;
        final double used;
        /** ms since 1970; 0: not known. */
        final long resets;

        Meter(String label, double used, long resets) {
            this.label = label;
            this.used = used;
            this.resets = resets;
        }

        double used(long now) {
            return resets > 0 && resets <= now ? 0 : used;
        }
    }

    static final class Account implements AiLimits.Account {
        String id, name, email, plan;
        boolean current, ready, skip;
        /** Its sign-in was refused the last time it was in use. */
        boolean lost;
        /** Until when it stays signed in; 0: not known. */
        long until;
        final List<Meter> meters = new ArrayList<>();
        /** It can't be used before, whatever the meters say. */
        long full;

        String title() {
            return !name.isEmpty() ? name : !email.isEmpty() ? email : !plan.isEmpty() ? plan : "Account " + id;
        }

        /** What the title doesn't say. */
        String detail() {
            String s = name.isEmpty() || email.isEmpty() ? "" : email;
            return plan.isEmpty() || plan.equals(title()) ? s : s.isEmpty() ? plan : s + " · " + plan;
        }

        @Override
        public String id() {
            return id;
        }

        @Override
        public boolean usable() {
            return ready && !skip && !signInAgain(System.currentTimeMillis());
        }

        boolean signInAgain(long now) {
            return !ready || lost || until > 0 && until <= now;
        }

        @Override
        public double used(long now) {
            if (full > now) return 100;
            double most = 0;
            for (Meter m : meters) most = Math.max(most, m.used(now));
            return most;
        }
    }

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final String AUTO = "accounts.auto";
    private static final Map<String, List<Account>> KNOWN = new HashMap<>();
    private static final Map<String, String> ERRORS = new HashMap<>();
    /** Said before it was known whose it is. */
    private static final Map<String, JSONObject> EARLY = new HashMap<>();

    private AiAccounts() {}

    /** The others keep several accounts themselves. */
    static boolean takes(AiAssistantCatalog.Assistant a) {
        return !a.id.equals("hermes") && !a.id.equals("omp");
    }

    /** Signing in there is adding providers, in its terminal. */
    static boolean inTerminal(AiAssistantCatalog.Assistant a) {
        return a.id.equals("opencode") || a.id.equals("pi");
    }

    /** Null: not known (yet), or it keeps them itself. */
    static List<Account> of(AiAssistantCatalog.Assistant a) {
        return KNOWN.get(a.id);
    }

    static String error(AiAssistantCatalog.Assistant a) {
        return ERRORS.get(a.id);
    }

    static Account current(AiAssistantCatalog.Assistant a) {
        List<Account> all = of(a);
        if (all != null) for (Account x : all) if (x.current) return x;
        return null;
    }

    /** To go on with instead of the one in use; null: there is none with anything left. */
    static Account next(AiAssistantCatalog.Assistant a, double most) {
        Account now = current(a);
        return of(a) == null ? null : AiLimits.best(of(a), now == null ? "" : now.id, System.currentTimeMillis(), most);
    }

    static boolean auto(Context ctx) {
        return AiChat.prefs(ctx).getBoolean(AUTO, false);
    }

    static void auto(Context ctx, boolean on) {
        AiChat.prefs(ctx).edit().putBoolean(AUTO, on).apply();
    }

    // ---------------------------------------------------------------- what is left
    /** STATUS: the protocol's "quota/status", all of it every time. */
    static void usage(Context ctx, AiAssistantCatalog.Assistant a, JSONObject status) {
        Account now = current(a);
        if (now == null) {
            EARLY.put(a.id, status);
            return;
        }
        JSONArray kept = new JSONArray(), pools = status.optJSONArray("pools");
        for (int i = 0; pools != null && i < pools.length(); i++) {
            JSONObject pool = pools.optJSONObject(i);
            JSONArray meters = pool == null ? null : pool.optJSONArray("meters");
            // (What is paid on top, and a limit of one model's, don't say whether the plan is used up.)
            String id = pool == null ? "" : pool.optString("poolId");
            if (meters == null || !(id.equals("plan") || id.equals("codex") || pools.length() == 1)) continue;
            for (int n = 0; n < meters.length(); n++) {
                JSONObject m = meters.optJSONObject(n);
                if (m == null || m.optDouble("usedPercent", -1) < 0) continue;
                try {
                    kept.put(new JSONObject().put("label", m.optString("label", "Limit")).put("used", m.optDouble("usedPercent"))
                            .put("resets", time(m.optString("resetsAt"))));
                } catch (JSONException e) {
                    throw new IllegalStateException(e);
                }
            }
        }
        if (kept.length() == 0) return;   // (Claude before its first answer)
        keep(ctx, a, now, kept, now.full);
    }

    /** The one in use was refused. DATA: of the error, may be null. */
    static void full(Context ctx, AiAssistantCatalog.Assistant a, JSONObject data) {
        Account now = current(a);
        if (now == null) return;
        long at = data == null ? 0 : time(data.optString("resetsAt")), t = System.currentTimeMillis();
        if (at <= t) for (Meter m : now.meters) if (m.used(t) >= 100) at = Math.max(at, m.resets);
        keep(ctx, a, now, null, at > t ? at : t + AiLimits.UNKNOWN);
    }

    /** The one in use has to be signed in to again. */
    static void lost(Context ctx, AiAssistantCatalog.Assistant a) {
        Account now = current(a);
        if (now == null) return;
        try {
            String was = AiChat.prefs(ctx).getString(key(a, now.id), "{}");
            AiChat.prefs(ctx).edit().putString(key(a, now.id), new JSONObject(was).put("lost", true).toString()).apply();
        } catch (JSONException e) {
            AiChat.prefs(ctx).edit().remove(key(a, now.id)).apply();
        }
        recall(ctx, a, now);
    }

    /** Somebody signed in: whether that is enough shows at the next message. */
    static void signedIn(Context ctx, AiAssistantCatalog.Assistant a) {
        Account now = current(a);
        if (now != null && now.lost) keep(ctx, a, now, null, now.full);
    }

    /** It answered. */
    static void worked(Context ctx, AiAssistantCatalog.Assistant a) {
        Account now = current(a);
        if (now != null && (now.full > 0 || now.lost)) keep(ctx, a, now, null, 0);
    }

    private static long time(String iso) {
        try {
            return java.time.OffsetDateTime.parse(iso).toInstant().toEpochMilli();
        } catch (java.time.format.DateTimeParseException e) {
            return 0;
        }
    }

    /** What is only said to someone signed in. METERS null: as they were. */
    private static void keep(Context ctx, AiAssistantCatalog.Assistant a, Account x, JSONArray meters, long full) {
        try {
            JSONObject o = new JSONObject(AiChat.prefs(ctx).getString(key(a, x.id), "{}"));
            if (meters != null) o.put("meters", meters);
            o.put("full", full).remove("lost");
            AiChat.prefs(ctx).edit().putString(key(a, x.id), o.toString()).apply();
        } catch (JSONException e) {
            AiChat.prefs(ctx).edit().remove(key(a, x.id)).apply();
        }
        recall(ctx, a, x);
    }

    private static String key(AiAssistantCatalog.Assistant a, String id) {
        return "usage." + a.id + "." + id;
    }

    private static void recall(Context ctx, AiAssistantCatalog.Assistant a, Account x) {
        x.meters.clear();
        x.full = 0;
        x.lost = false;
        try {
            JSONObject o = new JSONObject(AiChat.prefs(ctx).getString(key(a, x.id), "{}"));
            x.full = o.optLong("full");
            x.lost = o.optBoolean("lost");
            JSONArray all = o.optJSONArray("meters");
            for (int i = 0; all != null && i < all.length(); i++) {
                JSONObject m = all.getJSONObject(i);
                x.meters.add(new Meter(m.optString("label"), m.optDouble("used"), m.optLong("resets")));
            }
        } catch (JSONException ignored) {
        }
    }

    // ---------------------------------------------------------------- ai-accounts.py
    /** THEN: on the main thread, once it is known who they are. */
    static void load(Context ctx, List<AiAssistantCatalog.Assistant> which, Runnable then) {
        List<String> args = new ArrayList<>();
        args.add("list");
        for (AiAssistantCatalog.Assistant a : which) if (takes(a)) args.add(a.binary);
        ask(ctx, r -> then.run(), args.toArray(new String[0]));
    }

    /** For what doesn't touch a sign-in that is in use. THEN: with what went wrong, or null. */
    static void ask(Context ctx, Consumer<String> then, String... args) {
        new Thread(() -> {
            JSONObject r = run(ctx, args);
            MAIN.post(() -> then.accept(took(ctx, r)));
        }).start();
    }

    /** What went wrong, or null. */
    static String took(Context ctx, JSONObject r) {
        if (r.has("error")) return r.optString("error");
        for (AiAssistantCatalog.Assistant a : AiAssistantCatalog.ALL) {
            JSONObject o = r.optJSONObject(a.binary);
            if (o == null) continue;
            KNOWN.remove(a.id);
            ERRORS.remove(a.id);
            if (o.has("error")) ERRORS.put(a.id, o.optString("error"));
            JSONArray all = o.optJSONArray("accounts");
            if (all == null) continue;
            List<Account> found = new ArrayList<>();
            for (int i = 0; i < all.length(); i++) {
                JSONObject j = all.optJSONObject(i);
                Account x = new Account();
                x.id = j.optString("id");
                x.name = j.optString("name");
                x.email = j.optString("email");
                x.plan = j.optString("plan");
                x.current = j.optBoolean("current");
                x.ready = j.optBoolean("ready");
                x.skip = j.optBoolean("skip");
                x.until = j.optLong("until");
                recall(ctx, a, x);
                found.add(x);
            }
            KNOWN.put(a.id, found);
            JSONObject early = current(a) == null ? null : EARLY.remove(a.id);
            if (early != null) usage(ctx, a, early);
        }
        return null;
    }

    /** Not on the main thread. */
    static synchronized JSONObject run(Context ctx, String... args) {
        Process p = null;
        try {
            File rootfs = Runtime.rootfs(ctx), store = new File(ctx.getFilesDir(), "ai-accounts"), there = new File(rootfs, "mnt/ai-accounts");
            RuntimeService.installAssets(ctx, rootfs);
            //noinspection ResultOfMethodCallIgnored
            store.mkdirs();
            android.system.Os.chmod(store.getPath(), 0700);
            //noinspection ResultOfMethodCallIgnored
            there.mkdirs();
            List<String> all = new ArrayList<>(Arrays.asList(args));
            all.add(0, "accounts");
            ProcessBuilder pb = Runtime.script(ctx, false, "assistants.sh", all.toArray(new String[0]));
            // Outside of what the assistants see: they can read and run whatever is in theirs.
            List<String> cmd = pb.command();
            cmd.addAll(cmd.indexOf("/usr/bin/env"), Arrays.asList("-b", store.getPath() + ":/mnt/ai-accounts"));
            Process running = p = pb.start();
            p.getOutputStream().close();
            new Thread(() -> {
                try {   // (for a PRoot that hangs)
                    if (!running.waitFor(30, TimeUnit.SECONDS)) AiAssistantJobs.kill(running);
                } catch (InterruptedException ignored) {
                }
            }).start();
            JSONObject found = null;
            StringBuilder said = new StringBuilder();
            try (BufferedReader in = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                for (String line; (line = in.readLine()) != null; ) {
                    if (line.startsWith("{")) found = new JSONObject(line);
                    else said.append(line).append('\n');
                }
            }
            if (found != null) return found;
            Log.w("StudioDroid", "ai-accounts.py: " + said);
        } catch (IOException | JSONException | android.system.ErrnoException e) {
            Log.e("StudioDroid", "ai accounts", e);
            if (p != null) AiAssistantJobs.kill(p);
        }
        try {
            return new JSONObject().put("error", "That didn't work. Try again.");
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }
}
