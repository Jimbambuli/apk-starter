package io.github.jimbambuli.ahl.mod;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import android.os.PersistableBundle;

/** A persisted job: in 30 s, with charging not needed and an extra. */
public class Job extends JobService {
    static void set(Context c) {
        PersistableBundle b = new PersistableBundle();
        b.putString("text", "ä");
        int r = c.getSystemService(JobScheduler.class).schedule(new JobInfo.Builder(7, new ComponentName(c, Job.class)).setPersisted(true).setMinimumLatency(30000).setOverrideDeadline(120000)
                .setRequiresBatteryNotLow(true).setBackoffCriteria(40000, JobInfo.BACKOFF_POLICY_LINEAR).setExtras(b).build());
        Main.log("job set " + r);
    }
    @Override public boolean onStartJob(JobParameters p) {
        Main.log("job ran " + p.getJobId() + " " + p.getExtras().getString("text"));
        return false;
    }
    @Override public boolean onStopJob(JobParameters p) { return false; }
}
