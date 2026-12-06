package ahl;

/** RPC binder (libbinder RpcSession/RpcServer over a Unix socket), natives in libahl_d_rt. */
final class Rpc {
    /**
     * Connects to the broker socket; returns the broker's root object (its IServiceManager) as BinderProxy. Calls from
     * the broker (e.g. IApplicationThread) arrive on incomingThreads threads with Binder.getCallingUid() == peerUid.
     */
    static native android.os.IBinder connect(String socketPath, int peerUid, int incomingThreads);
    /**
     * Serves root (a Java Binder) on the socket with up to maxThreads threads per session; listens when it returns (false:
     * it cannot). Every caller on this socket has Binder.getCallingUid() == uid and Binder.getCallingPid() == its pid
     * (SO_PEERCRED).
     */
    static native boolean serve(String socketPath, android.os.IBinder root, int maxThreads, int uid);
    /** sm as defaultServiceManager() of this process' native code (the broker's own service manager). */
    static native void setServiceManager(android.os.IBinder sm);
    /** Ends serving: the socket is gone when it returns, its sessions end. */
    static native void stop(String socketPath);
    /** The pid in this process' pid namespace of the caller with uid and Binder.getCallingPid() pid (its own namespace's), 0 if unknown. */
    static native int outerPid(int uid, int pid);
    /** Thread priority (Priority): thread tid of process pid (both as seen here) to niceness prio; what happened, "error ..."
     *  (no such thread), or null (jni/prio.c not preloaded). */
    static native String raise(int pid, int tid, int prio);
}
