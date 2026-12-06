#!/usr/bin/python3 -I
"""Fake BlueZ for the Bluetooth smoke test (bt.sh) on its own bus (dbus-daemon, printed as "bus ADDRESS"): adapter hci0, a
bonded LE device C0:..:01 (heart rate and an own service), a classic device 00:..:02 (SPP, A2DP sink; seen by discovery with
transport auto), one and an iBeacon that appear in the scan (C0:..:03, :04). Every call is printed with its client's number. Commands on stdin:
"set PATH IFACE PROP GVARIANT"; "link PATH true|false"; "reject" (the next pairing); "incoming UUID TEXT" (a peer connects to
an app's RFCOMM server); "central read|write|notify|desc|offset" (a central uses an app's GATT server); "hid" (a host connects
to an app's HID device: control and interrupt channel, then SET_PROTOCOL, GET_REPORT and an output report); "hidunplug"; "state" (what
clients have: discovery, notifications, advertisements, profiles, applications); "die", "back" (the name). usage: btfake.py SOCKET"""
import os, socket, subprocess, sys, threading
from gi.repository import Gio, GLib

def V(t): return GLib.Variant.parse(None, t, None, None)
bus = subprocess.Popen(['dbus-daemon', '--session', '--nofork', '--print-address=1', '--address=unix:path=' + sys.argv[1]], stdout=subprocess.PIPE, text=True)
conn = Gio.DBusConnection.new_for_address_sync(bus.stdout.readline().strip(), Gio.DBusConnectionFlags.AUTHENTICATION_CLIENT
                                               | Gio.DBusConnectionFlags.MESSAGE_BUS_CONNECTION, None, None)
