package probe;

import android.hardware.ISensorPrivacyListener;
import android.hardware.SensorPrivacyManager;

/**
 * SensorPrivacyManager's service ("sensor_privacy") of a device without sensor privacy toggles: SensorPrivacyService's
 * answers with config_supportsMicToggle/CamToggle and their hardware ones false (framework-res), nothing is blocked.
 * Its permissions as there; changing a toggle (MANAGE_SENSOR_PRIVACY: the system) is not built.
 */
final class SensorPrivacy extends android.hardware.ISensorPrivacyManager.Stub {
    private final android.content.Context ctx = Broker.context;

    @Override public boolean onTransact(int code, android.os.Parcel d, android.os.Parcel r, int f) throws android.os.RemoteException {
        try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
    }
    private void observe() { ctx.enforceCallingOrSelfPermission(android.Manifest.permission.OBSERVE_SENSOR_PRIVACY, "Changing sensor privacy requires the following permission: " + android.Manifest.permission.OBSERVE_SENSOR_PRIVACY); }
    private void manage() { ctx.enforceCallingOrSelfPermission(android.Manifest.permission.MANAGE_SENSOR_PRIVACY, "Changing sensor privacy requires the following permission: " + android.Manifest.permission.MANAGE_SENSOR_PRIVACY); }

    @Override public boolean supportsSensorToggle(int toggleType, int sensor) {
        android.content.res.Resources r = ctx.getResources();
        if (toggleType == SensorPrivacyManager.TOGGLE_TYPE_SOFTWARE) {
            if (sensor == SensorPrivacyManager.Sensors.MICROPHONE) return r.getBoolean(com.android.internal.R.bool.config_supportsMicToggle);
            if (sensor == SensorPrivacyManager.Sensors.CAMERA) return r.getBoolean(com.android.internal.R.bool.config_supportsCamToggle);
        } else if (toggleType == SensorPrivacyManager.TOGGLE_TYPE_HARDWARE) {
            if (sensor == SensorPrivacyManager.Sensors.MICROPHONE) return r.getBoolean(com.android.internal.R.bool.config_supportsHardwareMicToggle);
            if (sensor == SensorPrivacyManager.Sensors.CAMERA) return r.getBoolean(com.android.internal.R.bool.config_supportsHardwareCamToggle);
        }
        throw new IllegalArgumentException("Invalid arguments. toggleType=" + toggleType + " sensor=" + sensor);
    }
    // no toggle ever changes: listeners are only checked
    @Override public void addSensorPrivacyListener(ISensorPrivacyListener l) { observe(); if (l == null) throw new NullPointerException("listener cannot be null"); }
    @Override public void addToggleSensorPrivacyListener(ISensorPrivacyListener l) { observe(); if (l == null) throw new IllegalArgumentException("listener cannot be null"); }
    @Override public void removeSensorPrivacyListener(ISensorPrivacyListener l) { observe(); if (l == null) throw new NullPointerException("listener cannot be null"); }
    @Override public void removeToggleSensorPrivacyListener(ISensorPrivacyListener l) { observe(); if (l == null) throw new IllegalArgumentException("listener cannot be null"); }
    @Override public boolean isSensorPrivacyEnabled() { observe(); return false; }
    @Override public boolean isToggleSensorPrivacyEnabled(int toggleType, int sensor) { observe(); return false; }
    @Override public boolean isCombinedToggleSensorPrivacyEnabled(int sensor) { return isToggleSensorPrivacyEnabled(SensorPrivacyManager.TOGGLE_TYPE_SOFTWARE, sensor); }
    @Override public int getToggleSensorPrivacyState(int toggleType, int sensor) { observe(); return SensorPrivacyManager.StateTypes.DISABLED; }
    @Override public boolean isCameraPrivacyEnabled(String pkg) { observe(); return false; }
    @Override public java.util.List<String> getCameraPrivacyAllowlist() { observe(); return new java.util.ArrayList<>(); }
    @Override public boolean requiresAuthentication() { observe(); return ctx.getResources().getBoolean(com.android.internal.R.bool.config_sensorPrivacyRequiresAuthentication); }
    @Override public void showSensorUseDialog(int sensor) {
        if (android.os.Binder.getCallingUid() != android.os.Process.SYSTEM_UID) throw new SecurityException("Can only be called by the system uid");
    }
    // changes: the permission as there, then not built
    @Override public void setSensorPrivacy(boolean enable) { manage(); throw new UnsupportedOperationException("sensor privacy toggles: not on this device"); }
    @Override public void setToggleSensorPrivacy(int userId, int source, int sensor, boolean enable) { manage(); throw new UnsupportedOperationException("sensor privacy toggles: not on this device"); }
    @Override public void setToggleSensorPrivacyForProfileGroup(int userId, int source, int sensor, boolean enable) { manage(); throw new UnsupportedOperationException("sensor privacy toggles: not on this device"); }
    @Override public void setToggleSensorPrivacyState(int userId, int source, int sensor, int state) { manage(); throw new UnsupportedOperationException("sensor privacy toggles: not on this device"); }
    @Override public void setToggleSensorPrivacyStateForProfileGroup(int userId, int source, int sensor, int state) { manage(); throw new UnsupportedOperationException("sensor privacy toggles: not on this device"); }
    @Override public void setCameraPrivacyAllowlist(java.util.List<String> allowlist) { manage(); throw new UnsupportedOperationException("sensor privacy toggles: not on this device"); }
    @Override public void suppressToggleSensorPrivacyReminders(int userId, int sensor, android.os.IBinder token, boolean suppress) { manage(); java.util.Objects.requireNonNull(token); }
}
