package ahl;

import android.content.ComponentName;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import android.telecom.CallAudioState;
import android.telecom.CallEndpoint;
import android.telecom.Connection;
import android.telecom.ConnectionRequest;
import android.telecom.DisconnectCause;
import android.telecom.Logging.Session;
import android.telecom.ParcelableConference;
import android.telecom.ParcelableConnection;
import android.telecom.PhoneAccount;
import android.telecom.PhoneAccountHandle;
import android.telecom.TelecomManager;
import com.android.internal.telecom.IConnectionServiceAdapter;
import java.util.*;

/**
 * TelephonyConnectionService of the phone process on ModemManager's Modem.Voice: the ConnectionService of the SIM's account,
 * which it registers in Telecom as TelecomAccountRegistry does. AOSP's Telecom binds it as the service of the phone package
 * (ActiveServices.IN_BROKER); what it tells Telecom goes on a thread of its own, in order, as the one-way calls of another
 * process would. A connection is one call object of
 * ModemManager (org.freedesktop.ModemManager1.Call) with the states GsmConnection reports; the requests map to 3GPP
 * call handling as ModemManager offers it: hold and swap are Voice.HoldAndAccept (AT+CHLD=2), answering a waiting call
 * holds the active one the same way, a conference is the GSM multiparty call (Call.JoinMultiparty, LeaveMultiparty;
 * TelephonyConferenceController), transfer is Voice.Transfer (explicit call transfer), DTMF is Call.SendDtmf. Terminated
 * calls are deleted from ModemManager (Voice.DeleteCall) after Telecom was told.
 */
final class Pstn extends com.android.internal.telecom.IConnectionService.Stub {
    static final ComponentName SERVICE = new ComponentName("com.android.phone", "com.android.services.telephony.TelephonyConnectionService");
    /** PhoneUtils.makePstnPhoneAccountHandle: the subscription's id. */
    static final PhoneAccountHandle HANDLE = new PhoneAccountHandle(SERVICE, String.valueOf(Modem.SUB));
    // MMCallState, MMCallStateReason, MMCallDirection (ModemManager-enums.h)
    static final int DIALING = 1, RINGING_OUT = 2, RINGING_IN = 3, ACTIVE = 4, HELD = 5, WAITING = 6, TERMINATED = 7;
    private static final int REASON_TERMINATED = 4, REASON_BUSY = 5, REASON_ERROR = 6, REASON_AUDIO = 7, REASON_TRANSFERRED = 8, REASON_DEFLECTED = 9, INCOMING = 1;
    private static final String CONFERENCE = "pstn-conference";

    /** One call of ModemManager and its connection in Telecom (id null until Telecom created it). */
    private static final class Conn {
        final String path; final boolean incoming; final Uri address;
        String id; int state; boolean multiparty, local, rejected, told;
        final long created = System.currentTimeMillis(); long connected;
        Conn(String path, boolean incoming, String number) { this.path = path; this.incoming = incoming; this.address = Uri.fromParts(PhoneAccount.SCHEME_TEL, number, null); }
    }
    private final Modem modem;
    private final Map<String, Conn> byPath = new LinkedHashMap<>();
    private final List<IConnectionServiceAdapter> adapters = new java.util.concurrent.CopyOnWriteArrayList<>();
    private boolean conference;   // the multiparty call is known to Telecom
    final ModemAudio audio;

    Pstn(Modem modem) { this.modem = modem; audio = new ModemAudio(modem); }

    private synchronized Conn byId(String id) { for (Conn c : byPath.values()) if (id.equals(c.id)) return c; return null; }
    private synchronized List<Conn> all() { return new ArrayList<>(byPath.values()); }
    private interface Tell { void to(IConnectionServiceAdapter a) throws RemoteException; }
    /** Telecom's side: the adapters' calls and the account, on their own thread (oneway, as from the phone process). */
    private final java.util.concurrent.ExecutorService toTelecom = java.util.concurrent.Executors.newSingleThreadExecutor(r -> new Thread(r, "pstn-telecom"));
    private void tell(Tell t) { toTelecom.execute(() -> { for (IConnectionServiceAdapter a : adapters) try { t.to(a); } catch (RemoteException e) { adapters.remove(a); } }); }
    private static com.android.internal.telecom.ITelecomService telecom() {
        return com.android.internal.telecom.ITelecomService.Stub.asInterface(TelecomLoader.service());
    }

