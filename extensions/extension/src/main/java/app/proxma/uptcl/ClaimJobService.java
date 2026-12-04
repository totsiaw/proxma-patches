package app.proxma.uptcl;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Platform JobScheduler (no WorkManager dependency on the app's copy). Jobs: a one-shot at 00:05 PKT
 * that re-arms itself, a 6-hourly catch-up, our own capped retry for failures, and a one-shot ~5 s
 * run when a foreground-service start is refused. ClaimAlarm (exact 00:05 alarm) and ClaimService (foreground run) sit on
 * top; every path ends in {@link #runClaim}.
 */
public final class ClaimJobService extends JobService {

    private static final String TAG = "PROXMA_UP";
    static final String PREFS = "proxma_up";
    static final String KEY_DONE_DAY = "done_day";
    private static final String KEY_RETRY_DAY = "retry_day";
    private static final String KEY_RETRY_N = "retry_n";
    private static final String KEY_LAST_NOTE = "last_note";

    private static final int JOB_NOW = 0x50525501;
    private static final int JOB_MIDNIGHT = 0x50525502;
    private static final int JOB_PERIODIC = 0x50525503;
    private static final int JOB_RETRY = 0x50525504;

    private static final long MINUTE = 60_000L;
    private static final long HOUR = 60 * MINUTE;
    private static final long RUN_TIMEOUT_MS = 60_000L;
    private static final long[] RETRY_DELAYS_MIN = {5, 10, 20, 40, 60};
    private static final int MAX_RETRIES_PER_DAY = 8;

    public static void schedule(Context context) {
        JobScheduler js = (JobScheduler) context.getSystemService(Context.JOB_SCHEDULER_SERVICE);
        if (js == null) return;
        if (js.getPendingJob(JOB_MIDNIGHT) == null) {
            scheduleMidnight(context, js);
        }
        if (js.getPendingJob(JOB_PERIODIC) == null) {
            submit(js, builder(context, JOB_PERIODIC).setPeriodic(6 * HOUR, HOUR));
        }
        Log.i(TAG, "JOBS_SCHEDULED");
        ClaimAlarm.arm(context);
    }

    /** One-off run in ~5 s, used when a foreground-service start is refused. */
    static void runSoon(Context context) {
        JobScheduler js = (JobScheduler) context.getSystemService(Context.JOB_SCHEDULER_SERVICE);
        if (js == null) return;
        submit(js, builder(context, JOB_NOW).setMinimumLatency(5_000L));
    }

    private static void scheduleMidnight(Context context, JobScheduler js) {
        long delay = msUntilNextMidnight();
        submit(js, builder(context, JOB_MIDNIGHT).setMinimumLatency(delay));
        Log.i(TAG, "JOB_MIDNIGHT delay=" + (delay / MINUTE) + "min");
    }

    private static JobInfo.Builder builder(Context context, int id) {
        return new JobInfo.Builder(id, new ComponentName(context, ClaimJobService.class))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY);
    }

    private static void submit(JobScheduler js, JobInfo.Builder b) {
        try {
            js.schedule(b.setPersisted(true).build());
        } catch (Throwable persistedRejected) {
            try {
                js.schedule(b.setPersisted(false).build());
            } catch (Throwable t) {
                Log.w(TAG, "JOB_SCHEDULE_ERR " + t);
            }
        }
    }

    @Override
    public boolean onStartJob(final JobParameters params) {
        final Context context = getApplicationContext();
        final int id = params.getJobId();
        if (id == JOB_MIDNIGHT) {
            JobScheduler js = (JobScheduler) context.getSystemService(Context.JOB_SCHEDULER_SERVICE);
            if (js != null) scheduleMidnight(context, js);
        }
        if (isDoneToday(context)) {
            Log.i(TAG, "JOB_SKIP_DONE id=" + Integer.toHexString(id));
            return false;
        }
        // A foreground service survives aggressive battery managers; if the system refuses the start
        // (app in background without an exemption) run inline in the job instead.
        if (ClaimService.start(context, "job-" + Integer.toHexString(id))) return false;
        new Thread(() -> {
            try {
                runClaim(context, "job-" + Integer.toHexString(id));
            } catch (Throwable t) {
                Log.w(TAG, "JOB_ERR " + t);
            } finally {
                jobFinished(params, false);
            }
        }, "proxma-up-job").start();
        return true;
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        return true;
    }

    static boolean isDoneToday(Context context) {
        return today().equals(prefs(context).getString(KEY_DONE_DAY, ""));
    }

    static synchronized void runClaim(Context context, String why) {
        SharedPreferences prefs = prefs(context);
        String day = today();
        if (day.equals(prefs.getString(KEY_DONE_DAY, ""))) {
            Log.i(TAG, "RUN_SKIP_DONE " + why + " day=" + day);
            return;
        }
        int retries = day.equals(prefs.getString(KEY_RETRY_DAY, "")) ? prefs.getInt(KEY_RETRY_N, 0) : 0;
        Log.i(TAG, "RUN_START " + why + " day=" + day + " retries=" + retries);

        DailyReward.Outcome outcome = claimWithDeadline();
        Log.i(TAG, "RUN_RESULT " + outcome.kind + " " + outcome.text.replace('\n', ' '));

        long retryIn = 0;
        switch (outcome.kind) {
            case CLAIMED:
                prefs.edit().putString(KEY_DONE_DAY, day).remove(KEY_RETRY_N).apply();
                Notify.show(context, Notify.ID_RESULT, outcome.text);
                prefs.edit().putString(KEY_LAST_NOTE, day + "|" + outcome.text).apply();
                break;
            case ALREADY:
                // Not latched: if the server rolls the day over late, the 6-hourly job and the next
                // app open check again. Shortly after midnight, look again in 30 minutes.
                if (minuteOfDayPkt() < 120) retryIn = 30 * MINUTE;
                notifyOnce(context, prefs, day, outcome.text);
                break;
            case NOT_LOGGED_IN:
                notifyOnce(context, prefs, day, outcome.text);
                break;
            case REFUSED:
            case ERROR:
            default:
                retryIn = retryDelay(retries);
                notifyOnce(context, prefs, day, outcome.text);
                break;
        }

        if (retryIn > 0 && retries < MAX_RETRIES_PER_DAY) {
            prefs.edit().putString(KEY_RETRY_DAY, day).putInt(KEY_RETRY_N, retries + 1).apply();
            JobScheduler js = (JobScheduler) context.getSystemService(Context.JOB_SCHEDULER_SERVICE);
            if (js != null) submit(js, builder(context, JOB_RETRY).setMinimumLatency(retryIn));
            Log.i(TAG, "RUN_RETRY n=" + retries + " in=" + (retryIn / MINUTE) + "min");
        }
        ClaimAlarm.arm(context);
    }

    /** The whole claim gets 60 s; a hung coroutine is abandoned, not waited on. */
    private static DailyReward.Outcome claimWithDeadline() {
        FutureTask<DailyReward.Outcome> task = new FutureTask<>(DailyReward::claim);
        Thread worker = new Thread(task, "proxma-up-claim");
        worker.setDaemon(true);
        worker.start();
        try {
            return task.get(RUN_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            Log.w(TAG, "RUN_TIMEOUT after " + RUN_TIMEOUT_MS + " ms");
            task.cancel(true);
            return new DailyReward.Outcome(DailyReward.Kind.ERROR, "Error: timed out after 60 s");
        } catch (ExecutionException | InterruptedException e) {
            Log.w(TAG, "RUN_EXEC_ERR " + e);
            return new DailyReward.Outcome(DailyReward.Kind.ERROR, "Error: " + e.getClass().getSimpleName());
        }
    }

    /** Same text twice in one PKT day is not shown again (retries, 6-hourly checks). */
    private static void notifyOnce(Context context, SharedPreferences prefs, String day, String text) {
        String note = day + "|" + text;
        if (note.equals(prefs.getString(KEY_LAST_NOTE, null))) {
            Log.i(TAG, "NOTIFY_SKIP_SAME " + text.replace('\n', ' '));
            return;
        }
        Notify.show(context, Notify.ID_RESULT, text);
        prefs.edit().putString(KEY_LAST_NOTE, note).apply();
    }

    /** Backoff for the n-th retry today, or 0 once the end of the PKT day is near. */
    private static long retryDelay(int n) {
        long delay = RETRY_DELAYS_MIN[Math.min(n, RETRY_DELAYS_MIN.length - 1)] * MINUTE;
        return minuteOfDayPkt() + delay / MINUTE > 23 * 60 + 45 ? 0 : delay;
    }

    private static int minuteOfDayPkt() {
        Calendar now = Calendar.getInstance(TimeZone.getTimeZone("Asia/Karachi"));
        return now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE);
    }

    static long msUntilNextMidnight() {
        Calendar now = Calendar.getInstance(TimeZone.getTimeZone("Asia/Karachi"));
        Calendar target = (Calendar) now.clone();
        target.set(Calendar.HOUR_OF_DAY, 0);
        target.set(Calendar.MINUTE, 5);
        target.set(Calendar.SECOND, 0);
        target.set(Calendar.MILLISECOND, 0);
        if (!target.after(now)) target.add(Calendar.DAY_OF_YEAR, 1);
        return Math.max(MINUTE, target.getTimeInMillis() - now.getTimeInMillis());
    }

    static String today() {
        SimpleDateFormat sdf = new SimpleDateFormat("yyyyMMdd", Locale.US);
        sdf.setTimeZone(TimeZone.getTimeZone("Asia/Karachi"));
        return sdf.format(new Date());
    }

    static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
