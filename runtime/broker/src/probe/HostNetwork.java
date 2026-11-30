package probe;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The host's network as the broker sees it (the network-agent side of ConnectivityService): NetworkManager on the system
 * bus (in Flatpak: --system-talk-name=org.freedesktop.NetworkManager), else the NetworkMonitor portal on the session bus
 * (no transport type, no addresses there). Read with gdbus (as DesktopNotifications); "gdbus monitor" reports changes,
 * after each the whole state is read again and handed to the listener.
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
    static String getAll(String path, String iface) {
        return gdbus("--system", "--dest", NM, "--object-path", path, "--method", "org.freedesktop.DBus.Properties.GetAll", iface);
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
    static int num(String v) {
        if (v == null) return -1;
        Matcher m = Pattern.compile("(\\d+)$").matcher(v.trim());
        return m.find() ? Integer.parseInt(m.group(1)) : -1;
    }
    static String str(String v) {
        if (v == null) return null;
        Matcher m = Pattern.compile("'([^']*)'").matcher(v);
        return m.find() ? m.group(1) : null;
    }
    static List<String> strs(String v) {
        List<String> l = new ArrayList<>();
        if (v == null) return l;
        Matcher m = Pattern.compile("'([^']*)'").matcher(v);
        while (m.find()) l.add(m.group(1));
        return l;
    }

    State read() {
        State s = new State();
        String nm = getAll(NMP, NM);
        if (nm == null) { portal = true; return readPortal(); }
        portal = false;
        int st = num(prop(nm, "State")), conn = num(prop(nm, "Connectivity")), met = num(prop(nm, "Metered"));
        String primary = str(prop(nm, "PrimaryConnection")), type = str(prop(nm, "PrimaryConnectionType"));
        if (primary == null || primary.equals("/") || st < 50) return s;   // NM_STATE_CONNECTED_LOCAL = 50
        s.path = primary;
        s.transport = type == null ? "ethernet" : type.equals("802-11-wireless") ? "wifi" : type.equals("gsm") || type.equals("cdma") ? "cellular"
                : type.equals("bluetooth") ? "bluetooth" : type.equals("vpn") || type.equals("wireguard") ? "vpn" : "ethernet";
        s.internet = st >= 60;                                           // CONNECTED_SITE / CONNECTED_GLOBAL
        // NM_CONNECTIVITY_FULL; UNKNOWN (checking disabled) with CONNECTED_GLOBAL counts as validated
        s.validated = conn == 4 || (conn == 0 && st == 70);
        s.portal = conn == 2;
        s.metered = met == 1 || met == 3;                                // NM_METERED_YES / GUESS_YES
        String ac = getAll(primary, NM + ".Connection.Active");
        List<String> devs = strs(prop(ac, "Devices"));
        if (!devs.isEmpty()) {
            String dev = getAll(devs.get(0), NM + ".Device");
            s.iface = str(prop(dev, "IpInterface"));
            if (s.iface == null || s.iface.isEmpty()) s.iface = str(prop(dev, "Interface"));
            s.mtu = num(prop(dev, "Mtu"));
        }
        for (String v : new String[] {"4", "6"}) {
            String cp = str(prop(ac, "Ip" + v + "Config"));
            if (cp == null || cp.equals("/")) continue;
            String ip = getAll(cp, NM + ".IP" + v + "Config");
            Matcher m = Pattern.compile("'address': <'([^']*)'>, 'prefix': <uint32 (\\d+)>").matcher(String.valueOf(prop(ip, "AddressData")));
            while (m.find()) s.addrs.add(new String[] {m.group(1), m.group(2)});
            String gw = str(prop(ip, "Gateway"));
            if (gw != null && !gw.isEmpty()) { if (v.equals("4")) s.gateway4 = gw; else s.gateway6 = gw; }
            if (v.equals("4")) {
                Matcher d = Pattern.compile("'address': <'([^']*)'>").matcher(String.valueOf(prop(ip, "NameserverData")));
                while (d.find()) s.dns.add(d.group(1));
            } else {   // Nameservers aay (16 bytes each)
                Matcher d = Pattern.compile("\\[((?:byte )?0x[0-9a-f]{2}(?:, 0x[0-9a-f]{2}){15})\\]").matcher(String.valueOf(prop(ip, "Nameservers")));
                while (d.find()) {
                    String[] b = d.group(1).replace("byte ", "").split(", ");
                    StringBuilder x = new StringBuilder();
                    for (int k = 0; k < 16; k += 2) x.append(k > 0 ? ":" : "").append(b[k].substring(2)).append(b[k + 1].substring(2));
                    s.dns.add(x.toString());
                }
            }
            for (String dom : strs(prop(ip, "Searches"))) if (!s.domains.contains(dom)) s.domains.add(dom);
            for (String dom : strs(prop(ip, "Domains"))) if (!s.domains.contains(dom)) s.domains.add(dom);
        }
        return s;
    }

    /** org.freedesktop.portal.NetworkMonitor.GetStatus: available, metered, connectivity (1 local, 2 limited, 3 portal, 4 full). */
    State readPortal() {
        State s = new State();
        String r = gdbus("--session", "--dest", "org.freedesktop.portal.Desktop", "--object-path", "/org/freedesktop/portal/desktop",
                "--method", "org.freedesktop.portal.NetworkMonitor.GetStatus");
        if (r == null || !r.contains("'available': <true>")) return s;
        int conn = num(prop(r, "connectivity"));
        s.transport = "ethernet";   // the portal has no transport type
        s.path = "portal";
        s.internet = conn >= 2;
        s.validated = conn == 4;
        s.portal = conn == 3;
        s.metered = r.contains("'metered': <true>");
        return s;
    }

    /** First state now; then a thread follows "gdbus monitor" and calls l after every signal that changes the state. */
    void start(Listener l) {
        state = read();
        D.log("broker: net host network (" + (portal ? "portal" : "NetworkManager") + "): " + state);
        Thread t = new Thread(() -> {
            while (true) {
                try {
                    List<String> cmd = portal ? List.of("gdbus", "monitor", "--session", "--dest", "org.freedesktop.portal.Desktop",
                            "--object-path", "/org/freedesktop/portal/desktop") : List.of("gdbus", "monitor", "--system", "--dest", NM);
                    Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
                    BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()));
                    for (String line; (line = r.readLine()) != null; ) {
                        if (!line.contains("PropertiesChanged") && !line.contains("NetworkMonitor.changed") && !line.contains("StateChanged")) continue;
                        State s = read();
                        if (s.toString().equals(state.toString())) continue;
                        state = s;
                        D.log("broker: net changed: " + s);
                        l.changed(s);
                    }
                    p.waitFor();
                } catch (Exception e) { D.log("broker: net monitor: " + e); }
                try { Thread.sleep(5000); } catch (InterruptedException e) { return; }
            }
        }, "net-monitor");
        t.setDaemon(true);
        t.start();
    }
}
