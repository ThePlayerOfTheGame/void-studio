package player.studiodroid.settings;

import android.content.Context;
import android.os.SystemClock;

import com.termux.terminal.TerminalSession;
import com.termux.terminal.TerminalSessionClient;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.IntUnaryOperator;

import player.studiodroid.runtime.Runtime;

/** The assistants that are running, each on its own terminal. They go on while the user is back in Studio. */
final class AiAssistantSessions {
    private static final Map<String, TerminalSession> SESSIONS = new HashMap<>();
    private static final String LOGIN = " login";

    private static Context app;
    /** On the screen. */
    private static TerminalSession shown;
    /** What was on the others, and since when (uptime). */
    private static final Map<TerminalSession, String> WAS = new HashMap<>();
    private static final Map<TerminalSession, Long> SINCE = new HashMap<>();

    private AiAssistantSessions() {}

    static void shown(TerminalSession s, boolean on) {
        if (on) shown = s;
        else if (shown == s) shown = null;
        WAS.remove(s);
        if (!on) AiChat.watch();
    }

    /** To make room now: all that aren't on the screen, but A's. */
    static void unloadAllBut(AiAssistantCatalog.Assistant a) {
        for (Map.Entry<String, TerminalSession> e : new ArrayList<>(SESSIONS.entrySet()))
            if (e.getValue() != shown && !e.getKey().endsWith(LOGIN) && (a == null || !e.getKey().equals(a.id))) {
                SESSIONS.remove(e.getKey());
                end(e.getValue());
            }
    }

    /** Ends those on which nothing has moved for as long as UNUSED says, when memory is short. False: there are none. */
    static boolean watch(IntUnaryOperator unused) {
        WAS.keySet().retainAll(SESSIONS.values());
        SINCE.keySet().retainAll(SESSIONS.values());
        boolean any = false;
        long now = SystemClock.elapsedRealtime();
        for (Map.Entry<String, TerminalSession> e : new ArrayList<>(SESSIONS.entrySet())) {
            TerminalSession s = e.getValue();
            String screen = s == shown || e.getKey().endsWith(LOGIN) ? null : screen(s);
            if (screen == null) continue;
            any = true;
            if (!screen.equals(WAS.put(s, screen))) SINCE.put(s, now);
            int low = Runtime.memoryShort(app, 0);
            if (low == 0 || now - SINCE.get(s) <= unused.applyAsInt(low)) continue;
            SESSIONS.remove(e.getKey());
            end(s);
        }
        return any;
    }

    /** What is on it; null: it has ended. */
    private static String screen(TerminalSession s) {
        return s.getEmulator() != null && s.isRunning() ? s.getEmulator().getScreen().getTranscriptText() : null;
    }

    /** With everything it started: the terminal itself only ends the first process. */
    private static void end(TerminalSession s) {
        if (s.getEmulator() == null || !s.isRunning()) return;
        int pid = s.getPid();
        new Thread(() -> AiAssistantJobs.kill(pid)).start();
    }

    static boolean running(AiAssistantCatalog.Assistant a) {
        TerminalSession s = SESSIONS.get(a.id);
        // (Before its view's first layout a session has no process yet; getEmulator() is null until then.)
        return s != null && s.getEmulator() != null && s.isRunning();
    }

    /** 0: it isn't running. */
    static int pid(AiAssistantCatalog.Assistant a) {
        return running(a) ? SESSIONS.get(a.id).getPid() : 0;
    }

    /** The running session, or a new one: its process starts when a TerminalView gives it a size. */
    static TerminalSession open(Context ctx, AiAssistantCatalog.Assistant a, TerminalSessionClient client) {
        TerminalSession s = SESSIONS.get(a.id);
        if (s != null && running(a)) {
            s.updateTerminalSessionClient(client);
            return s;
        }
        s = start(ctx, "run", a, client);
        SESSIONS.put(a.id, s);
        return s;
    }

    /** Its own sign-in, always a new one: the page an earlier one opened may be gone. */
    static TerminalSession login(Context ctx, AiAssistantCatalog.Assistant a, TerminalSessionClient client) {
        TerminalSession old = SESSIONS.get(a.id + LOGIN);
        if (old != null) end(old);
        TerminalSession s = start(ctx, "login", a, client);
        SESSIONS.put(a.id + LOGIN, s);
        return s;
    }

    private static TerminalSession start(Context ctx, String how, AiAssistantCatalog.Assistant a, TerminalSessionClient client) {
        app = ctx.getApplicationContext();
        ProcessBuilder pb = Runtime.script(ctx, false, "assistants.sh", how, a.binary);
        List<String> cmd = pb.command();
        String[] env = pb.environment().entrySet().stream()
                .map(e -> e.getKey() + "=" + e.getValue()).toArray(String[]::new);
        return new TerminalSession(cmd.get(0), ctx.getFilesDir().getAbsolutePath(), cmd.toArray(new String[0]), env,
                4000, client);
    }

    /** Not stopped from here: it ended by itself. */
    static boolean has(TerminalSession s) {
        return SESSIONS.containsValue(s);
    }

    static void stop(AiAssistantCatalog.Assistant a) {
        TerminalSession s = SESSIONS.remove(a.id);
        if (s != null) end(s);
    }
}
