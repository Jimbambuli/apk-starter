package probe;

import android.net.wifi.ScanResult;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiSsid;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The Wi-Fi hardware below probe.Wifi: NetworkManager's first Wi-Fi device (system bus; in a Flatpak
 * --system-talk-name=org.freedesktop.NetworkManager), with the conversions of ATL 0.9.5 (NetworkManagerWifi).
 * NetworkManager gives what wpa_supplicant reports, a little reduced: the signal only as quality in percent, the security
 * as flags without the order of the elements, no information elements.
 */
final class WifiHost {
    interface Events { void scanDone(boolean success); void changed(); }
    static final String NM = HostNetwork.NM, NMP = HostNetwork.NMP, DEV = NM + ".Device", WIFI = DEV + ".Wireless", AP = NM + ".AccessPoint";
    // NetworkManager's nm-dbus-interface.h
    static final int NM_802_11_AP_FLAGS_PRIVACY = 0x1, NM_802_11_AP_FLAGS_WPS = 0x2, NM_802_11_AP_SEC_PAIR_TKIP = 0x4, NM_802_11_AP_SEC_PAIR_CCMP = 0x8,
            NM_802_11_AP_SEC_KEY_MGMT_PSK = 0x100, NM_802_11_AP_SEC_KEY_MGMT_802_1X = 0x200, NM_802_11_AP_SEC_KEY_MGMT_SAE = 0x400,
            NM_802_11_AP_SEC_KEY_MGMT_OWE = 0x800, NM_802_11_AP_SEC_KEY_MGMT_OWE_TM = 0x1000, NM_802_11_AP_SEC_KEY_MGMT_EAP_SUITE_B_192 = 0x2000,
            NM_802_11_MODE_ADHOC = 1, NM_802_11_MODE_INFRA = 2, CAP_FREQ_VALID = 0x100, CAP_2GHZ = 0x200, CAP_5GHZ = 0x400, CAP_6GHZ = 0x800,
            NM_DEVICE_STATE_DISCONNECTED = 30, NM_DEVICE_STATE_PREPARE = 40, NM_DEVICE_STATE_NEED_AUTH = 60, NM_DEVICE_STATE_IP_CONFIG = 70,
            NM_DEVICE_STATE_ACTIVATED = 100;

    volatile Dbus bus;        // while apps use Wi-Fi (probe.Wifi)
    volatile String device, iface;   // null: none; its interface
    Events events;

    void start(Events e) {
        events = e;
        try { bus = Dbus.system(); } catch (Dbus.Error x) { D.log("broker: wifi: " + x.getMessage()); return; }
        bus.subscribe(NM, NMP, NM, "DeviceAdded", (p, i, m, a) -> find());
        bus.subscribe(NM, NMP, NM, "DeviceRemoved", (p, i, m, a) -> { if (a[0].equals(device)) find(); });
        bus.subscribe(NM, null, Dbus.PROPS, "PropertiesChanged", (p, i, m, a) -> {
            Map<?, ?> ch = (Map<?, ?>) a[1];
            if (p.equals(NMP) && ch.containsKey("WirelessEnabled")) events.changed();
            if (!p.equals(device)) return;
            if (a[0].equals(WIFI) && ch.containsKey("LastScan")) events.scanDone(true);
            if (a[0].equals(DEV) && ch.containsKey("State") || a[0].equals(WIFI) && ch.containsKey("ActiveAccessPoint")) events.changed();
        });
        bus.watch(NM, false, present -> find());
        find();
    }
    void stop() {
        Dbus b = bus;
        bus = null; device = null;
        if (b != null) b.close();
    }
    void find() {
        String found = null;
        Dbus bus = this.bus;
        if (bus == null) return;
        try {
            // the primary client mode (ActiveModeWarden): the connected Wi-Fi device, else the first
            for (Object d : (List<?>) bus.call(NM, NMP, NM, "GetDevices", "")[0])
                if (num(bus.get(NM, (String) d, DEV, "DeviceType")) == 2   // NM_DEVICE_TYPE_WIFI
                        && (found == null || num(bus.get(NM, (String) d, DEV, "State")) == NM_DEVICE_STATE_ACTIVATED && num(bus.get(NM, found, DEV, "State")) != NM_DEVICE_STATE_ACTIVATED))
                    found = (String) d;
        } catch (Dbus.Error e) { }
        boolean changed = !java.util.Objects.equals(found, device);
        String i = null;
        try { if (found != null) i = (String) bus.get(NM, found, DEV, "Interface"); } catch (Dbus.Error e) { }
        iface = i;
        device = found;
        if (changed) { D.log("broker: wifi: device " + found); events.changed(); }
    }

