package probe;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * The host's network as the broker sees it (the network-agent side of ConnectivityService): NetworkManager on the system
 * bus (in Flatpak: --system-talk-name=org.freedesktop.NetworkManager), else the kernel's (Netlink): the default route's
 * interface, its addresses (getifaddrs) and kind (/sys/class/net), the resolver of /etc/resolv.conf; a default route counts
 * as validated (no connectivity check, as NetworkManager's UNKNOWN). Netlink's route, address and link groups tell of changes.
 * After a change the whole state is read again and handed to the listener.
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
    boolean netlink;   // NetworkManager not reachable: the kernel's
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
        } catch (Dbus.Error e) { netlink = true; return readKernel(); }
        netlink = false;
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

    /** /proc/net/route, /proc/net/ipv6_route: {interface, gateway} of the default route with the lowest metric, or null. */
    static String[] defaultRoute(boolean v6) {
        String[] best = null;
        long metric = Long.MAX_VALUE;
        try {
            for (String l : java.nio.file.Files.readAllLines(java.nio.file.Path.of(v6 ? "/proc/net/ipv6_route" : "/proc/net/route"))) {
                String[] f = l.trim().split("\\s+");
                String iface, gw; long m; int flags;
                if (v6) {   // dest plen src splen nexthop metric refcnt use flags iface
                    if (f.length < 10 || !f[0].matches("0{32}") || !f[1].equals("00")) continue;
                    iface = f[9]; m = Long.parseLong(f[5], 16); flags = Integer.parseInt(f[8], 16);
                    gw = f[4].matches("0{32}") ? null : java.net.InetAddress.getByAddress(hex(f[4])).getHostAddress();
                } else {    // Iface Destination Gateway Flags RefCnt Use Metric Mask
                    if (f.length < 8 || !f[1].equals("00000000") || !f[7].equals("00000000")) continue;
                    iface = f[0]; m = Long.parseLong(f[6]); flags = Integer.parseInt(f[3], 16);
                    byte[] g = hex(f[2]);
                    gw = java.net.InetAddress.getByAddress(new byte[] {g[3], g[2], g[1], g[0]}).getHostAddress();   // host order
                    if (gw.equals("0.0.0.0")) gw = null;
                }
                if ((flags & 1) == 0 || (flags & 0x200) != 0 || iface.equals("lo")) continue;   // RTF_UP, not RTF_REJECT
                if (m < metric) { metric = m; best = new String[] {iface, gw}; }
            }
        } catch (Exception e) { return best; }
        return best;
    }
    static byte[] hex(String h) {
        byte[] b = new byte[h.length() / 2];
        for (int i = 0; i < b.length; i++) b[i] = (byte) Integer.parseInt(h.substring(2 * i, 2 * i + 2), 16);
        return b;
    }

    State readKernel() {
        State s = new State();
        String[] r4 = defaultRoute(false), r6 = defaultRoute(true), r = r4 != null ? r4 : r6;
        if (r == null) return s;
        s.iface = r[0];
        s.path = "netlink " + r[0];
        java.io.File sys = new java.io.File("/sys/class/net", r[0]);
        String devtype = "";
        try { for (String l : java.nio.file.Files.readAllLines(new java.io.File(sys, "uevent").toPath())) if (l.startsWith("DEVTYPE=")) devtype = l.substring(8); }
        catch (Exception e) {}
        s.transport = new java.io.File(sys, "wireless").exists() || devtype.equals("wlan") ? "wifi" : devtype.equals("wwan") ? "cellular"
                : devtype.equals("wireguard") || r[0].startsWith("tun") ? "vpn" : "ethernet";
        s.internet = s.validated = true;
        if (r4 != null && r4[0].equals(r[0])) s.gateway4 = r4[1];
        if (r6 != null && r6[0].equals(r[0])) s.gateway6 = r6[1];
        try {
            java.net.NetworkInterface ni = java.net.NetworkInterface.getByName(r[0]);
            if (ni != null) {
                s.mtu = ni.getMTU();
                for (java.net.InterfaceAddress a : ni.getInterfaceAddresses()) {
                    String h = a.getAddress().getHostAddress();
                    int pct = h.indexOf('%');
                    s.addrs.add(new String[] {pct < 0 ? h : h.substring(0, pct), String.valueOf(a.getNetworkPrefixLength())});
                }
            }
        } catch (java.net.SocketException e) { D.log("broker: net: " + e); }
        try {
            for (String l : java.nio.file.Files.readAllLines(java.nio.file.Path.of("/etc/resolv.conf"))) {
                String[] f = l.trim().split("\\s+");
                if (f.length >= 2 && f[0].equals("nameserver")) s.dns.add(f[1]);
                else if (f[0].equals("search") || f[0].equals("domain"))
                    for (int i = 1; i < f.length; i++) if (!s.domains.contains(f[i])) s.domains.add(f[i]);
            }
        } catch (Exception e) {}
        return s;
    }

    /** Changes of links, addresses and routes: a Netlink socket of the route groups; every message reads the state again. */
    private java.io.FileDescriptor nl;
    private void watchKernel() {
        try {
            nl = android.system.Os.socket(android.system.OsConstants.AF_NETLINK, android.system.OsConstants.SOCK_DGRAM | android.system.OsConstants.SOCK_CLOEXEC,
                    android.system.OsConstants.NETLINK_ROUTE);
            // RTMGRP_LINK, RTMGRP_IPV4_IFADDR, RTMGRP_IPV4_ROUTE, RTMGRP_IPV6_IFADDR, RTMGRP_IPV6_ROUTE
            android.system.Os.bind(nl, (java.net.SocketAddress) Class.forName("android.system.NetlinkSocketAddress")   // libcore's, not in the SDK
                    .getConstructor(int.class, int.class).newInstance(0, 0x1 | 0x10 | 0x40 | 0x100 | 0x400));
        } catch (Exception e) { D.log("broker: net: no netlink: " + e); return; }
        java.io.FileDescriptor fd = nl;
        Thread t = new Thread(() -> {
            byte[] buf = new byte[16384];
            android.system.StructPollfd p = new android.system.StructPollfd();
            p.fd = fd; p.events = (short) android.system.OsConstants.POLLIN;
            while (true) {
                synchronized (this) { if (nl != fd) break; }
                try {
                    if (android.system.Os.poll(new android.system.StructPollfd[] {p}, 1000) <= 0) continue;
                    android.system.Os.read(fd, buf, 0, buf.length);
                    while (android.system.Os.poll(new android.system.StructPollfd[] {p}, 200) > 0) android.system.Os.read(fd, buf, 0, buf.length);   // a burst
                } catch (Exception e) { break; }
                check();
            }
            try { android.system.Os.close(fd); } catch (Exception e) {}
        }, "netlink");
        t.setDaemon(true);
        t.start();
    }

    private Dbus bus;   // while started
    private Listener listener;
    /** First state now; then (until stop) every signal that changes it is handed to l. */
    synchronized void start(Listener l) {
        listener = l;
        state = read();
        D.log("broker: net host network (" + (netlink ? "netlink" : "NetworkManager") + "): " + state);
        if (netlink) {
            if (bus != null) { bus.close(); bus = null; }
            watchKernel();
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
        bus = null;
        nl = null;   // the watching thread closes it
    }
}