def out(*a): print(*a, flush=True)
B, A, PROPS, OM = 'org.bluez', '/org/bluez/hci0', 'org.freedesktop.DBus.Properties', 'org.freedesktop.DBus.ObjectManager'
LE, CL, NEW, BEACON = (A + '/dev_' + x for x in ('C0_00_00_00_00_01', '00_00_00_00_00_02', 'C0_00_00_00_00_03', 'C0_00_00_00_00_04'))
EAR, AID, SET = A + '/dev_C0_00_00_00_00_05', A + '/dev_C0_00_00_00_00_06', A + '/set_1'   # an LE audio earbud of a set of two, a hearing aid (ASHA)
def uuid(x): return '%08x-0000-1000-8000-00805f9b34fb' % x
OWN = '12345678-0000-4000-8000-00000000000%d'
def s(x): return GLib.Variant('s', x)
def b(x): return GLib.Variant('b', x)
def device(addr, name, **k): return dict({'Address': s(addr), 'Name': s(name), 'Alias': s(name), 'Adapter': GLib.Variant('o', A), 'Paired': b(False), 'Bonded': b(False), 'Connected': b(False), 'ServicesResolved': b(False)}, **k)
OBJ = {
    '/org/bluez': {B + '.ProfileManager1': {}},
    A: {B + '.Adapter1': {'Address': s('00:00:00:00:00:FF'), 'Name': s('rechner'), 'Alias': s('Rechner'), 'Powered': b(True), 'Discoverable': b(False), 'DiscoverableTimeout': V('uint32 180'),
            'Discovering': b(False), 'UUIDs': GLib.Variant('as', [uuid(0x110a)]), 'Roles': V("['central', 'peripheral']")},
        B + '.Media1': {'SupportedUUIDs': GLib.Variant('as', [uuid(x) for x in (0x110a, 0x110b, 0x2bc9, 0x2bcb)])},
        B + '.LEAdvertisingManager1': {'ActiveInstances': V('byte 0'), 'SupportedInstances': V('byte 5'), 'SupportedSecondaryChannels': V("['1M', '2M']"), 'SupportedCapabilities': V("{'MaxAdvLen': <byte 251>}")},
        B + '.GattManager1': {}},
    LE: {B + '.Device1': device('C0:00:00:00:00:01', 'Puls', AddressType=s('random'), Paired=b(True), Bonded=b(True), UUIDs=GLib.Variant('as', [uuid(0x180d)]),
            ManufacturerData=V("{uint16 0x1234: <[byte 1, 2, 3]>}"), ServiceData=GLib.Variant('a{sv}', {uuid(0x180d): V('[byte 9]')}))},
    EAR: {B + '.Device1': device('C0:00:00:00:00:05', 'Ohrhörer', AddressType=s('random'), UUIDs=GLib.Variant('as', [uuid(0x1850), uuid(0x1846)]), Sets=V("{objectpath '%s': {'Rank': <byte 1>}}" % SET))},
    AID: {B + '.Device1': device('C0:00:00:00:00:06', 'Hörgerät', AddressType=s('random'), UUIDs=GLib.Variant('as', [uuid(0xfdf0)]))},
    SET: {B + '.DeviceSet1': {'Adapter': GLib.Variant('o', A), 'AutoConnect': b(True), 'Devices': GLib.Variant('ao', [EAR]), 'Size': V('byte 2')}},
    CL: {B + '.Device1': device('00:00:00:00:00:02', 'Kopfhörer', AddressType=s('public'), Class=V('uint32 0x240404'), UUIDs=GLib.Variant('as', [uuid(0x1101), uuid(0x110b), uuid(0x111e)]))},
}
GATT = {
    LE + '/service0010': {B + '.GattService1': {'UUID': s(uuid(0x180d)), 'Primary': b(True), 'Device': GLib.Variant('o', LE), 'Includes': GLib.Variant('ao', [])}},
    LE + '/service0010/char0011': {B + '.GattCharacteristic1': {'UUID': s(uuid(0x2a37)), 'Service': GLib.Variant('o', LE + '/service0010'), 'Flags': V("['read', 'notify']"), 'Notifying': b(False), 'Value': GLib.Variant('ay', b''), 'MTU': V('uint16 185')}},
    LE + '/service0010/char0011/desc0013': {B + '.GattDescriptor1': {'UUID': s(uuid(0x2902)), 'Characteristic': GLib.Variant('o', LE + '/service0010/char0011')}},
    LE + '/service0020': {B + '.GattService1': {'UUID': s(OWN % 1), 'Primary': b(True), 'Device': GLib.Variant('o', LE), 'Includes': GLib.Variant('ao', [])}},
    LE + '/service0020/char0021': {B + '.GattCharacteristic1': {'UUID': s(OWN % 2), 'Service': GLib.Variant('o', LE + '/service0020'), 'Flags': V("['read', 'write', 'write-without-response']"), 'Notifying': b(False), 'Value': GLib.Variant('ay', b'alt'), 'MTU': V('uint16 185')}},
    LE + '/service0020/char0023': {B + '.GattCharacteristic1': {'UUID': s(OWN % 3), 'Service': GLib.Variant('o', LE + '/service0020'), 'Flags': V("['read']"), 'Notifying': b(False), 'Value': GLib.Variant('ay', b'geheim')}},
    LE + '/service0030': {B + '.GattService1': {'UUID': s(uuid(0xfffd)), 'Primary': b(True), 'Device': GLib.Variant('o', LE), 'Includes': GLib.Variant('ao', [])}},
    LE + '/service0030/char0031': {B + '.GattCharacteristic1': {'UUID': s(uuid(0xfff1)), 'Service': GLib.Variant('o', LE + '/service0030'), 'Flags': V("['read']"), 'Notifying': b(False), 'Value': GLib.Variant('ay', b'x')}},
}
AV = '<arg type="%s" direction="%s"/>'
def m(n, i='', o=''): return '<method name="%s">%s%s</method>' % (n, ''.join(AV % (x, 'in') for x in i.split()), AV % (o, 'out') if o else '')
METHODS = {'Adapter1': m('StartDiscovery') + m('StopDiscovery') + m('SetDiscoveryFilter', 'a{sv}') + m('RemoveDevice', 'o'),
           'Device1': m('Connect') + m('Disconnect') + m('Pair') + m('CancelPairing') + m('ConnectProfile', 's'),
           'GattService1': '', 'MediaTransport1': '', 'Media1': '', 'DeviceSet1': '', 'GattCharacteristic1': m('ReadValue', 'a{sv}', 'ay') + m('WriteValue', 'ay a{sv}') + m('StartNotify') + m('StopNotify'),
           'GattDescriptor1': m('ReadValue', 'a{sv}', 'ay') + m('WriteValue', 'ay a{sv}'),
           'ProfileManager1': m('RegisterProfile', 'o s a{sv}') + m('UnregisterProfile', 'o'), 'GattManager1': m('RegisterApplication', 'o a{sv}') + m('UnregisterApplication', 'o'),
           'LEAdvertisingManager1': m('RegisterAdvertisement', 'o a{sv}') + m('UnregisterAdvertisement', 'o')}
