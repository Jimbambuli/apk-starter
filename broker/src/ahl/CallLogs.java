package ahl;

import android.content.ContentValues;
import android.net.Uri;
import android.provider.CallLog.Calls;
import android.telecom.DisconnectCause;
import android.telecom.PhoneAccountHandle;

/**
 * CallLogManager: an ended managed call goes to the call log (CallLog.Calls, authority call_log of ContactsProvider), as
 * CallLogUtils writes it: type from the direction and the cause, start (connect time, else creation), duration, the account.
 * Off the caller's thread. Without the provider in the image nothing is written (logged).
 */
final class CallLogs {
    private CallLogs() {}
    static void log(boolean incoming, Uri address, PhoneAccountHandle h, long created, long connected, DisconnectCause cause) {
        int code = cause == null ? DisconnectCause.UNKNOWN : cause.getCode();
        if (code == DisconnectCause.CANCELED && !incoming) return;   // CallLogManager: an outgoing call never dialed is not logged
        int type = !incoming ? Calls.OUTGOING_TYPE : code == DisconnectCause.MISSED ? Calls.MISSED_TYPE
                : code == DisconnectCause.REJECTED ? Calls.REJECTED_TYPE : connected == 0 ? Calls.MISSED_TYPE : Calls.INCOMING_TYPE;
        String number = address == null ? "" : address.getSchemeSpecificPart();
        long start = connected != 0 ? connected : created, duration = connected != 0 ? (System.currentTimeMillis() - connected) / 1000 : 0;
        ContentValues v = new ContentValues();
        v.put(Calls.NUMBER, number);
        v.put(Calls.NUMBER_PRESENTATION, number.isEmpty() ? Calls.PRESENTATION_UNKNOWN : Calls.PRESENTATION_ALLOWED);
        v.put(Calls.TYPE, type);
        v.put(Calls.FEATURES, 0);
        v.put(Calls.DATE, start);
        v.put(Calls.DURATION, duration);
        v.put(Calls.NEW, 1);
        v.put(Calls.IS_READ, type == Calls.MISSED_TYPE ? 0 : 1);
        if (h != null) {
            v.put(Calls.PHONE_ACCOUNT_COMPONENT_NAME, h.getComponentName().flattenToString());
            v.put(Calls.PHONE_ACCOUNT_ID, h.getId());
        }
        v.put(Calls.ADD_FOR_ALL_USERS, 1);
        Scheduling.TIMER.execute(() -> {
            long t = android.os.Binder.clearCallingIdentity();
            try {
                Uri u = Broker.context.getContentResolver().insert(Calls.CONTENT_URI, v);
                D.log("broker: telecom: call log type " + type + " " + (u != null ? u : "not written"));
            } catch (RuntimeException e) { D.log("broker: telecom: call log type " + type + " not written: " + e.getMessage()); }
            finally { android.os.Binder.restoreCallingIdentity(t); }
        });
    }
}
