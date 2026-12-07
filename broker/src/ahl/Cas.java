package ahl;

import android.os.IBinder;

/**
 * The CAS HAL of base_vendor.mk (com.android.hardware.cas): AOSP's AIDL default MediaCasService with the ClearKey plugin
 * (libahl_cas, vendor/ahl/media/Cas.cpp), served in the broker as servicemanager serves the HAL's process.
 */
final class Cas {
    /** The HAL's instance name, declared as the APEX's VINTF fragment declares it (MediaCas.getService waits for it). */
    static final String NAME = "android.hardware.cas.IMediaCasService/default";
    /** The APEX that has the HAL and its VINTF fragment (servicemanager's updatableViaApex). */
    static final String APEX = "com.android.hardware.cas";

    private Cas() {}

    static IBinder service() {
        System.loadLibrary("ahl_cas");
        return nService();
    }

    private static native IBinder nService();
}
