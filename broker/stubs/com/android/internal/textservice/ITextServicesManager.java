package com.android.internal.textservice;
public interface ITextServicesManager extends android.os.IInterface {
    android.view.textservice.SpellCheckerInfo getCurrentSpellChecker(int userId, String locale) throws android.os.RemoteException;
    android.view.textservice.SpellCheckerSubtype getCurrentSpellCheckerSubtype(int userId, boolean allowImplicitlySelectedSubtype) throws android.os.RemoteException;
    void getSpellCheckerService(int userId, String sciId, String locale, ITextServicesSessionListener tsListener,
            ISpellCheckerSessionListener scListener, android.os.Bundle bundle, int supportedAttributes) throws android.os.RemoteException;
    void finishSpellCheckerService(int userId, ISpellCheckerSessionListener listener) throws android.os.RemoteException;
    boolean isSpellCheckerEnabled(int userId) throws android.os.RemoteException;
    android.view.textservice.SpellCheckerInfo[] getEnabledSpellCheckers(int userId) throws android.os.RemoteException;
    abstract class Stub extends android.os.Binder implements ITextServicesManager {
        public Stub() {}
        public android.os.IBinder asBinder() { return this; }
    }
}
