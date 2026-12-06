package io.github.jimbambuli.ahl.work;

import android.app.Activity;
import android.os.Bundle;
import androidx.work.Constraints;
import androidx.work.NetworkType;
import androidx.work.OneTimeWorkRequest;
import androidx.work.WorkManager;
import java.util.concurrent.TimeUnit;

public class Main extends Activity {
    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        System.err.println("WORK start");
        Constraints c = new Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build();
        OneTimeWorkRequest r = new OneTimeWorkRequest.Builder(Hi.class).setConstraints(c).setInitialDelay(2, TimeUnit.SECONDS).build();
        WorkManager.getInstance(this).enqueue(r);
        WorkManager.getInstance(this).enqueue(new OneTimeWorkRequest.Builder(Fg.class).build());
        System.err.println("WORK enqueued " + r.getId());
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (getIntent().getBooleanExtra("io.github.jimbambuli.ahl.headless", false)) finish();
    }
}
