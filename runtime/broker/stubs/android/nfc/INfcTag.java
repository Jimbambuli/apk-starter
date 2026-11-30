package android.nfc;
public interface INfcTag extends android.os.IInterface {
    int connect(int h, int tech) throws android.os.RemoteException;
    int reconnect(int h) throws android.os.RemoteException;
    int[] getTechList(int h) throws android.os.RemoteException;
    boolean isNdef(int h) throws android.os.RemoteException;
    boolean isPresent(int h) throws android.os.RemoteException;
    TransceiveResult transceive(int h, byte[] data, boolean raw) throws android.os.RemoteException;
    NdefMessage ndefRead(int h) throws android.os.RemoteException;
    int ndefWrite(int h, NdefMessage m) throws android.os.RemoteException;
    int ndefMakeReadOnly(int h) throws android.os.RemoteException;
    boolean ndefIsWritable(int h) throws android.os.RemoteException;
    int formatNdef(int h, byte[] key) throws android.os.RemoteException;
    Tag rediscover(int h) throws android.os.RemoteException;
    int setTimeout(int tech, int ms) throws android.os.RemoteException;
    int getTimeout(int tech) throws android.os.RemoteException;
    void resetTimeouts() throws android.os.RemoteException;
    boolean canMakeReadOnly(int type) throws android.os.RemoteException;
    int getMaxTransceiveLength(int tech) throws android.os.RemoteException;
    boolean getExtendedLengthApdusSupported() throws android.os.RemoteException;
    boolean isTagUpToDate(long cookie) throws android.os.RemoteException;
    abstract class Stub extends android.os.Binder implements INfcTag {
        public Stub() {}
        public android.os.IBinder asBinder() { return this; }
    }
}
