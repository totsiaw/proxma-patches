package app.proxma.uptcl;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.util.Log;

/**
 * Exact 00:05 PKT alarm that starts ClaimService. An exact alarm is one of the few cases where a
 * background app may start a foreground service; it needs "Alarms & reminders"
 * (SCHEDULE_EXACT_ALARM). Without it the 00:05 job still runs, just less reliably.
 */
public final class ClaimAlarm extends BroadcastReceiver {

    private static final String TAG = "PROXMA_UP";
    private static final String KEY_ASKED = "exact_alarm_asked";
    private static final int REQUEST = 0x50525506;

    static void arm(Context context) {
        try {
            AlarmManager am = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
            if (am == null) return;
            if (Build.VERSION.SDK_INT >= 31 && !am.canScheduleExactAlarms()) {
                Log.i(TAG, "ALARM_NO_EXACT_PERMISSION");
                askOnce(context);
                return;
            }
            long at = System.currentTimeMillis() + ClaimJobService.msUntilNextMidnight();
            if (Build.VERSION.SDK_INT >= 23) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pendingIntent(context));
            } else {
                am.setExact(AlarmManager.RTC_WAKEUP, at, pendingIntent(context));
            }
            Log.i(TAG, "ALARM_ARMED in=" + ((at - System.currentTimeMillis()) / 60_000L) + "min");
        } catch (Throwable t) {
            Log.w(TAG, "ALARM_ERR " + t);
        }
    }

    @Override
    public void onReceive(Context context, Intent intent) {
        Context app = context.getApplicationContext();
        Log.i(TAG, "ALARM_FIRED");
        arm(app);
        if (ClaimJobService.isDoneToday(app)) {
            Log.i(TAG, "ALARM_SKIP_DONE");
            return;
        }
        if (!ClaimService.start(app, "alarm")) ClaimJobService.runSoon(app);
    }

    private static PendingIntent pendingIntent(Context context) {
        return PendingIntent.getBroadcast(context, REQUEST, new Intent(context, ClaimAlarm.class),
            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    /** One notification, once, pointing at the "Alarms & reminders" setting. */
    private static void askOnce(Context context) {
        SharedPreferences prefs = ClaimJobService.prefs(context);
        if (prefs.getBoolean(KEY_ASKED, false)) return;
        Intent settings = new Intent("android.settings.REQUEST_SCHEDULE_EXACT_ALARM",
            Uri.parse("package:" + context.getPackageName()));
        PendingIntent open = PendingIntent.getActivity(context, REQUEST, settings,
            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notify.show(context, Notify.ID_EXACT_ALARM,
            "Tap and allow \"Alarms & reminders\" so the 00:05 claim isn't cut off by the battery manager.",
            open);
        prefs.edit().putBoolean(KEY_ASKED, true).apply();
    }
}