def info(name, body): return Gio.DBusNodeInfo.new_for_xml('<node><interface name="%s">%s</interface></node>' % (name, body)).interfaces[0]
PX = info(PROPS, m('Get', 's s', 'v') + m('Set', 's s v') + m('GetAll', 's', 'a{sv}'))
REG = {}
def emit(path, itf, sig, v): conn.emit_signal(None, path, itf, sig, v)
def changed(path, itf, d): OBJ[path][itf].update(d); emit(path, PROPS, 'PropertiesChanged', GLib.Variant('(sa{sv}as)', (itf, d, [])))
def export(path):
    REG[path] = [conn.register_object(path, PX, props, None, None)] + [conn.register_object(path, info(i, METHODS[i.split('.')[-1]]), call, None, None) for i in OBJ[path]]
def add(path, d): OBJ[path] = d; export(path); emit('/', OM, 'InterfacesAdded', GLib.Variant('(oa{sa{sv}})', (path, d)))
def remove(path):
    d = OBJ.pop(path)
    for r in REG.pop(path): conn.unregister_object(r)
    emit('/', OM, 'InterfacesRemoved', GLib.Variant('(oas)', (path, list(d))))
def props(c, sender, path, itf, meth, p, inv):
    a = p.unpack(); d = OBJ[path][a[0]]
    if meth == 'GetAll': return inv.return_value(GLib.Variant('(a{sv})', (d,)))
    if meth == 'Get': return inv.return_value(GLib.Variant('(v)', (d[a[1]],)))
    out('Set', path, a[1], a[2]); inv.return_value(None)
    changed(path, a[0], {a[1]: p.get_child_value(2).get_variant()})
def err(inv, n, t=''): inv.return_dbus_error('org.bluez.Error.' + n, t or n)

clients, discovery, filters, notify, adverts, profiles, apps, reject = {}, set(), {}, {}, {}, {}, {}, [False]
def num(sender):
    if sender not in clients:
        clients[sender] = len(clients) + 1
        Gio.bus_watch_name_on_connection(conn, sender, 0, None, lambda c, n: gone(sender))
    return clients[sender]
def gone(sender):
    out('client', clients[sender], 'gone')
    discovery.discard(sender); filters.pop(sender, None)
    for d in (adverts, profiles, apps):
        for k in [k for k in d if k[0] == sender]: del d[k]
    for p, x in list(notify.items()):
        x.discard(sender)
    upd()
def upd():
    if OBJ[A][B + '.Adapter1']['Discovering'].unpack() != bool(discovery): changed(A, B + '.Adapter1', {'Discovering': b(bool(discovery))})
    for p, x in notify.items():
        if p in OBJ and OBJ[p][B + '.GattCharacteristic1']['Notifying'].unpack() != bool(x): changed(p, B + '.GattCharacteristic1', {'Notifying': b(bool(x))})
