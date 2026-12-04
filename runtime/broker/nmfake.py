#!/usr/bin/python3 -I
"""Fake NetworkManager for the broker's system smoke test (sys.sh): its own bus (dbus-daemon, printed as "bus ADDRESS"),
the NetworkManager objects ConnectivityService reads (manager, active connection, device, IP4Config, IP6Config) and
PropertiesChanged on the manager when the state named in the control file changes: ethernet | wifi-metered | both
(ethernet the primary connection, wifi-metered active beside it) | none. Its devices (GetDevices, GetDeviceByIpIface) with
type and state; wlan0 a Wi-Fi device (WifiService: its wireless properties, an access point "wegc-test").
usage: nmfake.py CONTROLFILE"""
import os, subprocess, sys
from gi.repository import Gio, GLib

ctl = sys.argv[1]
open(ctl, 'w').write('ethernet\n')
bus = subprocess.Popen(['dbus-daemon', '--session', '--nofork', '--print-address=1', '--address=unix:path=' + ctl + '.bus'],
                       stdout=subprocess.PIPE, text=True)
addr = bus.stdout.readline().strip()
conn = Gio.DBusConnection.new_for_address_sync(addr, Gio.DBusConnectionFlags.AUTHENTICATION_CLIENT
                                               | Gio.DBusConnectionFlags.MESSAGE_BUS_CONNECTION, None, None)
conn.call_sync('org.freedesktop.DBus', '/org/freedesktop/DBus', 'org.freedesktop.DBus', 'RequestName',
               GLib.Variant('(su)', ('org.freedesktop.NetworkManager', 0)), None, 0, -1, None)
print('bus', addr, flush=True)

NM = 'org.freedesktop.NetworkManager'
P = '/org/freedesktop/NetworkManager'
STATES = {
    'ethernet': dict(ac=P + '/ActiveConnection/1', type='802-3-ethernet', iface='eth0', addr='192.0.2.10', gw='192.0.2.1',
                     dns='192.0.2.53', metered=4, n=1),
    'wifi-metered': dict(ac=P + '/ActiveConnection/2', type='802-11-wireless', iface='wlan0', addr='198.51.100.20',
                         gw='198.51.100.1', dns='198.51.100.53', metered=1, n=2),
}
cur = ['ethernet']
ACTIVE = {'ethernet': ['ethernet'], 'wifi-metered': ['wifi-metered'], 'both': ['ethernet', 'wifi-metered']}

def st():
    a = ACTIVE.get(cur[0])
    return STATES[a[0]] if a else None

def mgr_props():
    s = st()
    return {'WirelessEnabled': GLib.Variant('b', True), 'State': GLib.Variant('u', 70 if s else 20), 'Connectivity': GLib.Variant('u', 4 if s else 1),
            'Metered': GLib.Variant('u', s['metered'] if s else 0), 'PrimaryConnection': GLib.Variant('o', s['ac'] if s else '/'),
            'PrimaryConnectionType': GLib.Variant('s', s['type'] if s else ''),
            'ActiveConnections': GLib.Variant('ao', [STATES[k]['ac'] for k in ACTIVE.get(cur[0], [])])}

