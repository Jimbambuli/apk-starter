#!/usr/bin/python3 -I
"""Fake fprintd, neard and ModemManager for the devices smoke test (dev.sh) on its own bus (dbus-daemon, printed as "bus ADDRESS"). Every call is
printed. usage: devfake.py SOCKET SERVICE...   SERVICE: fprint, neard, mm, mmnosim (no SIM), mmnone (no modem). Commands on stdin:
fprint: "finger STATUS" (verify-match, verify-no-match ...: while a client verifies), "enrolled 0|1", "reader 0|1", "reset" (nothing claimed), "state";
neard: "tag JSON" (type, uid, records: comes into the field, if polled), "untag", "power 0|1", "nfcstate";
mm: "sms NUMBER TEXT" (received), "modem PROP N", "gpp PROP N|TEXT", "fail 0|1" (sending);
"die NAME" (a service's bus name goes), back likewise"""
import json, subprocess, sys, threading
from gi.repository import Gio, GLib

bus = subprocess.Popen(['dbus-daemon', '--session', '--nofork', '--print-address=1', '--address=unix:path=' + sys.argv[1]], stdout=subprocess.PIPE, text=True)
conn = Gio.DBusConnection.new_for_address_sync(bus.stdout.readline().strip(), Gio.DBusConnectionFlags.AUTHENTICATION_CLIENT
                                               | Gio.DBusConnectionFlags.MESSAGE_BUS_CONNECTION, None, None)
def out(*a): print(*a, flush=True)
def V(t, x): return GLib.Variant(t, x)
def m(n, i='', o=''):
    return '<method name="%s">%s%s</method>' % (n, ''.join('<arg type="%s" direction="in"/>' % x for x in i.split()), ''.join('<arg type="%s" direction="out"/>' % x for x in o.split()))
def info(name, body): return Gio.DBusNodeInfo.new_for_xml('<node><interface name="%s">%s</interface></node>' % (name, body)).interfaces[0]
def emit(path, itf, sig, v): conn.emit_signal(None, path, itf, sig, v)
def own(name): return conn.call_sync('org.freedesktop.DBus', '/org/freedesktop/DBus', 'org.freedesktop.DBus', 'RequestName', V('(su)', (name, 4)), None, 0, -1, None)
def die(name): conn.call_sync('org.freedesktop.DBus', '/org/freedesktop/DBus', 'org.freedesktop.DBus', 'ReleaseName', V('(s)', (name,)), None, 0, -1, None)
COMMANDS = {'die': lambda a: die(a[0]), 'back': lambda a: own(a[0])}

# ---- fprintd (1.94, src/manager.xml, src/device.xml)
def fprint():
    F, DEV = 'net.reactivated.Fprint', '/net/reactivated/Fprint/Device/0'
    st = dict(reader=True, enrolled=True, claimed=None, verifying=False)
    def err(inv, n): inv.return_dbus_error(F + '.Error.' + n, n)
    def call(c, sender, path, itf, method, args, inv):
        a = args.unpack(); out('fprint', method, *a)
        if method == 'GetDefaultDevice': return inv.return_value(V('(o)', (DEV,))) if st['reader'] else err(inv, 'NoSuchDevice')
        if method == 'ListEnrolledFingers': return inv.return_value(V('(as)', (['right-index-finger'],))) if st['enrolled'] else err(inv, 'NoEnrolledPrints')
        if method == 'Claim':
            if st['claimed']: return err(inv, 'AlreadyInUse')
            st['claimed'] = sender
        elif st['claimed'] != sender: return err(inv, 'ClaimDevice')
        elif method == 'Release': st['claimed'] = None
        elif method == 'VerifyStart':
            if st['verifying']: return err(inv, 'AlreadyInUse')
            if not st['enrolled']: return err(inv, 'NoEnrolledPrints')
            st['verifying'] = True
        elif method == 'VerifyStop':
            if not st['verifying']: return err(inv, 'NoActionInProgress')
            st['verifying'] = False
        inv.return_value(None)
    conn.register_object('/net/reactivated/Fprint/Manager', info(F + '.Manager', m('GetDefaultDevice', '', 'o')), call, None, None)
    conn.register_object(DEV, info(F + '.Device', m('ListEnrolledFingers', 's', 'as') + m('Claim', 's') + m('Release') + m('VerifyStart', 's') + m('VerifyStop')
                                   + '<signal name="VerifyStatus"><arg type="s"/><arg type="b"/></signal>'), call, None, None)
    def finger(a): emit(DEV, F + '.Device', 'VerifyStatus', V('(sb)', (a[0], a[0] in ('verify-match', 'verify-no-match', 'verify-unknown-error', 'verify-disconnected'))))
    COMMANDS.update(finger=finger, enrolled=lambda a: st.update(enrolled=a[0] == '1'), reader=lambda a: st.update(reader=a[0] == '1'),
                    reset=lambda a: st.update(claimed=None, verifying=False), state=lambda a: out('state claimed', st['claimed'] is not None, 'verifying', st['verifying']))
    own(F)