    /** TelecomAccountRegistry: the SIM's account while the SIM is a subscription (registered at each start, as AOSP does). */
    void account() {
        Modem.State s = modem.state;
        PhoneAccount a = null;
        if (s.subscription()) {
            String name = s.simName().isEmpty() ? s.operatorName() : s.simName();
            Uri number = s.line1().isEmpty() ? null : Uri.fromParts(PhoneAccount.SCHEME_TEL, s.line1(), null);
            a = PhoneAccount.builder(HANDLE, name.isEmpty() ? "SIM" : name).setAddress(number).setSubscriptionAddress(number)
                    .setCapabilities(PhoneAccount.CAPABILITY_CALL_PROVIDER | PhoneAccount.CAPABILITY_SIM_SUBSCRIPTION | PhoneAccount.CAPABILITY_PLACE_EMERGENCY_CALLS)
                    .setShortDescription(name).setSupportedUriSchemes(List.of(PhoneAccount.SCHEME_TEL, PhoneAccount.SCHEME_VOICEMAIL)).setIsEnabled(true).build();
        }
        PhoneAccount next = a;
        synchronized (this) { if (next == null ? account == null : next.equals(account)) return; account = next; }
        toTelecom.execute(() -> {
            try {
                if (next != null) telecom().registerPhoneAccount(next, Pm.PHONE_PACKAGE); else telecom().unregisterPhoneAccount(HANDLE, Pm.PHONE_PACKAGE);
                D.log("broker: phone: PSTN account " + (next == null ? "unregistered" : "registered"));
            } catch (RemoteException | RuntimeException e) { D.log("broker: phone: PSTN account: " + e); }
        });
    }
    private PhoneAccount account;   // registered

    /** Phone.getState (GsmCdmaCallTracker): ringing with a ringing call, off hook with another one, else idle. */
    synchronized int callState() {
        int st = android.telephony.TelephonyManager.CALL_STATE_IDLE;
        for (Conn c : byPath.values()) {
            if (c.state == TERMINATED) continue;
            if (c.incoming && (c.state == RINGING_IN || c.state == WAITING)) return android.telephony.TelephonyManager.CALL_STATE_RINGING;
            st = android.telephony.TelephonyManager.CALL_STATE_OFFHOOK;
        }
        return st;
    }

