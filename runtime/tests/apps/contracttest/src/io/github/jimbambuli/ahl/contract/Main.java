package io.github.jimbambuli.ahl.contract;

import android.app.Activity;
import android.app.SearchManager;
import android.content.Intent;
import android.content.pm.ResolveInfo;
import android.net.Uri;
import android.os.Bundle;
import android.os.DropBoxManager;
import android.provider.Settings;

/**
 * What apps expect of the system beside their window, with public SDK calls only (tests/smoke/contract.sh); log lines
 * "CONTRACT ...":
 *  - SearchManager (getSystemService(SEARCH_SERVICE): its constructor needs the service "search");
 *  - DropBoxManager (getSystemService(DROPBOX_SERVICE)): there and answering;
 *  - ClipboardManager: a clip set is there, once the window has the focus;
 *  - the system's page of this app (Settings.ACTION_APPLICATION_DETAILS_SETTINGS): an activity handles it, and it starts;
 *  - the services a device has without the hardware: LocationManager (its providers), CameraManager (its cameras),
 *    BiometricManager (no hardware, not "unavailable"), TextServicesManager (getSystemService(TEXT_SERVICES_MANAGER_SERVICE));
 *  - the flag storage of the new aconfig storage (AconfigPackage.load of a package of the system and of a mainline module).
 */
public class Main extends Activity {
    private boolean clipped;
    static void log(String s) { System.err.println("CONTRACT " + s); }

    @Override public void onCreate(Bundle s) {
        super.onCreate(s);
        android.widget.TextView v = new android.widget.TextView(this); v.setText("Contract"); setContentView(v);
        try {
            SearchManager search = (SearchManager) getSystemService(SEARCH_SERVICE);
            log("search " + (search != null) + " searchable " + (search != null ? search.getSearchableInfo(getComponentName()) : null));
        } catch (RuntimeException e) {
            log("search failed " + e);
        }
        try {
            DropBoxManager dropbox = getSystemService(DropBoxManager.class);
            log("dropbox " + (dropbox != null) + " tag " + (dropbox != null && dropbox.isTagEnabled("contract_test")));
        } catch (RuntimeException e) {
            log("dropbox failed " + e);
        }
        try {
            android.location.LocationManager location = getSystemService(android.location.LocationManager.class);
            log("location " + (location != null) + " providers " + (location != null ? location.getAllProviders() : null));
        } catch (RuntimeException e) {
            log("location failed " + e);
        }
        try {
            android.hardware.camera2.CameraManager camera = getSystemService(android.hardware.camera2.CameraManager.class);
            log("camera " + (camera != null) + " ids " + (camera != null ? camera.getCameraIdList().length : -1));
        } catch (RuntimeException | android.hardware.camera2.CameraAccessException e) {
            log("camera failed " + e);
        }
        try {
            android.hardware.biometrics.BiometricManager biometric = getSystemService(android.hardware.biometrics.BiometricManager.class);
            log("biometric " + (biometric != null) + " canAuthenticate " + (biometric != null
                    ? biometric.canAuthenticate(android.hardware.biometrics.BiometricManager.Authenticators.BIOMETRIC_WEAK) : -1));
        } catch (RuntimeException e) {
            log("biometric failed " + e);
        }
        log("textservices " + (getSystemService(TEXT_SERVICES_MANAGER_SERVICE) != null));
        for (String flags : new String[] {"android.permission.flags", "com.android.org.conscrypt.net.flags"}) {
            try {   // android.os.flagging.AconfigPackage (SDK 36): by reflection, the compile SDK may be older
                Class.forName("android.os.flagging.AconfigPackage").getMethod("load", String.class).invoke(null, flags);
                log("aconfig " + flags + " true");
            } catch (ReflectiveOperationException | RuntimeException e) {
                log("aconfig " + flags + " failed " + (e.getCause() != null ? e.getCause() : e));
            }
        }
    }

    /** the clipboard is the focused app's (ClipboardService: clipboardAccessAllowed), then the system's page of the app */
    @Override public void onWindowFocusChanged(boolean focused) {
        if (!focused || clipped) return;
        clipped = true;
        try {
            android.content.ClipboardManager clipboard = getSystemService(android.content.ClipboardManager.class);
            clipboard.setPrimaryClip(android.content.ClipData.newPlainText("contract", "contract clip"));
            CharSequence back = clipboard.hasPrimaryClip() ? clipboard.getPrimaryClip().getItemAt(0).getText() : null;
            log("clipboard " + "contract clip".equals(String.valueOf(back)));
        } catch (RuntimeException e) {
            log("clipboard failed " + e);
        }
        Intent details = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", getPackageName(), null));
        ResolveInfo page = getPackageManager().resolveActivity(details, 0);
        log("details page " + (page != null ? page.activityInfo.packageName + "/" + page.activityInfo.name : "none"));
        try {
            startActivity(details);
            log("details started");
        } catch (android.content.ActivityNotFoundException e) {
            log("details failed " + e);
        }
    }
}
