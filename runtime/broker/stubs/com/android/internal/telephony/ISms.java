package com.android.internal.telephony;
import android.telephony.*;
import java.util.*;
import android.app.PendingIntent;
import android.net.Uri;
import android.os.Bundle;
public interface ISms extends android.os.IInterface {
    void receiver(String action, int uid) throws android.os.RemoteException;
    void sendStoredText(int sub, String pkg, String tag, Uri u, String sc, PendingIntent sent, PendingIntent delivered) throws android.os.RemoteException;
    void sendStoredMultipartText(int sub, String pkg, String tag, Uri u, String sc, List<PendingIntent> sent, List<PendingIntent> delivered) throws android.os.RemoteException;
    void sendTextForSubscriber(int sub, String pkg, String tag, String to, String sc, String text, PendingIntent sent, PendingIntent delivered, boolean persist, long messageId) throws android.os.RemoteException;
    void sendTextForSubscriberWithOptions(int sub, String pkg, String tag, String to, String sc, String text, PendingIntent sent, PendingIntent delivered, boolean persist, int priority, boolean more, int validity) throws android.os.RemoteException;
    void sendMultipartTextForSubscriber(int sub, String pkg, String tag, String to, String sc, List<String> parts, List<PendingIntent> sent, List<PendingIntent> delivered, boolean persist, long messageId) throws android.os.RemoteException;
    void sendMultipartTextForSubscriberWithOptions(int sub, String pkg, String tag, String to, String sc, List<String> parts, List<PendingIntent> sent, List<PendingIntent> delivered, boolean persist, int priority, boolean more, int validity) throws android.os.RemoteException;
    void sendDataForSubscriber(int sub, String pkg, String tag, String to, String sc, int port, byte[] data, PendingIntent sent, PendingIntent delivered) throws android.os.RemoteException;
    int getPreferredSmsSubscription() throws android.os.RemoteException;
    boolean isSmsSimPickActivityNeeded(int sub) throws android.os.RemoteException;
    boolean isSMSPromptEnabled() throws android.os.RemoteException;
    boolean isImsSmsSupportedForSubscriber(int sub) throws android.os.RemoteException;
    String getImsSmsFormatForSubscriber(int sub) throws android.os.RemoteException;
    int getPremiumSmsPermission(String pkg) throws android.os.RemoteException;
    int getPremiumSmsPermissionForSubscriber(int sub, String pkg) throws android.os.RemoteException;
    Bundle getCarrierConfigValuesForSubscriber(int sub) throws android.os.RemoteException;
    List<SmsRawData> getAllMessagesFromIccEfForSubscriber(int sub, String pkg) throws android.os.RemoteException;
    String getSmscAddressFromIccEfForSubscriber(int sub, String pkg) throws android.os.RemoteException;
    int getSmsCapacityOnIccForSubscriber(int sub) throws android.os.RemoteException;
    int checkSmsShortCodeDestination(int sub, String pkg, String feature, String to, String country) throws android.os.RemoteException;
    String createAppSpecificSmsToken(int sub, String pkg, PendingIntent i) throws android.os.RemoteException;
    String createAppSpecificSmsTokenWithPackageInfo(int sub, String pkg, String prefixes, PendingIntent i) throws android.os.RemoteException;
    long getWapMessageSize(String url) throws android.os.RemoteException;
    abstract class Stub extends android.os.Binder implements ISms {
        public Stub() {}
        public android.os.IBinder asBinder() { return this; }
    }
}
