#!/usr/bin/python3 -I
"""Fake system services for the hardware smoke test (hw.sh), on their own bus (dbus-daemon, printed as "bus ADDRESS"):
iio-sensor-proxy (net.hadess.SensorProxy), GeoClue2 (one fix, counted steps on "fix"), NetworkManager with a Wi-Fi device.
Every method call is printed. Commands on stdin: "set PATH IFACE PROP GVARIANT" (PropertiesChanged), "fix LAT LON ACC"
(LocationUpdated to started clients), "scan" (LastScan now). usage: hwfake.py SOCKET"""
import subprocess, sys, time
from gi.repository import Gio, GLib

V = GLib.Variant.parse
def var(t): return V(None, t, None, None)

bus = subprocess.Popen(['dbus-daemon', '--session', '--nofork', '--print-address=1', '--address=unix:path=' + sys.argv[1]], stdout=subprocess.PIPE, text=True)
conn = Gio.DBusConnection.new_for_address_sync(bus.stdout.readline().strip(), Gio.DBusConnectionFlags.AUTHENTICATION_CLIENT
                                               | Gio.DBusConnectionFlags.MESSAGE_BUS_CONNECTION, None, None)
def out(*a): print(*a, flush=True)

SP, GC, NM, N = 'net.hadess.SensorProxy', 'org.freedesktop.GeoClue2', 'org.freedesktop.NetworkManager', '/org/freedesktop/NetworkManager'
CL, LOC, DEV, AP = '/org/freedesktop/GeoClue2/Client/1', '/org/freedesktop/GeoClue2/Location/', N + '/Devices/2', N + '/AccessPoint/'
W = NM + '.Device.Wireless'
def ap(ssid, bssid, freq, strength, flags, wpa, rsn, seen):
    return {'Ssid': GLib.Variant('ay', ssid.encode()), 'HwAddress': GLib.Variant('s', bssid),
            'Frequency': GLib.Variant('u', freq), 'Strength': GLib.Variant('y', strength), 'Flags': GLib.Variant('u', flags), 'WpaFlags': GLib.Variant('u', wpa),
            'RsnFlags': GLib.Variant('u', rsn), 'LastSeen': GLib.Variant('i', seen), 'Mode': GLib.Variant('u', 2), 'MaxBitrate': GLib.Variant('u', 540000),
            'Bandwidth': GLib.Variant('u', 80)}
now = int(time.clock_gettime(time.CLOCK_BOOTTIME))
OBJ = {
    ('/net/hadess/SensorProxy', SP): {'HasAccelerometer': var('true'), 'AccelerometerOrientation': var('"normal"'), 'HasAmbientLight': var('true'),
        'LightLevelUnit': var('"lux"'), 'LightLevel': var('120.0'), 'HasProximity': var('true'), 'ProximityNear': var('false')},
    ('/org/freedesktop/GeoClue2/Manager', GC + '.Manager'): {'InUse': var('false'), 'AvailableAccuracyLevel': var('uint32 8')},
    (CL, GC + '.Client'): {'Location': var('objectpath "/"'), 'DistanceThreshold': var('uint32 0'), 'TimeThreshold': var('uint32 0'), 'DesktopId': var('""'),
        'RequestedAccuracyLevel': var('uint32 0'), 'Active': var('false')},
    (N, NM): {'State': var('uint32 70'), 'Connectivity': var('uint32 4'), 'Metered': var('uint32 4'), 'WirelessEnabled': var('true'), 'WirelessHardwareEnabled': var('true'),
        'PrimaryConnection': GLib.Variant('o', N + '/ActiveConnection/2'), 'PrimaryConnectionType': var('"802-11-wireless"'),
        'Devices': GLib.Variant('ao', [DEV]), 'AllDevices': GLib.Variant('ao', [DEV])},
    (N + '/ActiveConnection/2', NM + '.Connection.Active'): {'Type': var('"802-11-wireless"'), 'Devices': GLib.Variant('ao', [DEV]), 'Id': var('"Weg-C-Netz"'),
        'Ip4Config': GLib.Variant('o', N + '/IP4Config/2'), 'Ip6Config': GLib.Variant('o', '/')},
    (N + '/IP4Config/2', NM + '.IP4Config'): {'AddressData': var('[{"address": <"198.51.100.20">, "prefix": <uint32 24>}]'), 'Gateway': var('"198.51.100.1"'),
        'NameserverData': var('[{"address": <"198.51.100.53">}]'), 'Domains': GLib.Variant('as', []), 'Searches': GLib.Variant('as', [])},
    (DEV, NM + '.Device'): {'Interface': var('"wlan0"'), 'IpInterface': var('"wlan0"'), 'DeviceType': var('uint32 2'), 'State': var('uint32 100'), 'Mtu': var('uint32 1500'),
        'ActiveConnection': GLib.Variant('o', N + '/ActiveConnection/2')},
    (DEV, W): {'HwAddress': var('"02:00:00:00:00:02"'), 'Bitrate': var('uint32 433300'), 'ActiveAccessPoint': GLib.Variant('o', AP + '1'), 'LastScan': var('int64 1000'), 'WirelessCapabilities': var('uint32 1792'),
        'AccessPoints': GLib.Variant('ao', [AP + '1', AP + '2', AP + '3'])},
    (AP + '1', NM + '.AccessPoint'): ap('Weg-C-Netz', '02:11:22:33:44:01', 5180, 80, 1, 0, 0x188, now),
    (AP + '2', NM + '.AccessPoint'): ap('Offenes Netz', '02:11:22:33:44:02', 2437, 40, 0, 0, 0, now),
    (AP + '3', NM + '.AccessPoint'): ap('WPA3', '02:11:22:33:44:03', 2412, 20, 1, 0, 0x488, now),
}
METHODS = {SP: 'ClaimLight ReleaseLight ClaimProximity ReleaseProximity ClaimAccelerometer ReleaseAccelerometer', GC + '.Manager': 'GetClient:o DeleteClient:o',
           GC + '.Client': 'Start Stop', W: 'RequestScan', NM: 'GetDevices:ao'}
