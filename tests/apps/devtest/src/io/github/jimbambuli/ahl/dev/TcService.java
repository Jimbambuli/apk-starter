package io.github.jimbambuli.ahl.dev;

import android.os.Bundle;
import android.telecom.Conference;
import android.telecom.Connection;
import android.telecom.ConnectionRequest;
import android.telecom.ConnectionService;
import android.telecom.DisconnectCause;
import android.telecom.PhoneAccountHandle;
import java.util.ArrayList;
import java.util.List;

/** The self-managed ConnectionService of Tc: its calls become active when answered or placed, can be held and merged. */
public class TcService extends ConnectionService {
    static TcService one;
    static final List<Conn> calls = new ArrayList<>();
    static final List<Conference> conferences = new ArrayList<>();
    static void log(String s) { Tc.log("cs " + s); }

    @Override public void onCreate() { super.onCreate(); one = this; }
    class Conn extends Connection {
        final String name;
        Conn(String name) {
            this.name = name;
            setConnectionProperties(PROPERTY_SELF_MANAGED);
            setConnectionCapabilities(CAPABILITY_HOLD | CAPABILITY_SUPPORT_HOLD | CAPABILITY_MUTE);
            setAudioModeIsVoip(true);
            Bundle x = new Bundle();
            x.putString("app", name);
            putExtras(x);
        }
        @Override public void onAnswer(int video) { log(name + " answer"); setActive(); }
        @Override public void onHold() { log(name + " hold"); setOnHold(); }
        @Override public void onUnhold() { log(name + " unhold"); setActive(); }
        @Override public void onDisconnect() { log(name + " disconnect"); end(this); }
        @Override public void onExtrasChanged(Bundle x) { log(name + " extras " + x.getString("incall")); }
        @Override public void onStartRtt(RttTextStream s) { log(name + " rtt"); sendRttInitiationFailure(RttModifyStatus.SESSION_MODIFY_REQUEST_FAIL); }
        @Override public void onCallAudioStateChanged(android.telecom.CallAudioState s) { log(name + " audio route " + s.getRoute()); }
    }
    static void end(Connection c) { c.setDisconnected(new DisconnectCause(DisconnectCause.LOCAL)); c.destroy(); synchronized (calls) { calls.remove(c); } }
    @Override public Connection onCreateIncomingConnection(PhoneAccountHandle h, ConnectionRequest r) {
        Conn c = new Conn("in");
        c.setAddress(r.getExtras().getParcelable(android.telecom.TelecomManager.EXTRA_INCOMING_CALL_ADDRESS, android.net.Uri.class), android.telecom.TelecomManager.PRESENTATION_ALLOWED);
        c.setRinging();
        synchronized (calls) { calls.add(c); }
        log("incoming " + r.getAddress());
        return c;
    }
    @Override public Connection onCreateOutgoingConnection(PhoneAccountHandle h, ConnectionRequest r) {
        Conn c = new Conn("out");
        c.setAddress(r.getAddress(), android.telecom.TelecomManager.PRESENTATION_ALLOWED);
        c.setActive();
        synchronized (calls) { calls.add(c); }
        log("outgoing " + r.getAddress());
        return c;
    }
    @Override public void onCreateIncomingConnectionFailed(PhoneAccountHandle h, ConnectionRequest r) { log("incoming failed"); }
    @Override public void onCreateOutgoingConnectionFailed(PhoneAccountHandle h, ConnectionRequest r) { log("outgoing failed"); }
    /** Both calls in one conference (ConnectionService.addConference). */
    static String conference() {
        List<Conn> l;
        synchronized (calls) { l = new ArrayList<>(calls); }
        Conference k = new Conference(Tc.handle(one)) {
            @Override public void onDisconnect() { log("conference disconnect"); for (Connection c : new ArrayList<>(getConnections())) end(c); setDisconnected(new DisconnectCause(DisconnectCause.LOCAL)); destroy(); }
            @Override public void onSeparate(Connection c) { log("separate"); removeConnection(c); }
        };
        for (Conn c : l) k.addConnection(c);
        k.setConnectionCapabilities(Connection.CAPABILITY_MUTE | Connection.CAPABILITY_SEPARATE_FROM_CONFERENCE);
        k.setActive();
        one.addConference(k);
        conferences.add(k);
        return l.size() + " calls";
    }
    static String end() {
        for (Conference k : new ArrayList<>(conferences)) k.onDisconnect();
        conferences.clear();
        List<Conn> l;
        synchronized (calls) { l = new ArrayList<>(calls); }
        for (Conn c : l) end(c);
        return "ok";
    }
}
