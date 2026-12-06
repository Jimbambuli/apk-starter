package io.github.jimbambuli.ahl.systest;

import android.app.job.JobParameters;
import android.app.job.JobService;

/** JobService of the system test: logs the start (with the network the job runs on) and finishes at once. */
public class Job extends JobService {
    @Override public boolean onStartJob(JobParameters p) {
        Main.log("jobs job " + p.getJobId() + " started network " + p.getNetwork());
        new Thread(() -> { Main.log("jobs job " + p.getJobId() + " finished"); jobFinished(p, false); }).start();
        return true;
    }
    @Override public boolean onStopJob(JobParameters p) { Main.log("jobs job " + p.getJobId() + " stopped"); return false; }
}
