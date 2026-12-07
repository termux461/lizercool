package space.lizercool.vpn;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import java.io.IOException;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

public final class RoutingCatalogJob extends JobService {
    // The successor needs a different ID so scheduling it does not cancel the running job.
    private static final int FIRST = 4101;
    private static final int SECOND = 4102;
    private enum Result { COMPLETE, RETRY, PAUSE }

    private static final ExecutorService io = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final java.util.Map<Integer, JobParameters> active = new java.util.HashMap<>();
    private final java.util.Map<Integer, Future<?>> tasks = new java.util.HashMap<>();

    static void ensureScheduled(Context context) {
        var store = new SessionStore(context);
        var scheduler = context.getSystemService(JobScheduler.class);
        if (!store.routingCatalogAuthRequired() && scheduler.getPendingJob(FIRST) == null
                && scheduler.getPendingJob(SECOND) == null) {
            schedule(context, FIRST, store.catalogDelay(System.currentTimeMillis()));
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
        int id = params.getJobId();
        active.put(id, params);
        tasks.put(id, io.submit(() -> {
            var store = new SessionStore(this);
            var api = new LizercoolApi(store::deviceId, getSystemService(android.net.ConnectivityManager.class),
                "", () -> true);
            Result result = refresh(store, api);
            main.post(() -> {
                if (active.get(id) != params) return;
                active.remove(id);
                tasks.remove(id);
                if (result == Result.PAUSE && !store.routingCatalogCanResume()) {
                    jobFinished(params, false);
                    return;
                }
                int next = params.getJobId() == FIRST ? SECOND : FIRST;
                boolean scheduled = result != Result.RETRY && schedule(this, next, store.catalogDelay(System.currentTimeMillis()));
                jobFinished(params, !scheduled);
            });
        }));
        return true;
    }

    private static Result refresh(SessionStore store, LizercoolApi api) {
        if (store.routingCatalogAuthRequired()) return Result.PAUSE;
        var session = store.session();
        if (session.unavailable()) return Result.RETRY;
        String cookie = session.cookie();
        if (cookie.isEmpty()) return Result.PAUSE;
        if (store.catalogDelay(System.currentTimeMillis()) > 0) return Result.COMPLETE;
        try {
            String raw = api.routingCatalog(cookie);
            if (!Thread.currentThread().isInterrupted()) {
                if (!store.acceptCatalogForSession(cookie, raw, System.currentTimeMillis())) return Result.PAUSE;
                VpnLog.add(VpnLog.Event.CATALOG_OK);
                TunnelService.catalogChanged();
            }
            return Result.COMPLETE;
        } catch (LizercoolApi.Failure error) {
            if (error.code != 401) {
                VpnLog.add(VpnLog.Event.CATALOG_FAILED);
                return Result.RETRY;
            }
            store.rejectRoutingCatalogSession(cookie);
            return Result.PAUSE;
        } catch (IOException | org.json.JSONException | RuntimeException unavailable) {
            VpnLog.add(VpnLog.Event.CATALOG_FAILED);
            return Result.RETRY;
        }
    }

    @Override public boolean onStopJob(JobParameters params) {
        active.remove(params.getJobId());
        Future<?> task = tasks.remove(params.getJobId());
        if (task != null) task.cancel(true);
        return true;
    }
}
