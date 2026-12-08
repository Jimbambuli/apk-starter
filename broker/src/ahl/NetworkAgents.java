package ahl;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.InetAddresses;
import android.net.IpPrefix;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkAgent;
import android.net.NetworkAgentConfig;
import android.net.NetworkCapabilities;
import android.net.NetworkProvider;
import android.net.NetworkRequest;
import android.net.NetworkScore;
import android.net.RouteInfo;
import android.os.Handler;
import android.os.HandlerThread;
import java.io.File;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The desktop's networks as NetworkAgents of a NetworkProvider (AHL draft 7.2 §7 c: no Wi-Fi or Ethernet stack of AOSP; a
 * NetworkAgent maps NetworkManager), as a device's Wi-Fi or Ethernet service registers its networks with the unchanged
 * ConnectivityService. The state comes from the desktop side: NetworkManager over the system bus through the desktop bridge,
 * else the kernel's interfaces (HostNetwork). Each network of the host (an active connection of NetworkManager) is an agent
 * of its own: a new one appears -> a new agent (ConnectivityService gives it a new netId), one goes -> its agent
 * unregisters, a change -> the agent sends its LinkProperties, capabilities and score and its monitor reports
 * NetworkManager's result again (NetworkStack). Every agent declines clat: AHL runs no clatd, the host does NAT64 itself.
 * A VPN of the host is not registered: a VPN network belongs to a VPN owner in ConnectivityService (named gap).
 * What netd learns from ConnectivityService (the networks, their interface and DNS servers, the default network) goes to
 * the host of the DnsResolver module (ahl_resolv: a lookup without a network goes to the default one): /data/misc/net/networks
 * in the device world, netd's directory there.
 */
final class NetworkAgents {
    private final Context ctx;
    private final Handler handler;
    private final NetworkProvider provider;
    private final HostNetwork host = new HostNetwork();
    private final Map<String, Net> nets = new HashMap<>();   // by HostNetwork.State.path, on the handler's thread

    private static final class Net { NetworkAgent agent; String state; }

    NetworkAgents(Context ctx) {
        this.ctx = ctx;
        HandlerThread t = new HandlerThread("NetworkAgents");
        t.start();
        handler = new Handler(t.getLooper());
        ConnectivityManager cm = ctx.getSystemService(ConnectivityManager.class);
        provider = new NetworkProvider(ctx, t.getLooper(), "AHL-NetworkManager");
        cm.registerNetworkProvider(provider);
        cm.registerNetworkCallback(new NetworkRequest.Builder().clearCapabilities().build(), new ConnectivityManager.NetworkCallback() {
            @Override public void onAvailable(Network n) { publish(cm); }
            @Override public void onLinkPropertiesChanged(Network n, LinkProperties lp) { publish(cm); }
            @Override public void onLost(Network n) { publish(cm); }
        }, handler);
        host.start(s -> handler.post(() -> apply(s)));
        List<HostNetwork.State> first = host.nets;
        handler.post(() -> apply(first));
    }

    private void apply(List<HostNetwork.State> states) {
        Map<String, HostNetwork.State> now = new HashMap<>();
        for (HostNetwork.State s : states) {
            if (s.transport.equals("vpn")) continue;
            now.put(s.path, s);
        }
        for (String path : new ArrayList<>(nets.keySet())) if (!now.containsKey(path)) {
            Net n = nets.remove(path);
            D.log("broker: net: agent gone: " + n.agent.getNetwork() + " " + path);
            n.agent.unregister();
        }
        for (HostNetwork.State s : now.values()) {
            Net n = nets.get(s.path);
            String text = s.toString() + " " + s.connectivity;
            if (n != null && text.equals(n.state)) continue;
            NetworkCapabilities nc = capabilities(s);
            LinkProperties lp = linkProperties(s);
            NetworkScore score = new NetworkScore.Builder().setLegacyInt(s.dflt ? 60 : 50).setTransportPrimary(s.dflt).build();
            if (n == null) {
                n = new Net();
                NetworkAgentConfig cfg = new NetworkAgentConfig.Builder().setNat64DetectionEnabled(false)
                        .setLegacyType(legacyType(s)).setLegacyTypeName(s.transport.toUpperCase(java.util.Locale.ROOT)).build();
                n.agent = new NetworkAgent(ctx, handler.getLooper(), "AHL-" + s.iface, nc, lp, score, cfg, provider) { };
                Network network = n.agent.register();
                NetworkStack.STATES.put(network.getNetId(), s);
                n.agent.markConnected();
                nets.put(s.path, n);
                D.log("broker: net: agent up: " + network + " " + s);
            } else {
                NetworkStack.STATES.put(n.agent.getNetwork().getNetId(), s);
                n.agent.sendNetworkCapabilities(nc);
                n.agent.sendLinkProperties(lp);
                n.agent.sendNetworkScore(score);
                NetworkStack.reevaluate(n.agent.getNetwork().getNetId());
                D.log("broker: net: agent changed: " + n.agent.getNetwork() + " " + s);
            }
            n.state = text;
        }
    }