def xml(itf):
    r = '<interface name="%s">' % itf
    for m in METHODS.get(itf, '').split():
        n, _, sig = m.partition(':')
        a = '<arg type="%s" direction="out"/>' % sig if n in ('GetClient', 'GetDevices') else '<arg type="o" direction="in"/>' if sig else '<arg type="a{sv}" direction="in"/>' if n == 'RequestScan' else ''
        r += '<method name="%s">%s</method>' % (n, a)
    return Gio.DBusNodeInfo.new_for_xml('<node>%s</interface></node>' % r).interfaces[0]
PX = Gio.DBusNodeInfo.new_for_xml('''<node><interface name="org.freedesktop.DBus.Properties"><method name="GetAll"><arg type="s" direction="in"/><arg type="a{sv}" direction="out"/></method>
<method name="Get"><arg type="s" direction="in"/><arg type="s" direction="in"/><arg type="v" direction="out"/></method>
<method name="Set"><arg type="s" direction="in"/><arg type="s" direction="in"/><arg type="v" direction="in"/></method></interface></node>''').interfaces[0]

def changed(path, itf, d): conn.emit_signal(None, path, 'org.freedesktop.DBus.Properties', 'PropertiesChanged', GLib.Variant('(sa{sv}as)', (itf, d, [])))
def props(c, s, path, itf, m, p, inv):
    a = p.unpack()
    d = OBJ.get((path, a[0]))
    if d is None: return inv.return_dbus_error('org.freedesktop.DBus.Error.UnknownInterface', a[0])
    if m == 'GetAll': return inv.return_value(GLib.Variant('(a{sv})', (d,)))
    if m == 'Set':
        out('Set', path, a[1], a[2]); d[a[1]] = p.get_child_value(2).get_variant(); changed(path, a[0], {a[1]: d[a[1]]}); return inv.return_value(None)
    if a[1] not in d: return inv.return_dbus_error('org.freedesktop.DBus.Error.InvalidArgs', a[1])
    inv.return_value(GLib.Variant('(v)', (d[a[1]],)))
started, nloc, fix = [False], [0], [46.94809, 7.44744, 25.0]
def send_fix():
    if not started[0]: return False
    nloc[0] += 1
    path = LOC + str(nloc[0])
    OBJ[(path, GC + '.Location')] = {'Latitude': GLib.Variant('d', fix[0]), 'Longitude': GLib.Variant('d', fix[1]), 'Accuracy': GLib.Variant('d', fix[2]),
        'Altitude': GLib.Variant('d', -1.7976931348623157e308), 'Speed': GLib.Variant('d', -1.0), 'Heading': GLib.Variant('d', -1.0),
        'Timestamp': GLib.Variant('(tt)', (int(time.time()), 0))}
    conn.register_object(path, PX, props, None, None)
    conn.emit_signal(None, CL, GC + '.Client', 'LocationUpdated', GLib.Variant('(oo)', ('/', path)))
    out('LocationUpdated', fix)
    return False
def call(c, s, path, itf, m, p, inv):
    out(itf + '.' + m)
    if m == 'GetClient': return inv.return_value(GLib.Variant('(o)', (CL,)))
    if m == 'GetDevices': return inv.return_value(GLib.Variant('(ao)', ([DEV],)))
    inv.return_value(None)
    if itf == GC + '.Client':
        started[0] = m == 'Start'
        if started[0]: GLib.timeout_add(300, send_fix)
    if m == 'RequestScan': GLib.timeout_add(500, scan)
def scan():
    t = int(time.clock_gettime(time.CLOCK_BOOTTIME))
    for k in OBJ:
        if k[1] == NM + '.AccessPoint': OBJ[k]['LastSeen'] = GLib.Variant('i', t)
    OBJ[(DEV, W)]['LastScan'] = GLib.Variant('x', t * 1000)
    changed(DEV, W, {'LastScan': OBJ[(DEV, W)]['LastScan']})
    return False
for path in {k[0] for k in OBJ}: conn.register_object(path, PX, props, None, None)
for path, itf in list(OBJ):
    if itf in METHODS: conn.register_object(path, xml(itf), call, None, None)
for n in (SP, GC, NM): conn.call_sync('org.freedesktop.DBus', '/org/freedesktop/DBus', 'org.freedesktop.DBus', 'RequestName', GLib.Variant('(su)', (n, 0)), None, 0, -1, None)
out('bus ready')
loop = GLib.MainLoop()
def cmd(fd, cond):
    l = sys.stdin.readline()
    if not l: loop.quit(); return False
    a = l.split()
    if a[0] == 'set': v = var(' '.join(a[4:])); OBJ[(a[1], a[2])][a[3]] = v; changed(a[1], a[2], {a[3]: v})
    elif a[0] == 'fix': fix[:] = [float(x) for x in a[1:4]]; send_fix()
    elif a[0] == 'scan': scan()
    return True
GLib.unix_fd_add_full(0, sys.stdin.fileno(), GLib.IO_IN | GLib.IO_HUP, lambda fd, c, *u: cmd(fd, c))
GLib.unix_signal_add(GLib.PRIORITY_DEFAULT, 15, loop.quit)
try: loop.run()
finally: bus.terminate()
