package player.studiodroid.runtime;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;

/**
 * Receives roblox-studio: and roblox-studio-auth: links: Android offers Void Studio for them, as Windows offers
 * Studio. "Edit in Studio" links (launchmode:edit) open the place like the place picker does; others (the
 * sign-in's roblox-studio-auth: return) are passed to Studio, and the Studio window is shown.
 */
public class LinkActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Uri uri = getIntent().getData();
        String link = uri != null ? uri.toString() : null;
        if (link != null && !RuntimeService.ready(this)) {
            // Not set up yet: the home screen, which finishes setup.
            startActivity(new Intent(this, player.studiodroid.home.HomeActivity.class));
            finish();
            return;
        }
        if (link != null && isEditLink(link)) {
            openPlace(link);
            finish();
            return;
        }
        if (link != null)
            startForegroundService(new Intent(this, RuntimeService.class)
                    .setAction(RuntimeService.ACTION_LINK).putExtra("uri", link));
        startActivity(new Intent(this, com.termux.x11.MainActivity.class));
        finish();
    }

    /** "Edit in Studio" from Roblox's website or another app: roblox-studio:1+launchmode:edit+task:EditPlace+... */
    static boolean isEditLink(String link) {
        String l = link.toLowerCase(java.util.Locale.US);
        return l.startsWith("roblox-studio:") && (l.contains("launchmode:edit") || l.contains("task:editplace"));
    }

    /** The place opened as the app's place picker opens one (PlacesActivity.open): the loading cover, the current
     *  place closed first, Studio started when it isn't running. */
    private void openPlace(String link) {
        if (Runtime.offlineMode(this)) {
            android.widget.Toast.makeText(this, "Offline mode only opens local files. Go online to edit this place.",
                    android.widget.Toast.LENGTH_LONG).show();
            startActivity(new Intent(this, player.studiodroid.places.PlacesActivity.class));
            return;
        }
        if (!player.studiodroid.overlay.MobileOverlay.credentialsPresent(this)) {
            player.studiodroid.overlay.MobileOverlay.beginSignIn(this);
            startActivity(new Intent(this, com.termux.x11.MainActivity.class));
            return;
        }
        final String name = "Roblox place";   // until its experience's name is known (nameFor)
        player.studiodroid.overlay.MobileOverlay.beginPlace();
        player.studiodroid.overlay.MobileOverlay.keepAwake(this, 10 * 60_000);
        player.studiodroid.overlay.MobileOverlay.setMobileMode(this, true);
        player.studiodroid.overlay.MobileOverlay.ensureMobileModeFile(this);
        player.studiodroid.overlay.MobileOverlay.opening = name;
        player.studiodroid.overlay.MobileOverlay.placeName = name;
        startForegroundService(new Intent(this, RuntimeService.class).setAction(RuntimeService.ACTION_OPEN)
                .putExtra("target", link)
                .putExtra("desktop", false)
                .putExtra("name", name));
        startActivity(new Intent(this, com.termux.x11.MainActivity.class).addFlags(
                Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_SINGLE_TOP));
        android.content.Context app = getApplicationContext();
        new Thread(() -> {
            String real = nameFor(app, link);
            if (real != null && name.equals(player.studiodroid.overlay.MobileOverlay.opening)) {
                player.studiodroid.overlay.MobileOverlay.opening = real;
                player.studiodroid.overlay.MobileOverlay.placeName = real;
            }
        }, "link place name").start();
    }

    /** The experience's name for the cover and title (a private one's only signed in: places.py settings), or null. */
    static String nameFor(android.content.Context ctx, String link) {
        try {
            java.util.regex.Matcher u = java.util.regex.Pattern.compile("universeId:(\\d+)", java.util.regex.Pattern.CASE_INSENSITIVE).matcher(link);
            java.util.regex.Matcher p = java.util.regex.Pattern.compile("placeId:(\\d+)", java.util.regex.Pattern.CASE_INSENSITIVE).matcher(link);
            String universe = u.find() ? u.group(1) : null;
            if ((universe == null || universe.equals("0")) && p.find()) {
                java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(
                        "https://apis.roblox.com/universes/v1/places/" + p.group(1) + "/universe").openConnection();
                c.setConnectTimeout(8000);
                c.setReadTimeout(8000);
                try (java.io.InputStream in = c.getInputStream()) {
                    universe = String.valueOf(new org.json.JSONObject(new String(readAll(in), "UTF-8")).optLong("universeId"));
                }
            }
            if (universe == null || universe.equals("0"))
                return null;
            Process proc = Runtime.script(ctx, false, "places.sh", "settings", universe).redirectErrorStream(false).start();
            byte[] out;
            try (java.io.InputStream in = proc.getInputStream()) {
                out = readAll(in);
            }
            proc.waitFor();
            String text = new String(out, "UTF-8").trim();
            String name = new org.json.JSONObject(text.substring(text.lastIndexOf('\n') + 1)).optString("name", "");
            return name.isEmpty() ? null : name;
        } catch (Exception e) {
            return null;
        }
    }

    private static byte[] readAll(java.io.InputStream in) throws java.io.IOException {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        for (int n; (n = in.read(buf)) > 0; )
            out.write(buf, 0, n);
        return out.toByteArray();
    }
}
