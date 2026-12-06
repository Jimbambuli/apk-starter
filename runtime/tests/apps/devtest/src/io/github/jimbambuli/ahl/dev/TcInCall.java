package io.github.jimbambuli.ahl.dev;

import android.os.Bundle;
import android.telecom.Call;
import android.telecom.InCallService;
import java.util.List;

/** The default dialer's in-call service (with self-managed calls): answers a ringing call, sends extras and an RTT request
 *  to an active one, and logs what Telecom tells it. */
public class TcInCall extends InCallService {
    static final List<Call> CALLS = new java.util.concurrent.CopyOnWriteArrayList<>();
    static void log(String s) { Tc.log("incall " + s); }
    static String d(Call c) {
        Call.Details x = c.getDetails();
        return c.getState() + " " + x.getHandle() + " self " + x.hasProperty(Call.Details.PROPERTY_SELF_MANAGED) + " conference " + x.hasProperty(Call.Details.PROPERTY_CONFERENCE)
                + " children " + c.getChildren().size() + " hold " + x.can(Call.Details.CAPABILITY_HOLD) + " app " + x.getExtras().getString("app");
    }
    @Override public void onCallAdded(Call c) {
        CALLS.add(c);
        log("added " + d(c));
        c.registerCallback(new Call.Callback() {
            boolean once;
            @Override public void onStateChanged(Call c, int s) {
                log("state " + d(c));
                if (s == Call.STATE_ACTIVE && !once && c.getChildren().isEmpty() && c.getParent() == null) {
                    once = true;
                    Bundle x = new Bundle();
                    x.putString("incall", "hallo");
                    c.putExtras(x);
                    c.sendRttRequest();
                }
            }
            @Override public void onChildrenChanged(Call c, List<Call> l) { log("children " + l.size()); }
            @Override public void onParentChanged(Call c, Call p) { log("parent " + (p != null)); }
            @Override public void onRttInitiationFailure(Call c, int r) { log("rtt failed " + r); }
        });
        if (c.getState() == Call.STATE_RINGING) c.answer(android.telecom.VideoProfile.STATE_AUDIO_ONLY);
    }
    @Override public void onCallRemoved(Call c) { CALLS.remove(c); log("removed " + d(c)); }
    @Override public void onCallAudioStateChanged(android.telecom.CallAudioState s) { log("audio " + s.getRoute()); }
}
