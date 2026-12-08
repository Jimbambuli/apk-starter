#!/usr/bin/python3 -I
"""The desktop session's idle and lock state for the smoke test "screen" (screen.sh), on buses of its own (dbus-daemon,
never the machine's): a system bus with systemd-logind (the user's display session: IdleHint, LockedHint, as GNOME's session
manager and screen shield set them) and a session bus, in mode "kde" with org.freedesktop.ScreenSaver (GetActive,
ActiveChanged, as KDE's screen locker has it; GNOME's shell has its screen saver under its own name only). Printed:
"system ADDRESS", "session ADDRESS", every call. Commands on stdin: "idle|lock|saver true|false" (logind's PropertiesChanged
with the session's changed properties, as logind sends them; the screen saver's ActiveChanged).
usage: deskfake.py gnome|kde PATH (the buses' sockets: PATH.sys, PATH.ses)"""
import subprocess, sys
from gi.repository import Gio, GLib

mode, base = sys.argv[1], sys.argv[2]
def var(t): return GLib.Variant.parse(None, t, None, None)
def out(*a): print(*a, flush=True)
def daemon(path):
    p = subprocess.Popen(['dbus-daemon', '--session', '--nofork', '--print-address=1', '--address=unix:path=' + path], stdout=subprocess.PIPE, text=True)
    a = p.stdout.readline().strip()
    c = Gio.DBusConnection.new_for_address_sync(a, Gio.DBusConnectionFlags.AUTHENTICATION_CLIENT | Gio.DBusConnectionFlags.MESSAGE_BUS_CONNECTION, None, None)
    return p, a, c
def own(c, n): c.call_sync('org.freedesktop.DBus', '/org/freedesktop/DBus', 'org.freedesktop.DBus', 'RequestName', GLib.Variant('(su)', (n, 0)), None, 0, -1, None)
sysd, sysa, sysc = daemon(base + '.sys')
sesd, sesa, sesc = daemon(base + '.ses')

LG = 'org.freedesktop.login1'
SESSION = '/org/freedesktop/login1/session/_32'
OBJ = {
    ('/org/freedesktop/login1/user/self', LG + '.User'): {'Display': GLib.Variant('(so)', ('2', SESSION))},
    (SESSION, LG + '.Session'): {'Id': var('"2"'), 'Type': var('"wayland"'), 'Class': var('"user"'), 'Active': var('true'),
                                 'IdleHint': var('false'), 'IdleSinceHint': var('uint64 0'), 'LockedHint': var('false')},
}
PX = Gio.DBusNodeInfo.new_for_xml('''<node><interface name="org.freedesktop.DBus.Properties"><method name="GetAll"><arg type="s" direction="in"/><arg type="a{sv}" direction="out"/></method>
<method name="Get"><arg type="s" direction="in"/><arg type="s" direction="in"/><arg type="v" direction="out"/></method></interface></node>''').interfaces[0]
def props(c, s, path, itf, m, p, inv):
    a = p.unpack()
    d = OBJ.get((path, a[0]))
    out('call', m, path, *a)
    if d is None: return inv.return_dbus_error('org.freedesktop.DBus.Error.UnknownInterface', a[0])
    if m == 'GetAll': return inv.return_value(GLib.Variant('(a{sv})', (d,)))
    if a[1] not in d: return inv.return_dbus_error('org.freedesktop.DBus.Error.InvalidArgs', a[1])
    inv.return_value(GLib.Variant('(v)', (d[a[1]],)))
for path in {k[0] for k in OBJ}: sysc.register_object(path, PX, props, None, None)
own(sysc, LG)

saver = [False]
SS = Gio.DBusNodeInfo.new_for_xml('''<node><interface name="org.freedesktop.ScreenSaver"><method name="GetActive"><arg type="b" direction="out"/></method>
<signal name="ActiveChanged"><arg type="b"/></signal></interface></node>''').interfaces[0]
def ss(c, s, path, itf, m, p, inv):
    out('call', m, path)
    inv.return_value(GLib.Variant('(b)', (saver[0],)))
if mode == 'kde':
    for path in ('/org/freedesktop/ScreenSaver', '/ScreenSaver'): sesc.register_object(path, SS, ss, None, None)
    own(sesc, 'org.freedesktop.ScreenSaver')

out('system ' + sysa)
out('session ' + sesa)
loop = GLib.MainLoop()
def changed(d):
    OBJ[(SESSION, LG + '.Session')].update(d)
    sysc.emit_signal(None, SESSION, 'org.freedesktop.DBus.Properties', 'PropertiesChanged', GLib.Variant('(sa{sv}as)', (LG + '.Session', d, [])))
def cmd():
    l = sys.stdin.readline()
    if not l: loop.quit(); return False
    a = l.split(); v = a[1] == 'true'
    if a[0] == 'idle': changed({'IdleHint': GLib.Variant('b', v), 'IdleSinceHint': GLib.Variant('t', GLib.get_real_time() if v else 0)})
    elif a[0] == 'lock': changed({'LockedHint': GLib.Variant('b', v)})
    elif a[0] == 'saver':
        saver[0] = v
        for path in ('/org/freedesktop/ScreenSaver', '/ScreenSaver'): sesc.emit_signal(None, path, 'org.freedesktop.ScreenSaver', 'ActiveChanged', GLib.Variant('(b)', (v,)))
    out('done', l.strip())
    return True
GLib.unix_fd_add_full(0, sys.stdin.fileno(), GLib.IO_IN | GLib.IO_HUP, lambda fd, c, *u: cmd())
GLib.unix_signal_add(GLib.PRIORITY_DEFAULT, 15, loop.quit)
try: loop.run()
finally: sysd.terminate(); sesd.terminate()
