package player.studiodroid.settings;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.function.Consumer;

/** What the user is looking at in Studio (selection, camera, which way "forward" is) with the rules for reading words like
 *  "this" and "here", from fill.py. Goes along with every message, so the assistant need not find out step by step. */
final class AiStudioView {
    private AiStudioView() {}

    /** DONE gets it on another thread; empty without an open place, or SKIPped. */
    static void now(boolean skip, Consumer<String> done) {
        if (skip) {
            done.accept("");
            return;
        }
        new Thread(() -> done.accept(ask()), "studio-view").start();
    }

    private static String ask() {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL("http://127.0.0.1:8791/userview").openConnection();
            c.setConnectTimeout(500);
            c.setReadTimeout(1500);
            if (c.getResponseCode() != 200) return "";
            try (InputStream in = c.getInputStream()) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] b = new byte[4096];
                for (int n; (n = in.read(b)) > 0; ) out.write(b, 0, n);
                return out.toString(StandardCharsets.UTF_8.name());
            }
        } catch (IOException | RuntimeException e) {
            return "";   // (Studio isn't running: the message goes without)
        } finally {
            if (c != null) c.disconnect();
        }
    }
}