    static int num(Object o) { return o instanceof Number ? ((Number) o).intValue() : 0; }
    static int num(Map<String, Object> m, String k) { return num(m.get(k)); }
    Map<String, Object> all(String path, String itf) {
        Dbus bus = this.bus;
        try { return path == null || bus == null ? new HashMap<>() : bus.getAll(NM, path, itf); } catch (Dbus.Error e) { return new HashMap<>(); }
    }

    /** ActiveModeWarden's state: the radio switch of NetworkManager and a device it can use. */
    boolean enabled() {
        return device != null && Boolean.TRUE.equals(all(NMP, NM).get("WirelessEnabled")) && num(all(device, DEV), "State") >= NM_DEVICE_STATE_DISCONNECTED;
    }
    boolean band(int cap) {
        int caps = num(all(device, WIFI), "WirelessCapabilities");
        return (caps & CAP_FREQ_VALID) != 0 && (caps & cap) != 0;
    }
    /** The radio switch; also for the shell while no app uses Wi-Fi (its own connection then). */
    void setEnabled(boolean on) {
        Dbus b = bus, own = null;
        try {
            if (b == null) b = own = Dbus.system();
            b.set(NM, NMP, NM, "WirelessEnabled", "b", on);
        } catch (Dbus.Error e) { D.log("broker: wifi: WirelessEnabled: " + e.getMessage()); }
        finally { if (own != null) own.close(); }
    }

    /** The saved Wi-Fi networks (WifiConfigManager's): NetworkManager's saved Wi-Fi connections. networkId: the number of
     *  the connection's object (Settings/N), as WifiInfo.getNetworkId of a connected one; no secrets (GetSettings has none). */
    List<android.net.wifi.WifiConfiguration> saved() {
        List<android.net.wifi.WifiConfiguration> l = new ArrayList<>();
        Dbus bus = this.bus;
        if (bus == null) return l;
        String current = current();
        try {
            for (Object p : (List<?>) bus.call(NM, NMP + "/Settings", NM + ".Settings", "ListConnections", "")[0]) {
                Map<?, ?> s = (Map<?, ?>) bus.call(NM, (String) p, NM + ".Settings.Connection", "GetSettings", "")[0];
                Map<?, ?> c = (Map<?, ?>) s.get("connection"), w = (Map<?, ?>) s.get("802-11-wireless"), sec = (Map<?, ?>) s.get("802-11-wireless-security");
                if (c == null || !"802-11-wireless".equals(c.get("type")) || w == null || !(w.get("ssid") instanceof byte[])) continue;
                android.net.wifi.WifiConfiguration f = new android.net.wifi.WifiConfiguration();
                f.networkId = networkId((String) p);
                f.SSID = WifiSsid.fromBytes((byte[]) w.get("ssid")).toString();   // quoted if UTF-8, else hex
                f.setSecurityParams(securityType(sec == null ? null : (String) sec.get("key-mgmt")));
                f.status = p.equals(current) ? android.net.wifi.WifiConfiguration.Status.CURRENT : android.net.wifi.WifiConfiguration.Status.ENABLED;
                l.add(f);
            }
        } catch (Dbus.Error | RuntimeException e) { D.log("broker: wifi: saved networks: " + e); }
        return l;
    }
    static int networkId(String settingsPath) {
        try { return Integer.parseInt(settingsPath.substring(settingsPath.lastIndexOf('/') + 1)); } catch (RuntimeException e) { return -1; }
    }
    /** NetworkManager's key-mgmt -> WifiConfiguration.SECURITY_TYPE_* */
    static int securityType(String km) {
        if (km == null) return android.net.wifi.WifiConfiguration.SECURITY_TYPE_OPEN;
        switch (km) {
            case "none": return android.net.wifi.WifiConfiguration.SECURITY_TYPE_WEP;   // static WEP keys
            case "owe": return android.net.wifi.WifiConfiguration.SECURITY_TYPE_OWE;
            case "sae": return android.net.wifi.WifiConfiguration.SECURITY_TYPE_SAE;
            case "wpa-eap": case "ieee8021x": return android.net.wifi.WifiConfiguration.SECURITY_TYPE_EAP;
            case "wpa-eap-suite-b-192": return android.net.wifi.WifiConfiguration.SECURITY_TYPE_EAP_WPA3_ENTERPRISE_192_BIT;
            default: return android.net.wifi.WifiConfiguration.SECURITY_TYPE_PSK;   // wpa-psk
        }
    }
    /** The saved connection the device has active, or null. */
    String current() {
        Dbus bus = this.bus;
        Object ac = all(device, DEV).get("ActiveConnection");
        if (bus == null || !(ac instanceof String) || ac.equals("/")) return null;
        try { return (String) bus.get(NM, (String) ac, NM + ".Connection.Active", "Connection"); } catch (Dbus.Error e) { return null; }
    }
    /** ClientModeImpl.connect: NetworkManager activates the saved connection on the device; null or the error. */
    String activate(int networkId) {
        Dbus bus = this.bus;
        if (bus == null || device == null) return "no Wi-Fi device";
        try {
            bus.call(NM, NMP, NM, "ActivateConnection", "ooo", NMP + "/Settings/" + networkId, device, "/");
            return null;
        } catch (Dbus.Error e) { return e.getMessage(); }
    }
    void requestScan() {
        Dbus.EXEC.execute(() -> {   // polkit may refuse; the result comes as LastScan
            try { bus.call(NM, device, WIFI, "RequestScan", "a{sv}", new HashMap<>()); }
            catch (Dbus.Error e) { D.log("broker: wifi: RequestScan: " + e.getMessage()); events.scanDone(false); }
        });
    }

