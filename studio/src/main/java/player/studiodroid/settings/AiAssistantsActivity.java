package player.studiodroid.settings;

import android.app.Activity;
import android.os.Bundle;
import android.view.Window;

import player.studiodroid.runtime.Runtime;
import player.studiodroid.ui.StudioTheme;

/** AI Assistants from Home. In Studio it is a tab (MobileOverlay). */
public class AiAssistantsActivity extends Activity {
    private boolean builtDark;
    private AiAssistantHubView hub;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (Runtime.isTablet(this))
            setRequestedOrientation(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
        StudioTheme.syncPending(this);
        builtDark = StudioTheme.dark(this);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        StudioTheme.systemBars(this, StudioTheme.pick(this, 0xff1f2024, 0xfff2f2f4));
        hub = new AiAssistantHubView(this, this::finish, null);
        setContentView(hub);
    }

    @Override
    protected void onResume() {
        super.onResume();
        StudioTheme.syncPending(this);
        if (builtDark != StudioTheme.dark(this)) recreate();
    }

    @Override
    public void onBackPressed() {
        if (!hub.goBack()) finish();
    }
}
