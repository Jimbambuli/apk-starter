package probe;

import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.IpPrefix;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkInfo;
import android.net.NetworkRequest;
import android.net.RouteInfo;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Message;
import android.os.Messenger;
import android.os.Parcel;
import android.os.RemoteException;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * ConnectivityService ("connectivity") with the host's networks (HostNetwork: NetworkManager or the kernel's), each
 * interface a network of its own as each NetworkAgent is on a device. AOSP's ConnectivityService itself cannot run here:
 * it needs netd (INetd for every network it creates), its BPF maps (BpfNetMaps) and the DnsResolver and NetworkStack
 * modules. Like ConnectivityService: a network gets a new netId (from 100) each time it comes up; capabilities follow
 * NetworkManager (transport, VALIDATED from its connectivity check, NOT_METERED, CAPTIVE_PORTAL); NetworkRequests are
 * matched with canBeSatisfiedBy (rematchAllNetworksAndRequests): a listen gets every matching network, a request the
 * default network if it matches, else one other matching network, a default-network callback the default network;
 * a request whose network is replaced gets no LOST while a successor exists. Callbacks are Messages to the request's
 * Messenger as in callCallbackForRequest (bundle: NetworkRequest, Network, NetworkCapabilities, LinkProperties);
 * CONNECTIVITY_ACTION as LegacyTypeTracker, for the default network. The host's networks are followed while someone uses
 * them (an app's calls, requests or receivers, a job waiting for a network). NetworkAgents of apps (registerNetworkAgent)
 * only for test networks (TRANSPORT_TEST, MANAGE_TEST_NETWORKS: the shell's instrumentation, TestNetworks): a network
 * beside the host's from the agent's CONNECTED to its DISCONNECTED or death, never the default one. Not modelled: per-uid
 * blocking, VPN ownership, PendingIntent requests, network scores, agents of other transports (NETWORK_FACTORY).
 */
final class Connectivity extends android.net.IConnectivityManager.Stub implements Broker.Receives, Broker.Died {
    static final int NONE = 0, LISTEN = 1, TRACK_DEFAULT = 2, REQUEST = 3, TRACK_SYSTEM_DEFAULT = 5;   // NetworkRequest.Type
    static final class Req {
        NetworkRequest r; Messenger m; int type, uid, pid; String pkg; boolean location;   // location: FLAG_INCLUDE_LOCATION_INFO
        final List<Network> on = new ArrayList<>();   // the networks it was told of (one at most, except for a listen)
        java.util.concurrent.ScheduledFuture<?> timeout;
    }
    final java.util.concurrent.atomic.AtomicInteger ids = new java.util.concurrent.atomic.AtomicInteger(1);
    final List<Req> reqs = new ArrayList<>();
    final HostNetwork host = new HostNetwork();
    List<HostNetwork.State> hostStates = List.of();   // the last ones applied
    final List<Agent> agents = new ArrayList<>();     // registered, until DISCONNECTED or death
    int nextNetId = 100;
    /** One network as the callers see it. */
    static final class Net {
        Network net; NetworkCapabilities caps; LinkProperties lp; HostNetwork.State host;
        Net under;   // a VPN's underlying network
        int legacyType() {
            return caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ? ConnectivityManager.TYPE_VPN : caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ? ConnectivityManager.TYPE_WIFI
                    : caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ? ConnectivityManager.TYPE_MOBILE : ConnectivityManager.TYPE_ETHERNET;
        }
        NetworkInfo info() {
            int type = legacyType();
            NetworkInfo i = new NetworkInfo(type, 0, type == ConnectivityManager.TYPE_WIFI ? "WIFI" : type == ConnectivityManager.TYPE_MOBILE ? "MOBILE"
                    : type == ConnectivityManager.TYPE_VPN ? "VPN" : "ETHERNET", "");
            i.setIsAvailable(true);
            i.setRoaming(false);
            i.setDetailedState(NetworkInfo.DetailedState.CONNECTED, null, null);
            return i;
        }
    }
    /** The state as the callers see it: all networks, and the default one's fields (null: no default network). */
    static final class Snap {
        final List<Net> all = new ArrayList<>();
        Net def;
        Network net; NetworkCapabilities caps; LinkProperties lp; HostNetwork.State host;
        boolean is(Network n) { return n != null && n.equals(net); }
        Net get(Network n) { for (Net x : all) if (x.net.equals(n)) return x; return null; }
        /** getActiveNetworkInfo: behind a VPN its underlying network's (ConnectivityService.getUnfilteredActiveNetworkState). */
        NetworkInfo info() { return def == null ? null : def.under != null ? def.under.info() : def.info(); }
        /** LegacyTypeTracker: the default network if it is of the type, else the first of the type. */
        Net ofType(int type) {
            if (def != null && def.legacyType() == type) return def;
            for (Net x : all) if (x.legacyType() == type) return x;
            return null;
        }
        NetworkInfo info(int type) { Net x = ofType(type); return x == null ? null : x.info(); }
    }
    volatile Snap cur = new Snap();

    Connectivity() { Broker.ON_PROCESS_DIED.add(this); }
    static Connectivity service() { return (Connectivity) Broker.service("connectivity"); }

    // ---- the host side is there while someone uses it: a uid, or who in the broker
    final Set<Object> users = new HashSet<>();   // its own lock, never taken with this one held
    boolean started;                             // with users
    void use(Object who) {
        synchronized (users) {
            users.add(who);
            if (started) return;
            long t0 = System.nanoTime();
            long id = Binder.clearCallingIdentity();
            try {
                host.start(this::update);
                synchronized (this) { cur = apply(host.nets); if (cur.def != null) broadcast(cur.info(), null); }
            } finally { Binder.restoreCallingIdentity(id); }
            started = true;
            D.log("broker: net: first user " + who + ", networks read in " + D.ms(t0) + " ms");
        }
    }
    void done(Object who) {
        synchronized (users) {
            if (!users.remove(who) || !users.isEmpty()) return;
            D.log("broker: net: no users");
            host.stop();
            started = false;
            synchronized (this) { cur = new Snap(); publish(cur); }
            BroadcastQueue.unsticky(ConnectivityManager.CONNECTIVITY_ACTION);
        }
    }
    public void processDied(int uid, int pid, boolean last) {
        synchronized (this) { reqs.removeIf(q -> { boolean m = q.pid == pid; if (m && q.timeout != null) q.timeout.cancel(false); return m; }); }
        if (last) done(uid);
    }
    public void receiver(String action, int uid) { use(uid); }
    Snap state() { enforceAccess(); use(Binder.getCallingUid()); return cur; }
    /** For the broker's own modules, for the calling app. */
    HostNetwork.State host() { use(Binder.getCallingUid()); return cur.host; }
    /** WifiManager's network: the one on its device's interface (WifiHost), else the first Wi-Fi network. */
    Network wifiNetwork() {
        use(Binder.getCallingUid());
        Net w = wifi(cur);
        return w == null ? null : w.net;
    }
    static Net wifi(Snap s) {
        Wifi f = (Wifi) Broker.SERVICES.get("wifi");
        String dev = f == null ? null : f.host.iface;
        Net first = null;
        for (Net x : s.all) if (x.host != null && "wifi".equals(x.host.transport)) {
            if (x.host.iface.equals(dev)) return x;
            if (first == null) first = x;
        }
        return first;
    }
    /** The host state of the network on an interface (null: none), for the Wi-Fi of a device. */
    HostNetwork.State state(String iface) {
        use(Binder.getCallingUid());
        for (Net x : cur.all) if (x.host != null && x.host.iface.equals(iface)) return x.host;
        return null;
    }

    @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
        try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
    }
    static void enforceAccess() {   // ConnectivityService.enforceAccessPermission
        if (Am.checkComponentPermission(android.Manifest.permission.ACCESS_NETWORK_STATE, Binder.getCallingPid(), Binder.getCallingUid(), 0, -1, true)
                != PackageManager.PERMISSION_GRANTED)
            throw new SecurityException(Binder.getCallingUid() + " does not have android.permission.ACCESS_NETWORK_STATE.");
    }

    /** New host state: network objects for it (state lock held); a network keeps its netId while it stays. */
    Snap apply(List<HostNetwork.State> states) {
        Snap n = new Snap();
        for (HostNetwork.State s : states) {
            Net x = new Net();
            x.host = s;
            for (Net o : cur.all) if (o.host != null && s.same(o.host)) x.net = o.net;
            if (x.net == null) x.net = new Network(nextNetId++);
            NetworkCapabilities.Builder b = new NetworkCapabilities.Builder();
            b.addTransportType(s.transport.equals("wifi") ? NetworkCapabilities.TRANSPORT_WIFI : s.transport.equals("cellular") ? NetworkCapabilities.TRANSPORT_CELLULAR
                    : s.transport.equals("bluetooth") ? NetworkCapabilities.TRANSPORT_BLUETOOTH : s.transport.equals("vpn") ? NetworkCapabilities.TRANSPORT_VPN
                    : NetworkCapabilities.TRANSPORT_ETHERNET);
            if (s.transport.equals("vpn")) b.removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN);
            if (s.internet) b.addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
            if (s.validated) b.addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
            if (s.portal) b.addCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL);
            if (!s.metered) b.addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED);
            for (int c : new int[] {NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING, NetworkCapabilities.NET_CAPABILITY_NOT_CONGESTED,
                    NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED, NetworkCapabilities.NET_CAPABILITY_FOREGROUND,
                    NetworkCapabilities.NET_CAPABILITY_NOT_VCN_MANAGED, NetworkCapabilities.NET_CAPABILITY_NOT_BANDWIDTH_CONSTRAINED}) b.addCapability(c);
            x.caps = b.build();
            LinkProperties l = new LinkProperties();
            l.setInterfaceName(s.iface);
            if (s.mtu > 0) l.setMtu(s.mtu);
            try {
                for (String[] a : s.addrs) {
                    LinkAddress la = new LinkAddress(InetAddress.getByName(a[0]), Integer.parseInt(a[1]));
                    l.addLinkAddress(la);
                    // the directly connected route of the address, as IpClient reports it
                    if (!la.getAddress().isLinkLocalAddress()) l.addRoute(new RouteInfo(new IpPrefix(la.getAddress(), la.getPrefixLength()), null, s.iface));
                }
                for (String d : s.dns) l.addDnsServer(InetAddress.getByName(d));
                if (s.gateway4 != null) l.addRoute(new RouteInfo(new IpPrefix("0.0.0.0/0"), InetAddress.getByName(s.gateway4), s.iface));
                if (s.gateway6 != null) l.addRoute(new RouteInfo(new IpPrefix("::/0"), InetAddress.getByName(s.gateway6), s.iface));
            } catch (java.net.UnknownHostException e) { D.log("broker: net address: " + e); }   // numeric only, no lookup
            if (!s.domains.isEmpty()) l.setDomains(String.join(" ", s.domains));
            x.lp = l;
            n.all.add(x);
            if (s.dflt && n.def == null) n.def = x;
        }
        // a VPN (applyUnderlyingCapabilities): over the first network that is no VPN and reaches the internet, the
        // default one if it is that, else the next by route metric; its transports too, metered if that one is
        for (Net x : n.all) {
            if (!x.host.transport.equals("vpn")) continue;
            for (Net u : n.all) if (x.under == null && !u.host.transport.equals("vpn") && u.host.internet) x.under = u;
            NetworkCapabilities.Builder b = new NetworkCapabilities.Builder(x.caps);
            if (x.under != null) {
                for (int t : x.under.caps.getTransportTypes()) b.addTransportType(t);
                if (!x.under.caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)) b.removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED);
                b.setUnderlyingNetworks(List.of(x.under.net));
            }
            b.setTransportInfo(new android.net.VpnTransportInfo(android.net.VpnManager.TYPE_VPN_PLATFORM, null));   // the system's, no app's VpnService
            x.caps = b.build();
        }
        hostStates = states;
        for (Agent a : agents) if (a.connected) {   // a copy: the snapshots are compared
            Net x = new Net();
            x.net = a.network; x.caps = a.caps; x.lp = a.lp;
            n.all.add(x);
        }
        if (n.def != null) { n.net = n.def.net; n.caps = n.def.caps; n.lp = n.def.lp; n.host = n.def.host; }
        publish(n);
        return n;
    }

    /** The networks for the netd client in the app processes (libwegc_netd, as netd knows them from ConnectivityService):
     *  WEGC_RUN/net/networks, a line "netId ifindex [dns server...]" each, replaced as a whole; first "default netId" if
     *  there is a default network (netd's network for a query without one). */
    static void publish(Snap n) {
        StringBuilder b = new StringBuilder();
        if (n.def != null) b.append("default ").append(n.def.net.getNetId()).append('\n');
        for (Net x : n.all) {
            int i;
            try { i = android.system.Os.if_nametoindex(x.lp.getInterfaceName()); } catch (Throwable e) { i = 0; }
            if (i < 0) i = 0;   // 0: not an interface of this namespace (a test's fake NetworkManager): no binding, the host's resolver
            b.append(x.net.getNetId()).append(' ').append(i);
            for (InetAddress d : x.lp.getDnsServers()) b.append(' ').append(d.getHostAddress());
            b.append('\n');
        }
        java.io.File dir = new java.io.File(System.getenv("WEGC_RUN"), "net"), t = new java.io.File(dir, "networks.new");
        try {
            dir.mkdirs();
            java.nio.file.Files.write(t.toPath(), b.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            java.nio.file.Files.move(t.toPath(), new java.io.File(dir, "networks").toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        } catch (java.io.IOException e) { D.log("broker: net: networks for apps: " + e); }
    }

    /** The capabilities for a caller (createWithLocationInfoSanitizedIfNecessaryWhenParceled): its view of the Wi-Fi info. */
    static NetworkCapabilities capsFor(Net x, int uid, String pkg, boolean includeLocation) {
        NetworkCapabilities c = x.caps, n = new NetworkCapabilities(c);
        android.net.wifi.WifiInfo i = uid >= android.os.Process.FIRST_APPLICATION_UID && c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                && x.host != null && x.host.transport.equals("wifi") ? Wifi.transportInfo(uid, x.host.iface) : null;
        if (i != null) n.setTransportInfo(Wifi.redacted(i, uid, pkg, includeLocation));
        if (uid >= android.os.Process.FIRST_APPLICATION_UID) n.setUnderlyingNetworks(null);   // only for NETWORK_SETTINGS (system)
        return n;
    }

    /** HostNetwork listener: callbacks to every request whose networks changed (ConnectivityService.rematchAllNetworksAndRequests). */
    void update(List<HostNetwork.State> s) {
        synchronized (this) {
            Snap old = cur;
            cur = apply(s);
            for (Req q : new ArrayList<>(reqs)) match(q, old);
            if (old.def != null && !old.def.net.equals(cur.net)) broadcast(cur.info(), old.info());
            else if (old.def == null && cur.def != null) broadcast(cur.info(), null);
            if (cur.def != null && (old.def == null || !old.def.net.equals(cur.def.net))) reportNetworkActive();
        }
        IBinder jobs = Broker.SERVICES.get("jobscheduler");
        if (jobs != null) Scheduling.TIMER.execute(((Jobs) jobs)::networkChanged);
    }
    /** LegacyTypeTracker/sendLegacyNetworkBroadcast: the old network's type is disconnected, then the new one's connected
     *  (the same type again: only its latest state). */
    void broadcast(NetworkInfo now, NetworkInfo gone) {
        if (gone != null) {
            gone.setDetailedState(NetworkInfo.DetailedState.DISCONNECTED, null, null);
            Intent i = intent(gone);
            if (now != null) i.putExtra("otherNetwork", now);   // EXTRA_OTHER_NETWORK_INFO
            else i.putExtra(ConnectivityManager.EXTRA_NO_CONNECTIVITY, true);
            BroadcastQueue.system(i, true, android.os.Build.VERSION_CODES.M);
        }
        if (now != null) BroadcastQueue.system(intent(now), true, android.os.Build.VERSION_CODES.M);
    }
    Intent intent(NetworkInfo i) {
        NetworkCapabilities c = cur.caps;
        return new Intent(ConnectivityManager.CONNECTIVITY_ACTION).addFlags(Intent.FLAG_RECEIVER_REGISTERED_ONLY_BEFORE_BOOT | Intent.FLAG_RECEIVER_VISIBLE_TO_INSTANT_APPS)
                .putExtra(ConnectivityManager.EXTRA_NETWORK_INFO, i).putExtra(ConnectivityManager.EXTRA_NETWORK_TYPE, i.getType())
                .putExtra("inetCondition", c != null && c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) ? 100 : 0);   // EXTRA_INET_CONDITION
    }
    /** The networks that satisfy q now: a listen every matching one; a default-network callback the default network;
     *  a request the default network if it matches, else the one it has if that still matches, else the first matching. */
    List<Net> satisfiers(Req q) {
        Snap s = cur;
        List<Net> r = new ArrayList<>();
        if (q.type == TRACK_DEFAULT || q.type == TRACK_SYSTEM_DEFAULT) { if (s.def != null) r.add(s.def); return r; }
        for (Net x : s.all) if (q.r.canBeSatisfiedBy(x.caps)) r.add(x);
        if (q.type == LISTEN || r.size() <= 1) return r;
        Net one = r.contains(s.def) ? s.def : null;
        for (Net x : r) if (one == null && q.on.contains(x.net)) one = x;
        return List.of(one != null ? one : r.get(0));
    }
    /** Sends what changed for q against the state old: LOST (a network gone or no longer matching; not to a request
     *  that has a successor), AVAILABLE (new), CAP/IP_CHANGED (the same network changed). */
    void match(Req q, Snap old) {
        List<Net> want = satisfiers(q);
        List<Network> nets = new ArrayList<>();
        for (Net x : want) nets.add(x.net);
        for (Network n : new ArrayList<>(q.on)) {
            if (nets.contains(n)) continue;
            q.on.remove(n);
            if (q.type == LISTEN || want.isEmpty()) send(q, ConnectivityManager.CALLBACK_LOST, n, null, false);
        }
        for (Net x : want) {
            if (!q.on.contains(x.net)) {
                q.on.add(x.net);
                if (q.timeout != null) q.timeout.cancel(false);
                send(q, ConnectivityManager.CALLBACK_AVAILABLE, x.net, x, true);
                continue;
            }
            Net o = old == null ? null : old.get(x.net);
            if (o == null || !o.caps.equals(x.caps)) send(q, ConnectivityManager.CALLBACK_CAP_CHANGED, x.net, x, false);
            if (o == null || !o.lp.equals(x.lp)) send(q, ConnectivityManager.CALLBACK_IP_CHANGED, x.net, x, false);
        }
    }
    void send(Req q, int what, Network n, Net x, boolean all) {
        if (q.m == null) return;
        Bundle b = new Bundle();
        b.putParcelable(NetworkRequest.class.getSimpleName(), q.r);
        if (n != null) b.putParcelable(Network.class.getSimpleName(), n);
        if ((all || what == ConnectivityManager.CALLBACK_CAP_CHANGED) && x != null) b.putParcelable(NetworkCapabilities.class.getSimpleName(), capsFor(x, q.uid, q.pkg, q.location));
        if ((all || what == ConnectivityManager.CALLBACK_IP_CHANGED) && x != null) b.putParcelable(LinkProperties.class.getSimpleName(), new LinkProperties(x.lp));
        Message msg = Message.obtain();
        msg.what = what; msg.setData(b);
        try { q.m.send(msg); }
        catch (RemoteException e) { D.log("broker: net callback to uid " + q.uid + ": " + e + ", request dropped"); reqs.remove(q); }
    }

    public Network getActiveNetwork() { return state().net; }
    public Network getActiveNetworkForUid(int uid, boolean ib) { return state().net; }
    public NetworkInfo getActiveNetworkInfo() { return state().info(); }
    public NetworkInfo getActiveNetworkInfoForUid(int uid, boolean ib) { return state().info(); }
    public NetworkInfo getNetworkInfo(int type) { return state().info(type); }
    public NetworkInfo getNetworkInfoForUid(Network n, int uid, boolean ib) { Net x = state().get(n); return x == null ? null : x.info(); }
    /** LegacyTypeTracker: one per legacy type. */
    public NetworkInfo[] getAllNetworkInfo() {
        Snap s = state();
        List<NetworkInfo> r = new ArrayList<>();
        for (int t : new int[] {ConnectivityManager.TYPE_MOBILE, ConnectivityManager.TYPE_WIFI, ConnectivityManager.TYPE_ETHERNET}) { NetworkInfo i = s.info(t); if (i != null) r.add(i); }
        return r.toArray(new NetworkInfo[0]);
    }
    public Network getNetworkForType(int type) { Net x = state().ofType(type); return x == null ? null : x.net; }
    public Network[] getAllNetworks() {
        Snap s = state();
        Network[] r = new Network[s.all.size()];
        for (int i = 0; i < r.length; i++) r[i] = s.all.get(i).net;
        return r;
    }
    public LinkProperties getActiveLinkProperties() { Snap s = state(); return s.lp == null ? null : new LinkProperties(s.lp); }
    public LinkProperties getLinkPropertiesForType(int type) { Net x = state().ofType(type); return x == null ? null : new LinkProperties(x.lp); }
    public LinkProperties getLinkProperties(Network n) { Net x = state().get(n); return x == null ? null : new LinkProperties(x.lp); }
    public NetworkCapabilities getNetworkCapabilities(Network n, String pkg, String tag) { Net x = state().get(n); return x == null ? null : capsFor(x, Binder.getCallingUid(), pkg, false); }
    public NetworkCapabilities[] getDefaultNetworkCapabilitiesForUser(int user, String pkg, String tag) {
        Snap s = state(); return s.caps == null ? new NetworkCapabilities[0] : new NetworkCapabilities[] {capsFor(s.def, Binder.getCallingUid(), pkg, false)};
    }
    /** As ConnectivityService (NetworkPolicyManager.isNetworkMetered): no network counts as metered. */
    public boolean isActiveNetworkMetered() { Snap s = state(); return s.caps == null || !s.caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED); }
    /** NetworkActivityTracker: no interface has an idle timer (netd's idletimer), so the default network is always active,
     *  with or without one, and as on V+ (mTrackMultiNetworkActivities) the listeners hear onNetworkActive whenever a
     *  network becomes the default one (updateDefaultNetworkActivity). */
    final android.os.RemoteCallbackList<android.net.connectivity.android.net.INetworkActivityListener> activity = new android.os.RemoteCallbackList<>();
    public boolean isDefaultNetworkActive() { return true; }
    public void registerNetworkActivityListener(android.net.connectivity.android.net.INetworkActivityListener l) { use(Binder.getCallingUid()); activity.register(l); }
    public void unregisterNetworkActivityListener(android.net.connectivity.android.net.INetworkActivityListener l) { activity.unregister(l); }
    /** ConnectivityService.getConnectionOwnerUid: the owner is shown only to the network stack and to the VpnService VPN
     *  that applies to it. There is no VpnService VPN here (Vpns) and no app holds NETWORK_STACK; sock_diag would not tell
     *  the app either (every app socket belongs to the one desktop user). */
    public int getConnectionOwnerUid(android.net.connectivity.android.net.ConnectionInfo c) {   // as jarjar renamed it
        if (c.protocol != android.system.OsConstants.IPPROTO_TCP && c.protocol != android.system.OsConstants.IPPROTO_UDP)
            throw new IllegalArgumentException("Unsupported protocol " + c.protocol);
        return android.os.Process.INVALID_UID;
    }
    /** ConnectivityDiagnosticsManager: reports and data stall notices go to callbacks whose caller administers or owns the
     *  network (checkConnectivityDiagnosticsPermissions: NETWORK_STACK, owner or administrator uid, carrier privileges);
     *  no app is one here, so a callback is kept until it is unregistered and never called. */
    final android.os.RemoteCallbackList<android.net.IConnectivityDiagnosticsCallback> diagnostics = new android.os.RemoteCallbackList<>();
    public void registerConnectivityDiagnosticsCallback(android.net.IConnectivityDiagnosticsCallback cb, android.net.NetworkRequest request, String pkg) {
        java.util.Objects.requireNonNull(cb, "callback must not be null");
        java.util.Objects.requireNonNull(request, "request must not be null");
        java.util.Objects.requireNonNull(pkg, "callingPackageName must not be null");
        if (request.legacyType != -1)   // ConnectivityManager.TYPE_NONE (hidden)
            throw new IllegalArgumentException("ConnectivityManager.TYPE_* are deprecated. Please use NetworkCapabilities instead.");
        if (Broker.appOps.checkPackage(Binder.getCallingUid(), pkg) != android.app.AppOpsManager.MODE_ALLOWED)   // AppOpsManager.checkPackage
            throw new SecurityException("Package " + pkg + " does not belong to " + Binder.getCallingUid());
        diagnostics.register(cb);
    }
    public void unregisterConnectivityDiagnosticsCallback(android.net.IConnectivityDiagnosticsCallback cb) {
        java.util.Objects.requireNonNull(cb, "callback must be non-null");
        diagnostics.unregister(cb);
    }
    void reportNetworkActive() {
        for (int i = activity.beginBroadcast() - 1; i >= 0; i--)
            try { activity.getBroadcastItem(i).onNetworkActive(); } catch (RemoteException | RuntimeException e) { D.log("broker: net: activity listener: " + e); }
        activity.finishBroadcast();
    }
    public android.net.ProxyInfo getGlobalProxy() { return null; }
    public android.net.ProxyInfo getProxyForNetwork(Network n) { return null; }
    public void reportNetworkConnectivity(Network n, boolean has) { Broker.who("connectivity.reportNetworkConnectivity"); }
    public int getMultipathPreference(Network n) { return 0; }
    public int getRestrictBackgroundStatusByCaller() { return ConnectivityManager.RESTRICT_BACKGROUND_STATUS_DISABLED; }
    public long getEnabledConnectivityManagerFeatures() { return 0; }   // neither optional callback feature

    /** As ConnectivityService: new NetworkRequest(nc, legacyType, nextNetworkRequestId(), Type.values()[type]) (hidden). */
    NetworkRequest request(NetworkCapabilities nc, int legacy, int type) {
        try {
            Class<?> t = Class.forName("android.net.NetworkRequest$Type");
            Object ty = t.getEnumConstants()[type];
            return (NetworkRequest) NetworkRequest.class.getConstructor(NetworkCapabilities.class, int.class, int.class, t)
                    .newInstance(new NetworkCapabilities(nc), legacy, ids.getAndIncrement(), ty);
        } catch (ReflectiveOperationException e) { throw new IllegalStateException(e); }
    }
    NetworkRequest register(NetworkCapabilities nc, int legacy, int type, Messenger m, int timeoutMs, String pkg, int flags) {
        enforceAccess();
        use(Binder.getCallingUid());
        Req q = new Req();
        q.pkg = pkg; q.location = (flags & ConnectivityManager.NetworkCallback.FLAG_INCLUDE_LOCATION_INFO) != 0;
        q.r = request(nc != null ? nc : new NetworkCapabilities(), legacy, type);
        q.m = m; q.type = type; q.uid = Binder.getCallingUid(); q.pid = Binder.getCallingPid();
        synchronized (this) { reqs.add(q); }
        // the first callbacks after the client has stored the request (its handler waits for sCallbacks)
        Scheduling.TIMER.execute(() -> { synchronized (Connectivity.this) { if (reqs.contains(q)) match(q, cur); } });
        if (timeoutMs > 0) q.timeout = Scheduling.TIMER.schedule(() -> {
            synchronized (Connectivity.this) { if (q.on.isEmpty() && reqs.remove(q)) send(q, ConnectivityManager.CALLBACK_UNAVAIL, null, null, false); }
        }, timeoutMs, TimeUnit.MILLISECONDS);
        Broker.who("connectivity.request type " + type);
        return q.r;
    }
    public NetworkRequest requestNetwork(int uid, NetworkCapabilities nc, int reqType, Messenger m, int timeout, android.os.IBinder b,
            int legacy, int flags, String pkg, String tag, int declared) {
        return register(nc, legacy, reqType, m, timeout, pkg, flags);
    }
    public NetworkRequest listenForNetwork(NetworkCapabilities nc, Messenger m, android.os.IBinder b, int flags, String pkg, String tag, int declared) {
        return register(nc, -1, LISTEN, m, 0, pkg, flags);   // ConnectivityManager.TYPE_NONE (hidden)
    }
    /** ConnectivityService.startOrGetTestNetworkService: MANAGE_TEST_NETWORKS first, then the service (its interfaces
     *  only in the CTS setup, TestNetworks). */
    public IBinder startOrGetTestNetworkService() {
        TestNetworks.enforce();
        synchronized (this) { if (testNetworks == null) testNetworks = new TestNetworks(); return testNetworks; }
    }
    TestNetworks testNetworks;

    /** ConnectivityService.setRequireVpnForUids (NETWORK_STACK or NETWORK_SETTINGS): netd's firewall rejects the uids' traffic
     *  outside a VPN. Without netd there is none: an empty list changes nothing, ranges cannot be blocked. */
    public void setRequireVpnForUids(boolean requireVpn, android.net.UidRange[] ranges) {
        if (Am.checkComponentPermission(android.Manifest.permission.NETWORK_STACK, -1, Binder.getCallingUid(), 0, -1, true) != android.content.pm.PackageManager.PERMISSION_GRANTED)
            RuntimePermissions.enforce(android.Manifest.permission.NETWORK_SETTINGS, "setRequireVpnForUids");
        if (ranges.length > 0) throw new UnsupportedOperationException("setRequireVpnForUids: rejecting traffic of uids outside a VPN needs netd's firewall (BPF), which is not there");
    }

    /** ConnectivityService.getSupportedKeepalives (NETWORK_SETTINGS or QUERY_ALL_PACKAGES): the keepalive slots of the network
     *  hardware per transport (config_networkSupportedKeepaliveCount). No interface here offloads keepalives: none. */
    public int[] getSupportedKeepalives() {
        if (Am.checkComponentPermission(android.Manifest.permission.QUERY_ALL_PACKAGES, -1, Binder.getCallingUid(), 0, -1, true) != android.content.pm.PackageManager.PERMISSION_GRANTED)
            RuntimePermissions.enforce(android.Manifest.permission.NETWORK_SETTINGS, "getSupportedKeepalives");
        return new int[NetworkCapabilities.MAX_TRANSPORT + 1];
    }

    /** ConnectivityService.registerNetworkAgent for a test network (TRANSPORT_TEST needs MANAGE_TEST_NETWORKS; any other
     *  transport NETWORK_FACTORY, which no app gets here): a netId now, the network with the agent's CONNECTED. */
    public android.net.connectivity.android.net.NetworkAndAgentRegistryParcelable registerNetworkAgent(android.net.INetworkAgent na, NetworkInfo ni, LinkProperties lp,
            NetworkCapabilities nc, android.net.NetworkScore score, android.net.connectivity.android.net.LocalNetworkConfig local, android.net.NetworkAgentConfig cfg, int provider) {
        if (!nc.hasTransport(NetworkCapabilities.TRANSPORT_TEST) || nc.getTransportTypes().length != 1)
            throw new SecurityException("uid " + Binder.getCallingUid() + " does not have android.permission.NETWORK_FACTORY (only test networks here)");
        TestNetworks.enforce();
        int uid = Binder.getCallingUid();
        use(uid);
        Agent a = new Agent(na, uid);
        try { na.asBinder().linkToDeath(a, 0); } catch (RemoteException e) { throw new IllegalStateException("agent died"); }
        synchronized (this) {
            a.network = new Network(nextNetId++);
            a.lp = new LinkProperties(lp);
            a.caps = a.mix(nc);
            agents.add(a);
        }
        D.log("broker: net: agent " + a.network + " of uid " + uid + " on " + lp.getInterfaceName());
        android.net.connectivity.android.net.NetworkAndAgentRegistryParcelable r = new android.net.connectivity.android.net.NetworkAndAgentRegistryParcelable();
        r.network = a.network; r.registry = a;
        try { na.onRegistered(); } catch (RemoteException e) { }
        if (ni != null && ni.getDetailedState() == NetworkInfo.DetailedState.CONNECTED) a.sendNetworkInfo(ni);
        return r;
    }
    /** The rematch after an agent's change (the host's networks as they were). */
    void rematch() { synchronized (this) { update(hostStates); } }

    /** One agent (NetworkAgentInfo): the registry it reports to. Its callbacks are oneway. */
    final class Agent extends android.net.INetworkAgentRegistry.Stub implements IBinder.DeathRecipient {
        final android.net.INetworkAgent na; final int uid;
        Network network; NetworkCapabilities caps; LinkProperties lp; boolean connected, gone;
        Agent(android.net.INetworkAgent na, int uid) { this.na = na; this.uid = uid; }
        /** ConnectivityService.mixInCapabilities: a network without INTERNET needs no validation (NetworkMonitor), so it is
         *  validated at once; it is not suspended and in the foreground. */
        NetworkCapabilities mix(NetworkCapabilities nc) {
            NetworkCapabilities c = new NetworkCapabilities(nc);
            if (!c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) c.addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
            c.addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED);
            c.addCapability(NetworkCapabilities.NET_CAPABILITY_FOREGROUND);
            return c;
        }
        public void sendNetworkCapabilities(NetworkCapabilities nc) {
            synchronized (Connectivity.this) { if (gone) return; caps = mix(nc); }
            if (connected) rematch();
        }
        public void sendLinkProperties(LinkProperties l) {
            synchronized (Connectivity.this) { if (gone) return; lp = new LinkProperties(l); }
            if (connected) rematch();
        }
        public void sendNetworkInfo(NetworkInfo i) {
            NetworkInfo.DetailedState st = i.getDetailedState();
            if (st == NetworkInfo.DetailedState.CONNECTED && !connected && !gone) {
                connected = true;
                rematch();
                try { na.onNetworkCreated(); } catch (RemoteException e) { }
            } else if (st == NetworkInfo.DetailedState.DISCONNECTED) disconnect();
        }
        /** ConnectivityService.disconnectAndDestroyNetwork: gone for its requests, then the agent is told. */
        void disconnect() {
            synchronized (Connectivity.this) { if (gone) return; gone = true; agents.remove(this); }
            na.asBinder().unlinkToDeath(this, 0);
            if (connected) rematch();
            D.log("broker: net: agent " + network + " gone");
            try { na.onDisconnected(); na.onNetworkDestroyed(); } catch (RemoteException e) { }
        }
        public void binderDied() { disconnect(); }
        public void sendLocalNetworkConfig(android.net.LocalNetworkConfig c) { }   // javac: the interface as compiled
        public void sendLocalNetworkConfig(android.net.connectivity.android.net.LocalNetworkConfig c) { }   // at run time (jarjar)
        public void sendScore(android.net.NetworkScore s) { }
        public void sendExplicitlySelected(boolean e, boolean p) { }
        public void sendSocketKeepaliveEvent(int slot, int reason) { }
        public void sendUnderlyingNetworks(List<Network> n) { }
        public void sendEpsQosSessionAvailable(int id, android.net.QosSession s, android.telephony.data.EpsBearerQosSessionAttributes a) { }
        public void sendNrQosSessionAvailable(int id, android.net.QosSession s, android.telephony.data.NrQosSessionAttributes a) { }
        public void sendQosSessionLost(int id, android.net.QosSession s) { }
        public void sendQosCallbackError(int id, int type) { }
        public void sendTeardownDelayMs(int ms) { }
        public void sendLingerDuration(int ms) { }
        public void sendAddDscpPolicy(android.net.DscpPolicy p) { }
        public void sendRemoveDscpPolicy(int id) { }
        public void sendRemoveAllDscpPolicies() { }
        public void sendUnregisterAfterReplacement(int ms) { disconnect(); }
    }

    public synchronized void releaseNetworkRequest(NetworkRequest r) {
        reqs.removeIf(q -> { boolean m = q.r.equals(r) && q.uid == Binder.getCallingUid(); if (m && q.timeout != null) q.timeout.cancel(false); return m; });
    }
}