rssi = [-60]
def tick():
    rssi[0] = -60 if rssi[0] != -60 else -61
    if discovery:
        changed(LE, B + '.Device1', {'RSSI': GLib.Variant('n', rssi[0])})
        if NEW not in OBJ: add(NEW, {B + '.Device1': device('C0:00:00:00:00:03', 'Fremd', AddressType=s('random'), RSSI=GLib.Variant('n', -80), UUIDs=GLib.Variant('as', [uuid(0x180f)]))})
        if BEACON not in OBJ: add(BEACON, {B + '.Device1': device('C0:00:00:00:00:04', 'Bake', AddressType=s('random'), RSSI=GLib.Variant('n', -70), UUIDs=GLib.Variant('as', [uuid(0x180d)]), ManufacturerData=V('{uint16 0x4c: <[byte 2, 21, 1]>}'))})
        if any(f.get('Transport') == 'auto' for f in filters.values()): changed(CL, B + '.Device1', {'RSSI': GLib.Variant('n', rssi[0] - 10)})
    for p, x in list(notify.items()):
        if x and p in OBJ: changed(p, B + '.GattCharacteristic1', {'Value': GLib.Variant('ay', bytes([0, 70 - rssi[0] % 2]))})
    return True
GLib.timeout_add(300, tick)
def link(path, on):
    if path == LE and on and LE + '/service0010' not in OBJ:
        changed(path, B + '.Device1', {'Connected': b(True)})
        def resolved():
            for p, d in GATT.items(): add(p, d)
            changed(path, B + '.Device1', {'ServicesResolved': b(True)})
        GLib.timeout_add(200, lambda: resolved())
        return
    d = {'Connected': b(on)}
    if not on: d['ServicesResolved'] = b(False)
    changed(path, B + '.Device1', d)
    t = path + '/sep1/fd0'
    if path == CL and on: add(t, {B + '.MediaTransport1': {'UUID': s(uuid(0x110a)), 'State': s('active'), 'Device': GLib.Variant('o', path)}})
    if not on:
        for p in [p for p in OBJ if p.startswith(path + '/')][::-1]: notify.pop(p, None); remove(p)
def peer(sock, text):   # the other device: answers in capitals; speaks first if it has a text
    def run():
        try:
            if text: sock.sendall(text.encode())
            while True:
                d = sock.recv(100)
                if not d: break
                GLib.idle_add(out, 'peer got', d.decode())
                if d.endswith(b'bye') or text: break
                sock.sendall(d.upper())
        except OSError as e: GLib.idle_add(out, 'peer', e)
        sock.close(); GLib.idle_add(out, 'peer closed')
    threading.Thread(target=run, daemon=True).start()
def newconn(key, dev, text):
    x, y = socket.socketpair()
    peer(y, text)
    conn.call_with_unix_fd_list(key[0], key[1], B + '.Profile1', 'NewConnection', GLib.Variant('(oha{sv})', (dev, 0, {})), None, 0, 5000, Gio.UnixFDList.new_from_array([os.dup(x.fileno())]), None,
        lambda c, r: (out('NewConnection answered'), x.close()))
def pair(path, inv):
    out('agent asks')
    if reject[0]: reject[0] = False; err(inv, 'AuthenticationRejected'); return False
    changed(path, B + '.Device1', {'Paired': b(True), 'Bonded': b(True)}); inv.return_value(None)
    return False
