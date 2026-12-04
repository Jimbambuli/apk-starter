package com.android.internal.telecom;
import android.os.Bundle;
import android.os.ResultReceiver;
import android.telecom.*;
public interface ICallControl extends android.os.IInterface {
    void setActive(String callId, ResultReceiver rr) throws android.os.RemoteException;
    void answer(int videoState, String callId, ResultReceiver rr) throws android.os.RemoteException;
    void setInactive(String callId, ResultReceiver rr) throws android.os.RemoteException;
    void disconnect(String callId, DisconnectCause cause, ResultReceiver rr) throws android.os.RemoteException;
    void startCallStreaming(String callId, ResultReceiver rr) throws android.os.RemoteException;
    void requestCallEndpointChange(CallEndpoint endpoint, ResultReceiver rr) throws android.os.RemoteException;
    void setMuteState(boolean muted, ResultReceiver rr) throws android.os.RemoteException;
    void sendEvent(String callId, String event, Bundle extras) throws android.os.RemoteException;
    void requestVideoState(int videoState, String callId, ResultReceiver rr) throws android.os.RemoteException;
    abstract class Stub extends android.os.Binder implements ICallControl {
        public Stub() {}
        public android.os.IBinder asBinder() { return this; }
    }
}
