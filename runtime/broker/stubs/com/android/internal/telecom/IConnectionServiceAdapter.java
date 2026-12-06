package com.android.internal.telecom;
import android.os.Bundle;
import android.telecom.*;
import android.telecom.Logging.Session;
public interface IConnectionServiceAdapter extends android.os.IInterface {
    void handleCreateConnectionComplete(String callId, ConnectionRequest request, ParcelableConnection connection, Session.Info s) throws android.os.RemoteException;
    void setActive(String callId, Session.Info s) throws android.os.RemoteException;
    void setRinging(String callId, Session.Info s) throws android.os.RemoteException;
    void setDialing(String callId, Session.Info s) throws android.os.RemoteException;
    void setDisconnected(String callId, DisconnectCause cause, Session.Info s) throws android.os.RemoteException;
    void setOnHold(String callId, Session.Info s) throws android.os.RemoteException;
    void removeCall(String callId, Session.Info s) throws android.os.RemoteException;
    void setRingbackRequested(String callId, boolean ringing, Session.Info s) throws android.os.RemoteException;
    void setConnectionCapabilities(String callId, int caps, Session.Info s) throws android.os.RemoteException;
    void setConnectionProperties(String callId, int props, Session.Info s) throws android.os.RemoteException;
    void setVideoState(String callId, int videoState, Session.Info s) throws android.os.RemoteException;
    void setIsVoipAudioMode(String callId, boolean voip, Session.Info s) throws android.os.RemoteException;
    void setStatusHints(String callId, StatusHints hints, Session.Info s) throws android.os.RemoteException;
    void setAddress(String callId, android.net.Uri address, int presentation, Session.Info s) throws android.os.RemoteException;
    void setCallerDisplayName(String callId, String name, int presentation, Session.Info s) throws android.os.RemoteException;
    void setVideoProvider(String callId, IVideoProvider p, Session.Info s) throws android.os.RemoteException;
    void setConferenceableConnections(String callId, java.util.List<String> ids, Session.Info s) throws android.os.RemoteException;
    void putExtras(String callId, Bundle extras, Session.Info s) throws android.os.RemoteException;
    void removeExtras(String callId, java.util.List<String> keys, Session.Info s) throws android.os.RemoteException;
    void onConnectionEvent(String callId, String event, Bundle extras, Session.Info s) throws android.os.RemoteException;
    void setCallDirection(String callId, int direction, Session.Info s) throws android.os.RemoteException;
    void requestCallEndpointChange(String callId, CallEndpoint endpoint, android.os.ResultReceiver rr, Session.Info s) throws android.os.RemoteException;
    void onConnectionServiceFocusReleased(Session.Info s) throws android.os.RemoteException;
    abstract class Stub extends android.os.Binder implements IConnectionServiceAdapter {
        public Stub() {}
        public android.os.IBinder asBinder() { return this; }
    }
    void addConferenceCall(String callId, ParcelableConference conference, Session.Info sessionInfo) throws android.os.RemoteException;
    void addConferenceCallFromConnection(String callId, ParcelableConference conference, Session.Info sessionInfo) throws android.os.RemoteException;
    void addExistingConnection(String callId, ParcelableConnection connection, Session.Info sessionInfo) throws android.os.RemoteException;
    void handleCreateConferenceComplete( String callId, ConnectionRequest request, ParcelableConference connection, Session.Info sessionInfo) throws android.os.RemoteException;
    void onPhoneAccountChanged(String callId, PhoneAccountHandle pHandle, Session.Info sessionInfo) throws android.os.RemoteException;
    void queryRemoteConnectionServices(com.android.internal.telecom.RemoteServiceCallback callback, String callingPackage, Session.Info sessionInfo) throws android.os.RemoteException;
    void setAudioProcessing(String callId, Session.Info sessionInfo, int useCase) throws android.os.RemoteException;
    void setAudioRoute(String callId, int audioRoute, String bluetoothAddress, Session.Info sessionInfo) throws android.os.RemoteException;
    void setConferenceState(String callId, boolean isConference, Session.Info sessionInfo) throws android.os.RemoteException;
    void setIsConferenced(String callId, String conferenceCallId, Session.Info sessionInfo) throws android.os.RemoteException;
    void setPulling(String callId, Session.Info sessionInfo) throws android.os.RemoteException;
    void setSimulatedRinging(String callId, Session.Info sessionInfo) throws android.os.RemoteException;
    void setConferenceMergeFailed(String callId, Session.Info sessionInfo) throws android.os.RemoteException;
    void onPostDialWait(String callId, String remaining, Session.Info sessionInfo) throws android.os.RemoteException;
    void onPostDialChar(String callId, char nextChar, Session.Info sessionInfo) throws android.os.RemoteException;
    void onRttInitiationSuccess(String callId, Session.Info sessionInfo) throws android.os.RemoteException;
    void onRttInitiationFailure(String callId, int reason, Session.Info sessionInfo) throws android.os.RemoteException;
    void onRttSessionRemotelyTerminated(String callId, Session.Info sessionInfo) throws android.os.RemoteException;
    void onRemoteRttRequest(String callId, Session.Info sessionInfo) throws android.os.RemoteException;
    void resetConnectionTime(String callId, Session.Info sessionInfo) throws android.os.RemoteException;
    void queryLocation(String callId, long timeoutMillis, String provider, android.os.ResultReceiver callback, Session.Info sessionInfo) throws android.os.RemoteException;
}
