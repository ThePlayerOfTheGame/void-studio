package player.studiodroid.settings;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import player.studiodroid.runtime.Runtime;

/** Why assistants couldn't be installed or stopped, for the debug report (which takes out what is private). */
final class AiLog {
    private static final int MAX = 12_000, MAX_ENTRY = 1500;

    private AiLog() {}

    static synchronized void add(Context ctx, String what, String text) {
        File f = new File(Runtime.rootfs(ctx), "root/.cache/void-studio/assistants.log");
        try {
            Files.createDirectories(f.getParentFile().toPath());
            String old = f.exists() ? new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8) : "";
            String end = text.trim();
            if (end.length() > MAX_ENTRY) end = "..." + end.substring(end.length() - MAX_ENTRY);
            String all = old + System.currentTimeMillis() + " " + what + "\n  " + end.replace("\n", "\n  ") + "\n";
            if (all.length() > MAX) all = all.substring(all.indexOf('\n', all.length() - MAX) + 1);
            Files.write(f.toPath(), all.getBytes(StandardCharsets.UTF_8));
        } catch (IOException | RuntimeException e) {
            Log.w("StudioDroid", "assistants log: " + e);
        }
    }
}
