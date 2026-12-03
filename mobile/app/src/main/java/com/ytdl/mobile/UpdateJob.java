package com.ytdl.mobile;

import android.app.job.JobParameters;
import android.app.job.JobService;

/** Runs once a day (JobScheduler) to refresh the ad-blocking rules. */
public class UpdateJob extends JobService {
    @Override public boolean onStartJob(JobParameters params) {
        new Thread(() -> {
            BlockEngine.update(getApplicationContext());
            jobFinished(params, false);
        }, "blocker-daily").start();
        return true;
    }

    @Override public boolean onStopJob(JobParameters params) { return true; } // try again later
}
