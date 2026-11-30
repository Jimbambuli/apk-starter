package probe;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * The host's network as the broker sees it (the network-agent side of ConnectivityService): NetworkManager on the system
 * bus (in Flatpak: --system-talk-name=org.freedesktop.NetworkManager), else the NetworkMonitor portal on the session bus
 * (no transport type, no addresses there). After a change the whole state is read again and handed to the listener.
 */
final class HostNetwork {
    /** One snapshot. transport: "wifi", "ethernet", "cellular", "bluetooth", "vpn" (null: no network). */
    static final class State {
        String transport, path, iface, gateway4, gateway6;
        boolean internet, validated, portal, metered;
        int mtu;
        final List<String[]> addrs = new ArrayList<>();   // {address, prefix}
        final List<String> dns = new ArrayList<>(), domains = new ArrayList<>();
        boolean same(State o) { return o != null && String.valueOf(transport).equals(String.valueOf(o.transport)) && String.valueOf(path).equals(String.valueOf(o.path)); }
        @Override public String toString() {
            if (transport == null) return "none";
            StringBuilder a = new StringBuilder();
            for (String[] x : addrs) a.append(x[0]).append('/').append(x[1]).append(' ');
            return transport + " " + iface + " internet=" + internet + " validated=" + validated + " portal=" + portal + " metered=" + metered
                    + " addrs=" + a.toString().trim() + " gw=" + gateway4 + "," + gateway6 + " dns=" + dns + " mtu=" + mtu;
        }
    }
    interface Listener { void changed(State s); }

    static final String NM = "org.freedesktop.NetworkManager", NMP = "/org/freedesktop/NetworkManager";
    boolean portal;   // NetworkManager not reachable: portal
    volatile State state = new State();

    static String gdbus(String... a) {
        List<String> cmd = new ArrayList<>(List.of("gdbus", "call"));
        cmd.addAll(List.of(a));
        try {
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            String out = new String(p.getInputStream().readAllBytes());
            if (!p.waitFor(5, TimeUnit.SECONDS) || p.exitValue() != 0) return null;
            return out;
        } catch (Exception e) { return null; }
    }
    /** A property's value text in GetAll output ('Name': <value>), nested values included. */
    static String prop(String all, String name) {
        if (all == null) return null;
        int i = all.indexOf("'" + name + "': <");
        if (i < 0) return null;
        i += name.length() + 5;
        int depth = 1;
        for (int j = i; j < all.length(); j++) {
            char c = all.charAt(j);
            if (c == '<') depth++;
            else if (c == '>' && --depth == 0) return all.substring(i, j);
        }
        return null;
    }
    @SuppressWarnings("unchecked") static List<Map<String, Object>> maps(Object v) { return v == null ? List.of() : (List<Map<String, Object>>) v; }
    @SuppressWarnings("unchecked") static List<Object> list(Object v) { return v == null ? List.of() : (List<Object>) v; }
    static int num(Object v) { return v instanceof Number ? ((Number) v).intValue() : -1; }
    static String str(Object v) { return v instanceof String && !((String) v).isEmpty() ? (String) v : null; }

