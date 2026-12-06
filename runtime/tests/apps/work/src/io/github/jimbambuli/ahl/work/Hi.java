package io.github.jimbambuli.ahl.work;

import android.content.Context;
import androidx.annotation.NonNull;
import androidx.work.Worker;
import androidx.work.WorkerParameters;

public class Hi extends Worker {
    public Hi(@NonNull Context ctx, @NonNull WorkerParameters p) {
        super(ctx, p);
    }

    @NonNull
    @Override
    public Result doWork() {
        System.err.println("WORK doWork run " + getRunAttemptCount() + " network " + getNetwork());
        return Result.success();
    }
}
