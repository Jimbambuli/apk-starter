package com.android.internal.telecom;
import android.content.pm.ParceledListSlice;
import android.net.Uri;
import android.os.Bundle;
import android.telecom.PhoneAccountHandle;
import android.telephony.*;
import com.android.internal.telephony.*;
import java.util.*;
public interface ITelecomService extends android.os.IInterface {
    void placeCall(Uri handle, Bundle extras, String pkg, String feature) throws android.os.RemoteException;
    boolean isInCall(String pkg, String feature) throws android.os.RemoteException;
    boolean isInManagedCall(String pkg, String feature) throws android.os.RemoteException;
    boolean isRinging(String pkg) throws android.os.RemoteException;
    int getCallState() throws android.os.RemoteException;
    int getCallStateUsingPackage(String pkg, String feature) throws android.os.RemoteException;
    boolean endCall(String pkg) throws android.os.RemoteException;
    void acceptRingingCall(String pkg) throws android.os.RemoteException;
    void silenceRinger(String pkg) throws android.os.RemoteException;
    void showInCallScreen(boolean pad, String pkg, String feature) throws android.os.RemoteException;
    void cancelMissedCallsNotification(String pkg) throws android.os.RemoteException;
    String getDefaultDialerPackage(String pkg) throws android.os.RemoteException;
    String getDefaultDialerPackageForUser(int user) throws android.os.RemoteException;
    String getSystemDialerPackage(String pkg) throws android.os.RemoteException;
    PhoneAccountHandle getDefaultOutgoingPhoneAccount(String scheme, String pkg, String feature) throws android.os.RemoteException;
    PhoneAccountHandle getUserSelectedOutgoingPhoneAccount(String pkg) throws android.os.RemoteException;
    PhoneAccountHandle getSimCallManager(int sub, String pkg) throws android.os.RemoteException;
    android.telecom.PhoneAccount getPhoneAccount(PhoneAccountHandle h, String pkg) throws android.os.RemoteException;
    ParceledListSlice<PhoneAccountHandle> getCallCapablePhoneAccounts(boolean disabled, String pkg, String feature, boolean all) throws android.os.RemoteException;
    ParceledListSlice<PhoneAccountHandle> getSelfManagedPhoneAccounts(String pkg, String feature) throws android.os.RemoteException;
    ParceledListSlice<PhoneAccountHandle> getOwnSelfManagedPhoneAccounts(String pkg, String feature) throws android.os.RemoteException;
    boolean isVoiceMailNumber(PhoneAccountHandle h, String number, String pkg, String feature) throws android.os.RemoteException;
    String getVoiceMailNumber(PhoneAccountHandle h, String pkg, String feature) throws android.os.RemoteException;
    String getLine1Number(PhoneAccountHandle h, String pkg, String feature) throws android.os.RemoteException;
    boolean isTtySupported(String pkg, String feature) throws android.os.RemoteException;
    int getCurrentTtyMode(String pkg, String feature) throws android.os.RemoteException;
    boolean isIncomingCallPermitted(PhoneAccountHandle h, String pkg) throws android.os.RemoteException;
    boolean isOutgoingCallPermitted(PhoneAccountHandle h, String pkg) throws android.os.RemoteException;
    boolean isInEmergencyCall() throws android.os.RemoteException;
    boolean handlePinMmi(String dial, String pkg) throws android.os.RemoteException;
    void registerPhoneAccount(android.telecom.PhoneAccount account, String pkg) throws android.os.RemoteException;
    void unregisterPhoneAccount(PhoneAccountHandle h, String pkg) throws android.os.RemoteException;
    void addNewIncomingCall(PhoneAccountHandle h, Bundle extras, String pkg) throws android.os.RemoteException;
    void addCall(android.telecom.CallAttributes a, ICallEventCallback cb, String callId, String pkg) throws android.os.RemoteException;
    ParceledListSlice<android.telecom.PhoneAccount> getRegisteredPhoneAccounts(String pkg, String feature) throws android.os.RemoteException;
    void setTestDefaultDialer(String pkg) throws android.os.RemoteException;
    void setSystemDialer(android.content.ComponentName cn) throws android.os.RemoteException;
    boolean enablePhoneAccount(PhoneAccountHandle h, boolean enabled) throws android.os.RemoteException;
    ParceledListSlice<android.telecom.PhoneAccount> getAllPhoneAccounts() throws android.os.RemoteException;
    ParceledListSlice<PhoneAccountHandle> getAllPhoneAccountHandles() throws android.os.RemoteException;
    void cleanupStuckCalls() throws android.os.RemoteException;
    void resetCarMode() throws android.os.RemoteException;
    void waitOnHandlers() throws android.os.RemoteException;
    abstract class Stub extends android.os.Binder implements ITelecomService {
        public Stub() {}
        public android.os.IBinder asBinder() { return this; }
    }
}
