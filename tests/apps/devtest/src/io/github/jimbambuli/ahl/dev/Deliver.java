package io.github.jimbambuli.ahl.dev;

import android.content.BroadcastReceiver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.provider.Telephony;
import android.telephony.SmsMessage;

/** SMS_DELIVER: the default SMS app stores the message. */
public class Deliver extends BroadcastReceiver {
    @Override public void onReceive(Context c, Intent i) {
        StringBuilder s = new StringBuilder(); String from = null;
        for (SmsMessage x : Telephony.Sms.Intents.getMessagesFromIntent(i)) { s.append(x.getMessageBody()); from = x.getOriginatingAddress(); }
        ContentValues v = new ContentValues();
        v.put("address", from); v.put("body", s.toString()); v.put("thread_id", Telephony.Threads.getOrCreateThreadId(c, from));
        String f = from;
        Main.try_("tel delivered", () -> f + " " + s + " " + c.getContentResolver().insert(Telephony.Sms.Inbox.CONTENT_URI, v));
    }
}