# ---- neard (doc/adapter-api.txt, doc/tag-api.txt, src/ndef.c record_properties); a found tag ends the poll loop
OM, PROPS = 'org.freedesktop.DBus.ObjectManager', 'org.freedesktop.DBus.Properties'
def managed(root, objs, xml, hook):
    """GetManagedObjects, Properties and the methods of objs (path -> interface -> properties); xml: interface -> methods"""
    regs = {}
    def call(c, sender, path, itf, method, args, inv):
        if method == 'GetManagedObjects': return inv.return_value(V('(a{oa{sa{sv}}})', (objs,)))
        if itf == PROPS:
            a = args.unpack()
            if method == 'Set': out('set', path, *a); hook(sender, path, a[0], 'Set ' + a[1], a[2:], inv)
            elif a[0] not in objs[path]: inv.return_dbus_error('org.freedesktop.DBus.Error.UnknownInterface', a[0])
            else: inv.return_value(V('(a{sv})', (objs[path][a[0]],)) if method == 'GetAll' else V('(v)', (objs[path][a[0]][a[1]],)))
            return
        out(itf.split('.')[-1], method, *args.unpack()); hook(sender, path, itf, method, args.unpack(), inv)
    conn.register_object(root, info(OM, m('GetManagedObjects', '', 'a{oa{sa{sv}}}')), call, None, None)
    def add(path, itfs, signal=True):
        objs[path] = itfs
        regs[path] = [conn.register_object(path, info(PROPS, m('Get', 's s', 'v') + m('Set', 's s v') + m('GetAll', 's', 'a{sv}')), call, None, None)] + [conn.register_object(path, info(i, xml.get(i, '')), call, None, None) for i in itfs]
        if signal: emit(root, OM, 'InterfacesAdded', V('(oa{sa{sv}})', (path, itfs)))
    def remove(path):
        for r in regs.pop(path): conn.unregister_object(r)
        emit(root, OM, 'InterfacesRemoved', V('(oas)', (path, list(objs.pop(path)))))
    def changed(path, itf, d): objs[path][itf].update(d); emit(path, PROPS, 'PropertiesChanged', V('(sa{sv}as)', (itf, d, [])))
    return add, remove, changed
def neard():
    N, A = 'org.neard', '/org/neard/nfc0'
    objs, n, field = {}, [0], []
    def hook(sender, path, itf, method, a, inv):
        ad = objs[A][N + '.Adapter']
        if method == 'Set Powered': changed(A, N + '.Adapter', {'Powered': V('b', a[0])})
        elif method == 'StartPollLoop':
            if ad['Polling'].unpack(): return inv.return_dbus_error(N + '.Error.Failed', 'Already polling')
            if field: return inv.return_dbus_error(N + '.Error.Failed', 'Tag present')
            changed(A, N + '.Adapter', {'Polling': V('b', True)})
        elif method == 'StopPollLoop': changed(A, N + '.Adapter', {'Polling': V('b', False)})
        inv.return_value(None)
    add, remove, changed = managed('/', objs, {N + '.Adapter': m('StartPollLoop', 's') + m('StopPollLoop')}, hook)
    add(A, {N + '.Adapter': {'Mode': V('s', 'Idle'), 'Powered': V('b', True), 'Polling': V('b', False), 'Protocols': V('as', ['MIFARE', 'ISO-DEP'])}}, False)
    def tag(a):
        if not objs[A][N + '.Adapter']['Polling'].unpack(): return out('tag not seen: no poll loop')
        t = json.loads(' '.join(a)); p = A + '/tag%d' % n[0]; n[0] += 1
        changed(A, N + '.Adapter', {'Polling': V('b', False)})
        add(p, {N + '.Tag': {'Type': V('s', t.get('type', 'Type 2')), 'Protocol': V('s', 'MIFARE'), 'ReadOnly': V('b', True), 'Adapter': V('o', A), 'Uid': V('ay', bytes.fromhex(t.get('uid', '04a1b2c3')))}})
        field.append(p)
        for i, r in enumerate(t.get('records', [])):
            add(p + '/record%d' % i, {N + '.Record': {k: V('ay', bytes.fromhex(v)) if k == 'MIMEPayload' else V('s', v) for k, v in r.items()}}); field.append(p + '/record%d' % i)
        out('tag', p)
    def untag(a):
        while field: remove(field.pop())
    COMMANDS.update(tag=tag, untag=untag, power=lambda a: changed(A, N + '.Adapter', {'Powered': V('b', a[0] == '1')}), nfcstate=lambda a: out('state polling', objs[A][N + '.Adapter']['Polling'].unpack()))
    own(N)

