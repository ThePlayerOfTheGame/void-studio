package player.studiodroid.settings;

import android.util.Base64;
import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.Proxy;
import java.net.ServerSocket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;

/**
 * What OpenCode 1 is doing, from the server it runs for itself on this device. (While a model's maker refuses, it waits
 * and asks again without a word in the chat.) Other apps could reach the server too, so it gets a password.
 */
final class AiOpenCodeStatus {
    private final int port;
    private final String password, login;

    private AiOpenCodeStatus(int port, String password) {
        this.port = port;
        this.password = password;
        login = "Basic " + Base64.encodeToString(("opencode:" + password).getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
    }

    /** For an OpenCode about to start. */
    static AiOpenCodeStatus next() throws IOException {
        int port;
        try (ServerSocket s = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            port = s.getLocalPort();
        }
        byte[] b = new byte[24];
        new SecureRandom().nextBytes(b);
        return new AiOpenCodeStatus(port, Base64.encodeToString(b, Base64.NO_WRAP | Base64.URL_SAFE));
    }

    /** What assistants.sh is given; the password goes in first thing (the process list ends up in debug logs). */
    String port() {
        return String.valueOf(port);
    }

    void started(Process p) throws IOException {
        p.getOutputStream().write((password + "\n").getBytes(StandardCharsets.UTF_8));
        p.getOutputStream().flush();
    }

    /** {"type": "busy"} or {"type": "retry", "message", "next"}, with "helper" when only its subagents are refused, all
     *  of them; empty: not known. */
    JSONObject of(String session) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL("http://127.0.0.1:" + port + "/session/status?directory=/root/studio-assistant")
                    .openConnection(Proxy.NO_PROXY);
            c.setConnectTimeout(2000);
            c.setReadTimeout(4000);
            c.setRequestProperty("Authorization", login);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try (InputStream in = c.getInputStream()) {
                byte[] buf = new byte[4096];
                for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
            }
            JSONObject all = new JSONObject(out.toString("UTF-8")), s = all.optJSONObject(session), refused = null;
            if (s == null) return new JSONObject();
            for (java.util.Iterator<String> i = all.keys(); i.hasNext(); ) {
                String id = i.next();
                JSONObject o = all.optJSONObject(id);
                if (id.equals(session) || o == null || "idle".equals(o.optString("type"))) continue;
                if (!"retry".equals(o.optString("type"))) return s;
                refused = o;
            }
            return refused != null && "busy".equals(s.optString("type")) ? refused.put("helper", true) : s;
        } catch (IOException | JSONException e) {
            Log.w("StudioDroid", "opencode status: " + e.getMessage());
            return new JSONObject();
        } finally {
            if (c != null) c.disconnect();
        }
    }
}