    State read() {
        State s = new State();
        Map<String, Object> nm;
        try {
            if (bus == null) bus = Dbus.system();
            nm = bus.getAll(NM, NMP, NM);
        } catch (Dbus.Error e) { portal = true; return readPortal(); }
        portal = false;
        try {
            int st = num(nm.get("State")), conn = num(nm.get("Connectivity")), met = num(nm.get("Metered"));
            String primary = str(nm.get("PrimaryConnection")), type = str(nm.get("PrimaryConnectionType"));
            if (primary == null || primary.equals("/") || st < 50) return s;   // NM_STATE_CONNECTED_LOCAL = 50
            s.path = primary;
            s.transport = type == null ? "ethernet" : type.equals("802-11-wireless") ? "wifi" : type.equals("gsm") || type.equals("cdma") ? "cellular"
                    : type.equals("bluetooth") ? "bluetooth" : type.equals("vpn") || type.equals("wireguard") ? "vpn" : "ethernet";
            s.internet = st >= 60;                                           // CONNECTED_SITE / CONNECTED_GLOBAL
            // NM_CONNECTIVITY_FULL; UNKNOWN (checking disabled) with CONNECTED_GLOBAL counts as validated
            s.validated = conn == 4 || (conn == 0 && st == 70);
            s.portal = conn == 2;
            s.metered = met == 1 || met == 3;                                // NM_METERED_YES / GUESS_YES
            Map<String, Object> ac = bus.getAll(NM, primary, NM + ".Connection.Active");
            List<Object> devs = list(ac.get("Devices"));
            if (!devs.isEmpty()) {
                Map<String, Object> dev = bus.getAll(NM, (String) devs.get(0), NM + ".Device");
                s.iface = str(dev.get("IpInterface"));
                if (s.iface == null) s.iface = str(dev.get("Interface"));
                s.mtu = num(dev.get("Mtu"));
            }
            for (String v : new String[] {"4", "6"}) {
                String cp = str(ac.get("Ip" + v + "Config"));
                if (cp == null || cp.equals("/")) continue;
                Map<String, Object> ip = bus.getAll(NM, cp, NM + ".IP" + v + "Config");
                for (Map<String, Object> a : maps(ip.get("AddressData"))) s.addrs.add(new String[] {(String) a.get("address"), String.valueOf(a.get("prefix"))});
                String gw = str(ip.get("Gateway"));
                if (v.equals("4")) {
                    s.gateway4 = gw;
                    for (Map<String, Object> a : maps(ip.get("NameserverData"))) s.dns.add((String) a.get("address"));
                } else {   // Nameservers aay (16 bytes each)
                    s.gateway6 = gw;
                    for (Object a : list(ip.get("Nameservers"))) s.dns.add(java.net.InetAddress.getByAddress((byte[]) a).getHostAddress());
                }
                for (String k : new String[] {"Searches", "Domains"}) for (Object dom : list(ip.get(k))) if (!s.domains.contains(dom)) s.domains.add((String) dom);
            }
        } catch (Dbus.Error | java.net.UnknownHostException e) { D.log("broker: net: " + e); }   // it changes just now: a signal follows
        return s;
    }

    /** org.freedesktop.portal.NetworkMonitor.GetStatus: available, metered, connectivity (1 local, 2 limited, 3 portal, 4 full). */
    State readPortal() {
        State s = new State();
        Map<?, ?> r;
        try {
            if (session == null) session = Dbus.session();
            r = (Map<?, ?>) session.call(PORTAL, "/org/freedesktop/portal/desktop", "org.freedesktop.portal.NetworkMonitor", "GetStatus", "")[0];
        } catch (Dbus.Error e) { return s; }
        if (!Boolean.TRUE.equals(r.get("available"))) return s;
        int conn = num(r.get("connectivity"));
        s.transport = "ethernet";   // the portal has no transport type
        s.path = "portal";
        s.internet = conn >= 2;
        s.validated = conn == 4;
        s.portal = conn == 3;
        s.metered = Boolean.TRUE.equals(r.get("metered"));
        return s;
    }

    static final String PORTAL = "org.freedesktop.portal.Desktop";
    private Dbus bus, session;   // while started
    private Listener listener;
    /** First state now; then (until stop) every signal that changes it is handed to l. */
    synchronized void start(Listener l) {
        listener = l;
        state = read();
        D.log("broker: net host network (" + (portal ? "portal" : "NetworkManager") + "): " + state);
        if (portal) {
            if (bus != null) { bus.close(); bus = null; }
            if (session != null) session.subscribe(PORTAL, null, "org.freedesktop.portal.NetworkMonitor", "changed", (p, i, m, a) -> check());
        } else {
            bus.subscribe(NM, null, Dbus.PROPS, "PropertiesChanged", (p, i, m, a) -> {
                if (!((String) a[0]).endsWith(".AccessPoint") && !((String) a[0]).endsWith(".Statistics")) check();
            });
            Dbus.EXEC.execute(this::check);   // what changed before the subscription
        }
    }
    private void check() {
        State s;
        Listener l;
        synchronized (this) {
            if (listener == null) return;
            s = read();
            if (s.toString().equals(state.toString())) return;
            state = s; l = listener;
        }
        D.log("broker: net changed: " + s);
        l.changed(s);
    }
    synchronized void stop() {
        listener = null;
        if (bus != null) bus.close();
        if (session != null) session.close();
        bus = session = null;
    }
}