    List<ScanResult> scanResults() {
        List<ScanResult> l = new ArrayList<>();
        Object aps = all(device, WIFI).get("AccessPoints");
        if (aps != null) for (Object p : (List<?>) aps) {
            Map<String, Object> ap = all((String) p, AP);
            if (!ap.containsKey("HwAddress") || num(ap, "LastSeen") < 0) continue;   // -1: never in a scan
            ScanResult r = new ScanResult();
            r.setWifiSsid(WifiSsid.fromBytes((byte[]) ap.get("Ssid")));
            r.BSSID = ((String) ap.get("HwAddress")).toLowerCase(Locale.ROOT);
            r.capabilities = capabilities(ap);
            r.level = rssiFromStrength(num(ap, "Strength"));
            r.frequency = num(ap, "Frequency");
            r.timestamp = num(ap, "LastSeen") * 1000000L;   // CLOCK_BOOTTIME s -> us since boot
            r.channelWidth = channelWidth(num(ap, "Bandwidth"));
            r.informationElements = new ScanResult.InformationElement[0];   // NetworkManager does not pass them on
            l.add(r);
        }
        return l;
    }

    /** The connection as ClientModeImpl's WifiInfo, before the redactions for a caller. */
    WifiInfo connectionInfo() { return connectionInfo(iface); }
    /** That of the Wi-Fi device of an interface (each Wi-Fi network has its own, as a second client mode on a device). */
    WifiInfo connectionInfo(String ifc) {
        String device = this.device;
        if (ifc != null && !ifc.equals(iface) && bus != null)
            try { device = (String) bus.call(NM, NMP, NM, "GetDeviceByIpIface", "s", ifc)[0]; } catch (Dbus.Error e) { }
        WifiInfo info = new WifiInfo();
        Map<String, Object> dev = all(device, DEV), w = all(device, WIFI);
        if (w.get("HwAddress") != null) info.setMacAddress(((String) w.get("HwAddress")).toLowerCase(Locale.ROOT));
        int state = num(dev, "State");
        info.setSupplicantState(supplicantState(state));
        String path = (String) w.get("ActiveAccessPoint");
        Map<String, Object> ap = state >= NM_DEVICE_STATE_PREPARE && state <= NM_DEVICE_STATE_ACTIVATED && path != null && !path.equals("/") ? all(path, AP) : new HashMap<>();
        if (!ap.containsKey("HwAddress")) return info;
        info.setSSID(WifiSsid.fromBytes((byte[]) ap.get("Ssid")));
        info.setBSSID(((String) ap.get("HwAddress")).toLowerCase(Locale.ROOT));
        info.setRssi(rssiFromStrength(num(ap, "Strength")));
        info.setFrequency(num(ap, "Frequency"));
        int bitrate = num(w, "Bitrate") / 1000;   // the transmit rate in kbit/s; the receive rate is not reported
        info.setLinkSpeed(bitrate);
        info.setTxLinkSpeedMbps(bitrate);
        info.setCurrentSecurityType(securityType(ap));
        if (state >= NM_DEVICE_STATE_IP_CONFIG) {
            String c = null;   // the saved network of the connection (saved())
            Object ac = dev.get("ActiveConnection");
            if (ac instanceof String && !ac.equals("/") && bus != null)
                try { c = (String) bus.get(NM, (String) ac, NM + ".Connection.Active", "Connection"); } catch (Dbus.Error e) { }
            info.setNetworkId(c == null ? -1 : networkId(c));
            HostNetwork.State s = ifc == null ? null : Connectivity.service().state(ifc);
            if (s != null && "wifi".equals(s.transport)) {
                info.setMeteredHint(s.metered);
                for (String[] a : s.addrs) if (a[0].indexOf(':') < 0)
                    try { info.setInetAddress(java.net.InetAddress.getByName(a[0])); break; } catch (java.net.UnknownHostException e) { }
            }
        }
        return info;
    }

