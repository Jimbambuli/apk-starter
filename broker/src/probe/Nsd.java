package probe;

/**
 * NsdManager's service ("servicediscovery"): AOSP's NsdService of the Connectivity module unchanged, from
 * service-connectivity.jar as the module ships it (jarjar names), with the module's Java mDNS (MdnsDiscoveryManager,
 * MdnsAdvertiser) on the networks of ConnectivityService (Connectivity: the host's). Its classes come with the first
 * lookup, in a class loader of their own, as SystemServer starts the module (NsdService.create).
 */
final class Nsd {
    static final String JAR = "/system/framework/service-connectivity.jar";

    static android.os.IBinder start() {
        try {
            ClassLoader l = new dalvik.system.PathClassLoader(JAR, Nsd.class.getClassLoader());
            Class<?> c = l.loadClass("android.net.connectivity.com.android.server.NsdService");
            return (android.os.IBinder) c.getMethod("create", android.content.Context.class).invoke(null, Broker.context);
        } catch (ReflectiveOperationException e) { throw new RuntimeException(e); }
    }
}
