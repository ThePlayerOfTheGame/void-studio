package player.studiodroid.debug;

import android.app.Service;
import android.content.Intent;
import android.os.IBinder;
import android.util.Log;

import java.io.File;
import java.io.IOException;

/**
 * Debug builds only. `am startservice -n player.studiodroid/.DebugExecService --es script NAME`
 * runs files/NAME with /system/bin/sh, output to files/NAME.log, in the app's own process domain.
 */
public class DebugExecService extends Service {
    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String name = intent != null ? intent.getStringExtra("script") : null;
        if (name == null || name.contains("/"))
            return START_NOT_STICKY;
        File script = new File(getFilesDir(), name);
        ProcessBuilder pb = new ProcessBuilder("/system/bin/sh", script.getAbsolutePath())
                .directory(getFilesDir())
                .redirectErrorStream(true)
                .redirectOutput(new File(getFilesDir(), name + ".log"));
        pb.environment().put("APP_FILES", getFilesDir().getAbsolutePath());
        pb.environment().put("APP_LIB", getApplicationInfo().nativeLibraryDir);
        try {
            pb.start();
            Log.i("StudioDroid", "debug exec " + script);
        } catch (IOException e) {
            Log.e("StudioDroid", "debug exec failed", e);
        }
        return START_NOT_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