    /* NetworkManager's device state -> wpa_supplicant's state as ClientModeImpl reports it */
    private static android.net.wifi.SupplicantState supplicantState(int state) {
        if (state >= NM_DEVICE_STATE_IP_CONFIG && state <= NM_DEVICE_STATE_ACTIVATED)
            return android.net.wifi.SupplicantState.COMPLETED;
        if (state == NM_DEVICE_STATE_NEED_AUTH)
            return android.net.wifi.SupplicantState.FOUR_WAY_HANDSHAKE;
        if (state >= NM_DEVICE_STATE_PREPARE && state < NM_DEVICE_STATE_NEED_AUTH)
            return android.net.wifi.SupplicantState.ASSOCIATING;
        if (state == NM_DEVICE_STATE_DISCONNECTED)
            return android.net.wifi.SupplicantState.DISCONNECTED;
        return android.net.wifi.SupplicantState.INTERFACE_DISABLED;
    }

    /* the inverse of nm_wifi_utils_level_to_quality() (NetworkManager src/core/nm-core-utils.c): quality =
     * 100 - (-40 - dBm) * 100 / 60 for -100..-40 dBm */
    static int rssiFromStrength(int strength) {
        return -40 - (100 - strength) * 60 / 100;
    }

    /* ScanResult.CHANNEL_WIDTH_* for NetworkManager's Bandwidth in MHz (0: not reported) */
    private static int channelWidth(int mhz) {
        switch (mhz) {
            case 40:
                return ScanResult.CHANNEL_WIDTH_40MHZ;
            case 80:
                return ScanResult.CHANNEL_WIDTH_80MHZ;
            case 160:
                return ScanResult.CHANNEL_WIDTH_160MHZ;
            case 320:
                return ScanResult.CHANNEL_WIDTH_320MHZ;
            default:
                return ScanResult.CHANNEL_WIDTH_20MHZ;
        }
    }

    /* AOSP InformationElementUtil.Capabilities.generateCapabilitiesString() from NetworkManager's flags. The order
     * of the elements is lost: RSN before WPA (the order in a beacon), key managements and ciphers by suite number
     * (802.1X 1, PSK 2, SAE 8, Suite B 12, OWE 18; TKIP 2, CCMP 4) */
    static String capabilities(Map<String, Object> ap) {
        StringBuilder capabilities = new StringBuilder();
        int rsn = num(ap, "RsnFlags");
        int wpa = num(ap, "WpaFlags");
        List<String> protocols = new ArrayList<>();
        List<List<String>> akms = new ArrayList<>();
        List<List<String>> ciphers = new ArrayList<>();
        int rsnAkm = rsn & (NM_802_11_AP_SEC_KEY_MGMT_802_1X | NM_802_11_AP_SEC_KEY_MGMT_PSK | NM_802_11_AP_SEC_KEY_MGMT_SAE
                            | NM_802_11_AP_SEC_KEY_MGMT_EAP_SUITE_B_192 | NM_802_11_AP_SEC_KEY_MGMT_OWE);
        if (rsnAkm != 0 || (rsn & (NM_802_11_AP_SEC_PAIR_TKIP | NM_802_11_AP_SEC_PAIR_CCMP)) != 0) {
            protocols.add("RSN");
            akms.add(keyManagements(rsn));
            ciphers.add(pairwiseCiphers(rsn));
        }
        if ((rsn & NM_802_11_AP_SEC_KEY_MGMT_OWE_TM) != 0) { // the OWE transition element
            protocols.add("RSN");
            akms.add(java.util.Collections.singletonList("OWE_TRANSITION"));
            ciphers.add(java.util.Collections.singletonList("CCMP-128"));
        }
        if (wpa != 0) {
            protocols.add("WPA");
            akms.add(keyManagements(wpa));
            ciphers.add(pairwiseCiphers(wpa));
        }
        if (protocols.isEmpty() && (num(ap, "Flags") & NM_802_11_AP_FLAGS_PRIVACY) != 0)
            capabilities.append("[WEP]");
        for (int i = 0; i < protocols.size(); i++) {
            String capability = perProtocol(protocols.get(i), akms.get(i), ciphers.get(i));
            if (!capability.contains("EAP_SUITE_B_192") && (capability.contains("RSN-EAP") || capability.contains("RSN-FT/EAP")
                                                            || capability.contains("RSN-PSK") || capability.contains("RSN-FT/PSK"))) {
                StringBuilder wpa2 = new StringBuilder("[WPA2");
                for (int j = 0; j < akms.get(i).size(); j++) {
                    wpa2.append(j == 0 ? "-" : "+").append(akms.get(i).get(j));
                    if (capability.contains("SAE")) // WPA3/WPA2 transition mode
                        break;
                }
                for (int j = 0; j < ciphers.get(i).size(); j++)
                    wpa2.append(j == 0 ? "-" : "+").append(ciphers.get(i).get(j));
                capabilities.append(wpa2).append("]");
            }
            capabilities.append(capability);
        }
        int mode = num(ap, "Mode");
        if (mode == NM_802_11_MODE_INFRA)
            capabilities.append("[ESS]");
        if (mode == NM_802_11_MODE_ADHOC)
            capabilities.append("[IBSS]");
        if ((num(ap, "Flags") & NM_802_11_AP_FLAGS_WPS) != 0)
            capabilities.append("[WPS]");
        return capabilities.toString();
    }

