package player.studiodroid.settings;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import player.studiodroid.runtime.Runtime;
import player.studiodroid.runtime.RuntimeService;

/**
 * Installs and removals, one after another. They belong to the app, not to the screen: closing the screen used to
 * kill XBPS halfway through unpacking Node.js. Everything but the work itself happens on the main thread.
 */
final class AiAssistantJobs {
    private static final int MAX_LOG = 40_000;

    static final class Job {
        final AiAssistantCatalog.Assistant assistant;
        final boolean install;
        String step = "Waiting";
        boolean started;
        /** Why it failed; null while it runs. */
        String error;
        final StringBuilder log = new StringBuilder();
        private volatile Process process;
        private volatile boolean cancelled;

        Job(AiAssistantCatalog.Assistant assistant, boolean install) {
            this.assistant = assistant;
            this.install = install;
        }
    }

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ExecutorService WORK = Executors.newSingleThreadExecutor();
    /** Waiting, running and failed ones, by assistant. A finished one is dropped. */
    private static final Map<String, Job> JOBS = new HashMap<>();
    private static final List<Runnable> LISTENERS = new ArrayList<>();

    private AiAssistantJobs() {}

    static Job of(AiAssistantCatalog.Assistant a) {
        return JOBS.get(a.id);
    }

    static void listen(Runnable r) {
        LISTENERS.add(r);
    }

    static void unlisten(Runnable r) {
        LISTENERS.remove(r);
    }

    private static void changed() {
        for (Runnable r : new ArrayList<>(LISTENERS)) r.run();
    }

    static void start(Context ctx, AiAssistantCatalog.Assistant a, boolean install) {
        Job now = JOBS.get(a.id);
        if (now != null && now.error == null) return;
        Job job = new Job(a, install);
        if (install && Runtime.memoryShort(ctx, AiChat.ONE_MB) > 0) AiChat.unloadAllBut(null);
        JOBS.put(a.id, job);
        changed();
        Context app = ctx.getApplicationContext();
        WORK.execute(() -> run(app, job));
    }

    static void cancel(AiAssistantCatalog.Assistant a) {
        Job job = JOBS.remove(a.id);
        if (job == null) return;
        job.cancelled = true;
        Process p = job.process;
        if (p != null) kill(p);
        changed();
    }

    /**
     * PRoot and everything in it, with SIGKILL. Android's destroy() and destroyForcibly() both send SIGTERM, which
     * PRoot sits out: npm went on and finished the "cancelled" install.
     */
    static void kill(Process p) {
        Matcher m = Pattern.compile("pid=(\\d+)").matcher(p.toString());
        if (!m.find()) {
            p.destroyForcibly();
            return;
        }
        kill(Integer.parseInt(m.group(1)));
    }

    static void kill(int root) {
        Map<Integer, List<Integer>> children = new HashMap<>();
        File[] all = new File("/proc").listFiles((d, n) -> n.matches("\\d+"));
        for (File f : all == null ? new File[0] : all) {
            try {
                // "PID (NAME) STATE PARENT ...": the name can hold spaces and brackets.
                String stat = new String(java.nio.file.Files.readAllBytes(new File(f, "stat").toPath()), StandardCharsets.UTF_8);
                int parent = Integer.parseInt(stat.substring(stat.lastIndexOf(')') + 2).split(" ")[1]);
                children.computeIfAbsent(parent, k -> new ArrayList<>()).add(Integer.parseInt(f.getName()));
            } catch (java.io.IOException | RuntimeException ignored) {
                // (gone meanwhile, or another app's)
            }
        }
        List<Integer> tree = new ArrayList<>();
        tree.add(root);
        for (int i = 0; i < tree.size(); i++) tree.addAll(children.getOrDefault(tree.get(i), new ArrayList<>()));
        for (int pid : tree) android.os.Process.killProcess(pid);
    }

    private static void clean(Context app, AiAssistantCatalog.Assistant a) {
        try {
            List<String> args = new ArrayList<>(Arrays.asList("clean", a.binary));
            args.addAll(Arrays.asList(a.packages));
            Process p = Runtime.script(app, true, "assistants.sh", args.toArray(new String[0])).start();
            p.getOutputStream().close();
            try (java.io.InputStream in = p.getInputStream()) {
                byte[] buf = new byte[1024];
                while (in.read(buf) > 0) { /* drained, so it can't block */ }
            }
            p.waitFor();
        } catch (Exception e) {
            Log.e("StudioDroid", "assistants.sh clean", e);
        }
    }

    private static void run(Context app, Job job) {
        if (job.cancelled) return;
        String[] failure = {null};
        int code = -1;
        try {
            File rootfs = Runtime.rootfs(app);
            RuntimeService.installAssets(app, rootfs);
            List<String> args = new ArrayList<>();
            args.add(job.install ? "install" : "remove");
            if (job.install) args.add(String.valueOf(job.assistant.neededMb()));
            args.add(job.assistant.binary);
            args.addAll(Arrays.asList(job.assistant.packages));
            // Fake root: XBPS refuses to install Node.js without it.
            Process p = Runtime.script(app, true, "assistants.sh", args.toArray(new String[0])).start();
            job.process = p;
            if (job.cancelled) kill(p);
            p.getOutputStream().close();
            try (BufferedReader in = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = in.readLine()) != null) {
                    if (line.startsWith("@fail ")) failure[0] = line.substring(6);
                    String text = line;
                    MAIN.post(() -> output(job, text));
                }
            }
            code = p.waitFor();
        } catch (Exception e) {
            Log.e("StudioDroid", "assistants.sh", e);
            failure[0] = "Couldn't start the installer: " + e.getMessage();
        }
        if (job.cancelled) {
            clean(app, job.assistant);
            MAIN.post(AiAssistantJobs::changed);
            return;
        }
        int exit = code;
        MAIN.post(() -> {
            if (job.cancelled) return;
            if (exit == 0) JOBS.remove(job.assistant.id);
            else {
                job.error = failure[0] != null ? failure[0] : exit == 137
                        ? "Android stopped it, most likely to free memory. Close the open place and other apps, then try again."
                        : "It stopped unexpectedly (exit " + exit + ").";
                AiLog.add(app, job.assistant.id + (job.install ? " install" : " removal"), job.log + "\n" + job.error);
            }
            changed();
        });
    }

    private static void output(Job job, String line) {
        boolean step = line.startsWith("@step ");
        if (step) {
            job.step = line.substring(6);
            job.started = true;
        }
        job.log.append(step || line.startsWith("@fail ") ? line.substring(6) : line).append('\n');
        if (job.log.length() > MAX_LOG) job.log.delete(0, job.log.length() - MAX_LOG);
        if (step && !job.cancelled) changed();
    }
}
