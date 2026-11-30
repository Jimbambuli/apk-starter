package com.android.internal.telephony;
import android.telephony.*;
import java.util.*;
import android.telecom.PhoneAccountHandle;
import android.telephony.emergency.EmergencyNumber;
public interface ITelephony extends android.os.IInterface {
    boolean hasIccCard() throws android.os.RemoteException;
    boolean hasIccCardUsingSlotIndex(int slot) throws android.os.RemoteException;
    int getSimStateForSlotIndex(int slot) throws android.os.RemoteException;
    int getNetworkTypeForSubscriber(int sub, String pkg, String feature) throws android.os.RemoteException;
    int getDataNetworkType(String pkg, String feature) throws android.os.RemoteException;
    int getDataNetworkTypeForSubscriber(int sub, String pkg, String feature) throws android.os.RemoteException;
    int getVoiceNetworkTypeForSubscriber(int sub, String pkg, String feature) throws android.os.RemoteException;
    String getNetworkCountryIsoForPhone(int phone) throws android.os.RemoteException;
    ServiceState getServiceStateForSlot(int slot, boolean renounceFine, boolean renounceCoarse, String pkg, String feature) throws android.os.RemoteException;
    int getDataState() throws android.os.RemoteException;
    int getDataStateForSubId(int sub) throws android.os.RemoteException;
    int getDataActivity() throws android.os.RemoteException;
    int getDataActivityForSubId(int sub) throws android.os.RemoteException;
    boolean isUserDataEnabled(int sub) throws android.os.RemoteException;
    boolean isDataEnabled(int sub) throws android.os.RemoteException;
    boolean isDataEnabledForReason(int sub, int reason) throws android.os.RemoteException;
    boolean isDataConnectivityPossible(int sub) throws android.os.RemoteException;
    boolean isDataRoamingEnabled(int sub) throws android.os.RemoteException;
    int getCallState() throws android.os.RemoteException;
    int getCallStateForSubscription(int sub, String pkg, String feature) throws android.os.RemoteException;
    boolean isRadioOnForSubscriberWithFeature(int sub, String pkg, String feature) throws android.os.RemoteException;
    String getImeiForSlot(int slot, String pkg, String feature) throws android.os.RemoteException;
    String getDeviceIdWithFeature(String pkg, String feature) throws android.os.RemoteException;
    String getPrimaryImei(String pkg, String feature) throws android.os.RemoteException;
    String getTypeAllocationCodeForSlot(int slot) throws android.os.RemoteException;
    String getLine1NumberForDisplay(int sub, String pkg, String feature) throws android.os.RemoteException;
    String getLine1AlphaTagForDisplay(int sub, String pkg, String feature) throws android.os.RemoteException;
    Map<Integer, List<EmergencyNumber>> getEmergencyNumberList(String pkg, String feature) throws android.os.RemoteException;
    boolean isEmergencyNumber(String number, boolean exact) throws android.os.RemoteException;
    SignalStrength getSignalStrength(int sub) throws android.os.RemoteException;
    List<CellInfo> getAllCellInfo(String pkg, String feature) throws android.os.RemoteException;
    CellIdentity getCellLocation(String pkg, String feature) throws android.os.RemoteException;
    int getCarrierPrivilegeStatus(int sub) throws android.os.RemoteException;
    int getCarrierPrivilegeStatusForUid(int sub, int uid) throws android.os.RemoteException;
    int checkCarrierPrivilegesForPackage(int sub, String pkg) throws android.os.RemoteException;
    int checkCarrierPrivilegesForPackageAnyPhone(String pkg) throws android.os.RemoteException;
    List<String> getPackagesWithCarrierPrivileges(int phone) throws android.os.RemoteException;
    List<String> getPackagesWithCarrierPrivilegesForAllPhones() throws android.os.RemoteException;
    int getSubscriptionCarrierId(int sub) throws android.os.RemoteException;
    String getSubscriptionCarrierName(int sub) throws android.os.RemoteException;
    boolean isConcurrentVoiceAndDataAllowed(int sub) throws android.os.RemoteException;
    boolean isWorldPhone(int sub, String pkg, String feature) throws android.os.RemoteException;
    boolean isTtyModeSupported() throws android.os.RemoteException;
    boolean isRttSupported(int sub) throws android.os.RemoteException;
    boolean isHearingAidCompatibilitySupported() throws android.os.RemoteException;
    boolean isVideoCallingEnabled(String pkg, String feature) throws android.os.RemoteException;
    boolean canChangeDtmfToneLength(int sub, String pkg, String feature) throws android.os.RemoteException;
    int isMultiSimSupported(String pkg, String feature) throws android.os.RemoteException;
    String getVisualVoicemailPackageName(String pkg, String feature, int sub) throws android.os.RemoteException;
    String[] getForbiddenPlmns(int sub, int app, String pkg, String feature) throws android.os.RemoteException;
    PhoneAccountHandle getPhoneAccountHandleForSubscriptionId(int sub) throws android.os.RemoteException;
    int getCardIdForDefaultEuicc(int sub, String pkg) throws android.os.RemoteException;
    String getSimLocaleForSubscriber(int sub) throws android.os.RemoteException;
    abstract class Stub extends android.os.Binder implements ITelephony {
        public Stub() {}
        public android.os.IBinder asBinder() { return this; }
    }
}
