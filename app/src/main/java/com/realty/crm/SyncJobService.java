package com.realty.crm;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;

/**
 * Every 15 minutes (and once shortly after each call):
 * sends calls that were missed, uploads new recordings, checks property matches.
 * No internet condition is set on purpose: that would need an extra permission on
 * Android 14+. If there is no internet, the sync simply tries again next time.
 */
public class SyncJobService extends JobService {

    static final int JOB_ID = 1001;
    static final int JOB_SOON = 1002;

    @Override
    public boolean onStartJob(final JobParameters params) {
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    runAll(getApplicationContext());
                } catch (Exception ignored) {
                } finally {
                    jobFinished(params, false);
                }
            }
        }).start();
        return true;
    }

    static void runAll(Context c) {
        try { WaListener.flush(c); } catch (Exception ignored) { }
        try { CallSync.syncNow(c); } catch (Exception ignored) { }
        try { CallSync.processRecordings(c); } catch (Exception ignored) { }
        try { CallSync.checkAlerts(c); } catch (Exception ignored) { }
        try { CallSync.reportStatus(c, false); } catch (Exception ignored) { }
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        return true;
    }

    static void schedule(Context c) {
        try {
            JobScheduler js = (JobScheduler) c.getSystemService(Context.JOB_SCHEDULER_SERVICE);
            if (js == null || js.getPendingJob(JOB_ID) != null) return;
            JobInfo job = new JobInfo.Builder(JOB_ID, new ComponentName(c, SyncJobService.class))
                    .setPeriodic(15 * 60 * 1000L)
                    .setPersisted(true)
                    .build();
            js.schedule(job);
        } catch (Exception ignored) {
            // never let a background job stop the app from opening
        }
    }

    /** Runs once in about a minute — the phone's recorder needs a moment to save the recording. */
    static void scheduleSoon(Context c) {
        try {
            JobScheduler js = (JobScheduler) c.getSystemService(Context.JOB_SCHEDULER_SERVICE);
            if (js == null) return;
            JobInfo job = new JobInfo.Builder(JOB_SOON, new ComponentName(c, SyncJobService.class))
                    .setMinimumLatency(60 * 1000L)
                    .setOverrideDeadline(5 * 60 * 1000L)
                    .build();
            js.schedule(job);
        } catch (Exception ignored) {
        }
    }
}
