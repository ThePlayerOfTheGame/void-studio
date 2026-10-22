package player.studiodroid;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;

/** Launcher entry: make sure the X server is running, then show the display. */
public class StudioActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        startForegroundService(new Intent(this, XServerService.class));
        startActivity(new Intent(this, com.termux.x11.MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        finish();
    }
}
