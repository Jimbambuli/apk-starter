package com.android.internal.telephony;
import android.telephony.*;
import java.util.*;
public interface IPhoneSubInfo extends android.os.IInterface {
    String getSubscriberIdForSubscriber(int sub, String pkg, String feature) throws android.os.RemoteException;
    String getIccSerialNumberForSubscriber(int sub, String pkg, String feature) throws android.os.RemoteException;
    String getImeiForSubscriber(int sub, String pkg, String feature) throws android.os.RemoteException;
    String getLine1NumberForSubscriber(int sub, String pkg, String feature) throws android.os.RemoteException;
    String getMsisdnForSubscriber(int sub, String pkg, String feature) throws android.os.RemoteException;
    String getLine1AlphaTagForSubscriber(int sub, String pkg, String feature) throws android.os.RemoteException;
    String getDeviceSvnUsingSubId(int sub, String pkg, String feature) throws android.os.RemoteException;
    String getNaiForSubscriber(int sub, String pkg, String feature) throws android.os.RemoteException;
    String getGroupIdLevel1ForSubscriber(int sub, String pkg, String feature) throws android.os.RemoteException;
    String getVoiceMailNumberForSubscriber(int sub, String pkg, String feature) throws android.os.RemoteException;
    String getVoiceMailAlphaTagForSubscriber(int sub, String pkg, String feature) throws android.os.RemoteException;
    String getDeviceIdForPhone(int phone, String pkg, String feature) throws android.os.RemoteException;
    abstract class Stub extends android.os.Binder implements IPhoneSubInfo {
        public Stub() {}
        public android.os.IBinder asBinder() { return this; }
    }
}
