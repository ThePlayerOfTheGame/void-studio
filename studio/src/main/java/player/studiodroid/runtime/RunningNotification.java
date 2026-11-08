package player.studiodroid.runtime;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;

import player.studiodroid.R;

/** One shared foreground notification for the runtime and its display server. */
final class RunningNotification {
    static final int ID = 2;
    private static final String CHANNEL = "runtime";

    static Notification create(Context context) {
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel(
                CHANNEL, "Void Studio", NotificationManager.IMPORTANCE_LOW));
        return new Notification.Builder(context, CHANNEL)
                .setContentTitle(context.getString(R.string.lorie_app_name))
                .setContentText("Running")
                .setSmallIcon(R.drawable.void_studio_notification)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .build();
    }

    private RunningNotification() {}
}