    private static String perProtocol(String protocol, List<String> akms, List<String> ciphers) {
        StringBuilder capability = new StringBuilder("[").append(protocol);
        for (int j = 0; j < akms.size(); j++)
            capability.append(j == 0 ? "-" : "+").append(akms.get(j));
        for (int j = 0; j < ciphers.size(); j++)
            capability.append(j == 0 ? "-" : "+").append(ciphers.get(j));
        return capability.append("]").toString();
    }

    /* InformationElementUtil.Capabilities.keyManagementToString() */
    private static List<String> keyManagements(int flags) {
        List<String> list = new ArrayList<>();
        if ((flags & NM_802_11_AP_SEC_KEY_MGMT_802_1X) != 0)
            list.add("EAP/SHA1");
        if ((flags & NM_802_11_AP_SEC_KEY_MGMT_PSK) != 0)
            list.add("PSK");
        if ((flags & NM_802_11_AP_SEC_KEY_MGMT_SAE) != 0)
            list.add("SAE");
        if ((flags & NM_802_11_AP_SEC_KEY_MGMT_EAP_SUITE_B_192) != 0)
            list.add("EAP_SUITE_B_192");
        if ((flags & NM_802_11_AP_SEC_KEY_MGMT_OWE) != 0)
            list.add("OWE");
        return list;
    }

    /* InformationElementUtil.Capabilities.cipherToString() */
    private static List<String> pairwiseCiphers(int flags) {
        List<String> list = new ArrayList<>();
        if ((flags & NM_802_11_AP_SEC_PAIR_TKIP) != 0)
            list.add("TKIP");
        if ((flags & NM_802_11_AP_SEC_PAIR_CCMP) != 0)
            list.add("CCMP-128");
        return list;
    }

    /* WifiInfo.SECURITY_TYPE_* of the connected access point (ClientModeImpl takes it from the network it
     * connected with; NetworkManager gives the access point's flags) */
    private static int securityType(Map<String, Object> ap) {
        int sec = num(ap, "RsnFlags") | num(ap, "WpaFlags");
        if ((sec & NM_802_11_AP_SEC_KEY_MGMT_EAP_SUITE_B_192) != 0)
            return WifiInfo.SECURITY_TYPE_EAP_WPA3_ENTERPRISE_192_BIT;
        if ((sec & NM_802_11_AP_SEC_KEY_MGMT_SAE) != 0)
            return WifiInfo.SECURITY_TYPE_SAE;
        if ((sec & NM_802_11_AP_SEC_KEY_MGMT_802_1X) != 0)
            return WifiInfo.SECURITY_TYPE_EAP;
        if ((sec & NM_802_11_AP_SEC_KEY_MGMT_PSK) != 0)
            return WifiInfo.SECURITY_TYPE_PSK;
        if ((sec & (NM_802_11_AP_SEC_KEY_MGMT_OWE | NM_802_11_AP_SEC_KEY_MGMT_OWE_TM)) != 0)
            return WifiInfo.SECURITY_TYPE_OWE;
        if ((num(ap, "Flags") & NM_802_11_AP_FLAGS_PRIVACY) != 0)
            return WifiInfo.SECURITY_TYPE_WEP;
        return WifiInfo.SECURITY_TYPE_OPEN;
    }

}
