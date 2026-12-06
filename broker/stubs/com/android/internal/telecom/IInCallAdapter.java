package com.android.internal.telecom;
import android.os.Bundle;
import android.os.ResultReceiver;
import android.telecom.CallEndpoint;
public interface IInCallAdapter extends android.os.IInterface {
    void answerCall(String callId, int videoState) throws android.os.RemoteException;
    void rejectCall(String callId, boolean withMessage, String message) throws android.os.RemoteException;
    void rejectCallWithReason(String callId, int reason) throws android.os.RemoteException;
    void disconnectCall(String callId) throws android.os.RemoteException;
    void holdCall(String callId) throws android.os.RemoteException;
    void unholdCall(String callId) throws android.os.RemoteException;
    void mute(boolean muted) throws android.os.RemoteException;
    void setAudioRoute(int route, String bluetoothAddress) throws android.os.RemoteException;
    void requestCallEndpointChange(CallEndpoint endpoint, ResultReceiver rr) throws android.os.RemoteException;
    void sendCallEvent(String callId, String event, int targetSdk, Bundle extras) throws android.os.RemoteException;
    abstract class Stub extends android.os.Binder implements IInCallAdapter {
        public Stub() {}
        public android.os.IBinder asBinder() { return this; }
    }
    void addConferenceParticipants(String callId, java.util.List<android.net.Uri> participants) throws android.os.RemoteException;
    void conference(String callId, String otherCallId) throws android.os.RemoteException;
    void deflectCall(String callId, android.net.Uri address) throws android.os.RemoteException;
    void handoverTo(String callId, android.telecom.PhoneAccountHandle destAcct, int videoState, Bundle extras) throws android.os.RemoteException;
    void mergeConference(String callId) throws android.os.RemoteException;
    void phoneAccountSelected(String callId, android.telecom.PhoneAccountHandle accountHandle, boolean setDefault) throws android.os.RemoteException;
    void postDialContinue(String callId, boolean proceed) throws android.os.RemoteException;
    void pullExternalCall(String callId) throws android.os.RemoteException;
    void putExtras(String callId, Bundle extras) throws android.os.RemoteException;
    void removeExtras(String callId, java.util.List<String> keys) throws android.os.RemoteException;
    void respondToRttRequest(String callId, int id, boolean accept) throws android.os.RemoteException;
    void sendRttRequest(String callId) throws android.os.RemoteException;
    void setRttMode(String callId, int mode) throws android.os.RemoteException;
    void splitFromConference(String callId) throws android.os.RemoteException;
    void stopRtt(String callId) throws android.os.RemoteException;
    void swapConference(String callId) throws android.os.RemoteException;
    void transferCall(String callId, android.net.Uri targetNumber, boolean isConfirmationRequired) throws android.os.RemoteException;
    void consultativeTransfer(String callId, String otherCallId) throws android.os.RemoteException;
    void enterBackgroundAudioProcessing(String callId, int useCase) throws android.os.RemoteException;
    void exitBackgroundAudioProcessing(String callId, boolean shouldRing) throws android.os.RemoteException;
    void playDtmfTone(String callId, char digit) throws android.os.RemoteException;
    void stopDtmfTone(String callId) throws android.os.RemoteException;
    void turnOnProximitySensor() throws android.os.RemoteException;
    void turnOffProximitySensor(boolean screenOnImmediately) throws android.os.RemoteException;
}