def props(path, iface):
    if path == P:
        return mgr_props()
    for s in STATES.values():
        n = s['n']
        if path == s['ac']:
            return {'Type': GLib.Variant('s', s['type']), 'Devices': GLib.Variant('ao', [P + '/Devices/%d' % n]),
                    'Ip4Config': GLib.Variant('o', P + '/IP4Config/%d' % n), 'Ip6Config': GLib.Variant('o', P + '/IP6Config/%d' % n)}
        if path == P + '/Devices/%d' % n:
            on = any(STATES[k] is s for k in ACTIVE.get(cur[0], []))
            d = {'Interface': GLib.Variant('s', s['iface']), 'IpInterface': GLib.Variant('s', s['iface']), 'Mtu': GLib.Variant('u', 1500),
                 'Metered': GLib.Variant('u', s['metered']), 'State': GLib.Variant('u', 100 if on else 30),
                 'DeviceType': GLib.Variant('u', 2 if s['type'] == '802-11-wireless' else 1)}
            if s['type'] == '802-11-wireless':   # the wireless properties too (one dictionary for all interfaces of the object)
                d.update({'HwAddress': GLib.Variant('s', '02:00:00:00:00:%02d' % n), 'Bitrate': GLib.Variant('u', 433300),
                          'ActiveAccessPoint': GLib.Variant('o', AP if on else '/'), 'WirelessCapabilities': GLib.Variant('u', 1792),
                          'AccessPoints': GLib.Variant('ao', [AP]), 'LastScan': GLib.Variant('x', 1000)})
            return d
        if path == P + '/IP4Config/%d' % n:
            return {'AddressData': GLib.Variant('aa{sv}', [{'address': GLib.Variant('s', s['addr']), 'prefix': GLib.Variant('u', 24)}]),
                    'Gateway': GLib.Variant('s', s['gw']),
                    'NameserverData': GLib.Variant('aa{sv}', [{'address': GLib.Variant('s', s['dns'])}]),
                    'Domains': GLib.Variant('as', ['example.test']), 'Searches': GLib.Variant('as', [])}
        if path == P + '/IP6Config/%d' % n:
            return {'AddressData': GLib.Variant('aa{sv}', [{'address': GLib.Variant('s', '2001:db8::%d' % n), 'prefix': GLib.Variant('u', 64)}]),
                    'Gateway': GLib.Variant('s', 'fe80::1'),
                    'Nameservers': GLib.Variant('aay', [bytes([0x20, 0x01, 0x0d, 0xb8] + [0] * 11 + [0x53])]),
                    'Domains': GLib.Variant('as', []), 'Searches': GLib.Variant('as', [])}
    if path == AP:
        return {'Ssid': GLib.Variant('ay', b'wegc-test'), 'HwAddress': GLib.Variant('s', '02:00:00:00:01:01'), 'Strength': GLib.Variant('y', 80),
                'Frequency': GLib.Variant('u', 5180), 'Flags': GLib.Variant('u', 1), 'WpaFlags': GLib.Variant('u', 0),
                'RsnFlags': GLib.Variant('u', 0x188), 'LastSeen': GLib.Variant('i', 1000), 'Mode': GLib.Variant('u', 2), 'MaxBitrate': GLib.Variant('u', 866000)}
    return {}
AP = P + '/AccessPoint/1'

PROPS_XML = Gio.DBusNodeInfo.new_for_xml('''<node><interface name="org.freedesktop.DBus.Properties">
<method name="GetAll"><arg type="s" direction="in"/><arg type="a{sv}" direction="out"/></method>
<method name="Get"><arg type="s" direction="in"/><arg type="s" direction="in"/><arg type="v" direction="out"/></method>
<signal name="PropertiesChanged"><arg type="s"/><arg type="a{sv}"/><arg type="as"/></signal></interface></node>''').interfaces[0]

def call(c, sender, path, iface, method, params, inv):
    p = props(path, params.unpack()[0])
    if method == 'GetAll':
        inv.return_value(GLib.Variant('(a{sv})', (p,)))
    elif params.unpack()[1] in p:
        inv.return_value(GLib.Variant('(v)', (p[params.unpack()[1]],)))
    else:
        inv.return_dbus_error('org.freedesktop.DBus.Error.InvalidArgs', 'no such property')

paths = [P] + [x for s in STATES.values() for x in (s['ac'], P + '/Devices/%d' % s['n'], P + '/IP4Config/%d' % s['n'], P + '/IP6Config/%d' % s['n'])]
for path in paths + [AP]:
    conn.register_object(path, PROPS_XML, call, None, None)
NM_XML = Gio.DBusNodeInfo.new_for_xml('''<node><interface name="org.freedesktop.NetworkManager">
<method name="GetDevices"><arg type="ao" direction="out"/></method>
<method name="GetDeviceByIpIface"><arg type="s" direction="in"/><arg type="o" direction="out"/></method></interface></node>''').interfaces[0]
def nm_call(c, sender, path, iface, method, params, inv):
    if method == 'GetDevices':
        return inv.return_value(GLib.Variant('(ao)', ([P + '/Devices/%d' % s['n'] for s in STATES.values()],)))
    for s in STATES.values():
        if s['iface'] == params.unpack()[0]:
            return inv.return_value(GLib.Variant('(o)', (P + '/Devices/%d' % s['n'],)))
    inv.return_dbus_error('org.freedesktop.NetworkManager.UnknownDevice', 'no device')
conn.register_object(P, NM_XML, nm_call, None, None)

def poll():
    try:
        want = open(ctl).read().strip()
    except OSError:
        return True
    if want and want != cur[0]:
        cur[0] = want
        conn.emit_signal(None, P, 'org.freedesktop.DBus.Properties', 'PropertiesChanged',
                         GLib.Variant('(sa{sv}as)', (NM, mgr_props(), [])))
        print('state', want, flush=True)
    return True

GLib.timeout_add(200, poll)
loop = GLib.MainLoop()
GLib.unix_signal_add(GLib.PRIORITY_DEFAULT, 15, loop.quit)   # SIGTERM: stop the bus too
try:
    loop.run()
finally:
    bus.terminate()
