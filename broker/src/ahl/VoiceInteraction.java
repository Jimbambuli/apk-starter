package ahl;

import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteCallback;
import android.os.RemoteException;

/**
 * VoiceInteractionManagerService ("voiceinteraction"), which AOSP starts on every device, without a voice interaction
 * service running: no app holds the assistant role here, so there is no VoiceInteractionServiceImpl (mImpl == null) and
 * each call answers as the service does then. Only the active assistant's service and session make most of these calls.
 */
final class VoiceInteraction extends com.android.internal.app.IVoiceInteractionManagerService.Stub {
    @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
        try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
    }
    /** enforceIsCurrentVoiceInteractionService: no caller is */
    private static SecurityException notCurrent() { return new SecurityException("Caller is not the current voice interaction service"); }
    private static void without(String what) { D.log("broker: " + what + " without running voice interaction service"); }

    public android.content.ComponentName getActiveServiceComponentName() { return null; }
    public boolean isSessionRunning() { return false; }
    public void closeSystemDialogs(IBinder token) { without("closeSystemDialogs"); }
    public void finish(IBinder token) { without("finish"); }
    public void setKeepAwake(IBinder token, boolean keepAwake) { without("setKeepAwake"); }
    public void setSessionWindowVisible(IBinder token, boolean visible) { without("setSessionWindowVisible"); }
    public void startListeningVisibleActivityChanged(IBinder token) { without("startListeningVisibleActivityChanged"); }
    public void stopListeningVisibleActivityChanged(IBinder token) { without("stopListeningVisibleActivityChanged"); }
    public void setDisabledShowContext(int flags) { without("setDisabledShowContext"); }
    public int getDisabledShowContext() { without("getDisabledShowContext"); return 0; }
    public int getUserDisabledShowContext() { without("getUserDisabledShowContext"); return 0; }
    public boolean hideSessionFromSession(IBinder token) { without("hideSessionFromSession"); return false; }
    public void notifyActivityEventChanged(IBinder activityToken, int type) {}
    public boolean deliverNewSession(IBinder token, android.service.voice.IVoiceInteractionSession session,
            com.android.internal.app.IVoiceInteractor interactor) {
        throw new SecurityException("deliverNewSession without running voice interaction service");
    }
    public int startVoiceActivity(IBinder token, android.content.Intent intent, String resolvedType, String attributionTag) {
        without("startVoiceActivity"); return android.app.ActivityManager.START_CANCELED;
    }
    public int startAssistantActivity(IBinder token, android.content.Intent intent, String resolvedType, String attributionTag, Bundle bundle) {
        without("startAssistantActivity"); return android.app.ActivityManager.START_CANCELED;
    }
    public void performDirectAction(IBinder token, String actionId, Bundle arguments, int taskId, IBinder assistToken,
            RemoteCallback cancellationCallback, RemoteCallback resultCallback) {
        without("performDirectAction"); resultCallback.sendResult(null);
    }
    public void requestDirectActions(IBinder token, int taskId, IBinder assistToken, RemoteCallback cancellationCallback, RemoteCallback resultCallback) {
        without("requestDirectActions"); resultCallback.sendResult(null);
    }
    public void showSession(Bundle args, int flags, String attributionTag) { throw notCurrent(); }
    public void setInvocationEffectEnabled(boolean enabled) { throw notCurrent(); }
    public void setUiHints(Bundle hints) { throw notCurrent(); }
}
