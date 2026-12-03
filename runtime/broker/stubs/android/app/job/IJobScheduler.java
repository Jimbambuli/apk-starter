package android.app.job;
public interface IJobScheduler extends android.os.IInterface {
    int schedule(String namespace, JobInfo job) throws android.os.RemoteException;
    int enqueue(String namespace, JobInfo job, JobWorkItem work) throws android.os.RemoteException;
    int scheduleAsPackage(String namespace, JobInfo job, String packageName, int userId, String tag) throws android.os.RemoteException;
    void cancel(String namespace, int jobId) throws android.os.RemoteException;
    void cancelAll() throws android.os.RemoteException;
    void cancelAllInNamespace(String namespace) throws android.os.RemoteException;
    java.util.Map<String, android.content.pm.ParceledListSlice<JobInfo>> getAllPendingJobs() throws android.os.RemoteException;
    android.content.pm.ParceledListSlice<JobInfo> getAllPendingJobsInNamespace(String namespace) throws android.os.RemoteException;
    JobInfo getPendingJob(String namespace, int jobId) throws android.os.RemoteException;
    int getPendingJobReason(String namespace, int jobId) throws android.os.RemoteException;
    java.util.List<JobInfo> getStartedJobs() throws android.os.RemoteException;
    boolean canRunUserInitiatedJobs(String packageName) throws android.os.RemoteException;
    abstract class Stub extends android.os.Binder implements IJobScheduler {
        public Stub() {}
        public Stub(android.os.PermissionEnforcer e) {}
        public android.os.IBinder asBinder() { return this; }
    }
}
