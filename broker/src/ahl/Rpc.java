package ahl;

/** RPC binder (libbinder RpcSession/RpcServer over a Unix socket), natives in libahl_d_rt. */
final class Rpc {
    /**
     * Connects to the broker socket; returns the broker's root object (its IServiceManager) as BinderProxy. Calls from
     * the broker (e.g. IApplicationThread) arrive with Binder.getCallingUid() == peerUid. The session has the connections
     * of a process of the kernel's binder in both directions (libbinder RpcSession::kConnections, patch frameworks/native
     * 0023): no process names a number of its own. threadPool false: a process the broker never calls, without threads for
     * calls into it (as one that does not start ProcessState's thread pool); it gets no death notices either.
     */
    static native android.os.IBinder connect(String socketPath, int peerUid, boolean threadPool);
    /**
     * Serves root (a Java Binder) on the socket, each session with the connections its client makes (connect); listens when it returns (false:
     * it cannot). Every caller on this socket has Binder.getCallingUid() == uid and Binder.getCallingPid() == its pid as
     * this process sees it (SO_PEERCRED), never the one it has in its sandbox's own pid namespace. sandbox: the same
     * non-zero number for all sockets of one app sandbox (one pid namespace), 0 for none: calls forwarded between
     * processes of one sandbox carry the caller's pid of that namespace, others pid 0.
     */
    static native boolean serve(String socketPath, android.os.IBinder root, int uid, int sandbox);
    /** The sockets of sandbox serve only a process forked for their uid (forked) and its descendants: a sandbox that
     *  holds processes of several uids (ahl.SystemZygote: the system's packages). Before its first socket. */
    static native void checked(int sandbox);
    /** The system zygote forked pid (as this process sees it) for uid; uid -1: the process ended. */
    static native void forked(int pid, int uid);
    /** sm as defaultServiceManager() of this process' native code (the broker's own service manager). */
    static native void setServiceManager(android.os.IBinder sm);
    /** The service manager has added service n: the callbacks of this process' native code waiting for it. */
    static native void serviceAdded(String n, android.os.IBinder b);
    /** Ends serving: the socket is gone when it returns, its sessions end. */
    static native void stop(String socketPath);
    /** Ends the sessions of socketPath whose peer is pid (as this process sees it), also those whose descriptors another process holds. */
    static native void endSessions(String socketPath, int pid);
    /** The pid that process pid (as seen here, Binder.getCallingPid()) has in its own pid namespace (Process.myPid() there). */
    static native int innerPid(int pid);
    /** Thread priority (Priority): thread tid of process pid (both as seen here) to niceness prio; what happened, "error ..."
     *  (no such thread), or null (jni/prio.c not preloaded). */
    static native String raise(int pid, int tid, int prio);
}
