package ahl;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;

/**
 * ConnectivityService's BPF maps in memory (AHL draft 7.2 §4, §12 Connectivity). On a device the bpfloader pins them in
 * /sys/fs/bpf/net_shared and the kernel enforces them (per-uid network access, data saver, local network access); here the
 * sandbox enforces INTERNET (draft 7.2 §6) and there is no BPF filesystem, so ConnectivityService only needs to find its own
 * state again (getNetPermForUid, isUidNetworkingBlocked). BpfNetMaps opens a map only while its static field is null
 * (BpfNetMaps.initBpfMaps); AOSP's public setters set...MapForTest fill all of them before ConnectivityService is constructed.
 * Each map is a proxy of service-connectivity's IBpfMap (the interface lives in the jar's own class loader) over an
 * insertion-ordered map, with BpfMap's semantics: insertEntry fails on an existing key, replaceEntry on a missing one,
 * getNextKey of a missing key is the first key. The setters are a @VisibleForTesting API: each rebase checks their
 * signatures and the maps initBpfMaps opens (a new map is a new setter).
 */
final class BpfMapsInMemory {
    private BpfMapsInMemory() { }

    /** Sets every map of BpfNetMaps to one in memory; cl: the class loader of service-connectivity.jar. */
    static void install(ClassLoader cl) throws ReflectiveOperationException {
        Class<?> netMaps = cl.loadClass("android.net.connectivity.com.android.server.BpfNetMaps");
        List<String> names = new ArrayList<>();
        for (Method m : netMaps.getMethods()) {
            String n = m.getName();
            if (!n.startsWith("set") || !n.endsWith("MapForTest") || m.getParameterCount() != 1) continue;
            String name = n.substring(3, n.length() - "ForTest".length());
            m.invoke(null, Proxy.newProxyInstance(cl, new Class<?>[] {m.getParameterTypes()[0]}, new InMemory(name)));
            names.add(name);
        }
        D.log("broker: net: BPF maps in memory: " + names);
    }

    private static final class InMemory implements InvocationHandler {
        private final String name;
        private final LinkedHashMap<Object, Object> entries = new LinkedHashMap<>();

        InMemory(String name) { this.name = name; }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            String op = method.getName();
            if (method.getDeclaringClass() == Object.class) {
                switch (op) {
                    case "equals": return proxy == args[0];
                    case "hashCode": return System.identityHashCode(proxy);
                    default: return "BpfMapsInMemory." + name;
                }
            }
            List<Object[]> snapshot;
            synchronized (entries) {
                switch (op) {
                    case "updateEntry": entries.put(args[0], args[1]); return null;
                    case "insertEntry":
                        if (entries.containsKey(args[0])) throw new IllegalStateException(args[0] + " already exists");
                        entries.put(args[0], args[1]);
                        return null;
                    case "replaceEntry":
                        if (!entries.containsKey(args[0])) throw new NoSuchElementException(args[0] + " not found");
                        entries.put(args[0], args[1]);
                        return null;
                    case "insertOrReplaceEntry": return entries.put(args[0], args[1]) == null;
                    case "deleteEntry": return entries.remove(args[0]) != null;
                    case "getFirstKey": return entries.isEmpty() ? null : entries.keySet().iterator().next();
                    case "getNextKey": {
                        boolean found = false;
                        for (Object k : entries.keySet()) {
                            if (found) return k;
                            if (k.equals(args[0])) found = true;
                        }
                        return found || entries.isEmpty() ? null : entries.keySet().iterator().next();
                    }
                    case "isEmpty": return entries.isEmpty();
                    case "containsKey": return entries.containsKey(args[0]);
                    case "getValue": return entries.get(args[0]);
                    case "clear": entries.clear(); return null;
                    case "close": return null;
                    case "forEach":
                        snapshot = new ArrayList<>();
                        for (Map.Entry<Object, Object> e : entries.entrySet()) snapshot.add(new Object[] {e.getKey(), e.getValue()});
                        break;
                    default: throw new UnsupportedOperationException("IBpfMap." + op);
                }
            }
            // forEach: the action outside the lock, on a snapshot (it may delete entries, as callers of BpfMap do)
            Method accept = method.getParameterTypes()[0].getMethod("accept", Object.class, Object.class);
            for (Object[] kv : snapshot) {
                try {
                    accept.invoke(args[0], kv[0], kv[1]);
                } catch (InvocationTargetException e) {
                    throw e.getCause();
                }
            }
            return null;
        }
    }
}
