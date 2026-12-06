package io.github.jimbambuli.ahl.dev;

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

    static class Cb extends TelephonyCallback implements TelephonyCallback.ServiceStateListener, TelephonyCallback.DataConnectionStateListener,
            TelephonyCallback.SignalStrengthsListener, TelephonyCallback.CellInfoListener {
        final TelephonyManager tm;
        Cb(TelephonyManager tm) { this.tm = tm; }
        @Override public void onServiceStateChanged(ServiceState s) { log("cb service " + s.getState() + " " + s.getOperatorAlphaLong() + " roaming " + s.getRoaming() + " manager " + tm.getNetworkOperatorName()); }
        @Override public void onDataConnectionStateChanged(int s, int t) { log("cb data " + s + " " + t); }
        @Override public void onSignalStrengthsChanged(android.telephony.SignalStrength s) { log("cb signal " + s.getLevel() + " " + s.getCellSignalStrengths()); }
        @Override public void onCellInfoChanged(java.util.List<android.telephony.CellInfo> l) { log("cb cells " + l); }
    }
    static class Call extends TelephonyCallback implements TelephonyCallback.CallStateListener {
        @Override public void onCallStateChanged(int s) { log("cb call " + s); }
    }
    // TelephonyCallback's binder holds its callback weakly (IPhoneStateListenerStub): the app keeps them
    static Object keep, keepCall;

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
                t("enabled", tm::isDataEnabled); t("signal", () -> tm.getSignalStrength().getLevel() + " " + tm.getSignalStrength().getCellSignalStrengths()); t("cells", () -> { StringBuilder b = new StringBuilder(); for (android.telephony.CellInfo i : tm.getAllCellInfo()) { b.append(i.getClass().getSimpleName()).append(' ').append(i.isRegistered());
                    if (i.getCellIdentity() instanceof android.telephony.CellIdentityLte) { android.telephony.CellIdentityLte x = (android.telephony.CellIdentityLte) i.getCellIdentity(); b.append(" ci ").append(x.getCi()).append(" tac ").append(x.getTac()).append(' ').append(x.getMccString()).append(x.getMncString()).append(" pci ").append(x.getPci()).append(" earfcn ").append(x.getEarfcn()).append("; "); } } return b; }); t("voicemail", tm::getVoiceMailNumber); t("config", () -> tm.getCarrierConfig().size() > 100);
                t("privileges", tm::hasCarrierPrivileges); t("carrier", () -> tm.getSimCarrierId() + " " + tm.getSimCarrierIdName() + " " + tm.getSimSpecificCarrierId() + " " + tm.getSimSpecificCarrierIdName() + " " + tm.getCarrierIdFromSimMccMnc());
                t("subs", () -> { StringBuilder s = new StringBuilder(); for (SubscriptionInfo i : sm.getActiveSubscriptionInfoList()) s.append(i.getSubscriptionId()).append(' ').append(i.getSimSlotIndex()).append(' ').append(i.getDisplayName()).append(' ').append(i.getMccString()).append(i.getMncString()).append(' ').append(i.getCountryIso()).append(" num ").append(i.getNumber()).append(" icc ").append(i.getIccId()); return s; });
                t("default", () -> SubscriptionManager.getDefaultSubscriptionId() + " " + SubscriptionManager.getDefaultSmsSubscriptionId() + " " + SubscriptionManager.getDefaultDataSubscriptionId() + " " + SubscriptionManager.getSlotIndex(1) + " " + sm.getActiveSubscriptionInfoCount() + " " + sm.getActiveSubscriptionInfoCountMax());
                t("number", () -> sm.getPhoneNumber(1));
                t("smsub", () -> SmsManager.getDefault().getSubscriptionId() + " " + SmsManager.getDefaultSmsSubscriptionId());
                break;
            case "watch":
                a.runOnUiThread(() -> {
                    t("watch", () -> { keep = new Cb(tm); tm.registerTelephonyCallback(a.getMainExecutor(), (Cb) keep); return "ok"; });
                    t("watchcall", () -> { keepCall = new Call(); tm.registerTelephonyCallback(a.getMainExecutor(), (Call) keepCall); return "ok"; });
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
            case "token": t("token", () -> SmsManager.getDefault().createAppSpecificSmsToken(pi("token"))); break;
            case "report": t("report", () -> { SmsManager.getDefault().sendTextMessage("+41791234567", null, "Bericht", pi("bericht"), pi("zugestellt")); return "sent"; }); break;
            case "datasms": t("datasms", () -> { SmsManager.getDefault().sendDataMessage("+41791234567", null, (short) 9, new byte[] {1}, pi("data"), null); return "sent"; }); break;
            case "inbox": t("inbox", () -> {
                StringBuilder s = new StringBuilder();
                try (android.database.Cursor k = a.getContentResolver().query(android.provider.Telephony.Sms.CONTENT_URI, new String[] {"type", "address", "body", "creator"}, null, null, "_id")) {
                    if (k == null) return null;
                    while (k.moveToNext()) s.append(k.getInt(0)).append(' ').append(k.getString(1)).append(' ').append(k.getString(2)).append(' ').append(k.getString(3)).append("; ");
                }
                return s; }); break;
            case "threads": t("threads", () -> { try (android.database.Cursor k = a.getContentResolver().query(Uri.parse("content://mms-sms/conversations?simple=true"), null, null, null, null)) { return k == null ? null : k.getCount(); } }); break;
            case "write": t("write", () -> {
                android.content.ContentValues v = new android.content.ContentValues();
                v.put("address", "+41790000002"); v.put("body", "geschrieben"); v.put("thread_id", android.provider.Telephony.Threads.getOrCreateThreadId(a, "+41790000002"));
                return a.getContentResolver().insert(android.provider.Telephony.Sms.Inbox.CONTENT_URI, v); }); break;
            case "role": t("role", () -> { android.app.role.RoleManager r = a.getSystemService(android.app.role.RoleManager.class); return r.isRoleAvailable("android.app.role.SMS") + " " + r.isRoleHeld("android.app.role.SMS") + " " + android.provider.Telephony.Sms.getDefaultSmsPackage(a); }); break;
            case "grab": t("grab", () -> android.app.role.RoleManager.class.getMethod("addRoleHolderFromController", String.class, String.class).invoke(a.getSystemService(android.app.role.RoleManager.class), "android.app.role.SMS", a.getPackageName())); break;
            case "askrole": a.runOnUiThread(() -> a.startActivityForResult(a.getSystemService(android.app.role.RoleManager.class).createRequestRoleIntent("android.app.role.SMS"), 7)); break;
            case "call": t("call", () -> { a.getSystemService(TelecomManager.class).placeCall(Uri.fromParts("tel", "+41791234567", null), null); return "placed"; }); break;
            case "ussd": t("ussd", () -> { tm.sendUssdRequest("*130#", new TelephonyManager.UssdResponseCallback() {
                    @Override public void onReceiveUssdResponse(TelephonyManager t, String r, CharSequence m) { log("ussd ok " + r + " " + m); }
                    @Override public void onReceiveUssdResponseFailed(TelephonyManager t, String r, int code) { log("ussd failed " + r + " " + code); } }, new android.os.Handler(android.os.Looper.getMainLooper())); return "sent"; }); break;
            case "pin": t("pin", () -> TelephonyManager.class.getMethod("supplyPinReportResult", String.class).invoke(tm, "1234")); break;
            case "incall": t("incall", () -> a.getSystemService(TelecomManager.class).isInCall() + " " + a.getSystemService(TelecomManager.class).getDefaultDialerPackage()); break;
            case "dial": t("dial", () -> { a.startActivity(new Intent(Intent.ACTION_DIAL, Uri.parse("tel:%2B41791111111"))); return "started"; }); break;
            case "action": t("action", () -> { a.startActivity(new Intent(Intent.ACTION_CALL, Uri.parse("tel:117"))); return "started"; }); break;
            default: throw new IllegalArgumentException(c);
        }
    }
    PendingIntent pi(String s) { return PendingIntent.getBroadcast(a, s.hashCode(), new Intent(a, Sms.class).setAction(s), PendingIntent.FLAG_MUTABLE); }
}
