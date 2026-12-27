package com.hiweny.geminiagent;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import android.os.Build;


public class KeepAliveJobService extends JobService {

    private static final int JOB_ID = 7001;
    private static final long INTERVAL_MS = 15 * 60 * 1000L;

    public static void schedule(Context ctx) {
        try {
            JobScheduler js = (JobScheduler) ctx.getSystemService(Context.JOB_SCHEDULER_SERVICE);
            if (js == null) return;
            JobInfo.Builder b = new JobInfo.Builder(JOB_ID, new ComponentName(ctx, KeepAliveJobService.class))
                    .setPersisted(true)
                    .setPeriodic(INTERVAL_MS);
            if (Build.VERSION.SDK_INT >= 24) b.setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY);
            js.schedule(b.build());
        } catch (Exception e) {
            Util.log("Gagal menjadwalkan JobScheduler: " + e.getMessage());
        }
    }

    public static void cancel(Context ctx) {
        try {
            JobScheduler js = (JobScheduler) ctx.getSystemService(Context.JOB_SCHEDULER_SERVICE);
            if (js != null) js.cancel(JOB_ID);
        } catch (Exception ignored) {}
    }

    @Override
    public boolean onStartJob(JobParameters params) {
        try {
            if (Util.prefs(this).getBoolean("service_enabled", false) && !ApiService.serviceRunning) {
                Util.log("JobScheduler: memulai ulang layanan");
                ApiService.start(this);
            }
        } catch (Exception ignored) {}
        return false;
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        return true;
    }
}
