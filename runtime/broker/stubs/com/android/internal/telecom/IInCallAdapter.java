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
}
