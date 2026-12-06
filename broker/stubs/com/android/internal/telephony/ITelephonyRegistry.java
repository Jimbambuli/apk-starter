package com.android.internal.telephony;
import android.telephony.*;
import java.util.*;
public interface ITelephonyRegistry extends android.os.IInterface {
    void listenWithEventList(boolean renounceFine, boolean renounceCoarse, int subId, String pkg, String feature, IPhoneStateListener cb, int[] events, boolean notifyNow) throws android.os.RemoteException;
    void addOnSubscriptionsChangedListener(String pkg, String feature, IOnSubscriptionsChangedListener cb) throws android.os.RemoteException;
    void addOnOpportunisticSubscriptionsChangedListener(String pkg, String feature, IOnSubscriptionsChangedListener cb) throws android.os.RemoteException;
    void removeOnSubscriptionsChangedListener(String pkg, IOnSubscriptionsChangedListener cb) throws android.os.RemoteException;
    void addCarrierConfigChangeListener(ICarrierConfigChangeListener l, String pkg, String feature) throws android.os.RemoteException;
    void removeCarrierConfigChangeListener(ICarrierConfigChangeListener l, String pkg) throws android.os.RemoteException;
    void addCarrierPrivilegesCallback(int phoneId, ICarrierPrivilegesCallback cb, String pkg, String feature) throws android.os.RemoteException;
    void removeCarrierPrivilegesCallback(ICarrierPrivilegesCallback cb, String pkg) throws android.os.RemoteException;
    void addSatelliteStateChangeListener(ISatelliteStateChangeListener l, String pkg, String feature) throws android.os.RemoteException;
    void removeSatelliteStateChangeListener(ISatelliteStateChangeListener l, String pkg) throws android.os.RemoteException;
    abstract class Stub extends android.os.Binder implements ITelephonyRegistry {
        public Stub() {}
        public android.os.IBinder asBinder() { return this; }
    }
    void notifyCallStateForAllSubs(int state, String incomingNumber) throws android.os.RemoteException;
}
