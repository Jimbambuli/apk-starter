package android.app.job;
public interface IJobCallback extends android.os.IInterface {
    void acknowledgeStartMessage(int jobId, boolean ongoing) throws android.os.RemoteException;
    void acknowledgeStopMessage(int jobId, boolean reschedule) throws android.os.RemoteException;
    JobWorkItem dequeueWork(int jobId) throws android.os.RemoteException;
    boolean completeWork(int jobId, int workId) throws android.os.RemoteException;
    void jobFinished(int jobId, boolean reschedule) throws android.os.RemoteException;
    abstract class Stub extends android.os.Binder implements IJobCallback {
        public Stub() {}
        public android.os.IBinder asBinder() { return this; }
    }
}
