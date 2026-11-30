package com.android.internal.telephony;
import android.telephony.*;
import java.util.*;
import android.os.PersistableBundle;
public interface ICarrierConfigLoader extends android.os.IInterface {
    PersistableBundle getConfigForSubIdWithFeature(int sub, String pkg, String feature) throws android.os.RemoteException;
    PersistableBundle getConfigForSubId(int sub, String pkg) throws android.os.RemoteException;
    PersistableBundle getConfigSubsetForSubIdWithFeature(int sub, String pkg, String feature, String[] keys) throws android.os.RemoteException;
    abstract class Stub extends android.os.Binder implements ICarrierConfigLoader {
        public Stub() {}
        public android.os.IBinder asBinder() { return this; }
    }
}