    // ---- ModemManager's side (on the observers' thread)
    /** The calls that are there when the modem is connected (ListCalls), then each signal. */
    void start() {
        try {
            Object[] l = modem.invoke(modem.state.path, Modem.VOICE, "ListCalls", "");
            for (Object p : (List<?>) l[0]) added((String) p);
        } catch (Dbus.Error e) { D.log("broker: phone: ListCalls: " + e.getMessage()); }
    }
    void signal(String path, String member, Object[] a) {
        switch (member) {
            case "CallAdded": added((String) a[0]); break;
            case "CallDeleted": synchronized (this) { byPath.remove((String) a[0]); } break;
            case "StateChanged": { Conn c; synchronized (this) { c = byPath.get(path); } if (c != null) state(c, Modem.num(a[1]), Modem.num(a[2])); break; }
            default: break;   // DtmfReceived: tones of the far end are audio, not events, for Telecom
        }
    }
    private void added(String path) {
        Map<String, Object> p = modem.properties(path, Modem.CALL);
        if (p == null) return;
        Conn c;
        synchronized (this) {
            if (byPath.containsKey(path)) return;
            byPath.put(path, c = new Conn(path, INCOMING == Modem.num(p.get("Direction")), String.valueOf(p.getOrDefault("Number", ""))));
            c.state = Modem.num(p.get("State")) == null ? 0 : Modem.num(p.get("State"));
            c.multiparty = Boolean.TRUE.equals(p.get("Multiparty"));
        }
        Object port = p.get("AudioPort"), format = p.get("AudioFormat");
        if (port instanceof String && !((String) port).isEmpty()) audio.port((String) port, format instanceof Map ? (Map<?, ?>) format : Map.of());
        // PstnIncomingCallNotifier: a new ringing call goes to Telecom (addNewIncomingCall), which asks for its connection
        if (c.incoming && (c.state == RINGING_IN || c.state == WAITING)) {
            // a pending number verification takes the call: not rung, hung up after a while
            if (NumberVerification.incoming(c.address == null ? null : c.address.getSchemeSpecificPart(), Modem.State.country(modem.state.operatorNumeric()))) {
                final Conn v = c;
                Scheduling.TIMER.schedule(() -> modem.invokeLater(v.path, Modem.CALL, "Hangup", "", err -> { }), NumberVerification.HANGUP_DELAY_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
                return;
            }
            Bundle x = new Bundle();
            x.putParcelable(TelecomManager.EXTRA_INCOMING_CALL_ADDRESS, c.address);
            toTelecom.execute(() -> {
                try { telecom().addNewIncomingCall(HANDLE, x, Pm.PHONE_PACKAGE); }
                catch (RemoteException | RuntimeException e) { D.log("broker: phone: addNewIncomingCall: " + e); }
            });
        }
    }
    /** GsmConnection's state change: to Telecom; the end is told once, then the call is deleted. */
    private void state(Conn c, Integer s, Integer reason) {
        if (s == null || c.state == s && s != TERMINATED) return;
        c.state = s;
        audio.calls(active());
        if (c.id == null) { if (s == TERMINATED) delete(c); return; }
        switch (s) {
            case DIALING: case RINGING_OUT: tell(a -> a.setDialing(c.id, null)); break;
            case RINGING_IN: case WAITING: tell(a -> a.setRinging(c.id, null)); break;
            // the conference follows its calls (TelephonyConferenceController.recalculate on each state change)
            case ACTIVE: if (c.connected == 0) c.connected = System.currentTimeMillis(); tell(a -> a.setActive(c.id, null));
                if (conference && c.multiparty) tell(a -> a.setActive(CONFERENCE, null));
                break;
            case HELD: tell(a -> a.setOnHold(c.id, null)); if (conference && c.multiparty) tell(a -> a.setOnHold(CONFERENCE, null)); break;
            case TERMINATED: {
                DisconnectCause d = cause(c, reason == null ? 0 : reason);
                tell(a -> a.setDisconnected(c.id, d, null));
                tell(a -> a.removeCall(c.id, null));
                delete(c);
                break;
            }
            default: break;
        }
        capabilities();
    }
    private synchronized boolean active() { for (Conn c : byPath.values()) if (c.id != null && (c.state == ACTIVE || c.state == HELD || c.state == DIALING || c.state == RINGING_OUT)) return true; return false; }
    private void delete(Conn c) {
        synchronized (this) { byPath.remove(c.path); }
        modem.invokeLater(modem.state.path, Modem.VOICE, "DeleteCall", "o", null, c.path);
        multiparty();
    }
    /** DisconnectCauseUtil.toTelecomDisconnectCause of the cause the modem gives. */
    private static DisconnectCause cause(Conn c, int reason) {
        if (c.rejected) return new DisconnectCause(DisconnectCause.REJECTED);
        if (c.local) return new DisconnectCause(DisconnectCause.LOCAL);
        switch (reason) {
            case REASON_BUSY: return new DisconnectCause(DisconnectCause.BUSY, null, null, "busy", android.media.ToneGenerator.TONE_SUP_BUSY);
            case REASON_ERROR: case REASON_AUDIO: return new DisconnectCause(DisconnectCause.ERROR, null, null, "modem error");
            case REASON_TRANSFERRED: case REASON_DEFLECTED: return new DisconnectCause(DisconnectCause.OTHER, null, null, "transferred");
            default: return c.incoming && c.connected == 0 ? new DisconnectCause(DisconnectCause.MISSED) : new DisconnectCause(DisconnectCause.REMOTE);
        }
    }
    /** TelephonyConnection.buildConnectionCapabilities for a GSM call: mute, hold, conference handling. */
    private int caps(Conn c) {
        int k = Connection.CAPABILITY_MUTE | Connection.CAPABILITY_SUPPORT_HOLD;
        if (c.state == ACTIVE || c.state == HELD) k |= Connection.CAPABILITY_HOLD;
        if (c.incoming && (c.state == RINGING_IN || c.state == WAITING)) k |= Connection.CAPABILITY_RESPOND_VIA_TEXT;
        if (c.multiparty) k |= Connection.CAPABILITY_SEPARATE_FROM_CONFERENCE | Connection.CAPABILITY_DISCONNECT_FROM_CONFERENCE;
        return k;
    }
    /** New capabilities to Telecom, and the calls that can be conferenced: an active and a held call (TelephonyConferenceController). */
    private void capabilities() {
        List<Conn> l = new ArrayList<>();
        for (Conn c : all()) if (c.id != null && c.state != TERMINATED) { l.add(c); int k = caps(c); tell(a -> a.setConnectionCapabilities(c.id, k, null)); }
        boolean act = false, held = false;
        for (Conn c : l) { act |= c.state == ACTIVE; held |= c.state == HELD; }
        for (Conn c : l) {
            List<String> with = new ArrayList<>();
            if (act && held && (c.state == ACTIVE || c.state == HELD)) for (Conn o : l) if (o != c && o.state != c.state && (o.state == ACTIVE || o.state == HELD) && !(o.multiparty && c.multiparty)) with.add(o.id);
            tell(a -> a.setConferenceableConnections(c.id, with, null));
        }
    }
    /** The multiparty call: a conference in Telecom with the calls ModemManager marks Multiparty (TelephonyConference). */
    private void multiparty() {
        List<Conn> in = new ArrayList<>();
        for (Conn c : all()) {
            Map<String, Object> p = c.state == TERMINATED ? null : modem.properties(c.path, Modem.CALL);
            if (p != null) c.multiparty = Boolean.TRUE.equals(p.get("Multiparty"));
            if (c.multiparty && c.id != null && c.state != TERMINATED) in.add(c);
        }
        if (in.size() >= 2 && !conference) {
            conference = true;
            List<String> ids = new ArrayList<>();
            for (Conn c : in) ids.add(c.id);
            boolean held = in.get(0).state == HELD;
            ParcelableConference pc = new ParcelableConference.Builder(HANDLE, held ? Connection.STATE_HOLDING : Connection.STATE_ACTIVE)
                    .setConnectionCapabilities(Connection.CAPABILITY_MUTE | Connection.CAPABILITY_SUPPORT_HOLD | Connection.CAPABILITY_HOLD | Connection.CAPABILITY_MANAGE_CONFERENCE)
                    .setConnectionIds(ids).setConnectTimeMillis(in.get(0).connected, android.os.SystemClock.elapsedRealtime()).build();
            tell(a -> a.addConferenceCall(CONFERENCE, pc, null));
        } else if (in.size() >= 2) {
            for (Conn c : in) tell(a -> a.setIsConferenced(c.id, CONFERENCE, null));
        } else if (conference) {
            conference = false;
            for (Conn c : in) tell(a -> a.setIsConferenced(c.id, null, null));
            tell(a -> a.setDisconnected(CONFERENCE, new DisconnectCause(DisconnectCause.OTHER), null));
            tell(a -> a.removeCall(CONFERENCE, null));
        }
        capabilities();
    }
    private ParcelableConnection parcel(Conn c, int state, DisconnectCause cause) {
        return new ParcelableConnection(HANDLE, state, caps(c), 0, CallAudioState.ROUTE_SPEAKER, c.address, TelecomManager.PRESENTATION_ALLOWED, null,
                TelecomManager.PRESENTATION_ALLOWED, null, android.telecom.VideoProfile.STATE_AUDIO_ONLY, false, false, c.connected, 0, null, cause, new ArrayList<>(),
                new Bundle(), null, c.incoming ? android.telecom.Call.Details.DIRECTION_INCOMING : android.telecom.Call.Details.DIRECTION_OUTGOING, Connection.VERIFICATION_STATUS_NOT_VERIFIED);
    }
    private static DisconnectCause failed(int code, String why) { return new DisconnectCause(code, null, null, why); }

    // ---- Telecom's side (IConnectionService)
    public void addConnectionServiceAdapter(IConnectionServiceAdapter a, Session.Info i) { adapters.add(a); }
    public void removeConnectionServiceAdapter(IConnectionServiceAdapter a, Session.Info i) { adapters.remove(a); }
    /** onCreateIncomingConnection takes the ringing call; onCreateOutgoingConnection dials (Voice.CreateCall, Call.Start). */
    public void createConnection(PhoneAccountHandle mgr, String id, ConnectionRequest r, boolean incoming, boolean unknown, Session.Info i) {
        if (incoming) {
            Conn c = null;
            synchronized (this) { for (Conn x : byPath.values()) if (x.id == null && x.incoming && (x.state == RINGING_IN || x.state == WAITING)) { c = x; break; } }
            if (c == null) { ParcelableConnection pc = parcel(new Conn("/", true, ""), Connection.STATE_DISCONNECTED, failed(DisconnectCause.MISSED, "no ringing call")); tell(a -> a.handleCreateConnectionComplete(id, r, pc, null)); return; }
            c.id = id;
            ParcelableConnection pc = parcel(c, Connection.STATE_RINGING, null);
            tell(a -> a.handleCreateConnectionComplete(id, r, pc, null));
            capabilities();
            return;
        }
        Uri u = r.getAddress();
        String number = u == null ? "" : u.getSchemeSpecificPart();
        Modem.State s = modem.state;
        DisconnectCause no = null;
        boolean emergency = android.telephony.PhoneNumberUtils.isEmergencyNumber(number);
        if (u != null && PhoneAccount.SCHEME_VOICEMAIL.equals(u.getScheme())) no = failed(DisconnectCause.ERROR, "no voicemail number");   // VOICEMAIL_NUMBER_MISSING
        else if (number.isEmpty()) no = failed(DisconnectCause.ERROR, "no number");   // INVALID_NUMBER
        else if (s.radioOff()) no = failed(DisconnectCause.ERROR, "radio off");        // POWER_OFF
        else if (!s.registered() && !emergency) no = failed(DisconnectCause.ERROR, "out of service");   // OUT_OF_SERVICE
        if (no != null) {
            ParcelableConnection pc = parcel(new Conn("/", false, number), Connection.STATE_DISCONNECTED, no);
            tell(a -> a.handleCreateConnectionComplete(id, r, pc, null));
            return;
        }
        Modem.CALLS.execute(() -> {
            String path;
            try {
                Map<String, Object> p = new HashMap<>();
                p.put("number", number);
                path = (String) modem.invoke(s.path, Modem.VOICE, "CreateCall", "a{sv}", p)[0];
            } catch (Dbus.Error e) {
                D.log("broker: phone: CreateCall: " + e.getMessage());
                ParcelableConnection pc = parcel(new Conn("/", false, number), Connection.STATE_DISCONNECTED, failed(DisconnectCause.ERROR, e.getMessage()));
                Modem.post(() -> tell(a -> a.handleCreateConnectionComplete(id, r, pc, null)));
                return;
            }
            Modem.post(() -> {
                Conn c;
                synchronized (this) { c = byPath.get(path); if (c == null) byPath.put(path, c = new Conn(path, false, number)); }
                c.id = id;
                c.state = DIALING;
                ParcelableConnection pc = parcel(c, Connection.STATE_DIALING, null);
                tell(a -> a.handleCreateConnectionComplete(id, r, pc, null));
                audio.calls(true);
                Conn d = c;
                modem.invokeLater(path, Modem.CALL, "Start", "", err -> { if (err != null) { d.local = false; state(d, TERMINATED, REASON_ERROR); } });
            });
        });
    }
    public void createConnectionComplete(String id, Session.Info i) { }
    public void createConnectionFailed(PhoneAccountHandle mgr, String id, ConnectionRequest r, boolean incoming, Session.Info i) { }
    /** No conferences by participants (no IMS): CreateConferenceProcessor fails them. */
    public void createConference(PhoneAccountHandle mgr, String id, ConnectionRequest r, boolean incoming, boolean unknown, Session.Info i) {
        ParcelableConference pc = new ParcelableConference.Builder(HANDLE, Connection.STATE_DISCONNECTED).setDisconnectCause(failed(DisconnectCause.ERROR, "no adhoc conferences")).build();
        tell(a -> a.handleCreateConferenceComplete(id, r, pc, null));
    }
    public void createConferenceComplete(String id, Session.Info i) { }
    public void createConferenceFailed(PhoneAccountHandle mgr, String id, ConnectionRequest r, boolean incoming, Session.Info i) { }
    public void abort(String id, Session.Info i) { disconnect(id, i); }
    private void call(String id, String method, String sig, Object... args) {
        Conn c = byId(id);
        if (c != null) modem.invokeLater(c.path, Modem.CALL, method, sig, err -> multiparty(), args);
    }
    private void voice(String method, String sig, Object... args) { modem.invokeLater(modem.state.path, Modem.VOICE, method, sig, err -> multiparty(), args); }
    /** GsmCdmaCallTracker.acceptCall: a waiting call is answered by holding the active one. */
    public void answer(String id, Session.Info i) {
        Conn c = byId(id);
        if (c == null) return;
        if (c.state == WAITING) voice("HoldAndAccept", ""); else call(id, "Accept", "");
    }
    public void answerVideo(String id, int video, Session.Info i) { answer(id, i); }
    public void deflect(String id, Uri address, Session.Info i) { call(id, "Deflect", "s", address.getSchemeSpecificPart()); }
    public void reject(String id, Session.Info i) { Conn c = byId(id); if (c != null) { c.rejected = true; call(id, "Hangup", ""); } }
    public void rejectWithReason(String id, int reason, Session.Info i) { reject(id, i); }
    /** The message is the in-call UI's (an SMS it sends); the call is rejected. */
    public void rejectWithMessage(String id, String message, Session.Info i) { reject(id, i); }
    public void transfer(String id, Uri number, boolean confirm, Session.Info i) { voice("Transfer", ""); }
    public void consultativeTransfer(String id, String other, Session.Info i) { voice("Transfer", ""); }
    public void disconnect(String id, Session.Info i) {
        if (CONFERENCE.equals(id)) { for (Conn c : all()) if (c.multiparty && c.id != null) disconnect(c.id, i); return; }
        Conn c = byId(id);
        if (c != null) { c.local = true; call(id, "Hangup", ""); }
    }
    /** Ringing is Telecom's; the modem keeps alerting. */
    public void silence(String id, Session.Info i) { }
    public void hold(String id, Session.Info i) { voice("HoldAndAccept", ""); }
    public void unhold(String id, Session.Info i) { voice("HoldAndAccept", ""); }
    /** The audio goes the modem's way (ModemAudio); the route Telecom shows is the desktop's speaker. */
    public void onCallAudioStateChanged(String id, CallAudioState s, Session.Info i) { audio.muted(s.isMuted()); }
    public void onCallEndpointChanged(String id, CallEndpoint e, Session.Info i) { }
    public void onAvailableCallEndpointsChanged(String id, List<CallEndpoint> l, Session.Info i) { }
    public void onMuteStateChanged(String id, boolean muted, Session.Info i) { audio.muted(muted); }
    public void playDtmfTone(String id, char digit, Session.Info i) { call(id, "SendDtmf", "s", String.valueOf(digit)); }
    /** ModemManager sends a tone of the modem's length; there is nothing to stop. */
    public void stopDtmfTone(String id, Session.Info i) { }
    public void conference(String conf, String id, Session.Info i) { call(id, "JoinMultiparty", ""); }
    public void splitFromConference(String id, Session.Info i) { call(id, "LeaveMultiparty", ""); }
    public void mergeConference(String conf, Session.Info i) {
        for (Conn c : all()) if (!c.multiparty && c.id != null && (c.state == ACTIVE || c.state == HELD)) { call(c.id, "JoinMultiparty", ""); return; }
    }
    public void swapConference(String conf, Session.Info i) { voice("HoldAndAccept", ""); }
    /** No IMS: participants cannot be added. */
    public void addConferenceParticipants(String id, List<Uri> participants, Session.Info i) { }
    /** No post-dial digits wait here (the number is dialed as given). */
    public void onPostDialContinue(String id, boolean proceed, Session.Info i) { }
    public void pullExternalCall(String id, Session.Info i) { }
    public void sendCallEvent(String id, String event, Bundle extras, Session.Info i) { }
    public void onCallFilteringCompleted(String id, Connection.CallFilteringCompletionInfo info, Session.Info i) { }
    public void onExtrasChanged(String id, Bundle extras, Session.Info i) { }
    /** No RTT on a circuit-switched call (RTT needs IMS). */
    public void startRtt(String id, ParcelFileDescriptor from, ParcelFileDescriptor to, Session.Info i) {
        Conn c = byId(id);
        if (c != null) tell(a -> a.onRttInitiationFailure(id, Connection.RttModifyStatus.SESSION_MODIFY_REQUEST_FAIL, null));
    }
    public void stopRtt(String id, Session.Info i) { }
    public void respondToRttUpgradeRequest(String id, ParcelFileDescriptor from, ParcelFileDescriptor to, Session.Info i) { }
    public void connectionServiceFocusLost(Session.Info i) { }
    public void connectionServiceFocusGained(Session.Info i) { }
    public void handoverFailed(String id, ConnectionRequest r, int error, Session.Info i) { }
    public void handoverComplete(String id, Session.Info i) { }
    public void onUsingAlternativeUi(String id, boolean alternative, Session.Info i) { }
    public void onTrackedByNonUiService(String id, boolean tracked, Session.Info i) { }
}
