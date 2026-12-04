package app.proxma.uptcl;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

/** Called from UserActivity.onCreate (the launcher) right after super.onCreate. */
public final class EntryPoint {

    private static final String TAG = "PROXMA_UP";
    private static final String KEY_ANNOUNCED = "scheduled_announced";
    private static volatile boolean sScheduled = false;

    private EntryPoint() {}

    public static void onActivityCreate(Activity activity) {
        try {
            if (activity == null || sScheduled) return;
            sScheduled = true;
            final Context context = activity.getApplicationContext();
            Log.i(TAG, "ENTRY_POINT onActivityCreate");
            ClaimJobService.schedule(context);

            SharedPreferences prefs = ClaimJobService.prefs(context);
            if (!prefs.getBoolean(KEY_ANNOUNCED, false)) {
                Notify.show(context, Notify.ID_SCHEDULED, "Auto-claim scheduled: daily reward at ~00:05 PKT");
                prefs.edit().putBoolean(KEY_ANNOUNCED, true).apply();
            }

            // Catch-up after the app has loaded its session; the foreground service is allowed while
            // the app is visible, and if it isn't any more the queued job does the work.
            new Handler(Looper.getMainLooper()).postDelayed(() -> {
                if (ClaimJobService.isDoneToday(context)) {
                    Log.i(TAG, "OPEN_SKIP_DONE");
                    return;
                }
                if (!ClaimService.start(context, "open")) ClaimJobService.runSoon(context);
            }, 30_000L);
        } catch (Throwable t) {
            Log.w(TAG, "ENTRY_POINT_ERR " + t);
        }
    }
}
