package app.proxma.uptcl;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/** Alarms are wiped on reboot; re-arm the 00:05 alarm and make sure the jobs exist. */
public final class BootReceiver extends BroadcastReceiver {

    private static final String TAG = "PROXMA_UP";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) return;
        try {
            Log.i(TAG, "BOOT_RESCHEDULE");
            ClaimJobService.schedule(context.getApplicationContext());
        } catch (Throwable t) {
            Log.w(TAG, "BOOT_ERR " + t);
        }
    }
}
