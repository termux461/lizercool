package space.lizercool.vpn;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

public final class RoutingCatalogJob extends JobService {
    // The successor needs a different ID so scheduling it does not cancel the running job.
    private static final int FIRST = 4101;
    private static final int SECOND = 4102;
    private static final ExecutorService io = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private JobParameters active;
    private Future<?> task;

    static void ensureScheduled(Context context) {
        var scheduler = context.getSystemService(JobScheduler.class);
        if (scheduler.getPendingJob(FIRST) == null && scheduler.getPendingJob(SECOND) == null) {
            schedule(context, FIRST, new SessionStore(context).catalogDelay(System.currentTimeMillis()));
        }
    }

    private static boolean schedule(Context context, int id, long delay) {
        var info = new JobInfo.Builder(id, new ComponentName(context, RoutingCatalogJob.class))
            .setPersisted(true).setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .setMinimumLatency(delay).setBackoffCriteria(15 * 60_000L, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
            .build();
        return context.getSystemService(JobScheduler.class).schedule(info) == JobScheduler.RESULT_SUCCESS;
    }

    @Override public boolean onStartJob(JobParameters params) {
        active = params;
        task = io.submit(() -> {
            var store = new SessionStore(this);
            boolean success = false;
            try {
                if (store.catalogDelay(System.currentTimeMillis()) == 0) {
                    String raw = LizercoolApi.routingCatalog();
                    if (Thread.currentThread().isInterrupted()) return;
                    store.acceptCatalog(raw, System.currentTimeMillis());
                }
                success = true;
            } catch (Exception unavailable) {
                // Android will retry with backoff, leaving the last accepted catalog in use.
            }
            boolean ready = success;
            main.post(() -> {
                if (active != params) return;
                active = null;
                task = null;
                int next = params.getJobId() == FIRST ? SECOND : FIRST;
                boolean scheduled = ready && schedule(this, next, store.catalogDelay(System.currentTimeMillis()));
                jobFinished(params, !scheduled);
            });
        });
        return true;
    }

    @Override public boolean onStopJob(JobParameters params) {
        if (active != null && active.getJobId() == params.getJobId()) {
            active = null;
            task.cancel(true);
            task = null;
        }
        return true;
    }
}