def call(c, sender, path, itf, meth, p, inv):
    a = p.unpack(); n = num(sender); D = B + '.Device1'
    out(n, meth, path.replace(A, ''), *(x if isinstance(x, str) else dict(x) if isinstance(x, dict) else bytes(x) for x in a))
    if meth == 'SetDiscoveryFilter': filters[sender] = a[0]
    elif meth == 'StartDiscovery':
        if sender in discovery: return err(inv, 'InProgress')
        if not OBJ[A][itf]['Powered'].unpack(): return err(inv, 'NotReady')
        discovery.add(sender); upd()
    elif meth == 'StopDiscovery':
        if sender not in discovery: return err(inv, 'Failed', 'No discovery started')
        discovery.discard(sender); upd()
    elif meth == 'RemoveDevice':
        changed(a[0], D, {'Paired': b(False), 'Bonded': b(False)})
    elif meth == 'Connect':
        GLib.timeout_add(200, lambda: (link(path, True) if not OBJ[path][D]['Connected'].unpack() else None, inv.return_value(None)) and False); return
    elif meth == 'Disconnect': link(path, False)
    elif meth == 'Pair': GLib.timeout_add(300, pair, path, inv); return
    elif meth == 'ConnectProfile':
        k = [k for k, v in profiles.items() if v[0] == a[0] and v[1].get('Role') == 'client']
        if a[0] not in OBJ[path][D]['UUIDs'].unpack(): return err(inv, 'NotAvailable')
        newconn(k[0], path, '')
    elif meth == 'ReadValue':
        if path.endswith('0023'): return err(inv, 'Failed', 'Operation failed with ATT error: 0x0f')
        return inv.return_value(GLib.Variant('(ay)', (bytes(OBJ[path][itf]['Value'].unpack()),)))
    elif meth == 'WriteValue': changed(path, itf, {'Value': GLib.Variant('ay', bytes(a[0]))})
    elif meth == 'StartNotify':
        if sender in notify.setdefault(path, set()): return err(inv, 'InProgress')
        notify[path].add(sender); upd()
    elif meth == 'StopNotify':
        if sender not in notify.get(path, ()): return err(inv, 'Failed', 'No notify session started')
        notify[path].discard(sender); upd()
    elif meth == 'RegisterProfile': profiles[(sender, a[0])] = (a[1], a[2])
    elif meth == 'UnregisterProfile':
        if (sender, a[0]) not in profiles: return err(inv, 'DoesNotExist')
        del profiles[(sender, a[0])]
    elif meth == 'RegisterApplication':
        def got(c, r):
            try: apps[(sender, a[0])] = c.call_finish(r).unpack()[0]; out('application', apps[(sender, a[0])]); inv.return_value(None)
            except GLib.Error as e: err(inv, 'Failed', e.message)
        conn.call(sender, a[0], OM, 'GetManagedObjects', None, None, 0, 5000, None, got); return
    elif meth == 'UnregisterApplication': del apps[(sender, a[0])]
    elif meth == 'RegisterAdvertisement':
        def got(c, r):
            try: adverts[(sender, a[0])] = c.call_finish(r).unpack()[0]; out('advertisement', sorted(adverts[(sender, a[0])].items())); inv.return_value(None)
            except GLib.Error as e: err(inv, 'Failed', e.message)
        conn.call(sender, a[0], PROPS, 'GetAll', GLib.Variant('(s)', (B + '.LEAdvertisement1',)), None, 0, 5000, None, got); return
    elif meth == 'UnregisterAdvertisement': del adverts[(sender, a[0])]
    inv.return_value(None)
def tree(c, sender, path, itf, meth, p, inv): out(num(sender), meth); inv.return_value(GLib.Variant('(a{oa{sa{sv}}})', (OBJ,)))
conn.register_object('/', info(OM, m('GetManagedObjects', '', 'a{oa{sa{sv}}}')), tree, None, None)
for path in list(OBJ): export(path)
def name(m): conn.call_sync('org.freedesktop.DBus', '/org/freedesktop/DBus', 'org.freedesktop.DBus', m, GLib.Variant('(su)', (B, 0)) if m == 'RequestName' else GLib.Variant('(s)', (B,)), None, 0, -1, None)
name('RequestName')
conn.signal_subscribe(None, PROPS, 'PropertiesChanged', None, B + '.GattCharacteristic1', 0, lambda c, sd, path, i, sg, p: path.startswith('/io/github/jimbambuli/ahl') and out('central notified', p.unpack()[1]))
out('bus', 'unix:path=' + sys.argv[1])
def central(what):
    (sender, root), objs = next(iter(apps.items()))
    ch = next(p for p, d in objs.items() if B + '.GattCharacteristic1' in d); opt = {'device': GLib.Variant('o', LE), 'offset': GLib.Variant('q', 99 if what == 'offset' else 0)}
    itf, meth, arg = B + '.GattCharacteristic1', 'ReadValue', GLib.Variant('(a{sv})', (opt,))
    if what == 'write': meth, arg = 'WriteValue', GLib.Variant('(aya{sv})', (b'hin', dict(opt, type=s('request'))))
    if what == 'command': meth, arg = 'WriteValue', GLib.Variant('(aya{sv})', (b'weg', dict(opt, type=s('command'))))
    if what == 'notify': meth, arg = 'StartNotify', None
    if what == 'desc': ch, itf = next(p for p, d in objs.items() if B + '.GattDescriptor1' in d), B + '.GattDescriptor1'
    def done(c, r):
        try: x = c.call_finish(r).unpack(); out('central', what, bytes(x[0]) if x else 'ok')
        except GLib.Error as e: out('central', what, e.message)
    conn.call(sender, ch, itf, meth, arg, None, 0, 8000, None, done)
