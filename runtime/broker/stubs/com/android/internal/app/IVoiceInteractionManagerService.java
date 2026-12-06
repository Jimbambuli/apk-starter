package com.android.internal.app;
import android.os.*;
public interface IVoiceInteractionManagerService extends IInterface {
    abstract class Stub extends Binder implements IVoiceInteractionManagerService {
        public Stub() {}
        public IBinder asBinder() { return this; }
        public static String getDefaultTransactionName(int code) { return null; }
    }
}
