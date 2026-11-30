package org.wegc.dev;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.telecom.TelecomManager;
import android.telephony.*;
import java.util.ArrayList;
import java.util.Map;

class Tel implements Main.Cmd {
    final Activity a;
    Tel(Activity a) { this.a = a; }
    static void log(String s) { Main.log("tel " + s); }
    static void t(String n, Main.X x) { Main.try_("tel " + n, x); }

    static class Cb extends TelephonyCallback implements TelephonyCallback.ServiceStateListener, TelephonyCallback.DataConnectionStateListener {
        final TelephonyManager tm;
        Cb(TelephonyManager tm) { this.tm = tm; }
        @Override public void onServiceStateChanged(ServiceState s) { log("cb service " + s.getState() + " " + s.getOperatorAlphaLong() + " roaming " + s.getRoaming() + " manager " + tm.getNetworkOperatorName()); }
        @Override public void onDataConnectionStateChanged(int s, int t) { log("cb data " + s + " " + t); }
    }
    static class Call extends TelephonyCallback implements TelephonyCallback.CallStateListener {
        @Override public void onCallStateChanged(int s) { log("cb call " + s); }
    }
    static Object keep;

    public void run(String c) {
        TelephonyManager tm = a.getSystemService(TelephonyManager.class);
        SubscriptionManager sm = a.getSystemService(SubscriptionManager.class);
        PackageManager pm = a.getPackageManager();
        switch (c) {
            case "state":
                log("features " + pm.hasSystemFeature(PackageManager.FEATURE_TELEPHONY) + " " + pm.hasSystemFeature(PackageManager.FEATURE_TELEPHONY_GSM) + " " + pm.hasSystemFeature(PackageManager.FEATURE_TELEPHONY_MESSAGING)
                        + " " + pm.hasSystemFeature(PackageManager.FEATURE_TELEPHONY_CALLING) + " " + pm.hasSystemFeature(PackageManager.FEATURE_TELEPHONY_CDMA));
                t("sim", tm::getSimState); t("icc", tm::hasIccCard); t("phonetype", tm::getPhoneType); t("simop", () -> tm.getSimOperator() + "/" + tm.getSimOperatorName() + "/" + tm.getSimCountryIso());
                t("netop", () -> tm.getNetworkOperator() + "/" + tm.getNetworkOperatorName() + "/" + tm.getNetworkCountryIso()); t("roaming", tm::isNetworkRoaming);
                t("datatype", tm::getDataNetworkType); t("voicetype", tm::getVoiceNetworkType); t("data", tm::getDataState); t("service", () -> tm.getServiceState().getState() + " " + tm.getServiceState().getOperatorNumeric());
                t("line1", tm::getLine1Number); t("imei", tm::getImei); t("imsi", tm::getSubscriberId); t("iccid", tm::getSimSerialNumber); t("capable", () -> tm.isSmsCapable() + " " + tm.isVoiceCapable() + " " + tm.isDataCapable());
                t("emergency", () -> { StringBuilder s = new StringBuilder(); for (Map.Entry<Integer, java.util.List<android.telephony.emergency.EmergencyNumber>> e : tm.getEmergencyNumberList().entrySet()) for (android.telephony.emergency.EmergencyNumber n : e.getValue()) s.append(e.getKey()).append(':').append(n.getNumber()).append(' '); return s; });
                t("is112", () -> tm.isEmergencyNumber("112") + " " + tm.isEmergencyNumber("0791234567")); t("callstate", tm::getCallState); t("count", () -> tm.getActiveModemCount() + " " + tm.getSupportedModemCount());
                t("enabled", tm::isDataEnabled); t("signal", tm::getSignalStrength); t("cells", tm::getAllCellInfo); t("voicemail", tm::getVoiceMailNumber); t("config", () -> tm.getCarrierConfig().size() > 100);
                t("privileges", tm::hasCarrierPrivileges); t("carrier", tm::getSimCarrierId);
                t("subs", () -> { StringBuilder s = new StringBuilder(); for (SubscriptionInfo i : sm.getActiveSubscriptionInfoList()) s.append(i.getSubscriptionId()).append(' ').append(i.getSimSlotIndex()).append(' ').append(i.getDisplayName()).append(' ').append(i.getMccString()).append(i.getMncString()).append(' ').append(i.getCountryIso()).append(" num ").append(i.getNumber()).append(" icc ").append(i.getIccId()); return s; });
                t("default", () -> SubscriptionManager.getDefaultSubscriptionId() + " " + SubscriptionManager.getDefaultSmsSubscriptionId() + " " + SubscriptionManager.getDefaultDataSubscriptionId() + " " + SubscriptionManager.getSlotIndex(1) + " " + sm.getActiveSubscriptionInfoCount() + " " + sm.getActiveSubscriptionInfoCountMax());
                t("number", () -> sm.getPhoneNumber(1));
                t("smsub", () -> SmsManager.getDefault().getSubscriptionId() + " " + SmsManager.getDefaultSmsSubscriptionId());
                break;
            case "watch":
                a.runOnUiThread(() -> {
                    t("watch", () -> { keep = new Cb(tm); tm.registerTelephonyCallback(a.getMainExecutor(), (Cb) keep); return "ok"; });
                    t("watchcall", () -> { tm.registerTelephonyCallback(a.getMainExecutor(), new Call()); return "ok"; });
                    t("listen", () -> { tm.listen(new PhoneStateListener() { @Override public void onServiceStateChanged(ServiceState s) { log("listener service " + s.getState()); } }, PhoneStateListener.LISTEN_SERVICE_STATE); return "ok"; });
                    t("watchsub", () -> { sm.addOnSubscriptionsChangedListener(a.getMainExecutor(), new SubscriptionManager.OnSubscriptionsChangedListener() { @Override public void onSubscriptionsChanged() { log("subs changed " + SubscriptionManager.getDefaultSubscriptionId()); } }); return "ok"; });
                });
                break;
            case "recv": a.registerReceiver(new Sms(), new IntentFilter("android.provider.Telephony.SMS_RECEIVED"), Context.RECEIVER_EXPORTED); break;
            case "send": t("send", () -> { SmsManager.getDefault().sendTextMessage("+41791234567", null, "Grüezi €", pi("eins"), null); return "sent"; }); break;
            case "multi": t("multi", () -> {
                String l = new String(new char[200]).replace('\0', 'x');
                ArrayList<String> p = SmsManager.getDefault().divideMessage(l); ArrayList<PendingIntent> i = new ArrayList<>();
                for (int k = 0; k < p.size(); k++) i.add(pi("teil" + k));
                SmsManager.getDefault().sendMultipartTextMessage("+41791234567", null, p, i, null); return p.size(); }); break;
            case "datasms": t("datasms", () -> { SmsManager.getDefault().sendDataMessage("+41791234567", null, (short) 9, new byte[] {1}, pi("data"), null); return "sent"; }); break;
            case "call": t("call", () -> { a.getSystemService(TelecomManager.class).placeCall(Uri.fromParts("tel", "+41791234567", null), null); return "placed"; }); break;
            case "incall": t("incall", () -> a.getSystemService(TelecomManager.class).isInCall() + " " + a.getSystemService(TelecomManager.class).getDefaultDialerPackage()); break;
            case "dial": t("dial", () -> { a.startActivity(new Intent(Intent.ACTION_DIAL, Uri.parse("tel:%2B41791111111"))); return "started"; }); break;
            case "action": t("action", () -> { a.startActivity(new Intent(Intent.ACTION_CALL, Uri.parse("tel:117"))); return "started"; }); break;
            default: throw new IllegalArgumentException(c);
        }
    }
    PendingIntent pi(String s) { return PendingIntent.getBroadcast(a, s.hashCode(), new Intent(a, Sms.class).setAction(s), PendingIntent.FLAG_MUTABLE); }
}
