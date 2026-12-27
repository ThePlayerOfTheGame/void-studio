package player.studiodroid.runtime;

import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.content.Context;
import android.os.Build;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/** Why Android ended the app's last processes, for the debug report. A Studio session that stops without a word is
 *  most often one Android ended with the app; if the app itself lived on (app_started is older), it was not. */
public final class AppExits {
    private AppExits() {
    }

    /** Writes /tmp/studio-droid-app-exits: numbers and fixed words, never a description or a process name. */
    public static void write(Context ctx) {
        StringBuilder out = new StringBuilder("app_started ").append(System.currentTimeMillis()
                - (SystemClock.elapsedRealtime() - Process.getStartElapsedRealtime())).append('\n');
        try {
            if (Build.VERSION.SDK_INT >= 30)
                for (ApplicationExitInfo exit : ctx.getSystemService(ActivityManager.class)
                        .getHistoricalProcessExitReasons(ctx.getPackageName(), 0, 8))
                    out.append("exit ").append(exit.getTimestamp())
                            .append(" reason=").append(reason(exit.getReason()))
                            .append(" status=").append(exit.getStatus())
                            .append(" importance=").append(exit.getImportance())
                            .append(" pss_mb=").append(exit.getPss() / 1024)
                            .append(" rss_mb=").append(exit.getRss() / 1024).append('\n');
            Files.write(new File(XServerService.tmpDir(ctx), "studio-droid-app-exits").toPath(),
                    out.toString().getBytes(StandardCharsets.US_ASCII));
        } catch (IOException | RuntimeException e) {
            Log.w("StudioDroid", "cannot record app exits: " + e);
        }
    }

    /** ApplicationExitInfo's REASON_ values, by number: later ones are not in every SDK. */
    static String reason(int reason) {
        String[] names = {"UNKNOWN", "EXIT_SELF", "SIGNALED", "LOW_MEMORY", "CRASH", "CRASH_NATIVE", "ANR",
                "INITIALIZATION_FAILURE", "PERMISSION_CHANGE", "EXCESSIVE_RESOURCE_USAGE", "USER_REQUESTED",
                "USER_STOPPED", "DEPENDENCY_DIED", "OTHER", "FREEZER", "PACKAGE_STATE_CHANGE", "PACKAGE_UPDATED"};
        return reason >= 0 && reason < names.length ? names[reason] : "UNLISTED";
    }
}