# ---- ModemManager (1.24): one modem, SIM, SMS
def mm(sim=True, modem=True):
    M, P = 'org.freedesktop.ModemManager1', '/org/freedesktop/ModemManager1'
    MO, SI = P + '/Modem/0', P + '/SIM/0'
    objs, sims, fail = {}, {}, [False]
    def sms(**k):
        p = P + '/SMS/%d' % len(sims)
        sims[p] = dict({'State': V('u', 0), 'PduType': V('u', 0), 'Number': V('s', ''), 'Text': V('s', ''), 'Data': V('ay', b''), 'SMSC': V('s', ''), 'Timestamp': V('s', '')}, **k)
        others(p, M + '.Sms')
        return p
    def hook(sender, path, itf, method, a, inv):
        if method == 'Create': return inv.return_value(V('(o)', (sms(Number=V('s', a[0].get('number', '')), Text=V('s', a[0].get('text', ''))),)))
        inv.return_dbus_error('org.freedesktop.DBus.Error.UnknownMethod', method)
    def other(c, sender, path, itf, method, args, inv):
        if method == 'GetAll': return inv.return_value(V('(a{sv})', (sims[path],)))
        out('sms', method, path, sims[path]['Number'].unpack(), repr(sims[path]['Text'].unpack()))
        if fail[0]: return inv.return_dbus_error(M + '.Error.Core.Failed', 'no')
        GLib.timeout_add(200, lambda: inv.return_value(None))
    def others(p, itf):
        conn.register_object(p, info(PROPS, m('GetAll', 's', 'a{sv}')), other, None, None)
        conn.register_object(p, info(itf, m('Send')), other, None, None)
    sims[SI] = {'Active': V('b', True), 'SimIdentifier': V('s', '8941000000000000001'), 'Imsi': V('s', '228010000000001'), 'OperatorIdentifier': V('s', '22801'), 'OperatorName': V('s', 'Testnetz SIM'),
                'EmergencyNumbers': V('as', ['112', '117', '144'])}
    others(SI, M + '.Sim')
    add, remove, changed = managed(P, objs, {M + '.Modem.Messaging': m('Create', 'a{sv}', 'o')}, hook)
    if modem: add(MO, {
        M + '.Modem': {'Manufacturer': V('s', 'Test'), 'Model': V('s', 'Modem'), 'Revision': V('s', '1.0'), 'EquipmentIdentifier': V('s', '350000000000006'), 'State': V('i', 8 if sim else -1),
                       'StateFailedReason': V('u', 0 if sim else 2), 'Sim': V('o', SI if sim else '/'), 'UnlockRequired': V('u', 1), 'OwnNumbers': V('as', ['+41790000001'] if sim else []),
                       'AccessTechnologies': V('u', 1 << 14 if sim else 0), 'SignalQuality': V('(ub)', (80, True)), 'CurrentCapabilities': V('u', 12)},
        M + '.Modem.Modem3gpp': {'Imei': V('s', '350000000000006'), 'RegistrationState': V('u', 1 if sim else 0), 'OperatorCode': V('s', '22801' if sim else ''), 'OperatorName': V('s', 'Testnetz, Schweiz' if sim else '')},
        M + '.Modem.Messaging': {'Messages': V('ao', [])}, M + '.Modem.Voice': {'Calls': V('ao', [])}}, False)
    def received(a):
        p = sms(State=V('u', 3), Number=V('s', a[0]), Text=V('s', a[1].strip()), SMSC=V('s', '+41794999000'), Timestamp=V('s', '2026-11-30T12:00:00+01'))
        emit(MO, M + '.Modem.Messaging', 'Added', V('(ob)', (p, True)))
    def gpp(a): v = objs[MO][M + '.Modem.Modem3gpp'][a[0]]; changed(MO, M + '.Modem.Modem3gpp', {a[0]: V(v.get_type_string(), int(a[1]) if v.get_type_string() != 's' else a[1].strip())})
    COMMANDS.update(sms=received, gpp=gpp, fail=lambda a: fail.__setitem__(0, a[0] == '1'),
                    modem=lambda a: changed(MO, M + '.Modem', {a[0]: V(objs[MO][M + '.Modem'][a[0]].get_type_string(), int(a[1]))}))
    own(M)
def mmnosim(): mm(sim=False)
def mmnone(): mm(modem=False)

for s in sys.argv[2:]: globals()[s]()
out('bus', sys.argv[1])
loop = GLib.MainLoop()
def stdin():
    for l in sys.stdin:
        w = l.split(None, 2)
        def do(w=w):
            try: COMMANDS[w[0]](w[1:])
            except Exception as e: out('command', w, repr(e))
        if w: GLib.idle_add(do)
    GLib.idle_add(loop.quit)
threading.Thread(target=stdin, daemon=True).start()
GLib.unix_signal_add(GLib.PRIORITY_DEFAULT, 15, loop.quit)
try: loop.run()
finally: bus.terminate()
