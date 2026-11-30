package com.android.internal.telephony;
import android.telephony.*;
import java.util.*;
import android.os.UserHandle;
public interface ISub extends android.os.IInterface {
    List<SubscriptionInfo> getActiveSubscriptionInfoList(String pkg, String feature, boolean all) throws android.os.RemoteException;
    List<SubscriptionInfo> getAllSubInfoList(String pkg, String feature) throws android.os.RemoteException;
    List<SubscriptionInfo> getAvailableSubscriptionInfoList(String pkg, String feature) throws android.os.RemoteException;
    List<SubscriptionInfo> getAccessibleSubscriptionInfoList(String pkg) throws android.os.RemoteException;
    List<SubscriptionInfo> getOpportunisticSubscriptions(String pkg, String feature) throws android.os.RemoteException;
    List<SubscriptionInfo> getSubscriptionInfoListAssociatedWithUser(UserHandle u) throws android.os.RemoteException;
    SubscriptionInfo getActiveSubscriptionInfo(int sub, String pkg, String feature) throws android.os.RemoteException;
    SubscriptionInfo getActiveSubscriptionInfoForSimSlotIndex(int slot, String pkg, String feature) throws android.os.RemoteException;
    int getActiveSubInfoCount(String pkg, String feature, boolean all) throws android.os.RemoteException;
    int getActiveSubInfoCountMax() throws android.os.RemoteException;
    int getSlotIndex(int sub) throws android.os.RemoteException;
    int getPhoneId(int sub) throws android.os.RemoteException;
    int getSubId(int slot) throws android.os.RemoteException;
    int getDefaultSubId() throws android.os.RemoteException;
    int getDefaultSubIdAsUser(int user) throws android.os.RemoteException;
    int getDefaultDataSubId() throws android.os.RemoteException;
    int getDefaultVoiceSubId() throws android.os.RemoteException;
    int getDefaultVoiceSubIdAsUser(int user) throws android.os.RemoteException;
    int getDefaultSmsSubId() throws android.os.RemoteException;
    int getDefaultSmsSubIdAsUser(int user) throws android.os.RemoteException;
    int getActiveDataSubscriptionId() throws android.os.RemoteException;
    int getPreferredDataSubscriptionId() throws android.os.RemoteException;
    int[] getActiveSubIdList(boolean visible) throws android.os.RemoteException;
    boolean isActiveSubId(int sub, String pkg, String feature) throws android.os.RemoteException;
    boolean isSubscriptionEnabled(int sub) throws android.os.RemoteException;
    int getEnabledSubscriptionId(int slot) throws android.os.RemoteException;
    boolean canDisablePhysicalSubscription() throws android.os.RemoteException;
    String getSubscriptionProperty(int sub, String key, String pkg, String feature) throws android.os.RemoteException;
    String getPhoneNumber(int sub, int source, String pkg, String feature) throws android.os.RemoteException;
    String getPhoneNumberFromFirstAvailableSource(int sub, String pkg, String feature) throws android.os.RemoteException;
    UserHandle getSubscriptionUserHandle(int sub) throws android.os.RemoteException;
    boolean isSubscriptionAssociatedWithCallingUser(int sub, String pkg, String feature) throws android.os.RemoteException;
    boolean isSubscriptionAssociatedWithUser(int sub, UserHandle u) throws android.os.RemoteException;
    abstract class Stub extends android.os.Binder implements ISub {
        public Stub() {}
        public android.os.IBinder asBinder() { return this; }
    }
}
