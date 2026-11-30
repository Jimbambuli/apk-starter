package android.nfc;
import android.app.PendingIntent;
import android.content.IntentFilter;
import android.nfc.tech.*;
import android.os.Bundle;
import android.os.IBinder;
import java.util.*;
public interface INfcAdapter extends android.os.IInterface {
    void processDied(int uid, int pid, boolean last) throws android.os.RemoteException;
    int getState() throws android.os.RemoteException;
    INfcTag getNfcTagInterface() throws android.os.RemoteException;
    INfcCardEmulation getNfcCardEmulationInterface() throws android.os.RemoteException;
    INfcFCardEmulation getNfcFCardEmulationInterface() throws android.os.RemoteException;
    IT4tNdefNfcee getT4tNdefNfceeInterface() throws android.os.RemoteException;
    boolean enable(String pkg) throws android.os.RemoteException;
    boolean disable(boolean save, String pkg) throws android.os.RemoteException;
    int pausePolling(long ms) throws android.os.RemoteException;
    int resumePolling() throws android.os.RemoteException;
    void setForegroundDispatch(PendingIntent intent, IntentFilter[] filters, TechListParcel techs) throws android.os.RemoteException;
    void setAppCallback(IAppCallback cb) throws android.os.RemoteException;
    void setReaderMode(IBinder b, IAppCallback cb, int flags, Bundle extras, String pkg) throws android.os.RemoteException;
    boolean ignore(int handle, int debounceMs, ITagRemovedCallback cb) throws android.os.RemoteException;
    void verifyNfcPermission() throws android.os.RemoteException;
    boolean isNfcSecureEnabled() throws android.os.RemoteException;
    boolean deviceSupportsNfcSecure() throws android.os.RemoteException;
    boolean setNfcSecure(boolean v) throws android.os.RemoteException;
    NfcAntennaInfo getNfcAntennaInfo() throws android.os.RemoteException;
    boolean isControllerAlwaysOn() throws android.os.RemoteException;
    boolean isControllerAlwaysOnSupported() throws android.os.RemoteException;
    boolean isTagIntentAppPreferenceSupported() throws android.os.RemoteException;
    boolean isTagIntentAllowed(String pkg, int userId) throws android.os.RemoteException;
    boolean isReaderOptionEnabled() throws android.os.RemoteException;
    boolean isReaderOptionSupported() throws android.os.RemoteException;
    boolean isReaderModeAnnotationSupported() throws android.os.RemoteException;
    boolean isObserveModeSupported() throws android.os.RemoteException;
    boolean isObserveModeEnabled() throws android.os.RemoteException;
    boolean setObserveMode(boolean v, String pkg) throws android.os.RemoteException;
    boolean isExitFramesSupported() throws android.os.RemoteException;
    boolean isPowerSavingModeSupported() throws android.os.RemoteException;
    boolean isPowerSavingModeEnabled() throws android.os.RemoteException;
    boolean isWlcEnabled() throws android.os.RemoteException;
    boolean isTagPresent() throws android.os.RemoteException;
    void updateDiscoveryTechnology(IBinder b, int poll, int listen, String pkg) throws android.os.RemoteException;
    abstract class Stub extends android.os.Binder implements INfcAdapter {
        public Stub() {}
        public android.os.IBinder asBinder() { return this; }
    }
}
