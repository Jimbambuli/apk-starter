package android.app;
public interface IAlarmManager extends android.os.IInterface {
    void set(String callingPackage, int type, long triggerAtTime, long windowLength, long interval, int flags, PendingIntent operation,
            IAlarmListener listener, String listenerTag, android.os.WorkSource workSource, AlarmManager.AlarmClockInfo alarmClock) throws android.os.RemoteException;
    boolean setTime(long millis) throws android.os.RemoteException;
    void setTimeZone(String zone) throws android.os.RemoteException;
    void remove(PendingIntent operation, IAlarmListener listener) throws android.os.RemoteException;
    void removeAll(String packageName) throws android.os.RemoteException;
    long getNextWakeFromIdleTime() throws android.os.RemoteException;
    AlarmManager.AlarmClockInfo getNextAlarmClock(int userId) throws android.os.RemoteException;
    boolean canScheduleExactAlarms(String packageName) throws android.os.RemoteException;
    boolean hasScheduleExactAlarm(String packageName, int userId) throws android.os.RemoteException;
    int getConfigVersion() throws android.os.RemoteException;
    abstract class Stub extends android.os.Binder implements IAlarmManager {
        public Stub() {}
        public Stub(android.os.PermissionEnforcer e) {}
        public android.os.IBinder asBinder() { return this; }
    }
}
