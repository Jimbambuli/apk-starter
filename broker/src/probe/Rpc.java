package probe;

/** RPC binder (libbinder RpcSession/RpcServer over a Unix socket), natives in libprobe_d_rt. */
final class Rpc {
    /** Connects to the broker socket; returns the broker's root object (its IServiceManager) as BinderProxy. */
    static native android.os.IBinder connect(String socketPath);
    /** Serves root (a Java Binder) on the socket with up to maxThreads incoming threads; blocks. */
    static native void serve(String socketPath, android.os.IBinder root, int maxThreads);
}
