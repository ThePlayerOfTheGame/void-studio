package player.studiodroid.runtime;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;

/**
 * Receives roblox-studio: and roblox-studio-auth: links (Roblox's website sends the latter after a
 * browser sign-in) and passes them to Studio, then shows the Studio window.
 */
public class LinkActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Uri uri = getIntent().getData();
        if (uri != null && RuntimeService.ready(this))
            startForegroundService(new Intent(this, RuntimeService.class)
                    .setAction(RuntimeService.ACTION_LINK).putExtra("uri", uri.toString()));
        startActivity(new Intent(this, com.termux.x11.MainActivity.class));
        finish();
    }
}