hidsock = []
def hid():   # the host: both channels of the app's HID device, then its requests; prints what comes back
    def chan(psm):
        k = [k for k, v in profiles.items() if v[1].get('PSM') == psm and v[1].get('Role') == 'server']
        if not k: out('hid no server', psm); return None
        x, y = socket.socketpair(socket.AF_UNIX, socket.SOCK_SEQPACKET)
        conn.call_with_unix_fd_list(k[0][0], k[0][1], B + '.Profile1', 'NewConnection', GLib.Variant('(oha{sv})', (CL, 0, {})), None, 0, 5000, Gio.UnixFDList.new_from_array([os.dup(x.fileno())]), None,
            lambda c, r: (out('hid connected', psm), x.close()))
        def read():
            try:
                while True:
                    d = y.recv(100)
                    if not d: break
                    GLib.idle_add(out, 'hid got', psm, d.hex())
            except OSError: pass
            GLib.idle_add(out, 'hid closed', psm)
        threading.Thread(target=read, daemon=True).start()
        return y
    c, i = chan(17), chan(19)
    if not c or not i: return
    hidsock[:] = [c, i]
    def requests():
        c.sendall(bytes([0x70])); c.sendall(bytes([0x49, 8, 0])); i.sendall(bytes([0xa2, 0x02])); return False
    GLib.timeout_add(1500, requests)
loop = GLib.MainLoop()
def cmd(fd, cond):
    l = sys.stdin.readline()
    if not l: loop.quit(); return False
    a = l.split()
    if a[0] == 'set':
        if a[3:] == ['Powered', 'false']:
            discovery.clear(); upd()
            for p in [p for p in OBJ if OBJ[p].get(B + '.Device1', {}).get('Connected', b(False)).unpack()]: link(p, False)
        changed(a[1], a[2], {a[3]: V(' '.join(a[4:]))})
    elif a[0] == 'link': link(a[1], a[2] == 'true')
    elif a[0] == 'reject': reject[0] = True
    elif a[0] == 'incoming':
        k = [k for k, v in profiles.items() if v[0] == a[1] and v[1].get('Role') == 'server']
        if k: newconn(k[0], CL, a[2])
        else: out('no server')
    elif a[0] == 'central': central(a[1])
    elif a[0] == 'hid': hid()
    elif a[0] == 'hidunplug': hidsock[0].sendall(bytes([0x15]))
    elif a[0] == 'state': out('state discovery', len(discovery), 'notify', sum(map(len, notify.values())), 'adverts', len(adverts), 'profiles', len(profiles), 'apps', len(apps), 'connected', sorted(p[-2:] for p in OBJ if OBJ[p].get(B + '.Device1', {}).get('Connected', b(False)).unpack()))
    elif a[0] == 'die': name('ReleaseName'); [d.clear() for d in (adverts, profiles, apps, notify, filters)]; discovery.clear()
    elif a[0] == 'back': name('RequestName')
    return True
GLib.unix_fd_add_full(0, sys.stdin.fileno(), GLib.IO_IN | GLib.IO_HUP, lambda fd, c, *u: cmd(fd, c))
GLib.unix_signal_add(GLib.PRIORITY_DEFAULT, 15, loop.quit)
try: loop.run()
finally: bus.terminate()
