package io.github.jimbambuli.apkstarter.desktop;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.os.Bundle;
import com.android.internal.app.AlertActivity;
import com.android.internal.app.AlertController;
import java.time.Duration;

/** ACTION_REQUEST_ENABLE and ACTION_REQUEST_DISCOVERABLE: asks the user for the app (RequestPermissionActivity of the Settings). */
public class RequestBluetooth extends AlertActivity implements DialogInterface.OnClickListener {
    private BluetoothAdapter adapter;
    private int seconds;   // discoverable; 0: only switch on
    private boolean waiting;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        setResult(RESULT_CANCELED);
        adapter = getSystemService(BluetoothManager.class) == null ? null : getSystemService(BluetoothManager.class).getAdapter();
        if (BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE.equals(getIntent().getAction())) {
            seconds = getIntent().getIntExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 120);
            if (seconds < 1 || seconds > 3600) seconds = 120;
        }
        if (adapter == null) { finish(); return; }
        if (adapter.isEnabled() && seconds == 0) { done(); return; }
        CharSequence app = getString(R.string.app);
        String pkg = getCallingPackage();
        if (pkg != null) try { app = getPackageManager().getApplicationInfo(pkg, 0).loadLabel(getPackageManager()); } catch (PackageManager.NameNotFoundException e) { }
        AlertController.AlertParams p = mAlertParams;
        p.mMessage = seconds == 0 ? getString(R.string.enable, app) : getString(R.string.discoverable, app, seconds);
        p.mPositiveButtonText = getString(R.string.allow); p.mPositiveButtonListener = this;
        p.mNegativeButtonText = getString(R.string.deny); p.mNegativeButtonListener = this;
        setupAlert();
    }
    @Override public void onClick(DialogInterface d, int which) {
        if (which != DialogInterface.BUTTON_POSITIVE) return;   // closes
        if (adapter.isEnabled()) { done(); return; }
        waiting = true;
        registerReceiver(new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent i) { if (adapter.isEnabled()) { c.unregisterReceiver(this); done(); } }
        }, new IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED));
        if (!adapter.enable()) finish();
        else getWindow().getDecorView().postDelayed(this::finish, 10000);   // the desktop did not switch it on
    }
    @Override public void dismiss() { if (!waiting) super.dismiss(); }
    private void done() {
        if (seconds == 0) setResult(RESULT_OK);
        else {
            adapter.setDiscoverableTimeout(Duration.ofSeconds(seconds));
            if (adapter.setScanMode(BluetoothAdapter.SCAN_MODE_CONNECTABLE_DISCOVERABLE) == android.bluetooth.BluetoothStatusCodes.SUCCESS) setResult(seconds);
        }
        finish();
    }
}
