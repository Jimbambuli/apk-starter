#!/usr/bin/python3 -I
"""Fake xdg-desktop-portal for share.sh on the session bus: OpenURI (OpenURI, OpenFile) and Email (ComposeEmail); FileChooser
(OpenFile: the Uri of env AHL_FAKE_CHOOSE, cancelled without it) for files.sh; for
flatpak/life.sh Background (refused while the file given as argument exists); for flatpak/menu.sh DynamicLauncher (kept in
memory; PrepareInstall cancelled while ARG.menu-no exists, ended with response 2 while ARG.menu-fail exists); with env AHL_FAKE_LOOK (a file of
"NAMESPACE KEY TYPE VALUE" lines) Settings (ReadAll, ReadOne) for win.sh, a change of the file emitted as SettingChanged.
Calls go to stdout (a file by its path as the
portal would find it, and its bytes); every other request answers 0 (done)."""
import os, sys
from gi.repository import Gio, GLib
XML = '''<node><interface name="org.freedesktop.portal.OpenURI">
<method name="OpenURI"><arg type="s" direction="in"/><arg type="s" direction="in"/><arg type="a{sv}" direction="in"/><arg type="o" direction="out"/></method>
<method name="OpenFile"><arg type="s" direction="in"/><arg type="h" direction="in"/><arg type="a{sv}" direction="in"/><arg type="o" direction="out"/></method>
<method name="OpenDirectory"><arg type="s" direction="in"/><arg type="h" direction="in"/><arg type="a{sv}" direction="in"/><arg type="o" direction="out"/></method></interface>
<interface name="org.freedesktop.portal.DynamicLauncher">
<method name="PrepareInstall"><arg type="s" direction="in"/><arg type="s" direction="in"/><arg type="v" direction="in"/><arg type="a{sv}" direction="in"/><arg type="o" direction="out"/></method>
<method name="Install"><arg type="s" direction="in"/><arg type="s" direction="in"/><arg type="s" direction="in"/><arg type="a{sv}" direction="in"/></method>
<method name="Uninstall"><arg type="s" direction="in"/><arg type="a{sv}" direction="in"/></method>
<method name="GetDesktopEntry"><arg type="s" direction="in"/><arg type="s" direction="out"/></method></interface>
<interface name="org.freedesktop.portal.FileChooser">
<method name="OpenFile"><arg type="s" direction="in"/><arg type="s" direction="in"/><arg type="a{sv}" direction="in"/><arg type="o" direction="out"/></method></interface>
<interface name="org.freedesktop.portal.Email">
<method name="ComposeEmail"><arg type="s" direction="in"/><arg type="a{sv}" direction="in"/><arg type="o" direction="out"/></method></interface>
<interface name="org.freedesktop.portal.Background">
<method name="RequestBackground"><arg type="s" direction="in"/><arg type="a{sv}" direction="in"/><arg type="o" direction="out"/></method></interface>%s</node>'''
LOOK = os.environ.get('AHL_FAKE_LOOK')
XML %= '''<interface name="org.freedesktop.portal.Settings">
<method name="ReadAll"><arg type="as" direction="in"/><arg type="a{sa{sv}}" direction="out"/></method>
<method name="ReadOne"><arg type="s" direction="in"/><arg type="s" direction="in"/><arg type="v" direction="out"/></method>
<signal name="SettingChanged"><arg type="s"/><arg type="s"/><arg type="v"/></signal></interface>''' if LOOK else ''
N = Gio.DBusNodeInfo.new_for_xml(XML)
n = [0]; entries = {}
def call(c, sender, path, itf, m, p, inv):
    a = p.unpack(); fds = inv.get_message().get_unix_fd_list()
    def f(h):
        fd = fds.get(h); t = os.readlink('/proc/self/fd/%d' % fd)
        return '%s same=%s bytes=%s' % (t, os.path.exists(t) and os.path.samestat(os.fstat(fd), os.stat(t)), os.pread(fd, 16, 0))
    if itf.endswith('DynamicLauncher') and m != 'PrepareInstall':   # kept here, nothing is written
        print(m, *[repr(x) for x in a[:3] if isinstance(x, str)], flush=True)
        if m == 'Install': entries[a[1]] = a[2]
        elif m == 'Uninstall': entries.pop(a[0], None)
        elif a[0] not in entries: inv.return_dbus_error('org.freedesktop.portal.Error.NotFound', a[0]); return
        inv.return_value(GLib.Variant('(s)', (entries[a[0]],)) if m == 'GetDesktopEntry' else None); return
    if m == 'PrepareInstall': print(m, a[1], a[2][0], bytes(a[2][1][:4]), flush=True)
    o = a[-1]
    if 'attachment_fds' in o: o['attachment_fds'] = [f(h) for h in o['attachment_fds']]
    chooser = itf.endswith('FileChooser')
    print(m, a[1] if chooser else f(a[1]) if m in ('OpenFile', 'OpenDirectory') else a[1] if m == 'OpenURI' else '', dict(sorted((k, v) for k, v in o.items() if k != 'handle_token')), flush=True)
    n[0] += 1
    req = '/org/freedesktop/portal/desktop/request/%s/%s' % (sender[1:].replace('.', '_'), o.get('handle_token', 't%d' % n[0]))
    inv.return_value(GLib.Variant('(o)', (req,)))
    no = m == 'RequestBackground' and os.path.exists(sys.argv[1])
    r = {k: GLib.Variant('b', not no and o.get(k, True)) for k in ('background', 'autostart')} if m == 'RequestBackground' else {}
    if m == 'PrepareInstall': r = {'name': GLib.Variant('s', a[1]), 'token': GLib.Variant('s', 'tok%d' % n[0])}
    if m == 'PrepareInstall' and os.path.exists(sys.argv[1] + '.menu-no'): no, r = True, {}   # the user cancelled the dialog
    if m == 'PrepareInstall' and os.path.exists(sys.argv[1] + '.menu-fail'):   # ended another way (response 2)
        c.emit_signal(sender, req, 'org.freedesktop.portal.Request', 'Response', GLib.Variant('(ua{sv})', (2, {}))); return
    if chooser: no = not os.environ.get('AHL_FAKE_CHOOSE'); r = {} if no else {'uris': GLib.Variant('as', [os.environ['AHL_FAKE_CHOOSE']])}
    c.emit_signal(sender, req, 'org.freedesktop.portal.Request', 'Response', GLib.Variant('(ua{sv})', (1 if no else 0, r)))
