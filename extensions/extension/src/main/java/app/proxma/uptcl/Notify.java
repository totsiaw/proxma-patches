package app.proxma.uptcl;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.util.Log;

final class Notify {

    private static final String TAG = "PROXMA_UP";
    static final String CHANNEL_ID = "proxma_up_auto";
    private static final String CHANNEL_NAME = "UPTCL Auto";
    private static final String TITLE = "UPTCL Auto";

    static final int ID_RESULT = 2001;
    static final int ID_SCHEDULED = 2003;
    static final int ID_EXACT_ALARM = 2004;

    private Notify() {}

    static void show(Context context, int id, String text) {
        show(context, id, text, null);
    }

    static void show(Context context, int id, String text, PendingIntent tap) {
        try {
            if (Build.VERSION.SDK_INT >= 33
                    && context.checkSelfPermission("android.permission.POST_NOTIFICATIONS") != 0) {
                Log.i(TAG, "NOTIFY_NO_PERMISSION " + text);
                return;
            }
            NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            int icon = context.getApplicationInfo().icon;
            if (icon == 0) return;

            Notification.Builder builder;
            if (Build.VERSION.SDK_INT >= 26) {
                NotificationChannel channel = new NotificationChannel(CHANNEL_ID, CHANNEL_NAME,
                    NotificationManager.IMPORTANCE_HIGH);
                channel.setDescription("UPTCL daily reward auto-claim results");
                nm.createNotificationChannel(channel);
                builder = new Notification.Builder(context, CHANNEL_ID);
            } else {
                builder = new Notification.Builder(context);
            }
            if (tap == null) {
                Intent launch = context.getPackageManager().getLaunchIntentForPackage(context.getPackageName());
                if (launch != null) {
                    tap = PendingIntent.getActivity(context, id, launch,
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
                }
            }
            String first = text.contains("\n") ? text.substring(0, text.indexOf('\n')) : text;
            builder.setSmallIcon(icon)
                .setContentTitle(TITLE)
                .setContentText(first)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setAutoCancel(true)
                .setOnlyAlertOnce(true);
            if (tap != null) builder.setContentIntent(tap);
            nm.notify(id, builder.build());
            Log.i(TAG, "NOTIFY " + id + " " + first);
        } catch (Throwable t) {
            Log.w(TAG, "NOTIFY_ERR " + t);
        }
    }
}
