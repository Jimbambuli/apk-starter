package io.github.jimbambuli.ahl.dev;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.provider.Telephony;
import android.telephony.SmsMessage;

/** SMS_RECEIVED (manifest, registered), the answers of sending. */
public class Sms extends BroadcastReceiver {
    @Override public void onReceive(Context c, Intent i) {
        String who = c.getPackageName() + " pid " + android.os.Process.myPid();
        if (i.getByteArrayExtra("pdu") != null) {   // a delivery intent: the status report
            SmsMessage r = SmsMessage.createFromPdu(i.getByteArrayExtra("pdu"), i.getStringExtra("format"));
            Main.log("tel report " + i.getAction() + " result " + getResultCode() + " status " + (r != null ? r.getStatus() + " report " + r.isStatusReportMessage() : "none"));
            return;
        }
        if (!Telephony.Sms.Intents.SMS_RECEIVED_ACTION.equals(i.getAction())) { Main.log("tel answer " + i.getAction() + " result " + getResultCode() + " " + i.getStringExtra("format") + " next " + i.getBooleanExtra("SendNextMsg", false)); return; }
        StringBuilder s = new StringBuilder(); String from = null; long at = 0;
        SmsMessage[] m = Telephony.Sms.Intents.getMessagesFromIntent(i);
        for (SmsMessage x : m) { s.append(x.getMessageBody()); from = x.getOriginatingAddress(); at = x.getTimestampMillis(); }
        Main.log("tel received " + who + " parts " + m.length + " from " + from + " at " + at + " length " + s.length() + " sub " + i.getIntExtra("android.telephony.extra.SUBSCRIPTION_INDEX", -9) + " smsc " + m[0].getServiceCenterAddress() + " text " + s);
    }
}
