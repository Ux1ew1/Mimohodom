package app.fastnotes;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import android.os.Handler;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Future;

/** Continues local network exchange when the activity is no longer visible. */
public final class PeerSyncJob extends JobService {
  static final int PERIODIC = 7210, ONCE = 7211;
  private static final long BACKGROUND_INTERVAL_MS = 15 * 60_000L;
  private final Map<Integer, Future<?>> jobs = new HashMap<>();
  private final Map<Integer, JobParameters> active = new HashMap<>();

  static void configure(Context context, boolean paired) {
    JobScheduler scheduler = context.getSystemService(JobScheduler.class);
    if (!paired) {
      scheduler.cancel(PERIODIC);
      scheduler.cancel(ONCE);
    } else if (scheduler.getPendingJob(PERIODIC) == null) {
      scheduler.schedule(builder(context, PERIODIC).setPeriodic(BACKGROUND_INTERVAL_MS).build());
    }
  }

  static void enqueue(Context context) {
    JobScheduler scheduler = context.getSystemService(JobScheduler.class);
    if (scheduler.getPendingJob(ONCE) == null) {
      scheduler.schedule(builder(context, ONCE)
          .setMinimumLatency(2_000)
          .setBackoffCriteria(30_000, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
          .build());
    }
  }

  private static JobInfo.Builder builder(Context context, int id) {
    return new JobInfo.Builder(id, new ComponentName(context, PeerSyncJob.class))
        .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
        .setPersisted(true);
  }

  @Override
  public boolean onStartJob(JobParameters params) {
    int id = params.getJobId();
    active.put(id, params);
    Handler main = new Handler(getMainLooper());
    jobs.put(id, PeerSync.runScheduled(this, id == ONCE, failed -> main.post(() -> {
      if (active.get(id) != params) return;
      active.remove(id);
      jobs.remove(id);
      jobFinished(params, failed && id == ONCE);
    })));
    return true;
  }

  @Override
  public boolean onStopJob(JobParameters params) {
    int id = params.getJobId();
    active.remove(id);
    Future<?> job = jobs.remove(id);
    if (job != null) job.cancel(false);
    return true;
  }
}
