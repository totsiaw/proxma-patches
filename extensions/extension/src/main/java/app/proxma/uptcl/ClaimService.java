package app.proxma.uptcl;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Runs the claim inside a short foreground service (dataSync), so a battery manager that freezes
 * background jobs after a few seconds can't cut the network calls off. Started by the 00:05 alarm,
 * shortly after the app is opened, and by the jobs when the system allows it.
 */
public final class ClaimService extends Service {

    private static final String TAG = "PROXMA_UP";
    private static final String CHANNEL_ID = "proxma_up_run";
    private static final String CHANNEL_NAME = "UPTCL Auto (running)";
    private static final int NOTIF_ID = 2002;

    private static final AtomicBoolean sRunning = new AtomicBoolean(false);

    /** Returns false when the system refuses the start, so the caller can fall back to a job. */
    static boolean start(Context context, String why) {
        try {
            Intent intent = new Intent(context, ClaimService.class).putExtra("why", why);
            if (Build.VERSION.SDK_INT >= 26) {
                context.startForegroundService(intent);
            } else {
                context.startService(intent);
            }
            Log.i(TAG, "FGS_START " + why);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "FGS_START_ERR " + why + " " + t);
            return false;
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        final Context context = getApplicationContext();
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIF_ID, notification(context), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            } else {
                startForeground(NOTIF_ID, notification(context));
            }
        } catch (Throwable t) {
            Log.w(TAG, "FGS_FOREGROUND_ERR " + t);
            ClaimJobService.runSoon(context);
            stopSelf(startId);
            return START_NOT_STICKY;
        }

        // A run already in progress finishes the work and stops the service.
        if (!sRunning.compareAndSet(false, true)) return START_NOT_STICKY;

        final String why = intent != null ? intent.getStringExtra("why") : null;
        new Thread(() -> {
            try {
                Log.i(TAG, "FGS_RUN " + why);
                ClaimJobService.runClaim(context, "fgs-" + why);
            } catch (Throwable t) {
                Log.w(TAG, "FGS_ERR " + t);
            } finally {
                sRunning.set(false);
                stopForeground(true);
                stopSelf();
            }
        }, "proxma-up-fgs").start();
        return START_NOT_STICKY;
    }

    /** dataSync services get a daily time cap on Android 15+; never close to it, but stop cleanly. */
    @Override
    public void onTimeout(int startId, int fgsType) {
        stopSelf();
    }

    private static Notification notification(Context context) {
        Notification.Builder builder;
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                NotificationChannel channel = new NotificationChannel(CHANNEL_ID, CHANNEL_NAME,
                    NotificationManager.IMPORTANCE_LOW);
                channel.setDescription("Shown while the daily reward claim runs");
                nm.createNotificationChannel(channel);
            }
            builder = new Notification.Builder(context, CHANNEL_ID);
        } else {
            builder = new Notification.Builder(context);
        }
        return builder.setSmallIcon(context.getApplicationInfo().icon)
            .setContentTitle("UPTCL Auto")
            .setContentText("Claiming daily reward…")
            .setOngoing(true)
            .build();
    }
}