    private static int legacyType(HostNetwork.State s) {
        switch (s.transport) {
            case "wifi": return ConnectivityManager.TYPE_WIFI;
            case "cellular": return ConnectivityManager.TYPE_MOBILE;
            case "bluetooth": return ConnectivityManager.TYPE_BLUETOOTH;
            default: return ConnectivityManager.TYPE_ETHERNET;
        }
    }

    static NetworkCapabilities capabilities(HostNetwork.State s) {
        int transport = s.transport.equals("wifi") ? NetworkCapabilities.TRANSPORT_WIFI
                : s.transport.equals("cellular") ? NetworkCapabilities.TRANSPORT_CELLULAR
                : s.transport.equals("bluetooth") ? NetworkCapabilities.TRANSPORT_BLUETOOTH : NetworkCapabilities.TRANSPORT_ETHERNET;
        NetworkCapabilities.Builder b = new NetworkCapabilities.Builder().addTransportType(transport);
        for (int c : new int[] {NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED, NetworkCapabilities.NET_CAPABILITY_TRUSTED,
                NetworkCapabilities.NET_CAPABILITY_NOT_VPN, NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING,
                NetworkCapabilities.NET_CAPABILITY_NOT_CONGESTED, NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED,
                NetworkCapabilities.NET_CAPABILITY_NOT_VCN_MANAGED})
            b.addCapability(c);
        if (s.internet) b.addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
        if (!s.metered) b.addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED);
        return b.build();
    }

    static LinkProperties linkProperties(HostNetwork.State s) {
        LinkProperties lp = new LinkProperties();
        lp.setInterfaceName(s.iface);
        if (s.mtu > 0) lp.setMtu(s.mtu);
        for (String[] a : s.addrs) lp.addLinkAddress(new LinkAddress(InetAddresses.parseNumericAddress(a[0]), Integer.parseInt(a[1])));
        for (String g : new String[] {s.gateway4, s.gateway6}) if (g != null && !g.isEmpty())
            lp.addRoute(new RouteInfo(new IpPrefix(g.contains(":") ? "::/0" : "0.0.0.0/0"), InetAddresses.parseNumericAddress(g), s.iface));
        for (String d : s.dns) lp.addDnsServer(InetAddresses.parseNumericAddress(d));
        if (!s.domains.isEmpty()) lp.setDomains(String.join(" ", s.domains));
        return lp;
    }

    /** The networks as netd knows them from ConnectivityService (networkCreate, networkAddInterface, networkSetDefault,
     *  setResolverConfiguration), for ahl_resolv (broker/jni/resolv_device.c): /data/misc/net/networks, first "default NETID"
     *  if there is a default network, then "NETID IFINDEX [DNS SERVER...]" per network, replaced as a whole. IFINDEX 0: no
     *  interface of this namespace. */
    private static void publish(ConnectivityManager cm) {
        StringBuilder b = new StringBuilder();
        Network d = cm.getActiveNetwork();
        if (d != null) b.append("default ").append(d.getNetId()).append('\n');
        for (Network n : cm.getAllNetworks()) {
            LinkProperties lp = cm.getLinkProperties(n);
            if (lp == null) continue;
            int i;
            try { i = android.system.Os.if_nametoindex(lp.getInterfaceName()); } catch (Throwable e) { i = 0; }
            b.append(n.getNetId()).append(' ').append(Math.max(i, 0));
            for (InetAddress a : lp.getDnsServers()) b.append(' ').append(a.getHostAddress());
            b.append('\n');
        }
        File dir = new File("/data/misc/net"), t = new File(dir, "networks.new");
        try {
            dir.mkdirs();
            Files.write(t.toPath(), b.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            Files.move(t.toPath(), new File(dir, "networks").toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (java.io.IOException e) { D.log("broker: net: networks for apps: " + e); }
    }
}
