package com.leo.trashvpn;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;

/** The OS runs the daily rule check when a network is available; no timer/foreground service. */
public final class RoutingUpdateJob extends JobService {
    static final int ID=5412;
    private Runnable finished;

    static void schedule(Context context) {
        JobScheduler scheduler=context.getSystemService(JobScheduler.class);
        if(scheduler.getPendingJob(ID)==null) {
            scheduler.schedule(new JobInfo.Builder(ID,new ComponentName(context,RoutingUpdateJob.class))
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setPeriodic(RoutingRuleUpdates.INTERVAL).setPersisted(true).build());
        }
    }
    @Override public boolean onStartJob(JobParameters params) {
        finished=()->{ finished=null; jobFinished(params,false); };
        if(RoutingRuleUpdates.get(this).periodic(finished)) return true;
        finished=null;
        return false;
    }
    @Override public boolean onStopJob(JobParameters params) {
        if(finished!=null) RoutingRuleUpdates.get(this).detach(finished);
        finished=null;
        return true;
    }
}
