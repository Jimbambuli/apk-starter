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
 * ConnectivityService ("connectivity") with the host's network as its only network (HostNetwork: NetworkManager or
 * the kernel's). Like ConnectivityService: a network gets a new netId (from 100) each time it comes up or the primary
 * connection changes; capabilities follow NetworkManager (transport, VALIDATED from its connectivity check, NOT_METERED,
 * CAPTIVE_PORTAL); NetworkRequests are matched with canBeSatisfiedBy, default-network callbacks follow the default
 * network; callbacks are Messages to the request's Messenger as in callCallbackForRequest (bundle: NetworkRequest,
 * Network, NetworkCapabilities, LinkProperties); CONNECTIVITY_ACTION as LegacyTypeTracker. The host's network is followed
 * while someone uses it (an app's calls, requests or receivers, a job waiting for a network). Not modelled: several
 * networks at once, per-uid blocking, VPN ownership, PendingIntent requests, NetworkAgents.
 */
final class Connectivity extends android.net.IConnectivityManager.Stub implements Broker.Receives, Broker.Died {
    static final int NONE = 0, LISTEN = 1, TRACK_DEFAULT = 2, REQUEST = 3, TRACK_SYSTEM_DEFAULT = 5;   // NetworkRequest.Type
    static final class Req {
        NetworkRequest r; Messenger m; int type, uid, pid; String pkg; boolean location; Network on;   // location: FLAG_INCLUDE_LOCATION_INFO
        java.util.concurrent.ScheduledFuture<?> timeout;
    }
    final java.util.concurrent.atomic.AtomicInteger ids = new java.util.concurrent.atomic.AtomicInteger(1);
    final List<Req> reqs = new ArrayList<>();
    final HostNetwork host = new HostNetwork();
    int nextNetId = 100;
    /** The state as the callers see it. */
    static final class Snap {
        Network net; NetworkCapabilities caps; LinkProperties lp; HostNetwork.State host;
        boolean is(Network n) { return n != null && n.equals(net); }
        NetworkInfo info() {
            if (net == null) return null;
            boolean wifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI), cell = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR);
            int type = wifi ? ConnectivityManager.TYPE_WIFI : cell ? ConnectivityManager.TYPE_MOBILE : ConnectivityManager.TYPE_ETHERNET;
            NetworkInfo i = new NetworkInfo(type, 0, wifi ? "WIFI" : cell ? "MOBILE" : "ETHERNET", "");
            i.setIsAvailable(true);
            i.setRoaming(false);
            i.setDetailedState(NetworkInfo.DetailedState.CONNECTED, null, null);
            return i;
        }
        NetworkInfo info(int type) { NetworkInfo i = info(); return i != null && i.getType() == type ? i : null; }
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
                synchronized (this) { if (apply(host.state)) broadcast(cur.info(), null); }
            } finally { Binder.restoreCallingIdentity(id); }
            started = true;
            D.log("broker: net: first user " + who + ", network read in " + D.ms(t0) + " ms");
        }
    }
    void done(Object who) {
        synchronized (users) {
            if (!users.remove(who) || !users.isEmpty()) return;
            D.log("broker: net: no users");
            host.stop();
            started = false;
            synchronized (this) { cur = new Snap(); }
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
    Network wifiNetwork() { use(Binder.getCallingUid()); Snap s = cur; return s.host != null && "wifi".equals(s.host.transport) ? s.net : null; }

    @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
        try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
    }
    static void enforceAccess() {   // ConnectivityService.enforceAccessPermission
        if (Am.checkComponentPermission(android.Manifest.permission.ACCESS_NETWORK_STATE, Binder.getCallingPid(), Binder.getCallingUid(), 0, -1, true)
                != PackageManager.PERMISSION_GRANTED)
            throw new SecurityException(Binder.getCallingUid() + " does not have android.permission.ACCESS_NETWORK_STATE.");
    }

    /** New host state: network objects for it (state lock held). Returns whether the network itself changed. */
    boolean apply(HostNetwork.State s) {
        Snap n = new Snap();
        n.host = s; n.net = cur.net;
        boolean newNet = s.transport != null && (n.net == null || !s.same(cur.host));
        if (s.transport == null) n.net = null;
        else {
            if (newNet) n.net = new Network(nextNetId++);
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
            n.caps = b.build();
            LinkProperties l = new LinkProperties();
            l.setInterfaceName(s.iface);
            if (s.mtu > 0) l.setMtu(s.mtu);
            try {
                for (String[] a : s.addrs) l.addLinkAddress(new LinkAddress(InetAddress.getByName(a[0]), Integer.parseInt(a[1])));
                for (String d : s.dns) l.addDnsServer(InetAddress.getByName(d));
                if (s.gateway4 != null) l.addRoute(new RouteInfo(new IpPrefix("0.0.0.0/0"), InetAddress.getByName(s.gateway4), s.iface));
                if (s.gateway6 != null) l.addRoute(new RouteInfo(new IpPrefix("::/0"), InetAddress.getByName(s.gateway6), s.iface));
            } catch (java.net.UnknownHostException e) { D.log("broker: net address: " + e); }   // numeric only, no lookup
            if (!s.domains.isEmpty()) l.setDomains(String.join(" ", s.domains));
            n.lp = l;
        }
        cur = n;
        return newNet;
    }

    /** The capabilities for a caller (createWithLocationInfoSanitizedIfNecessaryWhenParceled): its view of the Wi-Fi info. */
    static NetworkCapabilities capsFor(NetworkCapabilities c, int uid, String pkg, boolean includeLocation) {
        NetworkCapabilities n = new NetworkCapabilities(c);
        android.net.wifi.WifiInfo i = uid >= android.os.Process.FIRST_APPLICATION_UID && c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ? Wifi.transportInfo(uid) : null;
        if (i != null) n.setTransportInfo(Wifi.redacted(i, uid, pkg, includeLocation));
        return n;
    }

    /** HostNetwork listener: callbacks to every request whose satisfier changed (ConnectivityService.rematchAllNetworks). */
    void update(HostNetwork.State s) {
        synchronized (this) {
            Snap old = cur;
            boolean newNet = apply(s);
            for (Req q : new ArrayList<>(reqs)) match(q, newNet);
            if (old.net != null && !old.net.equals(cur.net)) broadcast(cur.info(), old.info());
            else if (newNet) broadcast(cur.info(), null);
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
    boolean satisfies(Req q) {
        if (cur.net == null) return false;
        return q.type == TRACK_DEFAULT || q.type == TRACK_SYSTEM_DEFAULT || q.r.canBeSatisfiedBy(cur.caps);
    }
    /** Sends what changed for q: LOST (old network gone or no longer matching), AVAILABLE (new), CAP/IP_CHANGED (same). */
    void match(Req q, boolean newNet) {
        Network net = cur.net;
        boolean sat = satisfies(q);
        if (q.on != null && (!sat || newNet)) {
            // a default-network callback is told about the new default instead (no LOST while a successor exists)
            boolean def = q.type == TRACK_DEFAULT || q.type == TRACK_SYSTEM_DEFAULT;
            if (!(def && sat)) send(q, ConnectivityManager.CALLBACK_LOST, q.on, false, 0);
            q.on = null;
        }
        if (sat && q.on == null) {
            q.on = net;
            if (q.timeout != null) q.timeout.cancel(false);
            send(q, ConnectivityManager.CALLBACK_AVAILABLE, net, true, 0);
        } else if (sat) {
            send(q, ConnectivityManager.CALLBACK_CAP_CHANGED, net, false, 0);
            send(q, ConnectivityManager.CALLBACK_IP_CHANGED, net, false, 0);
        }
    }
    void send(Req q, int what, Network n, boolean all, int arg1) {
        NetworkCapabilities caps = cur.caps; LinkProperties lp = cur.lp;
        if (q.m == null) return;
        Bundle b = new Bundle();
        b.putParcelable(NetworkRequest.class.getSimpleName(), q.r);
        if (n != null) b.putParcelable(Network.class.getSimpleName(), n);
        if ((all || what == ConnectivityManager.CALLBACK_CAP_CHANGED) && caps != null) b.putParcelable(NetworkCapabilities.class.getSimpleName(), capsFor(caps, q.uid, q.pkg, q.location));
        if ((all || what == ConnectivityManager.CALLBACK_IP_CHANGED) && lp != null) b.putParcelable(LinkProperties.class.getSimpleName(), new LinkProperties(lp));
        Message msg = Message.obtain();
        msg.what = what; msg.arg1 = arg1; msg.setData(b);
        try { q.m.send(msg); }
        catch (RemoteException e) { D.log("broker: net callback to uid " + q.uid + ": " + e + ", request dropped"); reqs.remove(q); }
    }

    public Network getActiveNetwork() { return state().net; }
    public Network getActiveNetworkForUid(int uid, boolean ib) { return state().net; }
    public NetworkInfo getActiveNetworkInfo() { return state().info(); }
    public NetworkInfo getActiveNetworkInfoForUid(int uid, boolean ib) { return state().info(); }
    public NetworkInfo getNetworkInfo(int type) { return state().info(type); }
    public NetworkInfo getNetworkInfoForUid(Network n, int uid, boolean ib) { Snap s = state(); return s.is(n) ? s.info() : null; }
    public NetworkInfo[] getAllNetworkInfo() { Snap s = state(); return s.net == null ? new NetworkInfo[0] : new NetworkInfo[] {s.info()}; }
    public Network getNetworkForType(int type) { Snap s = state(); return s.info(type) != null ? s.net : null; }
    public Network[] getAllNetworks() { Snap s = state(); return s.net == null ? new Network[0] : new Network[] {s.net}; }
    public LinkProperties getActiveLinkProperties() { Snap s = state(); return s.lp == null ? null : new LinkProperties(s.lp); }
    public LinkProperties getLinkPropertiesForType(int type) { Snap s = state(); return s.info(type) == null ? null : new LinkProperties(s.lp); }
    public LinkProperties getLinkProperties(Network n) { Snap s = state(); return s.is(n) ? new LinkProperties(s.lp) : null; }
    public NetworkCapabilities getNetworkCapabilities(Network n, String pkg, String tag) { Snap s = state(); return s.is(n) ? capsFor(s.caps, Binder.getCallingUid(), pkg, false) : null; }
    public NetworkCapabilities[] getDefaultNetworkCapabilitiesForUser(int user, String pkg, String tag) {
        Snap s = state(); return s.caps == null ? new NetworkCapabilities[0] : new NetworkCapabilities[] {capsFor(s.caps, Binder.getCallingUid(), pkg, false)};
    }
    /** As ConnectivityService (NetworkPolicyManager.isNetworkMetered): no network counts as metered. */
    public boolean isActiveNetworkMetered() { Snap s = state(); return s.caps == null || !s.caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED); }
    public boolean isDefaultNetworkActive() { use(Binder.getCallingUid()); return cur.net != null; }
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
        Scheduling.TIMER.execute(() -> { synchronized (Connectivity.this) { if (reqs.contains(q)) match(q, false); } });
        if (timeoutMs > 0) q.timeout = Scheduling.TIMER.schedule(() -> {
            synchronized (Connectivity.this) { if (q.on == null && reqs.remove(q)) send(q, ConnectivityManager.CALLBACK_UNAVAIL, null, false, 0); }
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
    public synchronized void releaseNetworkRequest(NetworkRequest r) {
        reqs.removeIf(q -> { boolean m = q.r.equals(r) && q.uid == Binder.getCallingUid(); if (m && q.timeout != null) q.timeout.cancel(false); return m; });
    }
}
