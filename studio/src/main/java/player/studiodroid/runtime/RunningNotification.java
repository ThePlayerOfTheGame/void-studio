package player.studiodroid.runtime;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.graphics.drawable.Icon;

import player.studiodroid.R;

/** One shared foreground notification for the runtime and its display server. */
final class RunningNotification {
    static final int ID = 2;
    private static final String CHANNEL = "runtime";

    static Notification create(Context context) {
        return create(context, "Running", "Close", RuntimeService.ACTION_QUIT);
    }

    /** TEXT, with one button (none for a null LABEL) that sends ACTION to RuntimeService. A tap opens the app. */
    static Notification create(Context context, String text, String label, String action) {
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel(
                CHANNEL, "Void Studio", NotificationManager.IMPORTANCE_LOW));
        Notification.Builder builder = new Notification.Builder(context, CHANNEL)
                .setContentTitle(context.getString(R.string.lorie_app_name))
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setSmallIcon(R.drawable.void_studio_notification)
                .setContentIntent(PendingIntent.getActivity(context, 0,
                        context.getPackageManager().getLaunchIntentForPackage(context.getPackageName()),
                        PendingIntent.FLAG_IMMUTABLE))
                .setOngoing(true)
                .setOnlyAlertOnce(true);
        if (label != null)
            builder.addAction(new Notification.Action.Builder(
                    Icon.createWithResource(context, R.drawable.void_studio_notification), label,
                    PendingIntent.getForegroundService(context, 0,
                            new Intent(context, RuntimeService.class).setAction(action),
                            PendingIntent.FLAG_IMMUTABLE)).build());
        return builder.build();
    }

    private RunningNotification() {}
}
