#!/usr/bin/python3 -I
"""Fake fprintd for the devices smoke test (dev.sh) on its own bus (dbus-daemon, printed as "bus ADDRESS"). Every call is
printed. usage: devfake.py SOCKET SERVICE...   SERVICE: fprint. Commands on stdin:
fprint: "finger STATUS" (verify-match, verify-no-match ...: while a client verifies), "enrolled 0|1", "reader 0|1", "reset" (nothing claimed), "state";
"die NAME" (a service's bus name goes), back likewise"""
import subprocess, sys, threading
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
loop.run()
bus.terminate()
