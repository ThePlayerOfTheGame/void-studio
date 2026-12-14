package player.studiodroid.settings;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.view.Window;

import player.studiodroid.runtime.Runtime;
import player.studiodroid.ui.StudioTheme;

/**
 * Full-screen Community Add-on Manager opened from the Places menu.
 * Inside Studio, the same {@link AddonsPanelView} is embedded as a native "Add-ons" tab
 * matching the "Plugins" tab 1:1.
 */
public class AddonsActivity extends Activity implements AddonsPanelView.Host {
    public static final String EXTRA_FROM_STUDIO = "fromStudio";
    private boolean builtDark;
    private AddonsPanelView panelView;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (Runtime.isTablet(this))
            setRequestedOrientation(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
        StudioTheme.syncPending(this);
        builtDark = StudioTheme.dark(this);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        StudioTheme.systemBars(this, StudioTheme.pick(this, 0xff1f2024, 0xfff2f2f4));

        panelView = new AddonsPanelView(this, false);
        setContentView(panelView);
    }

    @Override
    protected void onResume() {
        super.onResume();
        StudioTheme.syncPending(this);
        if (builtDark != StudioTheme.dark(this)) recreate();
    }

    @Override
    protected void onDestroy() {
        if (panelView != null) panelView.destroy();
        super.onDestroy();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (panelView != null) panelView.handleFileResult(requestCode, resultCode, data);
    }

    @Override
    public Activity getActivity() {
        return this;
    }

    @Override
    public void launchFilePicker(Intent intent, int requestCode) {
        startActivityForResult(intent, requestCode);
    }

    @Override
    public void onBackPressed() {
        finish();
    }
}