def look():
    d = {}
    try: lines = open(LOOK).read().splitlines()
    except OSError: return d
    for l in lines:
        ns, k, t, v = l.split(None, 3)
        d[(ns, k)] = GLib.Variant(t, float(v) if t == 'd' else int(v) if t in ('u', 'i') else tuple(float(x) for x in v.split()) if t == '(ddd)' else v)
    return d
seen = [look() if LOOK else {}]
def settings(c, sender, path, itf, m, p, inv):
    a = p.unpack()
    if m == 'ReadAll':   # namespaces as given, or ending in * as a prefix; none: all
        r = {}
        for (ns, k), v in seen[0].items():
            if not a[0] or any(ns == x or (x.endswith('*') and ns.startswith(x[:-1])) for x in a[0]): r.setdefault(ns, {})[k] = v
        print('ReadAll', a[0], flush=True)
        inv.return_value(GLib.Variant('(a{sa{sv}})', (r,))); return
    v = seen[0].get((a[0], a[1]))
    if v is None: inv.return_dbus_error('org.freedesktop.portal.Error.NotFound', a[1]); return
    inv.return_value(GLib.Variant('(v)', (v,)))
def poll():
    new = look()
    for (ns, k), v in new.items():
        if seen[0].get((ns, k)) != v:
            print('SettingChanged', ns, k, v, flush=True)
            c.emit_signal(None, '/org/freedesktop/portal/desktop', 'org.freedesktop.portal.Settings', 'SettingChanged', GLib.Variant('(ssv)', (ns, k, v)))
    seen[0] = new
    return True
c = Gio.bus_get_sync(Gio.BusType.SESSION, None)
for i in N.interfaces: c.register_object('/org/freedesktop/portal/desktop', i, settings if i.name.endswith('Settings') else call, None, None)
if LOOK: GLib.timeout_add(200, poll)
Gio.bus_own_name_on_connection(c, 'org.freedesktop.portal.Desktop', 0, None, None)
GLib.MainLoop().run()
