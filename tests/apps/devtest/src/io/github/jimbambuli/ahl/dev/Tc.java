package io.github.jimbambuli.ahl.dev;

import android.app.Activity;
import android.content.ComponentName;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.OutcomeReceiver;
import android.telecom.CallAttributes;
import android.telecom.CallControl;
import android.telecom.CallControlCallback;
import android.telecom.CallEndpoint;
import android.telecom.CallEventCallback;
import android.telecom.CallException;
import android.telecom.DisconnectCause;
import android.telecom.PhoneAccount;
import android.telecom.PhoneAccountHandle;
import android.telecom.TelecomManager;
import java.util.List;
import java.util.function.Consumer;

/** Telecom as a VoIP app uses it: a self-managed account, calls through its ConnectionService (TcService), a conference,
 *  and a transactional call; the default dialer's InCallService (TcInCall) sees them. */
class Tc implements Main.Cmd {
    final Activity a;
    Tc(Activity a) { this.a = a; }
    static void log(String s) { Main.log("tc " + s); }
    static PhoneAccountHandle handle(android.content.Context c) { return new PhoneAccountHandle(new ComponentName(c, TcService.class), "voip"); }

    public void run(String c) {
        TelecomManager tm = a.getSystemService(TelecomManager.class);
        PhoneAccountHandle h = handle(a);
        switch (c) {
            case "acct":
                log("feature " + a.getPackageManager().hasSystemFeature(PackageManager.FEATURE_TELECOM));
                Main.try_("tc register", () -> {
                    tm.registerPhoneAccount(PhoneAccount.builder(h, "Devtest").setCapabilities(PhoneAccount.CAPABILITY_SELF_MANAGED
                            | PhoneAccount.CAPABILITY_SUPPORTS_TRANSACTIONAL_OPERATIONS).build());
                    return tm.getOwnSelfManagedPhoneAccounts().size() + " " + tm.getPhoneAccount(h).isEnabled();
                });
                Main.try_("tc permitted", () -> tm.isIncomingCallPermitted(h) + " " + tm.isOutgoingCallPermitted(h));
                Main.try_("tc external", tm::isInManagedCall);
                break;
            case "in": {
                Bundle x = new Bundle();
                x.putParcelable(TelecomManager.EXTRA_INCOMING_CALL_ADDRESS, Uri.parse("sip:anna@example.org"));
                Main.try_("tc incoming", () -> { tm.addNewIncomingCall(h, x); return "ok"; });
                break;
            }
            case "out": {
                Bundle x = new Bundle();
                x.putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, h);
                Main.try_("tc outgoing", () -> { tm.placeCall(Uri.parse("sip:bert@example.org"), x); return "ok"; });
                break;
            }
            case "conf": Main.try_("tc conference", TcService::conference); break;
            case "end": Main.try_("tc end", TcService::end); break;
            case "tx": {
                CallAttributes ca = new CallAttributes.Builder(h, CallAttributes.DIRECTION_OUTGOING, "Carla", Uri.parse("sip:carla@example.org"))
                        .setCallCapabilities(CallAttributes.SUPPORTS_SET_INACTIVE).build();
                tm.addCall(ca, a.getMainExecutor(), new OutcomeReceiver<CallControl, CallException>() {
                    @Override public void onResult(CallControl cc) {
                        log("tx control " + cc.getCallId());
                        cc.setActive(a.getMainExecutor(), new Result("tx active", () ->
                                cc.disconnect(new DisconnectCause(DisconnectCause.LOCAL), a.getMainExecutor(), new Result("tx disconnect", null))));
                    }
                    @Override public void onError(CallException e) { log("tx error " + e.getCode()); }
                }, new CallControlCallback() {
                    public void onSetActive(Consumer<Boolean> w) { w.accept(true); }
                    public void onSetInactive(Consumer<Boolean> w) { w.accept(true); }
                    public void onAnswer(int v, Consumer<Boolean> w) { w.accept(true); }
                    public void onDisconnect(DisconnectCause d, Consumer<Boolean> w) { w.accept(true); }
                    public void onCallStreamingStarted(Consumer<Boolean> w) { w.accept(false); }
                }, new CallEventCallback() {
                    public void onCallEndpointChanged(CallEndpoint e) { log("tx endpoint " + e.getEndpointName()); }
                    public void onAvailableCallEndpointsChanged(List<CallEndpoint> l) {}
                    public void onMuteStateChanged(boolean m) {}
                    public void onCallStreamingFailed(int r) {}
                    public void onEvent(String e, Bundle x) {}
                });
                break;
            }
        }
    }
    /** An OutcomeReceiver that logs and runs the next step. */
    class Result implements OutcomeReceiver<Void, CallException> {
        final String what; final Runnable next;
        Result(String what, Runnable next) { this.what = what; this.next = next; }
        @Override public void onResult(Void v) { log(what + " ok"); if (next != null) next.run(); }
        @Override public void onError(CallException e) { log(what + " error " + e.getCode()); }
    }
}
